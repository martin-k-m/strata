# strata

**strata is a key-value store in Java that keeps data safe on disk with a log-structured merge tree (LSM tree), written from the write path up.**

[![CI](https://github.com/martin-k-m/strata/actions/workflows/ci.yml/badge.svg)](https://github.com/martin-k-m/strata/actions/workflows/ci.yml)
[![Nightly](https://github.com/martin-k-m/strata/actions/workflows/nightly.yml/badge.svg)](https://github.com/martin-k-m/strata/actions/workflows/nightly.yml)

![Terminal session: three keys are written, the end of the log is cut off, and the store reopens with the first two keys intact](docs/img/cli.png)

*Real output. Cutting 5 bytes off the log is what a crash in the middle of a write leaves behind. The store drops the torn record and opens with the rest.*

It supports `put`, `get`, `delete`, ordered `scan`, atomic write batches and snapshots, and has a small command line tool. The library has no runtime dependencies. The only external jar is RocksDB, used by the benchmark code to compare against.

It is written to be read: every decision about durability and ordering is in plain sight. It is the same design family as RocksDB and LevelDB.

## Quick start

You need JDK 21 and Gradle.

```bash
git clone https://github.com/martin-k-m/strata
cd strata
gradle jar
alias strata="java -cp build/libs/strata-0.1.0.jar dev.martinkm.strata.Cli"

strata put mydb user:1 ada
strata get mydb user:1
strata scan mydb
```

Without a local JDK, build and test in a container:

```bash
docker run --rm -v "$PWD":/app -w /app gradle:8.10-jdk21 gradle test
```

### Command line

```
put <dir> <key> <value>   store the pair, print ok
get <dir> <key>           print the value, exit 0 if present, exit 1 if absent
delete <dir> <key>        remove the key
scan <dir> [from] [to]    print key<TAB>value lines in key order over [from, to)
compact <dir>             compact until nothing is left to do
info <dir>                print the live key count and a short summary
```

A missing or empty scan bound means open on that side. An unknown command or a wrong number of arguments prints usage and exits 2. Keys and values are single-line UTF-8 text. Each call opens the store, does one command and closes it.

### As a library

```java
try (StrataStore store = StrataStore.open(Path.of("mydb"))) {
    store.put("user:1".getBytes(UTF_8), "ada".getBytes(UTF_8));

    try (Snapshot before = store.snapshot()) {
        // Both changes go to the log as one record.
        store.write(new WriteBatch()
                .put("user:2".getBytes(UTF_8), "grace".getBytes(UTF_8))
                .delete("user:1".getBytes(UTF_8)));

        System.out.println(before.get("user:1".getBytes(UTF_8)).isPresent()); // true
        System.out.println(store.get("user:1".getBytes(UTF_8)).isPresent());  // false
    }

    try (var rows = store.scan(null, null)) {
        rows.forEach(row -> System.out.println(new String(row.getKey(), UTF_8)));
    }
}
```

Close a `scan` stream and a `Snapshot` when you are done. Each holds table files open.

## How it works

```mermaid
flowchart TB
    W["put, delete, write batch"] -->|1. append and fsync| LOG[("wal.log<br/>CRC on every record")]
    W -->|2. apply| MEM["memtable<br/>sorted map in memory"]
    MEM -->|"flush at 100,000 entries, then empty the log"| L0["level 0<br/>up to 4 files per flush<br/>key ranges may overlap"]
    L0 -->|"16 files: background compaction"| L1["level 1<br/>4 files, ranges do not overlap"]
    L1 -->|"over budget: one file moves down"| L2["level 2 and deeper<br/>each budget 4 times larger"]
    MAN["manifest<br/>names the live files<br/>replaced by atomic rename"] -.->|"commits flushes and compactions"| L0
```

**Writing.** A write goes to the log and is fsynced before it is applied in memory. The durable record can never be behind what a reader has seen. A batch is one log record under one CRC, so it is fsynced once and recovered whole or not at all.

**Flushing.** When the memtable reaches its limit, it is written out as sorted files (SSTables), split into up to four by key. Then the manifest is replaced, and only then is the log emptied.

**Reading.** `get` looks in the memtable, then in the tables from newest to oldest, and stops at the first hit. Each table has a bloom filter, which lets a read skip a table that cannot hold the key, and a sparse index with one entry every 16 keys.

**Deleting.** A delete writes a marker (a tombstone) that hides older values in deeper files. A compaction drops it once it reaches the deepest level that holds data.

**Compaction.** It runs on its own thread. A compaction merges tables, keeps the newest value per key, writes new files, replaces the manifest and then retires the old files. Reads take no lock, so old files are reference counted and deleted by the last reader to leave. If level 0 grows to 48 files, writers wait for the compactor.

**Opening.** The store reads the manifest, deletes table files that it does not name, loads the rest and replays the log. A torn or corrupt record ends the replay and the log is truncated there.

The reasons behind these choices are in [docs/DECISIONS.md](docs/DECISIONS.md).

<details>
<summary>On-disk format and features in detail</summary>

**Log record.** `[length][crc32][type, key length, key, value length, value]`. A value length of -1 marks a delete. A batch is one record holding several operations.

**Table file.** Data blocks, then the sparse index, the bloom filter and a footer. A block holds up to 16 entries. Each block has its own CRC32 over the stored bytes, so a read verifies exactly one block, and a mismatch raises `ChecksumException` with the table and offset.

**Block compression.** Each block is stored deflated or raw, whichever is smaller, and records which. A block that does not compress is never stored larger than it was. A test asserts that repetitive values take less than a quarter of their raw size on disk.

**Block cache.** An in-memory LRU of decoded blocks, 1024 blocks by default. It is bounded by block count, not bytes.

**Memory budget.** `openWithMemoryBudget(dir, entries, bytes)` flushes when the estimated memtable size reaches the budget or the entry limit, whichever comes first. `memtableBytes()` shows the estimate.

**Snapshots.** `snapshot()` copies the memtable and pins the current table files. Later writes and deletes are invisible through it. A long-lived snapshot keeps old files on disk.

**Scans.** `scan(from, to)` merges one iterator per layer and returns live pairs in unsigned-byte key order, reading the tables as it goes rather than loading them first.

**Level 0 grouping.** A compaction takes a group of level 0 files that is closed under key overlap. If it did not, a newer value of a key could move down to level 1 while an older one stayed in level 0, and a read would find the older one first.

</details>

## What it guarantees

| Guarantee | Shown by |
|---|---|
| A write that has returned was fsynced to the log | The `wal.sync()` calls in `put`, `delete` and `write`. No test asserts this order, and no test cuts the power |
| A torn or corrupt log never yields a value that was never written, and the store still opens | `StrataDurabilityPropertyTest`: the log is cut at every byte offset, and every byte is flipped in turn |
| A batch is recovered whole or not at all | `StrataWriteBatchTest`: the same cuts and flips inside a batch record |
| A crash in the middle of a compaction recovers to the old set of files or the new one | `StrataCrashConsistencyTest` builds that directory by hand and reopens it from both sides of the commit |
| Reads run correctly beside one writer that is flushing and compacting | `StrataConcurrencyPropertyTest` |
| Keys are ordered as unsigned bytes, as in RocksDB | `StrataDurabilityPropertyTest.scanOrderIsUnsignedLexicographicEvenForHighBytes` |

The first guarantee is the default, not an invariant: `openWithoutSync` turns the fsync off. It exists so the benchmark can measure what the fsync costs.

## How it was tested

| What | Result |
|---|---|
| Fast suite, on every push and pull request | 70 tests, all pass (CI, 22 December 2026) |
| Slow suite, nightly: crash fuzzing, concurrency, multi-level oracle | 11 tests, all pass (nightly, 22 December 2026) |
| Nightly history | 39 of the last 40 runs passed, up to 22 December 2026 |
| Model check | The store is compared with an in-memory `TreeMap` over thousands of random operations, with and without tables spilling to disk |

One concurrency test also checks that it did enough work: more than 1,000 keys written in its 4 seconds. A slow disk can miss that. In one local run inside Docker it wrote 938 and failed that check.

```bash
gradle test       # fast suite
gradle slowTest   # crash fuzzing, concurrency, multi-level oracle
```

## The hard part

Compaction. It is the one place where the files on disk change shape while something else may be reading them.

- **A crash during a compaction brought back old data.** A compaction writes new tables and then deletes old ones, so a crash in between left both on disk. The first version returned overwritten values and resurrected deleted keys. The fix is the manifest, replaced in one atomic rename. This is STRATA-2 in [docs/BUGS.md](docs/BUGS.md).
- **A compaction could break a running read.** It closed files that a reader was still inside. The fix is reference counting. This is STRATA-1, found by the concurrency tests.

## Benchmarks

[docs/BENCHMARKS.md](docs/BENCHMARKS.md) has write throughput, read latency by where the key lives, scan speed, write and space amplification, the cost of the fsync and a comparison with RocksDB, with the machine and commands named. **Its timing tables were taken before compaction moved to a background thread** and have not been retaken on the same machine, so read them as history.

```bash
gradle bench                                   # every scenario, n = 50000
gradle bench -Pbench.scenario=write-amp
gradle benchRocks                              # the RocksDB comparison
```

Without Gradle, `bench/bootstrap.ps1` fetches a JDK and the RocksDB jar into `bench/.toolchain`, and `bench/run.ps1` compiles and runs a scenario.

## Limits

- One writer at a time, and one process per store directory. Nothing locks the directory, so do not open it twice.
- Every `put` fsyncs the log, so write speed is bound by the disk. Use a batch to pay once for many writes.
- No network layer and no replication. [quorum](https://github.com/martin-k-m/quorum) is a separate project about replication.
- Checksums cover data blocks, log records and the manifest. A table's index, bloom filter and footer have no checksum, so damage there is not detected.
- Checksums catch accidental damage, not someone who edits a block and its checksum.
- A batch is atomic across a crash, but a concurrent reader can see part of it applied.
- `size()` and the `info` command collect every key in memory to count them.
- The command line handles plain single-line text only.

## License

[MIT](LICENSE)
