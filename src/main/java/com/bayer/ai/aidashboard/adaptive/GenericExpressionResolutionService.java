package com.bayer.ai.aidashboard.adaptive;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
@Slf4j
public class GenericExpressionResolutionService {

    private final GenericExpressionDefinitionRepository repository;

    public record Resolution(Map<String, AnalyticalExpression> resolved, List<String> unresolved) {
        public Resolution {
            resolved = Map.copyOf(resolved);
            unresolved = List.copyOf(unresolved);
        }

        public void requireComplete() {
            if (!unresolved.isEmpty()) {
                throw new IllegalArgumentException("Unresolved expressions: " + unresolved);
            }
        }
    }

    public Resolution resolve(
            String connectionId,
            String fingerprint,
            Collection<String> required,
            Collection<ResolvedAnalyticalRequest.Binding> bindings
    ) {
        return resolve(connectionId, fingerprint, required, bindings, bindings);
    }

    public Resolution resolve(
            String connectionId,
            String fingerprint,
            Collection<String> required,
            Collection<ResolvedAnalyticalRequest.Binding> activeBindings,
            Collection<ResolvedAnalyticalRequest.Binding> catalogBindings
    ) {
        Map<String, GenericExpressionDefinitionRepository.Definition> rawApproved =
                repository.approvedUnique(connectionId, fingerprint);

        Map<String, GenericExpressionDefinitionRepository.Definition> approved = new LinkedHashMap<>();
        Map<String, GenericExpressionDefinitionRepository.Definition> approvedByCanonical = new LinkedHashMap<>();
        if (rawApproved != null) {
            for (var entry : rawApproved.entrySet()) {
                String normKey = normalize(entry.getKey());
                if (!normKey.isBlank()) {
                    approved.putIfAbsent(normKey, entry.getValue());
                    String canonical = canonicalTerm(normKey);
                    if (!canonical.isBlank()) {
                        approvedByCanonical.putIfAbsent(canonical, entry.getValue());
                    }
                }
            }
        }

        Set<String> allowedOperandTerms = new HashSet<>();
        Map<String, Set<String>> termsByPhysicalColumn = new LinkedHashMap<>();
        collectBindings(catalogBindings, allowedOperandTerms, termsByPhysicalColumn);
        collectBindings(activeBindings, allowedOperandTerms, termsByPhysicalColumn);

        Map<String, AnalyticalExpression> found = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();

        if (required != null) {
            for (String term : required) {
                String key = normalize(term);
                if (key.isBlank()) {
                    continue;
                }
                var definition = approved.get(key);
                if (definition == null) {
                    definition = approvedByCanonical.get(canonicalTerm(key));
                }
                if (definition == null) {
                    missing.add(term + " (no approved expression)");
                    continue;
                }
                Set<String> effectiveOperands = expandOperandsWithPhysicalEquivalents(
                        definition.expression(), allowedOperandTerms, termsByPhysicalColumn
                );
                try {
                    definition.expression().requireApprovedBindings(effectiveOperands);
                    found.put(term, definition.expression());
                } catch (IllegalArgumentException ex) {
                    missing.add(term + " (" + ex.getMessage() + ")");
                }
            }
        }

        if (!missing.isEmpty()) {
            log.debug("Expression resolution had unresolved terms for connection={}, fingerprint={}: {}",
                    connectionId, fingerprint, missing);
        }
        return new Resolution(found, missing);
    }

    private void collectBindings(
            Collection<ResolvedAnalyticalRequest.Binding> bindings,
            Set<String> allowedOperandTerms,
            Map<String, Set<String>> termsByPhysicalColumn
    ) {
        if (bindings == null) {
            return;
        }
        for (var binding : bindings) {
            if (binding == null) {
                continue;
            }
            String normTerm = normalize(binding.businessTerm());
            if (!normTerm.isBlank()) {
                allowedOperandTerms.add(normTerm);
                allowedOperandTerms.add(canonicalTerm(normTerm));
                String colKey = physicalKey(binding);
                if (!colKey.isBlank()) {
                    termsByPhysicalColumn.computeIfAbsent(colKey, k -> new HashSet<>()).add(normTerm);
                }
            }
        }
    }

    private Set<String> expandOperandsWithPhysicalEquivalents(
            AnalyticalExpression expr,
            Set<String> allowedOperandTerms,
            Map<String, Set<String>> termsByPhysicalColumn
    ) {
        Set<String> expanded = new HashSet<>(allowedOperandTerms);
        if (expr == null) {
            return expanded;
        }
        Set<String> referencedTerms = new LinkedHashSet<>();
        collectReferencedTerms(expr, referencedTerms);

        for (String refTerm : referencedTerms) {
            String normRef = normalize(refTerm);
            if (normRef.isBlank() || expanded.contains(normRef)) {
                continue;
            }
            String canonRef = canonicalTerm(normRef);
            if (expanded.contains(canonRef)) {
                expanded.add(normRef);
                continue;
            }
            for (String colKey : termsByPhysicalColumn.keySet()) {
                String colName = colKey.contains(".") ? colKey.substring(colKey.lastIndexOf('.') + 1) : colKey;
                if (!colName.isBlank()
                        && (normalize(colName).equals(normRef) || canonicalTerm(colName).equals(canonRef))) {
                    expanded.add(normRef);
                    break;
                }
            }
        }
        return expanded;
    }

    private void collectReferencedTerms(AnalyticalExpression expr, Set<String> out) {
        if (expr == null) {
            return;
        }
        if (expr.operator() == AnalyticalExpression.Operator.REFERENCE
                && expr.bindingTerm() != null
                && !expr.bindingTerm().isBlank()) {
            out.add(expr.bindingTerm());
        }
        if (expr.predicateTerm() != null && !expr.predicateTerm().isBlank()) {
            out.add(expr.predicateTerm());
        }
        if (expr.operands() != null) {
            for (AnalyticalExpression operand : expr.operands()) {
                collectReferencedTerms(operand, out);
            }
        }
    }

    private String physicalKey(ResolvedAnalyticalRequest.Binding binding) {
        if (binding.table() == null || binding.column() == null) {
            return "";
        }
        String schema = binding.schema() == null ? "" : binding.schema().strip().toLowerCase(Locale.ROOT);
        String table = binding.table().strip().toLowerCase(Locale.ROOT);
        String col = binding.column().strip().toLowerCase(Locale.ROOT);
        return (schema.isBlank() ? "" : schema + ".") + table + "." + col;
    }

    private String normalize(String term) {
        return term == null ? "" : term.strip().toLowerCase(Locale.ROOT);
    }

    private String canonicalTerm(String term) {
        String norm = normalize(term).replaceAll("[^a-z0-9]+", " ").trim();
        if (norm.isEmpty()) {
            return "";
        }
        String[] parts = norm.split("\\s+");
        List<String> out = new ArrayList<>(parts.length);
        for (String p : parts) {
            if (p.endsWith("ies") && p.length() > 4) {
                out.add(p.substring(0, p.length() - 3) + "y");
            } else if (p.endsWith("s") && !p.endsWith("ss") && p.length() > 3) {
                out.add(p.substring(0, p.length() - 1));
            } else {
                out.add(p);
            }
        }
        return String.join("_", out);
    }
}