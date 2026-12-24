package tech.pujit.strata.storage.segment;

import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.distance.VectorDistance;
import tech.pujit.strata.core.index.SearchResult;
import tech.pujit.strata.core.index.VectorIndex;
import tech.pujit.strata.core.index.flat.FlatIndex;
import tech.pujit.strata.core.memory.OffHeapMemorySegment;
import tech.pujit.strata.storage.manifest.StorageManifest;
import tech.pujit.strata.storage.manifest.StorageManifest.SegmentEntry;
import tech.pujit.strata.storage.wal.WalReader;
import tech.pujit.strata.storage.wal.WalRecordType;
import tech.pujit.strata.storage.wal.WalWriter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Single-owner durable vector index backed by an active {@link FlatIndex}, rotated binary
 * {@code v2} WAL, immutable memory-mapped {@link SealedSegment} files, and {@link StorageManifest}.
 */
public final class SegmentedDurableIndex implements VectorIndex {

    private static final Pattern SEG_PATTERN = Pattern.compile("\\Aseg-(\\d{6})\\.seg\\z");
    private static final Pattern WAL_PATTERN = Pattern.compile("\\Awal-(\\d{6})\\.log\\z");
    private static final Pattern TMP_PATTERN = Pattern.compile("\\A(MANIFEST\\.tmp|seg-\\d{6}\\.seg\\.tmp|wal-\\d{6}\\.log\\.tmp)\\z");

    private final Path dir;
    private final int dimension;
    private final DistanceFunction distanceFunction;
    private final boolean syncOnAppend;
    private final int autoSealOps;
    private final OffHeapMemorySegment queryScratch;
    private final List<SealedSegment> sealedSegments;
    private final List<BitSet> deadSlots;
    private final List<Integer> segLiveCounts;
    private final Map<Long, Long> liveSegMap;
    private final Set<Long> activeOverwroteSealed;
    private final Map<Long, Long> pendingDeletes;

    private FlatIndex activeIndex;
    private WalWriter wal;
    private StorageManifest manifest;
    private long nextWalNum;
    private long nextSegNum;
    private int opsSinceSeal;
    private int sealedLiveTotal;
    private final long openedReplayedRecords;
    private boolean closed;
    private boolean failed;

    private SegmentedDurableIndex(
        Path dir, int dimension, DistanceFunction distanceFunction, boolean syncOnAppend, int autoSealOps,
        OffHeapMemorySegment queryScratch, List<SealedSegment> sealedSegments, List<BitSet> deadSlots,
        List<Integer> segLiveCounts, Map<Long, Long> liveSegMap, Set<Long> activeOverwroteSealed,
        Map<Long, Long> pendingDeletes, FlatIndex activeIndex, WalWriter wal, StorageManifest manifest,
        long nextWalNum, long nextSegNum, int sealedLiveTotal, long openedReplayedRecords
    ) {
        this.dir = dir;
        this.dimension = dimension;
        this.distanceFunction = distanceFunction;
        this.syncOnAppend = syncOnAppend;
        this.autoSealOps = autoSealOps;
        this.queryScratch = queryScratch;
        this.sealedSegments = sealedSegments;
        this.deadSlots = deadSlots;
        this.segLiveCounts = segLiveCounts;
        this.liveSegMap = liveSegMap;
        this.activeOverwroteSealed = activeOverwroteSealed;
        this.pendingDeletes = pendingDeletes;
        this.activeIndex = activeIndex;
        this.wal = wal;
        this.manifest = manifest;
        this.nextWalNum = nextWalNum;
        this.nextSegNum = nextSegNum;
        this.sealedLiveTotal = sealedLiveTotal;
        this.openedReplayedRecords = openedReplayedRecords;
    }

    /** Opens or creates a segmented durable index in {@code dir}. */
    public static SegmentedDurableIndex open(
        Path dir, int dimension, DistanceFunction distanceFunction, boolean syncOnAppend, int autoSealOps
    ) throws IOException {
        if (ByteOrder.nativeOrder() != ByteOrder.LITTLE_ENDIAN) {
            throw new IOException("SegmentedDurableIndex requires a little-endian host");
        }
        if (dir == null || distanceFunction == null || dimension < 1 || dimension > WalWriter.MAX_DIM || autoSealOps < 0) {
            throw new IllegalArgumentException("Invalid directory, metric, dimension, or autoSealOps: " + dimension);
        }
        Files.createDirectories(dir);
        List<SealedSegment> segments = new ArrayList<>();
        List<BitSet> dead = new ArrayList<>();
        List<Integer> liveCounts = new ArrayList<>();
        Map<Long, Long> liveMap = new HashMap<>();
        Set<Long> overwrote = new HashSet<>();
        Map<Long, Long> deletes = new HashMap<>();
        FlatIndex active = new FlatIndex(dimension, distanceFunction);
        OffHeapMemorySegment scratch = new OffHeapMemorySegment((long) dimension * Float.BYTES);
        FileChannel walCh = null;
        FileLock walLock = null;
        try {
            StorageManifest mf = loadOrInitManifest(dir);
            int[] liveTotal = {loadSegments(dir, mf, dimension, segments, dead, liveCounts, liveMap)};
            List<Path> toDelete = collectOldAndOrphanFiles(dir, mf, dimension);
            Path activeWalPath = dir.resolve(mf.activeWalFile());
            walCh = FileChannel.open(activeWalPath, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
            walLock = WalWriter.acquireLock(walCh);
            long minReplay = mf.checkpointLsn() + 1L;
            long[] replayed = {0L};
            WalReader.ScanResult scan = WalReader.scanChannel(walCh, dimension, mf.activeWalFirstLsn(), entry -> {
                if (entry.lsn() >= minReplay) {
                    replayed[0]++;
                    if (entry.type() == WalRecordType.UPSERT) {
                        active.add(entry.pointId(), entry.vector());
                        applyUpsertState(entry.pointId(), dead, liveCounts, liveMap, overwrote, deletes, liveTotal);
                    } else {
                        active.delete(entry.pointId());
                        applyDeleteState(entry.pointId(), entry.lsn(), dead, liveCounts, liveMap, overwrote, deletes, liveTotal);
                    }
                }
            });
            if (scan.truncatedTail()) {
                walCh.truncate(scan.validEndOffset());
                walCh.force(true);
            }
            long nextLsn = Math.max(scan.lastLsn() + 1L, mf.activeWalFirstLsn());
            WalWriter attached = WalWriter.attachRecoveredV2(walCh, walLock, mf.activeWalFirstLsn(), nextLsn, scan.validEndOffset(), syncOnAppend);
            walCh = null;
            walLock = null;
            if (!toDelete.isEmpty()) {
                for (Path p : toDelete) {
                    Files.deleteIfExists(p);
                }
                WalWriter.fsyncDir(dir);
            }
            long maxWalNum = parseSeq(WAL_PATTERN, mf.activeWalFile());
            long maxSegNum = mf.segments().isEmpty() ? 0L : parseSeq(SEG_PATTERN, mf.segments().getLast().fileName());
            return new SegmentedDurableIndex(
                dir, dimension, distanceFunction, syncOnAppend, autoSealOps, scratch, segments, dead, liveCounts,
                liveMap, overwrote, deletes, active, attached, mf, maxWalNum + 1L, maxSegNum + 1L, liveTotal[0], replayed[0]
            );
        } catch (Throwable t) {
            closeOnFailure(walLock, walCh, active, scratch, segments, t);
            throw t;
        }
    }

    private static StorageManifest loadOrInitManifest(Path dir) throws IOException {
        Path mfPath = dir.resolve(StorageManifest.FILE_NAME);
        if (Files.exists(mfPath)) {
            return StorageManifest.read(mfPath);
        }
        try (Stream<Path> files = Files.list(dir)) {
            for (Path p : files.toList()) {
                String name = p.getFileName().toString();
                if (Files.isRegularFile(p) && (SEG_PATTERN.matcher(name).matches() || WAL_PATTERN.matcher(name).matches())) {
                    throw new IOException("Missing MANIFEST with existing storage file: " + name);
                }
                if (Files.isRegularFile(p) && TMP_PATTERN.matcher(name).matches()) {
                    Files.deleteIfExists(p);
                }
            }
        }
        StorageManifest init = new StorageManifest(0L, 0L, List.of(), "wal-000001.log", 1L);
        init.writeAtomic(dir);
        return init;
    }

    private static int loadSegments(
        Path dir, StorageManifest mf, int dim, List<SealedSegment> segments, List<BitSet> dead,
        List<Integer> liveCounts, Map<Long, Long> liveMap
    ) throws IOException {
        long prevMaxLsn = 0L;
        int liveTotal = 0;
        for (int segIdx = 0; segIdx < mf.segments().size(); segIdx++) {
            SegmentEntry e = mf.segments().get(segIdx);
            SealedSegment seg = SealedSegment.openAndVerify(dir.resolve(e.fileName()), dim, e.fileSize(), e.crc32());
            segments.add(seg);
            if (seg.minLsn() <= prevMaxLsn || seg.maxLsn() > mf.checkpointLsn()) {
                throw new IOException("Segment LSN order/checkpoint invariant violated in " + e.fileName());
            }
            prevMaxLsn = seg.maxLsn();
            dead.add(null);
            int entries = seg.entryCount();
            liveCounts.add(entries);
            liveTotal += entries;
            for (int slot = 0; slot < entries; slot++) {
                long id = seg.pointIdAt(slot);
                Long prev = liveMap.put(id, pack(segIdx, slot));
                if (prev != null) {
                    if ((int) (prev >>> 32) == segIdx) {
                        throw new IOException("Duplicate pointId " + id + " in " + e.fileName());
                    }
                    liveTotal += markDead(dead, liveCounts, segments, prev);
                }
            }
            for (int t = 0; t < seg.tombstoneCount(); t++) {
                Long prev = liveMap.remove(seg.tombstoneAt(t).pointId());
                if (prev != null) {
                    liveTotal += markDead(dead, liveCounts, segments, prev);
                }
            }
        }
        return liveTotal;
    }

    private static List<Path> collectOldAndOrphanFiles(Path dir, StorageManifest mf, int dim) throws IOException {
        Set<String> expectedSegs = new HashSet<>();
        for (SegmentEntry e : mf.segments()) {
            expectedSegs.add(e.fileName());
        }
        long activeWalSeq = parseSeq(WAL_PATTERN, mf.activeWalFile());
        List<Path> toDelete = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path p : files.toList()) {
                if (!Files.isRegularFile(p)) {
                    continue;
                }
                String name = p.getFileName().toString();
                if (TMP_PATTERN.matcher(name).matches() || (SEG_PATTERN.matcher(name).matches() && !expectedSegs.contains(name))) {
                    toDelete.add(p);
                } else if (WAL_PATTERN.matcher(name).matches() && !name.equals(mf.activeWalFile())) {
                    long walSeq = parseSeq(WAL_PATTERN, name);
                    try (FileChannel ch = FileChannel.open(p, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                        FileLock lock = WalWriter.acquireLock(ch);
                        try {
                            boolean[] hasRecords = {false};
                            WalReader.ScanResult scan = WalReader.scanChannel(ch, dim, 0L, entry -> hasRecords[0] = true);
                            if (walSeq > activeWalSeq && hasRecords[0]) {
                                throw new IOException("Orphaned newer WAL contains records: " + name);
                            }
                            if (walSeq < activeWalSeq && scan.lastLsn() > mf.checkpointLsn()) {
                                throw new IOException("Old WAL exceeds checkpointLsn in " + name);
                            }
                        } finally {
                            if (lock.isValid()) {
                                lock.release();
                            }
                        }
                    }
                    toDelete.add(p);
                }
            }
        }
        return toDelete;
    }

    private static void applyUpsertState(
        long id, List<BitSet> dead, List<Integer> liveCounts, Map<Long, Long> liveMap,
        Set<Long> overwrote, Map<Long, Long> deletes, int[] liveTotal
    ) {
        Long prev = liveMap.remove(id);
        if (prev != null) {
            liveTotal[0] += markDead(dead, liveCounts, null, prev);
            overwrote.add(id);
        } else if (deletes.remove(id) != null) {
            overwrote.add(id);
        }
    }

    private static boolean applyDeleteState(
        long id, long lsn, List<BitSet> dead, List<Integer> liveCounts, Map<Long, Long> liveMap,
        Set<Long> overwrote, Map<Long, Long> deletes, int[] liveTotal
    ) {
        Long prev = liveMap.remove(id);
        if (prev != null) {
            liveTotal[0] += markDead(dead, liveCounts, null, prev);
            deletes.put(id, lsn);
            return true;
        }
        if (overwrote.remove(id)) {
            deletes.put(id, lsn);
        }
        return false;
    }

    private static int markDead(List<BitSet> dead, List<Integer> liveCounts, List<SealedSegment> segs, long packed) {
        int sIdx = (int) (packed >>> 32);
        int slot = (int) packed;
        BitSet bs = dead.get(sIdx);
        if (bs == null) {
            bs = segs != null ? new BitSet(segs.get(sIdx).entryCount()) : new BitSet();
            dead.set(sIdx, bs);
        }
        if (!bs.get(slot)) {
            bs.set(slot);
            liveCounts.set(sIdx, liveCounts.get(sIdx) - 1);
            return -1;
        }
        return 0;
    }

    private static long pack(int segIdx, int slot) {
        return ((long) segIdx << 32) | (slot & 0xFFFF_FFFFL);
    }

    private static long parseSeq(Pattern p, String name) {
        Matcher m = p.matcher(name);
        if (!m.matches()) {
            throw new IllegalStateException("Unexpected managed filename: " + name);
        }
        return Long.parseLong(m.group(1));
    }

    private static void closeOnFailure(
        FileLock lock, FileChannel ch, FlatIndex active, OffHeapMemorySegment scratch,
        List<SealedSegment> segments, Throwable cause
    ) {
        if (lock != null && lock.isValid()) {
            try {
                lock.release();
            } catch (Throwable t) {
                cause.addSuppressed(t);
            }
        }
        if (ch != null) {
            WalWriter.closeChannelQuietly(ch, cause);
        }
        for (SealedSegment seg : segments) {
            try {
                seg.close();
            } catch (Throwable t) {
                cause.addSuppressed(t);
            }
        }
        try {
            active.close();
        } catch (Throwable t) {
            cause.addSuppressed(t);
        }
        try {
            scratch.close();
        } catch (Throwable t) {
            cause.addSuppressed(t);
        }
    }

    @Override
    public long size() {
        ensureUsable();
        return sealedLiveTotal + activeIndex.size();
    }

    @Override
    public int dimension() {
        ensureUsable();
        return dimension;
    }

    public int segmentCount() {
        ensureUsable();
        return sealedSegments.size();
    }

    public long checkpointLsn() {
        ensureUsable();
        return manifest.checkpointLsn();
    }

    public long openedReplayedRecords() {
        ensureUsable();
        return openedReplayedRecords;
    }

    @Override
    public void add(long pointId, float[] vector) {
        ensureUsable();
        validateVector(vector, "Vector");
        try {
            wal.appendUpsert(pointId, vector);
            activeIndex.add(pointId, vector);
            int[] total = {sealedLiveTotal};
            applyUpsertState(pointId, deadSlots, segLiveCounts, liveSegMap, activeOverwroteSealed, pendingDeletes, total);
            sealedLiveTotal = total[0];
            opsSinceSeal++;
            maybeAutoSeal();
        } catch (IOException e) {
            failStop(e);
            throw new UncheckedIOException(e);
        } catch (RuntimeException | Error t) {
            failStop(t);
            throw t;
        }
    }

    public boolean delete(long pointId) {
        ensureUsable();
        try {
            long lsn = wal.appendDelete(pointId);
            boolean activeDel = activeIndex.delete(pointId);
            int[] total = {sealedLiveTotal};
            boolean sealedDel = applyDeleteState(pointId, lsn, deadSlots, segLiveCounts, liveSegMap, activeOverwroteSealed, pendingDeletes, total);
            sealedLiveTotal = total[0];
            opsSinceSeal++;
            maybeAutoSeal();
            return activeDel || sealedDel;
        } catch (IOException e) {
            failStop(e);
            throw new UncheckedIOException(e);
        } catch (RuntimeException | Error t) {
            failStop(t);
            throw t;
        }
    }

    public void sync() throws IOException {
        ensureUsable();
        try {
            wal.sync();
        } catch (IOException | RuntimeException | Error t) {
            failStop(t);
            throw t;
        }
    }

    public boolean seal() throws IOException {
        ensureUsable();
        int entries = (int) activeIndex.size();
        if (entries == 0 && pendingDeletes.isEmpty()) {
            return false;
        }
        long prevCkpt = manifest.checkpointLsn();
        String oldWalName = manifest.activeWalFile();
        String segName = String.format("seg-%06d.seg", nextSegNum);
        String newWalName = String.format("wal-%06d.log", nextWalNum);
        SealedSegment newSeg = null;
        WalWriter newWal = null;
        FlatIndex newActive = null;
        try {
            wal.sync();
            long minLsn = prevCkpt + 1L;
            long maxLsn = wal.flushedLsn();
            List<SealedSegment.Tombstone> tombs = new ArrayList<>(pendingDeletes.size());
            for (Map.Entry<Long, Long> e : pendingDeletes.entrySet()) {
                tombs.add(new SealedSegment.Tombstone(e.getKey(), e.getValue()));
            }
            Path segPath = dir.resolve(segName);
            SealedSegment.WriteResult written = SealedSegment.write(
                segPath, dimension, minLsn, maxLsn, entries,
                sink -> activeIndex.forEach((vec, id) -> sink.accept(id, vec)),
                tombs
            );
            newSeg = SealedSegment.openAndVerify(segPath, dimension, written.fileSize(), written.crc32());
            List<SegmentEntry> nextSegs = new ArrayList<>(manifest.segments());
            nextSegs.add(new SegmentEntry(segName, written.fileSize(), written.crc32()));
            StorageManifest nextMf = new StorageManifest(
                manifest.generation() + 1L, maxLsn, nextSegs, newWalName, maxLsn + 1L
            );
            nextMf.writeAtomic(dir);
            newWal = WalWriter.openV2(dir.resolve(newWalName), maxLsn + 1L, syncOnAppend);
            WalWriter.fsyncDir(dir);
            wal.close();
            Files.deleteIfExists(dir.resolve(oldWalName));
            WalWriter.fsyncDir(dir);
            newActive = new FlatIndex(dimension, distanceFunction);
            swapSealedState(newSeg, newWal, newActive, nextMf);
            return true;
        } catch (IOException | RuntimeException | Error t) {
            closeNewHandlesOnSealFail(newSeg, newWal, newActive, t);
            failStop(t);
            throw t;
        }
    }

    private void swapSealedState(SealedSegment newSeg, WalWriter newWal, FlatIndex newActive, StorageManifest nextMf) {
        int newIdx = sealedSegments.size();
        int entries = newSeg.entryCount();
        sealedSegments.add(newSeg);
        deadSlots.add(null);
        segLiveCounts.add(entries);
        sealedLiveTotal += entries;
        for (int slot = 0; slot < entries; slot++) {
            liveSegMap.put(newSeg.pointIdAt(slot), pack(newIdx, slot));
        }
        activeOverwroteSealed.clear();
        pendingDeletes.clear();
        activeIndex.close();
        activeIndex = newActive;
        wal = newWal;
        manifest = nextMf;
        nextSegNum++;
        nextWalNum++;
        opsSinceSeal = 0;
    }

    private void closeNewHandlesOnSealFail(SealedSegment newSeg, WalWriter newWal, FlatIndex newActive, Throwable cause) {
        if (newActive != null && newActive != activeIndex) {
            try {
                newActive.close();
            } catch (Throwable err) {
                cause.addSuppressed(err);
            }
        }
        if (newWal != null && newWal != wal) {
            try {
                newWal.close();
            } catch (Throwable err) {
                cause.addSuppressed(err);
            }
        }
        if (newSeg != null && !sealedSegments.contains(newSeg)) {
            try {
                newSeg.close();
            } catch (Throwable err) {
                cause.addSuppressed(err);
            }
        }
    }

    @Override
    public List<SearchResult> search(float[] query, int topK) {
        ensureUsable();
        validateVector(query, "Query vector");
        if (topK <= 0) {
            throw new IllegalArgumentException("topK must be positive: " + topK);
        }
        long totalLive = size();
        if (totalLive == 0L) {
            return new ArrayList<>();
        }
        int k = (int) Math.min(topK, totalLive);
        PriorityQueue<SearchResult> heap = new PriorityQueue<>(k, Collections.reverseOrder());
        for (SearchResult activeRes : activeIndex.search(query, k)) {
            heap.add(activeRes);
        }
        queryScratch.copyFromFloatArray(query, 0L);
        MemorySegment qSeg = queryScratch.rawSegment();
        for (int s = 0; s < sealedSegments.size(); s++) {
            int live = segLiveCounts.get(s);
            if (live == 0) {
                continue;
            }
            SealedSegment seg = sealedSegments.get(s);
            int entries = seg.entryCount();
            MemorySegment vecs = seg.mappedVectors();
            if (live == entries) {
                for (int slot = 0; slot < entries; slot++) {
                    offerCandidate(heap, k, seg, slot, VectorDistance.compute(distanceFunction, qSeg, 0L, vecs, seg.vectorOffsetBytes(slot), dimension));
                }
            } else {
                BitSet dead = deadSlots.get(s);
                for (int slot = 0; slot < entries; slot++) {
                    if (dead.get(slot)) {
                        continue;
                    }
                    offerCandidate(heap, k, seg, slot, VectorDistance.compute(distanceFunction, qSeg, 0L, vecs, seg.vectorOffsetBytes(slot), dimension));
                }
            }
        }
        List<SearchResult> results = new ArrayList<>(heap);
        Collections.sort(results);
        return results;
    }

    private static void offerCandidate(PriorityQueue<SearchResult> heap, int k, SealedSegment seg, int slot, float dist) {
        if (heap.size() < k) {
            heap.add(new SearchResult(seg.pointIdAt(slot), dist));
            return;
        }
        SearchResult worst = heap.peek();
        long id = 0L;
        int cmp = Float.compare(dist, worst.score());
        if (cmp < 0 || (cmp == 0 && (id = seg.pointIdAt(slot)) < worst.pointId())) {
            long winnerId = cmp == 0 ? id : seg.pointIdAt(slot);
            heap.poll();
            heap.add(new SearchResult(winnerId, dist));
        }
    }

    private void maybeAutoSeal() throws IOException {
        if (autoSealOps > 0 && opsSinceSeal >= autoSealOps) {
            opsSinceSeal = 0;
            seal();
        }
    }

    private void ensureUsable() {
        if (failed) {
            throw new IllegalStateException("SegmentedDurableIndex is in failed state");
        }
        if (closed) {
            throw new IllegalStateException("SegmentedDurableIndex is closed");
        }
    }

    private void validateVector(float[] vector, String label) {
        if (vector == null) {
            throw new IllegalArgumentException(label + " must not be null");
        }
        if (vector.length != dimension) {
            throw new IllegalArgumentException(label + " dimension mismatch: expected " + dimension + ", got " + vector.length);
        }
        for (float v : vector) {
            if (!Float.isFinite(v)) {
                throw new IllegalArgumentException(label + " elements must be finite: " + v);
            }
        }
    }

    private void failStop(Throwable cause) {
        failed = true;
        try {
            close();
        } catch (Throwable closeErr) {
            cause.addSuppressed(closeErr);
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        Throwable firstErr = closeQuietly(wal, null);
        firstErr = closeQuietly(activeIndex, firstErr);
        firstErr = closeQuietly(queryScratch, firstErr);
        for (SealedSegment seg : sealedSegments) {
            firstErr = closeQuietly(seg, firstErr);
        }
        if (firstErr instanceof IOException ioe) {
            throw new UncheckedIOException(ioe);
        }
        if (firstErr instanceof RuntimeException re) {
            throw re;
        }
        if (firstErr instanceof Error err) {
            throw err;
        }
    }

    private static Throwable closeQuietly(AutoCloseable resource, Throwable primary) {
        if (resource == null) {
            return primary;
        }
        try {
            resource.close();
        } catch (Throwable err) {
            if (primary == null) {
                return err;
            }
            primary.addSuppressed(err);
        }
        return primary;
    }
}
