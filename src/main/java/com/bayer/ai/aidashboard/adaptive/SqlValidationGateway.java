package com.bayer.ai.aidashboard.adaptive;

/** Bridge to the project's existing SQL safety, scope, metadata, aggregation and authorization validators.
 * Implementation MUST fail closed and enforce one read-only SELECT statement. */
public interface SqlValidationGateway {
    void validate(String connectionId, SchemaSnapshot snapshot, String sql);
}
