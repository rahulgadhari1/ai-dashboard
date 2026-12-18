package com.bayer.ai.aidashboard.adaptive;

import org.springframework.stereotype.Service;

@Service
public class SemanticPlanPromptService {
    public String build(ResolvedAnalyticalRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Resolved analytical request cannot be null");
        }
        if (request.needsClarification()) {
            throw new IllegalArgumentException(request.clarificationQuestion());
        }
        return "CONNECTION: " + request.connectionId()
                + "\nSCHEMA VERSION: " + request.schemaFingerprint()
                + "\nVERIFIED DIMENSIONS: " + request.dimensions()
                + "\nVERIFIED MEASURES: " + request.measures()
                + "\nVERIFIED CALCULATIONS: " + request.calculations()
                + "\nFILTERS: " + request.filters()
                + "\nTIME: " + request.timeRequirements()
                + "\nRANKINGS: " + request.rankings()
                + "\nAGGREGATION GRAIN: " + request.aggregationGrain()
                + "\nSORTING: " + request.sorting()
                + "\nUse the authorized semantic bindings and schema/foreign-key relationships to build the query. "
                + "If TIME specifies a granularity (such as DAY, WEEK, MONTH, QUARTER, or YEAR) and no explicit dimension binding is listed, "
                + "derive the period bucket from a date/timestamp column in SCHEMA reachable via FOREIGN KEYS. "
                + "When joining multiple tables across measures or dimensions, aggregate independent fact sources to their compatible grain (including matching date/time grain when TIME is present) before joining to prevent row multiplication and join fan-out. "
                + "For contribution or share questions, compute percentage share against the overall total across rows rather than dividing a group's measure by itself. "
                + "Do not include future periods beyond the current data/period unless explicitly requested in the question.";
    }
}