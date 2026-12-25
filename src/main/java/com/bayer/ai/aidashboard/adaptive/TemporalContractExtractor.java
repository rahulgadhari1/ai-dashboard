package com.bayer.ai.aidashboard.adaptive;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dialect- and domain-agnostic extractor separating time-series buckets from rolling windows.
 */
@Component
public class TemporalContractExtractor {

    private static final Pattern WINDOW_PATTERN = Pattern.compile(
            "(?i)\\b(last|past|trailing|rolling|next|within|under)\\s+(\\d+)\\s+(day|days|week|weeks|month|months|quarter|quarters|year|years)\\b"
    );

    private static final Pattern HYPHENATED_WINDOW_PATTERN = Pattern.compile(
            "(?i)\\b(\\d+)-(day|week|month|quarter|year)\\b"
    );

    private static final Pattern BUCKET_DAY = Pattern.compile("(?i)\\b(by\\s+day|per\\s+day|daily)\\b");
    private static final Pattern BUCKET_WEEK = Pattern.compile("(?i)\\b(by\\s+week|per\\s+week|weekly)\\b");
    private static final Pattern BUCKET_MONTH = Pattern.compile("(?i)\\b(by\\s+month|per\\s+month|monthly)\\b");
    private static final Pattern BUCKET_QUARTER = Pattern.compile("(?i)\\b(by\\s+quarter|per\\s+quarter|quarterly)\\b");
    private static final Pattern BUCKET_YEAR = Pattern.compile("(?i)\\b(by\\s+year|per\\s+year|yearly|annual)\\b");

    public TemporalContract extract(String question) {
        if (question == null || question.isBlank()) {
            return TemporalContract.empty();
        }

        Set<String> buckets = new LinkedHashSet<>();
        if (BUCKET_DAY.matcher(question).find()) buckets.add("DAY");
        if (BUCKET_WEEK.matcher(question).find()) buckets.add("WEEK");
        if (BUCKET_MONTH.matcher(question).find()) buckets.add("MONTH");
        if (BUCKET_QUARTER.matcher(question).find()) buckets.add("QUARTER");
        if (BUCKET_YEAR.matcher(question).find()) buckets.add("YEAR");

        List<TemporalContract.WindowFilter> windows = new ArrayList<>();
        Matcher matcher = WINDOW_PATTERN.matcher(question);
        while (matcher.find()) {
            String dir = matcher.group(1).toUpperCase(Locale.ROOT);
            int amount = Integer.parseInt(matcher.group(2));
            String unit = pluralizeUnit(matcher.group(3));
            windows.add(new TemporalContract.WindowFilter(dir, amount, unit));
        }

        Matcher hyphenMatcher = HYPHENATED_WINDOW_PATTERN.matcher(question);
        while (hyphenMatcher.find()) {
            int amount = Integer.parseInt(hyphenMatcher.group(1));
            String unit = pluralizeUnit(hyphenMatcher.group(2));
            TemporalContract.WindowFilter candidate = new TemporalContract.WindowFilter("WINDOW", amount, unit);
            boolean duplicate = windows.stream()
                    .anyMatch(w -> w.amount() == candidate.amount() && w.unit().equals(candidate.unit()));
            if (!duplicate) {
                windows.add(candidate);
            }
        }

        return new TemporalContract(new ArrayList<>(buckets), windows);
    }

    private String pluralizeUnit(String rawUnit) {
        String upper = rawUnit.toUpperCase(Locale.ROOT);
        return upper.endsWith("S") ? upper : upper + "S";
    }
}