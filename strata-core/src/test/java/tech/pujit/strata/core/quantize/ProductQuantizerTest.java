package tech.pujit.strata.core.quantize;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductQuantizerTest {

    @Test
    @DisplayName("encode() throws UnsupportedOperationException with Stage 3 message")
    void testEncodeThrowsUnsupported() {
        ProductQuantizer pq = new ProductQuantizer(8, 2, 8);
        assertThat(pq.dimension()).isEqualTo(8);
        assertThat(pq.subvectors()).isEqualTo(2);
        assertThatThrownBy(() -> pq.encode(new float[]{1f, 2f, 3f, 4f, 5f, 6f, 7f, 8f}))
            .isInstanceOf(UnsupportedOperationException.class)
            .hasMessageContaining("Stage 3");
    }
}

