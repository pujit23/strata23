package tech.pujit.strata.core.bench;

import jdk.incubator.vector.FloatVector;
import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.eval.RecallMetrics;
import tech.pujit.strata.core.index.SearchResult;
import tech.pujit.strata.core.index.flat.FlatIndex;
import tech.pujit.strata.core.index.pq.PqFlatIndex;
import tech.pujit.strata.core.quantize.ProductQuantizer;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * Single-threaded PQ evaluation report on real SIFT vectors against a {@link FlatIndex} oracle.
 * Args: [numVectors numQueries trainSize seed siftDir subvectorsCsv rCsv]
 */
public final class PqReport {
    private static final int TOP_K = 10;
    private PqReport() { }
    public static void main(String[] args) throws Exception {
        int numVectors = args.length > 0 ? Integer.parseInt(args[0]) : 100_000;
        int numQueries = args.length > 1 ? Integer.parseInt(args[1]) : 1_000;
        int trainSize = args.length > 2 ? Integer.parseInt(args[2]) : 100_000;
        long seed = args.length > 3 ? Long.parseLong(args[3]) : 42L;
        Path siftDir = Path.of(args.length > 4 ? args[4] : "C:\\data\\sift\\sift");
        int[] subvectorsList = parseCsv(args.length > 5 ? args[5] : "8,16,32", 1);
        int[] rValues = parseCsv(args.length > 6 ? args[6] : "0,10,50,100,200", 0);
        if (numVectors <= 0 || numQueries <= 0 || trainSize < ProductQuantizer.CENTROIDS) {
            throw new IllegalArgumentException("Invalid vector/query/trainSize arguments");
        }
        boolean needRerank = Arrays.stream(rValues).anyMatch(r -> r > 0);
        Path basePath = siftDir.resolve("sift_base.fvecs");
        Path learnPath = siftDir.resolve("sift_learn.fvecs");
        float[][] queries = FvecsReader.readFloatVectors(siftDir.resolve("sift_query.fvecs"), numQueries);
        int dim = queries[0].length;
        for (int mPq : subvectorsList) {
            if (mPq > dim || dim % mPq != 0) {
                throw new IllegalArgumentException("subvectors must divide dim " + dim + ", got " + mPq);
            }
        }
        long sink = 0L;
        List<List<SearchResult>> exact = new ArrayList<>(numQueries);
        long flatNanos;
        try (FlatIndex flat = new FlatIndex(dim, DistanceFunction.EUCLIDEAN)) {
            if (FvecsReader.streamFloatVectors(basePath, numVectors, (vec, idx) -> flat.add(idx, vec)) != dim) {
                throw new IllegalArgumentException("SIFT base dim mismatch");
            }
            flatNanos = timeQueries(queries, Math.min(100, numQueries), q -> flat.search(q, TOP_K), exact);
            sink ^= exact.get(0).get(0).pointId();
        }
        double flatQps = numQueries * 1e9 / Math.max(1L, flatNanos);
        float[][] trainSample = FvecsReader.readFloatVectors(learnPath, trainSize);
        if (trainSample[0].length != dim) {
            throw new IllegalArgumentException("SIFT learn dim mismatch: expected " + dim);
        }
        String label = numVectors == 1_000_000 ? "SIFT1M full" : "SIFT1M prefix";
        System.out.printf(Locale.ROOT, "Dataset: %s | N=%d, dim=%d, queries=%d, trainSource=%s (trainSize=%d, separate learn set), seed=%d%n",
            label, numVectors, dim, numQueries, learnPath, trainSize, seed);
        System.out.printf(Locale.ROOT, "Env: distance=EUCLIDEAN, bits=8, topK=%d, SIMD=%d-bit, maxHeapMiB=%d | FlatIndex QPS: %.2f (%.4f ms)%n%n",
            TOP_K, FloatVector.SPECIES_PREFERRED.vectorBitSize(), Math.round(Runtime.getRuntime().maxMemory() / (1024.0 * 1024.0)),
            flatQps, Math.max(1L, flatNanos) / (numQueries * 1e6));
        long rawStoredBytes = Math.multiplyExact((long) numVectors * dim, Float.BYTES);
        long codebookBytes = Math.multiplyExact((long) ProductQuantizer.CENTROIDS * dim, Float.BYTES);
        for (int mPq : subvectorsList) {
            long tStart = System.nanoTime();
            ProductQuantizer pq = ProductQuantizer.train(trainSample, mPq, seed);
            double trainMs = (System.nanoTime() - tStart) / 1e6;
            long storedCodeBytes = Math.multiplyExact((long) numVectors, mPq);
            try (PqFlatIndex pqCodes = new PqFlatIndex(pq, DistanceFunction.EUCLIDEAN, false);
                 PqFlatIndex pqRerank = needRerank ? new PqFlatIndex(pq, DistanceFunction.EUCLIDEAN, true) : null) {
                long[] encodeNanos = new long[1];
                FvecsReader.streamFloatVectors(basePath, numVectors, (vec, idx) -> {
                    long s = System.nanoTime();
                    pqCodes.add(idx, vec);
                    encodeNanos[0] += System.nanoTime() - s;
                    if (pqRerank != null) {
                        pqRerank.add(idx, vec);
                    }
                });
                long allocCodeBytes = pqCodes.allocatedCodeBytes();
                double encodeRate = numVectors * 1e9 / Math.max(1L, encodeNanos[0]);
                System.out.printf(Locale.ROOT, "### subvectors=%d | trainMs=%.2f | encodeVecPerSec=%.1f | storedCodeBytes=%d (G1=%.2fx) | allocatedCodeBytes=%d (allocRatio=%.2fx) | codebookBytes=%d (withCodebook=%.2fx)%n%n",
                    mPq, trainMs, encodeRate, storedCodeBytes, (double) rawStoredBytes / storedCodeBytes,
                    allocCodeBytes, (double) rawStoredBytes / allocCodeBytes, codebookBytes, (double) rawStoredBytes / (storedCodeBytes + codebookBytes));
                System.out.println("| M_pq | Shortlist R | Mode | Recall@10 (tie-aware) | Recall@10 (plain) | PQ QPS | Mean Latency (ms) | Speedup vs Flat |");
                System.out.println("|---:|---:|---|---:|---:|---:|---:|---:|");
                for (int r : rValues) {
                    List<List<SearchResult>> actual = new ArrayList<>(numQueries);
                    long elapsed = timeQueries(queries, numQueries, q -> r == 0 ? pqCodes.search(q, TOP_K) : pqRerank.search(q, TOP_K, r), actual);
                    sink ^= actual.get(0).get(0).pointId();
                    double tieSum = 0.0;
                    double plainSum = 0.0;
                    for (int q = 0; q < numQueries; q++) {
                        List<SearchResult> exp = exact.get(q);
                        if (r > 0) {
                            double tol = exp.isEmpty() ? 1e-4 : 1e-4 * Math.max(1.0, Math.abs(exp.get(exp.size() - 1).score()));
                            tieSum += RecallMetrics.recallAtKTieAware(exp, actual.get(q), TOP_K, tol);
                        }
                        plainSum += RecallMetrics.recallAtK(exp, actual.get(q), TOP_K);
                    }
                    double qps = numQueries * 1e9 / Math.max(1L, elapsed);
                    String tieCol = r == 0 ? "N/A" : String.format(Locale.ROOT, "%.4f", tieSum / numQueries);
                    System.out.printf(Locale.ROOT, "| %d | %d | %s | %s | %.4f | %.2f | %.4f | %.2fx |%n",
                        mPq, r, r == 0 ? "codes-only" : "rerank", tieCol, plainSum / numQueries, qps, Math.max(1L, elapsed) / (numQueries * 1e6), qps / flatQps);
                }
                System.out.println();
            }
        }
        System.out.println("Checksum: " + sink);
    }
    private static long timeQueries(float[][] queries, int warmupCount, Function<float[], List<SearchResult>> fn, List<List<SearchResult>> out) {
        for (int q = 0; q < warmupCount; q++) {
            fn.apply(queries[q]);
        }
        out.clear();
        long start = System.nanoTime();
        for (float[] query : queries) {
            out.add(fn.apply(query));
        }
        return System.nanoTime() - start;
    }
    private static int[] parseCsv(String csv, int minValue) {
        if (csv == null || csv.isBlank()) {
            throw new IllegalArgumentException("CSV list must not be blank");
        }
        String[] parts = csv.split(",", -1);
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String token = parts[i].trim();
            if (token.isEmpty()) {
                throw new IllegalArgumentException("Empty element in CSV list: " + csv);
            }
            int val = Integer.parseInt(token);
            if (val < minValue) {
                throw new IllegalArgumentException("Value must be >= " + minValue + ": " + val);
            }
            out[i] = val;
        }
        return out;
    }
}
