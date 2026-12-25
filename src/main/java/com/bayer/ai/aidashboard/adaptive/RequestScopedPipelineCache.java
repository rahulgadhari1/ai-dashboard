package com.bayer.ai.aidashboard.adaptive;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

@Component
public class RequestScopedPipelineCache {

    private static final long DEFAULT_TTL_SECONDS = 300L;

    private record Entry<V>(V value, long expiresAtEpochSec) {
        boolean isExpired(long now) {
            return now >= expiresAtEpochSec;
        }
    }

    private final Map<String, Entry<Object>> cache = new ConcurrentHashMap<>();

    public <T> T getOrCompute(
            String namespace,
            String connectionId,
            String schemaFingerprint,
            String question,
            Supplier<T> loader
    ) {
        return getOrCompute(namespace, connectionId, schemaFingerprint, question, DEFAULT_TTL_SECONDS, loader);
    }

    @SuppressWarnings("unchecked")
    public <T> T getOrCompute(
            String namespace,
            String connectionId,
            String schemaFingerprint,
            String question,
            long ttlSeconds,
            Supplier<T> loader
    ) {
        long now = Instant.now().getEpochSecond();
        String key = buildKey(namespace, connectionId, schemaFingerprint, question);

        Entry<Object> existing = cache.get(key);
        if (existing != null && !existing.isExpired(now)) {
            return (T) existing.value();
        }

        T computed = loader.get();
        cache.put(key, new Entry<>(computed, now + Math.max(1L, ttlSeconds)));
        return computed;
    }

    public void invalidateScope(String connectionId, String schemaFingerprint) {
        String prefix = safe(connectionId) + "|" + safe(schemaFingerprint) + "|";
        cache.keySet().removeIf(k -> k.endsWith(prefix) || k.contains("|" + prefix));
    }

    public String normalizeQuestion(String question) {
        if (question == null) {
            return "";
        }
        return question.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    private String buildKey(String namespace, String connectionId, String schemaFingerprint, String question) {
        String raw = safe(namespace) + "|" + safe(connectionId) + "|" + safe(schemaFingerprint) + "|" + normalizeQuestion(question);
        return sha256(raw);
    }

    private String safe(String v) {
        return v == null ? "" : v.trim().toLowerCase(Locale.ROOT);
    }

    private String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}