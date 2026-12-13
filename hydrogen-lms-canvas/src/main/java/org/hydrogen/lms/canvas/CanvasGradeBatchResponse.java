package org.hydrogen.lms.canvas;

import java.util.Objects;

/**
 * Result returned by Canvas LMS {@code submissions/update_grades} progress endpoint.
 */
public record CanvasGradeBatchResponse(int statusCode, String progressId, String workflowState) {

    public CanvasGradeBatchResponse {
        progressId = progressId == null ? "" : progressId;
        workflowState = Objects.requireNonNullElse(workflowState, "queued");
    }
}
