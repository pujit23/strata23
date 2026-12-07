package tech.pujit.strata.core.quantize;

/**
 * Product Quantizer for compressing high-dimensional vectors into compact byte codes (planned for Stage 3).
 */
public class ProductQuantizer {

    private final int dimension;
    private final int subvectors;
    private final int bitsPerCode;

    public ProductQuantizer(int dimension, int subvectors, int bitsPerCode) {
        this.dimension = dimension;
        this.subvectors = subvectors;
        this.bitsPerCode = bitsPerCode;
    }

    public int dimension() {
        return dimension;
    }

    public int subvectors() {
        return subvectors;
    }

    public byte[] encode(float[] vector) {
        throw new UnsupportedOperationException("ProductQuantizer is not implemented yet (planned for Stage 3)");
    }
}
