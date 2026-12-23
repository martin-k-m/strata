# How reads and compaction use the levels

Plain notes on two parts of the store.

## The problem

Data on disk is kept in many sorted files, called tables. Tables are arranged in
levels. A new flush lands in level 0. Level 0 tables can overlap each other. In
every level below, no two tables overlap, and they are sorted by key.

A lookup used to ask every table. Each table has a bloom filter, a small bit set
that answers "not here" or "maybe here". A "maybe" that is wrong costs a block
read from disk. A few percent of answers are wrong. With one table that is cheap.
With 200 tables it was more than four block reads for a key that did not exist.

## One table per level

Every table has a first key and a last key. A key outside that range cannot be in
the table. So:

1. Level 0: ask each table whose range covers the key, newest first.
2. Every lower level: binary search the ranges. At most one table covers the key.

A store with four levels now asks about four tables, not two hundred.

The range must be right. If a first key were wrong, the lookup would skip a table
that holds the key and answer "not found". So both ends are read from data blocks,
which carry a checksum.

## Moving a table

Compaction pushes a table from one level to the next when a level is too big.
Usually it reads the table, merges it with the tables it overlaps below, and writes
new files. If it overlaps nothing below, the new files would be byte for byte the
old one. Writing them again is wasted work. Keys written in order, such as
timestamps, hit this case almost every time.

The level is part of the file name. The move is:

1. Give the file a second name that says the new level (a hard link).
2. Write the new manifest, the list of live tables, and rename it into place.
3. Remove the old name, once no reader is using it.

A crash after step 1 leaves the manifest naming the old file. The new name is an
orphan and is deleted at the next open. A crash after step 2 leaves the old name
as the orphan. Either way the other name still holds the data.

A table with a delete marker is not moved into the deepest level. A rewrite would
drop the marker there, and a move would keep it forever.

## What this does not do

- Keys written in random order overlap everything below, so tables are rarely
  moved and write amplification barely changes.
- A delete marker that reaches the deepest level some other way stays until a
  later merge touches it.
- A table's index, bloom filter and footer still have no checksum.

## Checking it

- `gradle test --tests "*StrataReadPathTest" --tests "*StrataTrivialMoveTest"`
  covers range ends, damaged bytes and crashes on both sides of a move.
- `python3 tools/plant_bugs.py` breaks the code in eight ways and checks that a
  test fails each time.
- `python3 tools/compare.py` measures the store before and after.

Claude Code helped build this.
