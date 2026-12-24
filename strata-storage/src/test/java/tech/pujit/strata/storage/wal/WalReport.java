package tech.pujit.strata.storage.wal;

import jdk.incubator.vector.FloatVector;
import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.index.flat.FlatIndex;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Random;
import java.util.stream.Stream;

/**
 * Standalone Stage 4a WAL throughput and 100k-record replay benchmark harness.
 * Intended to be invoked directly outside OneDrive with -Xmx1g.
 */
public final class WalReport {

    private static final int DIM = 128;

    public static void main(String[] args) throws Exception {
        int syncOps = args.length > 0 ? Integer.parseInt(args[0]) : 500;
        int unsyncedOps = args.length > 1 ? Integer.parseInt(args[1]) : 100_000;
        Path dir = Files.createTempDirectory("strata-wal-bench-");
        try {
            long maxMiB = Runtime.getRuntime().maxMemory() / (1024L * 1024L);
            System.out.printf("ENV simdBits=%d maxHeapMiB=%d%n", FloatVector.SPECIES_PREFERRED.vectorBitSize(), maxMiB);
            float[] vec = fixedVector();
            warmup(dir.resolve("warm.wal"), vec);
            measureSyncTrue(dir.resolve("sync.wal"), vec, syncOps);
            measureDeleteSize(dir.resolve("del.wal"));
            measureUnsyncedAndReplay(dir.resolve("batch.wal"), vec, unsyncedOps);
        } finally {
            deleteDir(dir);
        }
    }

    private static void warmup(Path p, float[] vec) throws IOException {
        try (WalWriter w = new WalWriter(p, false)) {
            for (int i = 0; i < 1000; i++) {
                w.appendUpsert(i, vec);
            }
            w.sync();
        }
        try (FlatIndex idx = new FlatIndex(DIM, DistanceFunction.EUCLIDEAN)) {
            WalRecovery.recover(p, idx);
        }
    }

    private static void measureSyncTrue(Path p, float[] vec, int count) throws IOException {
        long t0 = System.nanoTime();
        try (WalWriter w = new WalWriter(p, true)) {
            for (int i = 0; i < count; i++) {
                w.appendUpsert(i, vec);
            }
        }
        double ms = (System.nanoTime() - t0) / 1e6;
        long bytes = Files.size(p);
        double bpr = (double) (bytes - WalWriter.HEADER_BYTES) / count;
        System.out.printf("SYNC_TRUE ops=%d ms=%.2f opsPerSec=%.2f fileBytes=%d bytesPerUpsert=%.2f%n", count, ms, count * 1000.0 / ms, bytes, bpr);
    }

    private static void measureDeleteSize(Path p) throws IOException {
        try (WalWriter w = new WalWriter(p, false)) {
            for (int i = 0; i < 100; i++) {
                w.appendDelete(i);
            }
            w.sync();
        }
        long bytes = Files.size(p);
        System.out.printf("DELETE_SIZE ops=100 fileBytes=%d bytesPerDelete=%.2f%n", bytes, (double) (bytes - 8L) / 100.0);
    }

    private static void measureUnsyncedAndReplay(Path p, float[] vec, int count) throws IOException {
        long t0 = System.nanoTime();
        try (WalWriter w = new WalWriter(p, false)) {
            for (int i = 0; i < count; i++) {
                w.appendUpsert(i, vec);
            }
            w.sync();
        }
        double appendMs = (System.nanoTime() - t0) / 1e6;
        long bytes = Files.size(p);
        double bpr = (double) (bytes - WalWriter.HEADER_BYTES) / count;
        long r0 = System.nanoTime();
        WalRecovery.RecoveryResult rec;
        try (FlatIndex idx = new FlatIndex(DIM, DistanceFunction.EUCLIDEAN)) {
            rec = WalRecovery.recover(p, idx);
        }
        double replayMs = (System.nanoTime() - r0) / 1e6;
        System.out.printf("SYNC_FALSE ops=%d ms=%.2f opsPerSec=%.2f fileBytes=%d bytesPerUpsert=%.2f%n", count, appendMs, count * 1000.0 / appendMs, bytes, bpr);
        System.out.printf("REPLAY records=%d replayMs=%.2f recordsPerSec=%.2f%n", rec.recordsReplayed(), replayMs, rec.recordsReplayed() * 1000.0 / replayMs);
    }

    private static float[] fixedVector() {
        Random rng = new Random(42L);
        float[] v = new float[DIM];
        for (int i = 0; i < DIM; i++) {
            v[i] = rng.nextFloat();
        }
        return v;
    }

    private static void deleteDir(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}
