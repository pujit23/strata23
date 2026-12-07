package tech.pujit.strata.core.index.hnsw;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tech.pujit.strata.core.distance.DistanceFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HnswIndexTest {

    @Test
    @DisplayName("size() returns 0 on unimplemented HnswIndex")
    void testSizeIsZero() {
        try (HnswIndex index = new HnswIndex(4, DistanceFunction.EUCLIDEAN, 16, 100)) {
            assertThat(index.size()).isZero();
            assertThat(index.dimension()).isEqualTo(4);
        }
    }

    @Test
    @DisplayName("add() throws UnsupportedOperationException with Stage 2 message")
    void testAddThrowsUnsupported() {
        try (HnswIndex index = new HnswIndex(4, DistanceFunction.EUCLIDEAN, 16, 100)) {
            assertThatThrownBy(() -> index.add(1L, new float[]{1f, 2f, 3f, 4f}))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("Stage 2");
        }
    }

    @Test
    @DisplayName("search(query, topK) throws UnsupportedOperationException with Stage 2 message")
    void testSearchThrowsUnsupported() {
        try (HnswIndex index = new HnswIndex(4, DistanceFunction.EUCLIDEAN, 16, 100)) {
            assertThatThrownBy(() -> index.search(new float[]{1f, 2f, 3f, 4f}, 5))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("Stage 2");
        }
    }

    @Test
    @DisplayName("search(query, topK, efSearch) throws UnsupportedOperationException with Stage 2 message")
    void testSearchWithEfThrowsUnsupported() {
        try (HnswIndex index = new HnswIndex(4, DistanceFunction.EUCLIDEAN, 16, 100)) {
            assertThatThrownBy(() -> index.search(new float[]{1f, 2f, 3f, 4f}, 5, 32))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("Stage 2");
        }
    }
}

