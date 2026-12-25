package tech.pujit.strata.demo;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tech.pujit.strata.core.index.SearchResult;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Loopback-only HTTP server exposing STRATA live search, provenance, and static UI assets. */
public final class DemoHttpServer implements AutoCloseable {

    private static final int MAX_POST_BYTES = 4096;
    private static final Map<String, String> STATIC_FILES = Map.ofEntries(
        Map.entry("/", "static/index.html"),
        Map.entry("/index.html", "static/index.html"),
        Map.entry("/css/app.css", "static/css/app.css"),
        Map.entry("/js/app.js", "static/js/app.js"),
        Map.entry("/js/view-search.js", "static/js/view-search.js"),
        Map.entry("/js/view-benchmarks.js", "static/js/view-benchmarks.js"),
        Map.entry("/js/view-memory.js", "static/js/view-memory.js"),
        Map.entry("/js/view-durability.js", "static/js/view-durability.js"),
        Map.entry("/js/view-architecture.js", "static/js/view-architecture.js"),
        Map.entry("/fonts/Fraunces-SemiBold.woff2", "static/fonts/Fraunces-SemiBold.woff2"),
        Map.entry("/fonts/IBMPlexSans-Regular.woff2", "static/fonts/IBMPlexSans-Regular.woff2"),
        Map.entry("/fonts/IBMPlexSans-Medium.woff2", "static/fonts/IBMPlexSans-Medium.woff2"),
        Map.entry("/fonts/IBMPlexSans-SemiBold.woff2", "static/fonts/IBMPlexSans-SemiBold.woff2"),
        Map.entry("/fonts/OFL.txt", "static/fonts/OFL.txt")
    );

    private final DemoEngine engine;
    private final DurabilityLabService lab;
    private final HttpServer server;
    private final ExecutorService httpExecutor;
    private final String token;
    private final byte[] benchmarkJson;
    private final byte[] indexHtml;
    private final int boundPort;

    public DemoHttpServer(DemoEngine engine, int port) throws IOException {
        this(engine, new DurabilityLabService(), port);
    }

    public DemoHttpServer(DemoEngine engine, DurabilityLabService lab, int port) throws IOException {
        this.engine = engine;
        this.lab = lab;
        this.benchmarkJson = loadResource("dashboard-data.json");
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        this.token = HexFormat.of().formatHex(raw);
        this.indexHtml = new String(loadResource("static/index.html"), StandardCharsets.UTF_8)
            .replace("__STRATA_TOKEN__", token).getBytes(StandardCharsets.UTF_8);
        this.httpExecutor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            this.server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 64);
        } catch (BindException e) {
            throw new BindException("Port " + port + " is already in use; pass --port <other>");
        }
        this.boundPort = server.getAddress().getPort();
        this.server.setExecutor(httpExecutor);
        this.server.createContext("/", this::handleRequest);
    }

    public void start() {
        server.start();
    }

    public int port() {
        return boundPort;
    }

    String csrfToken() {
        return token;
    }

    @Override
    public void close() {
        server.stop(0);
        httpExecutor.shutdownNow();
        lab.close();
    }

    private void handleRequest(HttpExchange ex) throws IOException {
        try {
            if (!isAllowedAuthority(ex.getRequestHeaders().getFirst("Host"), "")) {
                sendError(ex, 403, "Forbidden Host header", false);
                return;
            }
            String rawPath = ex.getRequestURI().getRawPath();
            if (rawPath == null || hasTraversal(rawPath)) {
                sendError(ex, 404, "Not found", false);
                return;
            }
            if (rawPath.startsWith("/api/")) {
                handleApi(ex, rawPath);
            } else {
                handleStatic(ex, rawPath);
            }
        } catch (DemoEngine.NotReadyException e) {
            sendError(ex, 503, e.getMessage(), true);
        } catch (DurabilityLabService.LabBusyException e) {
            sendError(ex, 409, e.getMessage(), false);
        } catch (IllegalArgumentException e) {
            sendError(ex, 400, e.getMessage(), false);
        } catch (RuntimeException e) {
            sendError(ex, 500, "Internal error: " + e.getMessage(), false);
        }
    }

    private void handleStatic(HttpExchange ex, String rawPath) throws IOException {
        if (!"GET".equals(ex.getRequestMethod())) {
            sendError(ex, 405, "Method not allowed", false);
            return;
        }
        String resource = STATIC_FILES.get(rawPath);
        if (resource == null) {
            sendError(ex, 404, "Static asset not found", false);
            return;
        }
        if ("/".equals(rawPath) || "/index.html".equals(rawPath)) {
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            sendBytes(ex, 200, "text/html; charset=utf-8", indexHtml);
            return;
        }
        sendBytes(ex, 200, mimeType(rawPath), loadResource(resource));
    }

    private static String mimeType(String path) {
        if (path.endsWith(".css")) return "text/css; charset=utf-8";
        if (path.endsWith(".js")) return "text/javascript; charset=utf-8";
        if (path.endsWith(".woff2")) return "font/woff2";
        if (path.endsWith(".txt")) return "text/plain; charset=utf-8";
        return "application/octet-stream";
    }

    private void handleApi(HttpExchange ex, String path) throws IOException {
        String method = ex.getRequestMethod();
        if ("GET".equals(method)) {
            switch (path) {
                case "/api/status" -> sendJson(ex, 200, formatStatus(engine.status()));
                case "/api/benchmarks" -> sendBytes(ex, 200, "application/json; charset=utf-8", benchmarkJson);
                case "/api/stats" -> sendJson(ex, 200, formatStats(engine.requireStats()));
                case "/api/queries" -> {
                    DemoEngine.StatsView stats = engine.requireStats();
                    sendJson(ex, 200, new JsonWriter().begin('{')
                        .kv("count", engine.status().queryCount()).kv("dim", stats.dim()).end('}').toString());
                }
                case "/api/search" -> sendJson(ex, 200, handleSearch(ex));
                case "/api/pca" -> sendJson(ex, 200, formatPca(engine.requirePca()));
                case "/api/lab/state" -> sendJson(ex, 200, formatLabState(lab.state()));
                default -> sendError(ex, 404, "Unknown API route: " + path, false);
            }
            return;
        }
        if ("POST".equals(method) && path.startsWith("/api/lab/")) {
            if (validatePostSecurity(ex)) {
                if (lab.isBusy()) {
                    throw new DurabilityLabService.LabBusyException("Durability lab operation already in progress");
                }
                sendJson(ex, 200, handleLabPost(ex, path));
            }
            return;
        }
        sendError(ex, 405, "Method not allowed", false);
    }

    private String handleLabPost(HttpExchange ex, String path) throws IOException {
        Map<String, String> p = parseQuery(ex.getRequestURI().getRawQuery());
        DurabilityLabService.LabState st = switch (path) {
            case "/api/lab/start" -> lab.start(engine.status().ready() ? engine.requireStats().dim() : 128);
            case "/api/lab/add" -> lab.addVectors(engine.requireBaseSample(500), parseInt(p.getOrDefault("count", "100"), "count"));
            case "/api/lab/delete" -> lab.deleteVectors(parseInt(p.getOrDefault("count", "10"), "count"));
            case "/api/lab/seal" -> lab.sealNow();
            case "/api/lab/torn" -> lab.simulateTornWrite(parseInt(p.getOrDefault("bytes", "12"), "bytes"));
            case "/api/lab/kill" -> lab.killAndRecover(
                p.containsKey("targetAck") ? parseInt(p.get("targetAck"), "targetAck") : null,
                parseInt(p.getOrDefault("autoSealOps", "0"), "autoSealOps"));
            case "/api/lab/reset" -> lab.reset();
            default -> {
                sendError(ex, 404, "Unknown lab route: " + path, false);
                yield null;
            }
        };
        return st == null ? null : formatLabState(st);
    }

    private String handleSearch(HttpExchange ex) {
        Map<String, String> params = parseQuery(ex.getRequestURI().getRawQuery());
        int q = parseInt(params.getOrDefault("q", "0"), "q");
        int k = parseInt(params.getOrDefault("k", "10"), "k");
        int ef = parseInt(params.getOrDefault("ef", "64"), "ef");
        int r = parseInt(params.getOrDefault("r", "100"), "r");
        DemoEngine.AllSearch res = engine.search(q, k, ef, r);
        PcaProjector pca = engine.requirePca();
        float[] qPca = pca.project(res.query());
        Set<Long> exactIds = new HashSet<>();
        for (SearchResult sr : res.flat().results()) {
            exactIds.add(sr.pointId());
        }
        JsonWriter w = new JsonWriter().begin('{')
            .kv("queryId", res.queryId()).kv("k", res.k())
            .kv("ef", res.ef()).kv("r", res.r()).kv("repeats", res.repeats());
        writePoint2D(w.key("queryPca"), qPca);
        writeMetric(w.key("flat"), res.flat(), null);
        writeMetric(w.key("hnsw"), res.hnsw(), exactIds);
        writeMetric(w.key("pqRerank"), res.pqRerank(), exactIds);
        writeMetric(w.key("pqCodesOnly"), res.pqCodesOnly(), exactIds);
        return w.end('}').toString();
    }

    private boolean validatePostSecurity(HttpExchange ex) throws IOException {
        String origin = ex.getRequestHeaders().getFirst("Origin");
        if (origin != null && !isAllowedAuthority(origin, "http://")) {
            sendError(ex, 403, "Forbidden Origin", false);
            return false;
        }
        String sent = ex.getRequestHeaders().getFirst("X-Strata-Token");
        if (sent == null || !sent.equals(token)) {
            sendError(ex, 403, "Missing or invalid X-Strata-Token", false);
            return false;
        }
        String ct = ex.getRequestHeaders().getFirst("Content-Type");
        String ctNorm = ct == null ? "" : ct.trim().toLowerCase(Locale.ROOT);
        if (!ctNorm.equals("application/json") && !ctNorm.startsWith("application/json;")) {
            sendError(ex, 415, "Content-Type must be application/json", false);
            return false;
        }
        try (InputStream in = ex.getRequestBody()) {
            byte[] body = in.readNBytes(MAX_POST_BYTES + 1);
            if (body.length > MAX_POST_BYTES) {
                sendError(ex, 413, "Request body exceeds " + MAX_POST_BYTES + " bytes", false);
                return false;
            }
            String text = new String(body, StandardCharsets.UTF_8).trim();
            if (!text.isEmpty() && !"{}".equals(text)) {
                sendError(ex, 400, "POST body must be empty or {}", false);
                return false;
            }
        }
        return true;
    }

    private boolean isAllowedAuthority(String value, String prefix) {
        if (value == null) {
            return false;
        }
        String lower = value.toLowerCase(Locale.ROOT);
        return lower.equals(prefix + "127.0.0.1:" + boundPort) || lower.equals(prefix + "localhost:" + boundPort);
    }

    private static boolean hasTraversal(String rawPath) {
        String lower = rawPath.toLowerCase(Locale.ROOT);
        return lower.contains("..") || lower.contains("%2e") || lower.contains("\\") || lower.contains("%5c") || lower.contains("%00");
    }

    private static String formatStatus(DemoEngine.StatusView s) {
        return new JsonWriter().begin('{')
            .kv("ready", s.ready()).kv("phase", s.phase().name())
            .kv("phaseElapsedMs", s.phaseElapsedMs()).kv("totalElapsedMs", s.totalElapsedMs())
            .kv("n", s.n()).kv("trainSize", s.trainSize()).kv("quickMode", s.quickMode())
            .kv("queryCount", s.queryCount()).kv("simdBits", s.simdBits())
            .kv("maxHeapMiB", s.maxHeapMiB()).kv("error", s.error()).end('}').toString();
    }

    private static String formatStats(DemoEngine.StatsView s) {
        return new JsonWriter().begin('{')
            .kv("n", s.n()).kv("dim", s.dim()).kv("quickMode", s.quickMode()).kv("trainSize", s.trainSize())
            .kv("flatStoredBytes", s.flatStoredBytes()).kv("hnswRawStoredBytes", s.hnswRawStoredBytes())
            .kv("pqStoredCodeBytes", s.pqStoredCodeBytes()).kv("pqAllocCodeBytes", s.pqAllocCodeBytes())
            .kv("pqCodebookBytes", s.pqCodebookBytes()).kv("pqOriginalsTotalBytes", s.pqOriginalsTotalBytes())
            .kv("evalQueries", s.evalQueries()).kv("pqRerankRecall", s.pqRerankRecall())
            .kv("pqCodesOnlyRecall", s.pqCodesOnlyRecall()).kv("codesOnlyEncodeMs", s.codesOnlyEncodeMs())
            .end('}').toString();
    }

    private void writeMetric(JsonWriter w, DemoEngine.SearchMetric m, Set<Long> exactIds) {
        w.begin('{').kv("medianMs", m.medianMs()).kv("minMs", m.minMs())
            .kv("maxMs", m.maxMs()).kv("recallAtK", m.recallAtK()).key("results").begin('[');
        for (SearchResult sr : m.results()) {
            w.begin('{').kv("id", sr.pointId()).kv("score", sr.score());
            if (exactIds != null) {
                w.kv("differsFromExact", !exactIds.contains(sr.pointId()));
            }
            float[] pt = engine.projectPoint(sr.pointId());
            if (pt != null) {
                writePoint2D(w.key("pca"), pt);
            }
            w.end('}');
        }
        w.end(']').end('}');
    }

    private static String formatPca(PcaProjector p) {
        JsonWriter w = new JsonWriter().begin('{')
            .kv("sampleCount", p.samplePoints().length).kv("totalBaseCount", p.totalBaseCount())
            .kv("explainedNote", "PCA onto 2 dimensions discards remaining variance; screen distances are approximate.")
            .key("points").begin('[');
        for (float[] pt : p.samplePoints()) {
            writePoint2D(w, pt);
        }
        return w.end(']').end('}').toString();
    }

    private static void writePoint2D(JsonWriter w, float[] pt) {
        w.begin('[').num(pt[0]).num(pt[1]).end(']');
    }

    private static String formatLabState(DurabilityLabService.LabState s) {
        JsonWriter w = new JsonWriter().begin('{')
            .kv("phase", s.phase().name()).kv("badge", s.badge()).kv("tempDirName", s.tempDirName())
            .kv("active", s.active()).kv("size", s.size()).kv("segmentCount", s.segmentCount())
            .kv("checkpointLsn", s.checkpointLsn()).kv("manifestGeneration", s.manifestGeneration())
            .kv("openedReplayedRecords", s.openedReplayedRecords()).kv("walBytes", s.walBytes())
            .kv("tornTailBytesCut", s.tornTailBytesCut()).kv("lastAcked", s.lastAcked())
            .kv("lastRecoveredOps", s.lastRecoveredOps()).kv("lastOp", s.lastOp())
            .kv("error", s.error()).key("events").begin('[');
        for (String ev : s.events()) {
            w.str(ev);
        }
        return w.end(']').end('}').toString();
    }

    private void sendError(HttpExchange ex, int code, String message, boolean includeReadyFalse) throws IOException {
        JsonWriter w = new JsonWriter().begin('{')
            .kv("error", message == null ? "" : message).kv("code", code).kv("phase", engine.status().phase().name());
        if (includeReadyFalse) {
            w.kv("ready", false);
        }
        sendJson(ex, code, w.end('}').toString());
    }

    private static void sendJson(HttpExchange ex, int code, String json) throws IOException {
        if (json == null) {
            return;
        }
        sendBytes(ex, code, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendBytes(HttpExchange ex, int code, String contentType, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.sendResponseHeaders(code, body.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(body);
        }
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return Map.of();
        }
        HashMap<String, String> out = new HashMap<>();
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            out.put(eq < 0 ? pair : pair.substring(0, eq), eq < 0 ? "" : pair.substring(eq + 1));
        }
        return out;
    }

    private static int parseInt(String raw, String name) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer for parameter '" + name + "': " + raw);
        }
    }

    private static byte[] loadResource(String path) throws IOException {
        try (InputStream in = DemoHttpServer.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new IOException("Missing classpath resource: " + path);
            }
            return in.readAllBytes();
        }
    }
}
