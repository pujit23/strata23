package tech.pujit.strata.demo;

import jdk.incubator.vector.FloatVector;
import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.eval.RecallMetrics;
import tech.pujit.strata.core.index.SearchResult;
import tech.pujit.strata.core.index.VectorIndex;
import tech.pujit.strata.core.index.flat.FlatIndex;
import tech.pujit.strata.core.index.hnsw.HnswIndex;
import tech.pujit.strata.core.index.pq.PqFlatIndex;
import tech.pujit.strata.core.quantize.ProductQuantizer;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** Single-worker owner of the read-only live indexes, warmup, timing, and statistics. */
public final class DemoEngine implements AutoCloseable {

    public enum Phase {
        STARTING, LOADING_VECTORS, BUILDING_FLAT, BUILDING_HNSW, TRAINING_PQ,
        ENCODING_PQ, COMPUTING_PCA, WARMING_UP, READY, FAILED
    }

    public record Dataset(float[][] base, float[][] learn, float[][] queries) {}
    public record SearchMetric(double medianMs, double minMs, double maxMs, double recallAtK, List<SearchResult> results) {}
    public record AllSearch(int queryId, int k, int ef, int r, int repeats, float[] query,
                            SearchMetric flat, SearchMetric hnsw, SearchMetric pqRerank, SearchMetric pqCodesOnly) {}
    public record StatusView(boolean ready, Phase phase, long phaseElapsedMs, long totalElapsedMs,
                             int n, int trainSize, boolean quickMode, int queryCount, int simdBits, long maxHeapMiB, String error) {}
    public record StatsView(long n, int dim, boolean quickMode, int trainSize, long flatStoredBytes, long hnswRawStoredBytes,
                            long pqStoredCodeBytes, long pqAllocCodeBytes, long pqCodebookBytes, long pqOriginalsTotalBytes,
                            int evalQueries, double pqRerankRecall, double pqCodesOnlyRecall, double codesOnlyEncodeMs) {}

    private static final int HNSW_M = 16;
    private static final int HNSW_EF_CONSTRUCT = 200;
    private static final int PQ_SUBVECTORS = 16;
    private static final long SEED = 42L;
    private static final int SEARCH_REPEATS = 5;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> new Thread(r, "strata-search-worker"));
    private final int targetN;
    private final int trainSize;
    private final boolean quickMode;
    private final long startNs = System.nanoTime();
    private volatile Phase phase = Phase.STARTING;
    private volatile long phaseStartNs = startNs;
    private volatile String errorMsg;
    private volatile StatsView stats;
    private volatile float[][] queries;
    private volatile float[][] baseVectors;
    private volatile PcaProjector pca;
    private volatile boolean closed;
    private final AtomicBoolean indexesClosed = new AtomicBoolean();

    private FlatIndex flat;
    private HnswIndex hnsw;
    private ProductQuantizer pq;
    private PqFlatIndex pqRerank;
    private PqFlatIndex pqCodesOnly;

    public DemoEngine(int targetN, int trainSize, boolean quickMode) {
        this.targetN = targetN;
        this.trainSize = trainSize;
        this.quickMode = quickMode;
    }

    public void startAsync(Supplier<Dataset> loader) {
        executor.execute(() -> buildAll(loader));
    }

    public static Supplier<Dataset> siftLoader(Path dataDir, int n, int trainSize, int maxQueries) {
        return () -> {
            try {
                float[][] base = FvecsLoader.loadPrefix(dataDir.resolve("sift_base.fvecs"), 128, n);
                float[][] learn = FvecsLoader.loadPrefix(dataDir.resolve("sift_learn.fvecs"), 128, trainSize);
                float[][] qs = FvecsLoader.loadPrefix(dataDir.resolve("sift_query.fvecs"), 128, maxQueries);
                return new Dataset(base, learn, qs);
            } catch (IOException e) {
                throw new IllegalStateException(e.getMessage(), e);
            }
        };
    }

    public StatusView status() {
        long now = System.nanoTime();
        Phase p = phase;
        float[][] qs = queries;
        return new StatusView(p == Phase.READY, p, Math.max(0L, (now - phaseStartNs) / 1_000_000L),
            (now - startNs) / 1_000_000L, targetN, trainSize, quickMode, qs == null ? 0 : qs.length,
            FloatVector.SPECIES_PREFERRED.vectorBitSize(), Runtime.getRuntime().maxMemory() >> 20, errorMsg);
    }

    public StatsView requireStats() {
        StatsView s = stats;
        if (s == null) {
            throw new NotReadyException(phase);
        }
        return s;
    }

    public float[][] requireBaseSample(int maxCount) {
        float[][] base = baseVectors;
        if (base == null || phase != Phase.READY) {
            throw new NotReadyException(phase);
        }
        return base.length <= maxCount ? base : Arrays.copyOf(base, maxCount);
    }

    public PcaProjector requirePca() {
        PcaProjector p = pca;
        if (closed || p == null || phase != Phase.READY) {
            throw new NotReadyException(phase);
        }
        return p;
    }

    public float[] projectPoint(long id) {
        PcaProjector p = pca;
        float[][] base = baseVectors;
        if (p == null || base == null || id < 0 || id >= base.length) {
            return null;
        }
        return p.project(base[(int) id]);
    }

    public AllSearch search(int q, int k, int ef, int r) {
        if (closed || phase != Phase.READY) {
            throw new NotReadyException(phase);
        }
        if (q < 0 || q >= queries.length || k < 1 || k > 100 || ef < 1 || ef > 512 || r < 1 || r > 1000) {
            throw new IllegalArgumentException("Search parameter out of bounds");
        }
        try {
            return CompletableFuture.supplyAsync(() -> executeSearch(q, k, ef, r), executor).join();
        } catch (RejectedExecutionException e) {
            throw new NotReadyException(phase);
        }
    }

    private void buildAll(Supplier<Dataset> loader) {
        try {
            setPhase(Phase.LOADING_VECTORS);
            Dataset ds = loader.get();
            if (closed) return;
            if (ds.base().length == 0 || ds.queries().length == 0) {
                throw new IllegalArgumentException("Empty dataset");
            }
            int dim = ds.base()[0].length;
            this.baseVectors = ds.base();
            this.queries = ds.queries();

            setPhase(Phase.BUILDING_FLAT);
            flat = new FlatIndex(dim, DistanceFunction.EUCLIDEAN);
            if (!addAll(flat, ds.base())) return;
            setPhase(Phase.BUILDING_HNSW);
            int m = Math.min(HNSW_M, Math.max(2, dim));
            hnsw = new HnswIndex(dim, DistanceFunction.EUCLIDEAN, m, Math.max(m, HNSW_EF_CONSTRUCT), 64, SEED);
            if (!addAll(hnsw, ds.base())) return;
            setPhase(Phase.TRAINING_PQ);
            int subvecs = dim % PQ_SUBVECTORS == 0 ? PQ_SUBVECTORS : Math.min(8, dim);
            pq = ProductQuantizer.train(ds.learn(), subvecs, 8, SEED);
            if (closed) return;

            setPhase(Phase.ENCODING_PQ);
            pqRerank = new PqFlatIndex(pq, DistanceFunction.EUCLIDEAN, true, 100);
            if (!addAll(pqRerank, ds.base())) return;
            long tc0 = System.nanoTime();
            pqCodesOnly = new PqFlatIndex(pq, DistanceFunction.EUCLIDEAN, false);
            if (!addAll(pqCodesOnly, ds.base())) return;
            double codesOnlyMs = (System.nanoTime() - tc0) / 1e6;

            setPhase(Phase.COMPUTING_PCA);
            float[][] pcaSample = ds.base().length <= 3_000 ? ds.base() : Arrays.copyOf(ds.base(), 3_000);
            this.pca = PcaProjector.fit(pcaSample, ds.base().length, SEED);
            if (closed) return;

            setPhase(Phase.WARMING_UP);
            int warmN = Math.min(200, ds.queries().length);
            for (int i = 0; i < warmN; i++) {
                flat.search(ds.queries()[i], 10);
                hnsw.search(ds.queries()[i], 10, 64);
                pqRerank.search(ds.queries()[i], 10, 100);
                pqCodesOnly.search(ds.queries()[i], 10);
            }
            int evalN = Math.min(100, ds.queries().length);
            double sumRerank = 0.0;
            double sumCodes = 0.0;
            for (int i = 0; i < evalN; i++) {
                List<SearchResult> fRes = flat.search(ds.queries()[i], 10);
                sumRerank += RecallMetrics.recallAtK(fRes, pqRerank.search(ds.queries()[i], 10, 100), 10);
                sumCodes += RecallMetrics.recallAtK(fRes, pqCodesOnly.search(ds.queries()[i], 10), 10);
            }
            long rawBytes = flat.size() * dim * Float.BYTES;
            long codeBytes = pqRerank.size() * pq.subvectors();
            long codebookB = (long) ProductQuantizer.CENTROIDS * dim * Float.BYTES;
            this.stats = new StatsView(flat.size(), dim, quickMode, ds.learn().length, rawBytes, hnsw.size() * dim * Float.BYTES,
                codeBytes, pqRerank.allocatedCodeBytes(), codebookB, codeBytes + rawBytes + codebookB,
                evalN, sumRerank / evalN, sumCodes / evalN, codesOnlyMs);
            setPhase(Phase.READY);
        } catch (Throwable t) {
            this.errorMsg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            setPhase(Phase.FAILED);
        } finally {
            if (closed || phase != Phase.READY) {
                closeIndexes();
            }
        }
    }

    private AllSearch executeSearch(int q, int k, int ef, int r) {
        float[] qv = queries[q];
        SearchMetric fm = measure(() -> flat.search(qv, k), null, k);
        SearchMetric hm = measure(() -> hnsw.search(qv, k, ef), fm.results(), k);
        SearchMetric pm = measure(() -> pqRerank.search(qv, k, r), fm.results(), k);
        SearchMetric cm = measure(() -> pqCodesOnly.search(qv, k), fm.results(), k);
        return new AllSearch(q, k, ef, r, SEARCH_REPEATS, qv, fm, hm, pm, cm);
    }

    private SearchMetric measure(Supplier<List<SearchResult>> fn, List<SearchResult> exact, int k) {
        double[] times = new double[SEARCH_REPEATS];
        List<SearchResult> res = null;
        for (int i = 0; i < SEARCH_REPEATS; i++) {
            long t0 = System.nanoTime();
            res = fn.get();
            times[i] = (System.nanoTime() - t0) / 1e6;
        }
        Arrays.sort(times);
        double recall = exact == null ? 1.0 : RecallMetrics.recallAtK(exact, res, k);
        return new SearchMetric(times[SEARCH_REPEATS / 2], times[0], times[SEARCH_REPEATS - 1], recall, res);
    }

    private boolean addAll(VectorIndex index, float[][] vecs) {
        for (int i = 0; i < vecs.length && !closed; i++) {
            index.add(i, vecs[i]);
        }
        return !closed;
    }

    private void setPhase(Phase p) {
        this.phaseStartNs = System.nanoTime();
        this.phase = p;
    }

    @Override
    public void close() {
        closeWithTimeout(5_000L);
    }

    boolean closeWithTimeout(long timeoutMs) {
        closed = true;
        executor.shutdownNow();
        boolean interrupted = Thread.interrupted();
        boolean stopped;
        try {
            stopped = executor.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            interrupted = true;
            stopped = executor.isTerminated();
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        if (stopped) {
            closeIndexes();
        }
        return stopped;
    }

    private void closeIndexes() {
        if (indexesClosed.compareAndSet(false, true)) {
            for (AutoCloseable c : new AutoCloseable[]{flat, hnsw, pqRerank, pqCodesOnly}) {
                if (c != null) {
                    try {
                        c.close();
                    } catch (Exception ignored) {}
                }
            }
        }
    }

    public static final class NotReadyException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        public NotReadyException(Phase phase) {
            super("Engine not ready: " + phase);
        }
    }
}
