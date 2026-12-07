package tech.pujit.strata.core.memory;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Off-heap memory wrapper backed by a shared Java Foreign Function &amp; Memory (FFM)
 * {@link Arena} and 64-byte aligned {@link MemorySegment} for float storage.
 */
public class OffHeapMemorySegment implements AutoCloseable {

    private static final long ALIGNMENT_BYTES = 64L;

    private final Arena arena;
    private final MemorySegment segment;
    private final long byteSize;
    private boolean closed;

    public OffHeapMemorySegment(long byteSize) {
        if (byteSize <= 0) {
            throw new IllegalArgumentException("Byte size must be positive: " + byteSize);
        }
        this.byteSize = byteSize;
        Arena shared = Arena.ofShared();
        try {
            this.segment = shared.allocate(byteSize, ALIGNMENT_BYTES);
        } catch (Throwable t) {
            shared.close();
            throw t;
        }
        this.arena = shared;
    }

    public long byteSize() {
        return byteSize;
    }

    public MemorySegment rawSegment() {
        return segment;
    }

    public void setFloat(long offsetBytes, float value) {
        segment.set(ValueLayout.JAVA_FLOAT, offsetBytes, value);
    }

    public float getFloat(long offsetBytes) {
        return segment.get(ValueLayout.JAVA_FLOAT, offsetBytes);
    }

    public void copyFromFloatArray(float[] src, long offsetBytes) {
        MemorySegment.copy(src, 0, segment, ValueLayout.JAVA_FLOAT, offsetBytes, src.length);
    }

    public void copySliceTo(long srcOffsetBytes, OffHeapMemorySegment dst, long dstOffsetBytes, long byteCount) {
        MemorySegment.copy(segment, srcOffsetBytes, dst.segment, dstOffsetBytes, byteCount);
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            arena.close();
        }
    }
}
