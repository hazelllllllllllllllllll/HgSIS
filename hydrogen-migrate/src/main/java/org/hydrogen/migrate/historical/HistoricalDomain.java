package org.hydrogen.migrate.historical;

import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Canonical historical migration domains supported by the {@code V094} staging, validation, and cutover ETL
 * framework.
 *
 * <p>Each constant defines a stable snake-case {@link #code()} stored in {@code dbo.migration_cutover_batches.domain_kind},
 * a human-readable {@link #displayName()}, and the primary target table name.
 */
public enum HistoricalDomain {

    ATTENDANCE_DAILY(
            "attendance_daily",
            "Historical Daily Attendance",
            "dbo.daily_attendances"),
    ATTENDANCE_PERIOD(
            "attendance_period",
            "Historical Period Attendance",
            "dbo.attendance_records"),
    TRANSCRIPT_HISTORY(
            "transcript_history",
            "Historical Transcript Entries",
            "dbo.transcript_entries"),
    TERM_MARKS(
            "term_marks",
            "Historical Term Marks",
            "dbo.term_marks"),
    DISCIPLINE(
            "discipline",
            "Historical Discipline Incidents & Actions",
            "dbo.discipline_incidents"),
    HEALTH_IMMUNIZATION(
            "health_immunization",
            "Historical Health Immunizations & Waivers",
            "dbo.health_immunization_doses"),
    HEALTH_ALERT(
            "health_alert",
            "Historical Tier-1 Health Alerts",
            "dbo.health_alerts"),
    ASSESSMENT(
            "assessment",
            "Longitudinal Student Assessments",
            "dbo.student_assessments"),
    SPED_PLAN(
            "sped_plan",
            "Historical IEP & 504 Support Plans",
            "dbo.support_plans"),
    SPED_SERVICE_MINUTES(
            "sped_service_minutes",
            "Historical SPED Service Minutes",
            "dbo.plan_service_minutes");

    private final String code;
    private final String displayName;
    private final String primaryTargetTable;

    HistoricalDomain(String code, String displayName, String primaryTargetTable) {
        this.code = code;
        this.displayName = displayName;
        this.primaryTargetTable = primaryTargetTable;
    }

    /** Lower-case snake_case identifier stored in {@code dbo.migration_cutover_batches.domain_kind}. */
    public String code() {
        return code;
    }

    /** Human-readable label for CLI and cutover workbench displays. */
    public String displayName() {
        return displayName;
    }

    /** Primary SQL Server destination table for this domain. */
    public String primaryTargetTable() {
        return primaryTargetTable;
    }

    /**
     * Resolves a domain from either its snake_case {@link #code()} or its enum {@link #name()}, ignoring
     * surrounding whitespace and case.
     *
     * @throws IllegalArgumentException if {@code code} is blank or unrecognized
     */
    public static HistoricalDomain fromCode(String code) {
        return findByCode(code)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Unknown historical migration domain: '" + (code == null ? "" : code.strip()) + "'"));
    }

    /**
     * Looks up a domain by {@link #code()} or {@link #name()}, returning empty if null, blank, or unknown.
     */
    public static Optional<HistoricalDomain> findByCode(String code) {
        if (code == null) {
            return Optional.empty();
        }
        String normalized = code.strip().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            return Optional.empty();
        }
        String underscored = normalized.replace('-', '_');
        for (HistoricalDomain candidate : values()) {
            if (candidate.code.equals(underscored)
                    || candidate.name().toLowerCase(Locale.ROOT).equals(underscored)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    /** Returns true if {@code code} maps to a known {@link HistoricalDomain}. */
    public static boolean isKnownCode(String code) {
        return findByCode(code).isPresent();
    }

    /** Validates that {@code domain} is non-null and returns it. */
    public static HistoricalDomain requireDomain(HistoricalDomain domain) {
        return Objects.requireNonNull(domain, "domain");
    }
}
