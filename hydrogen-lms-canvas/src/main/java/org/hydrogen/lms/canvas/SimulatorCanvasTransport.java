package org.hydrogen.lms.canvas;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Deterministic in-memory {@link CanvasTransport} simulator for local development and pure-JVM tests.
 *
 * <p>Honors {@code idempotencyKey} deduplication and records applied student scores per
 * {@code (courseId, assignmentId, studentRef)}.
 */
public final class SimulatorCanvasTransport implements CanvasTransport {

    public record GradeCellKey(String courseId, String assignmentId, String studentRef) {
        public GradeCellKey {
            Objects.requireNonNull(courseId, "courseId");
            Objects.requireNonNull(assignmentId, "assignmentId");
            Objects.requireNonNull(studentRef, "studentRef");
        }
    }

    private final List<CanvasGradeBatchRequest> recordedRequests = new CopyOnWriteArrayList<>();
    private final Map<String, CanvasGradeBatchResponse> responsesByIdempotencyKey = new ConcurrentHashMap<>();
    private final Map<GradeCellKey, Optional<BigDecimal>> appliedGrades = new ConcurrentHashMap<>();
    private final AtomicLong progressSequence = new AtomicLong(1000L);

    @Override
    public CanvasGradeBatchResponse submitGrades(CanvasGradeBatchRequest request) {
        Objects.requireNonNull(request, "request");
        recordedRequests.add(request);

        return responsesByIdempotencyKey.computeIfAbsent(request.idempotencyKey(), key -> {
            for (CanvasGradeBatchRequest.StudentGradeUpdate update : request.updates()) {
                appliedGrades.put(
                        new GradeCellKey(request.courseId(), request.assignmentId(), update.studentRef()),
                        Optional.ofNullable(update.score()));
            }
            String progressId = "sim-progress-" + progressSequence.incrementAndGet();
            return new CanvasGradeBatchResponse(200, progressId, "completed");
        });
    }

    public List<CanvasGradeBatchRequest> requests() {
        return List.copyOf(recordedRequests);
    }

    public Optional<BigDecimal> appliedGrade(String courseId, String assignmentId, String studentRef) {
        Optional<BigDecimal> stored = appliedGrades.get(new GradeCellKey(courseId, assignmentId, studentRef));
        return stored == null ? Optional.empty() : stored;
    }

    public int distinctIdempotentBatchCount() {
        return responsesByIdempotencyKey.size();
    }
}
