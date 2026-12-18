package com.bayer.ai.aidashboard.service;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class SqlParserUtils {

    private SqlParserUtils() {
    }

    public static Set<String> extractAliases(
            String sql) {

        Set<String> aliases =
                new HashSet<>();

        Matcher matcher =
                Pattern.compile(
                                "\\bas\\s+([a-zA-Z_][a-zA-Z0-9_]*)",
                                Pattern.CASE_INSENSITIVE)
                        .matcher(sql);

        while (matcher.find()) {

            aliases.add(
                    matcher.group(1)
                            .toLowerCase());
        }

        return aliases;
    }
}