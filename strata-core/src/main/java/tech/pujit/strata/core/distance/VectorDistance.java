package tech.pujit.strata.core.distance;

import jdk.incubator.vector.FloatVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/**
 * Vector distance computation kernel using a Java Vector API ({@code jdk.incubator.vector})
 * loop plus scalar tail for remaining elements.
 */
public final class VectorDistance {

    private static final VectorSpecies<Float> SPECIES = FloatVector.SPECIES_PREFERRED;
    private static final ByteOrder NATIVE_ORDER = ByteOrder.nativeOrder();

    private VectorDistance() {
        // static utility
    }

    /**
     * Compute distance between vectors {@code a} and {@code b} using the specified function.
     */
    public static float compute(DistanceFunction function, float[] a, float[] b) {
        if (function == null) {
            throw new IllegalArgumentException("DistanceFunction must not be null");
        }
        if (a == null || b == null) {
            throw new IllegalArgumentException("Vectors must not be null");
        }
        if (a.length != b.length) {
            throw new IllegalArgumentException("Vector dimension mismatch: " + a.length + " != " + b.length);
        }

        return switch (function) {
            case EUCLIDEAN -> squaredEuclidean(a, b);
            case COSINE -> cosineDistance(a, b);
            case DOT_PRODUCT -> -dotProduct(a, b); // negative dot product for distance ranking
        };
    }

    /**
     * Compute distance between two vectors stored in {@link MemorySegment} slices.
     */
    public static float compute(
        DistanceFunction function,
        MemorySegment a,
        long aOffset,
        MemorySegment b,
        long bOffset,
        int dim
    ) {
        if (function == null) {
            throw new IllegalArgumentException("DistanceFunction must not be null");
        }
        if (dim <= 0) {
            throw new IllegalArgumentException("Vector dimension must be positive: " + dim);
        }
        long requiredBytes = Math.multiplyExact((long) dim, Float.BYTES);
        validateSlice(a, aOffset, requiredBytes);
        validateSlice(b, bOffset, requiredBytes);

        return switch (function) {
            case EUCLIDEAN -> squaredEuclidean(a, aOffset, b, bOffset, dim);
            case COSINE -> cosineDistance(a, aOffset, b, bOffset, dim);
            case DOT_PRODUCT -> -dotProduct(a, aOffset, b, bOffset, dim);
        };
    }

    private static void validateSlice(MemorySegment segment, long byteOffset, long requiredBytes) {
        if (segment == null) {
            throw new IllegalArgumentException("MemorySegment must not be null");
        }
        if (byteOffset < 0 || Math.addExact(byteOffset, requiredBytes) > segment.byteSize()) {
            throw new IllegalArgumentException("MemorySegment slice out of bounds at offset " + byteOffset);
        }
    }

    private static float dotProduct(MemorySegment a, long aOffset, MemorySegment b, long bOffset, int dim) {
        int i = 0;
        int bound = SPECIES.loopBound(dim);
        FloatVector vsum = FloatVector.zero(SPECIES);
        for (; i < bound; i += SPECIES.length()) {
            FloatVector va = FloatVector.fromMemorySegment(SPECIES, a, aOffset + (long) i * Float.BYTES, NATIVE_ORDER);
            FloatVector vb = FloatVector.fromMemorySegment(SPECIES, b, bOffset + (long) i * Float.BYTES, NATIVE_ORDER);
            vsum = va.fma(vb, vsum);
        }
        float sum = vsum.reduceLanes(VectorOperators.ADD);
        for (; i < dim; i++) {
            sum += a.get(ValueLayout.JAVA_FLOAT_UNALIGNED, aOffset + (long) i * Float.BYTES)
                * b.get(ValueLayout.JAVA_FLOAT_UNALIGNED, bOffset + (long) i * Float.BYTES);
        }
        return sum;
    }

    private static float squaredEuclidean(MemorySegment a, long aOffset, MemorySegment b, long bOffset, int dim) {
        int i = 0;
        int bound = SPECIES.loopBound(dim);
        FloatVector vsum = FloatVector.zero(SPECIES);
        for (; i < bound; i += SPECIES.length()) {
            FloatVector va = FloatVector.fromMemorySegment(SPECIES, a, aOffset + (long) i * Float.BYTES, NATIVE_ORDER);
            FloatVector vb = FloatVector.fromMemorySegment(SPECIES, b, bOffset + (long) i * Float.BYTES, NATIVE_ORDER);
            FloatVector diff = va.sub(vb);
            vsum = diff.fma(diff, vsum);
        }
        float sum = vsum.reduceLanes(VectorOperators.ADD);
        for (; i < dim; i++) {
            float diff = a.get(ValueLayout.JAVA_FLOAT_UNALIGNED, aOffset + (long) i * Float.BYTES)
                - b.get(ValueLayout.JAVA_FLOAT_UNALIGNED, bOffset + (long) i * Float.BYTES);
            sum += diff * diff;
        }
        return sum;
    }

    private static float cosineDistance(MemorySegment a, long aOffset, MemorySegment b, long bOffset, int dim) {
        int i = 0;
        int bound = SPECIES.loopBound(dim);
        FloatVector vdot = FloatVector.zero(SPECIES);
        FloatVector vna = FloatVector.zero(SPECIES);
        FloatVector vnb = FloatVector.zero(SPECIES);
        for (; i < bound; i += SPECIES.length()) {
            FloatVector va = FloatVector.fromMemorySegment(SPECIES, a, aOffset + (long) i * Float.BYTES, NATIVE_ORDER);
            FloatVector vb = FloatVector.fromMemorySegment(SPECIES, b, bOffset + (long) i * Float.BYTES, NATIVE_ORDER);
            vdot = va.fma(vb, vdot);
            vna = va.fma(va, vna);
            vnb = vb.fma(vb, vnb);
        }
        float dot = vdot.reduceLanes(VectorOperators.ADD);
        float normA = vna.reduceLanes(VectorOperators.ADD);
        float normB = vnb.reduceLanes(VectorOperators.ADD);
        for (; i < dim; i++) {
            float aVal = a.get(ValueLayout.JAVA_FLOAT_UNALIGNED, aOffset + (long) i * Float.BYTES);
            float bVal = b.get(ValueLayout.JAVA_FLOAT_UNALIGNED, bOffset + (long) i * Float.BYTES);
            dot += aVal * bVal;
            normA += aVal * aVal;
            normB += bVal * bVal;
        }
        if (normA <= 0.0f || normB <= 0.0f) {
            return 1.0f;
        }
        float similarity = dot / ((float) Math.sqrt(normA) * (float) Math.sqrt(normB));
        return 1.0f - similarity;
    }

    /**
     * Dot product between vectors {@code a} and {@code b} using Vector API SIMD with scalar tail.
     */
    public static float dotProduct(float[] a, float[] b) {
        int i = 0;
        float sum = 0.0f;
        int length = a.length;
        int bound = SPECIES.loopBound(length);

        FloatVector vsum = FloatVector.zero(SPECIES);
        for (; i < bound; i += SPECIES.length()) {
            FloatVector va = FloatVector.fromArray(SPECIES, a, i);
            FloatVector vb = FloatVector.fromArray(SPECIES, b, i);
            vsum = va.fma(vb, vsum);
        }
        sum += vsum.reduceLanes(VectorOperators.ADD);

        // Scalar tail loop for remaining elements
        for (; i < length; i++) {
            sum += a[i] * b[i];
        }
        return sum;
    }

    /**
     * Squared Euclidean distance. Callers apply sqrt when the true distance is needed.
     */
    public static float squaredEuclidean(float[] a, float[] b) {
        int i = 0;
        float sum = 0.0f;
        int length = a.length;
        int bound = SPECIES.loopBound(length);

        FloatVector vsum = FloatVector.zero(SPECIES);
        for (; i < bound; i += SPECIES.length()) {
            FloatVector va = FloatVector.fromArray(SPECIES, a, i);
            FloatVector vb = FloatVector.fromArray(SPECIES, b, i);
            FloatVector diff = va.sub(vb);
            vsum = diff.fma(diff, vsum);
        }
        sum += vsum.reduceLanes(VectorOperators.ADD);

        // Scalar tail loop
        for (; i < length; i++) {
            float diff = a[i] - b[i];
            sum += diff * diff;
        }
        return sum;
    }

    /**
     * Cosine distance (1.0 - cosine_similarity).
     */
    public static float cosineDistance(float[] a, float[] b) {
        float dot = 0.0f;
        float normA = 0.0f;
        float normB = 0.0f;

        int i = 0;
        int length = a.length;
        int bound = SPECIES.loopBound(length);

        FloatVector vdot = FloatVector.zero(SPECIES);
        FloatVector vna = FloatVector.zero(SPECIES);
        FloatVector vnb = FloatVector.zero(SPECIES);

        for (; i < bound; i += SPECIES.length()) {
            FloatVector va = FloatVector.fromArray(SPECIES, a, i);
            FloatVector vb = FloatVector.fromArray(SPECIES, b, i);
            vdot = va.fma(vb, vdot);
            vna = va.fma(va, vna);
            vnb = vb.fma(vb, vnb);
        }
        dot += vdot.reduceLanes(VectorOperators.ADD);
        normA += vna.reduceLanes(VectorOperators.ADD);
        normB += vnb.reduceLanes(VectorOperators.ADD);

        for (; i < length; i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }

        if (normA <= 0.0f || normB <= 0.0f) {
            return 1.0f;
        }
        float similarity = dot / ((float) Math.sqrt(normA) * (float) Math.sqrt(normB));
        return 1.0f - similarity;
    }
}
