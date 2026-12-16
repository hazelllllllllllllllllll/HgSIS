package org.hydrogen.domain.home;

import java.sql.Date;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import javax.sql.DataSource;
import org.hydrogen.domain.home.HomeReach.PermissionScope;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.spi.PackKey;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.StateCompliancePackRegistry;
import org.hydrogen.spi.health.ImmunizationCompliancePack;
import org.hydrogen.spi.health.ImmunizationCompliancePack.BuildingComplianceSummary;
import org.hydrogen.spi.health.ImmunizationCompliancePack.CohortClassification;
import org.hydrogen.spi.health.ImmunizationCompliancePack.CohortInput;
import org.hydrogen.spi.health.ImmunizationCompliancePack.DoseRecord;
import org.hydrogen.spi.health.ImmunizationCompliancePack.LocalComplianceAssessment;
import org.hydrogen.spi.health.ImmunizationCompliancePack.ScreeningRecord;
import org.hydrogen.spi.health.ImmunizationCompliancePack.StudentImmunizationSnapshot;
import org.hydrogen.spi.health.ImmunizationCompliancePack.WaiverRecord;
import org.hydrogen.state.mi.Michigan2026StatePack;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Evaluates the 5 School Health Smart Home To-Dos ({@code V017}), gated fail-closed on
 * {@code dbo.district_modules('health') = 1}, the signed-in person's exact {@code todos.health_*}
 * permissions, and their per-assignment school scope:
 * <ol>
 *   <li>{@code todos.health_mcir_threshold_risk}: building reportable MCIR compliance below 90% (Nov 1)
 *       or 95% (Feb 1);</li>
 *   <li>{@code todos.health_provisional_expiring}: students whose {@code provisional_next_due_on} is
 *       overdue or due within 14 days;</li>
 *   <li>{@code todos.health_k_screening_missing}: Kindergarten students missing Vision, Hearing, or
 *       Dental (KOHA) screening;</li>
 *   <li>{@code todos.health_med_due_overdue}: active scheduled medication orders with no
 *       {@code given}/{@code held}/{@code absent}/{@code refused} MAR entry today;</li>
 *   <li>{@code todos.health_med_expiring}: active medication inventory lots expiring within 30 days or
 *       at/below {@code low_stock_threshold}.</li>
 * </ol>
 *
 * <p>Returns {@link TodoItem} records matching {@link TodoEngine}'s model (counts and links only, never
 * student names).
 */
@Component
public final class HealthTodoProvider {

    public static final String PERM_MCIR_THRESHOLD_RISK = "todos.health_mcir_threshold_risk";
    public static final String PERM_PROVISIONAL_EXPIRING = "todos.health_provisional_expiring";
    public static final String PERM_K_SCREENING_MISSING = "todos.health_k_screening_missing";
    public static final String PERM_MED_DUE_OVERDUE = "todos.health_med_due_overdue";
    public static final String PERM_MED_EXPIRING = "todos.health_med_expiring";
    public static final String PERM_EMERGENCY_STOCK_MANAGE = "health.emergency_stock_manage";
    public static final String PERM_TRAINED_STAFF_MANAGE = "health.trained_staff_manage";

    public static final String RULE_MCIR_THRESHOLD_RISK = "health_mcir_threshold_risk";
    public static final String RULE_PROVISIONAL_EXPIRING = "health_provisional_expiring";
    public static final String RULE_K_SCREENING_MISSING = "health_k_screening_missing";
    public static final String RULE_MED_DUE_OVERDUE = "health_med_due_overdue";
    public static final String RULE_MED_EXPIRING = "health_med_expiring";
    public static final String RULE_STOCK_EPI_READINESS = "health_stock_epi_readiness";

    private static final Set<String> RULE_IDS = Set.of(
            RULE_MCIR_THRESHOLD_RISK,
            RULE_PROVISIONAL_EXPIRING,
            RULE_K_SCREENING_MISSING,
            RULE_MED_DUE_OVERDUE,
            RULE_MED_EXPIRING,
            RULE_STOCK_EPI_READINESS);

    private static final int PROVISIONAL_LOOKAHEAD_DAYS = 14;
    private static final int INVENTORY_EXPIRY_LOOKAHEAD_DAYS = 30;

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    private final StateCompliancePack statePack;
    private final ZoneId districtZone;

    @Autowired
    public HealthTodoProvider(
            @Value("${hydrogen.state-code:MI}") String stateCode,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        this(resolvePack(stateCode), ZoneId.of(timeZone));
    }

    public HealthTodoProvider() {
        this(new Michigan2026StatePack(), PortalAccessService.DISTRICT_ZONE);
    }

    public HealthTodoProvider(StateCompliancePack statePack, ZoneId districtZone) {
        this.statePack = Objects.requireNonNull(statePack, "statePack");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    /** True when {@code ruleId} is one of the 5 School Health Smart Home To-Do rule IDs. */
    public static boolean hasRule(String ruleId) {
        return ruleId != null && RULE_IDS.contains(ruleId);
    }

    /** Convenience overload that resolves the current school year and school names automatically. */
    public List<TodoItem> evaluate(DataSource ds, HomeReach reach, LocalDate today) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Objects.requireNonNull(today, "today");
        long schoolYear = HomeSql.currentSchoolYear(ds);
        if (schoolYear <= 0) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Map<Long, String> schoolNames = new HashMap<>();
        jdbc.sql("SELECT id, name FROM dbo.schools").query((rs, n) -> {
            schoolNames.put(rs.getLong("id"), rs.getString("name"));
            return null;
        }).list();
        return evaluate(ds, reach, schoolYear, today, schoolNames);
    }

    /** Evaluates all 5 School Health Smart Home To-Dos for {@code reach}. */
    public List<TodoItem> evaluate(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Objects.requireNonNull(today, "today");
        if (schoolYear <= 0 || !reach.hasOffice() || !isHealthModuleEnabled(ds)) {
            return List.of();
        }
        Map<Long, String> names = schoolNames == null ? Map.of() : schoolNames;
        List<TodoItem> out = new ArrayList<>();
        out.addAll(evalMcirThresholdRisk(ds, reach, schoolYear, today, names));
        out.addAll(evalProvisionalExpiring(ds, reach, schoolYear, today, names));
        out.addAll(evalKindergartenScreeningMissing(ds, reach, schoolYear, today, names));
        out.addAll(evalScheduledMedDueOverdue(ds, reach, schoolYear, today, names));
        out.addAll(evalMedicationExpiringOrLowStock(ds, reach, schoolYear, today, names));
        out.addAll(evalStockEpinephrineReadiness(ds, reach, schoolYear, today, names));
        return out;
    }

    /** Evaluates ONLY the single School Health To-Do rule matching {@code ruleId} (for dismiss validation). */
    public List<TodoItem> evaluateRule(
            DataSource ds,
            HomeReach reach,
            long schoolYear,
            LocalDate today,
            Map<Long, String> schoolNames,
            String ruleId) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Objects.requireNonNull(today, "today");
        if (schoolYear <= 0 || !reach.hasOffice() || !hasRule(ruleId) || !isHealthModuleEnabled(ds)) {
            return List.of();
        }
        Map<Long, String> names = schoolNames == null ? Map.of() : schoolNames;
        return switch (ruleId) {
            case RULE_MCIR_THRESHOLD_RISK -> evalMcirThresholdRisk(ds, reach, schoolYear, today, names);
            case RULE_PROVISIONAL_EXPIRING -> evalProvisionalExpiring(ds, reach, schoolYear, today, names);
            case RULE_K_SCREENING_MISSING -> evalKindergartenScreeningMissing(ds, reach, schoolYear, today, names);
            case RULE_MED_DUE_OVERDUE -> evalScheduledMedDueOverdue(ds, reach, schoolYear, today, names);
            case RULE_MED_EXPIRING -> evalMedicationExpiringOrLowStock(ds, reach, schoolYear, today, names);
            case RULE_STOCK_EPI_READINESS -> evalStockEpinephrineReadiness(ds, reach, schoolYear, today, names);
            default -> List.of();
        };
    }

    // ---- Rule 1: Building reportable MCIR compliance below 90% (Nov 1) or 95% (Feb 1) -------------------

    private List<TodoItem> evalMcirThresholdRisk(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        PermissionScope scope = reach.officeScope(PERM_MCIR_THRESHOLD_RISK);
        if (scope.isEmpty()) {
            return List.of();
        }
        ImmunizationCompliancePack immPack = statePack.immunizationPack().orElse(null);
        if (immPack == null) {
            return List.of();
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        Integer yearStart = jdbc.sql("SELECT YEAR(starts_on) FROM dbo.school_years WHERE id = ?")
                .param(schoolYear)
                .query(Integer.class)
                .optional()
                .orElse(today.getYear());

        record Thresholds(int nov1Bps, int feb1Bps) {}
        Thresholds thresholds = jdbc.sql(
                        "SELECT mcir_nov1_threshold_bps, mcir_feb1_threshold_bps FROM dbo.health_district_settings WHERE id = 1")
                .query((rs, n) -> new Thresholds(rs.getInt(1), rs.getInt(2)))
                .optional()
                .orElse(new Thresholds(9000, 9500));

        LocalDate nov1Date = LocalDate.of(yearStart, 11, 1);
        boolean afterNov1 = today.isAfter(nov1Date);
        int activeTargetBps = afterNov1 ? thresholds.feb1Bps() : thresholds.nov1Bps();
        String targetLabel = afterNov1
                ? "Feb 1 (" + formatBps(thresholds.feb1Bps()) + ")"
                : "Nov 1 (" + formatBps(thresholds.nov1Bps()) + ")";

        Map<String, Object> params = scopeParams(reach, scope, schoolYear, today);
        String studentFilter = HomeSql.named(reach.studentFilter(), params);

        String sql = """
                SELECT s.id AS student_id, en.school_id, s.birth_date, COALESCE(en.grade_level, s.grade_level) AS grade_level,
                       (SELECT MIN(e0.start_date) FROM dbo.enrollments e0 WHERE e0.student_id = s.id) AS earliest_entry,
                       CASE WHEN EXISTS (
                           SELECT 1 FROM dbo.enrollments e2
                           WHERE e2.student_id = s.id AND e2.school_year_id < :sy
                             AND UPPER(ISNULL(e2.grade_level, N'')) IN (N'DK', N'Y5', N'TK')
                       ) THEN 1 ELSE 0 END AS had_prior_dk,
                       (SELECT TOP (1) prev.mcir_status FROM dbo.health_mcir_statuses prev
                        WHERE prev.student_id = s.id AND prev.school_year_id < :sy
                        ORDER BY prev.school_year_id DESC) AS prior_dk_status,
                       cur.reportable_cohort AS stored_cohort,
                       cur.mcir_status AS stored_status,
                       cur.status_source AS stored_source,
                       cur.provisional_next_due_on,
                       ISNULL(cur.local_changes_since_sync, 0) AS dirty
                FROM dbo.enrollments AS en
                JOIN dbo.students AS s ON s.id = en.student_id
                LEFT JOIN dbo.health_mcir_statuses AS cur ON cur.student_id = s.id AND cur.school_year_id = :sy
                WHERE en.end_date IS NULL
                  AND en.start_date <= :today
                  AND en.is_primary = 1
                  AND (en.school_year_id IS NULL OR en.school_year_id = :sy)
                  AND s.status = N'active'
                  AND (:permAll = 1 OR en.school_id IN (:permSchools))
                  AND\s""" + studentFilter;

        record Row(
                long studentId,
                long schoolId,
                LocalDate birthDate,
                String grade,
                LocalDate earliestEntry,
                boolean hadPriorDk,
                String priorDkStatus,
                String storedCohort,
                String storedStatus,
                String storedSource,
                LocalDate provDue,
                boolean dirty) {}

        List<Row> rows = HomeSql.bind(jdbc, sql, params)
                .query((rs, n) -> {
                    Date dob = rs.getDate("birth_date");
                    Date ear = rs.getDate("earliest_entry");
                    Date pd = rs.getDate("provisional_next_due_on");
                    return new Row(
                            rs.getLong("student_id"),
                            rs.getLong("school_id"),
                            dob == null ? null : dob.toLocalDate(),
                            rs.getString("grade_level"),
                            ear == null ? null : ear.toLocalDate(),
                            rs.getInt("had_prior_dk") == 1,
                            rs.getString("prior_dk_status"),
                            rs.getString("stored_cohort"),
                            rs.getString("stored_status"),
                            rs.getString("stored_source"),
                            pd == null ? null : pd.toLocalDate(),
                            rs.getBoolean("dirty"));
                })
                .list();

        Map<Long, List<String>> statusesBySchool = new LinkedHashMap<>();
        for (Row r : rows) {
            if (r.storedStatus() != null && r.storedCohort() != null && !r.dirty()) {
                if (!"none".equalsIgnoreCase(r.storedCohort())
                        && !"dedup_prior_dk_y5".equalsIgnoreCase(r.storedCohort())) {
                    statusesBySchool.computeIfAbsent(r.schoolId(), k -> new ArrayList<>()).add(r.storedStatus());
                }
                continue;
            }
            CohortClassification cohort = immPack.classifyStudent(new CohortInput(
                    r.grade(), r.earliestEntry(), yearStart, r.hadPriorDk(), r.priorDkStatus()));
            if (!cohort.isReportable()) {
                continue;
            }
            String authStatus = "mcir_import".equals(r.storedSource()) ? r.storedStatus() : null;
            LocalComplianceAssessment eval = immPack.evaluateLocally(new StudentImmunizationSnapshot(
                    r.grade(), cohort, today, authStatus, r.provDue(),
                    loadDoses(jdbc, r.studentId()),
                    loadWaivers(jdbc, r.studentId(), schoolYear),
                    loadScreenings(jdbc, r.studentId(), schoolYear),
                    r.birthDate()));
            statusesBySchool.computeIfAbsent(r.schoolId(), k -> new ArrayList<>()).add(eval.effectiveStatus());
        }

        List<TodoItem> items = new ArrayList<>();
        statusesBySchool.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> {
                    long schoolId = entry.getKey();
                    BuildingComplianceSummary summary = immPack.summarizeBuilding(
                            entry.getValue(), 0, thresholds.nov1Bps(), thresholds.feb1Bps());
                    if (summary.reportableCount() <= 0 || summary.complianceBps() >= activeTargetBps) {
                        return;
                    }
                    int needed = afterNov1 ? summary.neededForFeb1() : summary.neededForNov1();
                    long count = Math.max(1L, needed);
                    TodoSeverity severity = summary.complianceBps() < thresholds.nov1Bps()
                            ? TodoSeverity.CRITICAL
                            : TodoSeverity.WARNING;
                    String where = schoolNames.getOrDefault(schoolId, "School");
                    String description = "Building reportable MCIR compliance is "
                            + summary.compliancePercent() + "% (" + summary.compliantCount() + "/"
                            + summary.reportableCount() + "), below the " + targetLabel + " target; "
                            + count + " more compliant student(s) needed.";
                    String href = reach.hasPermissionAt("health.immunizations", schoolId)
                            ? "/health/mcir?schoolId=" + schoolId
                            : null;
                    String key = RULE_MCIR_THRESHOLD_RISK + ":y" + schoolYear + ":s" + schoolId + ":c" + count;
                    items.add(new TodoItem(
                            key, RULE_MCIR_THRESHOLD_RISK, "MCIR compliance threshold risk", description,
                            severity, count, href, schoolId, where, false, null, false, true));
                });

        return items;
    }

    // ---- Rule 2: Immunization provisional expiring (overdue or within 14 days) --------------------------

    private List<TodoItem> evalProvisionalExpiring(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        PermissionScope scope = reach.officeScope(PERM_PROVISIONAL_EXPIRING);
        if (scope.isEmpty()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Map<String, Object> params = scopeParams(reach, scope, schoolYear, today);
        params.put("provCutoff", today.plusDays(PROVISIONAL_LOOKAHEAD_DAYS));
        String studentFilter = HomeSql.named(reach.studentFilter(), params);

        String sql = """
                SELECT en.school_id AS grp,
                       COUNT(DISTINCT ms.student_id) AS n,
                       COUNT(DISTINCT CASE WHEN ms.provisional_next_due_on < :today THEN ms.student_id END) AS overdue_n
                FROM dbo.health_mcir_statuses AS ms
                JOIN dbo.students AS s ON s.id = ms.student_id
                JOIN dbo.enrollments AS en ON en.student_id = s.id AND en.end_date IS NULL
                     AND (en.school_year_id IS NULL OR en.school_year_id = :sy)
                WHERE ms.school_year_id = :sy
                  AND ms.mcir_status IN (N'provisional', N'incomplete')
                  AND ms.provisional_next_due_on IS NOT NULL
                  AND ms.provisional_next_due_on <= :provCutoff
                  AND s.status = N'active'
                  AND (:permAll = 1 OR en.school_id IN (:permSchools))
                  AND\s""" + studentFilter + " GROUP BY en.school_id";

        Map<Long, CountPair> bySchool = countPairs(jdbc, sql, params);
        return groupPairs(
                RULE_PROVISIONAL_EXPIRING,
                "Immunization provisional expiring",
                "Students whose immunization provisional grace period is overdue or expires within 14 days.",
                scope, schoolYear, today, schoolNames, bySchool, false,
                hasOverdue -> hasOverdue ? TodoSeverity.CRITICAL : TodoSeverity.WARNING,
                schoolId -> reach.hasPermissionAt("health.immunizations", schoolId)
                        ? "/health/mcir?cohort=provisional" + (schoolId != null ? "&schoolId=" + schoolId : "")
                        : null);
    }

    // ---- Rule 3: Kindergarten Vision, Hearing, or Dental (KOHA) screening missing -----------------------

    private List<TodoItem> evalKindergartenScreeningMissing(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        PermissionScope scope = reach.officeScope(PERM_K_SCREENING_MISSING);
        if (scope.isEmpty()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Map<String, Object> params = scopeParams(reach, scope, schoolYear, today);
        String studentFilter = HomeSql.named(reach.studentFilter(), params);

        String sql = """
                SELECT en.school_id AS grp, COUNT(DISTINCT s.id) AS n
                FROM dbo.enrollments AS en
                JOIN dbo.students AS s ON s.id = en.student_id
                WHERE en.end_date IS NULL
                  AND en.start_date <= :today
                  AND (en.school_year_id IS NULL OR en.school_year_id = :sy)
                  AND s.status = N'active'
                  AND UPPER(LTRIM(RTRIM(ISNULL(COALESCE(en.grade_level, s.grade_level), N''))))
                      IN (N'K', N'KG', N'DK', N'Y5', N'TK')
                  AND (:permAll = 1 OR en.school_id IN (:permSchools))
                  AND\s""" + studentFilter + """
                  AND (
                      NOT EXISTS (
                          SELECT 1 FROM dbo.health_screenings hs
                          WHERE hs.student_id = s.id AND hs.school_year_id = :sy
                            AND hs.screening_type = N'vision' AND hs.result <> N'pending'
                      )
                      OR NOT EXISTS (
                          SELECT 1 FROM dbo.health_screenings hs
                          WHERE hs.student_id = s.id AND hs.school_year_id = :sy
                            AND hs.screening_type = N'hearing' AND hs.result <> N'pending'
                      )
                      OR NOT EXISTS (
                          SELECT 1 FROM dbo.health_screenings hs
                          WHERE hs.student_id = s.id AND hs.school_year_id = :sy
                            AND hs.screening_type = N'dental_koha' AND hs.result <> N'pending'
                      )
                  )
                GROUP BY en.school_id""";

        Map<Long, Long> bySchool = simpleCounts(jdbc, sql, params);
        return groupCounts(
                RULE_K_SCREENING_MISSING,
                "Kindergarten screening missing",
                "Kindergarten students missing Vision, Hearing, or Dental (KOHA) screening documentation.",
                TodoSeverity.WARNING,
                scope, schoolYear, today, schoolNames, bySchool, false,
                schoolId -> reach.hasPermissionAt("health.screenings", schoolId)
                        ? "/health/screenings" + (schoolId != null ? "?schoolId=" + schoolId : "")
                        : null);
    }

    // ---- Rule 4: Scheduled medication due / overdue today -----------------------------------------------

    private List<TodoItem> evalScheduledMedDueOverdue(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        PermissionScope scope = reach.officeScope(PERM_MED_DUE_OVERDUE);
        if (scope.isEmpty()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Map<String, Object> params = scopeParams(reach, scope, schoolYear, today);
        LocalDateTime dayStartUtc = LocalDateTime.ofInstant(
                today.atStartOfDay(districtZone).toInstant(), ZoneOffset.UTC);
        LocalDateTime dayEndUtc = LocalDateTime.ofInstant(
                today.plusDays(1).atStartOfDay(districtZone).toInstant(), ZoneOffset.UTC);
        params.put("dayStartUtc", dayStartUtc);
        params.put("dayEndUtc", dayEndUtc);
        String studentFilter = HomeSql.named(reach.studentFilter(), params);

        String sql = """
                SELECT mo.school_id AS grp, COUNT(DISTINCT mo.id) AS n
                FROM dbo.health_medication_orders AS mo
                JOIN dbo.students AS s ON s.id = mo.student_id
                WHERE mo.school_year_id = :sy
                  AND mo.status = N'active'
                  AND mo.schedule_type = N'scheduled'
                  AND mo.starts_on <= :today
                  AND (mo.expires_on IS NULL OR mo.expires_on >= :today)
                  AND s.status = N'active'
                  AND (:permAll = 1 OR mo.school_id IN (:permSchools))
                  AND\s""" + studentFilter + """
                  AND NOT EXISTS (
                      SELECT 1 FROM dbo.health_mar_administrations AS mar
                      WHERE mar.medication_order_id = mo.id
                        AND mar.outcome IN (N'given', N'held', N'absent', N'refused')
                        AND mar.administered_at >= :dayStartUtc
                        AND mar.administered_at < :dayEndUtc
                  )
                GROUP BY mo.school_id""";

        Map<Long, Long> bySchool = simpleCounts(jdbc, sql, params);
        return groupCounts(
                RULE_MED_DUE_OVERDUE,
                "Scheduled medication overdue",
                "Active scheduled daily medication orders with no recorded MAR outcome today.",
                TodoSeverity.CRITICAL,
                scope, schoolYear, today, schoolNames, bySchool, true,
                schoolId -> reach.hasPermissionAt("health.mar", schoolId)
                        ? "/health/medications" + (schoolId != null ? "?schoolId=" + schoolId : "")
                        : null);
    }

    // ---- Rule 5: Medication lot expiring within 30 days or at/below low stock threshold -----------------

    private List<TodoItem> evalMedicationExpiringOrLowStock(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        PermissionScope scope = reach.officeScope(PERM_MED_EXPIRING);
        if (scope.isEmpty()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Map<String, Object> params = scopeParams(reach, scope, schoolYear, today);
        params.put("expCutoff", today.plusDays(INVENTORY_EXPIRY_LOOKAHEAD_DAYS));
        String studentFilter = HomeSql.named(reach.studentFilter(), params);

        String sql = """
                SELECT inv.school_id AS grp,
                       COUNT(*) AS n,
                       SUM(CASE WHEN inv.expires_on < :today OR inv.quantity_on_hand <= 0 THEN 1 ELSE 0 END) AS overdue_n
                FROM dbo.health_medication_inventory AS inv
                WHERE inv.active = 1
                  AND (:permAll = 1 OR inv.school_id IN (:permSchools))
                  AND (inv.student_id IS NULL OR EXISTS (
                      SELECT 1 FROM dbo.students AS s
                      WHERE s.id = inv.student_id
                        AND s.status = N'active'
                        AND\s""" + studentFilter + """
                  ))
                  AND (
                      inv.expires_on <= :expCutoff
                      OR (inv.low_stock_threshold IS NOT NULL AND inv.quantity_on_hand <= inv.low_stock_threshold)
                  )
                GROUP BY inv.school_id""";

        Map<Long, CountPair> bySchool = countPairs(jdbc, sql, params);
        return groupPairs(
                RULE_MED_EXPIRING,
                "Medication expiring or low stock",
                "Active medication inventory lots expiring within 30 days or at or below the low-stock threshold.",
                scope, schoolYear, today, schoolNames, bySchool, false,
                hasUrgent -> hasUrgent ? TodoSeverity.CRITICAL : TodoSeverity.WARNING,
                schoolId -> reach.hasPermissionAt("health.mar", schoolId)
                        ? "/health/medications" + (schoolId != null ? "?schoolId=" + schoolId : "")
                        : null);
    }

    // ---- Rule 6: MCL 380.1179a building stock epinephrine readiness (<2 doses or <2 trained staff) ------

    private List<TodoItem> evalStockEpinephrineReadiness(
            DataSource ds, HomeReach reach, long schoolYear, LocalDate today, Map<Long, String> schoolNames) {
        PermissionScope stockScope = reach.officeScope(PERM_EMERGENCY_STOCK_MANAGE);
        PermissionScope staffScope = reach.officeScope(PERM_TRAINED_STAFF_MANAGE);
        PermissionScope scope = mergeScopes(stockScope, staffScope);
        if (scope.isEmpty()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Map<String, Object> params = scopeParams(reach, scope, schoolYear, today);

        String sql = """
                SELECT sc.id AS grp,
                       ISNULL((
                           SELECT SUM(inv.quantity_on_hand)
                           FROM dbo.health_emergency_stock_inventory AS inv
                           WHERE inv.school_id = sc.id
                             AND inv.status = N'active'
                             AND inv.agent_kind IN (N'epinephrine_adult', N'epinephrine_pediatric')
                             AND inv.expires_on >= :today
                       ), 0) AS epi_doses,
                       (
                           SELECT COUNT(DISTINCT ts.user_id)
                           FROM dbo.health_trained_staff AS ts
                           JOIN dbo.users AS u ON u.id = ts.user_id AND u.status = N'active'
                           WHERE ts.school_id = sc.id
                             AND ts.training_kind = N'epinephrine_auto_injector'
                             AND ts.status = N'active'
                             AND ts.expires_on >= :today
                       ) AS epi_staff
                FROM dbo.schools AS sc
                WHERE (:permAll = 1 OR sc.id IN (:permSchools))
                  AND EXISTS (
                      SELECT 1
                      FROM dbo.enrollments AS en
                      JOIN dbo.students AS st ON st.id = en.student_id
                      WHERE en.school_id = sc.id
                        AND en.end_date IS NULL
                        AND st.status = N'active'
                  )""";

        Map<Long, Long> gapsBySchool = new LinkedHashMap<>();
        HomeSql.bind(jdbc, sql, params).query((rs, n) -> {
            long schoolId = rs.getLong("grp");
            int epiDoses = rs.getInt("epi_doses");
            int epiStaff = rs.getInt("epi_staff");
            long gaps = (epiDoses < 2 ? 1L : 0L) + (epiStaff < 2 ? 1L : 0L);
            if (gaps > 0) {
                gapsBySchool.put(schoolId, gaps);
            }
            return null;
        }).list();

        return groupCounts(
                RULE_STOCK_EPI_READINESS,
                "Stock epinephrine readiness gap",
                "Building has fewer than 2 unexpired stock epinephrine auto-injectors or fewer than 2 active trained staff (MCL 380.1179a).",
                TodoSeverity.CRITICAL,
                scope, schoolYear, today, schoolNames, gapsBySchool, false,
                schoolId -> (reach.hasPermissionAt("health.mar", schoolId)
                                || reach.hasPermissionAt(PERM_EMERGENCY_STOCK_MANAGE, schoolId))
                        ? "/health/medications" + (schoolId != null ? "?schoolId=" + schoolId : "")
                        : null);
    }

    private static PermissionScope mergeScopes(PermissionScope a, PermissionScope b) {
        if (a.districtWide() || b.districtWide()) {
            return new PermissionScope(true, Set.of());
        }
        if (a.isEmpty()) {
            return b;
        }
        if (b.isEmpty()) {
            return a;
        }
        java.util.LinkedHashSet<Long> merged = new java.util.LinkedHashSet<>(a.schoolIds());
        merged.addAll(b.schoolIds());
        return new PermissionScope(false, merged);
    }

    // ---- Shared helpers ---------------------------------------------------------------------------------

    private record CountPair(long total, long urgent) {}

    private static boolean isHealthModuleEnabled(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'health'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    private static Map<String, Object> scopeParams(
            HomeReach reach, PermissionScope scope, long schoolYear, LocalDate today) {
        Map<String, Object> p = new LinkedHashMap<>(HomeSql.params(reach, schoolYear, today));
        p.put("permAll", scope.districtWide() ? 1 : 0);
        p.put("permSchools", HomeSql.idsOrNone(scope.schoolIds()));
        return p;
    }

    private static Map<Long, Long> simpleCounts(JdbcClient jdbc, String sql, Map<String, Object> params) {
        Map<Long, Long> out = new LinkedHashMap<>();
        HomeSql.bind(jdbc, sql, params).query((rs, n) -> {
            out.put(rs.getLong("grp"), rs.getLong("n"));
            return null;
        }).list();
        return out;
    }

    private static Map<Long, CountPair> countPairs(JdbcClient jdbc, String sql, Map<String, Object> params) {
        Map<Long, CountPair> out = new LinkedHashMap<>();
        HomeSql.bind(jdbc, sql, params).query((rs, n) -> {
            out.put(rs.getLong("grp"), new CountPair(rs.getLong("n"), rs.getLong("overdue_n")));
            return null;
        }).list();
        return out;
    }

    private static List<TodoItem> groupCounts(
            String ruleId,
            String title,
            String description,
            TodoSeverity severity,
            PermissionScope scope,
            long schoolYear,
            LocalDate today,
            Map<Long, String> schoolNames,
            Map<Long, Long> bySchool,
            boolean datedKey,
            Function<Long, String> hrefForSchool) {
        if (scope.districtWide()) {
            long total = bySchool.values().stream().mapToLong(Long::longValue).sum();
            if (total <= 0) {
                return List.of();
            }
            String key = datedKey
                    ? ruleId + ":district:" + today
                    : ruleId + ":y" + schoolYear + ":district:c" + total;
            return List.of(new TodoItem(
                    key, ruleId, title, description, severity, total,
                    hrefForSchool.apply(null), null, "All schools", false, null, false, !datedKey));
        }
        List<TodoItem> items = new ArrayList<>();
        bySchool.entrySet().stream()
                .filter(e -> scope.covers(e.getKey()) && e.getValue() > 0)
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> {
                    long schoolId = e.getKey();
                    long count = e.getValue();
                    String key = datedKey
                            ? ruleId + ":s" + schoolId + ":" + today
                            : ruleId + ":y" + schoolYear + ":s" + schoolId + ":c" + count;
                    items.add(new TodoItem(
                            key, ruleId, title, description, severity, count,
                            hrefForSchool.apply(schoolId), schoolId, schoolNames.getOrDefault(schoolId, "School"),
                            false, null, false, !datedKey));
                });
        return items;
    }

    private static List<TodoItem> groupPairs(
            String ruleId,
            String title,
            String description,
            PermissionScope scope,
            long schoolYear,
            LocalDate today,
            Map<Long, String> schoolNames,
            Map<Long, CountPair> bySchool,
            boolean datedKey,
            Function<Boolean, TodoSeverity> severityForUrgent,
            Function<Long, String> hrefForSchool) {
        if (scope.districtWide()) {
            long total = bySchool.values().stream().mapToLong(CountPair::total).sum();
            if (total <= 0) {
                return List.of();
            }
            boolean hasUrgent = bySchool.values().stream().anyMatch(p -> p.urgent() > 0);
            String key = datedKey
                    ? ruleId + ":district:" + today
                    : ruleId + ":y" + schoolYear + ":district:c" + total;
            return List.of(new TodoItem(
                    key, ruleId, title, description, severityForUrgent.apply(hasUrgent), total,
                    hrefForSchool.apply(null), null, "All schools", false, null, false, !datedKey));
        }
        List<TodoItem> items = new ArrayList<>();
        bySchool.entrySet().stream()
                .filter(e -> scope.covers(e.getKey()) && e.getValue().total() > 0)
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> {
                    long schoolId = e.getKey();
                    CountPair pair = e.getValue();
                    String key = datedKey
                            ? ruleId + ":s" + schoolId + ":" + today
                            : ruleId + ":y" + schoolYear + ":s" + schoolId + ":c" + pair.total();
                    items.add(new TodoItem(
                            key, ruleId, title, description, severityForUrgent.apply(pair.urgent() > 0), pair.total(),
                            hrefForSchool.apply(schoolId), schoolId, schoolNames.getOrDefault(schoolId, "School"),
                            false, null, false, !datedKey));
                });
        return items;
    }

    private static List<DoseRecord> loadDoses(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT cvx_code, vaccine_group, administered_on, disease_history_verified
                        FROM dbo.health_immunization_doses
                        WHERE student_id = ? AND voided_at IS NULL
                        """)
                .param(studentId)
                .query((rs, n) -> new DoseRecord(
                        rs.getString(1), rs.getString(2),
                        rs.getDate(3).toLocalDate(), rs.getBoolean(4)))
                .list();
    }

    private static List<WaiverRecord> loadWaivers(JdbcClient jdbc, long studentId, long schoolYearId) {
        return jdbc.sql("""
                        SELECT waiver_type, exempted_vaccine_groups_json, lhd_certified, lhd_jurisdiction_code,
                               lhd_certified_on, physician_name, is_permanent, effective_on, expires_on, cohort_milestone
                        FROM dbo.health_immunization_waivers
                        WHERE student_id = ? AND school_year_id = ? AND revoked_at IS NULL
                        """)
                .params(studentId, schoolYearId)
                .query((rs, n) -> {
                    Date lhdDate = rs.getDate("lhd_certified_on");
                    Date exp = rs.getDate("expires_on");
                    List<String> groups = JSON.readValue(rs.getString("exempted_vaccine_groups_json"), STRING_LIST);
                    return new WaiverRecord(
                            rs.getString("waiver_type"), groups,
                            rs.getBoolean("lhd_certified"), rs.getString("lhd_jurisdiction_code"),
                            lhdDate != null ? lhdDate.toLocalDate() : null, rs.getString("physician_name"),
                            rs.getBoolean("is_permanent"), rs.getDate("effective_on").toLocalDate(),
                            exp != null ? exp.toLocalDate() : null, rs.getString("cohort_milestone"));
                })
                .list();
    }

    private static List<ScreeningRecord> loadScreenings(JdbcClient jdbc, long studentId, long schoolYearId) {
        return jdbc.sql("""
                        SELECT screening_type, screened_on, result, koha_treatment_class
                        FROM dbo.health_screenings
                        WHERE student_id = ? AND school_year_id = ?
                        """)
                .params(studentId, schoolYearId)
                .query((rs, n) -> {
                    Date d = rs.getDate("screened_on");
                    return new ScreeningRecord(
                            rs.getString(1), d != null ? d.toLocalDate() : null,
                            rs.getString(3), rs.getString(4));
                })
                .list();
    }

    private static StateCompliancePack resolvePack(String stateCode) {
        StateCompliancePackRegistry registry = StateCompliancePackRegistry.fromServiceLoader();
        String wanted = stateCode == null ? "MI" : stateCode.trim().toUpperCase(Locale.ROOT);
        return registry.keys().stream()
                .filter(k -> k.stateCode().equalsIgnoreCase(wanted))
                .max(Comparator.comparingInt(PackKey::schoolYearStart))
                .flatMap(k -> registry.find(k.stateCode(), k.schoolYearStart()))
                .orElseGet(Michigan2026StatePack::new);
    }

    private static String formatBps(int bps) {
        int whole = bps / 100;
        int frac = bps % 100;
        return frac == 0 ? whole + "%" : String.format(Locale.ROOT, "%d.%02d%%", whole, frac);
    }
}
