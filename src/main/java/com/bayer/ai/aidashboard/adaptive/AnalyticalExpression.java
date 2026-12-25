package com.bayer.ai.aidashboard.adaptive;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/** Generic analytical expression tree. Semantic approval and schema binding are separate gates. */
public record AnalyticalExpression(String term, Operator operator, List<AnalyticalExpression> operands,
                                   String bindingTerm, String literal, String predicateTerm) {
    public enum Operator { REFERENCE, LITERAL, SUM, COUNT, COUNT_DISTINCT, AVG, MIN, MAX,
        ADD, SUBTRACT, MULTIPLY, DIVIDE, CONDITIONAL_SUM, FILTER, WINDOW_AGGREGATE }
    public AnalyticalExpression {
        Objects.requireNonNull(term, "term");
        Objects.requireNonNull(operator, "operator");
        operands = List.copyOf(Objects.requireNonNull(operands, "operands"));
        if (term.isBlank()) throw new IllegalArgumentException("Expression term is blank");
        if (operator == Operator.REFERENCE && (bindingTerm == null || bindingTerm.isBlank()))
            throw new IllegalArgumentException("Reference requires a semantic binding");
        if (operator == Operator.LITERAL && (literal == null || literal.isBlank()))
            throw new IllegalArgumentException("Literal requires a value");
        if (operator == Operator.DIVIDE && operands.size() != 2)
            throw new IllegalArgumentException("Division requires exactly two operands");
        if (Set.of(Operator.SUBTRACT, Operator.MULTIPLY).contains(operator) && operands.size() != 2)
            throw new IllegalArgumentException("Binary operation requires two operands");
        if (Set.of(Operator.SUM, Operator.AVG, Operator.MIN, Operator.MAX, Operator.COUNT_DISTINCT,
                Operator.CONDITIONAL_SUM, Operator.WINDOW_AGGREGATE).contains(operator) && operands.isEmpty())
            throw new IllegalArgumentException("Aggregation requires an operand");
        if (Set.of(Operator.CONDITIONAL_SUM, Operator.FILTER).contains(operator)
                && (predicateTerm == null || predicateTerm.isBlank()))
            throw new IllegalArgumentException("Conditional expression requires an approved predicate");
    }
    public void requireApprovedBindings(Set<String> approvedTerms) {
        Objects.requireNonNull(approvedTerms, "approvedTerms");
        if (operator == Operator.REFERENCE && approvedTerms.stream().noneMatch(
                s -> s.equalsIgnoreCase(bindingTerm)))
            throw new IllegalArgumentException("Unapproved semantic binding: " + bindingTerm);
        if (predicateTerm != null && !predicateTerm.isBlank() && approvedTerms.stream().noneMatch(
                s -> s.equalsIgnoreCase(predicateTerm)))
            throw new IllegalArgumentException("Unapproved predicate: " + predicateTerm);
        for (AnalyticalExpression operand : operands) operand.requireApprovedBindings(approvedTerms);
    }
}
