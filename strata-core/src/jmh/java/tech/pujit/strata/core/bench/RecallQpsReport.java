package tech.pujit.strata.core.bench;

import jdk.incubator.vector.FloatVector;
import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.eval.RecallMetrics;
import tech.pujit.strata.core.index.SearchResult;
import tech.pujit.strata.core.index.flat.FlatIndex;
import tech.pujit.strata.core.index.hnsw.HnswIndex;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Single-threaded recall-vs-QPS report comparing {@link HnswIndex} against {@link FlatIndex}.
 * Args: [m efConstruction numVectors numQueries dim seed mode] (defaults: 16 200 100000 1000 128 42 uniform).
 *
 * <p>Run command (outside OneDrive after {@code .\gradlew.bat :strata-core:jmhJar}):
 * {@code java --add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED -Xmx1g -cp strata-core-0.1.0-jmh.jar tech.pujit.strata.core.bench.RecallQpsReport}
 */
public final class RecallQpsReport {

    private static final int TOP_K = 10;
    private static final int[] EF_SEARCH_VALUES = {16, 32, 64, 128, 256};

    private RecallQpsReport() {
    }

    public static void main(String[] args) {
        int m = args.length > 0 ? Integer.parseInt(args[0]) : 16;
        int efConstruction = args.length > 1 ? Integer.parseInt(args[1]) : 200;
        int numVectors = args.length > 2 ? Integer.parseInt(args[2]) : 100_000;
        int numQueries = args.length > 3 ? Integer.parseInt(args[3]) : 1_000;
        int dim = args.length > 4 ? Integer.parseInt(args[4]) : 128;
        long seed = args.length > 5 ? Long.parseLong(args[5]) : 42L;
        String mode = args.length > 6 ? args[6] : "uniform";

        if (m < 2 || efConstruction < m || numVectors <= 0 || numQueries <= 0 || dim <= 0) {
            throw new IllegalArgumentException("Invalid RecallQpsReport arguments");
        }
        if (!mode.equals("uniform") && !mode.equals("clustered")) {
            throw new IllegalArgumentException("Unsupported dataset mode: " + mode);
        }
        Random random = new Random(seed);
        float[][] base;
        float[][] queries;
        if (mode.equals("clustered")) {
            float[][] centers = generateGaussian(random, 100, dim, 1.0f);
            base = sampleMixture(random, centers, numVectors, dim, 0.25f);
            queries = sampleMixture(random, centers, numQueries, dim, 0.25f);
        } else {
            base = generateVectors(random, numVectors, dim);
            queries = generateVectors(random, numQueries, dim);
        }

        try (FlatIndex flat = new FlatIndex(dim, DistanceFunction.EUCLIDEAN);
             HnswIndex hnsw = new HnswIndex(dim, DistanceFunction.EUCLIDEAN, m, efConstruction, 64, seed)) {
            for (int i = 0; i < numVectors; i++) {
                flat.add(i, base[i]);
            }
            long buildStart = System.nanoTime();
            for (int i = 0; i < numVectors; i++) {
                hnsw.add(i, base[i]);
            }
            double buildMs = (System.nanoTime() - buildStart) / 1e6;
            base = null; // allow GC before timed queries

            int flatWarmup = Math.min(100, numQueries);
            long sink = 0L;
            for (int q = 0; q < flatWarmup; q++) {
                List<SearchResult> w = flat.search(queries[q], TOP_K);
                if (!w.isEmpty()) {
                    sink ^= w.get(0).pointId();
                }
            }

            List<List<SearchResult>> exact = new ArrayList<>(numQueries);
            long flatStart = System.nanoTime();
            for (int q = 0; q < numQueries; q++) {
                List<SearchResult> res = flat.search(queries[q], TOP_K);
                exact.add(res);
                if (!res.isEmpty()) {
                    sink ^= res.get(0).pointId();
                }
            }
            long flatNanos = System.nanoTime() - flatStart;
            double flatQps = numQueries * 1e9 / flatNanos;
            double flatMeanMs = flatNanos / (numQueries * 1e6);

            String datasetDesc = mode.equals("clustered")
                ? "Synthetic clustered Gaussian mixture (100 clusters, intraStd=0.25, NOT SIFT1M)"
                : "Synthetic uniform float[-1,1] (NOT real embeddings)";
            System.out.printf(Locale.ROOT,
                "Dataset: %s | N=%d, dim=%d, queries=%d, seed=%d%n",
                datasetDesc, numVectors, dim, numQueries, seed);
            System.out.printf(Locale.ROOT,
                "Config: distance=EUCLIDEAN, M=%d, efConstruction=%d, topK=%d, SIMD=%d-bit%n",
                m, efConstruction, TOP_K, FloatVector.SPECIES_PREFERRED.vectorBitSize());
            System.out.printf(Locale.ROOT,
                "HNSW build: %.2f ms | FlatIndex QPS: %.2f | FlatIndex Mean: %.4f ms%n%n",
                buildMs, flatQps, flatMeanMs);
            System.out.println("| efSearch | Recall@10 (tie-aware) | Recall@10 (plain) | HNSW QPS | Mean Latency (ms) | Speedup vs Flat |");
            System.out.println("|---:|---:|---:|---:|---:|---:|");

            List<List<SearchResult>> actual = new ArrayList<>(numQueries);
            for (int ef : EF_SEARCH_VALUES) {
                for (int q = 0; q < numQueries; q++) {
                    List<SearchResult> w = hnsw.search(queries[q], TOP_K, ef);
                    if (!w.isEmpty()) {
                        sink ^= w.get(0).pointId();
                    }
                }
                actual.clear();
                long start = System.nanoTime();
                for (int q = 0; q < numQueries; q++) {
                    List<SearchResult> res = hnsw.search(queries[q], TOP_K, ef);
                    actual.add(res);
                    if (!res.isEmpty()) {
                        sink ^= res.get(0).pointId();
                    }
                }
                long elapsed = System.nanoTime() - start;
                double tieRecallSum = 0.0;
                double plainRecallSum = 0.0;
                for (int q = 0; q < numQueries; q++) {
                    List<SearchResult> exp = exact.get(q);
                    // Euclidean differential bound: 1e-4 * max(1.0, |kthScore|)
                    double tol = exp.isEmpty() ? 1e-4 : 1e-4 * Math.max(1.0, Math.abs(exp.get(exp.size() - 1).score()));
                    tieRecallSum += RecallMetrics.recallAtKTieAware(exp, actual.get(q), TOP_K, tol);
                    plainRecallSum += RecallMetrics.recallAtK(exp, actual.get(q), TOP_K);
                }
                double meanTieRecall = tieRecallSum / numQueries;
                double meanPlainRecall = plainRecallSum / numQueries;
                double qps = numQueries * 1e9 / elapsed;
                double meanMs = elapsed / (numQueries * 1e6);
                System.out.printf(Locale.ROOT, "| %d | %.4f | %.4f | %.2f | %.4f | %.2fx |%n",
                    ef, meanTieRecall, meanPlainRecall, qps, meanMs, qps / flatQps);
            }
            System.out.println("\nChecksum: " + sink);
        }
    }

    private static float[][] generateVectors(Random random, int count, int dim) {
        float[][] out = new float[count][dim];
        for (int i = 0; i < count; i++) {
            float[] v = out[i];
            for (int d = 0; d < dim; d++) {
                v[d] = random.nextFloat() * 2.0f - 1.0f;
            }
        }
        return out;
    }

    private static float[][] generateGaussian(Random random, int count, int dim, float std) {
        float[][] out = new float[count][dim];
        for (int i = 0; i < count; i++) {
            for (int d = 0; d < dim; d++) {
                out[i][d] = (float) (random.nextGaussian() * std);
            }
        }
        return out;
    }

    private static float[][] sampleMixture(Random random, float[][] centers, int count, int dim, float intraStd) {
        float[][] out = new float[count][dim];
        for (int i = 0; i < count; i++) {
            float[] center = centers[random.nextInt(centers.length)];
            for (int d = 0; d < dim; d++) {
                out[i][d] = center[d] + (float) (random.nextGaussian() * intraStd);
            }
        }
        return out;
    }
}
