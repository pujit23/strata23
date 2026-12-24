package tech.pujit.strata.demo;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tech.pujit.strata.demo.DurabilityLabService.LabPhase;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class DemoLabsAndPcaTest {

    @Test
    @DisplayName("PcaProjector is deterministic for identical input and handles degenerate constant vectors cleanly")
    void pcaIsDeterministicAndExposedCleanly() {
        float[][] sample = new float[60][16];
        Random rng = new Random(99L);
        for (int i = 0; i < sample.length; i++) {
            for (int d = 0; d < 16; d++) {
                sample[i][d] = (i % 5) * 4.0f + rng.nextFloat();
            }
        }
        PcaProjector p1 = PcaProjector.fit(sample, 500, 42L);
        PcaProjector p2 = PcaProjector.fit(sample, 500, 42L);
        assertThat(p1.totalBaseCount()).isEqualTo(500);
        assertThat(p1.samplePoints()).hasDimensions(60, 2);
        for (int i = 0; i < sample.length; i++) {
            assertThat(p1.samplePoints()[i]).containsExactly(p2.samplePoints()[i]);
        }
        assertThat(p1.project(sample[0])).containsExactly(p2.project(sample[0]));

        float[][] flatConst = new float[10][8];
        for (float[] row : flatConst) {
            Arrays.fill(row, 3.0f);
        }
        PcaProjector degen = PcaProjector.fit(flatConst, 10, 42L);
        for (float[] pt : degen.samplePoints()) {
            assertThat(Float.isFinite(pt[0]) && Float.isFinite(pt[1])).isTrue();
        }

        // Rank-1 axis-1 data: fallback pc2 must stay orthogonal to axis-1 pc1
        float[][] axis1 = new float[12][4];
        for (int i = 0; i < axis1.length; i++) {
            axis1[i][1] = i - 5.5f;
        }
        PcaProjector axisProj = PcaProjector.fit(axis1, 12, 42L);
        for (float[] pt : axisProj.samplePoints()) {
            assertThat(Float.isFinite(pt[0]) && Float.isFinite(pt[1])).isTrue();
        }
        assertThat(axisProj.samplePoints()[0][0]).isNotEqualTo(axisProj.samplePoints()[11][0]);
    }

    @Test
    @DisplayName("/api/search and GET /api/lab/state respond during active kill while concurrent lab POST returns 409 immediately")
    void concurrentSearch409AndStateDuringKill() throws Exception {
        DemoEngine.Dataset ds = syntheticDataset(280, 16, 4);
        HttpClient client = HttpClient.newHttpClient();
        Path createdDir = null;
        try (DemoEngine engine = new DemoEngine(280, 280, true);
             DurabilityLabService lab = new DurabilityLabService();
             DemoHttpServer server = new DemoHttpServer(engine, lab, 0)) {
            server.start();
            engine.startAsync(() -> ds);
            awaitReady(engine);

            // Verify /api/pca and PCA-enriched /api/search
            HttpResponse<String> pcaRes = get(client, server.port(), "/api/pca");
            assertThat(pcaRes.statusCode()).isEqualTo(200);
            assertThat(pcaRes.body()).contains("\"sampleCount\":280").contains("\"totalBaseCount\":280").contains("\"points\":");

            HttpResponse<String> searchRes = get(client, server.port(), "/api/search?q=0&k=5&ef=16&r=20");
            assertThat(searchRes.statusCode()).isEqualTo(200);
            assertThat(searchRes.body()).contains("\"queryPca\":[").contains("\"differsFromExact\":");

            // Start lab, add vectors, seal, torn write -> measure cut bytes
            HttpResponse<String> started = post(client, server.port(), server.csrfToken(), "/api/lab/start");
            assertThat(started.statusCode()).isEqualTo(200);
            String tempName = lab.state().tempDirName();
            createdDir = Path.of(System.getProperty("java.io.tmpdir"), tempName);
            assertThat(Files.isDirectory(createdDir)).isTrue();

            assertThat(post(client, server.port(), server.csrfToken(), "/api/lab/add?count=20").statusCode()).isEqualTo(200);
            HttpResponse<String> del = post(client, server.port(), server.csrfToken(), "/api/lab/delete?count=2");
            assertThat(del.statusCode()).isEqualTo(200);
            assertThat(del.body()).contains("\"size\":18");
            assertThat(post(client, server.port(), server.csrfToken(), "/api/lab/seal").statusCode()).isEqualTo(200);
            HttpResponse<String> torn = post(client, server.port(), server.csrfToken(), "/api/lab/torn?bytes=12");
            assertThat(torn.statusCode()).isEqualTo(200);
            assertThat(torn.body()).contains("\"badge\":\"SIMULATED\"").contains("\"tornTailBytesCut\":12");

            // Trigger kill (targetAck=14 -> ~350 ms window) concurrently
            CompletableFuture<HttpResponse<String>> killFuture = CompletableFuture.supplyAsync(() -> {
                try {
                    return post(client, server.port(), server.csrfToken(), "/api/lab/kill?targetAck=14&autoSealOps=4");
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });

            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (lab.state().phase() != LabPhase.KILL_RUNNING && !killFuture.isDone() && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertThat(lab.state().phase()).isEqualTo(LabPhase.KILL_RUNNING);

            // While kill is actively running: /api/lab/state -> 200, /api/search -> 200, second POST -> 409 immediately
            HttpResponse<String> midState = get(client, server.port(), "/api/lab/state");
            assertThat(midState.statusCode()).isEqualTo(200);
            assertThat(midState.body()).contains("\"phase\":\"KILL_RUNNING\"");

            HttpResponse<String> midSearch = get(client, server.port(), "/api/search?q=1&k=5&ef=16&r=20");
            assertThat(midSearch.statusCode()).isEqualTo(200);

            // Security checks still run before labBusy 409 during KILL_RUNNING
            assertThat(post(client, server.port(), "bad-token", "/api/lab/add?count=1").statusCode()).isEqualTo(403);
            HttpRequest wrongCt = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/lab/add?count=1"))
                .header("X-Strata-Token", server.csrfToken()).header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
            assertThat(client.send(wrongCt, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(415);

            HttpResponse<String> busyPost = post(client, server.port(), server.csrfToken(), "/api/lab/add?count=1");
            assertThat(busyPost.statusCode()).isEqualTo(409);

            HttpResponse<String> killDone = killFuture.get();
            assertThat(killDone.statusCode()).isEqualTo(200);
            assertThat(killDone.body()).contains("\"phase\":\"READY\"");

            // Reset removes temp dir
            HttpResponse<String> reset = post(client, server.port(), server.csrfToken(), "/api/lab/reset");
            assertThat(reset.statusCode()).isEqualTo(200);
            assertThat(reset.body()).contains("\"phase\":\"IDLE\"");
            assertThat(Files.exists(createdDir)).isFalse();
        } finally {
            if (createdDir != null && Files.exists(createdDir)) {
                Files.walk(createdDir).sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    @Test
    @DisplayName("Server shutdown during active kill destroys child process and removes lab temp directory")
    void shutdownDuringActiveKillKillsChildAndRemovesTemp() throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        DemoEngine engine = new DemoEngine(10, 10, true);
        DurabilityLabService lab = new DurabilityLabService();
        DemoHttpServer server = new DemoHttpServer(engine, lab, 0);
        server.start();
        Path labPath = null;
        CompletableFuture<HttpResponse<String>> killFuture = null;
        try {
            assertThat(post(client, server.port(), server.csrfToken(), "/api/lab/start").statusCode()).isEqualTo(200);
            String tempName = lab.state().tempDirName();
            labPath = Path.of(System.getProperty("java.io.tmpdir"), tempName);
            assertThat(Files.isDirectory(labPath)).isTrue();

            killFuture = CompletableFuture.supplyAsync(() -> {
                try {
                    return post(client, server.port(), server.csrfToken(), "/api/lab/kill?targetAck=30&autoSealOps=0");
                } catch (Exception e) {
                    return null;
                }
            });

            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            List<ProcessHandle> childHandles = List.of();
            while (System.nanoTime() < deadline) {
                childHandles = ProcessHandle.current().children()
                    .filter(ph -> ph.info().command().orElse("").toLowerCase(java.util.Locale.ROOT).contains("java"))
                    .collect(Collectors.toList());
                if (lab.state().phase() == LabPhase.KILL_RUNNING && !childHandles.isEmpty()) {
                    break;
                }
                Thread.sleep(10);
            }
            assertThat(childHandles).isNotEmpty();

            // Close mid-kill
            server.close();
            lab.close();
            engine.close();

            for (ProcessHandle ph : childHandles) {
                assertThat(ph.isAlive()).describedAs("Child still alive: %s", ph.info()).isFalse();
            }
            assertThat(Files.exists(labPath)).isFalse();
        } finally {
            server.close();
            lab.close();
            engine.close();
            if (killFuture != null) {
                killFuture.cancel(true);
            }
        }
    }

    private static HttpResponse<String> get(HttpClient client, int port, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(HttpClient client, int port, String token, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("X-Strata-Token", token).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static void awaitReady(DemoEngine engine) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!engine.status().ready() && System.nanoTime() < deadline) {
            Thread.sleep(15);
        }
        assertThat(engine.status().ready()).isTrue();
    }

    private static DemoEngine.Dataset syntheticDataset(int n, int dim, int nq) {
        Random rng = new Random(42L);
        float[][] centroids = new float[8][dim];
        for (int c = 0; c < centroids.length; c++) {
            for (int d = 0; d < dim; d++) {
                centroids[c][d] = rng.nextFloat() * 10.0f;
            }
        }
        float[][] base = new float[n][dim];
        for (int i = 0; i < n; i++) {
            float[] ctr = centroids[i % centroids.length];
            for (int d = 0; d < dim; d++) {
                base[i][d] = ctr[d] + (rng.nextFloat() - 0.5f);
            }
        }
        float[][] qs = new float[nq][dim];
        for (int q = 0; q < nq; q++) {
            float[] ctr = centroids[q % centroids.length];
            for (int d = 0; d < dim; d++) {
                qs[q][d] = ctr[d] + (rng.nextFloat() - 0.5f) * 0.5f;
            }
        }
        return new DemoEngine.Dataset(base, base, qs);
    }
}
