package tech.pujit.strata.core.quantize;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.distance.ScalarDistance;
import tech.pujit.strata.core.memory.OffHeapMemorySegment;

import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductQuantizerTest {

    private static final double FLOAT_EPS = Math.pow(2.0, -24);

    private static float[][] randomUniformSample(int count, int dim, long seed) {
        Random random = new Random(seed);
        float[][] sample = new float[count][dim];
        for (int i = 0; i < count; i++) {
            for (int d = 0; d < dim; d++) {
                sample[i][d] = random.nextFloat() * 20.0f - 10.0f;
            }
        }
        return sample;
    }

    private static double subspaceNearestMseDouble(float[][] sample, int offset, int subDim, int k, float[] centroids) {
        double sse = 0.0;
        for (float[] row : sample) {
            int best = KMeans.nearestCentroid(row, offset, centroids, 0, k, subDim);
            int cBase = best * subDim;
            for (int j = 0; j < subDim; j++) {
                double diff = (double) row[offset + j] - centroids[cBase + j];
                sse += diff * diff;
            }
        }
        return sse / sample.length;
    }

    @Test
    @DisplayName("train validates parameters, sample size, finite elements, and hides raw 3-arg constructor")
    void testTrainValidation() {
        float[][] valid = randomUniformSample(256, 8, 1L);

        assertThatThrownBy(() -> ProductQuantizer.class.getConstructor(int.class, int.class, int.class))
            .isInstanceOf(NoSuchMethodException.class);

        assertThatThrownBy(() -> ProductQuantizer.train(null, 2, 42L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ProductQuantizer.train(new float[0][], 2, 42L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ProductQuantizer.train(randomUniformSample(255, 8, 2L), 2, 42L))
            .isInstanceOf(IllegalArgumentException.class);

        float[][] jagged = randomUniformSample(256, 8, 3L);
        jagged[12] = new float[6];
        assertThatThrownBy(() -> ProductQuantizer.train(jagged, 2, 42L)).isInstanceOf(IllegalArgumentException.class);

        float[][] withNullRow = randomUniformSample(256, 8, 4L);
        withNullRow[0] = null;
        assertThatThrownBy(() -> ProductQuantizer.train(withNullRow, 2, 42L)).isInstanceOf(IllegalArgumentException.class);

        float[][] emptyDim = new float[256][0];
        assertThatThrownBy(() -> ProductQuantizer.train(emptyDim, 1, 42L)).isInstanceOf(IllegalArgumentException.class);

        float[][] nanRow = randomUniformSample(256, 8, 5L);
        nanRow[5][3] = Float.NaN;
        assertThatThrownBy(() -> ProductQuantizer.train(nanRow, 2, 42L)).isInstanceOf(IllegalArgumentException.class);

        float[][] infRow = randomUniformSample(256, 8, 6L);
        infRow[9][7] = Float.POSITIVE_INFINITY;
        assertThatThrownBy(() -> ProductQuantizer.train(infRow, 2, 42L)).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> ProductQuantizer.train(valid, 0, 42L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ProductQuantizer.train(valid, 3, 42L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ProductQuantizer.train(valid, 9, 42L)).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> ProductQuantizer.train(valid, 2, 4, 42L))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("8");

        ProductQuantizer pq8 = ProductQuantizer.train(valid, 2, 8, 42L);
        assertThat(pq8.dimension()).isEqualTo(8);
        assertThat(pq8.subvectors()).isEqualTo(2);
    }

    @Test
    @DisplayName("Fixed seed gives bit-identical codes/centroids and split() keeps subspaces order-independent")
    void testDeterminismAndSubspaceSeedIndependence() {
        float[][] sampleA = randomUniformSample(320, 8, 11L);
        ProductQuantizer pq1 = ProductQuantizer.train(sampleA, 4, 99L);
        ProductQuantizer pq2 = ProductQuantizer.train(sampleA, 4, 99L);
        ProductQuantizer pqOtherSeed = ProductQuantizer.train(sampleA, 4, 100L);

        float[] query = new float[]{1.2f, -3.4f, 0.5f, 4.1f, -2.0f, 7.7f, -0.3f, 2.2f};
        byte[] c1 = pq1.encode(query);
        byte[] c2 = pq2.encode(query);
        assertThat(c1).isEqualTo(c2);
        assertThat(pq1.decode(c1)).isEqualTo(pq2.decode(c2));

        boolean anyDiffOtherSeed = false;
        for (int b = 0; b < 256; b++) {
            byte[] probe = new byte[]{(byte) b, (byte) b, (byte) b, (byte) b};
            assertThat(Arrays.equals(pq1.decode(probe), pq2.decode(probe))).isTrue();
            if (!Arrays.equals(pq1.decode(probe), pqOtherSeed.decode(probe))) {
                anyDiffOtherSeed = true;
            }
        }
        assertThat(anyDiffOtherSeed).isTrue();

        // Alter subspace 0 to < 256 unique values (changing its seeding path); subspaces 1..3 stay bit-identical.
        float[][] sampleB = randomUniformSample(320, 8, 11L);
        for (int i = 0; i < sampleB.length; i++) {
            sampleB[i][0] = i % 3;
            sampleB[i][1] = 0.0f;
        }
        ProductQuantizer pqMod = ProductQuantizer.train(sampleB, 4, 99L);
        for (int b = 0; b < 256; b++) {
            byte[] probe = new byte[]{0, (byte) b, (byte) b, (byte) b};
            float[] decOrig = pq1.decode(probe);
            float[] decMod = pqMod.decode(probe);
            assertThat(Arrays.copyOfRange(decMod, 2, 8))
                .isEqualTo(Arrays.copyOfRange(decOrig, 2, 8));
        }
    }

    @Test
    @DisplayName("Lloyd k-means handles empty clusters deterministically with non-increasing double MSE")
    void testMonotoneDoubleMseAndEmptyClusterSplit() {
        float[][] skewed = new float[320][4];
        Random rng = new Random(77L);
        // 255 distinct points tightly packed near origin + 65 outliers -> triggers empty cluster splits
        for (int i = 0; i < 255; i++) {
            skewed[i][0] = i * 1e-4f;
            skewed[i][1] = -i * 1e-4f;
            skewed[i][2] = i * 1e-4f;
            skewed[i][3] = i * 2e-4f;
        }
        for (int i = 255; i < 320; i++) {
            skewed[i][0] = (rng.nextFloat() - 0.5f) * 200.0f;
            skewed[i][1] = (rng.nextFloat() - 0.5f) * 200.0f;
            skewed[i][2] = (rng.nextFloat() - 0.5f) * 200.0f;
            skewed[i][3] = (rng.nextFloat() - 0.5f) * 200.0f;
        }

        for (int m = 0; m < 2; m++) {
            int offset = m * 2;
            double prevMse = Double.POSITIVE_INFINITY;
            for (int iter = 1; iter <= 12; iter++) {
                float[] c1 = KMeans.fit(skewed, offset, 2, ProductQuantizer.CENTROIDS, iter, 42L + m);
                float[] c2 = KMeans.fit(skewed, offset, 2, ProductQuantizer.CENTROIDS, iter, 42L + m);
                assertThat(c1).isEqualTo(c2);
                double mse = subspaceNearestMseDouble(skewed, offset, 2, ProductQuantizer.CENTROIDS, c1);
                System.out.printf("[KMEANS-MSE] m=%d iter=%d mse=%.6f%n", m, iter, mse);
                assertThat(mse).isLessThanOrEqualTo(prevMse);
                prevMse = mse;
            }
        }
        ProductQuantizer pq1 = ProductQuantizer.train(skewed, 2, 42L);
        ProductQuantizer pq2 = ProductQuantizer.train(skewed, 2, 42L);
        for (int b = 0; b < ProductQuantizer.CENTROIDS; b++) {
            float[] decoded = pq1.decode(new byte[]{(byte) b, (byte) b});
            float[] decoded2 = pq2.decode(new byte[]{(byte) b, (byte) b});
            assertThat(decoded).isEqualTo(decoded2);
            for (float v : decoded) {
                assertThat(Float.isFinite(v)).isTrue();
            }
        }

        // Checking monotone MSE across iterations on k=4, n=6 (empty cluster may arise on iter >= 1).
        float[][] direct = new float[][]{
            {0f, 0f},
            {10f, 0f},
            {10.1f, 0f},
            {10.2f, 0f},
            {50f, 0f},
            {90f, 0f}
        };
        double prevDirectMse = Double.POSITIVE_INFINITY;
        for (int iter = 1; iter <= 6; iter++) {
            float[] c1 = KMeans.fit(direct, 0, 2, 4, iter, 3L);
            float[] c2 = KMeans.fit(direct, 0, 2, 4, iter, 3L);
            assertThat(c1).isEqualTo(c2);
            for (float v : c1) {
                assertThat(Float.isFinite(v)).isTrue();
            }
            double mse = subspaceNearestMseDouble(direct, 0, 2, 4, c1);
            assertThat(mse).isLessThanOrEqualTo(prevDirectMse);
            prevDirectMse = mse;
        }
    }

    @Test
    @DisplayName("Per-subspace < 256 unique values (Case 1) and all-identical sample (Case 3) reconstruct with zero error")
    void testLowCardinalitySubspaceAndIdenticalSample() {
        Random rng = new Random(19L);
        float[][] lowCard = new float[300][4];
        for (int i = 0; i < 300; i++) {
            lowCard[i][0] = i % 4; // only 4 distinct values in subspace 0, while full vectors are all distinct
            lowCard[i][1] = i + rng.nextFloat() * 0.1f;
            lowCard[i][2] = -i - rng.nextFloat() * 0.2f;
            lowCard[i][3] = i * 0.5f;
        }
        ProductQuantizer pqLow = ProductQuantizer.train(lowCard, 4, 42L);
        ProductQuantizer pqLowCopy = ProductQuantizer.train(lowCard, 4, 42L);
        for (float[] vec : lowCard) {
            byte[] c = pqLow.encode(vec);
            assertThat(c).isEqualTo(pqLowCopy.encode(vec));
            float[] dec = pqLow.decode(c);
            assertThat(dec[0]).isEqualTo(vec[0]);
            for (float v : dec) {
                assertThat(Float.isFinite(v)).isTrue();
            }
        }

        float[][] identical = new float[300][4];
        float[] proto = new float[]{1.5f, -2.25f, 3.0f, 0.5f};
        for (int i = 0; i < identical.length; i++) {
            identical[i] = proto.clone();
        }
        ProductQuantizer pqIdent = ProductQuantizer.train(identical, 2, 7L);
        assertThat(subspaceNearestMseDouble(identical, 0, 4, 1, proto)).isEqualTo(0.0);
        assertThat(pqIdent.decode(pqIdent.encode(proto))).isEqualTo(proto);
        double identSse = 0.0;
        for (float[] vec : identical) {
            float[] dec = pqIdent.decode(pqIdent.encode(vec));
            for (int d = 0; d < 4; d++) {
                double diff = (double) vec[d] - dec[d];
                identSse += diff * diff;
            }
        }
        assertThat(identSse).isEqualTo(0.0);
    }

    @Test
    @DisplayName("subvectors=1 and subvectors=dimension yield bit-exact ADC vs ScalarDistance")
    void testExtremeSubvectorCountsBitExact() {
        float[][] sample = randomUniformSample(300, 8, 55L);
        ProductQuantizer pq1 = ProductQuantizer.train(sample, 1, 12L);
        ProductQuantizer pq8 = ProductQuantizer.train(sample, 8, 12L);
        float[][] queries = randomUniformSample(30, 8, 56L);

        for (ProductQuantizer pq : new ProductQuantizer[]{pq1, pq8}) {
            for (DistanceFunction fn : new DistanceFunction[]{DistanceFunction.EUCLIDEAN, DistanceFunction.DOT_PRODUCT}) {
                for (int q = 0; q < queries.length; q++) {
                    float[] table = pq.distanceTable(queries[q], fn);
                    byte[] code = pq.encode(sample[q]);
                    float adc = 0.0f;
                    for (int m = 0; m < pq.subvectors(); m++) {
                        adc += table[m * 256 + (code[m] & 0xFF)];
                    }
                    float scalar = ScalarDistance.compute(fn, queries[q], pq.decode(code));
                    assertThat(Float.floatToRawIntBits(adc)).isEqualTo(Float.floatToRawIntBits(scalar));
                }
            }
        }
    }

    @Test
    @DisplayName("encode, encodeInto, decode, and centroid tie-breaking uphold unsigned-byte and bounds contracts")
    void testEncodeIntoDecodeAndTieBreak() {
        float[][] sample = randomUniformSample(280, 8, 21L);
        ProductQuantizer pq = ProductQuantizer.train(sample, 4, 21L);

        float[] probe = sample[17];
        byte[] heapCode = pq.encode(probe);
        for (byte b : heapCode) {
            int unsigned = b & 0xFF;
            assertThat(unsigned).isBetween(0, 255);
        }

        try (OffHeapMemorySegment seg = new OffHeapMemorySegment(32L)) {
            seg.rawSegment().set(ValueLayout.JAVA_BYTE, 3L, (byte) 0x5A);
            seg.rawSegment().set(ValueLayout.JAVA_BYTE, 8L, (byte) 0xA5);
            pq.encodeInto(probe, seg.rawSegment(), 4L);
            byte[] offHeapRead = new byte[4];
            for (int m = 0; m < 4; m++) {
                offHeapRead[m] = seg.rawSegment().get(ValueLayout.JAVA_BYTE, 4L + m);
            }
            assertThat(offHeapRead).isEqualTo(heapCode);
            assertThat(seg.rawSegment().get(ValueLayout.JAVA_BYTE, 3L)).isEqualTo((byte) 0x5A);
            assertThat(seg.rawSegment().get(ValueLayout.JAVA_BYTE, 8L)).isEqualTo((byte) 0xA5);

            assertThatThrownBy(() -> pq.encodeInto(probe, null, 0L)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> pq.encodeInto(probe, seg.rawSegment(), -1L)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> pq.encodeInto(probe, seg.rawSegment(), 29L)).isInstanceOf(IllegalArgumentException.class);
        }

        assertThatThrownBy(() -> pq.encode(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> pq.encode(new float[7])).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> pq.encode(new float[]{1f, Float.NaN, 0f, 0f, 0f, 0f, 0f, 0f}))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> pq.decode(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> pq.decode(new byte[3])).isInstanceOf(IllegalArgumentException.class);

        // Equidistant query picks the lowest centroid index among ties.
        float[][] tieSample = new float[256][1];
        for (int i = 0; i < 256; i++) {
            tieSample[i][0] = i == 0 ? -1.0f : (i == 1 ? 1.0f : -1000.0f - i);
        }
        ProductQuantizer pqTie = ProductQuantizer.train(tieSample, 1, 5L);
        int idxMinus1 = -1;
        int idxPlus1 = -1;
        for (int c = 0; c < 256; c++) {
            float val = pqTie.decode(new byte[]{(byte) c})[0];
            if (val == -1.0f) {
                idxMinus1 = c;
            } else if (val == 1.0f) {
                idxPlus1 = c;
            }
        }
        assertThat(idxMinus1).isNotNegative();
        assertThat(idxPlus1).isNotNegative();
        int chosen = pqTie.encode(new float[]{0.0f})[0] & 0xFF;
        assertThat(chosen).isEqualTo(Math.min(idxMinus1, idxPlus1));
    }

    @Test
    @DisplayName("ADC identity matches ScalarDistance within Higham sum bound and rejects COSINE / invalid LUT calls")
    void testAdcIdentityAndValidation() {
        int dim = 32;
        int subvectors = 8;
        float[][] sample = randomUniformSample(600, dim, 101L);
        ProductQuantizer pq = ProductQuantizer.train(sample, subvectors, 101L);
        float[][] queries = randomUniformSample(40, dim, 102L);
        float[][] targets = randomUniformSample(40, dim, 103L);
        double gamma = ((dim - 1) * FLOAT_EPS) / (1.0 - (dim - 1) * FLOAT_EPS);
        double maxObsRatio = 0.0;

        float[] tableScratch = new float[subvectors * 256];
        for (DistanceFunction fn : new DistanceFunction[]{DistanceFunction.EUCLIDEAN, DistanceFunction.DOT_PRODUCT}) {
            for (int q = 0; q < queries.length; q++) {
                float[] query = queries[q];
                pq.distanceTableInto(query, fn, tableScratch);
                assertThat(tableScratch).isEqualTo(pq.distanceTable(query, fn));

                byte[] code = pq.encode(targets[q]);
                float[] decoded = pq.decode(code);
                float adc = 0.0f;
                for (int m = 0; m < subvectors; m++) {
                    adc += tableScratch[m * 256 + (code[m] & 0xFF)];
                }
                float exact = ScalarDistance.compute(fn, query, decoded);
                double absSum = 0.0;
                for (int d = 0; d < dim; d++) {
                    if (fn == DistanceFunction.EUCLIDEAN) {
                        double diff = (double) query[d] - decoded[d];
                        absSum += diff * diff;
                    } else {
                        absSum += Math.abs((double) query[d] * decoded[d]);
                    }
                }
                double bound = 2.0 * gamma * absSum;
                double err = Math.abs((double) adc - exact);
                maxObsRatio = Math.max(maxObsRatio, absSum == 0.0 ? 0.0 : err / (FLOAT_EPS * absSum));
                assertThat(err).isLessThanOrEqualTo(bound);

                if (bound > 0.0) {
                    double perturbed = (double) adc + 2.0 * bound + 1e-4;
                    assertThat(Math.abs(perturbed - exact)).isGreaterThan(bound);
                }
            }
        }
        System.out.printf("[PQ-ADC] maxObservedRatio=%.4f (boundMultiplier=%.2f)%n", maxObsRatio, 2.0 * (dim - 1));

        float[] validQ = queries[0];
        assertThatThrownBy(() -> pq.distanceTable(validQ, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> pq.distanceTable(validQ, DistanceFunction.COSINE))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("COSINE");
        assertThatThrownBy(() -> pq.distanceTableInto(validQ, DistanceFunction.COSINE, tableScratch))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> pq.distanceTableInto(validQ, DistanceFunction.EUCLIDEAN, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> pq.distanceTableInto(validQ, DistanceFunction.EUCLIDEAN, new float[10]))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> pq.distanceTable(new float[dim - 1], DistanceFunction.EUCLIDEAN))
            .isInstanceOf(IllegalArgumentException.class);
        float[] badQ = validQ.clone();
        badQ[0] = Float.NEGATIVE_INFINITY;
        assertThatThrownBy(() -> pq.distanceTable(badQ, DistanceFunction.EUCLIDEAN))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("PQ reconstruction MSE is below global-mean baseline on clustered test sample")
    void testQuantizationErrorBelowGlobalMeanOnMeasuredTestSample() {
        Random rng = new Random(7L);
        int n = 1000;
        int dim = 32;
        float[][] centers = new float[20][dim];
        for (int c = 0; c < centers.length; c++) {
            for (int d = 0; d < dim; d++) {
                centers[c][d] = (float) (rng.nextGaussian() * 2.0);
            }
        }
        float[][] clustered = new float[n][dim];
        float[] mean = new float[dim];
        for (int i = 0; i < n; i++) {
            float[] center = centers[rng.nextInt(centers.length)];
            for (int d = 0; d < dim; d++) {
                float val = center[d] + (float) (rng.nextGaussian() * 0.25);
                clustered[i][d] = val;
                mean[d] += val;
            }
        }
        for (int d = 0; d < dim; d++) {
            mean[d] /= n;
        }

        double baselineMse = subspaceNearestMseDouble(clustered, 0, dim, 1, mean);
        ProductQuantizer pq = ProductQuantizer.train(clustered, 8, 42L);
        double pqSse = 0.0;
        for (float[] vec : clustered) {
            float[] dec = pq.decode(pq.encode(vec));
            for (int d = 0; d < dim; d++) {
                double diff = (double) vec[d] - dec[d];
                pqSse += diff * diff;
            }
        }
        double pqMse = pqSse / n;
        System.out.printf("[PQ-MSE] baselineMeanMse=%.4f pqMse=%.4f%n", baselineMse, pqMse);
        assertThat(pqMse).isLessThan(baselineMse);
    }
}
