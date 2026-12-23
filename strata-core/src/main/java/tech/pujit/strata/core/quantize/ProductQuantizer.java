package tech.pujit.strata.core.quantize;

import tech.pujit.strata.core.distance.DistanceFunction;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.SplittableRandom;

/**
 * Immutable 8-bit Product Quantizer for subspace k-means compression and ADC lookup-table search.
 * All arithmetic uses plain scalar Java floats for cross-CPU determinism.
 */
public final class ProductQuantizer {

    static final int BITS_PER_CODE = 8;
    public static final int CENTROIDS = 256;
    private static final int MAX_ITERATIONS = 25;

    private final int dimension;
    private final int subvectors;
    private final int subDim;
    private final float[] centroids;

    private ProductQuantizer(int dimension, int subvectors, float[] centroids) {
        this.dimension = dimension;
        this.subvectors = subvectors;
        this.subDim = dimension / subvectors;
        this.centroids = centroids;
    }

    /**
     * Train an 8-bit Product Quantizer independently across {@code subvectors} subspaces.
     */
    public static ProductQuantizer train(float[][] sample, int subvectors, long seed) {
        if (sample == null || sample.length < CENTROIDS) {
            throw new IllegalArgumentException("Training requires at least 256 vectors");
        }
        if (sample[0] == null || sample[0].length <= 0) {
            throw new IllegalArgumentException("Training dimension must be positive");
        }
        int dim = sample[0].length;
        if (subvectors <= 0 || subvectors > dim || dim % subvectors != 0) {
            throw new IllegalArgumentException("subvectors must divide dimension cleanly");
        }
        for (float[] row : sample) {
            validateVector(row, dim, "Training vector");
        }
        int subDim = dim / subvectors;
        float[] allCentroids = new float[Math.multiplyExact(CENTROIDS, dim)];
        SplittableRandom rng = new SplittableRandom(seed);
        for (int m = 0; m < subvectors; m++) {
            long subSeed = rng.split().nextLong();
            float[] subCentroids = KMeans.fit(sample, m * subDim, subDim, CENTROIDS, MAX_ITERATIONS, subSeed);
            System.arraycopy(subCentroids, 0, allCentroids, m * CENTROIDS * subDim, subCentroids.length);
        }
        return new ProductQuantizer(dim, subvectors, allCentroids);
    }

    /**
     * Train a Product Quantizer, validating that {@code bitsPerCode} is 8.
     */
    public static ProductQuantizer train(float[][] sample, int subvectors, int bitsPerCode, long seed) {
        if (bitsPerCode != BITS_PER_CODE) {
            throw new IllegalArgumentException("Only 8 bitsPerCode is supported, got: " + bitsPerCode);
        }
        return train(sample, subvectors, seed);
    }

    public int dimension() {
        return dimension;
    }

    public int subvectors() {
        return subvectors;
    }

    /**
     * Encode {@code vector} into unsigned centroid indices packed as {@code byte[subvectors]}.
     */
    public byte[] encode(float[] vector) {
        byte[] code = new byte[subvectors];
        encodeCore(vector, code, null, 0L);
        return code;
    }

    /**
     * Encode {@code vector} directly into {@code dst} at {@code offsetBytes} without allocating.
     */
    public void encodeInto(float[] vector, MemorySegment dst, long offsetBytes) {
        if (dst == null) {
            throw new IllegalArgumentException("Destination segment must not be null");
        }
        if (offsetBytes < 0 || offsetBytes > dst.byteSize() - subvectors) {
            throw new IllegalArgumentException("Destination segment out of bounds at offset " + offsetBytes);
        }
        encodeCore(vector, null, dst, offsetBytes);
    }

    private void encodeCore(float[] vector, byte[] outBytes, MemorySegment outSeg, long offsetBytes) {
        validateVector(vector, dimension, "Vector");
        int subStride = CENTROIDS * subDim;
        for (int m = 0; m < subvectors; m++) {
            byte centroid = (byte) KMeans.nearestCentroid(vector, m * subDim, centroids, m * subStride, CENTROIDS, subDim);
            if (outBytes != null) {
                outBytes[m] = centroid;
            } else {
                outSeg.set(ValueLayout.JAVA_BYTE, offsetBytes + m, centroid);
            }
        }
    }

    /**
     * Reconstruct an approximate vector from its {@code byte[subvectors]} code.
     */
    public float[] decode(byte[] code) {
        if (code == null || code.length != subvectors) {
            throw new IllegalArgumentException("Code length mismatch: expected " + subvectors);
        }
        float[] reconstructed = new float[dimension];
        int subStride = CENTROIDS * subDim;
        for (int m = 0; m < subvectors; m++) {
            int centroid = code[m] & 0xFF;
            System.arraycopy(centroids, m * subStride + centroid * subDim, reconstructed, m * subDim, subDim);
        }
        return reconstructed;
    }

    /**
     * Build a query ADC lookup table of size {@code subvectors * 256}.
     */
    public float[] distanceTable(float[] query, DistanceFunction function) {
        float[] table = new float[subvectors * CENTROIDS];
        distanceTableInto(query, function, table);
        return table;
    }

    /**
     * Populate caller-owned ADC lookup table {@code outTable} without allocating.
     */
    public void distanceTableInto(float[] query, DistanceFunction function, float[] outTable) {
        if (function == null || function == DistanceFunction.COSINE) {
            throw new IllegalArgumentException("Unsupported distance function for PQ: " + function);
        }
        if (outTable == null || outTable.length != subvectors * CENTROIDS) {
            throw new IllegalArgumentException("Table length mismatch: expected " + (subvectors * CENTROIDS));
        }
        validateVector(query, dimension, "Query");
        int subStride = CENTROIDS * subDim;
        boolean euclidean = function == DistanceFunction.EUCLIDEAN;
        for (int m = 0; m < subvectors; m++) {
            int qOff = m * subDim;
            int tOff = m * CENTROIDS;
            int cSubOff = m * subStride;
            for (int c = 0; c < CENTROIDS; c++) {
                int cBase = cSubOff + c * subDim;
                float sum = 0.0f;
                for (int j = 0; j < subDim; j++) {
                    if (euclidean) {
                        float diff = query[qOff + j] - centroids[cBase + j];
                        sum += diff * diff;
                    } else {
                        sum += query[qOff + j] * centroids[cBase + j];
                    }
                }
                outTable[tOff + c] = euclidean ? sum : -sum;
            }
        }
    }

    private static void validateVector(float[] vector, int expectedDim, String label) {
        if (vector == null || vector.length != expectedDim) {
            throw new IllegalArgumentException(label + " dimension mismatch: expected " + expectedDim);
        }
        for (float v : vector) {
            if (!Float.isFinite(v)) {
                throw new IllegalArgumentException(label + " elements must be finite: " + v);
            }
        }
    }
}
