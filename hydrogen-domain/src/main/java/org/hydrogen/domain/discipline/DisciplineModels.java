package org.hydrogen.domain.discipline;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** Immutable domain models for the Discipline &amp; Behavior module. */
public final class DisciplineModels {

    private DisciplineModels() {}

    public record DeskMetrics(
            int totalIncidents,
            int openIncidents,
            BigDecimal totalRemovalDaysYtd,
            int ideaMdrAlertCount,
            int seclusionRestraintCount) {}

    public record IncidentRow(
            long id,
            String incidentNumber,
            long schoolId,
            String schoolName,
            LocalDate occurredOn,
            String occurredTime,
            String locationCode,
            String behaviorCode,
            String severity,
            boolean seclusionUsed,
            boolean restraintUsed,
            String status,
            String summary,
            int participantCount,
            BigDecimal totalRemovalDays,
            boolean ideaMdrRequired) {

        public String behaviorLabel() {
            return DisciplineTaxonomy.label(DisciplineTaxonomy.BEHAVIORS, behaviorCode);
        }

        public String locationLabel() {
            return DisciplineTaxonomy.label(DisciplineTaxonomy.LOCATIONS, locationCode);
        }

        public String severityLabel() {
            return DisciplineTaxonomy.label(DisciplineTaxonomy.SEVERITIES, severity);
        }

        public String statusLabel() {
            return DisciplineTaxonomy.label(DisciplineTaxonomy.STATUSES, status);
        }
    }

    public record ParticipantRow(
            long id,
            long studentId,
            String sisId,
            String studentDisplayName,
            String gradeLevel,
            String role,
            boolean parentNotified,
            Instant parentNotifiedAt,
            String parentNotificationMethod,
            String notes,
            boolean hasActiveSupportPlan,
            String activePlanType,
            BigDecimal cumulativeRemovalDaysYtd) {

        public String roleLabel() {
            return DisciplineTaxonomy.label(DisciplineTaxonomy.PARTICIPANT_ROLES, role);
        }

        public String notificationMethodLabel() {
            return DisciplineTaxonomy.label(DisciplineTaxonomy.NOTIFICATION_METHODS, parentNotificationMethod);
        }

        public boolean ideaMdrThresholdReached() {
            return hasActiveSupportPlan && cumulativeRemovalDaysYtd.compareTo(DisciplineService.IDEA_MDR_THRESHOLD) >= 0;
        }
    }

    public record ActionRow(
            long id,
            long incidentId,
            long studentId,
            String studentDisplayName,
            String actionType,
            BigDecimal removalDays,
            LocalDate startsOn,
            LocalDate endsOn,
            String restorativePlan,
            boolean ideaMdrRequired,
            LocalDate ideaMdrCompletedOn,
            String decidedByName,
            Instant createdAt) {

        public String actionTypeLabel() {
            return DisciplineTaxonomy.label(DisciplineTaxonomy.ACTION_TYPES, actionType);
        }
    }

    public record IncidentDetail(
            IncidentRow incident,
            String reportedByName,
            List<ParticipantRow> participants,
            List<ActionRow> actions) {}

    public record StudentIncidentEntry(
            long incidentId,
            String incidentNumber,
            LocalDate occurredOn,
            String schoolName,
            String behaviorCode,
            String locationCode,
            String severity,
            String status,
            String participantRole,
            boolean parentNotified,
            boolean seclusionUsed,
            boolean restraintUsed,
            String summary,
            List<ActionRow> actions) {

        public String behaviorLabel() {
            return DisciplineTaxonomy.label(DisciplineTaxonomy.BEHAVIORS, behaviorCode);
        }

        public String locationLabel() {
            return DisciplineTaxonomy.label(DisciplineTaxonomy.LOCATIONS, locationCode);
        }

        public String severityLabel() {
            return DisciplineTaxonomy.label(DisciplineTaxonomy.SEVERITIES, severity);
        }

        public String statusLabel() {
            return DisciplineTaxonomy.label(DisciplineTaxonomy.STATUSES, status);
        }

        public String roleLabel() {
            return DisciplineTaxonomy.label(DisciplineTaxonomy.PARTICIPANT_ROLES, participantRole);
        }
    }

    public record StudentDisciplineSummary(
            long studentId,
            String schoolYearName,
            BigDecimal cumulativeRemovalDaysYtd,
            boolean hasActiveSupportPlan,
            String activePlanType,
            boolean ideaMdrThresholdReached,
            boolean approachingMdrThreshold,
            int openMdrCount,
            List<StudentIncidentEntry> incidents) {}

    public record CreateIncidentRequest(
            long schoolId,
            LocalDate occurredOn,
            String occurredTime,
            String locationCode,
            String behaviorCode,
            String severity,
            boolean seclusionUsed,
            boolean restraintUsed,
            String summary,
            long primaryStudentId,
            String participantRole,
            String participantNotes) {}

    public record AddActionRequest(
            long incidentId,
            long studentId,
            String actionType,
            BigDecimal removalDays,
            LocalDate startsOn,
            LocalDate endsOn,
            String restorativePlan) {}

    public record StudentOption(long id, String sisId, String displayName, String gradeLevel, long schoolId, String schoolName) {}
}
