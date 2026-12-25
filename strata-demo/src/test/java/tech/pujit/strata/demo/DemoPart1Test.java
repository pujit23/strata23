package tech.pujit.strata.demo;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.eval.RecallMetrics;
import tech.pujit.strata.core.index.SearchResult;
import tech.pujit.strata.core.index.flat.FlatIndex;
import tech.pujit.strata.demo.DemoEngine.AllSearch;
import tech.pujit.strata.demo.DemoEngine.Dataset;
import tech.pujit.strata.demo.DemoEngine.NotReadyException;
import tech.pujit.strata.demo.DemoEngine.Phase;
import tech.pujit.strata.demo.DemoEngine.StatsView;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DemoPart1Test {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("JsonWriter escapes special/control characters cleanly and rejects NaN/Infinity")
    void jsonWriterEscapingAndNonFiniteRejection() {
        String out = new JsonWriter()
            .begin('{')
            .kv("text", "a\"b\\c\b\f\n\r\t\u0007\u03C0")
            .kv("nullStr", (String) null)
            .kv("ok", true)
            .kv("count", 42L)
            .kv("score", 1.25)
            .key("arr").begin('[').str("x").num(2.5).end(']')
            .end('}')
            .toString();

        assertThat(out).isEqualTo(
            "{\"text\":\"a\\\"b\\\\c\\b\\f\\n\\r\\t\\u0007\u03C0\",\"nullStr\":null,\"ok\":true,\"count\":42,\"score\":1.25,\"arr\":[\"x\",2.5]}"
        );

        assertThatThrownBy(() -> new JsonWriter().begin('{').kv("x", Double.NaN))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JsonWriter().begin('[').num(Double.POSITIVE_INFINITY))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JsonWriter().begin('[').num(Double.NEGATIVE_INFINITY))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("FvecsLoader loads exact little-endian prefixes and rejects missing, short, bad-dim, or truncated files")
    void fvecsLoaderValidation() throws IOException {
        Path f = tempDir.resolve("sample.fvecs");
        ByteBuffer buf = ByteBuffer.allocate(3 * (4 + 4 * 4)).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 3; i++) {
            buf.putInt(4);
            for (int d = 0; d < 4; d++) {
                buf.putFloat(i * 10.0f + d);
            }
        }
        Files.write(f, buf.array());

        float[][] loaded = FvecsLoader.loadPrefix(f, 4, 2);
        assertThat(loaded).hasDimensions(2, 4);
        assertThat(loaded[0]).containsExactly(0f, 1f, 2f, 3f);
        assertThat(loaded[1]).containsExactly(10f, 11f, 12f, 13f);

        assertThatThrownBy(() -> FvecsLoader.loadPrefix(f, 4, 4))
            .isInstanceOf(IOException.class).hasMessageContaining("shorter");
        assertThatThrownBy(() -> FvecsLoader.loadPrefix(f, 8, 2))
            .isInstanceOf(IOException.class).hasMessageContaining("dimension");
        assertThatThrownBy(() -> FvecsLoader.loadPrefix(tempDir.resolve("none.fvecs"), 4, 1))
            .isInstanceOf(IOException.class);

        byte[] trunc = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(4).putFloat(1f).putFloat(2f).putFloat(3f).putFloat(4f).putInt(4).putFloat(5f).array();
        Path truncFile = tempDir.resolve("trunc.fvecs");
        Files.write(truncFile, trunc);
        assertThatThrownBy(() -> FvecsLoader.loadPrefix(truncFile, 4, 2))
            .isInstanceOf(IOException.class);
    }

    @Test
    @DisplayName("DemoEngine builds real synthetic indexes async, reports not-ready before completion, and matches Flat oracle & RecallMetrics")
    void demoEngineLifecycleParityAndStats() throws Exception {
        Random rng = new Random(42L);
        int dim = 16;
        int n = 300;
        float[][] base = randomClusters(rng, n, dim);
        float[][] learn = randomClusters(rng, 260, dim);
        float[][] qs = randomClusters(rng, 15, dim);

        try (DemoEngine unstarted = new DemoEngine(n, 260, true)) {
            assertThat(unstarted.status().ready()).isFalse();
            assertThatThrownBy(unstarted::requireStats).isInstanceOf(NotReadyException.class);
            assertThatThrownBy(() -> unstarted.search(0, 5, 32, 50)).isInstanceOf(NotReadyException.class);
        }

        try (DemoEngine engine = new DemoEngine(n, 260, true)) {
            engine.startAsync(() -> new Dataset(base, learn, qs));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!engine.status().ready() && System.nanoTime() < deadline) {
                if (engine.status().phase() == Phase.FAILED) {
                    throw new AssertionError("Engine failed: " + engine.status().error());
                }
                Thread.sleep(20L);
            }
            assertThat(engine.status().ready()).isTrue();
            assertThat(engine.status().quickMode()).isTrue();
            assertThat(engine.status().trainSize()).isEqualTo(260);
            assertThat(engine.status().queryCount()).isEqualTo(15);

            StatsView stats = engine.requireStats();
            assertThat(stats.n()).isEqualTo(n);
            assertThat(stats.dim()).isEqualTo(dim);
            assertThat(stats.flatStoredBytes()).isEqualTo((long) n * dim * Float.BYTES);
            assertThat(stats.pqStoredCodeBytes()).isEqualTo((long) n * 16L);
            assertThat(stats.pqAllocCodeBytes()).isGreaterThanOrEqualTo(stats.pqStoredCodeBytes());
            assertThat(stats.pqCodebookBytes()).isEqualTo(256L * dim * Float.BYTES);

            AllSearch res = engine.search(0, 10, 64, 100);
            assertThat(res.repeats()).isEqualTo(5);
            assertThat(res.flat().minMs()).isLessThanOrEqualTo(res.flat().medianMs());
            assertThat(res.flat().medianMs()).isLessThanOrEqualTo(res.flat().maxMs());
            assertThat(res.flat().recallAtK()).isEqualTo(1.0);

            try (FlatIndex direct = new FlatIndex(dim, DistanceFunction.EUCLIDEAN)) {
                for (int i = 0; i < n; i++) {
                    direct.add(i, base[i]);
                }
                List<SearchResult> expected = direct.search(qs[0], 10);
                assertThat(res.flat().results()).hasSize(expected.size());
                for (int i = 0; i < expected.size(); i++) {
                    assertThat(res.flat().results().get(i).pointId()).isEqualTo(expected.get(i).pointId());
                    float tol = 1e-5f * Math.max(1.0f, Math.abs(expected.get(i).score()));
                    assertThat(Math.abs(res.flat().results().get(i).score() - expected.get(i).score())).isLessThanOrEqualTo(tol);
                }
                assertThat(res.hnsw().recallAtK()).isEqualTo(RecallMetrics.recallAtK(expected, res.hnsw().results(), 10));
                assertThat(res.pqRerank().recallAtK()).isEqualTo(RecallMetrics.recallAtK(expected, res.pqRerank().results(), 10));
                assertThat(res.pqCodesOnly().recallAtK()).isEqualTo(RecallMetrics.recallAtK(expected, res.pqCodesOnly().results(), 10));
            }

            assertThatThrownBy(() -> engine.search(-1, 5, 32, 50)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> engine.search(0, 0, 32, 50)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> engine.search(0, 5, 0, 50)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> engine.search(0, 5, 32, 0)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("DemoEngine closes safely mid-startup and cleans up partial arenas on failure")
    void demoEngineCloseDuringStartupAndFailureCleanup() throws Exception {
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        DemoEngine closingEngine = new DemoEngine(10, 10, true);
        closingEngine.startAsync(() -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return new DemoEngine.Dataset(randomClusters(new Random(1L), 10, 16), randomClusters(new Random(2L), 10, 16),
                randomClusters(new Random(3L), 2, 16));
        });
        started.await();
        release.countDown();
        closingEngine.close();
        assertThat(closingEngine.status().ready()).isFalse();

        // Failure after BUILDING_FLAT/BUILDING_HNSW (learn sample smaller than 256 centroids -> TRAINING_PQ fails)
        try (DemoEngine failEngine = new DemoEngine(10, 10, true)) {
            float[][] small = randomClusters(new Random(7L), 10, 16);
            failEngine.startAsync(() -> new DemoEngine.Dataset(small, new float[0][], small));
            long deadline = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
            while (failEngine.status().phase() != DemoEngine.Phase.FAILED && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(failEngine.status().phase()).isEqualTo(DemoEngine.Phase.FAILED);
            assertThat(failEngine.status().error()).isNotBlank();
        }
    }

    @Test
    @DisplayName("Timeout during PQ training does not close live arenas from closing thread; already-interrupted READY close terminates cleanly")
    void closeTimeoutDuringPqTrainingLeavesWorkerCleanupSafe() throws Exception {
        float[][] base = randomClusters(new Random(11L), 260, 16);
        float[][] learn = randomClusters(new Random(12L), 8_000, 16);
        float[][] qs = randomClusters(new Random(13L), 2, 16);
        DemoEngine engine = new DemoEngine(base.length, learn.length, true);
        engine.startAsync(() -> new DemoEngine.Dataset(base, learn, qs));
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(15).toNanos();
        while (engine.status().phase() != DemoEngine.Phase.TRAINING_PQ && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertThat(engine.status().phase()).isEqualTo(DemoEngine.Phase.TRAINING_PQ);

        boolean terminatedImmediately = engine.closeWithTimeout(5L);
        assertThat(terminatedImmediately).isFalse();
        // Worker thread finishes PQ training, sees closed=true, and closes arenas safely in finally without error.
        assertThat(engine.closeWithTimeout(15_000L)).isTrue();
        assertThat(engine.status().ready()).isFalse();
        assertThat(engine.status().error()).isNull();

        try (DemoEngine readyEngine = new DemoEngine(300, 300, true)) {
            readyEngine.startAsync(() -> new DemoEngine.Dataset(
                randomClusters(new Random(21L), 300, 16),
                randomClusters(new Random(22L), 300, 16),
                randomClusters(new Random(23L), 2, 16)));
            deadline = System.nanoTime() + java.time.Duration.ofSeconds(15).toNanos();
            while (!readyEngine.status().ready() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(readyEngine.status().ready()).isTrue();
            Thread.currentThread().interrupt();
            try {
                assertThat(readyEngine.closeWithTimeout(5_000L)).isTrue();
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
            } finally {
                Thread.interrupted();
            }
        }
    }

    private static float[][] randomClusters(Random rng, int count, int dim) {
        float[][] out = new float[count][dim];
        for (int i = 0; i < count; i++) {
            float base = (i % 5) * 4.0f;
            for (int d = 0; d < dim; d++) {
                out[i][d] = base + rng.nextFloat();
            }
        }
        return out;
    }
}
