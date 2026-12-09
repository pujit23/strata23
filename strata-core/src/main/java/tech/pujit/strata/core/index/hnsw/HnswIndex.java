package tech.pujit.strata.core.index.hnsw;

import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.distance.VectorDistance;
import tech.pujit.strata.core.index.SearchResult;
import tech.pujit.strata.core.index.VectorIndex;
import tech.pujit.strata.core.memory.OffHeapMemorySegment;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * Hierarchical Navigable Small World (HNSW) approximate nearest-neighbor index
 * (Malkov &amp; Yashunin, arXiv:1603.09320, Algorithms 1, 2, 4 with
 * {@code keepPrunedConnections = false}, and Algorithm 5).
 *
 * <p>Vectors are stored contiguously off-heap in {@link OffHeapMemorySegment};
 * adjacency lists are stored on-heap in Stage 2. Insert-only and not thread-safe.
 * Negated {@link DistanceFunction#DOT_PRODUCT} is non-metric and can yield lower
 * recall than metric distances ({@code EUCLIDEAN}, {@code COSINE}).
 */
public class HnswIndex implements VectorIndex {

    private static final int DEFAULT_EF_SEARCH = 64;
    private static final long DEFAULT_SEED = 42L;
    private static final int DEFAULT_CAPACITY = 16;
    private static final int MAX_LEVEL = 16;
    private static final int MAX_ARRAY_CAPACITY = Integer.MAX_VALUE - 8;

    private final int dimension;
    private final long strideBytes;
    private final DistanceFunction distanceFunction;
    private final int m;
    private final int m0;
    private final int efConstruction;
    private final int efSearch;
    private final double levelMultiplier;
    private final SplittableRandom random;
    private final Map<Long, Integer> pointIdToNode;

    private OffHeapMemorySegment vectors;
    private final OffHeapMemorySegment queryScratch;
    private long[] pointIds;
    private int[] nodeLevels;
    private int[][][] neighbors;
    private int[][] neighborCounts;
    private int[] visitedEpoch;
    private int[] candN = new int[256], resN = new int[256];
    private float[] candD = new float[256], resD = new float[256];
    private int currentEpoch;
    private int capacity;
    private int size;
    private int entryPoint = -1;
    private int maxLevel = -1;
    private boolean closed;

    public HnswIndex(int dimension, DistanceFunction distanceFunction, int m, int efConstruction) {
        this(dimension, distanceFunction, m, efConstruction, DEFAULT_EF_SEARCH, DEFAULT_SEED);
    }

    public HnswIndex(int dimension, DistanceFunction distanceFunction, int m, int efConstruction, int efSearch, long seed) {
        if (dimension <= 0) {
            throw new IllegalArgumentException("Dimension must be positive: " + dimension);
        }
        if (distanceFunction == null) {
            throw new IllegalArgumentException("DistanceFunction must not be null");
        }
        if (m < 2) {
            throw new IllegalArgumentException("m must be at least 2: " + m);
        }
        if (efConstruction < m) {
            throw new IllegalArgumentException("efConstruction must be >= m: " + efConstruction);
        }
        if (efSearch <= 0) {
            throw new IllegalArgumentException("efSearch must be positive: " + efSearch);
        }
        this.dimension = dimension;
        this.strideBytes = Math.multiplyExact((long) dimension, Float.BYTES);
        this.distanceFunction = distanceFunction;
        this.m = m;
        this.m0 = Math.multiplyExact(m, 2);
        this.efConstruction = efConstruction;
        this.efSearch = efSearch;
        this.levelMultiplier = 1.0 / Math.log(m);
        this.random = new SplittableRandom(seed);
        this.pointIdToNode = new HashMap<>();
        this.capacity = DEFAULT_CAPACITY;
        this.pointIds = new long[DEFAULT_CAPACITY];
        this.nodeLevels = new int[DEFAULT_CAPACITY];
        this.neighbors = new int[DEFAULT_CAPACITY][][];
        this.neighborCounts = new int[DEFAULT_CAPACITY][];
        this.visitedEpoch = new int[DEFAULT_CAPACITY];
        this.vectors = new OffHeapMemorySegment(Math.multiplyExact((long) DEFAULT_CAPACITY, strideBytes));
        try {
            this.queryScratch = new OffHeapMemorySegment(strideBytes);
        } catch (Throwable t) {
            this.vectors.close();
            throw t;
        }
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
        if (pointIdToNode.containsKey(pointId)) {
            throw new IllegalArgumentException("Duplicate pointId: " + pointId);
        }
        ensureCapacity(size + 1);
        int nodeId = size;
        long offsetBytes = (long) nodeId * strideBytes;
        vectors.copyFromFloatArray(vector, offsetBytes);
        int level = computeLevel(random.nextDouble(), levelMultiplier, MAX_LEVEL);
        pointIds[nodeId] = pointId;
        nodeLevels[nodeId] = level;
        neighbors[nodeId] = new int[level + 1][];
        neighborCounts[nodeId] = new int[level + 1];
        for (int lc = 0; lc <= level; lc++) {
            neighbors[nodeId][lc] = new int[lc == 0 ? m0 : m];
        }
        pointIdToNode.put(pointId, nodeId);
        size++;

        if (entryPoint == -1) {
            entryPoint = nodeId;
            maxLevel = level;
            return;
        }

        MemorySegment raw = vectors.rawSegment();
        int currObj = entryPoint;
        // Greedy descent above target level (deliberate simplification: single best candidate)
        for (int lc = maxLevel; lc > level; lc--) {
            searchLayer(raw, offsetBytes, currObj, 1, lc);
            currObj = resN[0];
        }
        for (int lc = Math.min(level, maxLevel); lc >= 0; lc--) {
            int candCount = searchLayer(raw, offsetBytes, currObj, efConstruction, lc);
            int nextCurr = resN[0];
            List<NodeDist> candidates = new ArrayList<>(candCount);
            for (int i = 0; i < candCount; i++) candidates.add(new NodeDist(resN[i], pointIds[resN[i]], resD[i]));
            int[] selected = selectNeighborsHeuristic(candidates, m);
            System.arraycopy(selected, 0, neighbors[nodeId][lc], 0, selected.length);
            neighborCounts[nodeId][lc] = selected.length;
            for (int nb : selected) {
                addReverseLink(raw, nb, lc, nodeId);
            }
            currObj = nextCurr;
        }
        if (level > maxLevel) {
            entryPoint = nodeId;
            maxLevel = level;
        }
    }

    @Override
    public List<SearchResult> search(float[] query, int topK) {
        return search(query, topK, efSearch);
    }

    public List<SearchResult> search(float[] query, int topK, int efSearch) {
        ensureOpen();
        validateVector(query, "Query vector");
        if (topK <= 0) {
            throw new IllegalArgumentException("topK must be positive: " + topK);
        }
        if (efSearch <= 0) {
            throw new IllegalArgumentException("efSearch must be positive: " + efSearch);
        }
        if (size == 0) {
            return new ArrayList<>();
        }
        queryScratch.copyFromFloatArray(query, 0L);
        MemorySegment querySeg = queryScratch.rawSegment();
        int currObj = entryPoint;
        for (int lc = maxLevel; lc >= 1; lc--) {
            searchLayer(querySeg, 0L, currObj, 1, lc);
            currObj = resN[0];
        }
        int nearCount = searchLayer(querySeg, 0L, currObj, Math.max(efSearch, topK), 0);
        int resultCount = Math.min(topK, nearCount);
        List<SearchResult> results = new ArrayList<>(resultCount);
        for (int i = 0; i < resultCount; i++) {
            results.add(new SearchResult(pointIds[resN[i]], resD[i]));
        }
        return results;
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            try {
                vectors.close();
            } finally {
                queryScratch.close();
                pointIdToNode.clear();
                pointIds = null;
                nodeLevels = null;
                neighbors = null;
                neighborCounts = null;
                visitedEpoch = null;
                candN = null; resN = null; candD = null; resD = null;
                size = 0;
            }
        }
    }

    private int searchLayer(MemorySegment qSeg, long qOff, int enterNode, int ef, int layer) {
        int maxRes = Math.min(ef, size);
        if (resN.length < maxRes) { resN = new int[maxRes]; resD = new float[maxRes]; }
        int epoch = nextEpoch();
        MemorySegment raw = vectors.rawSegment();
        visitedEpoch[enterNode] = epoch;
        float enterDist = VectorDistance.compute(distanceFunction, qSeg, qOff, raw, (long) enterNode * strideBytes, dimension);
        candN[0] = enterNode; candD[0] = enterDist; int cLen = 1;
        resN[0] = enterNode; resD[0] = enterDist; int rLen = 1;
        while (cLen > 0) {
            int cNode = candN[0]; float cDist = candD[0];
            candN[0] = candN[--cLen]; candD[0] = candD[cLen];
            if (cLen > 0) siftDown(candN, candD, 0, cLen, true);
            if (rLen >= ef && cDist > resD[0]) break;
            int[] nbs = neighbors[cNode][layer];
            int count = neighborCounts[cNode][layer];
            for (int i = 0; i < count; i++) {
                int nb = nbs[i];
                if (visitedEpoch[nb] == epoch) continue;
                visitedEpoch[nb] = epoch;
                float dist = VectorDistance.compute(distanceFunction, qSeg, qOff, raw, (long) nb * strideBytes, dimension);
                if (rLen < ef || higher(dist, nb, resD[0], resN[0], true)) {
                    if (cLen == candN.length) {
                        int nl = candN.length > MAX_ARRAY_CAPACITY / 2 ? MAX_ARRAY_CAPACITY : candN.length * 2;
                        candN = Arrays.copyOf(candN, nl); candD = Arrays.copyOf(candD, nl);
                    }
                    candN[cLen] = nb; candD[cLen] = dist; siftUp(candN, candD, cLen++, true);
                    if (rLen < ef) { resN[rLen] = nb; resD[rLen] = dist; siftUp(resN, resD, rLen++, false); }
                    else { resN[0] = nb; resD[0] = dist; siftDown(resN, resD, 0, rLen, false); }
                }
            }
        }
        for (int i = rLen - 1; i > 0; i--) {
            int tn = resN[0]; float td = resD[0]; resN[0] = resN[i]; resD[0] = resD[i]; resN[i] = tn; resD[i] = td;
            siftDown(resN, resD, 0, i, false);
        }
        return rLen;
    }

    private boolean higher(float d1, int n1, float d2, int n2, boolean min) {
        int c = Float.compare(d1, d2);
        if (c == 0) c = Long.compare(pointIds[n1], pointIds[n2]);
        return min ? c < 0 : c > 0;
    }

    private void siftUp(int[] nodes, float[] dists, int idx, boolean min) {
        int n = nodes[idx]; float d = dists[idx];
        while (idx > 0) {
            int p = (idx - 1) >>> 1;
            if (!higher(d, n, dists[p], nodes[p], min)) break;
            nodes[idx] = nodes[p]; dists[idx] = dists[p]; idx = p;
        }
        nodes[idx] = n; dists[idx] = d;
    }

    private void siftDown(int[] nodes, float[] dists, int idx, int len, boolean min) {
        int n = nodes[idx]; float d = dists[idx];
        while ((idx << 1) + 1 < len) {
            int ch = (idx << 1) + 1;
            if (ch + 1 < len && higher(dists[ch + 1], nodes[ch + 1], dists[ch], nodes[ch], min)) ch++;
            if (!higher(dists[ch], nodes[ch], d, n, min)) break;
            nodes[idx] = nodes[ch]; dists[idx] = dists[ch]; idx = ch;
        }
        nodes[idx] = n; dists[idx] = d;
    }

    private int[] selectNeighborsHeuristic(List<NodeDist> candidates, int limit) {
        int[] selected = new int[Math.min(limit, candidates.size())];
        int count = 0;
        MemorySegment raw = vectors.rawSegment();
        for (NodeDist cand : candidates) {
            if (count == limit) {
                break;
            }
            long candOff = (long) cand.nodeId() * strideBytes;
            boolean keep = true;
            for (int i = 0; i < count; i++) {
                float interDist = VectorDistance.compute(distanceFunction, raw, candOff, raw, (long) selected[i] * strideBytes, dimension);
                if (!(cand.distance() < interDist)) {
                    keep = false;
                    break;
                }
            }
            if (keep) {
                selected[count++] = cand.nodeId();
            }
        }
        return Arrays.copyOf(selected, count);
    }

    private void addReverseLink(MemorySegment raw, int target, int layer, int newNode) {
        int maxDeg = (layer == 0) ? m0 : m;
        int deg = neighborCounts[target][layer];
        if (deg < maxDeg) {
            neighbors[target][layer][deg] = newNode;
            neighborCounts[target][layer] = deg + 1;
            return;
        }
        long targetOff = (long) target * strideBytes;
        List<NodeDist> pool = new ArrayList<>(deg + 1);
        int[] existing = neighbors[target][layer];
        for (int i = 0; i < deg; i++) {
            int nb = existing[i];
            float d = VectorDistance.compute(distanceFunction, raw, targetOff, raw, (long) nb * strideBytes, dimension);
            pool.add(new NodeDist(nb, pointIds[nb], d));
        }
        float newDist = VectorDistance.compute(distanceFunction, raw, targetOff, raw, (long) newNode * strideBytes, dimension);
        pool.add(new NodeDist(newNode, pointIds[newNode], newDist));
        Collections.sort(pool);
        int[] shrunk = selectNeighborsHeuristic(pool, maxDeg);
        System.arraycopy(shrunk, 0, existing, 0, shrunk.length);
        neighborCounts[target][layer] = shrunk.length;
    }

    private int nextEpoch() {
        if (currentEpoch == Integer.MAX_VALUE) {
            Arrays.fill(visitedEpoch, 0);
            return currentEpoch = 1;
        }
        return ++currentEpoch;
    }

    private void ensureCapacity(int minCapacity) {
        if (minCapacity <= capacity) {
            return;
        }
        if (minCapacity > MAX_ARRAY_CAPACITY) {
            throw new IllegalStateException("HnswIndex capacity overflow: " + minCapacity);
        }
        int doubled = capacity > MAX_ARRAY_CAPACITY / 2 ? MAX_ARRAY_CAPACITY : capacity * 2;
        int newCapacity = Math.max(minCapacity, doubled);
        long[] nextIds = Arrays.copyOf(pointIds, newCapacity);
        int[] nextLevels = Arrays.copyOf(nodeLevels, newCapacity);
        int[][][] nextNeighbors = Arrays.copyOf(neighbors, newCapacity);
        int[][] nextCounts = Arrays.copyOf(neighborCounts, newCapacity);
        int[] nextVisited = Arrays.copyOf(visitedEpoch, newCapacity);
        OffHeapMemorySegment nextVectors = new OffHeapMemorySegment(Math.multiplyExact((long) newCapacity, strideBytes));
        try {
            if (size > 0) {
                vectors.copySliceTo(0L, nextVectors, 0L, Math.multiplyExact((long) size, strideBytes));
            }
        } catch (Throwable t) {
            nextVectors.close();
            throw t;
        }
        vectors.close();
        vectors = nextVectors;
        pointIds = nextIds;
        nodeLevels = nextLevels;
        neighbors = nextNeighbors;
        neighborCounts = nextCounts;
        visitedEpoch = nextVisited;
        capacity = newCapacity;
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("HnswIndex is closed");
        }
    }

    private void validateVector(float[] vector, String label) {
        if (vector == null) {
            throw new IllegalArgumentException(label + " must not be null");
        }
        String prefix = label.equals("Query vector") ? "Query" : label;
        if (vector.length != dimension) {
            throw new IllegalArgumentException(prefix + " dimension mismatch: expected " + dimension + ", got " + vector.length);
        }
        for (float v : vector) {
            if (Float.isNaN(v) || Float.isInfinite(v)) {
                throw new IllegalArgumentException(prefix + " elements must be finite numbers; found: " + v);
            }
        }
    }

    private static int compareCandidate(float dist, long pointId, NodeDist other) {
        int cmp = Float.compare(dist, other.distance());
        return cmp != 0 ? cmp : Long.compare(pointId, other.pointId());
    }

    static int computeLevel(double uniformDraw, double levelMultiplier, int maxLevel) {
        double clamped = Math.max(Double.MIN_VALUE, uniformDraw);
        return Math.min(maxLevel, (int) Math.floor(-Math.log(clamped) * levelMultiplier));
    }

    int entryPointNodeId() { return entryPoint; }
    int maxLevel() { return maxLevel; }
    int nodeLevel(int nodeId) { return nodeLevels[nodeId]; }
    int[] neighborsAt(int nodeId, int layer) { return Arrays.copyOf(neighbors[nodeId][layer], neighborCounts[nodeId][layer]); }
    void setEpochForTest(int epoch) { this.currentEpoch = epoch; }

    private record NodeDist(int nodeId, long pointId, float distance) implements Comparable<NodeDist> {
        @Override
        public int compareTo(NodeDist o) {
            return compareCandidate(distance, pointId, o);
        }
    }
}
