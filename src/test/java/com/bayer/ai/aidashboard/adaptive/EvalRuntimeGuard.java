package com.bayer.ai.aidashboard.adaptive;

import java.util.Locale;
import java.util.Set;

public final class EvalRuntimeGuard {

    private static final Set<String> RETRY_EXHAUSTED_MARKERS = Set.of(
            "unverified join predicate",
            "unknown column reference",
            "not authorized by analytical plan",
            "exhausted steps"
    );

    private EvalRuntimeGuard() {}

    public static boolean isNonRecoverablePlanFailure(String error) {
        if (error == null || error.isBlank()) {
            return false;
        }
        String lower = error.toLowerCase(Locale.ROOT);
        return RETRY_EXHAUSTED_MARKERS.stream().anyMatch(lower::contains);
    }

    public static String normalizeModeForReport(String rawMode) {
        if (rawMode == null || rawMode.isBlank()) {
            return "ERROR";
        }
        return rawMode.trim().toUpperCase(Locale.ROOT);
    }
}