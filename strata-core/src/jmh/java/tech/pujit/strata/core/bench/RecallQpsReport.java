package tech.pujit.strata.core.bench;

import jdk.incubator.vector.FloatVector;
import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.distance.VectorDistance;
import tech.pujit.strata.core.eval.RecallMetrics;
import tech.pujit.strata.core.index.SearchResult;
import tech.pujit.strata.core.index.flat.FlatIndex;
import tech.pujit.strata.core.index.hnsw.HnswIndex;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Single-threaded recall-vs-QPS report comparing {@link HnswIndex} against {@link FlatIndex}.
 * Args: [m efConstruction numVectors numQueries dim seed mode siftDir]
 */
public final class RecallQpsReport {

    private static final int TOP_K = 10;
    private static final int[] EF_SEARCH_VALUES = {16, 32, 64, 128, 256};

    private RecallQpsReport() {
    }

    public static void main(String[] args) throws Exception {
        int m = args.length > 0 ? Integer.parseInt(args[0]) : 16;
        int efConstruction = args.length > 1 ? Integer.parseInt(args[1]) : 200;
        int numVectors = args.length > 2 ? Integer.parseInt(args[2]) : 100_000;
        int numQueries = args.length > 3 ? Integer.parseInt(args[3]) : 1_000;
        int dim = args.length > 4 ? Integer.parseInt(args[4]) : 128;
        long seed = args.length > 5 ? Long.parseLong(args[5]) : 42L;
        String mode = args.length > 6 ? args[6] : "uniform";
        Path siftDir = Path.of(args.length > 7 ? args[7] : "C:\\data\\sift\\sift");

        if (m < 2 || efConstruction < m || numVectors <= 0 || numQueries <= 0 || dim <= 0) {
            throw new IllegalArgumentException("Invalid RecallQpsReport arguments");
        }
        if (!mode.equals("uniform") && !mode.equals("clustered") && !mode.equals("sift")) {
            throw new IllegalArgumentException("Unsupported dataset mode: " + mode);
        }

        boolean isSift = mode.equals("sift");
        boolean useIvecsGt = isSift && numVectors == 1_000_000;
        float[][] base = null;
        float[][] queries;
        Path basePath = siftDir.resolve("sift_base.fvecs");
        if (isSift) {
            queries = FvecsReader.readFloatVectors(siftDir.resolve("sift_query.fvecs"), numQueries);
            if (queries[0].length != dim) {
                throw new IllegalArgumentException("SIFT query dim mismatch: expected " + dim + ", got " + queries[0].length);
            }
        } else {
            Random random = new Random(seed);
            if (mode.equals("clustered")) {
                float[][] centers = generateVectors(random, 100, dim, false, 1.0f);
                base = sampleMixture(random, centers, numVectors, dim, 0.25f);
                queries = sampleMixture(random, centers, numQueries, dim, 0.25f);
            } else {
                base = generateVectors(random, numVectors, dim, true, 1.0f);
                queries = generateVectors(random, numQueries, dim, true, 1.0f);
            }
        }

        long sink = 0L;
        List<List<SearchResult>> exact = new ArrayList<>(numQueries);
        double flatQps;
        double flatMeanMs;
        try (FlatIndex flat = new FlatIndex(dim, DistanceFunction.EUCLIDEAN)) {
            if (base != null) {
                for (int i = 0; i < numVectors; i++) flat.add(i, base[i]);
            } else if (FvecsReader.streamFloatVectors(basePath, numVectors, (vec, idx) -> flat.add(idx, vec)) != dim) {
                throw new IllegalArgumentException("SIFT base dim mismatch");
            }
            for (int q = 0; q < Math.min(100, numQueries); q++) {
                List<SearchResult> w = flat.search(queries[q], TOP_K);
                if (!w.isEmpty()) sink ^= w.get(0).pointId();
            }
            long flatStart = System.nanoTime();
            for (int q = 0; q < numQueries; q++) {
                List<SearchResult> res = flat.search(queries[q], TOP_K);
                if (!useIvecsGt) exact.add(res);
                if (!res.isEmpty()) sink ^= res.get(0).pointId();
            }
            long flatNanos = System.nanoTime() - flatStart;
            flatQps = numQueries * 1e9 / flatNanos;
            flatMeanMs = flatNanos / (numQueries * 1e6);
        } // flat.close() frees off-heap arena before building HnswIndex

        int[][] gtIds = useIvecsGt ? FvecsReader.readIntVectors(siftDir.resolve("sift_groundtruth.ivecs"), numQueries) : null;
        Map<Integer, List<Integer>> gtLookup = useIvecsGt ? indexGtTargets(gtIds, numVectors) : Map.of();
        float[][] gtScores = useIvecsGt ? new float[numQueries][TOP_K] : null;

        try (HnswIndex hnsw = new HnswIndex(dim, DistanceFunction.EUCLIDEAN, m, efConstruction, 64, seed)) {
            long buildStart = System.nanoTime();
            if (isSift) {
                FvecsReader.streamFloatVectors(basePath, numVectors, (vec, idx) -> {
                    hnsw.add(idx, vec);
                    List<Integer> qs = gtLookup.get(idx);
                    if (qs != null) {
                        for (int q : qs) {
                            for (int r = 0; r < TOP_K; r++) {
                                if (gtIds[q][r] == idx) gtScores[q][r] = VectorDistance.compute(DistanceFunction.EUCLIDEAN, vec, queries[q]);
                            }
                        }
                    }
                });
            } else {
                for (int i = 0; i < numVectors; i++) hnsw.add(i, base[i]);
                base = null;
            }
            double buildMs = (System.nanoTime() - buildStart) / 1e6;
            if (useIvecsGt) {
                for (int q = 0; q < numQueries; q++) {
                    List<SearchResult> row = new ArrayList<>(TOP_K);
                    for (int r = 0; r < TOP_K; r++) row.add(new SearchResult(gtIds[q][r], gtScores[q][r]));
                    Collections.sort(row);
                    exact.add(row);
                }
            }

            String datasetDesc = isSift
                ? (useIvecsGt ? "SIFT1M real vectors (sift_groundtruth.ivecs top-10 ref)" : "SIFT1M real prefix subset (FlatIndex exact top-10 ref)")
                : (mode.equals("clustered")
                    ? "Synthetic clustered Gaussian mixture (100 clusters, intraStd=0.25, NOT SIFT1M)"
                    : "Synthetic uniform float[-1,1] (NOT real embeddings)");
            System.out.printf(Locale.ROOT,
                "Dataset: %s | N=%d, dim=%d, queries=%d, seed=%d%n",
                datasetDesc, numVectors, dim, numQueries, seed);
            System.out.printf(Locale.ROOT,
                "Config: distance=EUCLIDEAN, M=%d, efConstruction=%d, topK=%d, SIMD=%d-bit, maxHeapMiB=%d%n",
                m, efConstruction, TOP_K, FloatVector.SPECIES_PREFERRED.vectorBitSize(),
                Math.round(Runtime.getRuntime().maxMemory() / (1024.0 * 1024.0)));
            System.out.printf(Locale.ROOT,
                "HNSW build: %.2f ms | FlatIndex QPS: %.2f | FlatIndex Mean: %.4f ms%n%n",
                buildMs, flatQps, flatMeanMs);
            System.out.println("| efSearch | Recall@10 (tie-aware) | Recall@10 (plain) | HNSW QPS | Mean Latency (ms) | Speedup vs Flat |");
            System.out.println("|---:|---:|---:|---:|---:|---:|");

            List<List<SearchResult>> actual = new ArrayList<>(numQueries);
            for (int ef : EF_SEARCH_VALUES) {
                for (int q = 0; q < numQueries; q++) {
                    List<SearchResult> w = hnsw.search(queries[q], TOP_K, ef);
                    if (!w.isEmpty()) sink ^= w.get(0).pointId();
                }
                actual.clear();
                long start = System.nanoTime();
                for (int q = 0; q < numQueries; q++) {
                    List<SearchResult> res = hnsw.search(queries[q], TOP_K, ef);
                    actual.add(res);
                    if (!res.isEmpty()) sink ^= res.get(0).pointId();
                }
                long elapsed = System.nanoTime() - start;
                double tieRecallSum = 0.0, plainRecallSum = 0.0;
                for (int q = 0; q < numQueries; q++) {
                    List<SearchResult> exp = exact.get(q);
                    double tol = exp.isEmpty() ? 1e-4 : 1e-4 * Math.max(1.0, Math.abs(exp.get(exp.size() - 1).score()));
                    tieRecallSum += RecallMetrics.recallAtKTieAware(exp, actual.get(q), TOP_K, tol);
                    plainRecallSum += RecallMetrics.recallAtK(exp, actual.get(q), TOP_K);
                }
                double qps = numQueries * 1e9 / elapsed;
                System.out.printf(Locale.ROOT, "| %d | %.4f | %.4f | %.2f | %.4f | %.2fx |%n",
                    ef, tieRecallSum / numQueries, plainRecallSum / numQueries, qps, elapsed / (numQueries * 1e6), qps / flatQps);
            }
            System.out.println("\nChecksum: " + sink);
        }
    }

    private static Map<Integer, List<Integer>> indexGtTargets(int[][] gtIds, int numVectors) {
        Map<Integer, List<Integer>> byId = new HashMap<>();
        for (int q = 0; q < gtIds.length; q++) {
            if (gtIds[q].length < TOP_K) throw new IllegalArgumentException("Groundtruth dim < topK: " + gtIds[q].length);
            for (int r = 0; r < TOP_K; r++) {
                int id = gtIds[q][r];
                if (id < 0 || id >= numVectors) throw new IllegalArgumentException("GT ID out of bounds: " + id);
                byId.computeIfAbsent(id, unused -> new ArrayList<>(1)).add(q);
            }
        }
        return byId;
    }

    private static float[][] generateVectors(Random random, int count, int dim, boolean uniform, float std) {
        float[][] out = new float[count][dim];
        for (int i = 0; i < count; i++) {
            for (int d = 0; d < dim; d++) {
                out[i][d] = uniform ? random.nextFloat() * 2.0f - 1.0f : (float) (random.nextGaussian() * std);
            }
        }
        return out;
    }

    private static float[][] sampleMixture(Random random, float[][] centers, int count, int dim, float intraStd) {
        float[][] out = new float[count][dim];
        for (int i = 0; i < count; i++) {
            float[] center = centers[random.nextInt(centers.length)];
            for (int d = 0; d < dim; d++) out[i][d] = center[d] + (float) (random.nextGaussian() * intraStd);
        }
        return out;
    }
}
