package tech.pujit.strata.core.eval;

import tech.pujit.strata.core.index.SearchResult;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Evaluation metrics for comparing approximate nearest-neighbor results against an exact oracle.
 */
public final class RecallMetrics {

    private RecallMetrics() {
    }

    /**
     * Computes Recall@K: fraction of unique expected top-k IDs present in actual top-k results.
     */
    public static double recallAtK(List<SearchResult> expected, List<SearchResult> actual, int k) {
        if (expected == null || actual == null) {
            throw new IllegalArgumentException("Result lists must not be null");
        }
        if (k <= 0) {
            throw new IllegalArgumentException("k must be positive: " + k);
        }
        if (expected.isEmpty() || actual.isEmpty()) {
            return 0.0;
        }

        int expectedLimit = Math.min(k, expected.size());
        Set<Long> expectedIds = new HashSet<>(expectedLimit);
        for (int i = 0; i < expectedLimit; i++) {
            expectedIds.add(expected.get(i).pointId());
        }

        int actualLimit = Math.min(k, actual.size());
        Set<Long> actualIds = new HashSet<>(actualLimit);
        for (int i = 0; i < actualLimit; i++) {
            actualIds.add(actual.get(i).pointId());
        }

        int hits = 0;
        for (long id : expectedIds) {
            if (actualIds.contains(id)) {
                hits++;
            }
        }
        return (double) hits / expectedIds.size();
    }

    /**
     * Computes tie-aware Recall@K using a caller-supplied, metric-specific boundary tolerance.
     */
    public static double recallAtKTieAware(List<SearchResult> expected, List<SearchResult> actual, int k, double tolerance) {
        if (expected == null || actual == null || k <= 0 || !Double.isFinite(tolerance) || tolerance < 0.0) {
            throw new IllegalArgumentException("Invalid recallAtKTieAware arguments");
        }
        if (expected.isEmpty() || actual.isEmpty()) {
            return 0.0;
        }
        int expLimit = Math.min(k, expected.size()), actLimit = Math.min(k, actual.size());
        double kthScore = expected.get(expLimit - 1).score();
        Set<Long> expIds = new HashSet<>(expLimit);
        for (int i = 0; i < expLimit; i++) {
            expIds.add(expected.get(i).pointId());
        }
        Set<Long> matchedExp = new HashSet<>(expLimit), tiedAct = new HashSet<>(actLimit);
        for (int i = 0; i < actLimit; i++) {
            SearchResult r = actual.get(i);
            if (expIds.contains(r.pointId())) {
                matchedExp.add(r.pointId());
            } else if (Math.abs((double) r.score() - kthScore) <= tolerance) {
                tiedAct.add(r.pointId());
            }
        }
        int tieSlots = 0;
        for (int i = 0; i < expLimit; i++) {
            if (!matchedExp.contains(expected.get(i).pointId())
                    && Math.abs((double) expected.get(i).score() - kthScore) <= tolerance) {
                tieSlots++;
            }
        }
        return (double) Math.min(expIds.size(), matchedExp.size() + Math.min(tieSlots, tiedAct.size())) / expIds.size();
    }
}

