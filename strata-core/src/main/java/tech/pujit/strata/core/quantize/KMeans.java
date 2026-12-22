package tech.pujit.strata.core.quantize;

import java.util.Arrays;
import java.util.SplittableRandom;

/**
 * Deterministic scalar Lloyd's k-means trainer and nearest-centroid lookup for Product Quantization.
 */
final class KMeans {

    private KMeans() {
    }

    static float[] fit(float[][] sample, int offset, int subDim, int k, int maxIterations, long seed) {
        int n = sample.length;
        float[] centroids = new float[k * subDim];
        int[] unique = uniqueSubvectors(sample, offset, subDim);
        if (unique.length < k) {
            for (int c = 0; c < k; c++) {
                System.arraycopy(sample[unique[c % unique.length]], offset, centroids, c * subDim, subDim);
            }
            return centroids;
        }
        SplittableRandom rng = new SplittableRandom(seed);
        for (int c = 0; c < k; c++) {
            int pick = c + rng.nextInt(unique.length - c);
            int idx = unique[pick];
            unique[pick] = unique[c];
            unique[c] = idx;
            System.arraycopy(sample[idx], offset, centroids, c * subDim, subDim);
        }
        int[] assignments = new int[n];
        Arrays.fill(assignments, -1);
        int[] counts = new int[k];
        double[] sums = new double[k * subDim];
        for (int iter = 0; iter < maxIterations; iter++) {
            Arrays.fill(counts, 0);
            Arrays.fill(sums, 0.0);
            int changes = 0;
            for (int i = 0; i < n; i++) {
                int best = nearestCentroid(sample[i], offset, centroids, 0, k, subDim);
                if (assignments[i] != best) {
                    assignments[i] = best;
                    changes++;
                }
                counts[best]++;
                int sBase = best * subDim;
                for (int j = 0; j < subDim; j++) {
                    sums[sBase + j] += sample[i][offset + j];
                }
            }
            for (int c = 0; c < k; c++) {
                if (counts[c] > 0) {
                    int base = c * subDim;
                    for (int j = 0; j < subDim; j++) {
                        centroids[base + j] = (float) (sums[base + j] / counts[c]);
                    }
                }
            }
            for (int c = 0; c < k; c++) {
                if (counts[c] == 0 && splitEmpty(sample, offset, subDim, assignments, counts, sums, centroids, c)) {
                    changes++;
                }
            }
            if (changes == 0) {
                break;
            }
        }
        return centroids;
    }

    static int nearestCentroid(float[] vec, int vOffset, float[] centroids, int cOffset, int k, int subDim) {
        int best = 0;
        float bestDist = Float.POSITIVE_INFINITY;
        for (int c = 0; c < k; c++) {
            int base = cOffset + c * subDim;
            float dist = 0.0f;
            for (int j = 0; j < subDim; j++) {
                float diff = vec[vOffset + j] - centroids[base + j];
                dist += diff * diff;
            }
            if (dist < bestDist) {
                bestDist = dist;
                best = c;
            }
        }
        return best;
    }

    private static boolean splitEmpty(float[][] sample, int offset, int subDim, int[] assignments,
                                      int[] counts, double[] sums, float[] centroids, int emptyCluster) {
        int bestIdx = -1;
        double bestResidual = 0.0;
        for (int i = 0; i < sample.length; i++) {
            int cluster = assignments[i];
            if (counts[cluster] >= 2) {
                double res = distSqDouble(sample[i], offset, centroids, cluster * subDim, subDim);
                if (res > bestResidual) {
                    bestResidual = res;
                    bestIdx = i;
                }
            }
        }
        if (bestIdx < 0) {
            return false;
        }
        int donor = assignments[bestIdx];
        counts[donor]--;
        counts[emptyCluster] = 1;
        assignments[bestIdx] = emptyCluster;
        int dBase = donor * subDim;
        int eBase = emptyCluster * subDim;
        for (int j = 0; j < subDim; j++) {
            double val = sample[bestIdx][offset + j];
            sums[dBase + j] -= val;
            sums[eBase + j] = val;
            centroids[dBase + j] = (float) (sums[dBase + j] / counts[donor]);
            centroids[eBase + j] = (float) val;
        }
        return true;
    }

    private static double distSqDouble(float[] a, int aOff, float[] b, int bOff, int len) {
        double sse = 0.0;
        for (int j = 0; j < len; j++) {
            double diff = (double) a[aOff + j] - b[bOff + j];
            sse += diff * diff;
        }
        return sse;
    }

    private static int[] uniqueSubvectors(float[][] sample, int offset, int subDim) {
        int n = sample.length;
        long target = Math.max(16L, (long) n * 4L - 1L);
        if (target >= (1L << 30)) {
            throw new IllegalArgumentException("Sample too large for k-means deduplication: " + n);
        }
        int cap = (int) Long.highestOneBit(target) << 1;
        int mask = cap - 1;
        int[] table = new int[cap];
        Arrays.fill(table, -1);
        int[] unique = new int[n];
        int count = 0;
        for (int i = 0; i < n; i++) {
            int h = 1;
            for (int j = 0; j < subDim; j++) {
                float x = sample[i][offset + j];
                int bits = x == 0.0f ? 0 : Float.floatToRawIntBits(x);
                h = 31 * h + bits;
            }
            int slot = (h ^ (h >>> 16)) & mask;
            while (table[slot] != -1) {
                if (equalSub(sample[i], sample[table[slot]], offset, subDim)) {
                    break;
                }
                slot = (slot + 1) & mask;
            }
            if (table[slot] == -1) {
                table[slot] = i;
                unique[count++] = i;
            }
        }
        return Arrays.copyOf(unique, count);
    }

    private static boolean equalSub(float[] a, float[] b, int off, int len) {
        for (int j = 0; j < len; j++) {
            if (a[off + j] != b[off + j]) {
                return false;
            }
        }
        return true;
    }
}
