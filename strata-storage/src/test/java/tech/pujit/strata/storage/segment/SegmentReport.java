package tech.pujit.strata.storage.segment;

import jdk.incubator.vector.FloatVector;
import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.storage.manifest.StorageManifest;
import tech.pujit.strata.storage.manifest.StorageManifest.SegmentEntry;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Random;

/** Benchmark harness for Stage 4b segmented durable index (outside JUnit). */
public final class SegmentReport {

    private static final int DIM = 128;
    private static final int N = 100_000;
    private static final int QUERIES = 1_000;

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("strata-seg-report-");
        try {
            Runtime rt = Runtime.getRuntime();
            System.out.printf("ENV simdBits=%d maxHeapMiB=%d%n", FloatVector.SPECIES_PREFERRED.vectorBitSize(), rt.maxMemory() >> 20);
            Random rng = new Random(42L);
            float[][] queries = new float[QUERIES][];
            for (int i = 0; i < QUERIES; i++) {
                queries[i] = vec(rng);
            }

            Path walDir = root.resolve("wal");
            rng.setSeed(1337L);
            try (var idx = SegmentedDurableIndex.open(walDir, DIM, DistanceFunction.EUCLIDEAN, false, 0)) {
                add(idx, 0L, N, rng);
            }
            long t0 = System.nanoTime();
            try (var idx = SegmentedDurableIndex.open(walDir, DIM, DistanceFunction.EUCLIDEAN, false, 0)) {
                System.out.printf("OPEN_WAL_100K_MS=%.2f%n", (System.nanoTime() - t0) / 1e6);
                long ts = System.nanoTime();
                idx.seal();
                System.out.printf("SEAL_100K_MS=%.2f%n", (System.nanoTime() - ts) / 1e6);
            }
            SegmentEntry se = StorageManifest.read(walDir.resolve(StorageManifest.FILE_NAME)).segments().getFirst();
            long tc = System.nanoTime();
            try (var seg = SealedSegment.openAndVerify(walDir.resolve(se.fileName()), DIM, se.fileSize(), se.crc32())) {
                System.out.printf("CRC_VERIFY_100K_MS=%.2f segEntries=%d%n", (System.nanoTime() - tc) / 1e6, seg.entryCount());
            }
            System.gc();
            long heapBefore = rt.totalMemory() - rt.freeMemory();
            try (var idx = SegmentedDurableIndex.open(walDir, DIM, DistanceFunction.EUCLIDEAN, false, 0)) {
                System.gc();
                System.out.printf("DISK_BYTES seg=%d mf=%d wal=%d HEAP_100K_BYTES=%d size=%d%n", se.fileSize(), Files.size(walDir.resolve(StorageManifest.FILE_NAME)), Files.size(walDir.resolve("wal-000002.log")), Math.max(0L, (rt.totalMemory() - rt.freeMemory()) - heapBefore), idx.size());
                timeSearch(idx, 1, queries);
            }

            Path splitDir = root.resolve("split");
            rng.setSeed(1337L);
            try (var idx = SegmentedDurableIndex.open(splitDir, DIM, DistanceFunction.EUCLIDEAN, false, 0)) {
                add(idx, 0L, 90_000, rng);
                idx.seal();
                add(idx, 90_000L, 10_000, rng);
            }
            long tsp = System.nanoTime();
            try (var idx = SegmentedDurableIndex.open(splitDir, DIM, DistanceFunction.EUCLIDEAN, false, 0)) {
                System.out.printf("OPEN_90K_10K_MS=%.2f size=%d%n", (System.nanoTime() - tsp) / 1e6, idx.size());
            }

            for (int segs : new int[]{4, 16, 64}) {
                Path d = root.resolve("s-" + segs);
                rng.setSeed(1337L);
                try (var idx = SegmentedDurableIndex.open(d, DIM, DistanceFunction.EUCLIDEAN, false, 0)) {
                    long id = 0L;
                    for (int s = 0; s < segs; s++) {
                        int batch = N / segs + (s < N % segs ? 1 : 0);
                        add(idx, id, batch, rng);
                        id += batch;
                        idx.seal();
                    }
                }
                try (var idx = SegmentedDurableIndex.open(d, DIM, DistanceFunction.EUCLIDEAN, false, 0)) {
                    timeSearch(idx, segs, queries);
                }
            }
        } finally {
            try (var s = Files.walk(root)) {
                for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }

    private static void timeSearch(SegmentedDurableIndex idx, int segs, float[][] queries) {
        long sink = 0L;
        for (int i = 0; i < 100; i++) {
            sink += idx.search(queries[i], 10).getFirst().pointId();
        }
        long t0 = System.nanoTime();
        for (int i = 0; i < QUERIES; i++) {
            sink += idx.search(queries[i], 10).getFirst().pointId();
        }
        long ns = System.nanoTime() - t0;
        System.out.printf("SEARCH segs=%d meanMs=%.4f totalMs=%.2f sink=%d%n", segs, (ns / 1e6) / QUERIES, ns / 1e6, sink);
    }

    private static void add(SegmentedDurableIndex idx, long startId, int count, Random rng) {
        for (int i = 0; i < count; i++) {
            idx.add(startId + i, vec(rng));
        }
    }

    private static float[] vec(Random rng) {
        float[] v = new float[DIM];
        for (int d = 0; d < DIM; d++) {
            v[d] = rng.nextFloat();
        }
        return v;
    }
}
