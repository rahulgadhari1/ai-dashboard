package com.bayer.ai.aidashboard.agent;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

public final class FileRoutingPolicy {

    private static final Set<String> DEFAULT_FILE_EXTENSIONS = Set.of(
            ".csv", ".xlsx", ".xls", ".xlsm", ".pdf", ".tsv", ".parquet",
            ".json", ".jsonl", ".xml", ".txt", ".md", ".docx", ".pptx"
    );

    // Structural verb-noun proximity patterns (schema-neutral)
    private static final Pattern DEFAULT_FILE_ACTION_PATTERN = Pattern.compile(
            "\\b(?:find|search|locate|open|read|parse|extract|inspect|list|download|attach|upload|analyze|analyse|summarize|summarise)\\b"
                    + "(?:\\s+\\w+){0,5}\\s+"
                    + "\\b(?:file|files|folder|folders|directory|directories|document|documents|spreadsheet|spreadsheets|workbook|workbooks|sheet|sheets|attachment|attachments|archive|archives)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern DEFAULT_FILE_ANALYSIS_VERB_PATTERN = Pattern.compile(
            "\\b(?:analyze|analyse|summarize|summarise|parse|extract|inspect|profile|compare|diff|audit)\\b",
            Pattern.CASE_INSENSITIVE
    );

    // Structural SQL/BI phrasing (aggregation, grouping, ranking, ratios, time-bucketing)
    private static final Pattern DEFAULT_SQL_STRUCTURE_PATTERN = Pattern.compile(
            "\\b(?:"
                    + "select|from|where|group\\s+by|order\\s+by|having|join|distinct|limit|cte|union"
                    + "|sum|avg|average|count|min|max|median|percentile|stddev|variance"
                    + "|ratio|rate|share|contribution|percentage|pct|delta|variance|yoy|mom|qoq|wow"
                    + "|trend|over\\s+time|by\\s+(?:day|week|month|quarter|year|period|bucket)"
                    + "|top\\s+\\d+|bottom\\s+\\d+|rank|ranking|leaderboard|breakdown|roll\\s*up|drill\\s*down"
                    + ")\\b",
            Pattern.CASE_INSENSITIVE
    );

    private static final Config DEFAULT_CONFIG = Config.defaults();

    private FileRoutingPolicy() {}

    public static Decision evaluate(String prompt, List<String> matchedFiles) {
        return evaluate(prompt, matchedFiles, DEFAULT_CONFIG);
    }

    public static Decision evaluate(String prompt, List<String> matchedFiles, Config config) {
        Config cfg = config == null ? DEFAULT_CONFIG : config;
        String text = prompt == null ? "" : prompt.trim();
        String lower = text.toLowerCase(Locale.ROOT);

        boolean hasFileExtension = containsAnyExtension(lower, cfg.fileExtensions());
        boolean hasMatchedExtension = containsAnyMatchedExtension(matchedFiles, cfg.fileExtensions());
        boolean explicitFileIntent = cfg.fileActionPattern().matcher(lower).find();
        boolean analysisIntent = cfg.fileAnalysisVerbPattern().matcher(lower).find();
        boolean sqlStructureIntent = cfg.sqlStructurePattern().matcher(lower).find();
        boolean extraFileSignal = containsAnyToken(lower, cfg.extraFileKeywords());
        boolean extraSqlSignal = containsAnyToken(lower, cfg.extraSqlKeywords());

        boolean anyFileSignal = hasFileExtension || explicitFileIntent || extraFileSignal;
        boolean anySqlSignal = sqlStructureIntent || extraSqlSignal;

        if ((hasFileExtension || hasMatchedExtension) && (explicitFileIntent || analysisIntent || extraFileSignal)) {
            Route route = analysisIntent ? Route.FILE_ANALYSIS : Route.FILE_SEARCH;
            return new Decision(route, "Explicit file reference and file-oriented action detected");
        }

        if (explicitFileIntent && !anySqlSignal) {
            Route route = analysisIntent ? Route.FILE_ANALYSIS : Route.FILE_SEARCH;
            return new Decision(route, "Explicit file action without SQL/analytical structure");
        }

        if (anySqlSignal && !explicitFileIntent && !hasFileExtension) {
            return new Decision(Route.SQL, "Analytical/SQL structure suppressed file fallback");
        }

        if (matchedFiles != null && !matchedFiles.isEmpty() && (explicitFileIntent || extraFileSignal) && !anySqlSignal) {
            return new Decision(Route.FILE_SEARCH, "Matched local files for explicit file request");
        }

        if (anyFileSignal && !anySqlSignal) {
            return new Decision(analysisIntent ? Route.FILE_ANALYSIS : Route.FILE_SEARCH,
                    "File signal present without SQL structure");
        }

        return new Decision(Route.SQL, "Defaulting to SQL/semantic pipeline");
    }

    private static boolean containsAnyExtension(String lowerText, Set<String> extensions) {
        if (lowerText.isEmpty() || extensions.isEmpty()) {
            return false;
        }
        for (String ext : extensions) {
            if (ext != null && !ext.isBlank() && lowerText.contains(ext.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAnyMatchedExtension(List<String> matchedFiles, Set<String> extensions) {
        if (matchedFiles == null || matchedFiles.isEmpty() || extensions.isEmpty()) {
            return false;
        }
        for (String path : matchedFiles) {
            if (path == null) {
                continue;
            }
            if (containsAnyExtension(path.toLowerCase(Locale.ROOT), extensions)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAnyToken(String lowerText, Set<String> tokens) {
        if (lowerText.isEmpty() || tokens.isEmpty()) {
            return false;
        }
        for (String token : tokens) {
            if (token == null || token.isBlank()) {
                continue;
            }
            String normalized = token.trim().toLowerCase(Locale.ROOT);
            if (lowerText.contains(normalized)) {
                return true;
            }
        }
        return false;
    }

    public enum Route {
        SQL,
        FILE_SEARCH,
        FILE_ANALYSIS
    }

    public record Decision(Route route, String reason) {}

    public record Config(
            Set<String> fileExtensions,
            Pattern fileActionPattern,
            Pattern fileAnalysisVerbPattern,
            Pattern sqlStructurePattern,
            Set<String> extraFileKeywords,
            Set<String> extraSqlKeywords
    ) {
        public Config {
            fileExtensions = sanitizeSet(fileExtensions, DEFAULT_FILE_EXTENSIONS);
            fileActionPattern = fileActionPattern == null ? DEFAULT_FILE_ACTION_PATTERN : fileActionPattern;
            fileAnalysisVerbPattern = fileAnalysisVerbPattern == null
                    ? DEFAULT_FILE_ANALYSIS_VERB_PATTERN
                    : fileAnalysisVerbPattern;
            sqlStructurePattern = sqlStructurePattern == null ? DEFAULT_SQL_STRUCTURE_PATTERN : sqlStructurePattern;
            extraFileKeywords = sanitizeSet(extraFileKeywords, Set.of());
            extraSqlKeywords = sanitizeSet(extraSqlKeywords, Set.of());
        }

        public static Config defaults() {
            return new Config(
                    DEFAULT_FILE_EXTENSIONS,
                    DEFAULT_FILE_ACTION_PATTERN,
                    DEFAULT_FILE_ANALYSIS_VERB_PATTERN,
                    DEFAULT_SQL_STRUCTURE_PATTERN,
                    Set.of(),
                    Set.of()
            );
        }

        public static Config fromRegexOverrides(
                Set<String> fileExtensions,
                String fileActionRegex,
                String fileAnalysisRegex,
                String sqlStructureRegex,
                Set<String> extraFileKeywords,
                Set<String> extraSqlKeywords
        ) {
            return new Config(
                    fileExtensions,
                    compileOrDefault(fileActionRegex, DEFAULT_FILE_ACTION_PATTERN),
                    compileOrDefault(fileAnalysisRegex, DEFAULT_FILE_ANALYSIS_VERB_PATTERN),
                    compileOrDefault(sqlStructureRegex, DEFAULT_SQL_STRUCTURE_PATTERN),
                    extraFileKeywords,
                    extraSqlKeywords
            );
        }

        private static Pattern compileOrDefault(String regex, Pattern fallback) {
            if (regex == null || regex.isBlank()) {
                return fallback;
            }
            return Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
        }

        private static Set<String> sanitizeSet(Set<String> input, Set<String> fallback) {
            if (input == null) {
                return fallback;
            }
            Set<String> copy = new LinkedHashSet<>();
            for (String item : input) {
                if (item != null && !item.isBlank()) {
                    copy.add(item.trim().toLowerCase(Locale.ROOT));
                }
            }
            return Collections.unmodifiableSet(copy);
        }
    }
}