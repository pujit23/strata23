package tech.pujit.strata.demo;

import java.util.Arrays;
import java.util.Random;

/** Deterministic centered 2D PCA projector using deflated power iteration (display-only approximation). */
public final class PcaProjector {

    private static final int POWER_ITERS = 40;

    private final double[] mean;
    private final double[] pc1;
    private final double[] pc2;
    private final float[][] samplePoints;
    private final int totalBaseCount;

    private PcaProjector(double[] mean, double[] pc1, double[] pc2, float[][] samplePoints, int totalBaseCount) {
        this.mean = mean;
        this.pc1 = pc1;
        this.pc2 = pc2;
        this.samplePoints = samplePoints;
        this.totalBaseCount = totalBaseCount;
    }

    public static PcaProjector fit(float[][] sample, int totalBaseCount, long seed) {
        if (sample == null || sample.length == 0 || sample[0].length == 0) {
            throw new IllegalArgumentException("PCA sample must be non-empty");
        }
        int n = sample.length;
        int dim = sample[0].length;
        double[] mean = new double[dim];
        for (float[] row : sample) {
            for (int d = 0; d < dim; d++) {
                mean[d] += row[d];
            }
        }
        for (int d = 0; d < dim; d++) {
            mean[d] /= n;
        }
        double[][] cov = new double[dim][dim];
        for (float[] row : sample) {
            for (int i = 0; i < dim; i++) {
                double di = row[i] - mean[i];
                for (int j = 0; j <= i; j++) {
                    cov[i][j] += di * (row[j] - mean[j]);
                }
            }
        }
        for (int i = 0; i < dim; i++) {
            for (int j = 0; j <= i; j++) {
                cov[j][i] = cov[i][j] /= n;
            }
        }
        double[] u1 = powerIter(cov, dim, null, seed);
        double lambda1 = 0.0;
        for (int i = 0; i < dim; i++) {
            lambda1 += u1[i] * dot(cov[i], u1);
        }
        for (int i = 0; i < dim; i++) {
            for (int j = 0; j < dim; j++) {
                cov[i][j] -= lambda1 * u1[i] * u1[j];
            }
        }
        double[] u2 = powerIter(cov, dim, u1, seed ^ 0x9E3779B97F4A7C15L);
        PcaProjector proj = new PcaProjector(mean, u1, u2, new float[n][2], totalBaseCount);
        for (int i = 0; i < n; i++) {
            proj.samplePoints[i] = proj.project(sample[i]);
        }
        return proj;
    }

    public float[] project(float[] vec) {
        double x = 0.0;
        double y = 0.0;
        for (int d = 0; d < mean.length; d++) {
            double c = vec[d] - mean[d];
            x += c * pc1[d];
            y += c * pc2[d];
        }
        return new float[]{(float) x, (float) y};
    }

    public int totalBaseCount() { return totalBaseCount; }
    public float[][] samplePoints() { return samplePoints; }

    private static double[] powerIter(double[][] cov, int dim, double[] ortho, long seed) {
        Random rng = new Random(seed);
        double[] v = new double[dim];
        for (int d = 0; d < dim; d++) {
            v[d] = rng.nextDouble() - 0.5;
        }
        normalize(v, ortho);
        double[] next = new double[dim];
        for (int it = 0; it < POWER_ITERS; it++) {
            for (int i = 0; i < dim; i++) {
                next[i] = dot(cov[i], v);
            }
            boolean degenerate = !normalize(next, ortho);
            System.arraycopy(next, 0, v, 0, dim);
            if (degenerate) {
                break;
            }
        }
        int maxIdx = 0;
        for (int d = 1; d < dim; d++) {
            if (Math.abs(v[d]) > Math.abs(v[maxIdx])) {
                maxIdx = d;
            }
        }
        if (v[maxIdx] < 0.0) {
            for (int d = 0; d < dim; d++) {
                v[d] = -v[d];
            }
        }
        return v;
    }

    private static boolean normalize(double[] v, double[] ortho) {
        for (int pass = 0; pass < 2; pass++) {
            if (ortho != null) {
                double proj = dot(v, ortho);
                for (int d = 0; d < v.length; d++) {
                    v[d] -= proj * ortho[d];
                }
            }
            double norm = Math.sqrt(dot(v, v));
            if (norm > 1e-12) {
                for (int d = 0; d < v.length; d++) {
                    v[d] /= norm;
                }
                return pass == 0;
            }
            Arrays.fill(v, 0.0);
            v[ortho == null || Math.abs(ortho[0]) < 0.9 ? 0 : Math.min(1, v.length - 1)] = 1.0;
        }
        return false;
    }

    private static double dot(double[] a, double[] b) {
        double sum = 0.0;
        for (int i = 0; i < a.length; i++) {
            sum += a[i] * b[i];
        }
        return sum;
    }
}
