package tech.pujit.strata.demo;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tech.pujit.strata.core.distance.DistanceFunction;
import tech.pujit.strata.demo.DurabilityLabService.LabPhase;
import tech.pujit.strata.demo.DurabilityLabService.LabState;
import tech.pujit.strata.storage.segment.SegmentedDurableIndex;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DemoLabStressTest {

    @Test
    @DisplayName("DurabilityLabService kill-and-recover passes 10 consecutive runs verifying ACK counts, recovered IDs/deletes, torn cut bytes, and temp cleanup")
    void killAndRecoverRepeatedlyMatchesOracleAndCleansTemp() throws Exception {
        int dim = 16;
        float[][] pool = new float[200][dim];
        Random rng = new Random(77L);
        for (int i = 0; i < pool.length; i++) {
            for (int d = 0; d < dim; d++) {
                pool[i][d] = rng.nextFloat() * 10f;
            }
        }

        Path createdDir;
        try (DurabilityLabService lab = new DurabilityLabService()) {
            LabState s = lab.start(dim);
            createdDir = Path.of(System.getProperty("java.io.tmpdir"), s.tempDirName());
            assertThat(Files.isDirectory(createdDir)).isTrue();

            s = lab.addVectors(pool, 15);
            assertThat(s.size()).isEqualTo(15);
            s = lab.deleteVectors(3);
            assertThat(s.size()).isEqualTo(12);
            s = lab.sealNow();
            assertThat(s.segmentCount()).isEqualTo(1);
            assertThat(s.manifestGeneration()).isGreaterThanOrEqualTo(1L);

            LabState torn = lab.simulateTornWrite(12);
            assertThat(torn.badge()).isEqualTo("SIMULATED");
            assertThat(torn.tornTailBytesCut()).isEqualTo(12L);

            for (int run = 1; run <= 10; run++) {
                int target = 4 + (run % 7);
                int autoSeal = (run % 2 == 0) ? 4 : 0;
                LabState k = lab.killAndRecover(target, autoSeal);
                assertThat(k.phase()).isEqualTo(LabPhase.READY);
                assertThat(k.lastAcked()).isGreaterThanOrEqualTo(target);
                assertThat(k.lastRecoveredOps()).isBetween(k.lastAcked(), k.lastAcked() + 1);
            }

            LabState resetState = lab.reset();
            assertThat(resetState.phase()).isEqualTo(LabPhase.IDLE);
            assertThat(Files.exists(createdDir)).isFalse();
        }
    }

    @Test
    @DisplayName("Vector content verification fails loudly if an expected vector disagrees with recovered segment contents")
    void verifyRecoveredStateDetectsWrongVectorContents() throws Exception {
        Path dir = Files.createTempDirectory("strata-vec-check-");
        try (SegmentedDurableIndex seg = SegmentedDurableIndex.open(dir, 4, DistanceFunction.EUCLIDEAN, true, 0)) {
            float[] v1 = {1f, 0f, 0f, 0f};
            float[] v2 = {0f, 2f, 0f, 0f};
            seg.add(10L, v1);
            seg.add(20L, v2);

            Map<Long, float[]> right = new LinkedHashMap<>();
            right.put(10L, v1);
            right.put(20L, v2);
            DurabilityLabService.verifyRecoveredState(seg, right);

            Map<Long, float[]> wrong = new LinkedHashMap<>();
            wrong.put(10L, v1);
            wrong.put(20L, new float[]{0f, 99f, 0f, 0f});
            assertThatThrownBy(() -> DurabilityLabService.verifyRecoveredState(seg, wrong))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Vector content mismatch");
        } finally {
            try (var walk = Files.walk(dir)) {
                for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }
}
