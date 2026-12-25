package tech.pujit.strata.demo;

import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.distance.VectorDistance;
import tech.pujit.strata.core.index.SearchResult;
import tech.pujit.strata.storage.manifest.StorageManifest;
import tech.pujit.strata.storage.segment.SegmentedDurableIndex;
import tech.pujit.strata.storage.wal.WalReader;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Single-worker owner of the throwaway %TEMP% SegmentedDurableIndex durability lab. */
public final class DurabilityLabService implements AutoCloseable {

    public enum LabPhase { IDLE, READY, KILL_RUNNING, ERROR }

    public record LabState(
        LabPhase phase, String badge, String tempDirName, boolean active, long size, int segmentCount,
        long checkpointLsn, long manifestGeneration, long openedReplayedRecords, long walBytes,
        long tornTailBytesCut, int lastAcked, int lastRecoveredOps, String lastOp, List<String> events, String error
    ) {
        static LabState idle() {
            return new LabState(LabPhase.IDLE, "LIVE", "", false, 0L, 0, 0L, 0L, 0L, 0L, 0L, 0, 0, "idle", List.of(), null);
        }
    }

    public static final class LabBusyException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        public LabBusyException(String message) { super(message); }
    }

    private static final int CHILD_MAX_OPS = 250;
    private static final long RETRY_MS = 5_000L;

    private final ExecutorService labExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "strata-lab-worker"));
    private final AtomicBoolean labBusy = new AtomicBoolean(false);
    private final Deque<String> events = new ArrayDeque<>(16);
    private final Map<Long, float[]> expectedLive = new LinkedHashMap<>();
    private final Random rng = new Random(1337L);

    private volatile LabState state = LabState.idle();
    private volatile Process activeChild;
    private volatile boolean closed;

    private SegmentedDurableIndex idx;
    private Path labDir;
    private int dim = 128;
    private int vecCursor;
    private long nextId = 1L;
    private long seedCounter = 1L;
    private long tornCutBytes;
    private int lastAcked;
    private int lastRecovered;

    public LabState state() {
        return state;
    }

    public boolean isBusy() {
        return labBusy.get();
    }

    public LabState start(int dimension) {
        return submit(false, () -> {
            resetTracking();
            dim = dimension;
            labDir = Files.createTempDirectory("strata-demo-lab-");
            idx = SegmentedDurableIndex.open(labDir, dim, DistanceFunction.EUCLIDEAN, true, 0);
            return publish(LabPhase.READY, "LIVE", "start", null);
        });
    }

    public LabState addVectors(float[][] samplePool, int count) {
        if (count < 1 || count > 500) {
            throw new IllegalArgumentException("count must be in 1..500: " + count);
        }
        return submit(true, () -> {
            for (int i = 0; i < count; i++) {
                float[] vec = samplePool[vecCursor++ % samplePool.length];
                long id = nextId++;
                idx.add(id, vec);
                expectedLive.put(id, vec);
            }
            return publish(LabPhase.READY, "LIVE", "add(" + count + ")", null);
        });
    }

    public LabState deleteVectors(int count) {
        if (count < 1 || count > 500) {
            throw new IllegalArgumentException("count must be in 1..500: " + count);
        }
        return submit(true, () -> {
            int removed = 0;
            Iterator<Long> it = expectedLive.keySet().iterator();
            while (it.hasNext() && removed < count) {
                long id = it.next();
                it.remove();
                idx.delete(id);
                removed++;
            }
            return publish(LabPhase.READY, "LIVE", "delete(" + removed + ")", null);
        });
    }

    public LabState sealNow() {
        return submit(true, () -> {
            idx.seal();
            return publish(LabPhase.READY, "LIVE", "seal", null);
        });
    }

    public LabState simulateTornWrite(int bytes) {
        if (bytes < 1 || bytes > 32) {
            throw new IllegalArgumentException("bytes must be in 1..32: " + bytes);
        }
        return submit(true, () -> {
            closeIndexQuietly();
            Path wal = activeWalPath(labDir, readManifest(labDir));
            byte[] partial = new byte[bytes];
            for (int i = 0; i < bytes; i++) {
                partial[i] = (byte) (0x2A + i);
            }
            Files.write(wal, partial, StandardOpenOption.APPEND);
            long walBefore = Files.size(wal);
            idx = retryIo(() -> SegmentedDurableIndex.open(labDir, dim, DistanceFunction.EUCLIDEAN, true, 0));
            long walAfter = Files.size(activeWalPath(labDir, readManifest(labDir)));
            tornCutBytes = walBefore - walAfter;
            verifyRecoveredState(idx, expectedLive);
            return publish(LabPhase.READY, "SIMULATED", "torn(" + bytes + "B->cut=" + tornCutBytes + "B)", null);
        });
    }

    public LabState killAndRecover(Integer requestedTargetAck, int autoSealOps) {
        int target = requestedTargetAck != null ? requestedTargetAck : 5 + rng.nextInt(14);
        if (target < 4 || target > 30 || autoSealOps < 0 || autoSealOps > 10) {
            throw new IllegalArgumentException("targetAck (4..30) or autoSealOps (0..10) out of range");
        }
        return submit(true, () -> {
            closeIndexQuietly();
            long preKillLastLsn = readPreKillLastLsn(labDir, dim);
            long baseId = nextId;
            long seedBase = seedCounter++ * 10_000L;
            publish(LabPhase.KILL_RUNNING, "LIVE", "kill(targetAck=" + target + ")", null);

            Process proc = spawnChild(labDir, dim, autoSealOps, baseId, seedBase);
            activeChild = proc;
            int acked = 0;
            List<String> tailLogs = new ArrayList<>();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                if (closed) {
                    return LabState.idle();
                }
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.startsWith("ACK:")) {
                        acked++;
                        if (acked == target) {
                            proc.toHandle().destroyForcibly();
                        }
                    } else {
                        tailLogs.add(line);
                    }
                }
            } finally {
                activeChild = null;
                boolean wasInt = Thread.interrupted();
                try {
                    if (proc.isAlive()) {
                        proc.toHandle().destroyForcibly();
                    }
                    proc.waitFor(2, TimeUnit.SECONDS);
                } finally {
                    if (wasInt) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
            if (closed) {
                return LabState.idle();
            }
            if (acked == 0) {
                throw new IOException("Lab child exited with 0 ACKs: " + String.join(" | ", tailLogs));
            }
            idx = retryIo(() -> SegmentedDurableIndex.open(labDir, dim, DistanceFunction.EUCLIDEAN, true, autoSealOps));
            long recoveredLong = (idx.checkpointLsn() + idx.openedReplayedRecords()) - preKillLastLsn;
            if (recoveredLong < acked || recoveredLong > acked + 1L) {
                throw new IllegalStateException("ACK bound failed: acked=" + acked + ", recoveredOps=" + recoveredLong);
            }
            int recovered = (int) recoveredLong;
            applyChildOpsToOracle(baseId, seedBase, recovered);
            verifyRecoveredState(idx, expectedLive);
            lastAcked = acked;
            lastRecovered = recovered;
            return publish(LabPhase.READY, "LIVE", "killRecover(acked=" + acked + ",recovered=" + recovered + ")", null);
        });
    }

    public LabState reset() {
        return submit(false, () -> {
            resetTracking();
            LabState idle = LabState.idle();
            state = idle;
            return idle;
        });
    }

    private void resetTracking() throws IOException {
        cleanupTempAndIndex();
        vecCursor = 0;
        nextId = 1L;
        tornCutBytes = 0L;
        lastAcked = 0;
        lastRecovered = 0;
        expectedLive.clear();
        events.clear();
    }

    @Override
    public void close() {
        closed = true;
        Process child = activeChild;
        if (child != null) {
            child.toHandle().destroyForcibly();
        }
        labExecutor.shutdownNow();
        boolean interrupted = Thread.interrupted();
        boolean stopped = false;
        try {
            if (child != null) {
                child.waitFor(2, TimeUnit.SECONDS);
            }
            stopped = labExecutor.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            interrupted = true;
            stopped = labExecutor.isTerminated();
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        if (stopped) {
            try {
                cleanupTempAndIndex();
            } catch (IOException ignored) {}
        }
    }

    private LabState submit(boolean requireActive, Callable<LabState> action) {
        if (closed) {
            throw new LabBusyException("Lab service is closed");
        }
        if (!labBusy.compareAndSet(false, true)) {
            throw new LabBusyException("Durability lab operation already in progress");
        }
        try {
            if (requireActive && !state.active()) {
                throw new LabBusyException("Lab not active; call POST /api/lab/start first");
            }
            return labExecutor.submit(() -> {
                try {
                    return action.call();
                } catch (Exception e) {
                    String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    publish(LabPhase.ERROR, "LIVE", "error", msg);
                    throw e;
                }
            }).get();
        } catch (RejectedExecutionException | CancellationException e) {
            throw new LabBusyException("Lab service is closed");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LabBusyException("Lab operation interrupted");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException(cause != null ? cause.getMessage() : e.getMessage(), cause);
        } finally {
            labBusy.set(false);
        }
    }

    private void applyChildOpsToOracle(long baseId, long seedBase, int recoveredOps) {
        for (int seq = 1; seq <= recoveredOps; seq++) {
            if (seq % 4 == 0) {
                expectedLive.remove(baseId + (seq - 2));
            } else {
                expectedLive.put(baseId + seq, DemoLabChildMain.deterministicVector(dim, seedBase + seq));
            }
        }
        nextId = Math.max(nextId, baseId + recoveredOps + 1L);
    }

    /** Verifies live count, recovered IDs/deletes, and exact vector distances match every expected vector. */
    static void verifyRecoveredState(SegmentedDurableIndex recoveredIdx, Map<Long, float[]> expected) {
        if (recoveredIdx.size() != expected.size()) {
            throw new IllegalStateException("Size mismatch: " + recoveredIdx.size() + " vs " + expected.size());
        }
        if (expected.isEmpty()) {
            return;
        }
        float[] probe = expected.values().iterator().next();
        List<SearchResult> all = recoveredIdx.search(probe, expected.size());
        Set<Long> actualIds = new HashSet<>(all.size() * 2);
        for (SearchResult sr : all) {
            float[] vec = expected.get(sr.pointId());
            if (vec == null || !actualIds.add(sr.pointId())) {
                throw new IllegalStateException("Unexpected or duplicate recovered id: " + sr.pointId());
            }
            float dist = VectorDistance.compute(DistanceFunction.EUCLIDEAN, probe, vec);
            float tol = 1e-4f * Math.max(1.0f, Math.abs(dist));
            if (Math.abs(sr.score() - dist) > tol) {
                throw new IllegalStateException("Vector content mismatch for id=" + sr.pointId()
                    + ": actual=" + sr.score() + ", expected=" + dist);
            }
        }
        if (!actualIds.equals(expected.keySet())) {
            throw new IllegalStateException("Recovered pointId set differs from expected live IDs/deletes");
        }
    }

    private LabState publish(LabPhase phase, String badge, String op, String error) {
        if (events.size() == 16) {
            events.removeFirst();
        }
        events.addLast(op + (error != null ? " [" + error + "]" : ""));
        long ckpt = 0L;
        long gen = 0L;
        long walBytes = 0L;
        try {
            StorageManifest m = labDir == null ? null : readManifest(labDir);
            if (m != null) {
                gen = m.generation();
                ckpt = m.checkpointLsn();
            }
            Path wPath = labDir == null ? null : activeWalPath(labDir, m);
            if (wPath != null && Files.isRegularFile(wPath)) {
                walBytes = Files.size(wPath);
            }
        } catch (IOException ignored) {}

        LabState next = new LabState(
            phase, badge, labDir == null ? "" : labDir.getFileName().toString(), idx != null,
            idx == null ? 0L : idx.size(), idx == null ? 0 : idx.segmentCount(),
            idx == null ? ckpt : idx.checkpointLsn(), gen,
            idx == null ? 0L : idx.openedReplayedRecords(), walBytes, tornCutBytes,
            lastAcked, lastRecovered, op, List.copyOf(events), error
        );
        this.state = next;
        return next;
    }

    private static StorageManifest readManifest(Path dir) throws IOException {
        Path mPath = dir.resolve(StorageManifest.FILE_NAME);
        return Files.isRegularFile(mPath) ? StorageManifest.read(mPath) : null;
    }

    private static Path activeWalPath(Path dir, StorageManifest manifest) {
        return dir.resolve(manifest != null ? manifest.activeWalFile() : "wal-000001.log");
    }

    private static long readPreKillLastLsn(Path dir, int dim) throws IOException {
        StorageManifest m = readManifest(dir);
        long ckpt = m != null ? m.checkpointLsn() : 0L;
        Path walPath = activeWalPath(dir, m);
        if (!Files.isRegularFile(walPath)) {
            return ckpt;
        }
        return Math.max(ckpt, WalReader.scan(walPath, dim, e -> {}).lastLsn());
    }

    private static Process spawnChild(Path dir, int dim, int autoSealOps, long baseId, long seedBase) throws IOException {
        boolean win = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String javaBin = Path.of(System.getProperty("java.home"), "bin", win ? "java.exe" : "java").toString();
        ProcessBuilder pb = new ProcessBuilder(
            javaBin, "--add-modules", "jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED",
            "-Xmx512m", "-cp", System.getProperty("java.class.path"),
            DemoLabChildMain.class.getName(), dir.toString(), Integer.toString(dim),
            Integer.toString(autoSealOps), Long.toString(baseId), Long.toString(seedBase), Integer.toString(CHILD_MAX_OPS)
        );
        pb.redirectErrorStream(true);
        return pb.start();
    }

    private void closeIndexQuietly() {
        if (idx != null) {
            try {
                idx.close();
            } finally {
                idx = null;
            }
        }
    }

    private void cleanupTempAndIndex() throws IOException {
        closeIndexQuietly();
        if (labDir != null) {
            Path target = labDir;
            retryIo(() -> {
                if (Files.exists(target)) {
                    try (var walk = Files.walk(target)) {
                        for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                            Files.deleteIfExists(p);
                        }
                    }
                }
                return null;
            });
            labDir = null;
        }
    }

    private static <T> T retryIo(IoRetry<T> op) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(RETRY_MS);
        IOException last = null;
        while (System.nanoTime() < deadline) {
            try {
                return op.call();
            } catch (IOException e) {
                last = e;
                try {
                    Thread.sleep(40L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
        throw last != null ? last : new IOException("Timed out retrying I/O operation");
    }

    @FunctionalInterface
    private interface IoRetry<T> {
        T call() throws IOException;
    }
}
