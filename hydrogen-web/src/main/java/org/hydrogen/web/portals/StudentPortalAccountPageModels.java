package org.hydrogen.web.portals;

import java.util.List;
import org.hydrogen.domain.portals.StudentPortalAccountModels.SchoolOption;
import org.hydrogen.web.students.StudentFrame;

/**
 * View models for Track 2A ({@code V044}) student portal onboarding JTE templates.
 */
public final class StudentPortalAccountPageModels {

    private StudentPortalAccountPageModels() {}

    /** View model for {@code portals/student_portal_tab.jte} ({@code GET /students/{studentId}/portal-access}). */
    public record StudentPortalTabPage(
            StudentFrame frame,
            boolean canManage,
            boolean canOpenBulkConsole,
            boolean smtpConfigured,
            boolean studentActive,
            boolean enabled,
            boolean revoked,
            boolean legacyCustomFieldOnly,
            String statusChipClass,
            String statusIcon,
            String statusLabel,
            String linkedEmail,
            String suggestedOrSubmittedEmail,
            String authModeLabel,
            String authModeHint,
            String provisionedAtText,
            String provisionedByName,
            String revokedAtText,
            String revokedByName,
            String lastInviteSentText,
            String lastSignInText,
            String notice,
            String conflictReason) {}

    /** One row of the bulk dry-run preview table. */
    public record BulkPreviewRowView(
            long studentId,
            String sisId,
            String displayName,
            String schoolAndGrade,
            String proposedEmail,
            String status,
            String chipClass,
            String chipIcon,
            String chipLabel,
            String detailText,
            boolean conflict) {}

    /** One row of the recent student portal accounts table. */
    public record RecentStudentAccountView(
            long studentId,
            String sisId,
            String displayName,
            String schoolAndGrade,
            String email,
            String statusChipClass,
            String statusIcon,
            String statusLabel,
            String authModeLabel,
            String provisionedAtText,
            String lastSignInText) {}

    /** View model for {@code portals/student_portal_bulk.jte} ({@code GET /portals/invitations/students}). */
    public record StudentPortalBulkPage(
            String districtName,
            boolean privacyBlurred,
            String currentPath,
            boolean canViewStaff,
            boolean canManageInvitations,
            boolean smtpConfigured,
            String notice,
            String error,
            int activeStudentsCount,
            int enabledAccountsCount,
            int revokedAccountsCount,
            int unprovisionedStudentsCount,
            Long schoolIdFilter,
            String schoolIdParam,
            String gradeFilter,
            String emailPattern,
            String sampleEmailOutput,
            String overridesText,
            boolean sendWelcomeEmail,
            List<SchoolOption> schools,
            boolean previewExecuted,
            int totalMatched,
            int readyCount,
            int alreadyEnabledCount,
            int conflictCount,
            int invalidCount,
            List<BulkPreviewRowView> previewRows,
            List<RecentStudentAccountView> recentAccounts) {

        public StudentPortalBulkPage {
            schools = schools == null ? List.of() : List.copyOf(schools);
            previewRows = previewRows == null ? List.of() : List.copyOf(previewRows);
            recentAccounts = recentAccounts == null ? List.of() : List.copyOf(recentAccounts);
        }
    }
}
