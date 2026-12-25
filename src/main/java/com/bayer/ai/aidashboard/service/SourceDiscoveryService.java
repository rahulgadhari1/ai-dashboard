package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.entity.DataAssetEntity;
import com.bayer.ai.aidashboard.model.DiscoveryResult;
import com.bayer.ai.aidashboard.repository.DataAssetRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
public class SourceDiscoveryService {
    private static final long CACHE_TTL_SEC = 120L;

    private record CacheEntry(List<DiscoveryResult> results, long expiresAtSec) {}

    private final DataAssetRepository assetRepository;
    private final SchemaMetadataService schemaMetadataService;
    private final Map<String, CacheEntry> cache = new ConcurrentHashMap<>();

    private static final Set<String> STOP_WORDS = Set.of(
            "show", "give", "list", "what", "which", "with", "from", "the", "and", "for",
            "all", "each", "every", "per", "into", "over", "within", "total", "how",
            "many", "much", "compare", "rank", "highest", "lowest", "last", "past",
            "month", "monthly", "year", "yearly", "daily", "weekly", "trend", "trends",
            "across", "against", "where", "that", "have", "been", "are", "was", "were");

    public List<DiscoveryResult> discover(String prompt) {
        if (prompt == null || prompt.isBlank()) return List.of();
        String key = normalize(prompt);
        long now = Instant.now().getEpochSecond();
        CacheEntry entry = cache.get(key);
        if (entry != null && now < entry.expiresAtSec()) {
            return entry.results();
        }

        List<DiscoveryResult> results = new ArrayList<>();
        boolean fileRequest = isExplicitFileRequest(prompt);

        if (fileRequest) {
            for (DataAssetEntity asset : assetRepository.findAll()) {
                if (asset == null || asset.getAssetName() == null) continue;
                double score = score(prompt, asset.getAssetName(), Set.of());
                if (score > 0) {
                    results.add(DiscoveryResult.builder().source("FILE")
                            .name(asset.getAssetName()).path(asset.getPath())
                            .score(score + 100).build());
                }
            }
        }

        for (String table : schemaMetadataService.getTables()) {
            double score = score(prompt, table, schemaMetadataService.getColumnsForTable(table));
            if (score > 0) {
                results.add(DiscoveryResult.builder().source("DATABASE")
                        .name(table).score(score).build());
            }
        }
        results.sort(Comparator.comparingDouble(DiscoveryResult::getScore).reversed()
                .thenComparing(DiscoveryResult::getSource)
                .thenComparing(DiscoveryResult::getName));
        log.info("Discovery candidates: {}", results.size());
        results.forEach(r -> log.info("SOURCE={} NAME={} SCORE={}",
                r.getSource(), r.getName(), r.getScore()));
        List<DiscoveryResult> immutable = List.copyOf(results);
        cache.put(key, new CacheEntry(immutable, now + CACHE_TTL_SEC));
        return immutable;
    }

    /** Retains all database candidates; no single-source truncation. */
    public List<DiscoveryResult> discoverDatabaseSources(String prompt) {
        return discover(prompt).stream()
                .filter(r -> "DATABASE".equalsIgnoreCase(r.getSource())).toList();
    }

    private double score(String prompt, String candidate, Set<String> columns) {
        Set<String> question = tokens(prompt);
        Set<String> tableWords = tokens(candidate);
        if (question.isEmpty() || tableWords.isEmpty()) return 0;
        double result = 0;
        for (String word : tableWords) if (matches(question, word)) result += 60;
        for (String column : columns) {
            Set<String> columnWords = tokens(column);
            for (String word : columnWords) if (matches(question, word)) result += 5;
        }
        if (normalize(prompt).contains(normalize(candidate))) result += 100;
        return result;
    }

    private boolean matches(Set<String> question, String word) {
        if (question.contains(word)) return true;
        if (word.endsWith("s") && word.length() > 4 && question.contains(word.substring(0, word.length() - 1))) return true;
        return question.contains(word + "s");
    }

    private Set<String> tokens(String value) {
        Set<String> result = new LinkedHashSet<>();
        for (String word : normalize(value).split("\\s+")) {
            if (word.length() >= 3 && !STOP_WORDS.contains(word)) result.add(word);
        }
        return result;
    }

    private String normalize(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT)
                .replaceAll("\\.(csv|xlsx|xls|pdf)\\b", "")
                .replaceAll("[^a-z0-9]+", " ").trim();
    }

    public boolean isExplicitFileRequest(String prompt) {
        if (prompt == null) return false;
        String p = prompt.toLowerCase(Locale.ROOT);
        return Pattern.compile("(?i)\\b[^\\s]+\\.(csv|xlsx|xls|pdf)\\b").matcher(p).find()
                || p.contains("uploaded file") || p.contains("spreadsheet")
                || p.contains("download file") || p.contains("open file")
                || p.contains("analyze file") || p.contains("analyse file")
                || p.contains("search files") || p.contains("find file");
    }
}