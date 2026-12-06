package tech.pujit.strata.core.filter;

/**
 * Filter predicate evaluating payload attributes.
 */
@FunctionalInterface
public interface Predicate {
    boolean test(String payloadJson);
}
