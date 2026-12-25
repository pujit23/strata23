package tech.pujit.strata.demo;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Minimal little-endian {@code .fvecs} prefix reader for the Stage 5 demo server. */
public final class FvecsLoader {

    private FvecsLoader() {
    }

    public static float[][] loadPrefix(Path path, int requiredDim, int count) throws IOException {
        if (path == null || !Files.isRegularFile(path)) {
            throw new IOException("Missing vector file: " + path);
        }
        if (count <= 0) {
            throw new IllegalArgumentException("Vector count must be positive: " + count);
        }
        float[][] out = new float[count][];
        ByteBuffer dimBuf = ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer vecBuf = null;
        int expectedDim = requiredDim;
        try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ)) {
            for (int i = 0; i < count; i++) {
                dimBuf.clear();
                if (!readExact(ch, dimBuf)) {
                    throw new IOException("File shorter than " + count + " vectors (got " + i + "): " + path);
                }
                int dim = dimBuf.flip().getInt();
                if (expectedDim <= 0) {
                    expectedDim = dim;
                }
                if (dim <= 0 || dim != expectedDim) {
                    throw new IOException("Unexpected dimension " + dim + " in " + path);
                }
                if (vecBuf == null) {
                    vecBuf = ByteBuffer.allocate(dim * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
                }
                vecBuf.clear();
                if (!readExact(ch, vecBuf)) {
                    throw new IOException("Truncated vector record " + i + " in " + path);
                }
                vecBuf.flip();
                float[] row = new float[dim];
                vecBuf.asFloatBuffer().get(row);
                out[i] = row;
            }
        }
        return out;
    }

    private static boolean readExact(FileChannel ch, ByteBuffer dst) throws IOException {
        while (dst.hasRemaining()) {
            int n = ch.read(dst);
            if (n < 0) {
                if (dst.position() == 0) {
                    return false;
                }
                throw new IOException("Unexpected EOF mid-record");
            }
        }
        return true;
    }
}
