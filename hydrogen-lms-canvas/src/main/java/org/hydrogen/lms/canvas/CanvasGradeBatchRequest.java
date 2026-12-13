package org.hydrogen.lms.canvas;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

/**
 * Canonical batch request for Canvas {@code POST /api/v1/courses/{courseId}/assignments/{assignmentId}/submissions/update_grades}.
 */
public record CanvasGradeBatchRequest(
        String courseId,
        String assignmentId,
        String idempotencyKey,
        List<StudentGradeUpdate> updates) {

    public CanvasGradeBatchRequest {
        CanvasEndpointValidator.requireSafePathSegment(courseId, "courseId");
        CanvasEndpointValidator.requireSafePathSegment(assignmentId, "assignmentId");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey");
        if (idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey must not be blank");
        }
        updates = List.copyOf(Objects.requireNonNull(updates, "updates"));
        if (updates.isEmpty()) {
            throw new IllegalArgumentException("updates must not be empty");
        }
    }

    /**
     * Single student score update within a course assignment batch ({@code score == null} clears the posted grade).
     */
    public record StudentGradeUpdate(String studentRef, BigDecimal score) {
        public StudentGradeUpdate {
            CanvasEndpointValidator.requireSafePathSegment(studentRef, "studentRef");
            if (score != null && score.compareTo(BigDecimal.ZERO) < 0) {
                throw new IllegalArgumentException("score must be >= 0 when non-null");
            }
        }
    }
}
