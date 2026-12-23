package dev.martinkm.strata;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A lookup asks only the tables whose key range holds the key. Skipping a table is
 * only safe if the range is right, so most of this is about the ends of ranges and
 * about what happens when the bytes a range could come from are damaged.
 */
class StrataReadPathTest {

    /** Size of the fixed footer: dataLen, indexOffset, indexCount, bloomOffset, entryCount, magic. */
    private static final int FOOTER = 40;

    private static byte[] key(int i) {
        return String.format("key-%05d", i).getBytes(UTF_8);
    }

    private static byte[] value(int i) {
        return ("v" + i).getBytes(UTF_8);
    }

    /** Puts the even keys below {@code 2 * n} in a shuffled order and lets compaction settle. */
    private static void loadEvenKeys(StrataStore store, int n) {
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < n; i++) order.add(2 * i);
        Collections.shuffle(order, new Random(11));
        for (int i : order) store.put(key(i), value(i));
        store.awaitCompactionIdle();
    }

    @Test
    void everyStoredKeyIsFoundAndEveryGapIsEmpty(@TempDir Path dir) {
        try (StrataStore store = StrataStore.openWithoutSync(dir, 32, 64)) {
            loadEvenKeys(store, 3_000);
            assertTrue(store.deepestLevel() >= 3, "expected several levels");
            // Every table's first and last key is among these, so an off-by-one at
            // either end of a range loses one of them.
            for (int i = 0; i < 3_000; i++) {
                assertArrayEquals(value(2 * i), store.get(key(2 * i)).orElseThrow(), "key " + 2 * i);
                assertTrue(store.get(key(2 * i + 1)).isEmpty(), "key " + (2 * i + 1));
            }
            assertTrue(store.get("a".getBytes(UTF_8)).isEmpty());
            assertTrue(store.get("z".getBytes(UTF_8)).isEmpty());
        }
    }

    @Test
    void aLookupAsksAtMostOneTablePerLevelBelowLevelZero(@TempDir Path dir) {
        try (StrataStore store = StrataStore.openWithoutSync(dir, 32, 64)) {
            loadEvenKeys(store, 3_000);
            int tables = 0;
            for (int level = 0; level <= store.deepestLevel(); level++) tables += store.tableCount(level);
            int bound = store.tableCount(0) + store.deepestLevel();
            assertTrue(tables > 4 * bound, "too few tables for the bound to mean anything: " + tables);
            for (int i = 0; i < 6_000; i++) {
                int asked = store.tablesToAsk(key(i));
                assertTrue(asked <= bound, "key " + i + " asked " + asked + " tables, bound " + bound);
            }
        }
    }

    @Test
    void aMissingKeyRarelyReadsABlock(@TempDir Path dir) {
        // A cache of one block, so a block read is very nearly a read of the file.
        try (StrataStore store = StrataStore.openWithoutSync(dir, 32, 1)) {
            loadEvenKeys(store, 3_000);
            long before = store.blockCacheMisses();
            for (int i = 0; i < 3_000; i++) store.get(key(2 * i + 1));
            double perGet = (store.blockCacheMisses() - before) / 3_000.0;
            // Before the range check this store read more than one block per miss.
            assertTrue(perGet < 0.25, "block reads per missing key: " + perGet);
        }
    }

    @Test
    void anOlderLevelZeroTableIsStillAskedWhenANewerOneCoversTheKey(@TempDir Path dir) {
        try (StrataStore store = StrataStore.open(dir, 1_000)) {
            for (int i = 0; i < 100; i++) store.put(key(i), value(i));
            store.flush();
            // Every tenth key again. The newer tables have key 5 inside their range
            // and do not hold it, so the lookup has to go on to the older one.
            for (int i = 0; i < 80; i += 10) store.put(key(i), value(-i));
            store.flush();
            assertTrue(store.tablesToAsk(key(5)) >= 2, "only one table covers key 5");
            assertArrayEquals(value(5), store.get(key(5)).orElseThrow());
            assertArrayEquals(value(-10), store.get(key(10)).orElseThrow());
        }
    }

    @Test
    void aDamagedIndexKeyDoesNotHideATableFromLookups(@TempDir Path dir) throws IOException {
        // Forty keys flush as four tables of ten, one block each.
        try (StrataStore store = StrataStore.open(dir, 1_000)) {
            for (int i = 0; i < 40; i++) store.put(key(i), value(i));
            store.flush();
        }
        for (Path table : tables(dir)) {
            byte[] bytes = Files.readAllBytes(table);
            int indexOffset = (int) ByteBuffer.wrap(bytes).getLong(bytes.length - FOOTER + 8);
            // [keyLen:int][key]; raise the first digit, so the indexed key sorts last.
            bytes[indexOffset + 4 + "key-".length()] = '9';
            Files.write(table, bytes);
        }
        try (StrataStore store = StrataStore.open(dir, 1_000)) {
            for (int i = 0; i < 40; i++) {
                assertArrayEquals(value(i), store.get(key(i)).orElseThrow(), "key " + i);
            }
        }
    }

    @Test
    void anIndexOffsetThatMissesTheLastBlockIsRefusedAtOpen(@TempDir Path dir) throws IOException {
        // A hundred keys flush as four tables of twenty-five, two blocks each.
        try (StrataStore store = StrataStore.open(dir, 1_000)) {
            for (int i = 0; i < 100; i++) store.put(key(i), value(i));
            store.flush();
        }
        Path table = tables(dir).get(0);
        byte[] bytes = Files.readAllBytes(table);
        int bloomOffset = (int) ByteBuffer.wrap(bytes).getLong(bytes.length - FOOTER + 20);
        // Point the last index entry back at the first block. That block passes its
        // own checksum, but its last key is not the table's last key.
        ByteBuffer.wrap(bytes).putLong(bloomOffset - 8, 0L);
        Files.write(table, bytes);

        assertThrows(ChecksumException.class, () -> StrataStore.open(dir, 1_000).close());
    }

    @Test
    void aDamagedBlockLengthIsAChecksumFailureAndTheStoreStillOpens(@TempDir Path dir)
            throws IOException {
        try (StrataStore store = StrataStore.open(dir, 1_000)) {
            for (int i = 0; i < 100; i++) store.put(key(i), value(i));
            store.flush();
        }
        Path table = tables(dir).get(0);
        byte[] bytes = Files.readAllBytes(table);
        ByteBuffer.wrap(bytes).putInt(0, Integer.MAX_VALUE - 8); // the first block's length
        Files.write(table, bytes);

        try (StrataStore store = StrataStore.open(dir, 1_000)) {
            assertThrows(ChecksumException.class, () -> store.get(key(0)));
            assertArrayEquals(value(99), store.get(key(99)).orElseThrow());
        }
    }

    private static List<Path> tables(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.getFileName().toString().endsWith(".sst")).sorted().toList();
        }
    }
}
