package tech.pujit.strata.demo;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.eval.RecallMetrics;
import tech.pujit.strata.core.index.SearchResult;
import tech.pujit.strata.core.index.flat.FlatIndex;

import java.io.IOException;
import java.io.InputStream;
import java.net.BindException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DemoCoreServerTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Missing data directory, missing files, and invalid CLI flags fail cleanly")
    void missingDataDirFailsCleanly() throws IOException {
        Path missing = tempDir.resolve("does-not-exist");
        assertThatThrownBy(() -> DemoMain.validateDataDir(missing))
            .isInstanceOf(IOException.class).hasMessageContaining("does not exist");

        Path partial = tempDir.resolve("partial");
        Files.createDirectories(partial);
        Files.write(partial.resolve("sift_base.fvecs"), new byte[4]);
        assertThatThrownBy(() -> DemoMain.validateDataDir(partial))
            .isInstanceOf(IOException.class).hasMessageContaining("sift_query.fvecs");

        assertThatThrownBy(() -> DemoMain.parseArgs(new String[]{"--data"}))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Missing value");
        assertThatThrownBy(() -> DemoMain.parseArgs(new String[]{"--quick"}))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("--data");
        assertThatThrownBy(() -> DemoMain.parseArgs(new String[]{"--data", partial.toString(), "--unknown"}))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DemoMain.parseArgs(new String[]{"--data", partial.toString(), "--port", "70000"}))
            .isInstanceOf(IllegalArgumentException.class);

        DemoMain.CliConfig quickCfg = DemoMain.parseArgs(new String[]{"--data", partial.toString(), "--quick", "--port", "0"});
        assertThat(quickCfg.port()).isZero();
    }

    @Test
    @DisplayName("Quick mode defaults n=20000, trainSize=20000 and allows explicit --n override")
    void quickModeCliConfig() {
        DemoMain.CliConfig q = DemoMain.parseArgs(new String[]{"--data", tempDir.toString(), "--quick"});
        assertThat(q.n()).isEqualTo(20_000);
        assertThat(q.trainSize()).isEqualTo(20_000);
        assertThat(q.quickMode()).isTrue();

        DemoMain.CliConfig qCustom = DemoMain.parseArgs(new String[]{"--data", tempDir.toString(), "--quick", "--n", "5000"});
        assertThat(qCustom.n()).isEqualTo(5_000);
        assertThat(qCustom.trainSize()).isEqualTo(20_000);
    }

    @Test
    @DisplayName("SIFT file shorter than requested --n transitions engine to FAILED with clear message")
    void shortFvecsFailsCleanly() throws Exception {
        Path dsDir = tempDir.resolve("short-sift");
        Files.createDirectories(dsDir);
        writeFvecs(dsDir.resolve("sift_base.fvecs"), 5, 128, 1L);
        writeFvecs(dsDir.resolve("sift_learn.fvecs"), 5, 128, 2L);
        writeFvecs(dsDir.resolve("sift_query.fvecs"), 2, 128, 3L);

        try (DemoEngine engine = new DemoEngine(10, 5, true)) {
            engine.startAsync(DemoEngine.siftLoader(dsDir, 10, 5, 2));
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (engine.status().phase() != DemoEngine.Phase.FAILED && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(engine.status().phase()).isEqualTo(DemoEngine.Phase.FAILED);
            assertThat(engine.status().ready()).isFalse();
            assertThat(engine.status().error()).contains("shorter");
        }
    }

    @Test
    @DisplayName("Binding a busy loopback port throws BindException with clear --port hint")
    void busyPortThrowsClearBindError() throws Exception {
        try (DemoEngine e1 = new DemoEngine(10, 10, true);
             DemoHttpServer s1 = new DemoHttpServer(e1, 0);
             DemoEngine e2 = new DemoEngine(10, 10, true)) {
            s1.start();
            assertThatThrownBy(() -> new DemoHttpServer(e2, s1.port()))
                .isInstanceOf(BindException.class).hasMessageContaining("--port");
        }
    }

    @Test
    @DisplayName("While engine builds, status/benchmarks return 200 while stats/queries/search/pca return 503 JSON")
    void notReadyReturns503WhileBenchmarksReturn200() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        HttpClient client = HttpClient.newHttpClient();
        try (DemoEngine engine = new DemoEngine(260, 260, true);
             DemoHttpServer server = new DemoHttpServer(engine, 0)) {
            server.start();
            engine.startAsync(() -> {
                try {
                    gate.await();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                return syntheticDataset(260, 16, 4);
            });

            HttpResponse<String> status = get(client, server.port(), "/api/status");
            assertThat(status.statusCode()).isEqualTo(200);
            assertThat(status.body()).contains("\"ready\":false");

            HttpResponse<String> bench = get(client, server.port(), "/api/benchmarks");
            assertThat(bench.statusCode()).isEqualTo(200);
            assertThat(bench.body()).contains("\"stage3PqGate\"").contains("\"stage2SiftTrackA\"");

            for (String route : List.of("/api/stats", "/api/queries", "/api/search?q=0&k=5&ef=16&r=20", "/api/pca")) {
                HttpResponse<String> r = get(client, server.port(), route);
                assertThat(r.statusCode()).isEqualTo(503);
                assertThat(r.body()).contains("\"code\":503").contains("\"ready\":false");
            }
            gate.countDown();
            awaitReady(engine);
        }
    }

    @Test
    @DisplayName("Static handler injects token cleanly, sets no-store, rejects traversal with 404, and has no external http URLs")
    void staticWhitelistAndPathTraversal404() throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        try (DemoEngine engine = new DemoEngine(10, 10, true);
             DemoHttpServer server = new DemoHttpServer(engine, 0)) {
            server.start();

            HttpResponse<String> root = get(client, server.port(), "/");
            assertThat(root.statusCode()).isEqualTo(200);
            assertThat(root.headers().firstValue("Cache-Control")).contains("no-store");
            assertThat(root.body()).contains(server.csrfToken());
            assertThat(root.body()).doesNotContain("http://").doesNotContain("https://");

            HttpResponse<String> idxHtml = client.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + "/index.html")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertThat(idxHtml.statusCode()).isEqualTo(200);
            assertThat(idxHtml.body()).contains(server.csrfToken());

            for (String asset : List.of("/css/app.css", "/js/app.js", "/js/view-search.js",
                "/js/view-benchmarks.js", "/js/view-memory.js", "/js/view-durability.js", "/js/view-architecture.js")) {
                HttpResponse<String> res = get(client, server.port(), asset);
                assertThat(res.statusCode()).isEqualTo(200);
                assertThat(res.body()).doesNotContain("http://").doesNotContain("https://");
            }
            assertThat(get(client, server.port(), "/fonts/Fraunces-SemiBold.woff2").statusCode()).isEqualTo(200);
            assertThat(get(client, server.port(), "/fonts/OFL.txt").statusCode()).isEqualTo(200);

            for (String bad : List.of("/..%2fetc/passwd", "/%2e%2e/foo", "/../secret", "/a%5cb", "/a%00b", "/etc/passwd", "/app.js")) {
                HttpResponse<String> r = get(client, server.port(), bad);
                assertThat(r.statusCode()).isEqualTo(404);
            }
            HttpRequest postRoot = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/"))
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
            assertThat(client.send(postRoot, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(405);
        }
    }

    @Test
    @DisplayName("Host, Origin, X-Strata-Token, Content-Type, and 4096-byte POST body limits are strictly enforced")
    void postSecurityAndHostChecks() throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        try (DemoEngine engine = new DemoEngine(10, 10, true);
             DemoHttpServer server = new DemoHttpServer(engine, 0)) {
            server.start();
            String base = "http://127.0.0.1:" + server.port();

            // Foreign Host header rejected on GET (including / which carries the CSRF token) and POST
            assertThat(rawHttpStatus(server.port(), "GET / HTTP/1.1\r\nHost: evil.example:8080\r\nConnection: close\r\n\r\n"))
                .isEqualTo(403);
            assertThat(rawHttpStatus(server.port(), "GET /api/status HTTP/1.1\r\nHost: 192.168.1.5:8080\r\nConnection: close\r\n\r\n"))
                .isEqualTo(403);
            assertThat(rawHttpStatus(server.port(), "POST /api/lab/start HTTP/1.1\r\nHost: evil.example:8080\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}"))
                .isEqualTo(403);

            // POST missing or wrong token -> 403
            HttpRequest noTok = HttpRequest.newBuilder(URI.create(base + "/api/lab/start"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
            assertThat(client.send(noTok, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

            // POST foreign Origin even with valid token -> 403 (raw socket avoids HttpClient header restrictions)
            assertThat(rawHttpStatus(server.port(),
                "POST /api/lab/start HTTP/1.1\r\nHost: 127.0.0.1:" + server.port()
                    + "\r\nOrigin: https://evil.example\r\nX-Strata-Token: " + server.csrfToken()
                    + "\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}"))
                .isEqualTo(403);

            // Wrong Content-Type -> 415 (including subtype prefix mismatch)
            HttpRequest wrongCt = HttpRequest.newBuilder(URI.create(base + "/api/lab/start"))
                .header("X-Strata-Token", server.csrfToken())
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
            assertThat(client.send(wrongCt, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(415);
            HttpRequest patchCt = HttpRequest.newBuilder(URI.create(base + "/api/lab/start"))
                .header("X-Strata-Token", server.csrfToken())
                .header("Content-Type", "application/json-patch")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
            assertThat(client.send(patchCt, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(415);

            // Non-{} JSON body -> 400
            HttpRequest badBody = HttpRequest.newBuilder(URI.create(base + "/api/lab/start"))
                .header("X-Strata-Token", server.csrfToken())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("[1,2]")).build();
            assertThat(client.send(badBody, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(400);

            // Valid POST with omitted or localhost Origin reaches lab/404/503 cleanly
            HttpRequest validLab = HttpRequest.newBuilder(URI.create(base + "/api/lab/start"))
                .header("X-Strata-Token", server.csrfToken())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
            assertThat(client.send(validLab, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
            assertThat(rawHttpStatus(server.port(),
                "POST /api/lab/add HTTP/1.1\r\nHost: localhost:" + server.port()
                    + "\r\nOrigin: http://localhost:" + server.port()
                    + "\r\nX-Strata-Token: " + server.csrfToken()
                    + "\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}"))
                .isEqualTo(503);
            assertThat(client.send(HttpRequest.newBuilder(URI.create(base + "/api/lab/unknown"))
                .header("X-Strata-Token", server.csrfToken())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(404);
            assertThat(client.send(HttpRequest.newBuilder(URI.create(base + "/api/lab/reset"))
                .header("X-Strata-Token", server.csrfToken())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);

            // Over 4096 bytes -> 413
            String bigBody = "a".repeat(4097);
            HttpRequest tooBig = HttpRequest.newBuilder(URI.create(base + "/api/lab/start"))
                .header("X-Strata-Token", server.csrfToken())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(bigBody)).build();
            assertThat(client.send(tooBig, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(413);

            // GET-only route rejects POST with 405
            HttpRequest wrongMethod = HttpRequest.newBuilder(URI.create(base + "/api/search"))
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
            assertThat(client.send(wrongMethod, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(405);
        }
    }

    @Test
    @DisplayName("Search rejects out-of-bounds/non-integer args with 400 and serves concurrent callers with exact Flat parity")
    void searchBoundsAndConcurrentParity() throws Exception {
        int n = 300;
        int dim = 16;
        DatasetHolder ds = new DatasetHolder(syntheticDataset(n, dim, 5));
        HttpClient client = HttpClient.newHttpClient();
        try (DemoEngine engine = new DemoEngine(n, n, true);
             DemoHttpServer server = new DemoHttpServer(engine, 0)) {
            server.start();
            engine.startAsync(() -> ds.dataset);
            awaitReady(engine);

            for (String badQuery : List.of("q=-1", "q=5", "q=99", "k=0", "k=101", "ef=0", "ef=513", "r=0", "r=1001", "q=abc", "k=abc", "ef=abc", "r=abc")) {
                HttpResponse<String> r = get(client, server.port(), "/api/search?" + badQuery);
                assertThat(r.statusCode()).isEqualTo(400);
                assertThat(r.body()).contains("\"code\":400").doesNotContain("Exception");
            }
            for (String edgeValid : List.of("q=0&k=1&ef=1&r=1", "q=4&k=100&ef=512&r=1000")) {
                assertThat(get(client, server.port(), "/api/search?" + edgeValid).statusCode()).isEqualTo(200);
            }

            List<SearchResult> expectedTop10;
            try (FlatIndex direct = new FlatIndex(dim, DistanceFunction.EUCLIDEAN)) {
                for (int i = 0; i < n; i++) {
                    direct.add(i, ds.dataset.base()[i]);
                }
                expectedTop10 = direct.search(ds.dataset.queries()[0], 10);
            }
            DemoEngine.AllSearch directEngineSearch = engine.search(0, 10, 64, 100);

            ExecutorService callers = Executors.newFixedThreadPool(4);
            try {
                List<Callable<HttpResponse<String>>> tasks = new ArrayList<>();
                for (int t = 0; t < 8; t++) {
                    tasks.add(() -> get(client, server.port(), "/api/search?q=0&k=10&ef=64&r=100"));
                }
                for (Future<HttpResponse<String>> f : callers.invokeAll(tasks)) {
                    HttpResponse<String> res = f.get();
                    assertThat(res.statusCode()).isEqualTo(200);
                    String body = res.body();
                    int pos = body.indexOf("\"flat\":");
                    int flatEnd = body.indexOf("\"hnsw\":", pos);
                    assertThat(flatEnd).isGreaterThan(pos);
                    for (SearchResult sr : expectedTop10) {
                        int found = body.indexOf("\"id\":" + sr.pointId() + ",", pos);
                        assertThat(found).isGreaterThan(pos).isLessThan(flatEnd);
                        pos = found;
                    }
                    assertThat(body).contains("\"recallAtK\":" + RecallMetrics.recallAtK(expectedTop10, directEngineSearch.hnsw().results(), 10));
                    assertThat(body).contains("\"recallAtK\":" + RecallMetrics.recallAtK(expectedTop10, directEngineSearch.pqRerank().results(), 10));
                    assertThat(body).contains("\"recallAtK\":" + RecallMetrics.recallAtK(expectedTop10, directEngineSearch.pqCodesOnly().results(), 10));
                }
            } finally {
                callers.shutdownNow();
            }

            HttpResponse<String> stats = get(client, server.port(), "/api/stats");
            assertThat(stats.statusCode()).isEqualTo(200);
            assertThat(stats.body()).contains("\"pqStoredCodeBytes\":" + (n * 16L));
            HttpResponse<String> qs = get(client, server.port(), "/api/queries");
            assertThat(qs.statusCode()).isEqualTo(200);
            assertThat(qs.body()).contains("\"count\":5").contains("\"dim\":16");
        }
    }

    private static HttpResponse<String> get(HttpClient client, int port, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static int rawHttpStatus(int port, String rawReq) throws IOException {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.getOutputStream().write(rawReq.getBytes(StandardCharsets.US_ASCII));
            s.getOutputStream().flush();
            InputStream in = s.getInputStream();
            String firstLine = new String(in.readNBytes(64), StandardCharsets.US_ASCII);
            int sp = firstLine.indexOf(' ');
            return Integer.parseInt(firstLine.substring(sp + 1, sp + 4));
        }
    }

    private static void awaitReady(DemoEngine engine) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!engine.status().ready() && System.nanoTime() < deadline) {
            if (engine.status().phase() == DemoEngine.Phase.FAILED) {
                throw new AssertionError("Engine failed: " + engine.status().error());
            }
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

    private static void writeFvecs(Path path, int count, int dim, long seed) throws IOException {
        Random rng = new Random(seed);
        ByteBuffer buf = ByteBuffer.allocate(count * (4 + dim * 4)).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < count; i++) {
            buf.putInt(dim);
            for (int d = 0; d < dim; d++) {
                buf.putFloat(rng.nextFloat());
            }
        }
        Files.write(path, buf.array());
    }

    private record DatasetHolder(DemoEngine.Dataset dataset) {}
}
