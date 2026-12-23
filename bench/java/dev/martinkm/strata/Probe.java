package dev.martinkm.strata;

/**
 * The counters {@link dev.martinkm.strata.bench.LsmBench} needs that the library
 * keeps package-private. Everything it calls also exists in the version the
 * benchmark compares against, so one harness measures both.
 */
public final class Probe {

    private Probe() {}

    /** Data blocks read from table files because they were not in the block cache. */
    public static long blockReads(StrataStore store) {
        return store.blockCacheMisses();
    }

    public static void awaitIdle(StrataStore store) {
        store.awaitCompactionIdle();
    }

    public static int tables(StrataStore store) {
        int n = 0;
        for (int level = 0; level <= store.deepestLevel(); level++) n += store.tableCount(level);
        return n;
    }

    public static int levels(StrataStore store) {
        return store.deepestLevel() + 1;
    }

    /** The measured share of absent keys that a filter of {@code keys} keys lets through. */
    public static double bloomFalsePositiveRate(int keys, int probes) {
        BloomFilter filter = BloomFilter.create(keys);
        for (int i = 0; i < keys; i++) filter.add(String.format("k%015d", 2L * i).getBytes());
        java.util.Random rng = new java.util.Random(1);
        int passed = 0;
        for (int i = 0; i < probes; i++) {
            if (filter.mightContain(String.format("k%015d", 2L * rng.nextInt(keys) + 1).getBytes())) passed++;
        }
        return (double) passed / probes;
    }
}
