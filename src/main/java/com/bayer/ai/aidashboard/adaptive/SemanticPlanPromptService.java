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
                + "\nCALCULATION EXPRESSIONS (only approved operands): "
                + request.calculations().stream().map(ResolvedAnalyticalRequest.Calculation::asExpression).toList()
                + "\nFILTERS: " + request.filters()
                + "\nTIME: " + request.timeRequirements()
                + "\nRANKINGS: " + request.rankings()
                + "\nAGGREGATION GRAIN: " + request.aggregationGrain()
                + "\nSORTING: " + request.sorting()
                + "\nUse only verified calculation dependencies and foreign-key paths; never invent metric formulas or attribution. Use the authorized semantic bindings and schema/foreign-key relationships to build the query. "
                + "If TIME specifies a granularity (such as DAY, WEEK, MONTH, QUARTER, or YEAR) and no explicit dimension binding is listed, "
                + "derive the period bucket from a date/timestamp column in SCHEMA reachable via FOREIGN KEYS. "
                + "When TIME is empty, do not bucket by date/time or include time columns in SELECT or GROUP BY. "
                + "When RANKINGS is non-empty or top-N ranking is requested, aggregate measures in a CTE first, compute DENSE_RANK() or RANK() "
                + "(with PARTITION BY only when partitionTerms is non-empty) in a single ranking CTE projecting all rank aliases, and filter rank <= topN in the outer query. "
                + "When joining multiple tables across measures or dimensions, aggregate independent fact sources to their compatible grain "
                + "(including matching date/time grain when TIME is present) before joining to prevent row multiplication and join fan-out. "
                + "For contribution or share questions, compute percentage share against the overall total across rows rather than dividing a group's measure by itself. "
                + "Do not include future periods beyond the current data/period unless explicitly requested in the question.";
    }
}
