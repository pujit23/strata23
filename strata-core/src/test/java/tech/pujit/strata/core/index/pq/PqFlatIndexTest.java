package tech.pujit.strata.core.index.pq;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.eval.RecallMetrics;
import tech.pujit.strata.core.index.SearchResult;
import tech.pujit.strata.core.index.flat.FlatIndex;
import tech.pujit.strata.core.quantize.ProductQuantizer;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PqFlatIndexTest {

    private static float[][] generateClustered(int count, int dim, int numClusters, long seed) {
        Random rng = new Random(seed);
        float[][] centers = new float[numClusters][dim];
        for (int c = 0; c < numClusters; c++) {
            for (int d = 0; d < dim; d++) {
                centers[c][d] = (float) (rng.nextGaussian() * 2.0);
            }
        }
        float[][] out = new float[count][dim];
        for (int i = 0; i < count; i++) {
            float[] center = centers[rng.nextInt(numClusters)];
            for (int d = 0; d < dim; d++) {
                out[i][d] = center[d] + (float) (rng.nextGaussian() * 0.25);
            }
        }
        return out;
    }

    @Test
    @DisplayName("Constructor rejects null quantizer, unsupported functions, and non-positive shortlist")
    void testConstructorValidation() {
        ProductQuantizer pq = ProductQuantizer.train(generateClustered(300, 8, 10, 1L), 4, 1L);

        assertThatThrownBy(() -> new PqFlatIndex(null, DistanceFunction.EUCLIDEAN))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PqFlatIndex(pq, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PqFlatIndex(pq, DistanceFunction.COSINE))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("COSINE");
        assertThatThrownBy(() -> new PqFlatIndex(pq, DistanceFunction.EUCLIDEAN, true, 0))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Lifecycle, input validation, duplicate ID rejection, topK/R edge cases, and idempotent close")
    void testLifecycleAndEdgeCases() {
        ProductQuantizer pq = ProductQuantizer.train(generateClustered(300, 8, 10, 2L), 4, 2L);

        PqFlatIndex codesOnly = new PqFlatIndex(pq, DistanceFunction.EUCLIDEAN, false);
        assertThat(codesOnly.size()).isZero();
        assertThat(codesOnly.dimension()).isEqualTo(8);
        assertThat(codesOnly.allocatedCodeBytes()).isEqualTo(16L * 4L);

        float[] q = new float[]{1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f};
        assertThat(codesOnly.search(q, 5)).isEmpty();
        assertThatThrownBy(() -> codesOnly.search(null, 5)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codesOnly.search(q, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codesOnly.search(q, 5, 10))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("keepOriginals");

        assertThatThrownBy(() -> codesOnly.add(1L, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codesOnly.add(1L, new float[7])).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codesOnly.add(1L, new float[]{1f, Float.NaN, 0f, 0f, 0f, 0f, 0f, 0f}))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codesOnly.search(new float[]{1f, Float.POSITIVE_INFINITY, 0f, 0f, 0f, 0f, 0f, 0f}, 5))
            .isInstanceOf(IllegalArgumentException.class);

        float[] v1 = new float[]{1f, 2f, 3f, 4f, 5f, 6f, 7f, 8f};
        codesOnly.add(10L, v1);
        assertThatThrownBy(() -> codesOnly.add(10L, new float[8]))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(codesOnly.size()).isEqualTo(1L);

        codesOnly.close();
        codesOnly.close();
        assertThatThrownBy(() -> codesOnly.add(11L, v1))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("closed");
        assertThatThrownBy(() -> codesOnly.search(q, 5))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("closed");
        assertThatThrownBy(() -> codesOnly.search(q, 5, 10))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("closed");
        assertThatThrownBy(codesOnly::allocatedCodeBytes)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("closed");

        // topK > R and topK > size behavior with keepOriginals = true and keepOriginals = false.
        float[][] data = generateClustered(150, 8, 8, 3L);
        try (PqFlatIndex rerank = new PqFlatIndex(pq, DistanceFunction.EUCLIDEAN, true, 100);
             PqFlatIndex approx = new PqFlatIndex(pq, DistanceFunction.EUCLIDEAN, false)) {
            for (int i = 0; i < data.length; i++) {
                rerank.add(i, data[i]);
                approx.add(i, data[i]);
            }
            float[] query = data[0];
            assertThat(rerank.search(query, 120)).hasSize(120);
            assertThat(rerank.search(query, 10, 2)).hasSize(10);
            assertThat(rerank.search(query, 200)).hasSize(150);
            assertThat(approx.search(query, 120)).hasSize(120);
            assertThatThrownBy(() -> rerank.search(query, 10, 0)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("Off-heap code/original growth across doubling boundaries preserves search results")
    void testGrowthAcrossDoublingBoundaries() {
        float[][] data = generateClustered(300, 8, 12, 9L);
        ProductQuantizer pq = ProductQuantizer.train(data, 4, 9L);

        try (PqFlatIndex index = new PqFlatIndex(pq, DistanceFunction.EUCLIDEAN, true);
             FlatIndex exact = new FlatIndex(8, DistanceFunction.EUCLIDEAN)) {
            assertThat(index.allocatedCodeBytes()).isEqualTo(16L * 4L);
            for (int i = 0; i < 80; i++) {
                index.add(1000L + i, data[i]);
                exact.add(1000L + i, data[i]);
            }
            assertThat(index.allocatedCodeBytes()).isEqualTo(128L * 4L);
            List<SearchResult> pqRes = index.search(data[5], 10, 80);
            List<SearchResult> flatRes = exact.search(data[5], 10);
            assertThat(pqRes).isEqualTo(flatRes);
        }
    }

    @Test
    @DisplayName("Both ADC codes-only and re-ranked search sort by score ascending then pointId ascending")
    void testDeterministicTieBreakingAndOrdering() {
        float[][] train = generateClustered(260, 4, 4, 15L);
        ProductQuantizer pq = ProductQuantizer.train(train, 2, 15L);
        float[] vec = new float[]{1f, -1f, 2f, 0.5f};

        try (PqFlatIndex approx = new PqFlatIndex(pq, DistanceFunction.EUCLIDEAN, false);
             PqFlatIndex rerank = new PqFlatIndex(pq, DistanceFunction.EUCLIDEAN, true)) {
            long[] insertedIds = new long[]{50L, 10L, 30L, 20L, 40L};
            for (long id : insertedIds) {
                approx.add(id, vec);
                rerank.add(id, vec);
            }
            List<SearchResult> resApprox = approx.search(vec, 3);
            List<SearchResult> resRerank = rerank.search(vec, 3, 5);
            assertThat(resApprox).extracting(SearchResult::pointId).containsExactly(10L, 20L, 30L);
            assertThat(resRerank).extracting(SearchResult::pointId).containsExactly(10L, 20L, 30L);
        }
    }

    @Test
    @DisplayName("Larger shortlist R never reduces exact re-ranking Recall@K and DOT_PRODUCT sanity holds")
    void testShortlistMonotonicityAndDotProductSanity() {
        float[][] base = generateClustered(600, 32, 20, 31L);
        float[][] queries = generateClustered(40, 32, 20, 32L);
        ProductQuantizer pq = ProductQuantizer.train(base, 8, 31L);

        try (FlatIndex flatEu = new FlatIndex(32, DistanceFunction.EUCLIDEAN);
             PqFlatIndex pqEu = new PqFlatIndex(pq, DistanceFunction.EUCLIDEAN, true);
             FlatIndex flatDot = new FlatIndex(32, DistanceFunction.DOT_PRODUCT);
             PqFlatIndex pqDot = new PqFlatIndex(pq, DistanceFunction.DOT_PRODUCT, true)) {
            for (int i = 0; i < base.length; i++) {
                flatEu.add(i, base[i]);
                pqEu.add(i, base[i]);
                flatDot.add(i, base[i]);
                pqDot.add(i, base[i]);
            }

            int[] rValues = new int[]{10, 25, 50, 100, 200};
            double dotRecallSum = 0.0;
            for (float[] q : queries) {
                List<SearchResult> expected = flatEu.search(q, 10);
                double prevRecall = -1.0;
                for (int r : rValues) {
                    List<SearchResult> actual = pqEu.search(q, 10, r);
                    double recall = RecallMetrics.recallAtK(expected, actual, 10);
                    assertThat(recall).isGreaterThanOrEqualTo(prevRecall);
                    prevRecall = recall;
                }
                List<SearchResult> dotExpected = flatDot.search(q, 10);
                List<SearchResult> dotActual = pqDot.search(q, 10, 100);
                assertThat(dotActual).hasSize(10);
                dotRecallSum += RecallMetrics.recallAtK(dotExpected, dotActual, 10);
            }
            System.out.printf("[PQ-DOT] N=600 dim=32 M=8 R=100 meanRecall@10=%.4f%n", dotRecallSum / queries.length);
            assertThat(dotRecallSum / queries.length).isGreaterThan(0.5);
        }
    }

    @Test
    @DisplayName("Measured Recall@10 distribution on N=2000 dim=32 M=8 against FlatIndex across R settings")
    void testMeasuredRecallAt2000AgainstFlatIndex() {
        long[] seeds = new long[]{42L, 123L, 999L};
        int dim = 32;
        int n = 2000;
        int qCount = 50;
        for (long seed : seeds) {
            float[][] base = generateClustered(n, dim, 25, seed);
            float[][] queries = generateClustered(qCount, dim, 25, seed + 10_000L);
            ProductQuantizer pq = ProductQuantizer.train(base, 8, seed);
            try (FlatIndex flat = new FlatIndex(dim, DistanceFunction.EUCLIDEAN);
                 PqFlatIndex pqCodes = new PqFlatIndex(pq, DistanceFunction.EUCLIDEAN, false);
                 PqFlatIndex pqRerank = new PqFlatIndex(pq, DistanceFunction.EUCLIDEAN)) {
                for (int i = 0; i < n; i++) {
                    flat.add(i, base[i]);
                    pqCodes.add(i, base[i]);
                    pqRerank.add(i, base[i]);
                }
                List<List<SearchResult>> expected = new ArrayList<>(qCount);
                for (float[] q : queries) {
                    expected.add(flat.search(q, 10));
                }

                double codesMean = meanRecall(expected, queries, q -> pqCodes.search(q, 10), false);
                double r50Mean = meanRecall(expected, queries, q -> pqRerank.search(q, 10, 50), true);
                double r100Mean = meanRecall(expected, queries, q -> pqRerank.search(q, 10), true);
                System.out.printf(
                    "[PQ-RECALL-2000] seed=%d codesOnly=%.4f R50=%.4f R100=%.4f%n",
                    seed, codesMean, r50Mean, r100Mean
                );
                // Measured across seeds {42, 123, 999}: codesOnly min=0.5800 (margin 0.08),
                // R50 min=0.9780 (margin 0.05), R100 min=1.0000 (margin 0.05).
                assertThat(codesMean).isGreaterThanOrEqualTo(0.50);
                assertThat(r50Mean).isGreaterThanOrEqualTo(0.92);
                assertThat(r100Mean).isGreaterThanOrEqualTo(0.95);
                assertThat(r100Mean).isGreaterThanOrEqualTo(r50Mean);
                assertThat(r50Mean).isGreaterThanOrEqualTo(codesMean);
            }
        }
    }

    private static double meanRecall(
        List<List<SearchResult>> expected,
        float[][] queries,
        java.util.function.Function<float[], List<SearchResult>> searchFn,
        boolean tieAware
    ) {
        double sum = 0.0;
        for (int q = 0; q < queries.length; q++) {
            List<SearchResult> exp = expected.get(q);
            List<SearchResult> act = searchFn.apply(queries[q]);
            if (tieAware) {
                double kth = exp.isEmpty() ? 0.0 : exp.get(exp.size() - 1).score();
                double tol = 1e-4 * Math.max(1.0, Math.abs(kth));
                sum += RecallMetrics.recallAtKTieAware(exp, act, 10, tol);
            } else {
                sum += RecallMetrics.recallAtK(exp, act, 10);
            }
        }
        return sum / queries.length;
    }
}
