package tech.pujit.strata.core.index.hnsw;

import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.index.SearchResult;
import tech.pujit.strata.core.index.VectorIndex;

import java.util.List;

/**
 * Hierarchical Navigable Small World (HNSW) graph index (planned for Stage 2).
 */
public class HnswIndex implements VectorIndex {

    private final int dimension;
    private final DistanceFunction distanceFunction;
    private final int m;
    private final int efConstruction;

    public HnswIndex(int dimension, DistanceFunction distanceFunction, int m, int efConstruction) {
        this.dimension = dimension;
        this.distanceFunction = distanceFunction;
        this.m = m;
        this.efConstruction = efConstruction;
    }

    @Override
    public long size() {
        return 0;
    }

    @Override
    public int dimension() {
        return dimension;
    }

    @Override
    public void add(long pointId, float[] vector) {
        throw new UnsupportedOperationException("HNSW is not implemented yet (planned for Stage 2)");
    }

    @Override
    public List<SearchResult> search(float[] query, int topK) {
        throw new UnsupportedOperationException("HNSW is not implemented yet (planned for Stage 2)");
    }

    public List<SearchResult> search(float[] query, int topK, int efSearch) {
        throw new UnsupportedOperationException("HNSW is not implemented yet (planned for Stage 2)");
    }

    @Override
    public void close() {
        // Graph resources clean up
    }
}
