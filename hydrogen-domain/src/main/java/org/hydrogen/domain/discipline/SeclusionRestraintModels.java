package org.hydrogen.domain.discipline;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;

/**
 * Immutable domain models and commands for Michigan {@code MCL 380.1307}-{@code 380.1307h}
 * emergency seclusion &amp; restraint compliance logging, parent notice timers, debriefings,
 * Emergency Intervention Plans (EIP), and annual {@code MCL 380.1307f} disaggregated reporting.
 */
public final class SeclusionRestraintModels {

    private SeclusionRestraintModels() {}

    public record SeclusionRestraintEvent(
            long id,
            long studentId,
            String studentSisId,
            String studentDisplayName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            Long disciplineIncidentId,
            String incidentNumber,
            String eventKind,
            Instant occurredAt,
            Instant endedAt,
            int durationMinutes,
            boolean prohibitedPracticeFlagged,
            String prohibitedPracticeKind,
            boolean continuousObservationVerified,
            long observerUserId,
            String observerName,
            String emergencyJustification,
            Instant parentVerbalNoticeAt,
            LocalDate writtenReportDueOn,
            Instant writtenReportSentAt,
            LocalDate debriefCompletedOn,
            String debriefNotes,
            boolean eipRequired,
            Long recordedByUserId,
            String recordedByName,
            Instant createdAt,
            Instant updatedAt) {

        public String eventKindLabel() {
            if ("emergency_seclusion".equalsIgnoreCase(eventKind)) {
                return "Emergency Seclusion";
            }
            if ("emergency_restraint".equalsIgnoreCase(eventKind)) {
                return "Emergency Restraint";
            }
            return eventKind == null ? "" : eventKind;
        }

        public String prohibitedPracticeLabel() {
            if (prohibitedPracticeKind == null || prohibitedPracticeKind.isBlank()) {
                return "";
            }
            return switch (prohibitedPracticeKind.trim().toLowerCase(Locale.ROOT)) {
                case "prone" -> "Prone Restraint";
                case "mechanical" -> "Mechanical Restraint";
                case "chemical" -> "Chemical Restraint";
                case "corporal_punishment" -> "Corporal Punishment";
                case "other_prohibited" -> "Other Prohibited Practice";
                default -> prohibitedPracticeKind;
            };
        }

        public boolean writtenReportOverdue(LocalDate today) {
            return writtenReportSentAt == null
                    && writtenReportDueOn != null
                    && today != null
                    && writtenReportDueOn.isBefore(today);
        }
    }

    public record RecordSeclusionRestraintCommand(
            long studentId,
            long schoolId,
            Long disciplineIncidentId,
            String eventKind,
            Instant occurredAt,
            Instant endedAt,
            String prohibitedPracticeKind,
            boolean continuousObservationVerified,
            long observerUserId,
            String emergencyJustification,
            Instant parentVerbalNoticeAt) {}

    public record RecordDebriefCommand(
            LocalDate debriefCompletedOn,
            String debriefNotes) {}

    public record EmergencyInterventionPlan(
            long id,
            long studentId,
            String studentSisId,
            String studentDisplayName,
            long schoolId,
            String schoolName,
            LocalDate developedOn,
            boolean parentConsulted,
            boolean medicalReviewCompleted,
            String planSummary,
            String status,
            Long createdByUserId,
            String createdByName,
            Instant createdAt) {

        public String statusLabel() {
            if (status == null || status.isBlank()) {
                return "";
            }
            return status.substring(0, 1).toUpperCase(Locale.ROOT) + status.substring(1).toLowerCase(Locale.ROOT);
        }
    }

    public record CreateEmergencyInterventionPlanCommand(
            long studentId,
            long schoolId,
            LocalDate developedOn,
            boolean parentConsulted,
            boolean medicalReviewCompleted,
            String planSummary,
            String status) {}

    public record SeclusionRestraintDeskMetrics(
            int totalEvents,
            int seclusionCount,
            int restraintCount,
            int prohibitedEscalationsCount,
            int overdueWrittenReportsCount,
            int eipRequiredEventsCount,
            int activeEipCount) {}

    public record SeclusionRestraintDeskView(
            boolean canView,
            boolean canManage,
            boolean districtWideView,
            SeclusionRestraintDeskMetrics metrics,
            List<SeclusionRestraintEvent> events,
            List<EmergencyInterventionPlan> plans) {}

    public record StaffObserverOption(long id, String displayName, String email) {}

    public record AnnualDisaggregatedRow(
            long schoolId,
            String schoolName,
            String subgroupCategory,
            String subgroupValue,
            int totalEvents,
            int seclusionEvents,
            int restraintEvents,
            int uniqueStudents,
            int prohibitedFlaggedCount) {}
}
