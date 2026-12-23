package dev.martinkm.strata;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A table with nothing under it moves down a level without being rewritten. The
 * move is a second name for the same file, a manifest commit, and the removal of
 * the first name, so these tests stop the directory between those steps and
 * reopen it.
 */
class StrataTrivialMoveTest {

    private static byte[] key(int i) {
        return String.format("key-%06d", i).getBytes(UTF_8);
    }

    private static byte[] value(int i) {
        return ("value-" + i).getBytes(UTF_8);
    }

    private static void assertHolds(StrataStore store, int n) {
        for (int i = 0; i < n; i++) {
            int at = i;
            assertArrayEquals(value(i), store.get(key(i)).orElseThrow(
                    () -> new AssertionError("key " + at + " is missing")), "key " + i);
        }
    }

    @Test
    void keysWrittenInOrderAreMovedDownAndNotRewritten(@TempDir Path dir) {
        int n = 4_000;
        try (StrataStore store = StrataStore.openWithoutSync(dir, 16, 64)) {
            for (int i = 0; i < n; i++) store.put(key(i), value(i));
            store.awaitCompactionIdle();

            assertTrue(store.tablesMoved() > 100, "moves: " + store.tablesMoved());
            // Level 0 is merged into level 1 once. Below that nothing overlaps.
            assertTrue(store.ioStats().compaction() < 2 * store.ioStats().flush(),
                    "compaction rewrote too much: " + store.ioStats());
            assertHolds(store, n);
        }
        try (StrataStore store = StrataStore.open(dir, 16)) {
            assertHolds(store, n);
            assertEquals(n, store.size());
        }
    }

    @Test
    void aCrashOnEitherSideOfAMoveCommitLosesNothing(@TempDir Path root) throws IOException {
        Path dir = root.resolve("store");
        record Image(Path dir, String stage, int acknowledged) {}
        List<Image> images = new ArrayList<>();
        AtomicInteger acknowledged = new AtomicInteger();

        try (StrataStore store = StrataStore.open(dir, 8)) {
            AtomicInteger seen = new AtomicInteger();
            store.moveHook = stage -> {
                if (seen.getAndIncrement() >= 40) return;
                // The writer is held off while the directory is copied, which is
                // what a process that died here would have left.
                synchronized (store) {
                    Path image = root.resolve("crash-" + images.size());
                    copy(dir, image);
                    images.add(new Image(image, stage, acknowledged.get()));
                }
            };
            for (int i = 0; i < 1_500; i++) {
                store.put(key(i), value(i));
                acknowledged.incrementAndGet();
            }
            store.awaitCompactionIdle();
        }

        assertTrue(images.stream().anyMatch(i -> i.stage().equals("linked")));
        assertTrue(images.stream().anyMatch(i -> i.stage().equals("committed")));
        for (Image image : images) {
            Set<String> named = new HashSet<>(Manifest.read(image.dir()).orElseThrow().names());
            assertTrue(sstNames(image.dir()).size() > named.size(),
                    "no orphan at " + image.stage() + ", so this crash tests nothing");
            try (StrataStore store = StrataStore.open(image.dir(), 8)) {
                assertHolds(store, image.acknowledged());
            }
            // Checked after the close: the reopened store compacts, so files appear.
            assertEquals(Set.copyOf(Manifest.read(image.dir()).orElseThrow().names()),
                    Set.copyOf(sstNames(image.dir())), "an orphan survived the reopen");
        }
    }

    @Test
    void aTombstoneReachingTheDeepestLevelIsStillDropped(@TempDir Path dir) {
        try (StrataStore store = StrataStore.openWithoutSync(dir, 16, 64)) {
            for (int i = 0; i < 4_000; i++) {
                store.put(("z" + String.format("%06d", i)).getBytes(UTF_8), value(i));
            }
            store.awaitCompactionIdle();
            // Deletes of keys below every stored key: whole tables of tombstones with
            // nothing under them, which are exactly the ones a careless move keeps.
            for (int i = 0; i < 4_000; i++) store.delete(key(i));
            store.compact();

            assertTrue(store.tablesMoved() > 0, "nothing moved");
            assertFalse(store.tombstoneAtTheBottom(), "a move carried a tombstone to the bottom");
        }
    }

    @Test
    void aFilesystemThatWillNotLinkGetsARewriteInstead(@TempDir Path dir) {
        try (StrataStore store = StrataStore.openWithoutSync(dir, 16, 64)) {
            store.linker = (newName, existing) -> {
                throw new UnsupportedOperationException("no hard links");
            };
            for (int i = 0; i < 2_000; i++) store.put(key(i), value(i));
            store.awaitCompactionIdle();

            assertEquals(0, store.tablesMoved());
            assertTrue(store.compactionsCompleted() > 0);
            assertHolds(store, 2_000);
        }
    }

    @Test
    void aSnapshotTakenBeforeMovesStillReadsAfterThem(@TempDir Path dir) {
        try (StrataStore store = StrataStore.openWithoutSync(dir, 16, 1)) {
            for (int i = 0; i < 500; i++) store.put(key(i), value(i));
            try (Snapshot before = store.snapshot()) {
                long movedAtSnapshot = store.tablesMoved();
                for (int i = 500; i < 3_000; i++) store.put(key(i), value(i));
                store.awaitCompactionIdle();
                assertTrue(store.tablesMoved() > movedAtSnapshot);

                for (int i = 0; i < 500; i++) {
                    assertArrayEquals(value(i), before.get(key(i)).orElseThrow(), "key " + i);
                }
                try (var rows = before.scan(null, null)) {
                    assertEquals(500, rows.count());
                }
            }
        }
    }

    @Test
    void aReaderBesideTheMovesNeverMissesAKey(@TempDir Path dir) throws InterruptedException {
        AtomicInteger acknowledged = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try (StrataStore store = StrataStore.openWithoutSync(dir, 16, 64)) {
            Thread reader = new Thread(() -> {
                Random rng = new Random(3);
                try {
                    while (acknowledged.get() < 6_000) {
                        int upTo = acknowledged.get();
                        if (upTo == 0) continue;
                        int i = rng.nextInt(upTo);
                        assertArrayEquals(value(i), store.get(key(i)).orElseThrow(), "key " + i);
                    }
                } catch (Throwable t) {
                    failure.set(t);
                }
            });
            reader.start();
            try {
                for (int i = 0; i < 6_000; i++) {
                    store.put(key(i), value(i));
                    acknowledged.incrementAndGet();
                }
            } finally {
                acknowledged.set(6_000);
                reader.join();
            }
            if (failure.get() != null) throw new AssertionError(failure.get());
            assertTrue(store.tablesMoved() > 0);
        }
    }

    @Test
    void runsOfNewKeysMixedWithOverwritesMatchAnOracle(@TempDir Path dir) {
        // Runs of new keys give moves; overwrites and deletes of old keys give
        // merges. Both in one store is where a move that should not have happened shows.
        Random rng = new Random(77);
        TreeMap<String, String> oracle = new TreeMap<>();
        int next = 0;
        try (StrataStore store = StrataStore.openWithoutSync(dir, 16, 64)) {
            for (int round = 0; round < 30; round++) {
                for (int i = 0; i < 200; i++, next++) {
                    store.put(key(next), value(next));
                    oracle.put(new String(key(next), UTF_8), new String(value(next), UTF_8));
                }
                for (int i = 0; i < 80; i++) {
                    byte[] old = key(rng.nextInt(next));
                    if (rng.nextInt(3) == 0) {
                        store.delete(old);
                        oracle.remove(new String(old, UTF_8));
                    } else {
                        store.put(old, ("round-" + round).getBytes(UTF_8));
                        oracle.put(new String(old, UTF_8), "round-" + round);
                    }
                }
                store.awaitCompactionIdle();
            }
            assertTrue(store.tablesMoved() > 0, "nothing moved");
            assertTrue(store.compactionsCompleted() > store.tablesMoved(), "nothing merged");
            assertMatches(store, oracle, next);
        }
        try (StrataStore store = StrataStore.open(dir, 16)) {
            assertMatches(store, oracle, next);
        }
    }

    private static void assertMatches(StrataStore store, TreeMap<String, String> oracle, int keys) {
        for (int i = 0; i < keys; i++) {
            String k = new String(key(i), UTF_8);
            String got = store.get(key(i)).map(v -> new String(v, UTF_8)).orElse(null);
            assertEquals(oracle.get(k), got, k);
        }
        TreeMap<String, String> scanned = new TreeMap<>();
        try (Stream<Map.Entry<byte[], byte[]>> rows = store.scan(null, null)) {
            rows.forEach(e -> scanned.put(new String(e.getKey(), UTF_8), new String(e.getValue(), UTF_8)));
        }
        assertEquals(oracle, scanned);
    }

    private static List<String> sstNames(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".sst")).toList();
        }
    }

    private static void copy(Path from, Path to) {
        try (Stream<Path> files = Files.list(from)) {
            Files.createDirectories(to);
            for (Path p : files.toList()) {
                // A table the compactor is retiring can go between the listing and the copy.
                if (Files.exists(p)) Files.copy(p, to.resolve(p.getFileName()));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
