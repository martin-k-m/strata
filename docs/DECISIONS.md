# Decisions

Design choices that had a real alternative, and why the alternative lost. Where a
choice costs something, the cost is stated rather than left out.

## Leveled compaction, not size-tiered

On-disk tables are organised into levels, where every level below zero is a
disjoint run. The alternative was size-tiered compaction, which groups tables of
similar size and merges a whole group at once, and which is what the store did in
its first on-disk form: a single full merge of every table into one.

Size-tiered writes less. It merges each table roughly once per tier rather than
once per level, so the same data crosses the disk fewer times. It loses on the two
things a reader cares about. Read amplification is unbounded, because several
tables in a tier can each hold the key and all of them have to be checked, whereas
a disjoint run means at most one table per level can hold it. Space amplification
is worse for the same reason: an overwritten value survives until its whole tier
is merged, so in the worst case the store holds two full copies of the data.

Leveled trades write amplification for both of those, and the trade is visible in
the numbers: see the write-amplification table in
[BENCHMARKS.md](BENCHMARKS.md). The cost is that a compaction rewrites the
overlapping tables in the level below every time, and level 0 makes that worse
here, because level-0 tables come straight from the memtable and usually span most
of the key range, so an L0-into-L1 merge still rewrites much of level 1. A real
engine limits that with partitioned level-0 tables or a sub-compaction split;
strata does not.

## A lookup asks one table per level, by key range

The first version asked every table and let the bloom filter say no. That reads
well until the store has hundreds of tables: each filter is wrong a few percent of
the time, and the wrong answers add up into real block reads. On 200 tables a
missing key cost more than four block reads.

Levels below 0 are runs of disjoint key ranges in key order, so a binary search on
the ranges finds the one table that could hold a key. Level 0 tables may overlap,
so each one whose range covers the key is asked, newest first.

The price is that a wrong range now hides data. So both ends of a table's range are
read from its data blocks, which are checksummed, and not from the index, which is
not. A damaged first block falls back to the index key so that the store still
opens and the read of that block raises. That costs one extra block read per table
at open.

## A table with nothing under it moves instead of being rewritten

When the next level has no table overlapping the one being pushed down, rewriting
it produces the same bytes under a new name. The level is part of the file name, so
the move is a hard link under the new name, the usual manifest commit, and the
removal of the old name. A crash on either side of the commit leaves one orphan
name, which open already deletes, and the data stays reachable through the other.
No file format changed.

The alternative was to record the level in the manifest instead of the name, which
avoids the link but changes the manifest format and leaves names that lie about
where a table is. A filesystem without hard links falls back to the rewrite.

Two cases are still rewritten. Level 0 tables are small slices of one flush, and
merging them is what makes full-sized tables. A table with a delete marker that
would land in the deepest level is rewritten so the marker is dropped, which means
reading the table first to look for one.

## ConcurrentSkipListMap for the memtable

The memtable is a `java.util.concurrent.ConcurrentSkipListMap`. The alternative
seriously considered was a `TreeMap` behind the same lock that already serialises
writers, which would be faster per operation and would allocate less.

The lock lost because it would have made reads take a lock, and reads running
without one is the entire concurrency story of this store. A single writer already
serialises itself through `synchronized` on `put` and `delete`, so the concurrent
map buys nothing on the write side; what it buys is that a reader can walk the
memtable while a writer is mutating it and see a consistent view without
coordinating. That is also what lets a flush publish its table before clearing the
memtable and have a key be findable in one place or the other throughout.

The cost is memory. A skip-list node per entry, plus a `Bytes` wrapper per key and
a `byte[]` per value, is a lot of object header for a hundred-byte value, and it
is why the flush threshold is an entry count rather than a byte budget: the store
does not actually know how much memory the memtable is using. A real engine
allocates memtable entries out of an arena and flushes on bytes. That is a known
gap, not an oversight.

## Ten bits per key of bloom filter, k = 7

Every table carries a bloom filter sized at ten bits per key with seven hash
positions, derived by double hashing rather than seven separate hashes. Ten bits
per key would put the false-positive rate near one percent with ideal hashes
(measured here: 1.7% at 2,000 keys and 3.2% at 500, because the two hashes are
simple ones), and seven is close to the
optimal number of hashes at that density.

The alternative was to size the filter per level. A filter is only useful on a
table that does not hold the key, and the deeper the level, the more tables a read
has already ruled out, so the standard refinement is to spend more bits in the
shallow levels and fewer in the deep ones, or to drop the filter from the deepest
level entirely, where a read that got that far will usually hit. That lost on
complexity for a store this size: the sizing would have to be decided when a table
is written, but a table's level changes when it is compacted downward, so the
filter would either be wrong after a move or the move would have to rewrite it.

The cost is that the deepest level pays for a filter it rarely benefits from. At
ten bits per key that is 1.25 bytes per key of the on-disk table and of the
process heap, since a table's filter is loaded into memory when it is opened. The
[miss row in BENCHMARKS.md](BENCHMARKS.md) is the return on that spend.

## A length-prefixed, CRC-checked WAL with no block framing

Each log record is `[payloadLen][crc32][payload]`, appended back to back with no
alignment. The alternative was RocksDB's and LevelDB's format, which cuts the log
into fixed 32 KiB blocks and splits a record across them with first/middle/last
fragment markers.

Block framing exists so a reader can resynchronise. If a record in the middle of
the log is damaged, a block-framed reader can skip to the next block boundary and
carry on, recovering everything after the damage. The flat format cannot: it has
no way to find where the next record starts, so recovery stops at the first bad
record and truncates everything from there.

That is a real loss, and it is acceptable here for a specific reason. Damage in
the middle of the log means the storage lied about a write it had already
acknowledged, and a store that resynchronises past that is silently serving a
history with a hole in it. Damage at the tail, on the other hand, is the ordinary
case: the process died mid-append, and truncating to the last whole record is
exactly right. The flat format handles the ordinary case correctly and refuses to
guess about the other one.
`StrataDurabilityPropertyTest.anySingleByteCorruptionOfTheLogNeverSurfacesAWrongValue`
pins that behaviour over every single-byte corruption of the log.

## fsync on every write

`put` and `delete` append to the log and `fsync` before returning, so a call that
returned has survived a power cut. The alternative is group commit: let writes
accumulate for a millisecond or a batch and sync once for all of them, which is
what every production engine does by default.

Group commit lost because the guarantee at the top of the README is the reason
this store exists, and a guarantee with a window in it is a different guarantee
that is much harder to state precisely. It is also the wrong first thing to build:
the correctness of the durable path is easier to reason about and to test when
there is no batching in it.

The cost is enormous and it is the single largest number in the benchmarks.
Measured on this machine, the fsync is 99.6% of the time a `put` takes and 249x
its throughput; see the fsync table in [BENCHMARKS.md](BENCHMARKS.md). The write throughput of this store is a property of the disk, not of the
code, and no amount of optimisation elsewhere will move it while this policy
stands. `StrataStore.openWithoutSync` exists only so the benchmark can price it,
and is documented as not durable.

## A manifest file, rather than the file names being the manifest

The store used to have no manifest. A table is `sst-<level>-<seq>.sst`, the name
carries the level and the sequence, and that is genuinely enough to rebuild a
level structure from a directory listing. It made the on-disk state completely
legible, with no second source of truth to fall out of step with the first, and
it is the design this project ran with for as long as it was only ever shut down
cleanly.

It was wrong, and the way it was wrong is worth keeping. The names describe the
*shape* of the structure and say nothing about *membership*. A compaction is two
durable steps, write the outputs and then delete the inputs, and a crash in
between leaves both sets on disk under names that all parse. Recovery then builds
a level that is supposed to be a disjoint run out of two tables covering the same
key, one stale and one fresh, and picks between them with a sort on first key
that knows nothing about which is newer. That is STRATA-2 in [BUGS.md](BUGS.md),
and it returned overwritten values and resurrected deleted keys.

The fix is a `manifest` file holding the set of live table names, replaced by
writing a temp file, fsyncing it, and renaming it over the old one. The rename is
the commit. Everything else follows from putting it in the right place: a
compaction commits after its outputs are written and before its inputs are
deleted, a flush commits before the log is reset, and a file the manifest does
not name is not part of the store no matter how complete it is.

The alternative considered was LevelDB's `MANIFEST` plus `CURRENT`, a log of
edits to the level structure with a pointer to the live one. It lost on size. A
log of edits earns its keep when the structure is large enough that rewriting the
whole set per commit costs something, and when you want the edit history for
other reasons. Here the set is a few dozen names, so writing all of them is
cheaper than the machinery for writing the difference, and a whole-set file has
the property that it cannot drift: there is no replay to get wrong.

The cost, stated plainly: the directory is no longer self-describing. `ls` used
to tell you what the store had, and now it tells you what files exist, of which
some may be orphans awaiting the next open. The manifest is a second thing that
can be lost, and losing it is unrecoverable in the sense that the store will not
guess. A damaged manifest fails the open rather than falling back to the listing,
because falling back is precisely the behaviour that had the bug.

## Compaction runs on its own thread

`flush` still runs inside `put`, but the merge does not. A compactor thread plans a
job under the store's lock, runs the merge with the lock released, and installs the
result under the lock again. The alternative, which this replaced, was calling
`compact` from inside `put` on whichever thread happened to be writing.

The writer's thread was the simpler design and it was the right one for as long as
the reference counting was missing, because that is the hard half: a reader takes a
reference on each table it reads, compaction drops the store's reference rather
than closing the file, and the last one out closes and deletes it. Once that was in
place and tested, keeping the merge inline was only costing the writer.

The cost is that a writer can now be stalled rather than paused. When the compactor
cannot keep up, a writer that is genuinely outrunning it waits instead of queueing,
because an unbounded queue would let the level-0 stack grow without limit and turn
a write problem into a read problem. The tail is therefore still there in the worst
case. It has moved from whichever `put` tripped the trigger to a writer that is
outrunning the disk.

It also opens a crash window the old design could not reach, because nothing else
was running: a flush can commit a manifest while a compaction's output tables sit
on disk unnamed. `StrataBackgroundCompactionTest` samples that window by copying
the live directory out from under a writer and reopening every copy.

The numbers in [BENCHMARKS.md](BENCHMARKS.md) predate this and have not been
retaken, so the write rows there, and the reading of `max` as the compaction tax,
describe the previous shape.
