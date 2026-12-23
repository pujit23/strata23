package tech.pujit.strata.core.index.pq;

import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.distance.VectorDistance;
import tech.pujit.strata.core.index.SearchResult;
import tech.pujit.strata.core.index.VectorIndex;
import tech.pujit.strata.core.memory.OffHeapMemorySegment;
import tech.pujit.strata.core.quantize.ProductQuantizer;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Insert-only Product Quantized vector index storing compact codes off-heap,
 * with scalar ADC shortlist scan and optional off-heap exact VectorDistance re-ranking.
 *
 * <p>Codes-only searches ({@code keepOriginals == false}) return approximate ADC scores;
 * re-ranked searches ({@code keepOriginals == true}) return exact {@link VectorDistance} scores.
 *
 * <p>This implementation is not thread-safe.
 */
public final class PqFlatIndex implements VectorIndex {

    private static final int DEFAULT_SHORTLIST_R = 100;
    private static final int DEFAULT_CAPACITY = 16;
    private static final int MAX_ARRAY_CAPACITY = Integer.MAX_VALUE - 8;

    private final ProductQuantizer quantizer;
    private final int dimension;
    private final int subvectors;
    private final long strideBytes;
    private final DistanceFunction distanceFunction;
    private final boolean keepOriginals;
    private final int defaultShortlist;
    private final Map<Long, Integer> idToSlot;
    private final float[] tableScratch;
    private final OffHeapMemorySegment queryScratch;

    private OffHeapMemorySegment codes;
    private OffHeapMemorySegment originals;
    private long[] pointIds;
    private int[] heapSlots;
    private float[] heapDists;
    private int capacity;
    private int size;
    private boolean closed;

    public PqFlatIndex(ProductQuantizer quantizer, DistanceFunction distanceFunction) {
        this(quantizer, distanceFunction, true, DEFAULT_SHORTLIST_R);
    }

    public PqFlatIndex(ProductQuantizer quantizer, DistanceFunction distanceFunction, boolean keepOriginals) {
        this(quantizer, distanceFunction, keepOriginals, DEFAULT_SHORTLIST_R);
    }

    public PqFlatIndex(ProductQuantizer quantizer, DistanceFunction distanceFunction,
                       boolean keepOriginals, int defaultShortlist) {
        if (quantizer == null) {
            throw new IllegalArgumentException("ProductQuantizer must not be null");
        }
        if (distanceFunction == null || distanceFunction == DistanceFunction.COSINE) {
            throw new IllegalArgumentException("Unsupported distance function for PqFlatIndex: " + distanceFunction);
        }
        if (defaultShortlist <= 0) {
            throw new IllegalArgumentException("defaultShortlist must be positive: " + defaultShortlist);
        }
        this.quantizer = quantizer;
        this.dimension = quantizer.dimension();
        this.subvectors = quantizer.subvectors();
        this.strideBytes = Math.multiplyExact((long) dimension, Float.BYTES);
        this.distanceFunction = distanceFunction;
        this.keepOriginals = keepOriginals;
        this.defaultShortlist = defaultShortlist;
        this.capacity = DEFAULT_CAPACITY;
        this.pointIds = new long[DEFAULT_CAPACITY];
        this.idToSlot = new HashMap<>();
        this.tableScratch = new float[Math.multiplyExact(subvectors, ProductQuantizer.CENTROIDS)];
        this.heapSlots = new int[defaultShortlist];
        this.heapDists = new float[defaultShortlist];
        this.codes = new OffHeapMemorySegment(Math.multiplyExact((long) DEFAULT_CAPACITY, subvectors));
        OffHeapMemorySegment orig = null;
        OffHeapMemorySegment scratch = null;
        try {
            if (keepOriginals) {
                orig = new OffHeapMemorySegment(Math.multiplyExact((long) DEFAULT_CAPACITY, strideBytes));
                scratch = new OffHeapMemorySegment(strideBytes);
            }
        } catch (Throwable t) {
            closeSafely(orig, scratch, this.codes);
            throw t;
        }
        this.originals = orig;
        this.queryScratch = scratch;
    }

    @Override
    public long size() {
        return size;
    }

    @Override
    public int dimension() {
        return dimension;
    }

    /**
     * Returns the off-heap byte capacity currently allocated for PQ codes (not stored code bytes).
     */
    public long allocatedCodeBytes() {
        ensureOpen();
        return codes.byteSize();
    }

    @Override
    public void add(long pointId, float[] vector) {
        ensureOpen();
        validateVector(vector, "Vector");
        if (idToSlot.containsKey(pointId)) {
            throw new IllegalArgumentException("Duplicate pointId: " + pointId);
        }
        ensureCapacity(size + 1);
        int newSlot = size;
        quantizer.encodeInto(vector, codes.rawSegment(), (long) newSlot * subvectors);
        if (keepOriginals) {
            originals.copyFromFloatArray(vector, (long) newSlot * strideBytes);
        }
        pointIds[newSlot] = pointId;
        idToSlot.put(pointId, newSlot);
        size++;
    }

    @Override
    public List<SearchResult> search(float[] query, int topK) {
        int limit = keepOriginals ? Math.max(topK, defaultShortlist) : topK;
        return searchCore(query, topK, limit);
    }

    /**
     * Search using an explicit ADC shortlist size {@code shortlistR} followed by exact re-ranking.
     */
    public List<SearchResult> search(float[] query, int topK, int shortlistR) {
        ensureOpen();
        if (shortlistR <= 0) {
            throw new IllegalArgumentException("shortlistR must be positive: " + shortlistR);
        }
        if (!keepOriginals) {
            throw new IllegalStateException("Exact reranking requires keepOriginals = true");
        }
        return searchCore(query, topK, Math.max(topK, shortlistR));
    }

    private List<SearchResult> searchCore(float[] query, int topK, int limit) {
        ensureOpen();
        validateVector(query, "Query");
        if (topK <= 0) {
            throw new IllegalArgumentException("topK must be positive: " + topK);
        }
        if (size == 0) {
            return new ArrayList<>();
        }
        int target = Math.min(size, limit);
        if (heapSlots.length < target) {
            int[] nextSlots = new int[target];
            float[] nextDists = new float[target];
            heapSlots = nextSlots;
            heapDists = nextDists;
        }
        quantizer.distanceTableInto(query, distanceFunction, tableScratch);
        MemorySegment codesRaw = codes.rawSegment();
        for (int i = 0; i < size; i++) {
            long base = (long) i * subvectors;
            float dist = 0.0f;
            for (int m = 0; m < subvectors; m++) {
                int code = codesRaw.get(ValueLayout.JAVA_BYTE, base + m) & 0xFF;
                dist += tableScratch[m * ProductQuantizer.CENTROIDS + code];
            }
            if (i < target) {
                heapSlots[i] = i;
                heapDists[i] = dist;
                if (i == target - 1) {
                    for (int p = target / 2 - 1; p >= 0; p--) {
                        siftDown(p, target);
                    }
                }
            } else if (isWorse(heapSlots[0], heapDists[0], i, dist)) {
                heapSlots[0] = i;
                heapDists[0] = dist;
                siftDown(0, target);
            }
        }
        int outCount = Math.min(topK, target);
        List<SearchResult> results = new ArrayList<>(target);
        if (keepOriginals) {
            queryScratch.copyFromFloatArray(query, 0L);
            MemorySegment qSeg = queryScratch.rawSegment();
            MemorySegment origSeg = originals.rawSegment();
            for (int k = 0; k < target; k++) {
                int slot = heapSlots[k];
                float exact = VectorDistance.compute(distanceFunction, qSeg, 0L, origSeg, (long) slot * strideBytes, dimension);
                results.add(new SearchResult(pointIds[slot], exact));
            }
        } else {
            for (int k = 0; k < target; k++) {
                results.add(new SearchResult(pointIds[heapSlots[k]], heapDists[k]));
            }
        }
        Collections.sort(results);
        return results.size() > outCount ? new ArrayList<>(results.subList(0, outCount)) : results;
    }

    private void siftDown(int idx, int n) {
        int slot = heapSlots[idx];
        float dist = heapDists[idx];
        int half = n >>> 1;
        while (idx < half) {
            int child = (idx << 1) + 1;
            int right = child + 1;
            if (right < n && isWorse(heapSlots[right], heapDists[right], heapSlots[child], heapDists[child])) {
                child = right;
            }
            if (!isWorse(heapSlots[child], heapDists[child], slot, dist)) {
                break;
            }
            heapSlots[idx] = heapSlots[child];
            heapDists[idx] = heapDists[child];
            idx = child;
        }
        heapSlots[idx] = slot;
        heapDists[idx] = dist;
    }

    private boolean isWorse(int aSlot, float aDist, int bSlot, float bDist) {
        int cmp = Float.compare(aDist, bDist);
        return cmp > 0 || (cmp == 0 && pointIds[aSlot] > pointIds[bSlot]);
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            closeSafely(codes, originals, queryScratch);
            idToSlot.clear();
            pointIds = new long[0];
            size = 0;
            capacity = 0;
        }
    }

    private static void closeSafely(OffHeapMemorySegment a, OffHeapMemorySegment b, OffHeapMemorySegment c) {
        try {
            if (a != null) {
                a.close();
            }
        } finally {
            try {
                if (b != null) {
                    b.close();
                }
            } finally {
                if (c != null) {
                    c.close();
                }
            }
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("PqFlatIndex is closed");
        }
    }

    private void validateVector(float[] vector, String label) {
        if (vector == null || vector.length != dimension) {
            throw new IllegalArgumentException(label + " dimension mismatch: expected " + dimension);
        }
        for (float v : vector) {
            if (!Float.isFinite(v)) {
                throw new IllegalArgumentException(label + " elements must be finite: " + v);
            }
        }
    }

    private void ensureCapacity(int minCapacity) {
        if (minCapacity <= capacity) {
            return;
        }
        if (minCapacity > MAX_ARRAY_CAPACITY) {
            throw new IllegalStateException("PqFlatIndex capacity overflow: " + minCapacity);
        }
        int doubled = capacity > MAX_ARRAY_CAPACITY / 2 ? MAX_ARRAY_CAPACITY : capacity * 2;
        int newCapacity = Math.max(minCapacity, doubled);
        long[] nextIds = Arrays.copyOf(pointIds, newCapacity);
        OffHeapMemorySegment nextCodes = new OffHeapMemorySegment(Math.multiplyExact((long) newCapacity, subvectors));
        OffHeapMemorySegment nextOriginals = null;
        try {
            if (size > 0) {
                codes.copySliceTo(0L, nextCodes, 0L, Math.multiplyExact((long) size, subvectors));
            }
            if (keepOriginals) {
                nextOriginals = new OffHeapMemorySegment(Math.multiplyExact((long) newCapacity, strideBytes));
                if (size > 0) {
                    originals.copySliceTo(0L, nextOriginals, 0L, Math.multiplyExact((long) size, strideBytes));
                }
            }
        } catch (Throwable t) {
            if (nextOriginals != null) {
                nextOriginals.close();
            }
            nextCodes.close();
            throw t;
        }
        codes.close();
        codes = nextCodes;
        if (keepOriginals) {
            originals.close();
            originals = nextOriginals;
        }
        pointIds = nextIds;
        capacity = newCapacity;
    }
}
