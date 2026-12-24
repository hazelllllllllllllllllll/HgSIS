package org.hydrogen.domain.counseling;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.hydrogen.domain.counseling.CounselingModels.StaffOption;

/**
 * Immutable domain models for Small-Group MTSS Tier 2/3 Intervention Groups and the
 * 20-second bulk session and progress-monitoring probe logger ({@code V097}).
 */
public final class MtssGroupModels {

    private MtssGroupModels() {}

    public record GroupSummary(
            long id,
            long schoolId,
            String schoolName,
            String groupName,
            String tier,
            String domain,
            String scheduleLabel,
            String roomLabel,
            int plannedMinutes,
            long leadUserId,
            String leadName,
            int memberCount,
            LocalDate lastSessionDate,
            boolean active) {

        public String tierLabel() {
            return "tier_3".equals(tier) ? "Tier 3" : "Tier 2";
        }

        public String domainLabel() {
            return CounselingPhase2Models.formatDomainLabel(domain);
        }
    }

    public record GroupMemberRow(
            long memberId,
            long planId,
            long studentId,
            String sisId,
            String studentName,
            String gradeLevel,
            String planTier,
            String metricName,
            String metricUnit,
            BigDecimal baselineScore,
            BigDecimal targetScore,
            BigDecimal latestScore,
            LocalDate latestProbeDate) {

        public String planTierLabel() {
            return "tier_3".equals(planTier) ? "Tier 3" : "Tier 2";
        }
    }

    public record AvailablePlanChoice(
            long planId,
            long studentId,
            String studentName,
            String sisId,
            String tier,
            String domain,
            String metricName) {

        public String tierLabel() {
            return "tier_3".equals(tier) ? "Tier 3" : "Tier 2";
        }

        public String domainLabel() {
            return CounselingPhase2Models.formatDomainLabel(domain);
        }
    }

    public record GroupWorkspaceView(
            List<GroupSummary> groups,
            GroupSummary selectedGroup,
            List<GroupMemberRow> members,
            List<AvailablePlanChoice> availablePlans,
            List<StaffOption> staffOptions) {

        public GroupWorkspaceView {
            groups = groups == null ? List.of() : List.copyOf(groups);
            members = members == null ? List.of() : List.copyOf(members);
            availablePlans = availablePlans == null ? List.of() : List.copyOf(availablePlans);
            staffOptions = staffOptions == null ? List.of() : List.copyOf(staffOptions);
        }
    }

    /**
     * One member's attendance, optional progress-monitoring probe score, and optional note inside a
     * bulk group session log. {@code attendanceStatus} must be one of {@code present}, {@code absent},
     * {@code tardy}, or {@code session_cancelled}.
     */
    public record MemberSessionEntry(
            long planId,
            String attendanceStatus,
            BigDecimal probeScore,
            String note) {}

    public record LogGroupSessionResult(
            long groupId,
            int fidelityRowsWritten,
            int probeRowsWritten,
            int absentCount) {}
}
