package org.hydrogen.domain.portals;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.hydrogen.domain.enrollment.Problem;

/**
 * Immutable domain models for Student Portal Login Provisioning &amp; Bulk Student Portal Onboarding
 * ({@code V044}, Pilot Wave 2 Track 2A).
 */
public final class StudentPortalAccountModels {

    public static final String AUTH_MODE_OIDC_SSO = "oidc_sso";
    public static final String AUTH_MODE_EMAIL_OTP = "email_otp";

    public static final String BULK_STATUS_READY = "ready";
    public static final String BULK_STATUS_ALREADY_ENABLED = "already_enabled";
    public static final String BULK_STATUS_CONFLICT_STAFF = "conflict_staff";
    public static final String BULK_STATUS_CONFLICT_GUARDIAN = "conflict_guardian";
    public static final String BULK_STATUS_CONFLICT_OTHER_STUDENT = "conflict_other_student";
    public static final String BULK_STATUS_INVALID_EMAIL = "invalid_email";
    public static final String BULK_STATUS_INACTIVE_STUDENT = "inactive_student";

    private StudentPortalAccountModels() {}

    /** Current student portal provisioning state for a single student record. */
    public record StudentPortalStatus(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            boolean studentActive,
            boolean enabled,
            Long userId,
            String email,
            String authMode,
            Instant provisionedAt,
            String provisionedByName,
            Instant revokedAt,
            String revokedByName,
            Instant lastInviteSentAt,
            Instant lastSignInAt,
            boolean legacyCustomFieldOnly) {

        public boolean isRevoked() {
            return !enabled && revokedAt != null;
        }
    }

    /** Result of enabling or updating a single student's portal login. */
    public record ProvisionResult(
            boolean ok,
            long studentId,
            Long userId,
            String email,
            String authMode,
            boolean reusedExistingUser,
            boolean welcomeEmailSent,
            String welcomeEmailNote,
            String error,
            Problem problem) {

        public ProvisionResult(
                boolean ok,
                long studentId,
                Long userId,
                String email,
                String authMode,
                boolean reusedExistingUser,
                boolean welcomeEmailSent,
                String welcomeEmailNote,
                String error) {
            this(ok, studentId, userId, email, authMode, reusedExistingUser,
                    welcomeEmailSent, welcomeEmailNote, error,
                    error == null || error.isBlank() ? null : Problem.of("email", error));
        }

        public static ProvisionResult failed(long studentId, Problem problem) {
            Objects.requireNonNull(problem, "problem");
            return new ProvisionResult(
                    false, studentId, null, null, null, false, false, null, problem.message(), problem);
        }
    }

    /** Result of revoking a student's portal login. */
    public record RevokeResult(
            boolean ok,
            long studentId,
            Long revokedUserId,
            boolean deactivatedUser,
            int purgedSessionsCount,
            String error,
            Problem problem) {

        public RevokeResult(
                boolean ok,
                long studentId,
                Long revokedUserId,
                boolean deactivatedUser,
                String error) {
            this(ok, studentId, revokedUserId, deactivatedUser, 0, error,
                    error == null || error.isBlank() ? null : Problem.of("", error));
        }

        public static RevokeResult failed(long studentId, Problem problem) {
            Objects.requireNonNull(problem, "problem");
            return new RevokeResult(false, studentId, null, false, 0, problem.message(), problem);
        }
    }

    /** One student row in a dry-run preview or bulk provisioning outcome. */
    public record BulkStudentPortalPreviewRow(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            String proposedEmail,
            String status,
            String reason) {

        public boolean isConflict() {
            return BULK_STATUS_CONFLICT_STAFF.equals(status)
                    || BULK_STATUS_CONFLICT_GUARDIAN.equals(status)
                    || BULK_STATUS_CONFLICT_OTHER_STUDENT.equals(status);
        }
    }

    /** Dry-run preview summary for a bulk student portal provisioning request. */
    public record BulkStudentPortalPreview(
            Long schoolId,
            String gradeLevel,
            String emailPattern,
            int totalMatched,
            int readyCount,
            int alreadyEnabledCount,
            int conflictCount,
            int invalidCount,
            List<BulkStudentPortalPreviewRow> rows) {

        public BulkStudentPortalPreview {
            rows = rows == null ? List.of() : List.copyOf(rows);
        }
    }

    /** Commit outcome for a bulk student portal provisioning batch. */
    public record BulkStudentPortalCommitResult(
            int provisionedCount,
            int skippedAlreadyEnabledCount,
            int skippedConflictCount,
            int emailsSentCount,
            int emailsSkippedCount,
            List<BulkStudentPortalPreviewRow> outcomeRows) {

        public BulkStudentPortalCommitResult {
            outcomeRows = outcomeRows == null ? List.of() : List.copyOf(outcomeRows);
        }
    }

    /** Count-only adoption metrics for the bulk student portal workspace. */
    public record StudentPortalRosterSummary(
            int activeStudents,
            int enabledAccounts,
            int revokedAccounts,
            int unprovisionedStudents) {}

    /** Existing student portal account row displayed in the onboarding console. */
    public record StudentPortalAccountRow(
            long accountId,
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            long userId,
            String email,
            boolean enabled,
            String authMode,
            Instant provisionedAt,
            Instant revokedAt,
            Instant lastInviteSentAt,
            Instant lastSignInAt) {}

    /** Active school option for building-scoped selectors. */
    public record SchoolOption(long id, String name, String stateSchoolCode) {}
}
