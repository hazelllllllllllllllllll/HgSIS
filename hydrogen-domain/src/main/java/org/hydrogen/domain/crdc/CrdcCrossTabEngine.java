package org.hydrogen.domain.crdc;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.hydrogen.domain.crdc.CrdcModels.CrdcCell;
import org.hydrogen.domain.crdc.CrdcModels.CrdcColumnTotal;
import org.hydrogen.domain.crdc.CrdcModels.CrdcCrossTabPack;
import org.hydrogen.domain.crdc.CrdcModels.CrdcMatrixRow;
import org.hydrogen.domain.crdc.CrdcModels.CrdcMetricTable;
import org.hydrogen.domain.crdc.CrdcModels.CrdcModule;
import org.hydrogen.domain.crdc.CrdcModels.CrdcModuleTable;
import org.hydrogen.domain.crdc.CrdcModels.CrdcValidationException;
import org.hydrogen.domain.crdc.CrdcModels.DemographicStratum;
import org.hydrogen.domain.crdc.CrdcModels.FederalRaceEthnicity;
import org.hydrogen.domain.crdc.CrdcModels.FederalSex;
import org.hydrogen.domain.crdc.CrdcModels.StudentDemographicProfile;
import org.hydrogen.domain.crdc.CrdcModels.SuppressionStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * SQL Server read-only cross-tabulation engine for all 5 Biennial Federal CRDC modules:
 * <ol>
 *   <li>Fall &amp; Year Enrollment ({@code dbo.enrollments} + {@code dbo.students})</li>
 *   <li>AP / IB / Dual Enrollment ({@code dbo.courses.gpa_weight_tier} + {@code dbo.sections} + {@code dbo.student_schedules})</li>
 *   <li>Chronic Absenteeism ({@code dbo.daily_attendances}: &gt;= 15 absent days and &gt;= 10% absence rate)</li>
 *   <li>Discipline ({@code V014} {@code dbo.discipline_actions} + {@code dbo.discipline_incidents})</li>
 *   <li>Seclusion &amp; Restraint ({@code V068} {@code dbo.seclusion_restraint_events})</li>
 * </ol>
 *
 * <p>Every metric is partitioned cleanly across all 24 {@code sex [M/F/X] x IDEA x EL x Section 504}
 * strata rows and all 7 official federal race/ethnicity columns using authoritative flags from
 * {@code dbo.support_plans} ({@code iep}, {@code plan_504}) and {@code dbo.student_el_profiles}
 * ({@code el_status = 'active_el'}).
 */
public class CrdcCrossTabEngine {

    private static final int SQL_IN_BATCH_SIZE = 500;
    private static final BigDecimal FIFTEEN_DAYS = new BigDecimal("15.00");
    private static final BigDecimal TEN = BigDecimal.TEN;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final List<String> HISPANIC_KEYS = List.of(
            "hispanic_latino", "hispanic_or_latino", "hispanic", "is_hispanic");

    private static final List<String> RACE_TEXT_KEYS = List.of(
            "crdc_race_ethnicity",
            "federal_race_ethnicity",
            "race_ethnicity",
            "race_ethnicity_code",
            "race_code",
            "race",
            "ethnicity_code",
            "ethnicity",
            "ethnic_code");

    private static final List<String> RACE_ARRAY_KEYS = List.of("races", "race_codes");

    private static final Map<DemographicStratum, Integer> STRATUM_INDEX = buildStratumIndex();

    /** Resolved federal race/ethnicity plus whether the student's JSON explicitly carried race/ethnicity metadata. */
    public record RaceResolution(FederalRaceEthnicity raceEthnicity, boolean explicit) {}

    /**
     * Computes an unsuppressed 5-module CRDC cross-tabulation pack for the target school year and scope.
     *
     * @param ds district database {@link DataSource}
     * @param schoolYearId target {@code dbo.school_years.id}
     * @param crdcCycleCode biennial cycle label (for example {@code "2025-26"})
     * @param schoolId optional single {@code dbo.schools.id} ({@code null} = district-wide)
     * @param allowedSchoolIds optional school restriction when caller is school-scoped ({@code null} = unrestricted)
     * @param suppressionThreshold configured threshold recorded in pack metadata (suppression itself is applied by {@link CrdcSuppressionEngine})
     */
    public CrdcCrossTabPack computeRawCrossTab(
            DataSource ds,
            long schoolYearId,
            String crdcCycleCode,
            Long schoolId,
            Set<Long> allowedSchoolIds,
            int suppressionThreshold) {
        Objects.requireNonNull(ds, "ds");
        if (schoolYearId <= 0) {
            throw new CrdcValidationException("A valid school year ID is required.");
        }
        String cycle = crdcCycleCode == null ? "" : crdcCycleCode.trim();
        if (cycle.isEmpty() || cycle.length() > 16) {
            throw new CrdcValidationException("CRDC cycle code must be 1 to 16 characters (for example '2025-26').");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        SchoolYearWindow year = loadSchoolYear(jdbc, schoolYearId);
        String schoolName = schoolId == null ? null : loadSchoolName(jdbc, schoolId);
        Set<Long> scopeSchoolIds = resolveEffectiveSchoolIds(schoolId, allowedSchoolIds);

        // Execute all 5 SQL Server module reads.
        EnrollmentData enrollment = loadEnrollmentData(jdbc, year, scopeSchoolIds);
        AdvancedCourseData advanced = loadAdvancedCourseData(jdbc, year.id(), scopeSchoolIds);
        ChronicAbsenceData chronic = loadChronicAbsenceData(jdbc, year, scopeSchoolIds);
        DisciplineData discipline = loadDisciplineData(jdbc, year.id(), scopeSchoolIds);
        SeclusionRestraintData seclusion = loadSeclusionRestraintData(jdbc, year, scopeSchoolIds);

        // Union all observed student IDs across all 5 modules so no student is ever dropped.
        Set<Long> allStudentIds = new LinkedHashSet<>();
        allStudentIds.addAll(enrollment.yearStudents());
        allStudentIds.addAll(enrollment.fallStudents());
        allStudentIds.addAll(advanced.allStudents());
        allStudentIds.addAll(chronic.allStudents());
        allStudentIds.addAll(discipline.allStudents());
        allStudentIds.addAll(seclusion.allStudents());

        Map<Long, StudentDemographicProfile> profiles = loadStudentProfiles(jdbc, year.id(), allStudentIds);
        int unmappedRaceCount = 0;
        for (StudentDemographicProfile profile : profiles.values()) {
            if (!profile.raceExplicit()) {
                unmappedRaceCount++;
            }
        }

        List<CrdcModuleTable> modules = List.of(
                buildEnrollmentModule(enrollment, profiles),
                buildAdvancedCourseModule(advanced, profiles),
                buildChronicAbsenceModule(chronic, profiles),
                buildDisciplineModule(discipline, profiles),
                buildSeclusionRestraintModule(seclusion, profiles));

        return new CrdcCrossTabPack(
                year.id(),
                year.name(),
                cycle,
                schoolId,
                schoolName,
                suppressionThreshold,
                profiles.size(),
                unmappedRaceCount,
                modules,
                0,
                0,
                0);
    }

    // ---- Module 1: Fall & Year Enrollment -----------------------------------------------------------------

    private record EnrollmentData(Set<Long> fallStudents, Set<Long> yearStudents) {}

    private EnrollmentData loadEnrollmentData(JdbcClient jdbc, SchoolYearWindow year, Set<Long> schoolIds) {
        LocalDate oct1 = LocalDate.of(year.startsOn().getYear(), 10, 1);
        LocalDate fallSnapshotDate = (oct1.isBefore(year.startsOn()) || oct1.isAfter(year.endsOn()))
                ? year.startsOn()
                : oct1;

        StringBuilder sql = new StringBuilder("""
                SELECT e.student_id, e.start_date, e.end_date
                FROM dbo.enrollments AS e
                WHERE (
                    e.school_year_id = ?
                    OR (
                        e.school_year_id IS NULL
                        AND e.start_date <= ?
                        AND (e.end_date IS NULL OR e.end_date >= ?)
                    )
                )
                """);
        List<Object> params = new ArrayList<>();
        params.add(year.id());
        params.add(Date.valueOf(year.endsOn()));
        params.add(Date.valueOf(year.startsOn()));
        appendSchoolFilter(sql, params, "e.school_id", schoolIds);

        Set<Long> fallStudents = new LinkedHashSet<>();
        Set<Long> yearStudents = new LinkedHashSet<>();

        record Row(long studentId, LocalDate startDate, LocalDate endDate) {}
        List<Row> rows = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new Row(
                        rs.getLong("student_id"),
                        toLocalDate(rs.getDate("start_date")),
                        toLocalDate(rs.getDate("end_date"))))
                .list();

        for (Row row : rows) {
            yearStudents.add(row.studentId());
            boolean activeOnFall = (row.startDate() == null || !row.startDate().isAfter(fallSnapshotDate))
                    && (row.endDate() == null || !row.endDate().isBefore(fallSnapshotDate));
            if (activeOnFall) {
                fallStudents.add(row.studentId());
            }
        }
        return new EnrollmentData(fallStudents, yearStudents);
    }

    private CrdcModuleTable buildEnrollmentModule(
            EnrollmentData data, Map<Long, StudentDemographicProfile> profiles) {
        CrdcMetricTable fallTable = buildUnitMetricTable(
                CrdcModule.ENROLLMENT,
                "fall_enrollment",
                "Fall Snapshot Enrollment (Oct 1)",
                data.fallStudents(),
                profiles);
        CrdcMetricTable yearTable = buildUnitMetricTable(
                CrdcModule.ENROLLMENT,
                "year_enrollment",
                "Cumulative School-Year Enrollment",
                data.yearStudents(),
                profiles);
        return new CrdcModuleTable(CrdcModule.ENROLLMENT, List.of(fallTable, yearTable), 0, 0, 0);
    }

    // ---- Module 2: AP / IB / Dual Enrollment --------------------------------------------------------------

    private record AdvancedCourseData(
            Set<Long> apStudents,
            Set<Long> ibStudents,
            Set<Long> dualStudents,
            Set<Long> allStudents) {}

    private AdvancedCourseData loadAdvancedCourseData(JdbcClient jdbc, long schoolYearId, Set<Long> schoolIds) {
        StringBuilder sql = new StringBuilder("""
                SELECT DISTINCT ss.student_id, c.gpa_weight_tier
                FROM dbo.student_schedules AS ss
                JOIN dbo.sections AS sec ON sec.id = ss.section_id
                JOIN dbo.courses AS c ON c.id = sec.course_id
                WHERE sec.school_year_id = ?
                  AND ss.status COLLATE DATABASE_DEFAULT IN (N'active', N'completed')
                  AND c.gpa_weight_tier COLLATE DATABASE_DEFAULT IN (
                      N'advanced_placement', N'ib', N'dual_enrollment'
                  )
                """);
        List<Object> params = new ArrayList<>();
        params.add(schoolYearId);
        appendSchoolFilter(sql, params, "sec.school_id", schoolIds);

        Set<Long> ap = new LinkedHashSet<>();
        Set<Long> ib = new LinkedHashSet<>();
        Set<Long> dual = new LinkedHashSet<>();
        Set<Long> any = new LinkedHashSet<>();

        record Row(long studentId, String tier) {}
        List<Row> rows = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new Row(rs.getLong("student_id"), rs.getString("gpa_weight_tier")))
                .list();

        for (Row row : rows) {
            if (row.tier() == null) {
                continue;
            }
            String tier = row.tier().trim().toLowerCase(Locale.ROOT);
            switch (tier) {
                case "advanced_placement" -> {
                    ap.add(row.studentId());
                    any.add(row.studentId());
                }
                case "ib" -> {
                    ib.add(row.studentId());
                    any.add(row.studentId());
                }
                case "dual_enrollment" -> {
                    dual.add(row.studentId());
                    any.add(row.studentId());
                }
                default -> { /* ignore */ }
            }
        }
        return new AdvancedCourseData(ap, ib, dual, any);
    }

    private CrdcModuleTable buildAdvancedCourseModule(
            AdvancedCourseData data, Map<Long, StudentDemographicProfile> profiles) {
        List<CrdcMetricTable> metrics = List.of(
                buildUnitMetricTable(
                        CrdcModule.AP_IB_DUAL,
                        "ap_students",
                        "Advanced Placement (AP) Enrollment",
                        data.apStudents(),
                        profiles),
                buildUnitMetricTable(
                        CrdcModule.AP_IB_DUAL,
                        "ib_students",
                        "International Baccalaureate (IB) Enrollment",
                        data.ibStudents(),
                        profiles),
                buildUnitMetricTable(
                        CrdcModule.AP_IB_DUAL,
                        "dual_enrollment_students",
                        "Dual Enrollment Coursework",
                        data.dualStudents(),
                        profiles),
                buildUnitMetricTable(
                        CrdcModule.AP_IB_DUAL,
                        "any_advanced_coursework_students",
                        "Any AP / IB / Dual Enrollment (Unduplicated)",
                        data.allStudents(),
                        profiles));
        return new CrdcModuleTable(CrdcModule.AP_IB_DUAL, metrics, 0, 0, 0);
    }

    // ---- Module 3: Chronic Absenteeism --------------------------------------------------------------------

    private record ChronicAbsenceData(
            Set<Long> chronic15Days,
            Set<Long> chronic10Pct,
            Set<Long> chronicBoth,
            Set<Long> allStudents) {}

    private ChronicAbsenceData loadChronicAbsenceData(
            JdbcClient jdbc, SchoolYearWindow year, Set<Long> schoolIds) {
        StringBuilder sql = new StringBuilder("""
                SELECT
                    da.student_id,
                    SUM(CASE
                        WHEN da.daily_status COLLATE DATABASE_DEFAULT IN (N'absent_excused', N'absent_unexcused')
                            THEN CAST(1.00 AS DECIMAL(9,2))
                        WHEN da.daily_status COLLATE DATABASE_DEFAULT = N'half_day_present'
                            THEN CAST(0.50 AS DECIMAL(9,2))
                        ELSE CAST(0.00 AS DECIMAL(9,2))
                    END) AS absent_days,
                    SUM(CASE
                        WHEN da.daily_status COLLATE DATABASE_DEFAULT <> N'not_in_session' THEN 1
                        ELSE 0
                    END) AS membership_days
                FROM dbo.daily_attendances AS da
                WHERE da.attendance_date >= ?
                  AND da.attendance_date <= ?
                """);
        List<Object> params = new ArrayList<>();
        params.add(Date.valueOf(year.startsOn()));
        params.add(Date.valueOf(year.endsOn()));
        appendSchoolFilter(sql, params, "da.home_school_id", schoolIds);
        sql.append(" GROUP BY da.student_id");

        Set<Long> ge15 = new LinkedHashSet<>();
        Set<Long> ge10Pct = new LinkedHashSet<>();
        Set<Long> both = new LinkedHashSet<>();
        Set<Long> all = new LinkedHashSet<>();

        record Row(long studentId, BigDecimal absentDays, int membershipDays) {}
        List<Row> rows = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new Row(
                        rs.getLong("student_id"),
                        rs.getBigDecimal("absent_days"),
                        rs.getInt("membership_days")))
                .list();

        for (Row row : rows) {
            BigDecimal absent = row.absentDays() == null ? BigDecimal.ZERO : row.absentDays();
            boolean isGe15 = absent.compareTo(FIFTEEN_DAYS) >= 0;
            // Exact rational comparison without floating-point rounding: absent / membership >= 1/10 <=> absent * 10 >= membership.
            boolean isGe10Pct = row.membershipDays() > 0
                    && absent.multiply(TEN).compareTo(BigDecimal.valueOf(row.membershipDays())) >= 0;
            if (isGe15) {
                ge15.add(row.studentId());
                all.add(row.studentId());
            }
            if (isGe10Pct) {
                ge10Pct.add(row.studentId());
                all.add(row.studentId());
            }
            if (isGe15 && isGe10Pct) {
                both.add(row.studentId());
            }
        }
        return new ChronicAbsenceData(ge15, ge10Pct, both, all);
    }

    private CrdcModuleTable buildChronicAbsenceModule(
            ChronicAbsenceData data, Map<Long, StudentDemographicProfile> profiles) {
        List<CrdcMetricTable> metrics = List.of(
                buildUnitMetricTable(
                        CrdcModule.CHRONIC_ABSENTEEISM,
                        "chronic_15_plus_days",
                        "Chronically Absent (>= 15 Absent Days)",
                        data.chronic15Days(),
                        profiles),
                buildUnitMetricTable(
                        CrdcModule.CHRONIC_ABSENTEEISM,
                        "chronic_10_plus_pct",
                        "Chronically Absent (>= 10% Absence Rate)",
                        data.chronic10Pct(),
                        profiles),
                buildUnitMetricTable(
                        CrdcModule.CHRONIC_ABSENTEEISM,
                        "chronic_15_days_and_10_pct",
                        "Chronically Absent (>= 15 Days and >= 10% Rate)",
                        data.chronicBoth(),
                        profiles));
        return new CrdcModuleTable(CrdcModule.CHRONIC_ABSENTEEISM, metrics, 0, 0, 0);
    }

    // ---- Module 4: Discipline (V014) ----------------------------------------------------------------------

    private record DisciplineData(
            Set<Long> singleIss,
            Set<Long> multipleIss,
            Set<Long> singleOss,
            Set<Long> multipleOss,
            Set<Long> expulsions,
            Set<Long> lawEnforcementReferrals,
            Set<Long> allStudents) {}

    private DisciplineData loadDisciplineData(JdbcClient jdbc, long schoolYearId, Set<Long> schoolIds) {
        StringBuilder sql = new StringBuilder("""
                SELECT
                    da.student_id,
                    SUM(CASE WHEN da.action_type COLLATE DATABASE_DEFAULT = N'in_school_suspension' THEN 1 ELSE 0 END) AS iss_count,
                    SUM(CASE WHEN da.action_type COLLATE DATABASE_DEFAULT = N'out_of_school_suspension' THEN 1 ELSE 0 END) AS oss_count,
                    SUM(CASE WHEN da.action_type COLLATE DATABASE_DEFAULT = N'expulsion_hearing' THEN 1 ELSE 0 END) AS expulsion_count,
                    SUM(CASE WHEN da.action_type COLLATE DATABASE_DEFAULT = N'law_enforcement_referral' THEN 1 ELSE 0 END) AS le_referral_count
                FROM dbo.discipline_actions AS da
                JOIN dbo.discipline_incidents AS di ON di.id = da.incident_id
                WHERE di.school_year_id = ?
                  AND da.action_type COLLATE DATABASE_DEFAULT IN (
                      N'in_school_suspension',
                      N'out_of_school_suspension',
                      N'expulsion_hearing',
                      N'law_enforcement_referral'
                  )
                """);
        List<Object> params = new ArrayList<>();
        params.add(schoolYearId);
        appendSchoolFilter(sql, params, "di.school_id", schoolIds);
        sql.append(" GROUP BY da.student_id");

        Set<Long> singleIss = new LinkedHashSet<>();
        Set<Long> multipleIss = new LinkedHashSet<>();
        Set<Long> singleOss = new LinkedHashSet<>();
        Set<Long> multipleOss = new LinkedHashSet<>();
        Set<Long> expulsions = new LinkedHashSet<>();
        Set<Long> leReferrals = new LinkedHashSet<>();
        Set<Long> all = new LinkedHashSet<>();

        record Row(long studentId, int iss, int oss, int expulsion, int leReferral) {}
        List<Row> rows = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new Row(
                        rs.getLong("student_id"),
                        rs.getInt("iss_count"),
                        rs.getInt("oss_count"),
                        rs.getInt("expulsion_count"),
                        rs.getInt("le_referral_count")))
                .list();

        for (Row row : rows) {
            if (row.iss() == 1) {
                singleIss.add(row.studentId());
                all.add(row.studentId());
            } else if (row.iss() >= 2) {
                multipleIss.add(row.studentId());
                all.add(row.studentId());
            }
            if (row.oss() == 1) {
                singleOss.add(row.studentId());
                all.add(row.studentId());
            } else if (row.oss() >= 2) {
                multipleOss.add(row.studentId());
                all.add(row.studentId());
            }
            if (row.expulsion() >= 1) {
                expulsions.add(row.studentId());
                all.add(row.studentId());
            }
            if (row.leReferral() >= 1) {
                leReferrals.add(row.studentId());
                all.add(row.studentId());
            }
        }
        return new DisciplineData(singleIss, multipleIss, singleOss, multipleOss, expulsions, leReferrals, all);
    }

    private CrdcModuleTable buildDisciplineModule(
            DisciplineData data, Map<Long, StudentDemographicProfile> profiles) {
        List<CrdcMetricTable> metrics = List.of(
                buildUnitMetricTable(
                        CrdcModule.DISCIPLINE,
                        "single_iss_students",
                        "One In-School Suspension (Single ISS)",
                        data.singleIss(),
                        profiles),
                buildUnitMetricTable(
                        CrdcModule.DISCIPLINE,
                        "multiple_iss_students",
                        "More Than One In-School Suspension (Multiple ISS)",
                        data.multipleIss(),
                        profiles),
                buildUnitMetricTable(
                        CrdcModule.DISCIPLINE,
                        "single_oss_students",
                        "One Out-of-School Suspension (Single OSS)",
                        data.singleOss(),
                        profiles),
                buildUnitMetricTable(
                        CrdcModule.DISCIPLINE,
                        "multiple_oss_students",
                        "More Than One Out-of-School Suspension (Multiple OSS)",
                        data.multipleOss(),
                        profiles),
                buildUnitMetricTable(
                        CrdcModule.DISCIPLINE,
                        "expulsion_students",
                        "Expulsions",
                        data.expulsions(),
                        profiles),
                buildUnitMetricTable(
                        CrdcModule.DISCIPLINE,
                        "law_enforcement_referral_students",
                        "Referrals to Law Enforcement",
                        data.lawEnforcementReferrals(),
                        profiles));
        return new CrdcModuleTable(CrdcModule.DISCIPLINE, metrics, 0, 0, 0);
    }

    // ---- Module 5: Seclusion & Restraint (V068) -----------------------------------------------------------

    private record SeclusionRestraintData(
            Set<Long> seclusionStudents,
            Map<Long, Integer> seclusionInstances,
            Set<Long> restraintStudents,
            Map<Long, Integer> restraintInstances,
            Map<Long, Integer> prohibitedMechanicalInstances,
            Map<Long, Integer> prohibitedProneInstances,
            Map<Long, Integer> prohibitedOtherInstances,
            Set<Long> allStudents) {}

    private SeclusionRestraintData loadSeclusionRestraintData(
            JdbcClient jdbc, SchoolYearWindow year, Set<Long> schoolIds) {
        Instant startUtc = year.startsOn().atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant endExclusiveUtc = year.endsOn().plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();

        StringBuilder sql = new StringBuilder("""
                SELECT
                    sre.student_id,
                    SUM(CASE WHEN sre.event_kind COLLATE DATABASE_DEFAULT = N'emergency_seclusion' THEN 1 ELSE 0 END) AS seclusion_instances,
                    SUM(CASE WHEN sre.event_kind COLLATE DATABASE_DEFAULT = N'emergency_restraint' THEN 1 ELSE 0 END) AS restraint_instances,
                    SUM(CASE WHEN sre.prohibited_practice_kind COLLATE DATABASE_DEFAULT = N'mechanical' THEN 1 ELSE 0 END) AS prohibited_mechanical_instances,
                    SUM(CASE WHEN sre.prohibited_practice_kind COLLATE DATABASE_DEFAULT = N'prone' THEN 1 ELSE 0 END) AS prohibited_prone_instances,
                    SUM(CASE
                        WHEN sre.prohibited_practice_flagged = 1
                         AND (
                             sre.prohibited_practice_kind IS NULL
                             OR sre.prohibited_practice_kind COLLATE DATABASE_DEFAULT NOT IN (N'mechanical', N'prone')
                         )
                        THEN 1 ELSE 0 END) AS prohibited_other_instances
                FROM dbo.seclusion_restraint_events AS sre
                WHERE sre.occurred_at >= ?
                  AND sre.occurred_at < ?
                """);
        List<Object> params = new ArrayList<>();
        params.add(CrdcModels.toUtcTimestamp(startUtc));
        params.add(CrdcModels.toUtcTimestamp(endExclusiveUtc));
        appendSchoolFilter(sql, params, "sre.school_id", schoolIds);
        sql.append(" GROUP BY sre.student_id");

        Set<Long> seclusionStudents = new LinkedHashSet<>();
        Map<Long, Integer> seclusionInstances = new LinkedHashMap<>();
        Set<Long> restraintStudents = new LinkedHashSet<>();
        Map<Long, Integer> restraintInstances = new LinkedHashMap<>();
        Map<Long, Integer> mechanicalInstances = new LinkedHashMap<>();
        Map<Long, Integer> proneInstances = new LinkedHashMap<>();
        Map<Long, Integer> otherProhibited = new LinkedHashMap<>();
        Set<Long> all = new LinkedHashSet<>();

        record Row(long studentId, int sec, int rest, int mech, int prone, int other) {}
        List<Row> rows = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new Row(
                        rs.getLong("student_id"),
                        rs.getInt("seclusion_instances"),
                        rs.getInt("restraint_instances"),
                        rs.getInt("prohibited_mechanical_instances"),
                        rs.getInt("prohibited_prone_instances"),
                        rs.getInt("prohibited_other_instances")))
                .list();

        for (Row row : rows) {
            all.add(row.studentId());
            if (row.sec() > 0) {
                seclusionStudents.add(row.studentId());
                seclusionInstances.put(row.studentId(), row.sec());
            }
            if (row.rest() > 0) {
                restraintStudents.add(row.studentId());
                restraintInstances.put(row.studentId(), row.rest());
            }
            if (row.mech() > 0) {
                mechanicalInstances.put(row.studentId(), row.mech());
            }
            if (row.prone() > 0) {
                proneInstances.put(row.studentId(), row.prone());
            }
            if (row.other() > 0) {
                otherProhibited.put(row.studentId(), row.other());
            }
        }
        return new SeclusionRestraintData(
                seclusionStudents,
                seclusionInstances,
                restraintStudents,
                restraintInstances,
                mechanicalInstances,
                proneInstances,
                otherProhibited,
                all);
    }

    private CrdcModuleTable buildSeclusionRestraintModule(
            SeclusionRestraintData data, Map<Long, StudentDemographicProfile> profiles) {
        List<CrdcMetricTable> metrics = List.of(
                buildUnitMetricTable(
                        CrdcModule.SECLUSION_RESTRAINT,
                        "emergency_seclusion_students",
                        "Emergency Seclusion (Students)",
                        data.seclusionStudents(),
                        profiles),
                buildWeightedMetricTable(
                        CrdcModule.SECLUSION_RESTRAINT,
                        "emergency_seclusion_instances",
                        "Emergency Seclusion (Instances)",
                        data.seclusionInstances(),
                        profiles),
                buildUnitMetricTable(
                        CrdcModule.SECLUSION_RESTRAINT,
                        "physical_restraint_students",
                        "Physical Restraint (Students)",
                        data.restraintStudents(),
                        profiles),
                buildWeightedMetricTable(
                        CrdcModule.SECLUSION_RESTRAINT,
                        "physical_restraint_instances",
                        "Physical Restraint (Instances)",
                        data.restraintInstances(),
                        profiles),
                buildWeightedMetricTable(
                        CrdcModule.SECLUSION_RESTRAINT,
                        "prohibited_mechanical_instances",
                        "Prohibited Mechanical Restraint (Instances)",
                        data.prohibitedMechanicalInstances(),
                        profiles),
                buildWeightedMetricTable(
                        CrdcModule.SECLUSION_RESTRAINT,
                        "prohibited_prone_instances",
                        "Prohibited Prone Restraint (Instances)",
                        data.prohibitedProneInstances(),
                        profiles),
                buildWeightedMetricTable(
                        CrdcModule.SECLUSION_RESTRAINT,
                        "prohibited_other_instances",
                        "Other Prohibited Practice Flagged (Instances)",
                        data.prohibitedOtherInstances(),
                        profiles));
        return new CrdcModuleTable(CrdcModule.SECLUSION_RESTRAINT, metrics, 0, 0, 0);
    }

    // ---- Student Demographics + IDEA / EL / Section 504 Batch Loader --------------------------------------

    private Map<Long, StudentDemographicProfile> loadStudentProfiles(
            JdbcClient jdbc, long schoolYearId, Set<Long> studentIds) {
        if (studentIds.isEmpty()) {
            return Map.of();
        }
        List<Long> idList = new ArrayList<>(studentIds);
        Map<Long, StudentDemographicProfile> profiles = new HashMap<>(idList.size() * 2);

        for (int start = 0; start < idList.size(); start += SQL_IN_BATCH_SIZE) {
            List<Long> chunk = idList.subList(start, Math.min(start + SQL_IN_BATCH_SIZE, idList.size()));
            String placeholders = chunk.stream().map(id -> "?").collect(Collectors.joining(", "));
            String sql = """
                    SELECT
                        st.id,
                        st.gender,
                        st.state_fields_json,
                        CASE WHEN EXISTS (
                            SELECT 1
                            FROM dbo.support_plans AS sp
                            WHERE sp.student_id = st.id
                              AND sp.plan_type COLLATE DATABASE_DEFAULT = N'iep'
                              AND sp.status COLLATE DATABASE_DEFAULT = N'active'
                              AND (sp.school_year_id IS NULL OR sp.school_year_id = ?)
                        ) THEN 1 ELSE 0 END AS is_idea,
                        CASE WHEN EXISTS (
                            SELECT 1
                            FROM dbo.support_plans AS sp
                            WHERE sp.student_id = st.id
                              AND sp.plan_type COLLATE DATABASE_DEFAULT = N'plan_504'
                              AND sp.status COLLATE DATABASE_DEFAULT = N'active'
                              AND (sp.school_year_id IS NULL OR sp.school_year_id = ?)
                        ) THEN 1 ELSE 0 END AS is_section_504,
                        CASE WHEN EXISTS (
                            SELECT 1
                            FROM dbo.student_el_profiles AS el
                            WHERE el.student_id = st.id
                              AND el.el_status COLLATE DATABASE_DEFAULT = N'active_el'
                        ) OR EXISTS (
                            SELECT 1
                            FROM dbo.support_plans AS sp
                            WHERE sp.student_id = st.id
                              AND sp.plan_type COLLATE DATABASE_DEFAULT = N'el_plan'
                              AND sp.status COLLATE DATABASE_DEFAULT = N'active'
                              AND (sp.school_year_id IS NULL OR sp.school_year_id = ?)
                        ) THEN 1 ELSE 0 END AS is_el
                    FROM dbo.students AS st
                    WHERE st.id IN (""" + placeholders + ")";

            List<Object> params = new ArrayList<>(chunk.size() + 3);
            params.add(schoolYearId);
            params.add(schoolYearId);
            params.add(schoolYearId);
            params.addAll(chunk);

            jdbc.sql(sql)
                    .params(params)
                    .query((rs, n) -> {
                        long studentId = rs.getLong("id");
                        FederalSex sex = FederalSex.parse(rs.getString("gender"));
                        RaceResolution race = parseRaceEthnicity(rs.getString("state_fields_json"));
                        boolean idea = rs.getInt("is_idea") == 1;
                        boolean section504 = rs.getInt("is_section_504") == 1;
                        boolean el = rs.getInt("is_el") == 1;
                        return new StudentDemographicProfile(
                                studentId, race.raceEthnicity(), sex, idea, el, section504, race.explicit());
                    })
                    .list()
                    .forEach(p -> profiles.put(p.studentId(), p));
        }

        return profiles;
    }

    // ---- Race/Ethnicity Parser (Federal 7-Category + Michigan 6-Bit MSDS Compatible) ----------------------

    /**
     * Parses {@code dbo.students.state_fields_json} into one of the 7 federal OCR CRDC race/ethnicity
     * categories, enforcing the federal two-part Hispanic/Latino precedence rule and supporting both
     * direct federal/CRDC codes and Michigan 6-bit MSDS {@code ethnic_code} masks.
     */
    public static RaceResolution parseRaceEthnicity(String stateFieldsJson) {
        if (stateFieldsJson == null || stateFieldsJson.isBlank()) {
            return new RaceResolution(FederalRaceEthnicity.WHITE, false);
        }
        JsonNode root;
        try {
            root = JSON.readTree(stateFieldsJson);
        } catch (RuntimeException ex) {
            return new RaceResolution(FederalRaceEthnicity.WHITE, false);
        }
        if (root == null || !root.isObject()) {
            return new RaceResolution(FederalRaceEthnicity.WHITE, false);
        }

        // 1. Federal two-part rule: Hispanic/Latino takes precedence over race selections.
        for (String key : HISPANIC_KEYS) {
            if (isTruthy(root.get(key))) {
                return new RaceResolution(FederalRaceEthnicity.HISPANIC_LATINO, true);
            }
        }

        // 2. Check explicit race/ethnicity string keys (including Michigan 6-bit MSDS ethnic_code).
        for (String key : RACE_TEXT_KEYS) {
            String raw = readString(root.get(key));
            if (raw == null || raw.isBlank()) {
                continue;
            }
            Optional<FederalRaceEthnicity> bitmask = parseMsdsBitmask(raw);
            if (bitmask.isPresent()) {
                return new RaceResolution(bitmask.get(), true);
            }
            Optional<FederalRaceEthnicity> token = parseRaceToken(raw);
            if (token.isPresent()) {
                return new RaceResolution(token.get(), true);
            }
        }

        // 3. Check multi-race JSON arrays (races / race_codes).
        for (String key : RACE_ARRAY_KEYS) {
            JsonNode arr = root.get(key);
            if (arr != null && arr.isArray() && !arr.isEmpty()) {
                EnumSet<FederalRaceEthnicity> found = EnumSet.noneOf(FederalRaceEthnicity.class);
                for (JsonNode item : arr) {
                    String s = readString(item);
                    if (s == null) {
                        continue;
                    }
                    Optional<FederalRaceEthnicity> parsed = parseRaceToken(s);
                    parsed.ifPresent(found::add);
                }
                if (found.contains(FederalRaceEthnicity.HISPANIC_LATINO)) {
                    return new RaceResolution(FederalRaceEthnicity.HISPANIC_LATINO, true);
                }
                if (found.size() >= 2) {
                    return new RaceResolution(FederalRaceEthnicity.TWO_OR_MORE_RACES, true);
                }
                if (found.size() == 1) {
                    return new RaceResolution(found.iterator().next(), true);
                }
            }
        }

        return new RaceResolution(FederalRaceEthnicity.WHITE, false);
    }

    private static Optional<FederalRaceEthnicity> parseMsdsBitmask(String raw) {
        String trimmed = raw.trim();
        if (trimmed.length() != 6) {
            return Optional.empty();
        }
        for (int i = 0; i < 6; i++) {
            char ch = trimmed.charAt(i);
            if (ch != '0' && ch != '1') {
                return Optional.empty();
            }
        }
        // Michigan MSDS 6-position bitmask: 0=AM, 1=AS, 2=BL, 3=HP, 4=WH, 5=Hispanic/Latino.
        if (trimmed.charAt(5) == '1') {
            return Optional.of(FederalRaceEthnicity.HISPANIC_LATINO);
        }
        FederalRaceEthnicity[] bitOrder = {
            FederalRaceEthnicity.AMERICAN_INDIAN_ALASKA_NATIVE,
            FederalRaceEthnicity.ASIAN,
            FederalRaceEthnicity.BLACK_AFRICAN_AMERICAN,
            FederalRaceEthnicity.NATIVE_HAWAIIAN_PACIFIC_ISLANDER,
            FederalRaceEthnicity.WHITE
        };
        FederalRaceEthnicity match = null;
        int setCount = 0;
        for (int i = 0; i < 5; i++) {
            if (trimmed.charAt(i) == '1') {
                match = bitOrder[i];
                setCount++;
            }
        }
        if (setCount == 0) {
            return Optional.empty();
        }
        if (setCount >= 2) {
            return Optional.of(FederalRaceEthnicity.TWO_OR_MORE_RACES);
        }
        return Optional.of(match);
    }

    private static Optional<FederalRaceEthnicity> parseRaceToken(String raw) {
        String norm = raw.trim()
                .toUpperCase(Locale.ROOT)
                .replace('-', '_')
                .replace('/', '_')
                .replace(' ', '_');
        while (norm.contains("__")) {
            norm = norm.replace("__", "_");
        }
        return switch (norm) {
            case "HI", "H", "HL", "HI7", "HISP", "HISPANIC", "HISPANIC_LATINO", "HISPANIC_OR_LATINO", "LATINO" ->
                Optional.of(FederalRaceEthnicity.HISPANIC_LATINO);
            case "AM", "AI", "AIAN", "AM7", "AMERICAN_INDIAN", "ALASKA_NATIVE",
                    "AMERICAN_INDIAN_ALASKA_NATIVE", "AMERICAN_INDIAN_OR_ALASKA_NATIVE", "NATIVE_AMERICAN" ->
                Optional.of(FederalRaceEthnicity.AMERICAN_INDIAN_ALASKA_NATIVE);
            case "AS", "AS7", "ASIAN" -> Optional.of(FederalRaceEthnicity.ASIAN);
            case "BL", "BL7", "BLACK", "AFRICAN_AMERICAN", "BLACK_AFRICAN_AMERICAN", "BLACK_OR_AFRICAN_AMERICAN" ->
                Optional.of(FederalRaceEthnicity.BLACK_AFRICAN_AMERICAN);
            case "HP", "PI", "NHPI", "PI7", "PACIFIC_ISLANDER", "NATIVE_HAWAIIAN",
                    "NATIVE_HAWAIIAN_PACIFIC_ISLANDER", "NATIVE_HAWAIIAN_OR_PACIFIC_ISLANDER",
                    "NATIVE_HAWAIIAN_OR_OTHER_PACIFIC_ISLANDER" ->
                Optional.of(FederalRaceEthnicity.NATIVE_HAWAIIAN_PACIFIC_ISLANDER);
            case "WH", "WH7", "WHITE", "CAUCASIAN" -> Optional.of(FederalRaceEthnicity.WHITE);
            case "TR", "MR", "MU", "MU7", "TWO_OR_MORE", "TWO_OR_MORE_RACES", "MULTIRACIAL", "MULTI" ->
                Optional.of(FederalRaceEthnicity.TWO_OR_MORE_RACES);
            default -> Optional.empty();
        };
    }

    private static boolean isTruthy(JsonNode node) {
        if (node == null || node.isNull()) {
            return false;
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isNumber()) {
            return node.asInt(-1) == 1;
        }
        if (node.isString()) {
            String s = node.asString().trim().toLowerCase(Locale.ROOT);
            return "true".equals(s) || "1".equals(s) || "y".equals(s) || "yes".equals(s);
        }
        return false;
    }

    private static String readString(JsonNode node) {
        if (node == null || node.isNull() || !node.isString()) {
            return null;
        }
        String s = node.asString().trim();
        return s.isEmpty() ? null : s;
    }

    // ---- Matrix Builders ----------------------------------------------------------------------------------

    private CrdcMetricTable buildUnitMetricTable(
            CrdcModule module,
            String metricCode,
            String metricLabel,
            Set<Long> studentIds,
            Map<Long, StudentDemographicProfile> profiles) {
        Map<Long, Integer> weights = new LinkedHashMap<>(studentIds.size() * 2);
        for (Long studentId : studentIds) {
            weights.put(studentId, 1);
        }
        return buildWeightedMetricTable(module, metricCode, metricLabel, weights, profiles);
    }

    private CrdcMetricTable buildWeightedMetricTable(
            CrdcModule module,
            String metricCode,
            String metricLabel,
            Map<Long, Integer> studentWeights,
            Map<Long, StudentDemographicProfile> profiles) {
        int rowCount = DemographicStratum.ALL_STRATA.size();
        int colCount = FederalRaceEthnicity.values().length;
        int[][] counts = new int[rowCount][colCount];

        for (Map.Entry<Long, Integer> entry : studentWeights.entrySet()) {
            int delta = entry.getValue() == null ? 0 : entry.getValue();
            if (delta <= 0) {
                continue;
            }
            StudentDemographicProfile profile = profiles.get(entry.getKey());
            if (profile == null) {
                continue;
            }
            Integer rowIdx = STRATUM_INDEX.get(profile.stratum());
            if (rowIdx == null) {
                continue;
            }
            int colIdx = profile.raceEthnicity().ordinal();
            counts[rowIdx][colIdx] += delta;
        }

        List<CrdcMatrixRow> rows = new ArrayList<>(rowCount);
        int[] colTotals = new int[colCount];
        int grandTotal = 0;

        for (int r = 0; r < rowCount; r++) {
            DemographicStratum stratum = DemographicStratum.ALL_STRATA.get(r);
            List<CrdcCell> cells = new ArrayList<>(colCount);
            int rowTotal = 0;
            for (int c = 0; c < colCount; c++) {
                FederalRaceEthnicity race = FederalRaceEthnicity.values()[c];
                int val = counts[r][c];
                rowTotal += val;
                colTotals[c] += val;
                cells.add(new CrdcCell(race, val, SuppressionStatus.VISIBLE, Integer.toString(val)));
            }
            grandTotal += rowTotal;
            rows.add(new CrdcMatrixRow(stratum, cells, rowTotal, false, Integer.toString(rowTotal)));
        }

        List<CrdcColumnTotal> columnTotalList = new ArrayList<>(colCount);
        for (int c = 0; c < colCount; c++) {
            FederalRaceEthnicity race = FederalRaceEthnicity.values()[c];
            columnTotalList.add(new CrdcColumnTotal(race, colTotals[c], false, Integer.toString(colTotals[c])));
        }

        return new CrdcMetricTable(
                module,
                metricCode,
                metricLabel,
                rows,
                columnTotalList,
                grandTotal,
                false,
                Integer.toString(grandTotal),
                0,
                0,
                0);
    }

    // ---- Metadata & Scope Helpers -------------------------------------------------------------------------

    private record SchoolYearWindow(long id, String name, LocalDate startsOn, LocalDate endsOn) {}

    private SchoolYearWindow loadSchoolYear(JdbcClient jdbc, long schoolYearId) {
        return jdbc.sql("SELECT id, name, starts_on, ends_on FROM dbo.school_years WHERE id = ?")
                .param(schoolYearId)
                .query((rs, n) -> new SchoolYearWindow(
                        rs.getLong("id"),
                        rs.getString("name"),
                        toLocalDate(rs.getDate("starts_on")),
                        toLocalDate(rs.getDate("ends_on"))))
                .optional()
                .orElseThrow(() -> new CrdcValidationException("School year #" + schoolYearId + " was not found."));
    }

    private String loadSchoolName(JdbcClient jdbc, long schoolId) {
        return jdbc.sql("SELECT name FROM dbo.schools WHERE id = ?")
                .param(schoolId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new CrdcValidationException("School #" + schoolId + " was not found."));
    }

    private static Set<Long> resolveEffectiveSchoolIds(Long schoolId, Set<Long> allowedSchoolIds) {
        if (schoolId != null) {
            return Set.of(schoolId);
        }
        if (allowedSchoolIds == null || allowedSchoolIds.isEmpty()) {
            return Set.of();
        }
        return Set.copyOf(allowedSchoolIds);
    }

    private static void appendSchoolFilter(
            StringBuilder sql, List<Object> params, String columnExpr, Set<Long> schoolIds) {
        if (schoolIds == null || schoolIds.isEmpty()) {
            return;
        }
        if (schoolIds.size() == 1) {
            sql.append(" AND ").append(columnExpr).append(" = ?");
            params.add(schoolIds.iterator().next());
            return;
        }
        List<Long> sorted = schoolIds.stream().sorted().toList();
        String placeholders = sorted.stream().map(id -> "?").collect(Collectors.joining(", "));
        sql.append(" AND ").append(columnExpr).append(" IN (").append(placeholders).append(")");
        params.addAll(sorted);
    }

    private static LocalDate toLocalDate(Date d) {
        return d == null ? null : d.toLocalDate();
    }

    private static Map<DemographicStratum, Integer> buildStratumIndex() {
        Map<DemographicStratum, Integer> map = new HashMap<>(32);
        for (int i = 0; i < DemographicStratum.ALL_STRATA.size(); i++) {
            map.put(DemographicStratum.ALL_STRATA.get(i), i);
        }
        return Map.copyOf(map);
    }
}
