package org.hydrogen.domain.ferpa;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.AmendmentRequestRow;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.CreateAmendmentRequest;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.CreateInspectionRequest;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.CreatePpraActivityRequest;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.DataRetentionPolicyRow;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.InspectionRequestRow;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.PpraActivityRow;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.RecordPpraConsentRequest;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.RecordStatementRequest;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.RegisterVendorDpaRequest;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.StatementOfDisagreementRow;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.StudentLegalHoldRow;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.StudentRecordRetentionRow;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.VendorDpaRow;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Live SQL Server domain verification for {@link FerpaRightsAndRetentionService} ({@code V072}):
 * <ul>
 *   <li>45-day FERPA inspection request SLA, destruction hold lifecycle &amp; combined hold check;</li>
 *   <li>FERPA amendment decisions, hearing outcomes &amp; Statements of Disagreement retrieval;</li>
 *   <li>PPRA protected survey opt-in (federal) and opt-out (local) consent enforcement;</li>
 *   <li>DTMB GS02 60-year CA-60 retention scheduling &amp; litigation/audit legal holds;</li>
 *   <li>Vendor DPA / school-official registration, expiry, and revocation verification.</li>
 * </ul>
 */
class FerpaRightsAndRetentionServiceTest {

    private static String dbName;
    private static HikariDataSource ds;
    private static FerpaRightsAndRetentionService service;

    private static long schoolId;
    private static long schoolYearId;
    private static long adminUserId;
    private static long studentId;
    private static long secondStudentId;

    @BeforeAll
    static void setUp() throws Exception {
        dbName = SharedSqlServer.createDatabase("ferpa_rights_dom");
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        cfg.setUsername(SharedSqlServer.username());
        cfg.setPassword(SharedSqlServer.password());
        cfg.setMaximumPoolSize(4);
        ds = new HikariDataSource(cfg);

        new HydrogenMigrator().migrateDistrict(new TenantDescriptor(
                "ferpa-rts", "FERPA Rights District", Set.of("ferpa-rts.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE), ds);

        service = new FerpaRightsAndRetentionService();

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'ferpa-rts', N'FERPA Rights District')");
        schoolId = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Riverbend High School', N'07210')");
        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        adminUserId = insert("INSERT INTO dbo.users (email, display_name, status) "
                + "VALUES (N'registrar@ferpa-rts.test', N'Sam Registrar', N'active')");

        studentId = insert("""
                INSERT INTO dbo.students
                    (school_id, sis_id, state_student_id, uic, first_name, last_name, birth_date, grade_level, status)
                VALUES (%d, N'FR-101', N'9721000101', N'9721000101', N'Ava', N'Morales', '2011-04-12', N'10', N'active')
                """.formatted(schoolId));
        secondStudentId = insert("""
                INSERT INTO dbo.students
                    (school_id, sis_id, state_student_id, uic, first_name, last_name, birth_date, grade_level, status)
                VALUES (%d, N'FR-102', N'9721000102', N'9721000102', N'Noah', N'Patel', '2011-09-20', N'10', N'active')
                """.formatted(schoolId));
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void inspectionRequestEnforces45DaySlaAndDestructionHoldLifecycle() {
        LocalDate requestedOn = LocalDate.of(2026, 10, 1);
        assertThat(service.hasActiveDestructionOrLegalHold(ds, studentId)).isFalse();

        InspectionRequestRow opened = service.createInspectionRequest(
                ds,
                adminUserId,
                new CreateInspectionRequest(
                        studentId, "Elena Morales", "parent", requestedOn, "Cumulative CA-60 and attendance logs"));
        assertThat(opened.dueOn()).isEqualTo(requestedOn.plusDays(45));
        assertThat(opened.status()).isEqualTo(FerpaRightsAndRetentionModels.INSPECTION_OPEN);
        assertThat(opened.destructionHoldActive()).isTrue();
        assertThat(service.hasActiveDestructionOrLegalHold(ds, studentId)).isTrue();

        InspectionRequestRow fulfilled = service.fulfillInspectionRequest(
                ds, adminUserId, opened.id(), LocalDate.of(2026, 10, 20), "Provided inspected copy to parent");
        assertThat(fulfilled.status()).isEqualTo(FerpaRightsAndRetentionModels.INSPECTION_FULFILLED);
        assertThat(fulfilled.destructionHoldActive()).isFalse();
        assertThat(fulfilled.fulfilledOn()).isEqualTo(LocalDate.of(2026, 10, 20));
        assertThat(service.hasActiveDestructionOrLegalHold(ds, studentId)).isFalse();
        assertThat(service.listInspectionRequests(ds, studentId)).hasSize(1);
    }

    @Test
    void amendmentHearingAndStatementsOfDisagreementWorkflow() {
        AmendmentRequestRow req = service.createAmendmentRequest(
                ds,
                adminUserId,
                new CreateAmendmentRequest(
                        studentId,
                        "Elena Morales",
                        "parent",
                        "attendance",
                        "2026-09-18 coded unexcused absent",
                        "Reclassify to excused medical absence",
                        LocalDate.of(2026, 10, 2)));
        assertThat(req.status()).isEqualTo(FerpaRightsAndRetentionModels.AMENDMENT_PENDING);

        AmendmentRequestRow denied = service.decideAmendmentRequest(
                ds,
                adminUserId,
                req.id(),
                false,
                LocalDate.of(2026, 10, 8),
                "No signed medical excuse submitted within district policy timeline");
        assertThat(denied.status()).isEqualTo(FerpaRightsAndRetentionModels.AMENDMENT_DENIED);

        AmendmentRequestRow hearing = service.recordAmendmentHearingOutcome(
                ds,
                adminUserId,
                req.id(),
                LocalDate.of(2026, 10, 12),
                "upheld",
                LocalDate.of(2026, 10, 22),
                "Impartial hearing panel upheld original attendance code and notified parent of right to attach statement");
        assertThat(hearing.status()).isEqualTo(FerpaRightsAndRetentionModels.AMENDMENT_HEARING_UPHELD);
        assertThat(hearing.hearingOutcome()).isEqualTo("upheld");

        StatementOfDisagreementRow statement = service.recordStatementOfDisagreement(
                ds,
                adminUserId,
                new RecordStatementRequest(
                        studentId,
                        req.id(),
                        "attendance",
                        "Parent maintains 2026-09-18 absence was due to documented clinic appointment.",
                        "Elena Morales",
                        LocalDate.of(2026, 10, 25)));
        assertThat(statement.active()).isTrue();
        assertThat(service.listActiveStatementsOfDisagreement(ds, studentId))
                .extracting(StatementOfDisagreementRow::statementText)
                .contains("Parent maintains 2026-09-18 absence was due to documented clinic appointment.");
        assertThat(service.listActiveStatementTexts(ds, studentId))
                .anyMatch(t -> t.contains("Elena Morales") && t.contains("clinic appointment"));
    }

    @Test
    void ppraEnforcesFederalOptInAndLocalOptOutConsentSemantics() {
        // Federally funded protected survey MUST reject opt_out_allowed.
        assertThatThrownBy(() -> service.createPpraActivity(
                ds,
                adminUserId,
                new CreatePpraActivityRequest(
                        schoolYearId,
                        schoolId,
                        "PPRA-FED-BAD",
                        "Federal Mental Health Survey",
                        "Invalid opt-out mode",
                        "mental_psychological_problems",
                        true,
                        FerpaRightsAndRetentionModels.PPRA_MODE_OPT_OUT_ALLOWED,
                        LocalDate.of(2026, 11, 10))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("opt_in_required");

        PpraActivityRow federalOptIn = service.createPpraActivity(
                ds,
                adminUserId,
                new CreatePpraActivityRequest(
                        schoolYearId,
                        schoolId,
                        "PPRA-FED-2026",
                        "Federal Youth Wellness Survey",
                        "Protected mental health topics",
                        "mental_psychological_problems",
                        true,
                        FerpaRightsAndRetentionModels.PPRA_MODE_OPT_IN_REQUIRED,
                        LocalDate.of(2026, 11, 10)));

        // Opt-in required: student is NOT permitted until parent explicitly opts in.
        assertThat(service.isStudentPermittedForPpraActivity(ds, federalOptIn.id(), studentId)).isFalse();
        service.recordPpraConsent(
                ds,
                adminUserId,
                new RecordPpraConsentRequest(
                        federalOptIn.id(),
                        studentId,
                        FerpaRightsAndRetentionModels.PPRA_DECISION_OPTED_IN,
                        "Elena Morales",
                        LocalDate.of(2026, 11, 1),
                        "parent_portal"));
        assertThat(service.isStudentPermittedForPpraActivity(ds, federalOptIn.id(), studentId)).isTrue();

        PpraActivityRow localOptOut = service.createPpraActivity(
                ds,
                adminUserId,
                new CreatePpraActivityRequest(
                        schoolYearId,
                        schoolId,
                        "PPRA-LOC-2026",
                        "Local Climate Survey",
                        "Non-federally-funded protected survey",
                        "religious_practices_beliefs",
                        false,
                        FerpaRightsAndRetentionModels.PPRA_MODE_OPT_OUT_ALLOWED,
                        LocalDate.of(2026, 11, 15)));

        // Opt-out allowed: permitted by default, blocked once parent opts out.
        assertThat(service.isStudentPermittedForPpraActivity(ds, localOptOut.id(), secondStudentId)).isTrue();
        service.recordPpraConsent(
                ds,
                adminUserId,
                new RecordPpraConsentRequest(
                        localOptOut.id(),
                        secondStudentId,
                        FerpaRightsAndRetentionModels.PPRA_DECISION_OPTED_OUT,
                        "Priya Patel",
                        LocalDate.of(2026, 11, 3),
                        "parent_portal"));
        assertThat(service.isStudentPermittedForPpraActivity(ds, localOptOut.id(), secondStudentId)).isFalse();
    }

    @Test
    void gs02SixtyYearRetentionAndLegalHoldsAndVendorDpaRegistry() {
        LocalDate lastAtt = LocalDate.of(2027, 6, 15);
        assertThat(FerpaRightsAndRetentionService.computeCa60RetentionUntil(lastAtt))
                .isEqualTo(LocalDate.of(2087, 6, 15));

        StudentRecordRetentionRow retention = service.scheduleCa60Retention(ds, adminUserId, secondStudentId, lastAtt);
        assertThat(retention.retainUntilOn()).isEqualTo(LocalDate.of(2087, 6, 15));
        assertThat(retention.recordClassKey()).isEqualTo(FerpaRightsAndRetentionModels.RECORD_CLASS_CA60);

        List<DataRetentionPolicyRow> policies = service.listRetentionPolicies(ds);
        assertThat(policies).anyMatch(p -> "ca60_cumulative_record".equals(p.recordClassKey())
                && Integer.valueOf(60).equals(p.retentionYears()));

        // Legal hold blocks destruction until explicitly released.
        assertThat(service.hasActiveDestructionOrLegalHold(ds, secondStudentId)).isFalse();
        StudentLegalHoldRow hold = service.placeLegalHold(
                ds, adminUserId, secondStudentId, "Pending administrative review", "CASE-2026-44", LocalDate.of(2026, 10, 5));
        assertThat(hold.holdActive()).isTrue();
        assertThat(service.hasActiveDestructionOrLegalHold(ds, secondStudentId)).isTrue();

        StudentLegalHoldRow released = service.releaseLegalHold(
                ds, adminUserId, hold.id(), LocalDate.of(2026, 10, 29), "Review closed");
        assertThat(released.holdActive()).isFalse();
        assertThat(service.hasActiveDestructionOrLegalHold(ds, secondStudentId)).isFalse();

        // Vendor DPA registry verifies signed window, expiration, and deactivation.
        LocalDate today = LocalDate.of(2026, 10, 15);
        assertThat(service.hasActiveSignedDpa(ds, "canvas_lms", today)).isFalse();

        VendorDpaRow dpa = service.registerVendorDpa(
                ds,
                adminUserId,
                new RegisterVendorDpaRequest(
                        "canvas_lms",
                        "Instructure Canvas",
                        LocalDate.of(2026, 7, 1),
                        LocalDate.of(2027, 6, 30),
                        true,
                        List.of("roster", "grades"),
                        "DPA-2026-CANVAS"));
        assertThat(dpa.schoolOfficialException()).isTrue();
        assertThat(service.hasActiveSignedDpa(ds, "canvas_lms", today)).isTrue();
        assertThat(service.hasActiveSignedDpa(ds, "canvas_lms", LocalDate.of(2027, 7, 1))).isFalse();
        assertThat(service.hasActiveSignedDpa(ds, "canvas_lms", LocalDate.of(2026, 6, 30))).isFalse();
        assertThat(service.listActiveVendorDpas(ds, today))
                .extracting(VendorDpaRow::vendorKey)
                .contains("canvas_lms");

        service.deactivateVendorDpa(ds, adminUserId, dpa.id());
        assertThat(service.hasActiveSignedDpa(ds, "canvas_lms", today)).isFalse();
    }

    private static long insert(String sql) throws Exception {
        try (var conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }
}
