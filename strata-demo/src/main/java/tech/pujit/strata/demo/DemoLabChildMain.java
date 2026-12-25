package tech.pujit.strata.demo;

import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.storage.segment.SegmentedDurableIndex;

import java.nio.file.Path;
import java.util.Random;

/** Child JVM worker for Stage 5 durability kill-and-recover demonstrations. */
public final class DemoLabChildMain {

    private DemoLabChildMain() {}

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        int dim = Integer.parseInt(args[1]);
        int autoSealOps = Integer.parseInt(args[2]);
        long baseId = Long.parseLong(args[3]);
        long seedBase = Long.parseLong(args[4]);
        int maxOps = Integer.parseInt(args[5]);

        try (SegmentedDurableIndex idx = SegmentedDurableIndex.open(
            dir, dim, DistanceFunction.EUCLIDEAN, true, autoSealOps
        )) {
            for (int seq = 1; seq <= maxOps; seq++) {
                long targetId;
                if (seq % 4 == 0) {
                    targetId = baseId + (seq - 2);
                    idx.delete(targetId);
                } else {
                    targetId = baseId + seq;
                    idx.add(targetId, deterministicVector(dim, seedBase + seq));
                }
                // Acknowledge only after durable write + force(true) has returned.
                System.out.println("ACK:" + seq + ":" + targetId);
                System.out.flush();
                Thread.sleep(25L);
            }
        }
    }

    static float[] deterministicVector(int dim, long seed) {
        Random rng = new Random(seed);
        float[] v = new float[dim];
        for (int i = 0; i < dim; i++) {
            v[i] = rng.nextFloat() * 100.0f;
        }
        return v;
    }
}
