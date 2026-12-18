package org.hydrogen.domain.actioncenter;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Shared contract models for the Hydrogen SIS Student Action Center ({@code V079}).
 *
 * <p>All records are immutable, null-safe, and directly JSON-serializable via Jackson 3
 * ({@code tools.jackson.databind.json.JsonMapper}) for session flash storage and append-only audit logs.
 */
public final class StudentActionCenterModels {

    /** Permission required to open and execute actions in the Student Action Center. */
    public static final String PERMISSION_ACTION_CENTER = "students.action_center";

    // Planner modes (checked by dbo.student_action_center_runs.ck_sac_runs_planner_mode).
    public static final String PLANNER_MODE_DETERMINISTIC = "deterministic";
    public static final String PLANNER_MODE_AI_ASSISTED = "ai_assisted";

    // Action kinds produced by PlainEnglishSisActionPlanner and executed by StudentActionCenterService.
    public static final String ACTION_ADD_TO_GROUP = "add_to_group";
    public static final String ACTION_REMOVE_FROM_GROUP = "remove_from_group";
    public static final String ACTION_ASSIGN_COUNSELOR = "assign_counselor";
    public static final String ACTION_LOG_COUNSELOR_NOTE = "log_counselor_note";
    public static final String ACTION_QUEUE_FAMILY_NOTICE = "queue_family_notice";
    public static final String ACTION_GENERATE_PORTAL_SLIPS = "generate_portal_slips";

    // Smart group keys.
    public static final String SMART_ALL_ACTIVE = "all_active";
    public static final String SMART_NO_COUNSELOR = "no_counselor";
    public static final String SMART_MISSING_GUARDIAN_EMAIL = "missing_guardian_email";
    public static final String SMART_GRADE_9_12 = "grade_9_12";
    public static final String SMART_WITHDRAWN = "withdrawn";

    // Step risk levels.
    public static final String RISK_LOW = "low";
    public static final String RISK_MEDIUM = "medium";
    public static final String RISK_HIGH = "high";

    // Per-student step outcome statuses.
    public static final String OUTCOME_OK = "ok";
    public static final String OUTCOME_SKIPPED = "skipped";
    public static final String OUTCOME_FAILED = "failed";

    // Overall run statuses (checked by dbo.student_action_center_runs.ck_sac_runs_status).
    public static final String RUN_COMPLETED = "completed";
    public static final String RUN_PARTIAL = "partial";
    public static final String RUN_FAILED = "failed";

    private StudentActionCenterModels() {}

    public record StudentRow(
            long studentId,
            String displayName,
            String sisId,
            String gradeLevel,
            String schoolName,
            String status,
            String counselorName,
            boolean hasPortalAccount) {

        public StudentRow {
            displayName = safe(displayName);
            sisId = safe(sisId);
            gradeLevel = safe(gradeLevel);
            schoolName = safe(schoolName);
            status = safe(status);
            counselorName = safe(counselorName);
        }
    }

    public record StudentGroupView(
            long id,
            String name,
            String description,
            int memberCount,
            List<Long> memberStudentIds) {

        public StudentGroupView {
            name = safe(name);
            description = safe(description);
            memberStudentIds = memberStudentIds == null ? List.of() : List.copyOf(memberStudentIds);
            memberCount = Math.max(0, memberCount);
        }
    }

    public record SmartGroupView(
            String key,
            String label,
            String description,
            int count) {

        public SmartGroupView {
            key = safe(key);
            label = safe(label);
            description = safe(description);
            count = Math.max(0, count);
        }
    }

    public record PlannedStep(
            String actionKind,
            String label,
            String detail,
            Map<String, String> params,
            boolean reversible,
            String riskLevel) {

        public PlannedStep {
            actionKind = safe(actionKind);
            label = safe(label);
            detail = safe(detail);
            if (params == null || params.isEmpty()) {
                params = Map.of();
            } else {
                Map<String, String> copy = new LinkedHashMap<>();
                params.forEach((k, v) -> {
                    if (k != null) {
                        copy.put(k, v == null ? "" : v);
                    }
                });
                params = Collections.unmodifiableMap(copy);
            }
            riskLevel = normalizeRisk(riskLevel);
        }
    }

    public record ActionPlan(
            String prompt,
            String plannerMode,
            List<PlannedStep> steps,
            List<String> warnings,
            List<String> unrecognizedFragments,
            int targetCount,
            boolean printableSlips) {

        public ActionPlan {
            prompt = safe(prompt);
            plannerMode = (plannerMode == null || plannerMode.isBlank())
                    ? PLANNER_MODE_DETERMINISTIC
                    : plannerMode.trim();
            steps = steps == null ? List.of() : List.copyOf(steps);
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
            unrecognizedFragments = unrecognizedFragments == null ? List.of() : List.copyOf(unrecognizedFragments);
            targetCount = Math.max(0, targetCount);
        }
    }

    public record StudentStepOutcome(
            long studentId,
            String studentName,
            String sisId,
            String actionKind,
            String status,
            String message) {

        public StudentStepOutcome {
            studentName = safe(studentName);
            sisId = safe(sisId);
            actionKind = safe(actionKind);
            status = normalizeOutcomeStatus(status);
            message = safe(message);
        }
    }

    public record PrintableSlip(
            long studentId,
            String studentName,
            String sisId,
            String gradeLevel,
            String schoolName,
            String slipTitle,
            String codeOrLink,
            String instructions) {

        public PrintableSlip {
            studentName = safe(studentName);
            sisId = safe(sisId);
            gradeLevel = safe(gradeLevel);
            schoolName = safe(schoolName);
            slipTitle = safe(slipTitle);
            codeOrLink = safe(codeOrLink);
            instructions = safe(instructions);
        }
    }

    public record ExecutionResult(
            long runId,
            String status,
            int targetCount,
            int succeededCount,
            int skippedCount,
            int failedCount,
            List<StudentStepOutcome> outcomes,
            List<PrintableSlip> slips,
            String summaryText) {

        public ExecutionResult {
            status = normalizeRunStatus(status);
            targetCount = Math.max(0, targetCount);
            succeededCount = Math.max(0, succeededCount);
            skippedCount = Math.max(0, skippedCount);
            failedCount = Math.max(0, failedCount);
            outcomes = outcomes == null ? List.of() : List.copyOf(outcomes);
            slips = slips == null ? List.of() : List.copyOf(slips);
            summaryText = safe(summaryText);
        }
    }

    public record RunHistoryItem(
            long id,
            String prompt,
            String plannerMode,
            String actorName,
            String status,
            int targetCount,
            int succeededCount,
            int skippedCount,
            int failedCount,
            Instant createdAt) {

        public RunHistoryItem {
            prompt = safe(prompt);
            plannerMode = (plannerMode == null || plannerMode.isBlank())
                    ? PLANNER_MODE_DETERMINISTIC
                    : plannerMode.trim();
            actorName = safe(actorName);
            status = normalizeRunStatus(status);
            targetCount = Math.max(0, targetCount);
            succeededCount = Math.max(0, succeededCount);
            skippedCount = Math.max(0, skippedCount);
            failedCount = Math.max(0, failedCount);
        }
    }

    public static final class ActionCenterException extends RuntimeException {

        public ActionCenterException(String message) {
            super(message);
        }

        public ActionCenterException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static String normalizeRisk(String value) {
        if (value == null) {
            return RISK_LOW;
        }
        return switch (value.trim().toLowerCase(java.util.Locale.ROOT)) {
            case RISK_HIGH -> RISK_HIGH;
            case RISK_MEDIUM -> RISK_MEDIUM;
            default -> RISK_LOW;
        };
    }

    private static String normalizeOutcomeStatus(String value) {
        if (value == null) {
            return OUTCOME_FAILED;
        }
        return switch (value.trim().toLowerCase(java.util.Locale.ROOT)) {
            case OUTCOME_OK -> OUTCOME_OK;
            case OUTCOME_SKIPPED -> OUTCOME_SKIPPED;
            default -> OUTCOME_FAILED;
        };
    }

    private static String normalizeRunStatus(String value) {
        if (value == null) {
            return RUN_FAILED;
        }
        return switch (value.trim().toLowerCase(java.util.Locale.ROOT)) {
            case RUN_COMPLETED -> RUN_COMPLETED;
            case RUN_PARTIAL -> RUN_PARTIAL;
            default -> RUN_FAILED;
        };
    }
}
