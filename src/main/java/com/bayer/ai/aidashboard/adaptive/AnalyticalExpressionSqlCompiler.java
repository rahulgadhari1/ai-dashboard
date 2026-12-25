package com.bayer.ai.aidashboard.adaptive;

import org.springframework.stereotype.Service;
import java.util.*;
import java.util.regex.Pattern;

/** Compiles only verified expression trees. Does not infer joins, grains, or predicates. */
@Service
public class AnalyticalExpressionSqlCompiler {
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    public String compile(AnalyticalExpression expression,
                          Map<String, ResolvedAnalyticalRequest.Binding> bindings,
                          Map<String, String> approvedPredicates) {
        Objects.requireNonNull(expression); Objects.requireNonNull(bindings);
        return compileNode(expression, bindings, approvedPredicates == null ? Map.of() : approvedPredicates, 0);
    }
    private String compileNode(AnalyticalExpression e, Map<String, ResolvedAnalyticalRequest.Binding> bindings,
                               Map<String, String> predicates, int depth) {
        if (depth > 32) throw new IllegalArgumentException("Expression nesting limit exceeded");
        List<String> args = e.operands().stream().map(child -> compileNode(child, bindings, predicates, depth + 1)).toList();
        return switch (e.operator()) {
            case REFERENCE -> {
                var binding = bindings.get(e.bindingTerm());
                if (binding == null) throw new IllegalArgumentException("Unbound reference: " + e.bindingTerm());
                yield quote(binding.table()) + "." + quote(binding.column());
            }
            case LITERAL -> {
                if (e.literal() == null || !e.literal().matches("-?(?:[0-9]+)(?:\\.[0-9]+)?"))
                    throw new IllegalArgumentException("Only numeric literals supported");
                yield e.literal();
            }
            case SUM -> fn("SUM", args, 1);
            case COUNT -> fn("COUNT", args, 1);
            case COUNT_DISTINCT -> "COUNT(DISTINCT " + one(args) + ")";
            case AVG -> fn("AVG", args, 1);
            case MIN -> fn("MIN", args, 1);
            case MAX -> fn("MAX", args, 1);
            case ADD -> join(args, "+");
            case SUBTRACT -> binary(args, "-");
            case MULTIPLY -> binary(args, "*");
            case DIVIDE -> {
                if (args.size() != 2) throw new IllegalArgumentException("DIVIDE needs two operands");
                yield "(" + args.get(0) + " / NULLIF(" + args.get(1) + ",0))";
            }
            case CONDITIONAL_SUM -> {
                throw new IllegalArgumentException("Conditional aggregation requires a validated predicate AST");
            }
            case FILTER, WINDOW_AGGREGATE -> throw new IllegalArgumentException(
                    "Operator requires verified time/filter contract: " + e.operator());
        };
    }
    private String quote(String identifier) {
        if (identifier == null || !IDENTIFIER.matcher(identifier).matches())
            throw new IllegalArgumentException("Invalid SQL identifier: " + identifier);
        return "\"" + identifier + "\"";
    }
    private String one(List<String> args) {
        if (args.size() != 1) throw new IllegalArgumentException("Exactly one operand required");
        return args.get(0);
    }
    private String fn(String name, List<String> args, int count) { return name + "(" + one(args) + ")"; }
    private String binary(List<String> args, String op) {
        if (args.size() != 2) throw new IllegalArgumentException("Binary operator needs two operands");
        return "(" + args.get(0) + " " + op + " " + args.get(1) + ")";
    }
    private String join(List<String> args, String op) {
        if (args.size() < 2) throw new IllegalArgumentException("ADD needs two or more operands");
        return "(" + String.join(" " + op + " ", args) + ")";
    }
}
