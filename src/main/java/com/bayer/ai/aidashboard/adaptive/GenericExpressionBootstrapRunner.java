package com.bayer.ai.aidashboard.adaptive;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Event-driven bootstrap with policy gating and TTL memoization for rejected/composite terms. */
@Component
@Slf4j
public class GenericExpressionBootstrapRunner {

    private static final long REJECTION_TTL_SEC = 600L;

    private static final Set<String> NON_AST_POLICY_TOKENS = Set.of(
            "score", "scorecard", "index", "deficit", "velocity", "expiry", "aging", "window"
    );

    private final GenericExpressionBootstrapService bootstrap;
    private final Map<String, Long> rejectedCacheExpiresAt = new ConcurrentHashMap<>();

    @Value("${dashboard.semantic.expression-bootstrap.enabled:false}")
    private boolean enabled;

    @Value("${dashboard.semantic.expression-bootstrap.skip-composite-terms:true}")
    private boolean skipCompositeTerms;

    public GenericExpressionBootstrapRunner(GenericExpressionBootstrapService bootstrap) {
        this.bootstrap = bootstrap;
    }

    public record MissingExpressions(String connectionId, String fingerprint, List<String> terms) {
        public MissingExpressions {
            terms = List.copyOf(terms);
        }
    }

    @EventListener
    public void onMissing(MissingExpressions event) {
        if (!enabled || event.terms().isEmpty()) {
            return;
        }
        long now = Instant.now().getEpochSecond();
        List<String> eligible = event.terms().stream()
                .filter(term -> !skipCompositeTerms || isAstBootstrapEligible(term))
                .filter(term -> !isRecentlyRejected(event.connectionId(), event.fingerprint(), term, now))
                .toList();

        if (eligible.isEmpty()) {
            log.info("Skipping expression bootstrap for non-AST/composite or cached-rejected terms: connection={}, terms={}",
                    event.connectionId(), event.terms());
            return;
        }

        var result = bootstrap.propose(event.connectionId(), event.fingerprint(), eligible);
        if (result.inserted() == 0 && !result.rejected().isEmpty()) {
            for (String rejectedTerm : result.rejected().keySet()) {
                rejectedCacheExpiresAt.put(cacheKey(event.connectionId(), event.fingerprint(), rejectedTerm), now + REJECTION_TTL_SEC);
            }
            log.warn("No expression candidates inserted. Rejections={}", result.rejected());
        }
        log.info("Expression bootstrap: connection={}, inserted={}, existing={}, rejected={}",
                event.connectionId(), result.inserted(), result.existing(), result.rejected().keySet());
    }

    private boolean isAstBootstrapEligible(String term) {
        if (term == null || term.isBlank()) {
            return false;
        }
        String lower = term.toLowerCase(Locale.ROOT);
        for (String token : NON_AST_POLICY_TOKENS) {
            if (lower.contains(token)) {
                return false;
            }
        }
        return true;
    }

    private boolean isRecentlyRejected(String connectionId, String fingerprint, String term, long nowSec) {
        Long expiresAt = rejectedCacheExpiresAt.get(cacheKey(connectionId, fingerprint, term));
        if (expiresAt == null) {
            return false;
        }
        if (nowSec >= expiresAt) {
            rejectedCacheExpiresAt.remove(cacheKey(connectionId, fingerprint, term));
            return false;
        }
        return true;
    }

    private String cacheKey(String connectionId, String fingerprint, String term) {
        return safe(connectionId) + "|" + safe(fingerprint) + "|" + safe(term);
    }

    private String safe(String v) {
        return v == null ? "" : v.trim().toLowerCase(Locale.ROOT);
    }
}