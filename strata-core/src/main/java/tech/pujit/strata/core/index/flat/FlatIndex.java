package tech.pujit.strata.core.index.flat;

import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.distance.VectorDistance;
import tech.pujit.strata.core.index.SearchResult;
import tech.pujit.strata.core.index.VectorIndex;
import tech.pujit.strata.core.memory.OffHeapMemorySegment;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.function.ObjLongConsumer;

/**
 * Exact exhaustive scan index (oracle baseline for recall measurement).
 * Performs brute-force SIMD scan over vectors stored in a contiguous off-heap {@link OffHeapMemorySegment}.
 *
 * <p>This implementation is not thread-safe.
 */
public class FlatIndex implements VectorIndex {

    private static final int DEFAULT_CAPACITY = 16;
    private static final int MAX_ARRAY_CAPACITY = Integer.MAX_VALUE - 8;

    private final int dimension;
    private final long strideBytes;
    private final DistanceFunction distanceFunction;

    private long[] ids;
    private OffHeapMemorySegment vectors;
    private final OffHeapMemorySegment queryScratch;
    private final Map<Long, Integer> idToSlot;
    private int capacity;
    private int size;
    private boolean closed;

    public FlatIndex(int dimension, DistanceFunction distanceFunction) {
        if (dimension <= 0) {
            throw new IllegalArgumentException("Dimension must be positive: " + dimension);
        }
        if (distanceFunction == null) {
            throw new IllegalArgumentException("DistanceFunction must not be null");
        }
        this.dimension = dimension;
        this.strideBytes = Math.multiplyExact((long) dimension, Float.BYTES);
        this.distanceFunction = distanceFunction;
        this.capacity = DEFAULT_CAPACITY;
        this.ids = new long[DEFAULT_CAPACITY];
        this.idToSlot = new HashMap<>();
        this.vectors = new OffHeapMemorySegment(checkedByteSize(DEFAULT_CAPACITY, strideBytes));
        try {
            this.queryScratch = new OffHeapMemorySegment(strideBytes);
        } catch (Throwable t) {
            this.vectors.close();
            throw t;
        }
        this.size = 0;
        this.closed = false;
    }

    @Override
    public long size() {
        return size;
    }

    @Override
    public int dimension() {
        return dimension;
    }

    @Override
    public void add(long pointId, float[] vector) {
        ensureOpen();
        validateVector(vector, "Vector");

        Integer slot = idToSlot.get(pointId);
        if (slot != null) {
            vectors.copyFromFloatArray(vector, (long) slot * strideBytes);
        } else {
            ensureCapacity(size + 1);
            int newSlot = size;
            ids[newSlot] = pointId;
            vectors.copyFromFloatArray(vector, (long) newSlot * strideBytes);
            idToSlot.put(pointId, newSlot);
            size++;
        }
    }

    /**
     * Delete a vector point by ID using O(1) swap-remove.
     *
     * @param pointId the point identifier to remove
     * @return {@code true} if the point existed and was removed, {@code false} otherwise
     */
    public boolean delete(long pointId) {
        ensureOpen();
        Integer slot = idToSlot.remove(pointId);
        if (slot == null) {
            return false;
        }
        int lastSlot = size - 1;
        if (slot != lastSlot) {
            long movedId = ids[lastSlot];
            ids[slot] = movedId;
            vectors.copySliceTo((long) lastSlot * strideBytes, vectors, (long) slot * strideBytes, strideBytes);
            idToSlot.put(movedId, slot);
        }
        ids[lastSlot] = 0L;
        size--;
        return true;
    }

    @Override
    public List<SearchResult> search(float[] query, int topK) {
        ensureOpen();
        validateVector(query, "Query vector");
        if (topK <= 0) {
            throw new IllegalArgumentException("topK must be positive: " + topK);
        }
        if (size == 0) {
            return new ArrayList<>();
        }

        int k = Math.min(topK, size);
        PriorityQueue<SearchResult> heap = new PriorityQueue<>(k, Collections.reverseOrder());
        queryScratch.copyFromFloatArray(query, 0L);
        MemorySegment querySeg = queryScratch.rawSegment();
        MemorySegment raw = vectors.rawSegment();

        for (int i = 0; i < size; i++) {
            float dist = VectorDistance.compute(distanceFunction, querySeg, 0L, raw, (long) i * strideBytes, dimension);
            if (heap.size() < k) {
                heap.add(new SearchResult(ids[i], dist));
            } else {
                SearchResult worst = heap.peek();
                int cmp = Float.compare(dist, worst.score());
                if (cmp < 0 || (cmp == 0 && ids[i] < worst.pointId())) {
                    heap.poll();
                    heap.add(new SearchResult(ids[i], dist));
                }
            }
        }

        List<SearchResult> results = new ArrayList<>(heap);
        Collections.sort(results);
        return results;
    }

    /**
     * Visits every live entry in slot order {@code 0 .. size - 1}, passing a reusable vector buffer
     * and {@code pointId}. The buffer is valid only during each callback invocation.
     */
    public void forEach(ObjLongConsumer<float[]> consumer) {
        ensureOpen();
        if (consumer == null) {
            throw new IllegalArgumentException("Consumer must not be null");
        }
        if (size == 0) {
            return;
        }
        float[] buf = new float[dimension];
        MemorySegment raw = vectors.rawSegment();
        for (int i = 0; i < size; i++) {
            MemorySegment.copy(raw, ValueLayout.JAVA_FLOAT, (long) i * strideBytes, buf, 0, dimension);
            consumer.accept(buf, ids[i]);
        }
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            try {
                vectors.close();
            } finally {
                queryScratch.close();
                idToSlot.clear();
                ids = new long[0];
                size = 0;
                capacity = 0;
            }
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("FlatIndex is closed");
        }
    }

    private void validateVector(float[] vector, String label) {
        if (vector == null) {
            throw new IllegalArgumentException(label + " must not be null");
        }
        if (vector.length != dimension) {
            String prefix = label.equals("Query vector") ? "Query" : label;
            throw new IllegalArgumentException(
                prefix + " dimension mismatch: expected " + dimension + ", got " + vector.length
            );
        }
        for (float v : vector) {
            if (Float.isNaN(v) || Float.isInfinite(v)) {
                String prefix = label.equals("Query vector") ? "Query" : label;
                throw new IllegalArgumentException(prefix + " elements must be finite numbers; found: " + v);
            }
        }
    }

    private void ensureCapacity(int minCapacity) {
        if (minCapacity <= capacity) {
            return;
        }
        if (minCapacity > MAX_ARRAY_CAPACITY) {
            throw new IllegalStateException("FlatIndex capacity overflow: " + minCapacity);
        }
        int doubled = capacity > MAX_ARRAY_CAPACITY / 2 ? MAX_ARRAY_CAPACITY : capacity * 2;
        int newCapacity = Math.max(minCapacity, doubled);
        long newByteSize = checkedByteSize(newCapacity, strideBytes);

        long[] nextIds = Arrays.copyOf(ids, newCapacity);
        OffHeapMemorySegment next = new OffHeapMemorySegment(newByteSize);
        try {
            if (size > 0) {
                vectors.copySliceTo(0L, next, 0L, checkedByteSize(size, strideBytes));
            }
        } catch (Throwable t) {
            next.close();
            throw t;
        }
        vectors.close();
        vectors = next;
        ids = nextIds;
        capacity = newCapacity;
    }

    static long checkedByteSize(int capacity, long strideBytes) {
        return Math.multiplyExact((long) capacity, strideBytes);
    }
}
