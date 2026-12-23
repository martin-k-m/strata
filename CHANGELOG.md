# Changelog

All notable changes to this project are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the project aims
to follow [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Changed
- A lookup asks only the tables whose key range holds the key: the covering
  level-0 tables and at most one table per level below.
- A table that overlaps nothing in the next level is moved there by a hard link
  instead of being rewritten. The file format is unchanged.
- A block with a damaged length now raises `ChecksumException`.

### Added
- `tools/compare.py`, block reads, latency and write amplification against the
  store before the two changes above, and `tools/plant_bugs.py`, which breaks the
  new code on purpose and checks the tests notice.

## [0.1.0] - 2026-09-16

### Added
- **Write batches.** `WriteBatch` collects puts and deletes and
  `StrataStore.write(batch)` applies them as one unit. The batch is appended to
  the write-ahead log as a single record with a single CRC, so it is fsynced
  once rather than once per operation, and a crash during the append loses the
  whole batch or none of it. Recovery reads a batch record and replays each
  operation in it; a torn or corrupt one is dropped as the tail the way a torn
  single record is. Operations apply in batch order, so a later write of a key
  in the same batch wins, and a batch that crosses the flush threshold or the
  memory budget flushes the way a run of single puts would. It does not isolate
  a concurrent reader, which can see a batch half applied. `StrataWriteBatchTest`
  reopens on every truncation and every byte flip inside a batch's record.
- `docs/BENCHMARKS.md`: measurements of write throughput, point read latency split
  by whether the key is in the memtable, on disk or absent, scan throughput, write
  and space amplification, read latency during a compaction against at rest, the
  cost of the per-write fsync, and the same workload against RocksDB on the same
  machine. Names the hardware, the JDK and the commands, reports medians and p99s,
  and states where the machine was under load and what that means for each table.
- `bench/`, the harness those numbers come from, with `bootstrap.ps1` fetching a
  JDK and the RocksDB jar so it runs on a machine with no toolchain installed.
  Replaces the old `Benchmark` class, which had no warmup and reported means.
- `docs/DECISIONS.md`: seven design decisions with the alternative that lost and
  the cost of the choice, including the memtable structure, the bloom filter
  sizing, the WAL format, the fsync policy and the absent manifest.
- `docs/BUGS.md`: the compaction/reader race and the crash-during-compaction
  defect, each with the mechanism, the test that caught it and the failing output.
- `StrataCrashConsistencyTest`, covering the gap the durability suite leaves: it
  crash tests the *table files*, not just the log. It found the defect below.
- Byte counters behind `StrataStore.ioStats()`, so write amplification is measured
  rather than reasoned about, and `StrataStore.openWithoutSync`, which is not
  durable and exists only so the benchmark can price the fsync.
- A `slow` test tag and a `slowTest` Gradle task. The crash fuzzing, concurrency
  properties and multi-level oracle run now execute in a nightly scheduled
  workflow rather than on every push.

### Known defects
- **A crash during a compaction can resurrect an overwritten or deleted key.** The
  file names are the whole manifest, so nothing changes the set of table files
  atomically. A compaction writes its outputs and then deletes its inputs, and a
  crash in between leaves both on disk, giving a level below zero two tables that
  cover the same key with no record of which is newer. Reproduced as STRATA-2 in
  `docs/BUGS.md`; the two tests that demonstrate it are `@Disabled` with a reason
  pointing there. The fix needs a manifest and is not written.

### Changed
- The README no longer claims a process killed at any instant reopens to a
  consistent state. That is true of the log and not true of a compaction, and the
  exception is now stated where the guarantee used to be. Every remaining
  guarantee names the test that demonstrates it.

### Added (earlier in this cycle)
- Property and crash-fuzz tests (`StrataDurabilityPropertyTest`) that quantify
  the durability guarantees over the whole failure space: recovery yields a valid
  write-history prefix after truncation at *every* byte offset and after *every*
  single-byte corruption of the log, scan order is verified unsigned-lexicographic
  across the high byte range, empty values round-trip distinctly from deletes, and
  recovery stays correct across many mid-stream restarts. JUnit only, no new
  dependency.
- Contribution, security, and changelog documentation, and status badges in the
  README.
- Concurrency tests (`StrataConcurrencyPropertyTest`) covering the guarantee the
  durability suite does not touch, since every test in it is single-threaded:
  readers running against a writer that is flushing and compacting throughout. A
  key acknowledged before a read must be returned by that read with its own
  value, a scan must complete in order alongside a writer, and a rewrite or a
  delete must not be undone by an older table resurfacing. They found the bug
  below.

### Fixed
- **A write to a closed store now fails as a use-after-close.** `put`, `delete` and
  `snapshot` on a store after `close()` reached the write-ahead log, which is the
  first thing close shuts, and failed with `UncheckedIOException: write-ahead log
  append failed` over a `ClosedChannelException`. That reads as a disk fault. They
  now throw `IllegalStateException: store is closed`, the same way a closed
  snapshot already refuses reads. `StrataStoreTest` pins it, including that the
  refused write leaves nothing behind for a reopen to find.
- **A compaction could break a concurrent read.** `get` and `scan` snapshot the
  level structure and then read through the tables they found, while compaction
  published the new structure and immediately closed and deleted the tables it
  had consumed. A reader already inside one got `UncheckedIOException: sstable
  read failed` for a key that was present the entire time, which contradicted the
  documented guarantee that reads run alongside a writer without locking.

  Tables are now reference counted. A reader takes a reference on each table it is
  about to read, compaction drops the store's reference instead of closing the
  file, and the last one out closes and deletes it. A reader that arrives just
  after a table is retired retakes its snapshot and finds the same keys in the
  tables the compaction wrote, which terminates because compaction publishes
  before it retires.

  `scan` holds its references until the returned stream is closed, so closing it
  is now required rather than tidy: an unclosed scan keeps a compacted file on
  disk. Every call site in this repository already used try-with-resources. This
  also removes the caveat on `Store.scan` that a scan should not run alongside a
  compaction, which had contradicted the store's own concurrency claim.

### Added (foundational)
- Durable write path with a write-ahead log and crash recovery.
- SSTable flush from the in-memory memtable, the read path across layers, and
  compaction.
- Leveled compaction, replacing the initial full-merge strategy.
- Ordered range scans that merge the mutable and immutable layers.
- Block-level CRC32 checksums and an LRU block cache for SSTables.
- A command-line interface over the store.
- MIT license and continuous integration.

[Unreleased]: https://github.com/martin-k-m/strata/compare/v0.1.0...HEAD
[0.1.0]: https://github.com/martin-k-m/strata/releases/tag/v0.1.0
