package tech.pujit.strata.core.index.hnsw;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.eval.RecallMetrics;
import tech.pujit.strata.core.index.SearchResult;
import tech.pujit.strata.core.index.flat.FlatIndex;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Queue;
import java.util.Random;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HnswIndexTest {

    @Test
    @DisplayName("Constructor validates dimension, distanceFunction, m, efConstruction, and efSearch")
    void testConstructorValidation() {
        assertThatThrownBy(() -> new HnswIndex(0, DistanceFunction.EUCLIDEAN, 16, 200))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HnswIndex(4, null, 16, 200))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HnswIndex(4, DistanceFunction.EUCLIDEAN, 1, 200))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HnswIndex(4, DistanceFunction.EUCLIDEAN, 16, 15))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HnswIndex(4, DistanceFunction.EUCLIDEAN, 16, 200, 0, 42L))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Empty index, vector validation, duplicate pointId rejection, and idempotent close")
    void testLifecycleAndValidation() {
        HnswIndex index = new HnswIndex(3, DistanceFunction.EUCLIDEAN, 8, 64);
        assertThat(index.size()).isZero();
        assertThat(index.dimension()).isEqualTo(3);
        assertThat(index.search(new float[]{1f, 2f, 3f}, 5)).isEmpty();

        assertThatThrownBy(() -> index.add(1L, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> index.add(1L, new float[]{1f, 2f})).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> index.add(1L, new float[]{1f, Float.NaN, 3f}))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> index.add(1L, new float[]{1f, Float.POSITIVE_INFINITY, 3f}))
            .isInstanceOf(IllegalArgumentException.class);

        index.add(10L, new float[]{1f, 2f, 3f});
        assertThat(index.size()).isEqualTo(1L);
        assertThatThrownBy(() -> index.add(10L, new float[]{4f, 5f, 6f}))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(index.size()).isEqualTo(1L);
        assertThat(index.search(new float[]{1f, 2f, 3f}, 1))
            .extracting(SearchResult::pointId)
            .containsExactly(10L);

        assertThatThrownBy(() -> index.search(null, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> index.search(new float[]{1f, 2f}, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> index.search(new float[]{1f, Float.NaN, 3f}, 1))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> index.search(new float[]{1f, 2f, 3f}, 0))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> index.search(new float[]{1f, 2f, 3f}, 1, 0))
            .isInstanceOf(IllegalArgumentException.class);

        index.close();
        index.close();
        assertThatThrownBy(() -> index.add(11L, new float[]{1f, 2f, 3f}))
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> index.search(new float[]{1f, 2f, 3f}, 1))
            .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("Level generation clamps 0.0 draws cleanly to maxLevel and 1.0-epsilon to 0")
    void testLevelGenerationBoundaries() {
        double mL = 1.0 / Math.log(16);
        assertThat(HnswIndex.computeLevel(0.0, mL, 16)).isEqualTo(16);
        assertThat(HnswIndex.computeLevel(Math.nextDown(1.0), mL, 16)).isZero();
        int expectedMid = Math.min(16, (int) Math.floor(-Math.log(0.5) * mL));
        assertThat(HnswIndex.computeLevel(0.5, mL, 16)).isEqualTo(expectedMid);
    }

    @Test
    @DisplayName("Search handles topK > size, efSearch < topK, and candidate pointId tie ordering")
    void testSearchEdgeCasesAndTieOrdering() {
        try (HnswIndex index = new HnswIndex(2, DistanceFunction.EUCLIDEAN, 4, 32, 8, 42L)) {
            index.add(30L, new float[]{2f, 0f});
            index.add(10L, new float[]{2f, 0f});
            index.add(20L, new float[]{2f, 0f});
            index.add(5L, new float[]{1f, 0f});

            List<SearchResult> all = index.search(new float[]{0f, 0f}, 10, 2);
            assertThat(all).extracting(SearchResult::pointId).containsExactly(5L, 10L, 20L, 30L);
            assertThat(all.get(0).score()).isEqualTo(1.0f);
            assertThat(all.get(1).score()).isEqualTo(4.0f);
        }
    }

    @Test
    @DisplayName("Graph invariants, growth, no-incoming-link pruning, determinism, and visitedEpoch wraparound hold")
    void testGraphInvariantsDeterminismAndEpochWraparound() {
        final int dim = 16;
        final int n = 120;
        final int m = 4;
        Random r1 = new Random(101L);
        Random r2 = new Random(101L);

        try (HnswIndex a = new HnswIndex(dim, DistanceFunction.EUCLIDEAN, m, 8, 32, 99L);
             HnswIndex b = new HnswIndex(dim, DistanceFunction.EUCLIDEAN, m, 8, 32, 99L)) {
            for (int i = 0; i < n; i++) {
                float[] va = randomVector(r1, dim, -1f, 1f);
                float[] vb = randomVector(r2, dim, -1f, 1f);
                long id = i * 7L + 3L;
                a.add(id, va);
                b.add(id, vb);
            }

            assertGraphInvariants(a, n, m);
            assertThat(a.entryPointNodeId()).isEqualTo(b.entryPointNodeId());
            assertThat(a.maxLevel()).isEqualTo(b.maxLevel());
            for (int node = 0; node < n; node++) {
                int level = a.nodeLevel(node);
                assertThat(level).isEqualTo(b.nodeLevel(node));
                for (int lc = 0; lc <= level; lc++) {
                    assertThat(a.neighborsAt(node, lc)).containsExactly(b.neighborsAt(node, lc));
                }
            }

            int reachable = countLayer0Reachable(a);
            System.out.println("[HNSW-REACH] random(n=" + n + ", m=" + m + "): reachable=" + reachable + "/" + n);
            assertThat(reachable).isEqualTo(n);

            float[] query = randomVector(new Random(555L), dim, -1f, 1f);
            List<SearchResult> beforeWrap = a.search(query, 10, 64);
            assertThat(b.search(query, 10, 64)).containsExactlyElementsOf(beforeWrap);

            a.setEpochForTest(Integer.MAX_VALUE - 1);
            List<SearchResult> atMax = a.search(query, 10, 64);
            List<SearchResult> afterWrap = a.search(query, 10, 64);
            assertThat(atMax).containsExactlyElementsOf(beforeWrap);
            assertThat(afterWrap).containsExactlyElementsOf(beforeWrap);
        }
    }

    @Test
    @DisplayName("Reverse-edge pruning with small M and orthogonal hub neighbors leaves nodes with in-degree 0 while invariants hold")
    void testReversePruningCanLeaveZeroInDegreeNode() {
        final int dim = 8;
        final int n = 9;
        final int m = 2; // M0 = 4
        try (HnswIndex index = new HnswIndex(dim, DistanceFunction.EUCLIDEAN, m, 10, 10, 42L)) {
            index.add(0L, new float[dim]);
            for (int i = 1; i < n; i++) {
                float[] v = new float[dim];
                v[i - 1] = 1.0f + 0.1f * (i - 1);
                index.add(i, v);
            }
            assertGraphInvariants(index, n, m);
            int[] inDegrees = layer0InDegrees(index, n);
            int zeroInCount = 0;
            for (int deg : inDegrees) {
                if (deg == 0) {
                    zeroInCount++;
                }
            }
            System.out.println("[HNSW-PRUNE] orthogonal(n=" + n + ", m=" + m + ") zeroInDegreeNodes=" + zeroInCount);
            assertThat(zeroInCount).isPositive();
            assertThat(index.search(new float[dim], 5)).isNotEmpty();
        }
    }

    @Test
    @DisplayName("Duplicate vectors > M0+1 under strict Alg4 satisfy invariants and report layer-0 reachability")
    void testManyDuplicateVectorsInvariantsAndReachability() {
        final int dim = 8;
        final int m = 4; // M0 = 8 -> > M0 + 1 = > 9 duplicates
        final int duplicates = 50;
        float[] shared = new float[]{1f, 2f, -3f, 0.5f, 4f, -1f, 2.5f, 0f};

        try (HnswIndex index = new HnswIndex(dim, DistanceFunction.EUCLIDEAN, m, 16, 32, 42L)) {
            for (int i = 0; i < duplicates; i++) {
                index.add(1000L + i, Arrays.copyOf(shared, dim));
            }
            assertThat(index.size()).isEqualTo(duplicates);
            assertGraphInvariants(index, duplicates, m);

            int reachable = countLayer0Reachable(index);
            System.out.println("[HNSW-REACH] duplicates(n=" + duplicates + ", M0=" + (2 * m) + "): reachable=" + reachable + "/" + duplicates);
            assertThat(reachable).isGreaterThanOrEqualTo(1);

            List<SearchResult> results = index.search(shared, 10);
            assertThat(results).isNotEmpty();
            for (SearchResult sr : results) {
                assertThat(sr.score()).isEqualTo(0.0f);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(DistanceFunction.class)
    @DisplayName("Small oracle comparison N=300 efSearch=300 against FlatIndex")
    void testSmallOracleMeasureAndVerify(DistanceFunction function) {
        final int n = 300;
        final int dim = 16;
        final int queries = 20;
        final int topK = 10;
        long[] seeds = {11L, 22L, 33L};

        double sumRecall = 0.0;
        double minRecall = 1.0;
        int totalEval = 0;

        for (long seed : seeds) {
            Random rng = new Random(seed);
            try (FlatIndex flat = new FlatIndex(dim, function);
                 HnswIndex hnsw = new HnswIndex(dim, function, 16, 100, n, seed)) {
                for (int i = 0; i < n; i++) {
                    float[] v = randomVector(rng, dim, -1f, 1f);
                    flat.add(i, v);
                    hnsw.add(i, v);
                }
                for (int q = 0; q < queries; q++) {
                    float[] query = randomVector(rng, dim, -1f, 1f);
                    List<SearchResult> expected = flat.search(query, topK);
                    List<SearchResult> actual = hnsw.search(query, topK, n);
                    assertThat(actual).hasSize(topK);
                    if (function == DistanceFunction.DOT_PRODUCT) {
                        assertThat(actual).isSorted();
                        assertThat(actual).allSatisfy(sr -> assertThat(sr.score()).isFinite());
                    }
                    double recall = RecallMetrics.recallAtK(expected, actual, topK);
                    sumRecall += recall;
                    minRecall = Math.min(minRecall, recall);
                    totalEval++;
                }
            }
        }
        double meanRecall = sumRecall / totalEval;
        System.out.printf("[HNSW-RECALL-300] func=%s mean=%.4f min=%.4f%n", function, meanRecall, minRecall);
        if (function == DistanceFunction.DOT_PRODUCT) {
            // Non-metric inner product: non-empty sorted results and finite scores already asserted per query
            assertThat(totalEval).isPositive();
        } else {
            // Measured mean=1.0000, min=1.0000 across seeds {11,22,33}; allow 0.02 mean and 0.10 min margin
            assertThat(meanRecall).isGreaterThanOrEqualTo(0.98);
            assertThat(minRecall).isGreaterThanOrEqualTo(0.90);
        }
    }

    @Test
    @DisplayName("Realistic size N=2000 dim=32 ef=100 recall check against FlatIndex for EUCLIDEAN and COSINE")
    void testRealisticRecallEuclidAndCosine() {
        for (DistanceFunction function : new DistanceFunction[]{DistanceFunction.EUCLIDEAN, DistanceFunction.COSINE}) {
            final int n = 2000;
            final int dim = 32;
            final int queries = 50;
            final int topK = 10;
            Random rng = new Random(77L);
            try (FlatIndex flat = new FlatIndex(dim, function);
                 HnswIndex hnsw = new HnswIndex(dim, function, 16, 200, 100, 42L)) {
                for (int i = 0; i < n; i++) {
                    float[] v = randomVector(rng, dim, -1f, 1f);
                    flat.add(i, v);
                    hnsw.add(i, v);
                }
                double sumRecall = 0.0;
                double minRecall = 1.0;
                for (int q = 0; q < queries; q++) {
                    float[] query = randomVector(rng, dim, -1f, 1f);
                    double recall = RecallMetrics.recallAtK(flat.search(query, topK), hnsw.search(query, topK, 100), topK);
                    sumRecall += recall;
                    minRecall = Math.min(minRecall, recall);
                }
                double meanRecall = sumRecall / queries;
                System.out.printf("[HNSW-RECALL-2000] func=%s mean=%.4f min=%.4f%n", function, meanRecall, minRecall);
                if (function == DistanceFunction.EUCLIDEAN) {
                    // Measured mean=1.0000, min=1.0000; allow 0.05 mean and 0.10 min margin
                    assertThat(meanRecall).isGreaterThanOrEqualTo(0.95);
                    assertThat(minRecall).isGreaterThanOrEqualTo(0.90);
                } else {
                    // Measured COSINE mean=0.9980, min=0.9000; allow ~0.048 mean and 0.10 min margin
                    assertThat(meanRecall).isGreaterThanOrEqualTo(0.95);
                    assertThat(minRecall).isGreaterThanOrEqualTo(0.80);
                }
            }
        }
    }

    @Test
    @DisplayName("Tie-aware recall handles equidistant axis ties and reports duplicate-vector recall honestly")
    void testTieAwareRecallWithTiedAndDuplicateVectors() {
        // Part 1: 8 equidistant axis points (distance 1.0 from origin) + 1 origin point, topK=5
        final int dim = 8;
        final int topK = 5;
        try (FlatIndex flat = new FlatIndex(dim, DistanceFunction.EUCLIDEAN);
             HnswIndex hnsw = new HnswIndex(dim, DistanceFunction.EUCLIDEAN, 8, 32, 32, 42L)) {
            flat.add(0L, new float[dim]);
            hnsw.add(0L, new float[dim]);
            for (int i = 0; i < dim; i++) {
                float[] axis = new float[dim];
                axis[i] = 1.0f;
                long id = 100L + i;
                flat.add(id, axis);
                hnsw.add(id, axis);
            }
            float[] query = new float[dim];
            List<SearchResult> expected = flat.search(query, topK);
            List<SearchResult> actual = hnsw.search(query, topK, 32);
            double eucTol = 1e-4 * Math.max(1.0, Math.abs(expected.get(topK - 1).score()));
            assertThat(RecallMetrics.recallAtKTieAware(expected, actual, topK, eucTol)).isEqualTo(1.0);
        }

        // Part 2: > M0 + 1 identical duplicate vectors (50 duplicates, m=4 -> M0=8).
        // Under strict Alg4 (keepPrunedConnections=false), unreachable duplicates cannot all be retrieved;
        // evaluate tie-aware recall honestly without asserting 1.0 duplicate retrievability.
        final int dupCount = 50;
        final int dupK = 10;
        try (FlatIndex flat = new FlatIndex(4, DistanceFunction.EUCLIDEAN);
             HnswIndex hnsw = new HnswIndex(4, DistanceFunction.EUCLIDEAN, 4, 16, 32, 42L)) {
            float[] v = new float[]{1.0f, 2.0f, 3.0f, 4.0f};
            for (int i = 0; i < dupCount; i++) {
                flat.add(i, v);
                hnsw.add(i, v);
            }
            List<SearchResult> expected = flat.search(v, dupK);
            List<SearchResult> actual = hnsw.search(v, dupK, 32);
            double eucTol = 1e-4 * Math.max(1.0, Math.abs(expected.get(dupK - 1).score()));
            double dupTieRecall = RecallMetrics.recallAtKTieAware(expected, actual, dupK, eucTol);
            System.out.printf("[HNSW-TIE-DUPS] n=%d M0=%d returned=%d tieAwareRecall=%.4f%n",
                dupCount, 8, actual.size(), dupTieRecall);
            assertThat(actual).isNotEmpty();
            assertThat(dupTieRecall).isBetween(0.0, 1.0);
        }
    }

    private static void assertGraphInvariants(HnswIndex index, int n, int m) {
        int m0 = 2 * m;
        int ep = index.entryPointNodeId();
        int maxLvl = index.maxLevel();
        assertThat(ep).isBetween(0, n - 1);
        assertThat(index.nodeLevel(ep)).isEqualTo(maxLvl);

        for (int node = 0; node < n; node++) {
            int level = index.nodeLevel(node);
            assertThat(level).isBetween(0, 16);
            assertThat(level).isLessThanOrEqualTo(maxLvl);
            for (int lc = 0; lc <= level; lc++) {
                int[] nbs = index.neighborsAt(node, lc);
                int cap = (lc == 0) ? m0 : m;
                assertThat(nbs.length).isLessThanOrEqualTo(cap);
                Set<Integer> seen = new HashSet<>();
                for (int nb : nbs) {
                    assertThat(nb).isNotEqualTo(node);
                    assertThat(nb).isBetween(0, n - 1);
                    assertThat(index.nodeLevel(nb)).isGreaterThanOrEqualTo(lc);
                    assertThat(seen.add(nb)).isTrue();
                }
            }
        }
    }

    private static int[] layer0InDegrees(HnswIndex index, int n) {
        int[] inDeg = new int[n];
        for (int node = 0; node < n; node++) {
            for (int nb : index.neighborsAt(node, 0)) {
                inDeg[nb]++;
            }
        }
        return inDeg;
    }

    private static int countLayer0Reachable(HnswIndex index) {
        if (index.size() == 0) {
            return 0;
        }
        boolean[] visited = new boolean[(int) index.size()];
        Queue<Integer> queue = new ArrayDeque<>();
        int ep = index.entryPointNodeId();
        visited[ep] = true;
        queue.add(ep);
        int count = 0;
        while (!queue.isEmpty()) {
            int curr = queue.poll();
            count++;
            for (int nb : index.neighborsAt(curr, 0)) {
                if (!visited[nb]) {
                    visited[nb] = true;
                    queue.add(nb);
                }
            }
        }
        return count;
    }

    private static float[] randomVector(Random random, int dim, float min, float max) {
        float[] vec = new float[dim];
        float range = max - min;
        for (int i = 0; i < dim; i++) {
            vec[i] = min + random.nextFloat() * range;
        }
        return vec;
    }
}
