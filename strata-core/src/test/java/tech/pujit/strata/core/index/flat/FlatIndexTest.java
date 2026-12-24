package tech.pujit.strata.core.index.flat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.distance.ScalarDistance;
import tech.pujit.strata.core.distance.VectorDistance;
import tech.pujit.strata.core.index.SearchResult;
import tech.pujit.strata.core.memory.OffHeapMemorySegment;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FlatIndexTest {

    private static boolean isWithinTolerance(float a, float b) {
        float diff = Math.abs(a - b);
        float maxVal = Math.max(1.0f, Math.max(Math.abs(a), Math.abs(b)));
        return diff <= 1e-4f * maxVal;
    }

    private static float[] randomVector(Random random, int dim, float min, float max) {
        float[] vec = new float[dim];
        float range = max - min;
        for (int i = 0; i < dim; i++) {
            vec[i] = min + random.nextFloat() * range;
        }
        return vec;
    }

    // --- Oracle Tests ---

    @ParameterizedTest
    @EnumSource(DistanceFunction.class)
    @DisplayName("Oracle exact match with contiguous IDs (0..1999)")
    void testOracleContiguousIds(DistanceFunction function) {
        runOracleTest(function, false);
    }

    @ParameterizedTest
    @EnumSource(DistanceFunction.class)
    @DisplayName("Oracle exact match with non-contiguous IDs (id * 13 + 5)")
    void testOracleNonContiguousIds(DistanceFunction function) {
        runOracleTest(function, true);
    }

    private void runOracleTest(DistanceFunction function, boolean nonContiguousIds) {
        final int numVectors = 2000;
        final int dim = 64;
        final int numQueries = 50;
        final int topK = 10;

        Random random = new Random(7);
        try (FlatIndex index = new FlatIndex(dim, function)) {

            long[] ids = new long[numVectors];
            float[][] vectors = new float[numVectors][];
            Map<Long, float[]> idToVector = new HashMap<>(numVectors);

            for (int i = 0; i < numVectors; i++) {
                long pointId = nonContiguousIds ? ((long) i * 13 + 5) : i;
                float[] vec = randomVector(random, dim, -5.0f, 5.0f);
                ids[i] = pointId;
                vectors[i] = vec;
                idToVector.put(pointId, vec);
                index.add(pointId, vec);
            }

            // Warm up JIT compiler to ensure consistent SIMD instruction generation
            float[] dummyA = new float[dim];
            float[] dummyB = new float[dim];
            for (int i = 0; i < 15_000; i++) {
                VectorDistance.compute(function, dummyA, dummyB);
            }

            assertThat(index.size()).isEqualTo(numVectors);

            for (int q = 0; q < numQueries; q++) {
                float[] query = randomVector(random, dim, -5.0f, 5.0f);

                // Compute oracle ranking independently using scalar reference
                List<SearchResult> oracle = new ArrayList<>(numVectors);
                for (int i = 0; i < numVectors; i++) {
                    float dist = ScalarDistance.compute(function, query, vectors[i]);
                    oracle.add(new SearchResult(ids[i], dist));
                }
                Collections.sort(oracle);
                List<SearchResult> expected = oracle.subList(0, topK);

                // Search in FlatIndex
                List<SearchResult> actual = index.search(query, topK);

                assertThat(actual).hasSize(topK);

                for (int k = 0; k < topK; k++) {
                    SearchResult act = actual.get(k);
                    SearchResult exp = expected.get(k);

                    assertThat(act.pointId() == exp.pointId() || isWithinTolerance(act.score(), exp.score()))
                        .withFailMessage("Query %d, rank %d: ID mismatch (%d vs %d) and scores out of tolerance (%f vs %f)", q, k, exp.pointId(), act.pointId(), exp.score(), act.score())
                        .isTrue();

                    assertThat(isWithinTolerance(act.score(), exp.score()))
                        .withFailMessage("Query %d, rank %d: Score mismatch. Expected %f, got %f", q, k, exp.score(), act.score())
                        .isTrue();

                    // Second check: recompute with ScalarDistance and check relative tolerance
                    float scalarDist = ScalarDistance.compute(function, query, idToVector.get(act.pointId()));
                    assertThat(isWithinTolerance(act.score(), scalarDist))
                        .withFailMessage("Query %d, rank %d: SIMD score %f vs Scalar %f out of tolerance", q, k, act.score(), scalarDist)
                        .isTrue();
                }
            }
        }
    }

    // --- Behaviour Tests ---

    @Test
    @DisplayName("Empty index returns empty list")
    void testEmptyIndex() {
        try (FlatIndex index = new FlatIndex(4, DistanceFunction.EUCLIDEAN)) {
            assertThat(index.size()).isEqualTo(0);
            List<SearchResult> results = index.search(new float[]{1.0f, 2.0f, 3.0f, 4.0f}, 5);
            assertThat(results).isNotNull().isEmpty();
        }
    }

    @Test
    @DisplayName("topK > size returns all size results, sorted")
    void testTopKGreaterThanSize() {
        try (FlatIndex index = new FlatIndex(2, DistanceFunction.EUCLIDEAN)) {
            index.add(1L, new float[]{0.0f, 1.0f});
            index.add(2L, new float[]{0.0f, 3.0f});
            index.add(3L, new float[]{0.0f, 2.0f});

            List<SearchResult> results = index.search(new float[]{0.0f, 0.0f}, 10);
            assertThat(results).hasSize(3);
            assertThat(results).extracting(SearchResult::pointId).containsExactly(1L, 3L, 2L);
            assertThat(results).extracting(SearchResult::score).containsExactly(1.0f, 4.0f, 9.0f);
        }
    }

    @Test
    @DisplayName("topK == 1 returns the single nearest")
    void testTopKEqualsOne() {
        try (FlatIndex index = new FlatIndex(2, DistanceFunction.EUCLIDEAN)) {
            index.add(10L, new float[]{0.0f, 5.0f});
            index.add(20L, new float[]{0.0f, 1.0f});
            index.add(30L, new float[]{0.0f, 10.0f});

            List<SearchResult> results = index.search(new float[]{0.0f, 0.0f}, 1);
            assertThat(results).hasSize(1);
            assertThat(results.get(0).pointId()).isEqualTo(20L);
            assertThat(results.get(0).score()).isEqualTo(1.0f);
        }
    }

    @Test
    @DisplayName("topK <= 0 throws IllegalArgumentException")
    void testInvalidTopK() {
        try (FlatIndex index = new FlatIndex(2, DistanceFunction.EUCLIDEAN)) {
            float[] query = new float[]{1.0f, 2.0f};

            assertThatThrownBy(() -> index.search(query, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("topK must be positive");

            assertThatThrownBy(() -> index.search(query, -1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("topK must be positive");
        }
    }

    @Test
    @DisplayName("Wrong dimension on add and search throws IllegalArgumentException")
    void testDimensionMismatch() {
        try (FlatIndex index = new FlatIndex(3, DistanceFunction.EUCLIDEAN)) {
            assertThatThrownBy(() -> index.add(1L, new float[]{1.0f, 2.0f}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Vector dimension mismatch");

            assertThatThrownBy(() -> index.search(new float[]{1.0f, 2.0f, 3.0f, 4.0f}, 5))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Query dimension mismatch");
        }
    }

    @Test
    @DisplayName("NaN and Infinity in add and search throw IllegalArgumentException")
    void testNaNAndInfinity() {
        try (FlatIndex index = new FlatIndex(2, DistanceFunction.EUCLIDEAN)) {
            assertThatThrownBy(() -> index.add(1L, new float[]{Float.NaN, 1.0f}))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> index.add(2L, new float[]{Float.POSITIVE_INFINITY, 1.0f}))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> index.add(3L, new float[]{Float.NEGATIVE_INFINITY, 1.0f}))
                .isInstanceOf(IllegalArgumentException.class);

            assertThatThrownBy(() -> index.search(new float[]{Float.NaN, 1.0f}, 5))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> index.search(new float[]{Float.POSITIVE_INFINITY, 1.0f}, 5))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> index.search(new float[]{Float.NEGATIVE_INFINITY, 1.0f}, 5))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("Null vector on add and null query on search throw IllegalArgumentException")
    void testNullVectors() {
        try (FlatIndex index = new FlatIndex(2, DistanceFunction.EUCLIDEAN)) {
            assertThatThrownBy(() -> index.add(1L, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Vector must not be null");

            assertThatThrownBy(() -> index.search(null, 5))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Query vector must not be null");
        }
    }

    @Test
    @DisplayName("Self-query with EUCLIDEAN returns own id first with score exactly 0f")
    void testSelfQueryEuclidean() {
        try (FlatIndex index = new FlatIndex(4, DistanceFunction.EUCLIDEAN)) {
            float[] v1 = new float[]{1.0f, 2.0f, 3.0f, 4.0f};
            float[] v2 = new float[]{5.0f, 6.0f, 7.0f, 8.0f};

            index.add(100L, v1);
            index.add(200L, v2);

            List<SearchResult> results = index.search(v1, 2);
            assertThat(results.get(0).pointId()).isEqualTo(100L);
            assertThat(results.get(0).score()).isEqualTo(0.0f);
        }
    }

    @Test
    @DisplayName("Upsert keeps size unchanged and searches reflect new vector")
    void testUpsert() {
        try (FlatIndex index = new FlatIndex(2, DistanceFunction.EUCLIDEAN)) {
            float[] vOriginal = new float[]{10.0f, 10.0f};
            float[] vUpdated = new float[]{1.0f, 1.0f};

            index.add(42L, vOriginal);
            assertThat(index.size()).isEqualTo(1);

            index.add(42L, vUpdated);
            assertThat(index.size()).isEqualTo(1);

            // Query with vUpdated: score should be 0
            List<SearchResult> res1 = index.search(vUpdated, 1);
            assertThat(res1.get(0).pointId()).isEqualTo(42L);
            assertThat(res1.get(0).score()).isEqualTo(0.0f);

            // Query with vOriginal: distance should be (10-1)^2 + (10-1)^2 = 81 + 81 = 162
            List<SearchResult> res2 = index.search(vOriginal, 1);
            assertThat(res2.get(0).pointId()).isEqualTo(42L);
            assertThat(res2.get(0).score()).isEqualTo(162.0f);
        }
    }

    @Test
    @DisplayName("Defensive copy: mutating array after add does not change index")
    void testDefensiveCopy() {
        try (FlatIndex index = new FlatIndex(2, DistanceFunction.EUCLIDEAN)) {
            float[] vec = new float[]{1.0f, 2.0f};
            index.add(1L, vec);

            vec[0] = 999.0f; // Mutate caller array

            List<SearchResult> results = index.search(new float[]{1.0f, 2.0f}, 1);
            assertThat(results.get(0).score()).isEqualTo(0.0f);
        }
    }

    @Test
    @DisplayName("Tie determinism: equal vectors return smaller pointId first")
    void testTieDeterminism() {
        try (FlatIndex index = new FlatIndex(2, DistanceFunction.EUCLIDEAN)) {
            float[] vec = new float[]{2.0f, 3.0f};
            index.add(9L, vec);
            index.add(3L, vec);

            List<SearchResult> results = index.search(vec, 2);
            assertThat(results).hasSize(2);
            assertThat(results.get(0).pointId()).isEqualTo(3L);
            assertThat(results.get(1).pointId()).isEqualTo(9L);
            assertThat(results.get(0).score()).isEqualTo(0.0f);
            assertThat(results.get(1).score()).isEqualTo(0.0f);
        }
    }

    @Test
    @DisplayName("Constructor validation: dimension <= 0 or null function throws IllegalArgumentException")
    void testConstructorValidation() {
        assertThatThrownBy(() -> new FlatIndex(0, DistanceFunction.EUCLIDEAN))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FlatIndex(-1, DistanceFunction.EUCLIDEAN))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FlatIndex(4, null))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("close() is idempotent and resets size to 0")
    void testCloseIdempotent() {
        FlatIndex index = new FlatIndex(2, DistanceFunction.EUCLIDEAN);
        index.add(1L, new float[]{1.0f, 2.0f});
        assertThat(index.size()).isEqualTo(1);

        index.close();
        assertThat(index.size()).isEqualTo(0);

        index.close(); // Second close should not throw
        assertThat(index.size()).isEqualTo(0);
    }

    // --- Delete Tests ---

    @Test
    @DisplayName("delete() on empty index or missing ID returns false and preserves size")
    void testDeleteMissingAndEmpty() {
        try (FlatIndex index = new FlatIndex(2, DistanceFunction.EUCLIDEAN)) {
            assertThat(index.delete(99L)).isFalse();
            assertThat(index.size()).isZero();

            index.add(1L, new float[]{1.0f, 2.0f});
            assertThat(index.delete(99L)).isFalse();
            assertThat(index.size()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("delete() on only element leaves size 0 and empty search results")
    void testDeleteOnlyElement() {
        try (FlatIndex index = new FlatIndex(2, DistanceFunction.EUCLIDEAN)) {
            index.add(10L, new float[]{1.0f, 2.0f});

            assertThat(index.delete(10L)).isTrue();
            assertThat(index.size()).isZero();
            assertThat(index.delete(10L)).isFalse();
            assertThat(index.search(new float[]{1.0f, 2.0f}, 5)).isEmpty();
        }
    }

    @Test
    @DisplayName("delete() on last slot removes point without disturbing earlier slots")
    void testDeleteLastSlot() {
        try (FlatIndex index = new FlatIndex(2, DistanceFunction.EUCLIDEAN)) {
            index.add(1L, new float[]{0.0f, 1.0f});
            index.add(2L, new float[]{0.0f, 2.0f});
            index.add(3L, new float[]{0.0f, 3.0f});

            assertThat(index.delete(3L)).isTrue();
            assertThat(index.size()).isEqualTo(2);

            List<SearchResult> results = index.search(new float[]{0.0f, 0.0f}, 10);
            assertThat(results).extracting(SearchResult::pointId).containsExactly(1L, 2L);
        }
    }

    @Test
    @DisplayName("delete() on interior slot swap-removes last slot and never returns deleted ID")
    void testDeleteInteriorSlot() {
        try (FlatIndex index = new FlatIndex(2, DistanceFunction.EUCLIDEAN)) {
            index.add(1L, new float[]{0.0f, 1.0f});
            index.add(2L, new float[]{0.0f, 2.0f});
            index.add(3L, new float[]{0.0f, 3.0f});

            assertThat(index.delete(1L)).isTrue();
            assertThat(index.size()).isEqualTo(2);
            assertThat(index.delete(1L)).isFalse();

            List<SearchResult> results = index.search(new float[]{0.0f, 0.0f}, 10);
            assertThat(results).extracting(SearchResult::pointId).containsExactly(2L, 3L);
        }
    }

    @Test
    @DisplayName("delete() followed by re-add of same ID uses new vector")
    void testDeleteThenReAdd() {
        try (FlatIndex index = new FlatIndex(2, DistanceFunction.EUCLIDEAN)) {
            index.add(5L, new float[]{10.0f, 10.0f});
            index.add(6L, new float[]{1.0f, 1.0f});

            assertThat(index.delete(5L)).isTrue();
            assertThat(index.size()).isEqualTo(1);

            index.add(5L, new float[]{0.0f, 0.0f});
            assertThat(index.size()).isEqualTo(2);

            List<SearchResult> results = index.search(new float[]{0.0f, 0.0f}, 2);
            assertThat(results).extracting(SearchResult::pointId).containsExactly(5L, 6L);
            assertThat(results.get(0).score()).isEqualTo(0.0f);
        }
    }

    @ParameterizedTest
    @EnumSource(DistanceFunction.class)
    @DisplayName("Randomized interleaved add/upsert/delete/search matches ScalarDistance Map oracle")
    void testRandomizedAddDeleteSearchAgainstOracle(DistanceFunction function) {
        final int dim = 16;
        final int ops = 400;
        final int keySpace = 80;
        final int topK = 5;

        Random random = new Random(12345L);
        Map<Long, float[]> oracle = new HashMap<>();

        try (FlatIndex index = new FlatIndex(dim, function)) {
            for (int step = 0; step < ops; step++) {
                int action = random.nextInt(10);
                long id = random.nextInt(keySpace);

                if (action < 5) {
                    float[] vec = randomVector(random, dim, -5.0f, 5.0f);
                    index.add(id, vec);
                    oracle.put(id, vec);
                } else if (action < 8) {
                    boolean actualDeleted = index.delete(id);
                    boolean expectedDeleted = oracle.remove(id) != null;
                    assertThat(actualDeleted).isEqualTo(expectedDeleted);
                } else {
                    assertThat(index.size()).isEqualTo(oracle.size());
                    float[] query = randomVector(random, dim, -5.0f, 5.0f);

                    List<SearchResult> expectedAll = new ArrayList<>(oracle.size());
                    for (Map.Entry<Long, float[]> entry : oracle.entrySet()) {
                        float dist = ScalarDistance.compute(function, query, entry.getValue());
                        expectedAll.add(new SearchResult(entry.getKey(), dist));
                    }
                    Collections.sort(expectedAll);
                    int k = Math.min(topK, expectedAll.size());
                    List<SearchResult> expected = expectedAll.subList(0, k);

                    List<SearchResult> actual = index.search(query, topK);
                    assertThat(actual).hasSize(k);
                    for (SearchResult res : actual) {
                        assertThat(oracle).containsKey(res.pointId());
                    }
                    for (int r = 0; r < k; r++) {
                        SearchResult act = actual.get(r);
                        SearchResult exp = expected.get(r);
                        assertThat(act.pointId() == exp.pointId() || isWithinTolerance(act.score(), exp.score()))
                            .isTrue();
                        assertThat(isWithinTolerance(act.score(), exp.score())).isTrue();
                    }
                }
                assertThat(index.size()).isEqualTo(oracle.size());
            }
        }
    }

    // --- Off-Heap Growth, Churn, Lifecycle & Overflow Tests ---

    @Test
    @DisplayName("Doubling growth across 16 -> 32 -> 64 -> 128 preserves exact search results")
    void testDoublingGrowthPreservesResults() {
        final int dim = 32;
        final int total = 100;
        Random random = new Random(99L);
        Map<Long, float[]> vectors = new HashMap<>();

        try (FlatIndex index = new FlatIndex(dim, DistanceFunction.EUCLIDEAN)) {
            for (int i = 0; i < total; i++) {
                float[] v = randomVector(random, dim, -10.0f, 10.0f);
                vectors.put((long) i, v);
                index.add(i, v);

                if (i == 15 || i == 31 || i == 63 || i == total - 1) {
                    assertThat(index.size()).isEqualTo(i + 1);
                    float[] query = randomVector(random, dim, -10.0f, 10.0f);
                    List<SearchResult> expected = new ArrayList<>();
                    for (Map.Entry<Long, float[]> entry : vectors.entrySet()) {
                        expected.add(new SearchResult(
                            entry.getKey(), ScalarDistance.compute(DistanceFunction.EUCLIDEAN, query, entry.getValue())
                        ));
                    }
                    Collections.sort(expected);
                    List<SearchResult> actual = index.search(query, 5);
                    assertThat(actual).hasSize(5);
                    for (int r = 0; r < 5; r++) {
                        assertThat(actual.get(r).pointId() == expected.get(r).pointId()
                            || isWithinTolerance(actual.get(r).score(), expected.get(r).score())).isTrue();
                        assertThat(isWithinTolerance(actual.get(r).score(), expected.get(r).score())).isTrue();
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("Add, delete, and re-add across multiple capacity doublings matches scalar oracle")
    void testChurnAcrossGrowthBoundaries() {
        final int dim = 17;
        Random random = new Random(777L);
        Map<Long, float[]> oracle = new HashMap<>();

        try (FlatIndex index = new FlatIndex(dim, DistanceFunction.COSINE)) {
            for (long id = 0; id < 80; id++) {
                float[] v = randomVector(random, dim, -5.0f, 5.0f);
                v[0] = 1.0f;
                index.add(id, v);
                oracle.put(id, v);
            }
            for (long id = 0; id < 60; id += 2) {
                assertThat(index.delete(id)).isTrue();
                oracle.remove(id);
            }
            for (long id = 80; id < 150; id++) {
                float[] v = randomVector(random, dim, -5.0f, 5.0f);
                v[0] = 1.0f;
                index.add(id, v);
                oracle.put(id, v);
            }
            assertThat(index.size()).isEqualTo(oracle.size());

            float[] query = randomVector(random, dim, -5.0f, 5.0f);
            query[0] = 1.0f;
            List<SearchResult> expected = new ArrayList<>();
            for (Map.Entry<Long, float[]> entry : oracle.entrySet()) {
                expected.add(new SearchResult(
                    entry.getKey(), ScalarDistance.compute(DistanceFunction.COSINE, query, entry.getValue())
                ));
            }
            Collections.sort(expected);

            List<SearchResult> actual = index.search(query, 10);
            assertThat(actual).hasSize(10);
            for (int r = 0; r < 10; r++) {
                assertThat(actual.get(r).pointId() == expected.get(r).pointId()
                    || isWithinTolerance(actual.get(r).score(), expected.get(r).score())).isTrue();
                assertThat(isWithinTolerance(actual.get(r).score(), expected.get(r).score())).isTrue();
            }
        }
    }

    @Test
    @DisplayName("Extreme dimension and offset math guard against overflow instead of wrapping")
    void testOverflowGuard() {
        assertThatThrownBy(() -> FlatIndex.checkedByteSize(1 << 30, 1L << 34))
            .isInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> FlatIndex.checkedByteSize(Integer.MAX_VALUE, (long) Integer.MAX_VALUE * Float.BYTES))
            .isInstanceOf(ArithmeticException.class);
        try (OffHeapMemorySegment seg = new OffHeapMemorySegment(64)) {
            assertThatThrownBy(() -> VectorDistance.compute(
                DistanceFunction.EUCLIDEAN, seg.rawSegment(), Long.MAX_VALUE - 4, seg.rawSegment(), 0L, 4
            )).isInstanceOf(ArithmeticException.class);
            assertThatThrownBy(() -> VectorDistance.compute(
                DistanceFunction.EUCLIDEAN, seg.rawSegment(), 0L, seg.rawSegment(), Long.MAX_VALUE - 4, 4
            )).isInstanceOf(ArithmeticException.class);
        }
    }

    @Test
    @DisplayName("Operations after close() throw IllegalStateException")
    void testUseAfterCloseThrows() {
        FlatIndex index = new FlatIndex(2, DistanceFunction.EUCLIDEAN);
        index.add(1L, new float[]{1.0f, 2.0f});
        index.close();
        index.close(); // idempotent

        assertThatThrownBy(() -> index.add(2L, new float[]{1.0f, 2.0f}))
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> index.delete(1L))
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> index.search(new float[]{1.0f, 2.0f}, 1))
            .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("Heap boundary tie-breaking keeps smallest pointIds deterministically without evicting tighter ties")
    void testHeapBoundaryTieBreakOrder() {
        try (FlatIndex index = new FlatIndex(2, DistanceFunction.EUCLIDEAN)) {
            float[] query = new float[]{0.0f, 0.0f};
            // Exact tied vectors at squared distance 4.0 plus one closer and two farther points
            index.add(30L, new float[]{2.0f, 0.0f});
            index.add(10L, new float[]{2.0f, 0.0f});
            index.add(40L, new float[]{2.0f, 0.0f}); // fills k=3 heap as current tied worst (40)
            index.add(20L, new float[]{2.0f, 0.0f}); // smaller id beats tied worst 40, leaving 30 as worst
            index.add(50L, new float[]{2.0f, 0.0f}); // larger id rejected at full heap boundary
            index.add(1L, new float[]{1.0f, 0.0f});  // closest (dist 1.0)
            index.add(5L, new float[]{2.0f, 0.0f});  // smallest tied id displaces 20
            index.add(100L, new float[]{5.0f, 0.0f});

            List<SearchResult> results = index.search(query, 3);
            assertThat(results).extracting(SearchResult::pointId).containsExactly(1L, 5L, 10L);
            assertThat(results.get(0).score()).isEqualTo(1.0f);
            assertThat(results.get(1).score()).isEqualTo(4.0f);
            assertThat(results.get(2).score()).isEqualTo(4.0f);
        }
    }

    @Test
    @DisplayName("forEach() visits live entries in slot order with a reusable callback buffer")
    void testForEachEnumeratesInSlotOrderAndReusableBuffer() {
        try (FlatIndex index = new FlatIndex(2, DistanceFunction.EUCLIDEAN)) {
            index.add(10L, new float[]{1.0f, 2.0f});
            index.add(20L, new float[]{3.0f, 4.0f});
            index.add(30L, new float[]{5.0f, 6.0f});
            assertThat(index.delete(10L)).isTrue(); // slot 0 receives 30L via swap-remove

            List<Long> seenIds = new ArrayList<>();
            List<float[]> copiedVecs = new ArrayList<>();
            float[][] capturedRefs = new float[2][];
            AtomicInteger idx = new AtomicInteger();

            index.forEach((vec, id) -> {
                seenIds.add(id);
                copiedVecs.add(vec.clone());
                capturedRefs[idx.getAndIncrement()] = vec;
            });

            assertThat(seenIds).containsExactly(30L, 20L);
            assertThat(copiedVecs.get(0)).containsExactly(5.0f, 6.0f);
            assertThat(copiedVecs.get(1)).containsExactly(3.0f, 4.0f);
            assertThat(capturedRefs[0]).isSameAs(capturedRefs[1]);

            assertThatThrownBy(() -> index.forEach(null)).isInstanceOf(IllegalArgumentException.class);
        }

        FlatIndex closedIndex = new FlatIndex(2, DistanceFunction.EUCLIDEAN);
        closedIndex.close();
        assertThatThrownBy(() -> closedIndex.forEach((v, id) -> {})).isInstanceOf(IllegalStateException.class);
    }
}
