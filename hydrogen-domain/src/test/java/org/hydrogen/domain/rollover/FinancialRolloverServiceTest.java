package org.hydrogen.domain.rollover;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.rollover.FinancialRolloverModels.PreviewRolloverRequest;
import org.hydrogen.domain.rollover.FinancialRolloverModels.ResolveGraduatingItemRequest;
import org.hydrogen.domain.rollover.FinancialRolloverModels.RolloverItemView;
import org.hydrogen.domain.rollover.FinancialRolloverModels.RolloverRunDetail;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server domain verification for {@link FinancialRolloverService} ({@code V092}):
 * <ul>
 *   <li>Permission gate ({@code rollover.financial});</li>
 *   <li>Read-only dry-run preview computing Fund 11, Fund 29, and Fund 25 breakdowns without ledger writes;</li>
 *   <li>Atomic execution posting immutable carry-forward entries and balanced Fund 11/29 GL journal lines,
 *       strictly isolated from Fund 25 cafeteria ledger entries;</li>
 *   <li>Idempotent retry returning {@code alreadyExecuted = true} with zero duplicate ledger postings;</li>
 *   <li>Graduating-senior closeout: {@code pending_refund} &rarr; {@code settled} refund,
 *       same-fund {@code sibling_transfer} (rejecting non-siblings), {@code write_off}, and
 *       {@code graduated_pending_closeout} &rarr; {@code closed} cafeteria account lifecycle.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class FinancialRolloverServiceTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2027-06-20T15:00:00Z"), ZoneOffset.UTC);

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static FinancialRolloverService service;

    private static long schoolId;
    private static long sourceYearId;
    private static long targetYearId;
    private static long enrollmentRunId;

    private static long bookkeeperId;
    private static long teacherId;

    private static long returningStudentA;
    private static long returningStudentB;
    private static long graduatingSeniorC;
    private static long graduatingSeniorD;

    private static long rolloverRunId;

    @BeforeAll
    static void migrateAndSeed() {
        dbName = SharedSqlServer.createDatabase("t208_fin_rollover");
        ds = pool(dbName);
        jdbc = JdbcClient.create(ds);

        TenantDescriptor tenant = new TenantDescriptor(
                "fin-rollover", "Financial Rollover District", Set.of("fin-rollover.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        service = new FinancialRolloverService(new AppLockService(), FIXED_CLOCK);

        long distId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'fin-rollover', N'Financial Rollover District')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + distId + ", N'Riverbend High', N'09255')");
        sourceYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        targetYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2027-28', '2027-08-25', '2028-06-15', 0)");

        bookkeeperId = userWithRole("bookkeeper@fin.test", "Sam Bookkeeper", "bookkeeper", null);
        teacherId = userWithRole("teacher@fin.test", "Pat Teacher", "teacher", schoolId);

        long catFund11 = insert("""
                INSERT INTO dbo.fee_catalog_items
                    (school_id, item_code, title, fee_category, default_amount, fund_code, gl_revenue_account)
                VALUES (%d, N'LAB-11', N'Science Lab Fee', N'course_lab', 45.00, N'11', N'11-0173-0000-000-0000-00000')
                """.formatted(schoolId));
        long catFund29 = insert("""
                INSERT INTO dbo.fee_catalog_items
                    (school_id, item_code, title, fee_category, default_amount, fund_code, gl_revenue_account)
                VALUES (%d, N'CLUB-29', N'Robotics Club Dues', N'activity_club', 30.00, N'29', N'29-0179-0000-000-0000-00000')
                """.formatted(schoolId));

        // 1. Returning student A (grade 10): Fund 11 unpaid $45.00 + Fund 25 lunch credit +$18.50.
        returningStudentA = seedStudent("FR-101", "Ava", "Carter", "10");
        seedFeeBalance(returningStudentA, catFund11, "11", "45.00", "45.00", "open");
        seedCafeteriaBalance(returningStudentA, 1850L);

        // 2. Returning student B (grade 9): Fund 29 unpaid $30.00 + Fund 25 meal debt -$6.25.
        returningStudentB = seedStudent("FR-102", "Ben", "Foster", "09");
        seedFeeBalance(returningStudentB, catFund29, "29", "30.00", "30.00", "open");
        seedCafeteriaBalance(returningStudentB, -625L);

        // 3. Graduating senior C (grade 12, household sibling of A): Fund 11 credit -$20.00 + Fund 25 credit +$14.75.
        graduatingSeniorC = seedStudent("FR-103", "Clara", "Carter", "12");
        seedFeeCredit(graduatingSeniorC, "-20.00");
        seedCafeteriaBalance(graduatingSeniorC, 1475L);

        // Link Senior C and Returning Student A via shared guardian (verified active household siblings).
        long guardianId = insert("""
                INSERT INTO dbo.guardians (first_name, last_name, email, preferred_language)
                VALUES (N'Morgan', N'Carter', N'morgan.carter@fin.test', N'en')
                """);
        jdbc.sql("""
                INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, flags_json)
                VALUES (?, ?, N'mother', N'[]'), (?, ?, N'mother', N'[]')
                """).params(returningStudentA, guardianId, graduatingSeniorC, guardianId).update();

        // 4. Graduating senior D (grade 12): Fund 11 unpaid $35.00 + Fund 25 negative meal debt -$9.50.
        graduatingSeniorD = seedStudent("FR-104", "Derek", "Hayes", "12");
        seedFeeBalance(graduatingSeniorD, catFund11, "11", "35.00", "35.00", "open");
        seedCafeteriaBalance(graduatingSeniorD, -950L);

        // Link an executed V055 enrollment rollover run so progression is driven by explicit decisions.
        enrollmentRunId = insert("""
                INSERT INTO dbo.rollover_runs (source_school_year_id, target_school_year_id, status, total_students, created_by_user_id)
                VALUES (%d, %d, N'executed', 4, %d)
                """.formatted(sourceYearId, targetYearId, bookkeeperId));
        insertDecision(returningStudentA, "10", "promote", "11");
        insertDecision(returningStudentB, "09", "promote", "10");
        insertDecision(graduatingSeniorC, "12", "graduate", null);
        insertDecision(graduatingSeniorD, "12", "graduate", null);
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
    void unauthorizedRoleIsDeniedAndDryRunPreviewComputesExactFundTotalsWithoutLedgerWrites() {
        assertThat(service.hasFinancialRolloverAccess(ds, teacherId)).isFalse();
        assertThatThrownBy(() -> service.previewRollover(
                ds, teacherId, new PreviewRolloverRequest(sourceYearId, targetYearId, FinancialRolloverModels.SCOPE_BOTH)))
                .isInstanceOf(SecurityException.class);

        int feeTxBefore = count("dbo.fee_ledger_transactions");
        int feeGlBefore = count("dbo.fee_gl_journal_lines");
        int cafTxBefore = count("dbo.cafeteria_ledger_transactions");

        RolloverRunDetail preview = service.previewRollover(
                ds,
                bookkeeperId,
                new PreviewRolloverRequest(
                        sourceYearId, targetYearId, FinancialRolloverModels.SCOPE_BOTH, enrollmentRunId));
        rolloverRunId = preview.run().id();

        assertThat(preview.run().isPreview()).isTrue();
        assertThat(preview.alreadyExecuted()).isFalse();
        assertThat(preview.run().totalItems()).isEqualTo(8);
        assertThat(preview.run().carryForwardCount()).isEqualTo(4);
        assertThat(preview.run().graduatingQueueCount()).isEqualTo(4);

        // Strict Fund 11 / Fund 29 vs Fund 25 separation in summary breakdown.
        assertThat(preview.run().feeCarryForwardCents()).isEqualTo(7500L); // $45.00 (F11) + $30.00 (F29)
        assertThat(preview.run().breakdown().fund11CarryForwardCents()).isEqualTo(4500L);
        assertThat(preview.run().breakdown().fund29CarryForwardCents()).isEqualTo(3000L);
        assertThat(preview.run().cafeteriaCarryForwardCents()).isEqualTo(1225L); // +$18.50 - $6.25 (F25)
        assertThat(preview.run().breakdown().fund25CarryForwardCents()).isEqualTo(1225L);
        assertThat(preview.run().graduatingCreditCents()).isEqualTo(3475L); // $20.00 fee credit + $14.75 lunch credit
        assertThat(preview.run().graduatingDebitCents()).isEqualTo(4450L); // $35.00 fee debt + $9.50 lunch debt

        // Dry-run preview must NOT write any ledger or GL rows or alter cafeteria account statuses.
        assertThat(count("dbo.fee_ledger_transactions")).isEqualTo(feeTxBefore);
        assertThat(count("dbo.fee_gl_journal_lines")).isEqualTo(feeGlBefore);
        assertThat(count("dbo.cafeteria_ledger_transactions")).isEqualTo(cafTxBefore);
        assertThat(cafeteriaStatus(graduatingSeniorC)).isEqualTo("active");
        assertThat(cafeteriaStatus(graduatingSeniorD)).isEqualTo("active");
    }

    @Test
    @Order(2)
    void atomicExecutionPostsIsolatedCarryForwardsTransitionsGraduatingAccountsAndIsIdempotentOnRetry() {
        RolloverRunDetail executed = service.executeRollover(ds, bookkeeperId, rolloverRunId);
        assertThat(executed.run().isExecuted()).isTrue();
        assertThat(executed.alreadyExecuted()).isFalse();

        // 1. Returning students retain exact balances after paired source-close / target-open carry-forwards.
        assertThat(feeBalance(returningStudentA)).isEqualByComparingTo("45.00");
        assertThat(feeBalance(returningStudentB)).isEqualByComparingTo("30.00");
        assertThat(cafeteriaBalance(returningStudentA)).isEqualTo(1850L);
        assertThat(cafeteriaBalance(returningStudentB)).isEqualTo(-625L);

        // 2. Fee carry-forwards wrote Fund 11 and Fund 29 balanced GL lines ONLY (zero Fund 25 in fee GL!).
        Integer fund25InFeeGl = jdbc.sql(
                        "SELECT COUNT(*) FROM dbo.fee_gl_journal_lines WHERE fund_code = N'25'")
                .query(Integer.class).single();
        assertThat(fund25InFeeGl).isZero();

        BigDecimal totalDebits = jdbc.sql("SELECT COALESCE(SUM(debit_amount), 0.00) FROM dbo.fee_gl_journal_lines")
                .query(BigDecimal.class).single();
        BigDecimal totalCredits = jdbc.sql("SELECT COALESCE(SUM(credit_amount), 0.00) FROM dbo.fee_gl_journal_lines")
                .query(BigDecimal.class).single();
        assertThat(totalDebits).isEqualByComparingTo(totalCredits);
        assertThat(totalDebits).isEqualByComparingTo("75.00");

        // 3. Cafeteria carry-forwards wrote year_end_carryforward rows in Fund 25 ledger only.
        Integer cafCarryRows = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.cafeteria_ledger_transactions
                        WHERE entry_type = N'year_end_carryforward'
                        """).query(Integer.class).single();
        assertThat(cafCarryRows).isEqualTo(4); // 2 students * (close + open)

        // 4. Graduating senior cafeteria accounts transitioned to graduated_pending_closeout.
        assertThat(cafeteriaStatus(graduatingSeniorC)).isEqualTo("graduated_pending_closeout");
        assertThat(cafeteriaStatus(graduatingSeniorD)).isEqualTo("graduated_pending_closeout");

        // 5. Idempotent retry must NOT duplicate any ledger or GL rows!
        int feeTxCount = count("dbo.fee_ledger_transactions");
        int feeGlCount = count("dbo.fee_gl_journal_lines");
        int cafTxCount = count("dbo.cafeteria_ledger_transactions");

        RolloverRunDetail retry = service.executeRollover(ds, bookkeeperId, rolloverRunId);
        assertThat(retry.alreadyExecuted()).isTrue();
        assertThat(count("dbo.fee_ledger_transactions")).isEqualTo(feeTxCount);
        assertThat(count("dbo.fee_gl_journal_lines")).isEqualTo(feeGlCount);
        assertThat(count("dbo.cafeteria_ledger_transactions")).isEqualTo(cafTxCount);
    }

    @Test
    @Order(3)
    void graduatingSeniorQueueSupportsRefundSameFundSiblingTransferWriteOffAndCsvExport() {
        RolloverRunDetail queue = service.loadGraduatingQueue(ds, bookkeeperId, rolloverRunId, null);
        assertThat(queue.items()).hasSize(4);

        RolloverItemView seniorCFeeCredit = findItem(queue.items(), graduatingSeniorC, FinancialRolloverModels.DOMAIN_FEES);
        RolloverItemView seniorCCafCredit = findItem(queue.items(), graduatingSeniorC, FinancialRolloverModels.DOMAIN_CAFETERIA);
        RolloverItemView seniorDFeeDebt = findItem(queue.items(), graduatingSeniorD, FinancialRolloverModels.DOMAIN_FEES);
        RolloverItemView seniorDCafDebt = findItem(queue.items(), graduatingSeniorD, FinancialRolloverModels.DOMAIN_CAFETERIA);

        assertThat(seniorCFeeCredit.disposition()).isEqualTo(FinancialRolloverModels.DISP_PENDING_REFUND);
        assertThat(seniorCCafCredit.disposition()).isEqualTo(FinancialRolloverModels.DISP_PENDING_REFUND);
        assertThat(seniorCCafCredit.eligibleSiblings())
                .extracting(s -> s.studentId())
                .containsExactly(returningStudentA);

        // 1. Non-sibling transfer rejected.
        assertThatThrownBy(() -> service.resolveGraduatingItem(
                ds, bookkeeperId, seniorCCafCredit.id(),
                new ResolveGraduatingItemRequest(
                        FinancialRolloverModels.DISP_SIBLING_TRANSFER, returningStudentB, "Invalid non-sibling")))
                .isInstanceOf(IllegalArgumentException.class);

        // 2. Fund 25 sibling_transfer: Senior C (+$14.75) -> Returning sibling A (stays strictly in Fund 25!).
        int feeTxBeforeSibTransfer = count("dbo.fee_ledger_transactions");
        RolloverItemView transferred = service.resolveGraduatingItem(
                ds, bookkeeperId, seniorCCafCredit.id(),
                new ResolveGraduatingItemRequest(
                        FinancialRolloverModels.DISP_SIBLING_TRANSFER, returningStudentA, "Transfer to sister Ava"));
        assertThat(transferred.disposition()).isEqualTo(FinancialRolloverModels.DISP_SIBLING_TRANSFER);
        assertThat(transferred.targetSiblingStudentId()).isEqualTo(returningStudentA);
        assertThat(transferred.cafeteriaLedgerTxnId()).isNotNull();
        assertThat(transferred.feeLedgerTxnId()).isNull();
        assertThat(count("dbo.fee_ledger_transactions")).isEqualTo(feeTxBeforeSibTransfer);
        assertThat(cafeteriaBalance(graduatingSeniorC)).isZero();
        assertThat(cafeteriaStatus(graduatingSeniorC)).isEqualTo("closed");
        assertThat(cafeteriaBalance(returningStudentA)).isEqualTo(3325L); // 1850 + 1475

        // 3. Fund 11 pending_refund -> settled refund on Senior C (-$20.00 fee credit).
        int cafTxBeforeFeeRefund = count("dbo.cafeteria_ledger_transactions");
        RolloverItemView refunded = service.resolveGraduatingItem(
                ds, bookkeeperId, seniorCFeeCredit.id(),
                new ResolveGraduatingItemRequest(FinancialRolloverModels.DISP_SETTLED, "Refund check #4410"));
        assertThat(refunded.disposition()).isEqualTo(FinancialRolloverModels.DISP_SETTLED);
        assertThat(refunded.feeLedgerTxnId()).isNotNull();
        assertThat(refunded.cafeteriaLedgerTxnId()).isNull();
        assertThat(count("dbo.cafeteria_ledger_transactions")).isEqualTo(cafTxBeforeFeeRefund);
        assertThat(feeBalance(graduatingSeniorC)).isEqualByComparingTo("0.00");

        // 4. Write-off Senior D's unpaid Fund 11 fee ($35.00) and Fund 25 meal debt (-$9.50).
        RolloverItemView feeWrittenOff = service.resolveGraduatingItem(
                ds, bookkeeperId, seniorDFeeDebt.id(),
                new ResolveGraduatingItemRequest(FinancialRolloverModels.DISP_WRITE_OFF, "Uncollectible senior fee"));
        assertThat(feeWrittenOff.disposition()).isEqualTo(FinancialRolloverModels.DISP_WRITE_OFF);
        assertThat(feeWrittenOff.feeLedgerTxnId()).isNotNull();
        assertThat(feeBalance(graduatingSeniorD)).isEqualByComparingTo("0.00");

        RolloverItemView cafWrittenOff = service.resolveGraduatingItem(
                ds, bookkeeperId, seniorDCafDebt.id(),
                new ResolveGraduatingItemRequest(FinancialRolloverModels.DISP_WRITE_OFF, "Board-approved meal write-off"));
        assertThat(cafWrittenOff.disposition()).isEqualTo(FinancialRolloverModels.DISP_WRITE_OFF);
        assertThat(cafWrittenOff.cafeteriaLedgerTxnId()).isNotNull();
        assertThat(cafeteriaBalance(graduatingSeniorD)).isZero();
        assertThat(cafeteriaStatus(graduatingSeniorD)).isEqualTo("closed");

        // 5. Graduating queue CSV export contains all 4 resolved records.
        String csv = new String(service.exportGraduatingCsv(ds, bookkeeperId, rolloverRunId), StandardCharsets.UTF_8);
        assertThat(csv)
                .contains("Run ID,Source Year,Target Year")
                .contains("FR-103")
                .contains("FR-104")
                .contains("sibling_transfer")
                .contains("write_off")
                .contains("settled");
    }

    // ---- Seeding & Query Helpers -----------------------------------------------------------------------

    private static RolloverItemView findItem(List<RolloverItemView> items, long studentId, String domain) {
        return items.stream()
                .filter(i -> i.studentId() == studentId && domain.equals(i.ledgerDomain()))
                .findFirst()
                .orElseThrow();
    }

    private static long seedStudent(String sisId, String first, String last, String grade) {
        long sid = insert("""
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                VALUES (%d, N'%s', N'%s', N'%s', N'%s', N'active')
                """.formatted(schoolId, sisId, first, last, grade));
        jdbc.sql("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, start_date, is_primary, enrollment_role, fte, status)
                VALUES (?, ?, ?, ?, '2026-08-25', 1, N'home', 1.00, N'active')
                """).params(sid, schoolId, sourceYearId, grade).update();
        return sid;
    }

    private static void seedFeeBalance(
            long studentId, long catalogId, String fundCode, String assessed, String remaining, String status) {
        long acctId = insert("INSERT INTO dbo.fee_student_accounts (student_id, current_balance) VALUES ("
                + studentId + ", " + remaining + ")");
        insert("""
                INSERT INTO dbo.fee_student_obligations
                    (account_id, student_id, school_id, school_year_id, fee_catalog_id, description,
                     fee_category, fund_code, gl_revenue_account, assessed_amount, remaining_balance, status)
                VALUES (%d, %d, %d, %d, %d, N'Seed Fee Fund %s',
                        N'course_lab', N'%s', N'%s-0173-0000-000-0000-00000', %s, %s, N'%s')
                """.formatted(acctId, studentId, schoolId, sourceYearId, catalogId,
                fundCode, fundCode, fundCode, assessed, remaining, status));
    }

    private static void seedFeeCredit(long studentId, String creditBalance) {
        insert("INSERT INTO dbo.fee_student_accounts (student_id, current_balance) VALUES ("
                + studentId + ", " + creditBalance + ")");
    }

    private static void seedCafeteriaBalance(long studentId, long cents) {
        BigDecimal dollars = FinancialRolloverModels.centsToDollars(cents);
        jdbc.sql("""
                INSERT INTO dbo.cafeteria_accounts (account_type, student_id, school_id, balance_cents, balance_dollars, status)
                VALUES (N'student', ?, ?, ?, ?, N'active')
                """).params(studentId, schoolId, cents, dollars).update();
    }

    private static void insertDecision(long studentId, String fromGrade, String action, String targetGrade) {
        jdbc.sql("""
                INSERT INTO dbo.rollover_student_decisions
                    (rollover_run_id, student_id, from_school_id, from_grade, action, target_school_id, target_grade)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """).params(enrollmentRunId, studentId, schoolId, fromGrade, action,
                targetGrade == null ? null : schoolId, targetGrade).update();
    }

    private static BigDecimal feeBalance(long studentId) {
        return jdbc.sql("SELECT current_balance FROM dbo.fee_student_accounts WHERE student_id = ?")
                .param(studentId).query(BigDecimal.class).single();
    }

    private static long cafeteriaBalance(long studentId) {
        return jdbc.sql("SELECT balance_cents FROM dbo.cafeteria_accounts WHERE student_id = ?")
                .param(studentId).query(Long.class).single();
    }

    private static String cafeteriaStatus(long studentId) {
        return jdbc.sql("SELECT status FROM dbo.cafeteria_accounts WHERE student_id = ?")
                .param(studentId).query(String.class).single();
    }

    private static int count(String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Integer.class).single();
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
