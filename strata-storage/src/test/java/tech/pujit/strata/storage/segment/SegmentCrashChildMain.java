package tech.pujit.strata.storage.segment;

import tech.pujit.strata.core.distance.DistanceFunction;

import java.nio.file.Path;
import java.util.Random;

/**
 * Child JVM entrypoint for {@link SegmentCrashTest} (S6 process-kill across auto-seals and S7 lock check).
 */
public final class SegmentCrashChildMain {

    private SegmentCrashChildMain() {
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        int dim = Integer.parseInt(args[1]);
        int autoSealOps = Integer.parseInt(args[2]);
        long sleepMs = Long.parseLong(args[3]);
        int maxOps = Integer.parseInt(args[4]);

        Random rng = new Random(90210L);
        try (SegmentedDurableIndex idx = SegmentedDurableIndex.open(dir, dim, DistanceFunction.EUCLIDEAN, false, autoSealOps)) {
            System.out.println("READY");
            System.out.flush();
            for (int step = 1; step <= maxOps; step++) {
                long pointId = step % 19;
                if (step % 5 != 0) {
                    idx.add(pointId, deterministicVector(dim, rng));
                } else {
                    idx.delete(pointId);
                }
                // Print ACK strictly after mutation (+ any auto-seal) finishes
                System.out.println("ACK:" + step);
                System.out.flush();
                if (sleepMs > 0L) {
                    Thread.sleep(sleepMs);
                }
            }
        }
    }

    static float[] deterministicVector(int dim, Random rng) {
        float[] vec = new float[dim];
        for (int i = 0; i < dim; i++) {
            vec[i] = rng.nextFloat() * 10.0f - 5.0f;
        }
        return vec;
    }
}
