package tech.pujit.strata.core.eval;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tech.pujit.strata.core.index.SearchResult;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecallMetricsTest {

    @Test
    @DisplayName("Perfect overlap returns 1.0")
    void testPerfectRecall() {
        List<SearchResult> expected = List.of(
            new SearchResult(1L, 0.1f),
            new SearchResult(2L, 0.2f),
            new SearchResult(3L, 0.3f)
        );
        List<SearchResult> actual = List.of(
            new SearchResult(3L, 0.3f),
            new SearchResult(1L, 0.1f),
            new SearchResult(2L, 0.2f)
        );
        assertThat(RecallMetrics.recallAtK(expected, actual, 3)).isEqualTo(1.0);
    }

    @Test
    @DisplayName("Disjoint results return 0.0")
    void testZeroRecall() {
        List<SearchResult> expected = List.of(new SearchResult(1L, 0.1f), new SearchResult(2L, 0.2f));
        List<SearchResult> actual = List.of(new SearchResult(3L, 0.1f), new SearchResult(4L, 0.2f));
        assertThat(RecallMetrics.recallAtK(expected, actual, 2)).isEqualTo(0.0);
    }

    @Test
    @DisplayName("Partial overlap returns exact fraction of expected top-k")
    void testPartialRecall() {
        List<SearchResult> expected = List.of(
            new SearchResult(1L, 0.1f),
            new SearchResult(2L, 0.2f),
            new SearchResult(3L, 0.3f),
            new SearchResult(4L, 0.4f)
        );
        List<SearchResult> actual = List.of(
            new SearchResult(2L, 0.2f),
            new SearchResult(9L, 0.3f),
            new SearchResult(4L, 0.4f),
            new SearchResult(10L, 0.5f)
        );
        assertThat(RecallMetrics.recallAtK(expected, actual, 4)).isEqualTo(0.5);
    }

    @Test
    @DisplayName("k larger than either list clamps to available elements")
    void testKLargerThanLists() {
        List<SearchResult> expected = List.of(new SearchResult(1L, 0.1f), new SearchResult(2L, 0.2f));
        List<SearchResult> actual = List.of(new SearchResult(2L, 0.2f));
        assertThat(RecallMetrics.recallAtK(expected, actual, 10)).isEqualTo(0.5);
    }

    @Test
    @DisplayName("Empty expected or empty actual returns 0.0")
    void testEmptyLists() {
        List<SearchResult> nonEmpty = List.of(new SearchResult(1L, 0.1f));
        assertThat(RecallMetrics.recallAtK(Collections.emptyList(), Collections.emptyList(), 5)).isEqualTo(0.0);
        assertThat(RecallMetrics.recallAtK(Collections.emptyList(), nonEmpty, 5)).isEqualTo(0.0);
        assertThat(RecallMetrics.recallAtK(nonEmpty, Collections.emptyList(), 5)).isEqualTo(0.0);
    }

    @Test
    @DisplayName("Duplicate IDs in actual do not inflate recall above 1.0")
    void testDuplicateIdsInActual() {
        List<SearchResult> expected = List.of(new SearchResult(1L, 0.1f), new SearchResult(2L, 0.2f));
        List<SearchResult> actual = List.of(new SearchResult(1L, 0.1f), new SearchResult(1L, 0.1f));
        assertThat(RecallMetrics.recallAtK(expected, actual, 2)).isEqualTo(0.5);
    }

    @Test
    @DisplayName("Invalid k or null lists throw IllegalArgumentException")
    void testInvalidInputs() {
        List<SearchResult> list = List.of(new SearchResult(1L, 0.1f));
        assertThatThrownBy(() -> RecallMetrics.recallAtK(list, list, 0))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RecallMetrics.recallAtK(list, list, -3))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RecallMetrics.recallAtK(null, list, 1))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RecallMetrics.recallAtK(list, null, 1))
            .isInstanceOf(IllegalArgumentException.class);
    }
}

