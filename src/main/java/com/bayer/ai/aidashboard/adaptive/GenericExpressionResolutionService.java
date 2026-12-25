package com.bayer.ai.aidashboard.adaptive;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.util.*;

@Service
@RequiredArgsConstructor
public class GenericExpressionResolutionService {
    private final GenericExpressionDefinitionRepository repository;
    public record Resolution(Map<String, AnalyticalExpression> resolved, List<String> unresolved) {
        public Resolution { resolved = Map.copyOf(resolved); unresolved = List.copyOf(unresolved); }
        public void requireComplete() {
            if (!unresolved.isEmpty()) throw new IllegalArgumentException("Unresolved expressions: " + unresolved);
        }
    }
    public Resolution resolve(String connectionId, String fingerprint, Collection<String> required,
                              Collection<ResolvedAnalyticalRequest.Binding> bindings) {
        Map<String, GenericExpressionDefinitionRepository.Definition> approved = repository.approvedUnique(connectionId, fingerprint);
        Set<String> bound = new HashSet<>();
        for (var binding : bindings) bound.add(normalize(binding.businessTerm()));
        Map<String, AnalyticalExpression> found = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        for (String term : required) {
            String key = normalize(term);
            var definition = approved.get(key);
            if (definition == null) { missing.add(term + " (no approved expression)"); continue; }
            try {
                definition.expression().requireApprovedBindings(bound);
                found.put(term, definition.expression());
            } catch (IllegalArgumentException ex) { missing.add(term + " (" + ex.getMessage() + ")"); }
        }
        return new Resolution(found, missing);
    }
    private String normalize(String term) { return term == null ? "" : term.strip().toLowerCase(Locale.ROOT); }
}
