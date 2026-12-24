package tech.pujit.strata.demo;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** CLI entry point for the STRATA Stage 5 live demonstration dashboard server. */
public final class DemoMain {

    public record CliConfig(Path dataDir, int n, int trainSize, boolean quickMode, int port) {}

    private DemoMain() {}

    public static void main(String[] args) {
        try {
            CliConfig cfg = parseArgs(args);
            validateDataDir(cfg.dataDir());
            DemoEngine engine = new DemoEngine(cfg.n(), cfg.trainSize(), cfg.quickMode());
            DurabilityLabService lab = new DurabilityLabService();
            DemoHttpServer server = new DemoHttpServer(engine, lab, cfg.port());
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                server.close();
                lab.close();
                engine.close();
            }, "strata-demo-shutdown"));
            server.start();
            engine.startAsync(DemoEngine.siftLoader(cfg.dataDir(), cfg.n(), cfg.trainSize(), 100));
            System.out.println("STRATA Live Demo running at http://127.0.0.1:" + server.port() + "/");
        } catch (IOException | IllegalArgumentException e) {
            System.err.println("STRATA startup failed: " + e.getMessage());
            System.exit(1);
        }
    }

    static CliConfig parseArgs(String[] args) {
        Path dataDir = null;
        Integer explicitN = null;
        boolean quick = false;
        int port = 8080;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--data" -> dataDir = Path.of(requireValue(args, ++i, "--data"));
                case "--n" -> explicitN = parseIntMin(requireValue(args, ++i, "--n"), "--n", 1);
                case "--quick" -> quick = true;
                case "--port" -> port = parseIntMin(requireValue(args, ++i, "--port"), "--port", 0);
                default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
            }
        }
        if (dataDir == null || port > 65535) {
            throw new IllegalArgumentException(dataDir == null ? "Missing --data <dir>" : "Invalid --port: " + port);
        }
        int finalN = explicitN != null ? explicitN : (quick ? 20_000 : 100_000);
        return new CliConfig(dataDir, finalN, quick ? 20_000 : 100_000, quick, port);
    }

    static void validateDataDir(Path dataDir) throws IOException {
        if (!Files.isDirectory(dataDir)) {
            throw new IOException("Data directory does not exist: " + dataDir);
        }
        for (String name : new String[]{"sift_base.fvecs", "sift_query.fvecs", "sift_learn.fvecs"}) {
            if (!Files.isRegularFile(dataDir.resolve(name))) {
                throw new IOException("Missing required dataset file: " + dataDir.resolve(name));
            }
        }
    }

    private static String requireValue(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[idx];
    }

    private static int parseIntMin(String raw, String flag, int min) {
        try {
            int v = Integer.parseInt(raw);
            if (v >= min) {
                return v;
            }
        } catch (NumberFormatException ignored) {
        }
        throw new IllegalArgumentException(flag + " must be an integer >= " + min + ": " + raw);
    }
}
