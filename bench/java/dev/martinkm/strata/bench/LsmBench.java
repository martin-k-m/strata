package dev.martinkm.strata.bench;

import dev.martinkm.strata.Probe;
import dev.martinkm.strata.StrataStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import java.util.stream.Stream;

/**
 * Write amplification, disk block reads and point-read latency on a store with
 * several levels. Prints {@code workload,metric,value} lines. tools/compare.py
 * runs it against two versions of the store and draws the result.
 *
 * <p>The writer waits for compaction after every flush, so the level structure,
 * and with it every count below, is the same from run to run. Only the latencies
 * move. The store is opened without fsync per write, which changes none of the
 * counts, and with a block cache of one block, so a block read is a read of the
 * table file (which the operating system may still serve from its own cache).
 */
public final class LsmBench {

    private static final int VALUE_BYTES = 100;

    public static void main(String[] args) throws IOException {
        if (args.length != 4) {
            System.err.println("usage: LsmBench <keys> <memtable-entries> <probes> <dir>");
            System.exit(2);
        }
        int keys = Integer.parseInt(args[0]);
        int threshold = Integer.parseInt(args[1]);
        int probes = Integer.parseInt(args[2]);
        Path root = Path.of(args[3]);

        System.out.println("bloom,false_positive_rate,"
                + Probe.bloomFalsePositiveRate(threshold, 200_000));
        run("sequential", root.resolve("sequential"), keys, threshold, probes, false);
        run("random", root.resolve("random"), keys, threshold, probes, true);
    }

    private static byte[] key(long i) {
        return String.format("k%015d", i).getBytes();
    }

    /** Stores the even numbers below {@code 2 * keys}, so every odd one is a miss in range. */
    private static void run(String workload, Path dir, int keys, int threshold, int probes,
                            boolean shuffled) throws IOException {
        clear(dir);
        int[] order = new int[keys];
        for (int i = 0; i < keys; i++) order[i] = i;
        if (shuffled) {
            Random rng = new Random(42);
            for (int i = keys - 1; i > 0; i--) {
                int j = rng.nextInt(i + 1);
                int t = order[i];
                order[i] = order[j];
                order[j] = t;
            }
        }
        // Random values, so block compression does not flatter the byte counts.
        Random values = new Random(7);
        byte[] value = new byte[VALUE_BYTES];

        try (StrataStore store = StrataStore.openWithoutSync(dir, threshold, 1)) {
            for (int i = 0; i < keys; i++) {
                values.nextBytes(value);
                store.put(key(2L * order[i]), value);
                if (store.memtableBytes() == 0) Probe.awaitIdle(store);
            }
            store.flush();
            Probe.awaitIdle(store);

            var io = store.ioStats();
            report(workload, "write_amplification", io.writeAmplification());
            report(workload, "logical_bytes", io.logical());
            report(workload, "wal_bytes", io.wal());
            report(workload, "flush_bytes", io.flush());
            report(workload, "compaction_bytes", io.compaction());
            report(workload, "table_bytes_on_disk", tableBytes(dir));
            report(workload, "tables", Probe.tables(store));
            report(workload, "levels", Probe.levels(store));

            reads(workload, "present", store, keys, probes, 0);
            reads(workload, "missing", store, keys, probes, 1);
        }
        clear(dir);
    }

    private static void reads(String workload, String kind, StrataStore store, int keys,
                              int probes, int odd) {
        Random warm = new Random(100 + odd);
        for (int i = 0; i < probes; i++) store.get(key(2L * warm.nextInt(keys) + odd));

        Random rng = new Random(200 + odd);
        long[] nanos = new long[probes];
        long before = Probe.blockReads(store);
        for (int i = 0; i < probes; i++) {
            byte[] k = key(2L * rng.nextInt(keys) + odd);
            long start = System.nanoTime();
            boolean found = store.get(k).isPresent();
            nanos[i] = System.nanoTime() - start;
            if (found != (odd == 0)) throw new AssertionError("wrong answer for a " + kind + " key");
        }
        report(workload, kind + "_block_reads_per_get",
                (double) (Probe.blockReads(store) - before) / probes);
        Arrays.sort(nanos);
        report(workload, kind + "_p50_us", nanos[probes / 2] / 1000.0);
        report(workload, kind + "_p99_us", nanos[(int) (probes * 0.99)] / 1000.0);
    }

    private static void report(String workload, String metric, double value) {
        System.out.println(workload + "," + metric + "," + value);
    }

    private static long tableBytes(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.toString().endsWith(".sst"))
                    .mapToLong(p -> p.toFile().length()).sum();
        }
    }

    private static void clear(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> files = Files.list(dir)) {
            for (Path p : files.toList()) Files.delete(p);
        }
    }
}
