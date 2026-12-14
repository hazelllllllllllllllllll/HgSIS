package org.hydrogen.domain.counseling;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.domain.counseling.CounselingModels.StaffOption;
import org.hydrogen.domain.counseling.CounselingModels.SupportReferralRecord;
import org.hydrogen.spi.counseling.CounselingCompliancePack;

/**
 * Immutable domain models for Counseling Phase 2: Explainable ABC Early Warning System (EWS),
 * MTSS / RTI Tier 2-3 Interventions, Michigan Read by Grade Three IRIP ({@code MCL 380.1280f}),
 * server-rendered flat SVG trend charts, Delivery Fidelity logs, Child Find evidence snapshots,
 * multilingual family print notices, and FERPA Age-18-gated Portal IRIP cards.
 */
public final class CounselingPhase2Models {

    private CounselingPhase2Models() {}

    // ---- Validation constants ---------------------------------------------------------------------------

    public static final Set<String> VALID_RISK_TIERS = Set.of("on_track", "watch", "moderate", "high_risk");
    public static final Set<String> VALID_REVIEW_STATUSES = Set.of("unreviewed", "monitoring", "intervening", "resolved");
    public static final Set<String> VALID_MTSS_TIERS = Set.of("tier_2", "tier_3");
    public static final Set<String> VALID_MTSS_DOMAINS = Set.of(
            "reading_irip",
            "reading_general",
            "math",
            "behavior_cico",
            "attendance_support",
            "credit_recovery",
            "social_emotional");
    public static final Set<String> VALID_MTSS_STATUSES = Set.of(
            "draft", "active", "met_goal", "escalated", "discontinued");
    public static final Set<String> VALID_IRIP_FOCUS_AREAS = Set.of(
            "phonemic_awareness", "phonics", "fluency", "vocabulary", "comprehension");
    public static final Set<String> VALID_STAFF_ROLES = Set.of(
            "lead_interventionist", "co_interventionist", "counselor", "classroom_teacher", "social_worker");
    public static final Set<String> VALID_FIDELITY_ATTENDANCE = Set.of(
            "present", "absent", "tardy", "session_cancelled");

    // ---- Early Warning System (ABC) models --------------------------------------------------------------

    public record EwsThresholdConfig(
            Long id,
            Long schoolId,
            long schoolYearId,
            int chronicAbsenceHighBps,
            int chronicAbsenceModBps,
            int unexcusedStreakDays,
            int tardyCount20d,
            int behaviorMajorHigh,
            BigDecimal behaviorRemovalDaysHigh,
            int failingCoursesHigh,
            int failingCoursesMod,
            BigDecimal gpaDropThreshold,
            Instant updatedAt) {

        public static EwsThresholdConfig defaults(Long schoolId, long schoolYearId) {
            CounselingCompliancePack.EwsThresholdConfig spi = CounselingCompliancePack.EwsThresholdConfig.defaults();
            return new EwsThresholdConfig(
                    null,
                    schoolId,
                    schoolYearId,
                    spi.chronicAbsenceHighBps(),
                    spi.chronicAbsenceModBps(),
                    spi.unexcusedStreakDays(),
                    spi.tardyCount20d(),
                    spi.behaviorMajorHigh(),
                    spi.behaviorRemovalDaysHigh(),
                    spi.failingCoursesHigh(),
                    spi.failingCoursesMod(),
                    spi.gpaDropThreshold(),
                    null);
        }

        public CounselingCompliancePack.EwsThresholdConfig toSpiConfig() {
            return new CounselingCompliancePack.EwsThresholdConfig(
                    chronicAbsenceHighBps,
                    chronicAbsenceModBps,
                    unexcusedStreakDays,
                    tardyCount20d,
                    behaviorMajorHigh,
                    behaviorRemovalDaysHigh,
                    failingCoursesHigh,
                    failingCoursesMod,
                    gpaDropThreshold);
        }

        public String chronicAbsenceHighPct() {
            return formatBpsPercent(chronicAbsenceHighBps);
        }

        public String chronicAbsenceModPct() {
            return formatBpsPercent(chronicAbsenceModBps);
        }
    }

    public record SaveEwsThresholdsRequest(
            Long schoolId,
            Long schoolYearId,
            int chronicAbsenceHighBps,
            int chronicAbsenceModBps,
            int unexcusedStreakDays,
            int tardyCount20d,
            int behaviorMajorHigh,
            BigDecimal behaviorRemovalDaysHigh,
            int failingCoursesHigh,
            int failingCoursesMod,
            BigDecimal gpaDropThreshold) {}

    public record EwsStudentRiskRow(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            long schoolYearId,
            String riskTier,
            String attendanceTier,
            String behaviorTier,
            String courseTier,
            int absenceRateBps,
            int unexcusedStreakDays,
            int tardies20d,
            int majorIncidentCount,
            int minorIncidentCount,
            BigDecimal removalDaysYtd,
            boolean mdrProximityWarning,
            int failingCourseCount,
            BigDecimal currentGpa,
            BigDecimal priorGpa,
            String mmcStatus,
            String reviewStatus,
            String reviewedByName,
            Instant reviewedAt,
            String reviewNote,
            Instant computedAt,
            List<String> reasons) {

        public EwsStudentRiskRow {
            removalDaysYtd = removalDaysYtd == null ? new BigDecimal("0.00") : removalDaysYtd;
            reasons = reasons == null ? List.of() : List.copyOf(reasons);
        }

        public String absencePercentLabel() {
            return formatBpsPercent(absenceRateBps);
        }

        public String riskTierLabel() {
            return tierLabel(riskTier);
        }

        public String attendanceTierLabel() {
            return tierLabel(attendanceTier);
        }

        public String behaviorTierLabel() {
            return tierLabel(behaviorTier);
        }

        public String courseTierLabel() {
            return tierLabel(courseTier);
        }

        public String reviewStatusLabel() {
            return switch (reviewStatus == null ? "" : reviewStatus) {
                case "monitoring" -> "Monitoring";
                case "intervening" -> "Intervening";
                case "resolved" -> "Resolved";
                default -> "Unreviewed";
            };
        }
    }

    public record EwsDashboardView(
            long schoolYearId,
            String schoolYearName,
            int highRiskCount,
            int moderateCount,
            int watchCount,
            int onTrackCount,
            int unreviewedHighRiskCount,
            int interveningCount,
            Instant latestComputedAt,
            boolean staleOver36Hours,
            long staleHours,
            EwsThresholdConfig activeThresholds,
            List<EwsStudentRiskRow> rows) {

        public EwsDashboardView {
            rows = rows == null ? List.of() : List.copyOf(rows);
        }
    }

    public record EwsAttendanceAbsenceItem(
            LocalDate attendanceDate,
            String dailyStatus,
            BigDecimal attendanceRatio) {}

    public record EwsBehaviorIncidentItem(
            long incidentId,
            String incidentNumber,
            LocalDate occurredOn,
            String behaviorCode,
            String severity,
            String actionType,
            BigDecimal removalDays) {}

    public record EwsFailingCourseItem(
            long sectionId,
            String courseCode,
            String courseTitle,
            String teacherName,
            BigDecimal percentage,
            String letterGrade) {}

    public record EwsStudentEvidenceView(
            long studentId,
            String sisId,
            String displayName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            long schoolYearId,
            String schoolYearName,
            EwsStudentRiskRow risk,
            EwsThresholdConfig thresholds,
            boolean hasActiveIepOr504,
            BigDecimal earnedCredits,
            List<EwsAttendanceAbsenceItem> recentAbsences,
            List<EwsBehaviorIncidentItem> behaviorIncidents,
            List<EwsFailingCourseItem> failingCourses,
            int activeMtssPlanCount) {

        public EwsStudentEvidenceView {
            recentAbsences = recentAbsences == null ? List.of() : List.copyOf(recentAbsences);
            behaviorIncidents = behaviorIncidents == null ? List.of() : List.copyOf(behaviorIncidents);
            failingCourses = failingCourses == null ? List.of() : List.copyOf(failingCourses);
        }

        public BigDecimal gpaDelta() {
            if (risk == null || risk.currentGpa() == null || risk.priorGpa() == null) {
                return null;
            }
            return risk.currentGpa().subtract(risk.priorGpa()).setScale(3, RoundingMode.HALF_UP);
        }
    }

    // ---- MTSS / RTI Tier 2-3 & Michigan Read by Grade Three IRIP models ---------------------------------

    public record MtssPlanSummary(
            long planId,
            long studentId,
            String sisId,
            String studentDisplayName,
            String gradeLevel,
            long schoolId,
            String schoolName,
            long schoolYearId,
            String tier,
            String domain,
            String status,
            String goalStatement,
            String strategySummary,
            String classroomSupportsSummary,
            boolean appliesToHostSchools,
            String metricName,
            String metricUnit,
            BigDecimal baselineScore,
            BigDecimal targetScore,
            int monitoringCadenceDays,
            LocalDate startsOn,
            LocalDate targetEndOn,
            LocalDate iripIdentifiedOn,
            LocalDate iripDeadlineOn,
            LocalDate iripParentNotifiedOn,
            boolean iripReadAtHomeProvided,
            String iripFocusArea,
            long leadUserId,
            String leadStaffName,
            LocalDate latestProbeDate,
            BigDecimal latestProbeScore,
            String latestTrendStatus,
            int probeCount,
            boolean probeOverdue,
            long daysSinceLastProbe,
            boolean iripDeadlineUrgent,
            Long iripDaysRemaining,
            BigDecimal fidelityDeliveryPct) {

        public boolean isIrip() {
            return "reading_irip".equals(domain);
        }

        public String tierLabel() {
            return "tier_3".equals(tier) ? "Tier 3" : "Tier 2";
        }

        public String domainLabel() {
            return formatDomainLabel(domain);
        }

        public String statusLabel() {
            return switch (status == null ? "" : status) {
                case "draft" -> "Draft";
                case "met_goal" -> "Goal met";
                case "escalated" -> "Escalated";
                case "discontinued" -> "Discontinued";
                default -> "Active";
            };
        }

        public String focusAreaLabel() {
            return formatFocusAreaLabel(iripFocusArea);
        }

        public String latestTrendLabel() {
            return formatTrendLabel(latestTrendStatus);
        }
    }

    public record MtssWorkbenchView(
            long schoolYearId,
            String schoolYearName,
            int activeTier2Count,
            int activeTier3Count,
            int overdueChecksCount,
            int iripUrgentCount,
            BigDecimal meanFidelityPct,
            List<MtssPlanSummary> plans) {

        public MtssWorkbenchView {
            plans = plans == null ? List.of() : List.copyOf(plans);
        }
    }

    public record CreateMtssPlanRequest(
            long studentId,
            String tier,
            String domain,
            String goalStatement,
            String strategySummary,
            String classroomSupportsSummary,
            boolean appliesToHostSchools,
            String metricName,
            String metricUnit,
            BigDecimal baselineScore,
            BigDecimal targetScore,
            int monitoringCadenceDays,
            LocalDate startsOn,
            LocalDate targetEndOn,
            LocalDate iripIdentifiedOn,
            LocalDate iripParentNotifiedOn,
            boolean iripReadAtHomeProvided,
            String iripFocusArea,
            Long leadUserId) {}

    public record UpdateMtssPlanRequest(
            String tier,
            String status,
            String goalStatement,
            String strategySummary,
            String classroomSupportsSummary,
            boolean appliesToHostSchools,
            String metricName,
            String metricUnit,
            BigDecimal baselineScore,
            BigDecimal targetScore,
            int monitoringCadenceDays,
            LocalDate targetEndOn,
            LocalDate iripIdentifiedOn,
            LocalDate iripParentNotifiedOn,
            boolean iripReadAtHomeProvided,
            String iripFocusArea) {}

    public record MtssStaffAssignment(
            long id,
            long planId,
            long userId,
            String staffName,
            String staffRole,
            boolean active) {

        public String staffRoleLabel() {
            return switch (staffRole == null ? "" : staffRole) {
                case "lead_interventionist" -> "Lead interventionist";
                case "co_interventionist" -> "Co-interventionist";
                case "counselor" -> "Counselor";
                case "classroom_teacher" -> "Classroom teacher";
                case "social_worker" -> "Social worker";
                default -> staffRole;
            };
        }
    }

    public record ProgressProbeRow(
            long id,
            long planId,
            long studentId,
            LocalDate recordedOn,
            BigDecimal scoreValue,
            BigDecimal targetAimlineValue,
            String trendStatus,
            String observationNote,
            String recordedByName,
            Instant createdAt) {

        public String trendLabel() {
            return formatTrendLabel(trendStatus);
        }
    }

    public record RecordProbeRequest(
            LocalDate recordedOn,
            BigDecimal scoreValue,
            String observationNote) {}

    /** One Y-axis horizontal gridline in the server-rendered flat SVG chart. */
    public record SvgGridLine(int y, String label) {}

    /** One probe data point plotted as a 6x6 flat square (zero circles, zero inline styles). */
    public record SvgChartPoint(
            int x,
            int y,
            int rectX,
            int rectY,
            LocalDate recordedOn,
            BigDecimal scoreValue,
            BigDecimal targetAimlineValue,
            String trendStatus,
            String cssModifier) {}

    /** Pure server-rendered SVG coordinate model (viewBox 0 0 640 240, zero JS, zero inline style). */
    public record SvgTrendChartModel(
            boolean hasData,
            String titleText,
            String descText,
            String metricUnit,
            BigDecimal baselineScore,
            BigDecimal targetScore,
            String startDateLabel,
            String endDateLabel,
            boolean hasAimline,
            int aimX1,
            int aimY1,
            int aimX2,
            int aimY2,
            String polylinePoints,
            List<SvgGridLine> gridLines,
            List<SvgChartPoint> points) {

        public SvgTrendChartModel {
            gridLines = gridLines == null ? List.of() : List.copyOf(gridLines);
            points = points == null ? List.of() : List.copyOf(points);
        }
    }

    public record FidelitySessionRow(
            long id,
            long planId,
            long studentId,
            LocalDate sessionDate,
            int plannedMinutes,
            int deliveredMinutes,
            String studentAttendance,
            boolean fidelityMet,
            String providerName,
            String notes) {

        public String attendanceLabel() {
            return switch (studentAttendance == null ? "" : studentAttendance) {
                case "present" -> "Present";
                case "absent" -> "Absent";
                case "tardy" -> "Tardy";
                case "session_cancelled" -> "Session cancelled";
                default -> studentAttendance;
            };
        }
    }

    public record LogFidelityRequest(
            LocalDate sessionDate,
            int plannedMinutes,
            int deliveredMinutes,
            String studentAttendance,
            boolean fidelityMet,
            String notes) {}

    public record MtssPlanDetail(
            MtssPlanSummary plan,
            List<ProgressProbeRow> probes,
            SvgTrendChartModel trendChart,
            List<FidelitySessionRow> fidelityLogs,
            int totalPlannedMinutes,
            int totalDeliveredMinutes,
            BigDecimal fidelityDeliveryPct,
            long weeksInTier,
            List<MtssStaffAssignment> team,
            List<StaffOption> availableStaff,
            List<SupportReferralRecord> recentReferrals,
            boolean iripEligibleGrade) {

        public MtssPlanDetail {
            probes = probes == null ? List.of() : List.copyOf(probes);
            fidelityLogs = fidelityLogs == null ? List.of() : List.copyOf(fidelityLogs);
            team = team == null ? List.of() : List.copyOf(team);
            availableStaff = availableStaff == null ? List.of() : List.copyOf(availableStaff);
            recentReferrals = recentReferrals == null ? List.of() : List.copyOf(recentReferrals);
        }
    }

    public record ChildFindSnapshotResult(
            long referralId,
            long studentId,
            long planId,
            String referralType,
            String status,
            String mtssEvidenceJson,
            Instant submittedAt) {}

    public record IripPrintView(
            long planId,
            long studentId,
            String districtName,
            String schoolName,
            String schoolYearName,
            String studentDisplayName,
            String sisId,
            String gradeLevel,
            String lang,
            boolean rtl,
            LocalDate identifiedOn,
            LocalDate deadlineOn,
            LocalDate parentNotifiedOn,
            boolean readAtHomeProvided,
            String focusAreaCode,
            String focusAreaLabel,
            String goalStatement,
            String strategySummary,
            String metricName,
            String metricUnit,
            BigDecimal baselineScore,
            BigDecimal targetScore,
            int monitoringCadenceDays,
            String leadStaffName,
            Map<String, String> labels) {

        public IripPrintView {
            labels = labels == null ? Map.of() : Map.copyOf(labels);
        }

        public String t(String key) {
            return labels.getOrDefault(key, key);
        }
    }

    /** Parent / Student Portal read-only IRIP and support goals summary (FERPA Age-18 gated). */
    public record PortalIripCardItem(
            long planId,
            String domain,
            String tier,
            boolean irip,
            String title,
            String focusAreaLabel,
            String goalStatement,
            boolean readAtHomeProvided,
            LocalDate parentNotifiedOn,
            LocalDate latestProbeDate,
            String latestTrendLabel,
            int monitoringCadenceDays) {}

    public record PortalIripCardView(
            boolean moduleEnabled,
            long studentId,
            String schoolYearName,
            List<PortalIripCardItem> items) {

        public PortalIripCardView {
            items = items == null ? List.of() : List.copyOf(items);
        }

        public static PortalIripCardView disabled(long studentId) {
            return new PortalIripCardView(false, studentId, "", List.of());
        }
    }

    // ---- Shared formatting helpers ----------------------------------------------------------------------

    public static String formatBpsPercent(int bps) {
        return BigDecimal.valueOf(bps, 2).setScale(1, RoundingMode.HALF_UP).toPlainString() + "%";
    }

    public static String tierLabel(String tier) {
        return switch (tier == null ? "" : tier) {
            case "high_risk" -> "High risk";
            case "moderate" -> "Moderate";
            case "watch" -> "Watch";
            default -> "On track";
        };
    }

    public static String formatDomainLabel(String domain) {
        return switch (domain == null ? "" : domain) {
            case "reading_irip" -> "Reading - IRIP (K-3)";
            case "reading_general" -> "Reading (4-12)";
            case "math" -> "Math";
            case "behavior_cico" -> "Behavior - CICO";
            case "attendance_support" -> "Attendance support";
            case "credit_recovery" -> "Credit recovery";
            case "social_emotional" -> "Social-emotional";
            default -> domain == null ? "" : domain;
        };
    }

    public static String formatFocusAreaLabel(String focusArea) {
        if (focusArea == null || focusArea.isBlank()) {
            return "General literacy";
        }
        return switch (focusArea) {
            case "phonemic_awareness" -> "Phonemic awareness";
            case "phonics" -> "Phonics";
            case "fluency" -> "Fluency";
            case "vocabulary" -> "Vocabulary";
            case "comprehension" -> "Comprehension";
            default -> focusArea;
        };
    }

    public static String formatTrendLabel(String trendStatus) {
        if (trendStatus == null || trendStatus.isBlank()) {
            return "No probes yet";
        }
        return switch (trendStatus) {
            case "above_aimline" -> "Above aimline";
            case "on_aimline" -> "On aimline";
            case "below_aimline" -> "Below aimline";
            case "flat" -> "Flat";
            default -> trendStatus;
        };
    }
}
