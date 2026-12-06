package tech.pujit.strata.core.filter;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class FilterEvaluatorTest {

    @Test
    @DisplayName("alwaysTrue predicate returns true for any payload")
    void testAlwaysTrue() {
        Predicate predicate = FilterEvaluator.alwaysTrue();
        assertThat(predicate.test(null)).isTrue();
        assertThat(predicate.test("{\"tag\":\"fast\"}")).isTrue();
    }

    @Test
    @DisplayName("containsSubstring predicate accurately matches JSON text")
    void testContainsSubstring() {
        Predicate predicate = FilterEvaluator.containsSubstring("vector");
        assertThat(predicate.test("{\"type\":\"vector_database\"}")).isTrue();
        assertThat(predicate.test("{\"type\":\"relational\"}")).isFalse();
        assertThat(predicate.test(null)).isFalse();
    }
}
