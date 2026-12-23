package org.hydrogen.domain.athletics;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.sql.Date;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.athletics.AthleticsModels.ActivityTeamRow;
import org.hydrogen.domain.athletics.AthleticsModels.AddRosterMemberRequest;
import org.hydrogen.domain.athletics.AthleticsModels.AthleticClearanceRow;
import org.hydrogen.domain.athletics.AthleticsModels.CoachSheetRow;
import org.hydrogen.domain.athletics.AthleticsModels.EligibilityAuditRunDetail;
import org.hydrogen.domain.athletics.AthleticsModels.EligibilityAuditStudentRow;
import org.hydrogen.domain.athletics.AthleticsModels.SaveTeamRequest;
import org.hydrogen.domain.athletics.AthleticsModels.UpsertClearanceRequest;
import org.hydrogen.domain.athletics.MhsaaEligibilityAuditService.AcademicStanding;
import org.hydrogen.domain.athletics.MhsaaEligibilityAuditService.EvaluatedAuditRow;
import org.hydrogen.domain.athletics.MhsaaEligibilityAuditService.RosterTarget;
import org.hydrogen.domain.grading.transcript.TranscriptSummaryService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server + boundary verification for {@link MhsaaEligibilityAuditService} and
 * {@link AthleticsRosterAndClearanceService} ({@code V092}):
 * <ul>
 *   <li>Exact 66.00% MHSAA credit-passing boundary ({@code 66.000} eligible vs {@code 65.999} ineligible);</li>
 *   <li>Exact {@code 2.000} GPA threshold ({@code 2.000} eligible vs below {@code 2.000} ineligible);</li>
 *   <li>MHSAA April-15 physical validity cutoff and 30-day {@code expiring_soon} window;</li>
 *   <li>Stigma-free {@code fee_cleared} boolean with zero dollar balance or waiver reason exposure;</li>
 *   <li>Zero Tier-3 {@code dbo.health_clinical_notes} leakage across clearances, audits, and coach sheets;</li>
 *   <li>Idempotent scheduled weekly audits vs append-only manual audit snapshots.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MhsaaEligibilityAuditServiceTest {

    private static final LocalDate AUDIT_WEEK_OF = LocalDate.of(2026, 10, 12);
    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-10-12T12:00:00Z"), ZoneOffset.UTC);
    private static final String CLINICAL_SENTINEL = "SENTINEL_TIER3_CLINICAL_DIAGNOSIS_9201_DO_NOT_LEAK";
    private static final String WAIVER_SENTINEL = "SENTINEL_HARDSHIP_WAIVER_CONFIDENTIAL_9201";

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static AthleticsAccessService accessService;
    private static AthleticsRosterAndClearanceService rosterService;
    private static MhsaaEligibilityAuditService auditService;

    private static long districtId;
    private static long schoolId;
    private static long schoolYearId;
    private static long termId;
    private static long gradingPeriodId;

    private static long adUserId;
    private static long nurseUserId;
    private static long coachUserId;
    private static long teamId;

    private static long studentBoundaryPassId;
    private static long studentBoundaryFailId;
    private static long studentLowGpaId;
    private static long studentPreApril15Id;
    private static long studentExpiringSoonId;
    private static long studentFeePendingId;
    private static long studentFeeWaivedId;

    @BeforeAll
    static void migrateAndSeed() {
        dbName = SharedSqlServer.createDatabase("t208_mhsaa_audit");
        ds = pool(dbName);
        jdbc = JdbcClient.create(ds);

        TenantDescriptor tenant = new TenantDescriptor(
                "mhsaa-test", "MHSAA Audit District", Set.of("mhsaa-test.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        accessService = new AthleticsAccessService(new StudentScopeService());
        rosterService = new AthleticsRosterAndClearanceService(accessService, new AppLockService(), FIXED_CLOCK);
        auditService = new MhsaaEligibilityAuditService(
                accessService, new AppLockService(), new TranscriptSummaryService(), FIXED_CLOCK);

        districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'mhsaa-test', N'MHSAA Audit District')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Lakeshore High', N'09201')");
        schoolYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        termId = insert(
                "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) "
                        + "VALUES (" + schoolYearId + ", N'Semester 1', '2026-08-25', '2027-01-22')");
        gradingPeriodId = insert(
                "INSERT INTO dbo.grading_periods (school_year_id, school_id, term_id, code, name, starts_on, ends_on, status) "
                        + "VALUES (" + schoolYearId + ", " + schoolId + ", " + termId
                        + ", N'MP1', N'Marking Period 1', '2026-08-25', '2026-11-06', N'open')");

        adUserId = userWithRole("ad@mhsaa.test", "Alex Director", "athletic_director", schoolId);
        nurseUserId = userWithRole("nurse@mhsaa.test", "Taylor Nurse", "school_nurse", schoolId);
        coachUserId = userWithRole("coach@mhsaa.test", "Coach Morgan", "teacher", schoolId);

        ActivityTeamRow team = rosterService.createTeam(ds, adUserId, new SaveTeamRequest(
                schoolId,
                schoolYearId,
                AthleticsModels.TEAM_TYPE_ATHLETICS,
                AthleticsModels.SEASON_FALL,
                "Varsity Track",
                AthleticsModels.LEVEL_VARSITY,
                coachUserId,
                null,
                AthleticsModels.DEFAULT_MHSAA_CREDIT_PCT_MIN,
                AthleticsModels.DEFAULT_MIN_GPA,
                true,
                true));
        teamId = team.id();

        // Courses with fractional credits to hit exact 66.000% (3.30 / 5.00) and < 66.00% (3.29 / 5.00).
        long secPass330 = createSectionWithAssignment("TRK-330", "Honors Seminar", "3.30", "100.00");
        long secFail170 = createSectionWithAssignment("TRK-170", "Lab Workshop", "1.70", "100.00");
        long secPass329 = createSectionWithAssignment("TRK-329", "Core Seminar", "3.29", "100.00");
        long secFail171 = createSectionWithAssignment("TRK-171", "Applied Lab", "1.71", "100.00");
        long secCore100A = createSectionWithAssignment("ENG-101", "English 11", "1.00", "100.00");
        long secCore100B = createSectionWithAssignment("MTH-101", "Algebra II", "1.00", "100.00");

        // 1. Exact 66.000% credit pass (3.30 / 5.00) + GPA 2.640 + April 15 physical + Tier-3 clinical note.
        studentBoundaryPassId = seedRosteredStudent("ATH-01", "Maya", "PassBoundary", "11");
        scoreStudent(secPass330, studentBoundaryPassId, "95.00"); // A (4.0), earns 3.30 cr
        scoreStudent(secFail170, studentBoundaryPassId, "40.00"); // F (0.0), earns 0.00 cr -> 3.30/5.00 = 66.000%, GPA 2.640
        rosterService.upsertClearance(ds, nurseUserId, schoolId, new UpsertClearanceRequest(
                studentBoundaryPassId, schoolYearId,
                LocalDate.of(2026, 4, 15), null,
                LocalDate.of(2026, 8, 20), LocalDate.of(2026, 8, 20)));
        jdbc.sql("""
                INSERT INTO dbo.health_clinical_notes (student_id, school_id, note_type, title, body_ciphertext, kek_version, author_user_id)
                VALUES (?, ?, N'sensitive_health', ?, ?, N'v1', ?)
                """).params(studentBoundaryPassId, schoolId, CLINICAL_SENTINEL, CLINICAL_SENTINEL, nurseUserId).update();

        // 2. Just below 66% (3.29 / 5.00 = 65.800%) + GPA 2.632 + cleared physical -> INELIGIBLE.
        studentBoundaryFailId = seedRosteredStudent("ATH-02", "Noah", "FailBoundary", "11");
        scoreStudent(secPass329, studentBoundaryFailId, "95.00"); // A (4.0), earns 3.29 cr
        scoreStudent(secFail171, studentBoundaryFailId, "40.00"); // F (0.0), earns 0.00 cr -> 65.800% < 66.00%
        rosterService.upsertClearance(ds, nurseUserId, schoolId, new UpsertClearanceRequest(
                studentBoundaryFailId, schoolYearId,
                LocalDate.of(2026, 5, 1), null,
                LocalDate.of(2026, 8, 20), LocalDate.of(2026, 8, 20)));

        // 3. Passing 100% of credits with D (1.000 GPA < 2.000) -> INELIGIBLE (gpa_below_min).
        studentLowGpaId = seedRosteredStudent("ATH-03", "Liam", "LowGpa", "10");
        scoreStudent(secCore100A, studentLowGpaId, "65.00"); // D (1.000 GPA, earns credit)
        scoreStudent(secCore100B, studentLowGpaId, "65.00"); // D (1.000 GPA, earns credit) -> 100.000% pass, 1.000 GPA
        rosterService.upsertClearance(ds, nurseUserId, schoolId, new UpsertClearanceRequest(
                studentLowGpaId, schoolYearId,
                LocalDate.of(2026, 5, 10), null,
                LocalDate.of(2026, 8, 20), LocalDate.of(2026, 8, 20)));

        // 4. Physical exam on April 14 (one day BEFORE MHSAA April 15 cutoff) -> expired -> INELIGIBLE.
        studentPreApril15Id = seedRosteredStudent("ATH-04", "Chloe", "PreApril15", "11");
        scoreStudent(secCore100A, studentPreApril15Id, "92.00");
        scoreStudent(secCore100B, studentPreApril15Id, "90.00");
        rosterService.upsertClearance(ds, nurseUserId, schoolId, new UpsertClearanceRequest(
                studentPreApril15Id, schoolYearId,
                LocalDate.of(2026, 4, 14), null,
                LocalDate.of(2026, 8, 20), LocalDate.of(2026, 8, 20)));

        // 5. Physical expiring within 30 days (2026-11-05 is 24 days after 2026-10-12) -> expiring_soon -> PROBATION.
        studentExpiringSoonId = seedRosteredStudent("ATH-05", "Ethan", "ExpiringSoon", "12");
        scoreStudent(secCore100A, studentExpiringSoonId, "88.00");
        scoreStudent(secCore100B, studentExpiringSoonId, "86.00");
        rosterService.upsertClearance(ds, nurseUserId, schoolId, new UpsertClearanceRequest(
                studentExpiringSoonId, schoolYearId,
                LocalDate.of(2026, 5, 1), LocalDate.of(2026, 11, 5),
                LocalDate.of(2026, 8, 20), LocalDate.of(2026, 8, 20)));

        // 6. Open athletics pay-to-participate obligation ($125.00) -> fee_cleared = false -> PROBATION.
        long feeCatalogId = insert("""
                INSERT INTO dbo.fee_catalog_items
                    (school_id, item_code, title, fee_category, default_amount, fund_code, gl_revenue_account)
                VALUES (%d, N'ATH-PTP', N'Pay to Participate', N'athletics', 125.00, N'11', N'11-0173-0000-000-0000-00000')
                """.formatted(schoolId));

        studentFeePendingId = seedRosteredStudent("ATH-06", "Sofia", "FeePending", "10");
        scoreStudent(secCore100A, studentFeePendingId, "90.00");
        scoreStudent(secCore100B, studentFeePendingId, "88.00");
        rosterService.upsertClearance(ds, nurseUserId, schoolId, new UpsertClearanceRequest(
                studentFeePendingId, schoolYearId,
                LocalDate.of(2026, 5, 2), null,
                LocalDate.of(2026, 8, 20), LocalDate.of(2026, 8, 20)));
        long acctPending = insert("INSERT INTO dbo.fee_student_accounts (student_id, current_balance) VALUES ("
                + studentFeePendingId + ", 125.00)");
        insert("""
                INSERT INTO dbo.fee_student_obligations
                    (account_id, student_id, school_id, school_year_id, fee_catalog_id, description,
                     fee_category, fund_code, gl_revenue_account, assessed_amount, remaining_balance, status)
                VALUES (%d, %d, %d, %d, %d, N'Varsity Track Fee $125.00',
                        N'athletics', N'11', N'11-0173-0000-000-0000-00000', 125.00, 125.00, N'open')
                """.formatted(acctPending, studentFeePendingId, schoolId, schoolYearId, feeCatalogId));

        // 7. Waived athletics obligation (remaining_balance = 0.00, status = waived) -> fee_cleared = true, zero waiver leak.
        studentFeeWaivedId = seedRosteredStudent("ATH-07", "Devon", "FeeWaived", "12");
        scoreStudent(secCore100A, studentFeeWaivedId, "75.00"); // C (2.000 GPA exact boundary!)
        scoreStudent(secCore100B, studentFeeWaivedId, "75.00"); // C (2.000 GPA exact boundary!)
        rosterService.upsertClearance(ds, nurseUserId, schoolId, new UpsertClearanceRequest(
                studentFeeWaivedId, schoolYearId,
                LocalDate.of(2026, 5, 3), null,
                LocalDate.of(2026, 8, 20), LocalDate.of(2026, 8, 20)));
        long acctWaived = insert("INSERT INTO dbo.fee_student_accounts (student_id, current_balance) VALUES ("
                + studentFeeWaivedId + ", 0.00)");
        insert("""
                INSERT INTO dbo.fee_student_obligations
                    (account_id, student_id, school_id, school_year_id, fee_catalog_id, description,
                     fee_category, fund_code, gl_revenue_account, assessed_amount, waived_amount, remaining_balance, status)
                VALUES (%d, %d, %d, %d, %d, N'%s',
                        N'athletics', N'11', N'11-0173-0000-000-0000-00000', 125.00, 125.00, 0.00, N'waived')
                """.formatted(acctWaived, studentFeeWaivedId, schoolId, schoolYearId, feeCatalogId, WAIVER_SENTINEL));
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    @Order(1)
    void pureBoundaryRulesEnforceExact66000Vs65999And2000GpaAndApril15Physical() {
        RosterTarget target = new RosterTarget(
                1L, 10L, AthleticsModels.ROSTER_ACTIVE,
                new BigDecimal("66.00"), new BigDecimal("2.000"), true, true);

        // Exact 66.000% + 2.000 GPA -> eligible
        EvaluatedAuditRow at66000 = MhsaaEligibilityAuditService.evaluateEligibility(
                target,
                new AcademicStanding(new BigDecimal("6.00"), new BigDecimal("3.96"), new BigDecimal("66.000"), new BigDecimal("2.000")),
                AthleticsModels.CLEARANCE_CLEARED,
                true);
        assertThat(at66000.eligibilityStatus()).isEqualTo(AthleticsModels.ELIGIBILITY_ELIGIBLE);
        assertThat(at66000.reasonCodes()).isEmpty();

        // Exact 65.999% + 2.000 GPA -> ineligible (credit_load_below_min)
        EvaluatedAuditRow at65999 = MhsaaEligibilityAuditService.evaluateEligibility(
                target,
                new AcademicStanding(new BigDecimal("6.00"), new BigDecimal("3.96"), new BigDecimal("65.999"), new BigDecimal("2.000")),
                AthleticsModels.CLEARANCE_CLEARED,
                true);
        assertThat(at65999.eligibilityStatus()).isEqualTo(AthleticsModels.ELIGIBILITY_INELIGIBLE);
        assertThat(at65999.reasonCodes()).containsExactly(AthleticsModels.REASON_CREDIT_LOAD_BELOW_MIN);

        // Exact 1.999 GPA + 100.000% credits -> ineligible (gpa_below_min)
        EvaluatedAuditRow at1999Gpa = MhsaaEligibilityAuditService.evaluateEligibility(
                target,
                new AcademicStanding(new BigDecimal("6.00"), new BigDecimal("6.00"), new BigDecimal("100.000"), new BigDecimal("1.999")),
                AthleticsModels.CLEARANCE_CLEARED,
                true);
        assertThat(at1999Gpa.eligibilityStatus()).isEqualTo(AthleticsModels.ELIGIBILITY_INELIGIBLE);
        assertThat(at1999Gpa.reasonCodes()).containsExactly(AthleticsModels.REASON_GPA_BELOW_MIN);

        // MHSAA April-15 physical validity + 30-day expiring_soon boundary.
        LocalDate syStart = LocalDate.of(2026, 8, 25);
        LocalDate syEnd = LocalDate.of(2027, 6, 15);
        assertThat(AthleticsModels.deriveClearanceStatus(
                LocalDate.of(2026, 4, 14), null,
                LocalDate.of(2026, 8, 1), LocalDate.of(2026, 8, 1),
                syStart, syEnd, LocalDate.of(2026, 10, 12)))
                .isEqualTo(AthleticsModels.CLEARANCE_EXPIRED);
        assertThat(AthleticsModels.deriveClearanceStatus(
                LocalDate.of(2026, 4, 15), null,
                LocalDate.of(2026, 8, 1), LocalDate.of(2026, 8, 1),
                syStart, syEnd, LocalDate.of(2026, 10, 12)))
                .isEqualTo(AthleticsModels.CLEARANCE_CLEARED);
        assertThat(AthleticsModels.deriveClearanceStatus(
                LocalDate.of(2026, 4, 15), null,
                LocalDate.of(2026, 8, 1), LocalDate.of(2026, 8, 1),
                syStart, syEnd, LocalDate.of(2027, 6, 1)))
                .isEqualTo(AthleticsModels.CLEARANCE_EXPIRING_SOON);
    }

    @Test
    @Order(2)
    void liveSqlWeeklyAuditEvaluatesThresholdsClearancesFeesAndZeroClinicalLeakage() {
        EligibilityAuditRunDetail detail = auditService.runWeeklyAudit(
                ds, schoolId, AUDIT_WEEK_OF, null, AthleticsModels.TRIGGER_SCHEDULED);

        assertThat(detail.run().triggerSource()).isEqualTo(AthleticsModels.TRIGGER_SCHEDULED);
        assertThat(detail.run().totalStudents()).isEqualTo(7);
        assertThat(detail.run().eligibleCount()).isEqualTo(2);
        assertThat(detail.run().probationCount()).isEqualTo(2);
        assertThat(detail.run().ineligibleCount()).isEqualTo(3);

        Map<Long, EligibilityAuditStudentRow> byStudent = detail.rows().stream()
                .collect(Collectors.toMap(EligibilityAuditStudentRow::studentId, Function.identity()));

        // 1. Exact 66.000% passing -> ELIGIBLE
        EligibilityAuditStudentRow passRow = byStudent.get(studentBoundaryPassId);
        assertThat(passRow.creditPassPct()).isEqualByComparingTo("66.000");
        assertThat(passRow.termGpa()).isGreaterThanOrEqualTo(new BigDecimal("2.000"));
        assertThat(passRow.clearanceStatus()).isEqualTo(AthleticsModels.CLEARANCE_CLEARED);
        assertThat(passRow.feeCleared()).isTrue();
        assertThat(passRow.eligibilityStatus()).isEqualTo(AthleticsModels.ELIGIBILITY_ELIGIBLE);
        assertThat(passRow.reasonCodes()).isEmpty();

        // 2. 65.800% (< 66.00%) -> INELIGIBLE (credit_load_below_min)
        EligibilityAuditStudentRow failCreditRow = byStudent.get(studentBoundaryFailId);
        assertThat(failCreditRow.creditPassPct()).isLessThan(new BigDecimal("66.000"));
        assertThat(failCreditRow.eligibilityStatus()).isEqualTo(AthleticsModels.ELIGIBILITY_INELIGIBLE);
        assertThat(failCreditRow.reasonCodes()).contains(AthleticsModels.REASON_CREDIT_LOAD_BELOW_MIN);

        // 3. 100.000% credits passed but 1.000 GPA (< 2.000) -> INELIGIBLE (gpa_below_min)
        EligibilityAuditStudentRow lowGpaRow = byStudent.get(studentLowGpaId);
        assertThat(lowGpaRow.creditPassPct()).isEqualByComparingTo("100.000");
        assertThat(lowGpaRow.termGpa()).isLessThan(new BigDecimal("2.000"));
        assertThat(lowGpaRow.eligibilityStatus()).isEqualTo(AthleticsModels.ELIGIBILITY_INELIGIBLE);
        assertThat(lowGpaRow.reasonCodes()).contains(AthleticsModels.REASON_GPA_BELOW_MIN);

        // 4. Pre-April-15 physical -> expired -> INELIGIBLE (clearance_expired)
        EligibilityAuditStudentRow expiredPhysRow = byStudent.get(studentPreApril15Id);
        assertThat(expiredPhysRow.clearanceStatus()).isEqualTo(AthleticsModels.CLEARANCE_EXPIRED);
        assertThat(expiredPhysRow.eligibilityStatus()).isEqualTo(AthleticsModels.ELIGIBILITY_INELIGIBLE);
        assertThat(expiredPhysRow.reasonCodes()).contains(AthleticsModels.REASON_CLEARANCE_EXPIRED);

        // 5. Physical expiring within 30 days -> expiring_soon -> PROBATION
        EligibilityAuditStudentRow expSoonRow = byStudent.get(studentExpiringSoonId);
        assertThat(expSoonRow.clearanceStatus()).isEqualTo(AthleticsModels.CLEARANCE_EXPIRING_SOON);
        assertThat(expSoonRow.eligibilityStatus()).isEqualTo(AthleticsModels.ELIGIBILITY_PROBATION);
        assertThat(expSoonRow.reasonCodes()).contains(AthleticsModels.REASON_CLEARANCE_EXPIRING_SOON);

        // 6. Open athletics fee -> fee_cleared = false -> PROBATION (stigma-free boolean only)
        EligibilityAuditStudentRow feePendingRow = byStudent.get(studentFeePendingId);
        assertThat(feePendingRow.feeCleared()).isFalse();
        assertThat(feePendingRow.eligibilityStatus()).isEqualTo(AthleticsModels.ELIGIBILITY_PROBATION);
        assertThat(feePendingRow.reasonCodes()).contains(AthleticsModels.REASON_FEE_PENDING);

        // 7. Waived athletics fee + exact 2.000 GPA -> fee_cleared = true -> ELIGIBLE
        EligibilityAuditStudentRow feeWaivedRow = byStudent.get(studentFeeWaivedId);
        assertThat(feeWaivedRow.feeCleared()).isTrue();
        assertThat(feeWaivedRow.termGpa()).isEqualByComparingTo("2.000");
        assertThat(feeWaivedRow.eligibilityStatus()).isEqualTo(AthleticsModels.ELIGIBILITY_ELIGIBLE);

        // Verify zero Tier-3 health_clinical_notes or dollar/waiver leakage across ALL domain responses.
        List<AthleticClearanceRow> clearances =
                rosterService.listClearances(ds, coachUserId, schoolId, schoolYearId, "all", AUDIT_WEEK_OF);
        List<CoachSheetRow> coachSheet =
                rosterService.loadCoachEligibilitySheet(ds, coachUserId, schoolId, teamId, detail.run().id());

        String serializedAll = detail.toString() + clearances.toString() + coachSheet.toString();
        assertThat(serializedAll)
                .doesNotContain(CLINICAL_SENTINEL)
                .doesNotContain(WAIVER_SENTINEL)
                .doesNotContain("125.00");
    }

    @Test
    @Order(3)
    void scheduledWeeklyAuditIsIdempotentWhileManualAuditAppendsNewSnapshot() {
        EligibilityAuditRunDetail firstScheduled = auditService.runWeeklyAudit(
                ds, schoolId, AUDIT_WEEK_OF, null, AthleticsModels.TRIGGER_SCHEDULED);
        EligibilityAuditRunDetail secondScheduled = auditService.runWeeklyAudit(
                ds, schoolId, AUDIT_WEEK_OF, null, AthleticsModels.TRIGGER_SCHEDULED);
        assertThat(secondScheduled.run().id()).isEqualTo(firstScheduled.run().id());

        EligibilityAuditRunDetail manualRun = auditService.runWeeklyAudit(
                ds, schoolId, AUDIT_WEEK_OF, adUserId, AthleticsModels.TRIGGER_MANUAL);
        assertThat(manualRun.run().id()).isNotEqualTo(firstScheduled.run().id());
        assertThat(manualRun.run().triggerSource()).isEqualTo(AthleticsModels.TRIGGER_MANUAL);
        assertThat(manualRun.run().createdByUserId()).isEqualTo(adUserId);

        assertThat(auditService.listAuditRuns(ds, adUserId, schoolId, schoolYearId, 10)).hasSize(2);
    }

    // ---- Seeding Helpers -------------------------------------------------------------------------------

    private static long seedRosteredStudent(String sisId, String firstName, String lastName, String grade) {
        long sid = insert("""
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                VALUES (%d, N'%s', N'%s', N'%s', N'%s', N'active')
                """.formatted(schoolId, sisId, firstName, lastName, grade));
        jdbc.sql("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, start_date, is_primary, enrollment_role, fte, status)
                VALUES (?, ?, ?, ?, '2026-08-25', 1, N'home', 1.00, N'active')
                """).params(sid, schoolId, schoolYearId, grade).update();
        rosterService.addRosterMember(ds, adUserId, new AddRosterMemberRequest(
                teamId, sid, AthleticsModels.ROSTER_ACTIVE, LocalDate.of(2026, 9, 1), null, null));
        return sid;
    }

    private static long createSectionWithAssignment(
            String courseCode, String title, String credits, String pointsPossible) {
        long courseId = insert("""
                INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits)
                VALUES (%d, %d, N'%s', N'%s', %s)
                """.formatted(districtId, schoolId, courseCode, title, credits));
        long sectionId = insert("""
                INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active)
                VALUES (%d, %d, %d, %d, N'01', N'101', 1)
                """.formatted(schoolYearId, termId, schoolId, courseId));
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionId, coachUserId).update();
        insert("""
                INSERT INTO dbo.assignments
                    (section_id, grading_period_id, title, points_possible, due_date, counts_in_grade, extra_credit, published, active)
                VALUES (%d, %d, N'Unit Exam', %s, '2026-10-01', 1, 0, 1, 1)
                """.formatted(sectionId, gradingPeriodId, pointsPossible));
        return sectionId;
    }

    private static void scoreStudent(long sectionId, long studentId, String rawScore) {
        jdbc.sql("""
                INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status)
                VALUES (?, ?, '2026-08-25', N'active')
                """).params(studentId, sectionId).update();
        long assignId = jdbc.sql("SELECT TOP (1) id FROM dbo.assignments WHERE section_id = ? ORDER BY id ASC")
                .param(sectionId).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO dbo.gradebook_scores (assignment_id, student_id, raw_score, status_code)
                VALUES (?, ?, ?, N'scored')
                """).params(assignId, studentId, new BigDecimal(rawScore)).update();
    }

    private static long userWithRole(String email, String displayName, String roleKey, Long schoolScope) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, r.id, ?, 1 FROM dbo.roles AS r WHERE r.role_key COLLATE DATABASE_DEFAULT = ?
                """).params(uid, schoolScope, roleKey).update();
        if (schoolScope != null) {
            jdbc.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)")
                    .params(uid, schoolScope).update();
        }
        return uid;
    }

    private static long insert(String sql) {
        return jdbc.sql("SET NOCOUNT ON; " + sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);")
                .query(Long.class)
                .single();
    }

    private static HikariDataSource pool(String db) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(SharedSqlServer.jdbcUrl(db));
        cfg.setUsername(SharedSqlServer.username());
        cfg.setPassword(SharedSqlServer.password());
        cfg.setMaximumPoolSize(6);
        return new HikariDataSource(cfg);
    }
}
