package dev.martinkm.strata;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * size() walks the tables like get() and scan() do, so it needs the same
 * protection from a compaction that retires a table under it.
 */
class StrataSizeDuringCompactionTest {

    @Test
    void sizeIsSafeWhileTheCompactorRetiresTables(@TempDir Path dir) throws Exception {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        // No fsync and a tiny flush threshold, so flushes and compactions come fast.
        try (StrataStore store = StrataStore.openWithoutSync(dir, 8, 64)) {
            Thread writer = new Thread(() -> {
                try {
                    for (int i = 0; i < 4_000; i++) {
                        store.put(("key-" + i).getBytes(UTF_8), ("value-" + i).getBytes(UTF_8));
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            });
            writer.start();
            while (writer.isAlive() && failure.get() == null) {
                try {
                    store.size();
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }
            writer.join();
        }
        assertNull(failure.get(), "size() failed while a compaction ran: " + failure.get());
    }
}
