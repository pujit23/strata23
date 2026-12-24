package tech.pujit.strata.storage.wal;

import tech.pujit.strata.core.index.flat.FlatIndex;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Replays binary WAL records into a {@link FlatIndex} and truncates
 * any torn tail before returning recovery state.
 */
public final class WalRecovery {

    public record RecoveryResult(long validEndOffset, long lastLsn, int recordsReplayed, boolean truncatedTail) {
    }

    private WalRecovery() {
    }

    public static RecoveryResult recover(Path walPath, FlatIndex target) throws IOException {
        if (walPath == null || target == null) {
            throw new IllegalArgumentException("WAL path and target index must not be null");
        }
        try (FileChannel ch = FileChannel.open(walPath, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            FileLock lock = WalWriter.acquireLock(ch);
            try {
                return recoverChannel(ch, target);
            } finally {
                if (lock.isValid()) {
                    lock.release();
                }
            }
        }
    }

    static RecoveryResult recoverChannel(FileChannel ch, FlatIndex target) throws IOException {
        return recoverChannel(ch, target, 0L, 1L);
    }

    /** Validates all records in {@code ch}, applying only those with {@code lsn >= minReplayLsn}. */
    public static RecoveryResult recoverChannel(
        FileChannel ch, FlatIndex target, long expectedFirstLsn, long minReplayLsn
    ) throws IOException {
        if (ch == null || target == null || expectedFirstLsn < 0L || minReplayLsn < 1L) {
            throw new IllegalArgumentException("Invalid recoverChannel argument");
        }
        int[] replayed = {0};
        WalReader.ScanResult scan = WalReader.scanChannel(ch, target.dimension(), expectedFirstLsn, entry -> {
            if (entry.lsn() >= minReplayLsn) {
                applyEntry(entry, target);
                replayed[0]++;
            }
        });
        if (scan.truncatedTail()) {
            ch.truncate(scan.validEndOffset());
            ch.force(true);
        }
        return new RecoveryResult(scan.validEndOffset(), scan.lastLsn(), replayed[0], scan.truncatedTail());
    }

    private static void applyEntry(WalReader.Entry entry, FlatIndex target) {
        if (entry.type() == WalRecordType.UPSERT) {
            target.add(entry.pointId(), entry.vector());
        } else {
            target.delete(entry.pointId());
        }
    }
}
