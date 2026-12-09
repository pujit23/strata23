package tech.pujit.strata.core.distance;

import jdk.incubator.vector.FloatVector;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tech.pujit.strata.core.memory.OffHeapMemorySegment;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ScalarDifferentialTest {

    private static final int[] DIMENSIONS = {1, 2, 3, 7, 8, 15, 16, 17, 33, 100, 128, 768, 1000};
    private static final int PAIRS_PER_TEST = 200;
    private static final double FLOAT_EPS = Math.scalb(1.0, -24); // 2^-24
    /*
     * Dot-product tolerance: max(1e-4f * max(1, |simd|, |scalar|), k * 2^-24 * sum(|a_i * b_i|)).
     * Across 4/8/16/32 lanes (mul+add, FMA, and FloatVector SPECIES_128/256/512) on the 200
     * seeded dim=768 [-1000, 1000] pairs, maxObserved diff / (eps * sum(|a_i * b_i|)) was
     * 1.591188 (FMA 8 lanes, pair 157); k = 8 is the smallest power of two with >= 4x headroom (5.03x).
     */
    private static final int DOT_PRODUCT_ABS_SUM_FACTOR = 8;

    public static boolean isWithinTolerance(float simd, float scalar) {
        float diff = Math.abs(simd - scalar);
        float maxVal = Math.max(1.0f, Math.max(Math.abs(simd), Math.abs(scalar)));
        return diff <= 1e-4f * maxVal;
    }

    static double allowedTolerance(
        DistanceFunction function,
        float simd,
        float scalar,
        float[] a,
        float[] b
    ) {
        double relAllowed = 1e-4f * Math.max(1.0f, Math.max(Math.abs(simd), Math.abs(scalar)));
        if (function != DistanceFunction.DOT_PRODUCT) {
            return relAllowed;
        }
        double cancellationBound = DOT_PRODUCT_ABS_SUM_FACTOR * FLOAT_EPS * absDotSum(a, b);
        return Math.max(relAllowed, cancellationBound);
    }

    static boolean isWithinDifferentialTolerance(
        DistanceFunction function,
        float simd,
        float scalar,
        float[] a,
        float[] b
    ) {
        if (function != DistanceFunction.DOT_PRODUCT) {
            return isWithinTolerance(simd, scalar);
        }
        double diff = Math.abs((double) simd - scalar);
        return diff <= allowedTolerance(function, simd, scalar, a, b);
    }

    record TestConfig(int dimension, DistanceFunction function, float minVal, float maxVal) {
        @Override
        public String toString() {
            return "dim=" + dimension + ", func=" + function + ", range=[" + minVal + ", " + maxVal + "]";
        }
    }

    static Stream<TestConfig> differentialConfigs() {
        List<TestConfig> configs = new ArrayList<>();
        float[][] ranges = {
            {-1.0f, 1.0f},
            {-1000.0f, 1000.0f}
        };

        for (int dim : DIMENSIONS) {
            for (DistanceFunction func : DistanceFunction.values()) {
                for (float[] range : ranges) {
                    configs.add(new TestConfig(dim, func, range[0], range[1]));
                }
            }
        }
        return configs.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("differentialConfigs")
    @DisplayName("SIMD kernel matches scalar reference within relative tolerance")
    void testDifferential(TestConfig config) {
        Random random = new Random(42);
        for (int p = 0; p < PAIRS_PER_TEST; p++) {
            float[] a = randomVector(random, config.dimension(), config.minVal(), config.maxVal());
            float[] b = randomVector(random, config.dimension(), config.minVal(), config.maxVal());

            float simd = VectorDistance.compute(config.function(), a, b);
            float scalar = ScalarDistance.compute(config.function(), a, b);

            final int pair = p;
            assertThat(isWithinDifferentialTolerance(config.function(), simd, scalar, a, b))
                .withFailMessage(() -> failureMessage("Mismatch", config, pair, simd, scalar, a, b))
                .isTrue();
        }
    }

    @ParameterizedTest(name = "{0} (MemorySegment)")
    @MethodSource("differentialConfigs")
    @DisplayName("MemorySegment SIMD kernel matches scalar reference within relative tolerance")
    void testDifferentialMemorySegment(TestConfig config) {
        Random random = new Random(42);
        long strideBytes = (long) config.dimension() * Float.BYTES;
        long offsetA = strideBytes;      // non-zero slot 1
        long offsetB = strideBytes * 2L; // non-zero slot 2
        try (OffHeapMemorySegment seg = new OffHeapMemorySegment(strideBytes * 3L)) {
            for (int p = 0; p < PAIRS_PER_TEST; p++) {
                float[] a = randomVector(random, config.dimension(), config.minVal(), config.maxVal());
                float[] b = randomVector(random, config.dimension(), config.minVal(), config.maxVal());
                seg.copyFromFloatArray(a, offsetA);
                seg.copyFromFloatArray(b, offsetB);

                float simd = VectorDistance.compute(
                    config.function(), seg.rawSegment(), offsetA, seg.rawSegment(), offsetB, config.dimension()
                );
                float scalar = ScalarDistance.compute(config.function(), a, b);

                final int pair = p;
                assertThat(isWithinDifferentialTolerance(config.function(), simd, scalar, a, b))
                    .withFailMessage(() -> failureMessage("MemorySegment mismatch", config, pair, simd, scalar, a, b))
                    .isTrue();
            }
        }
    }

    @Test
    @DisplayName("Zero vector vs non-zero for COSINE returns exactly 1.0f in both implementations")
    void testCosineZeroVector() {
        Random random = new Random(42);
        for (int dim : DIMENSIONS) {
            float[] zero = new float[dim];
            float[] nonZero = randomVector(random, dim, -10.0f, 10.0f);
            // Ensure at least one element is non-zero
            nonZero[0] = 1.0f;

            float simdZeroA = VectorDistance.compute(DistanceFunction.COSINE, zero, nonZero);
            float scalarZeroA = ScalarDistance.compute(DistanceFunction.COSINE, zero, nonZero);
            assertThat(simdZeroA).isEqualTo(1.0f);
            assertThat(scalarZeroA).isEqualTo(1.0f);

            float simdZeroB = VectorDistance.compute(DistanceFunction.COSINE, nonZero, zero);
            float scalarZeroB = ScalarDistance.compute(DistanceFunction.COSINE, nonZero, zero);
            assertThat(simdZeroB).isEqualTo(1.0f);
            assertThat(scalarZeroB).isEqualTo(1.0f);

            float simdBothZero = VectorDistance.compute(DistanceFunction.COSINE, zero, zero);
            float scalarBothZero = ScalarDistance.compute(DistanceFunction.COSINE, zero, zero);
            assertThat(simdBothZero).isEqualTo(1.0f);
            assertThat(scalarBothZero).isEqualTo(1.0f);
        }
    }

    @Test
    @DisplayName("Identical vectors return consistent distances in both implementations")
    void testIdenticalVectors() {
        Random random = new Random(42);
        for (int dim : DIMENSIONS) {
            float[] a = randomVector(random, dim, -100.0f, 100.0f);
            // Ensure non-zero for cosine
            a[0] = 1.0f;

            float simdEuclid = VectorDistance.compute(DistanceFunction.EUCLIDEAN, a, a);
            float scalarEuclid = ScalarDistance.compute(DistanceFunction.EUCLIDEAN, a, a);
            assertThat(simdEuclid).isEqualTo(0.0f);
            assertThat(scalarEuclid).isEqualTo(0.0f);

            float simdCosine = VectorDistance.compute(DistanceFunction.COSINE, a, a);
            float scalarCosine = ScalarDistance.compute(DistanceFunction.COSINE, a, a);
            assertThat(isWithinTolerance(simdCosine, scalarCosine)).isTrue();
            assertThat(simdCosine).isCloseTo(0.0f, org.assertj.core.api.Assertions.offset(1e-4f));

            float simdDot = VectorDistance.compute(DistanceFunction.DOT_PRODUCT, a, a);
            float scalarDot = ScalarDistance.compute(DistanceFunction.DOT_PRODUCT, a, a);
            assertThat(isWithinTolerance(simdDot, scalarDot)).isTrue();
        }
    }

    @Test
    @DisplayName("Null input throws IllegalArgumentException with identical message")
    void testNullInput() {
        float[] valid = new float[]{1.0f, 2.0f};

        for (DistanceFunction func : DistanceFunction.values()) {
            assertThatThrownBy(() -> VectorDistance.compute(func, null, valid))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Vectors must not be null");

            assertThatThrownBy(() -> ScalarDistance.compute(func, null, valid))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Vectors must not be null");

            assertThatThrownBy(() -> VectorDistance.compute(func, valid, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Vectors must not be null");

            assertThatThrownBy(() -> ScalarDistance.compute(func, valid, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Vectors must not be null");
        }
    }

    @Test
    @DisplayName("Mismatched lengths throw IllegalArgumentException with identical message")
    void testMismatchedLengths() {
        float[] a = new float[]{1.0f, 2.0f, 3.0f};
        float[] b = new float[]{1.0f, 2.0f};

        for (DistanceFunction func : DistanceFunction.values()) {
            assertThatThrownBy(() -> VectorDistance.compute(func, a, b))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Vector dimension mismatch: 3 != 2");

            assertThatThrownBy(() -> ScalarDistance.compute(func, a, b))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Vector dimension mismatch: 3 != 2");
        }
    }

    @Test
    @DisplayName("MemorySegment compute validates inputs and slice bounds")
    void testMemorySegmentValidation() {
        try (OffHeapMemorySegment segA = new OffHeapMemorySegment(16L);
             OffHeapMemorySegment segB = new OffHeapMemorySegment(16L)) {
            assertThatThrownBy(() -> VectorDistance.compute(null, segA.rawSegment(), 0L, segB.rawSegment(), 0L, 4))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> VectorDistance.compute(DistanceFunction.EUCLIDEAN, null, 0L, segB.rawSegment(), 0L, 4))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> VectorDistance.compute(DistanceFunction.EUCLIDEAN, segA.rawSegment(), 0L, null, 0L, 4))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> VectorDistance.compute(DistanceFunction.EUCLIDEAN, segA.rawSegment(), 0L, segB.rawSegment(), 0L, 0))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> VectorDistance.compute(DistanceFunction.EUCLIDEAN, segA.rawSegment(), 0L, segB.rawSegment(), 0L, -1))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> VectorDistance.compute(DistanceFunction.EUCLIDEAN, segA.rawSegment(), -4L, segB.rawSegment(), 0L, 4))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> VectorDistance.compute(DistanceFunction.EUCLIDEAN, segA.rawSegment(), 0L, segB.rawSegment(), -4L, 4))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> VectorDistance.compute(DistanceFunction.EUCLIDEAN, segA.rawSegment(), 4L, segB.rawSegment(), 0L, 4))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> VectorDistance.compute(DistanceFunction.EUCLIDEAN, segA.rawSegment(), 0L, segB.rawSegment(), 4L, 4))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("Dot-product tolerance rejects 2x allowed perturbation and accepts 0.5x allowed")
    void testDotProductTolerancePerturbationBounds() {
        int dim = 768;
        Random random = new Random(42);
        int checked = 0;
        for (int p = 0; p < PAIRS_PER_TEST; p++) {
            float[] a = randomVector(random, dim, -1000.0f, 1000.0f);
            float[] b = randomVector(random, dim, -1000.0f, 1000.0f);
            if (p != 0 && p != 1 && p != 47 && p != 157) {
                continue;
            }
            float simd = VectorDistance.compute(DistanceFunction.DOT_PRODUCT, a, b);
            float scalar = ScalarDistance.compute(DistanceFunction.DOT_PRODUCT, a, b);
            double allowed = allowedTolerance(DistanceFunction.DOT_PRODUCT, simd, scalar, a, b);

            float overPerturbed = (float) (simd + Math.copySign(2.0 * allowed, simd - scalar));
            float underPerturbed = (float) (simd - Math.copySign(0.5 * allowed, simd - scalar));

            assertThat(isWithinDifferentialTolerance(DistanceFunction.DOT_PRODUCT, overPerturbed, scalar, a, b))
                .withFailMessage("Expected 2x allowed perturbation to fail at pair=%d", p)
                .isFalse();
            assertThat(isWithinDifferentialTolerance(DistanceFunction.DOT_PRODUCT, underPerturbed, scalar, a, b))
                .withFailMessage("Expected 0.5x allowed perturbation to pass at pair=%d", p)
                .isTrue();
            checked++;
        }
        assertThat(checked).isEqualTo(4);
    }

    @Test
    @DisplayName("Dot-product tolerance catches off-by-one dropped tail element")
    void testDotProductToleranceRejectsDroppedTailTerm() {
        int dim = 768;
        Random random = new Random(42);
        int eligiblePairs = 0;
        for (int p = 0; p < PAIRS_PER_TEST; p++) {
            float[] a = randomVector(random, dim, -1000.0f, 1000.0f);
            float[] b = randomVector(random, dim, -1000.0f, 1000.0f);
            float scalar = ScalarDistance.compute(DistanceFunction.DOT_PRODUCT, a, b);
            float buggy = VectorDistance.compute(
                DistanceFunction.DOT_PRODUCT,
                Arrays.copyOf(a, dim - 1),
                Arrays.copyOf(b, dim - 1)
            );
            double allowed = allowedTolerance(DistanceFunction.DOT_PRODUCT, buggy, scalar, a, b);
            double droppedTerm = Math.abs((double) a[dim - 1] * b[dim - 1]);
            if (droppedTerm > allowed) {
                eligiblePairs++;
                final int pair = p;
                assertThat(isWithinDifferentialTolerance(DistanceFunction.DOT_PRODUCT, buggy, scalar, a, b))
                    .withFailMessage("Expected off-by-one kernel to fail at pair=%d (droppedTerm=%s, allowed=%s)",
                        pair, droppedTerm, allowed)
                    .isFalse();
            }
        }
        assertThat(eligiblePairs).isEqualTo(198);
    }

    private static String failureMessage(
        String label,
        TestConfig config,
        int pair,
        float simd,
        float scalar,
        float[] a,
        float[] b
    ) {
        double diff = Math.abs((double) simd - scalar);
        double allowed = allowedTolerance(config.function(), simd, scalar, a, b);
        return String.format(
            "%s for %s: pair=%d, simd=%s, scalar=%s, diff=%s, allowed=%s, absDotSum=%s, vectorBits=%d",
            label, config, pair, simd, scalar, diff, allowed, absDotSum(a, b),
            FloatVector.SPECIES_PREFERRED.vectorBitSize()
        );
    }

    private static double absDotSum(float[] a, float[] b) {
        double sum = 0.0;
        for (int i = 0; i < a.length; i++) {
            sum += Math.abs((double) a[i] * b[i]);
        }
        return sum;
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
