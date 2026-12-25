package com.bayer.ai.aidashboard.adaptive;

public record SqlPipelineIssue(
        SqlPipelineErrorCode code,
        String stage,
        String message,
        boolean retryable
) {
    public static SqlPipelineIssue fatal(SqlPipelineErrorCode code, String stage, String message) {
        return new SqlPipelineIssue(code, stage, message, false);
    }

    public static SqlPipelineIssue retryable(SqlPipelineErrorCode code, String stage, String message) {
        return new SqlPipelineIssue(code, stage, message, true);
    }
}