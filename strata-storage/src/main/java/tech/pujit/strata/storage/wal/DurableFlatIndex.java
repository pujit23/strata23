package tech.pujit.strata.storage.wal;

import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.core.index.SearchResult;
import tech.pujit.strata.core.index.VectorIndex;
import tech.pujit.strata.core.index.flat.FlatIndex;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

/**
 * Single-owner durable wrapper over {@link FlatIndex} backed by {@link WalWriter}
 * and {@link WalRecovery}. Not thread-safe.
 */
public final class DurableFlatIndex implements VectorIndex {

    private final FlatIndex index;
    private final WalWriter wal;
    private boolean closed;
    private boolean failed;

    DurableFlatIndex(FlatIndex index, WalWriter wal) {
        if (index == null || wal == null) {
            throw new IllegalArgumentException("Index and WalWriter must not be null");
        }
        this.index = index;
        this.wal = wal;
    }

    public static DurableFlatIndex open(Path walPath, int dimension, DistanceFunction distanceFunction) throws IOException {
        return open(walPath, dimension, distanceFunction, true);
    }

    public static DurableFlatIndex open(Path walPath, int dimension, DistanceFunction distanceFunction, boolean syncOnAppend)
        throws IOException {
        if (walPath == null) {
            throw new IllegalArgumentException("WAL path must not be null");
        }
        if (dimension < 1 || dimension > WalWriter.MAX_DIM) {
            throw new IllegalArgumentException("Dimension out of range [1, " + WalWriter.MAX_DIM + "]: " + dimension);
        }
        FlatIndex index = new FlatIndex(dimension, distanceFunction);
        FileChannel ch = null;
        FileLock lock = null;
        try {
            ch = FileChannel.open(walPath, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
            lock = WalWriter.acquireLock(ch);
            WalRecovery.RecoveryResult rec = WalRecovery.recoverChannel(ch, index);
            WalWriter wal = WalWriter.attachRecovered(ch, lock, rec.lastLsn() + 1L, rec.validEndOffset(), syncOnAppend);
            return new DurableFlatIndex(index, wal);
        } catch (Throwable t) {
            closeOnOpenFailure(lock, ch, index, t);
            throw t;
        }
    }

    @Override
    public long size() {
        ensureUsable();
        return index.size();
    }

    @Override
    public int dimension() {
        ensureUsable();
        return index.dimension();
    }

    @Override
    public void add(long pointId, float[] vector) {
        ensureUsable();
        validateVector(vector, index.dimension());
        try {
            wal.appendUpsert(pointId, vector);
            index.add(pointId, vector);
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
            wal.appendDelete(pointId);
            return index.delete(pointId);
        } catch (IOException e) {
            failStop(e);
            throw new UncheckedIOException(e);
        } catch (RuntimeException | Error t) {
            failStop(t);
            throw t;
        }
    }

    @Override
    public List<SearchResult> search(float[] query, int topK) {
        ensureUsable();
        return index.search(query, topK);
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

    public long nextLsn() {
        ensureUsable();
        return wal.nextLsn();
    }

    public boolean isFailed() {
        return failed;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            wal.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            index.close();
        }
    }

    private void ensureUsable() {
        if (failed) {
            throw new IllegalStateException("DurableFlatIndex is in failed state");
        }
        if (closed) {
            throw new IllegalStateException("DurableFlatIndex is closed");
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

    private static void validateVector(float[] vector, int expectedDim) {
        if (vector == null) {
            throw new IllegalArgumentException("Vector must not be null");
        }
        if (vector.length != expectedDim) {
            throw new IllegalArgumentException("Vector dimension mismatch: expected " + expectedDim + ", got " + vector.length);
        }
        for (float v : vector) {
            if (!Float.isFinite(v)) {
                throw new IllegalArgumentException("Vector contains non-finite value: " + v);
            }
        }
    }

    private static void closeOnOpenFailure(FileLock lock, FileChannel ch, FlatIndex index, Throwable cause) {
        try {
            if (lock != null && lock.isValid()) {
                lock.release();
            }
        } catch (Throwable t) {
            cause.addSuppressed(t);
        }
        if (ch != null) {
            WalWriter.closeChannelQuietly(ch, cause);
        }
        try {
            index.close();
        } catch (Throwable t) {
            cause.addSuppressed(t);
        }
    }
}
