package org.hydrogen.domain.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.query.SisQueryRunner.SisQueryException;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.messaging.FamilyMessageTranslator.AiProviderTranslator;
import org.hydrogen.domain.messaging.MessagingModels.CreateThreadRequest;
import org.hydrogen.domain.messaging.MessagingModels.DigestDeliveryChannel;
import org.hydrogen.domain.messaging.MessagingModels.DigestDispatchCandidate;
import org.hydrogen.domain.messaging.MessagingModels.DigestRunChannel;
import org.hydrogen.domain.messaging.MessagingModels.DigestRunRecord;
import org.hydrogen.domain.messaging.MessagingModels.DigestRunStatus;
import org.hydrogen.domain.messaging.MessagingModels.DigestSummaryCounts;
import org.hydrogen.domain.messaging.MessagingModels.FamilyDigestPreference;
import org.hydrogen.domain.messaging.MessagingModels.FamilyMessageView;
import org.hydrogen.domain.messaging.MessagingModels.GuardianPrivacyCheck;
import org.hydrogen.domain.messaging.MessagingModels.MessageNotifyStatus;
import org.hydrogen.domain.messaging.MessagingModels.MessageThreadDetail;
import org.hydrogen.domain.messaging.MessagingModels.MessagingAccessDeniedException;
import org.hydrogen.domain.messaging.MessagingModels.MessagingLanguage;
import org.hydrogen.domain.messaging.MessagingModels.MessagingPolicyBlockedException;
import org.hydrogen.domain.messaging.MessagingModels.RenderedWeeklyDigest;
import org.hydrogen.domain.messaging.MessagingModels.ReplyMessageRequest;
import org.hydrogen.domain.messaging.MessagingModels.StaffQuietHours;
import org.hydrogen.domain.messaging.MessagingModels.TranslationProvider;
import org.hydrogen.domain.messaging.MessagingModels.UpsertDigestPreferenceRequest;
import org.hydrogen.domain.messaging.MessagingModels.WeeklyDigestPayload;
import org.hydrogen.domain.outreach.ContactOptOutService;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.outreach.OutreachSettings;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.WhatIfCalculator;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.spi.AiProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server 2022 privacy, schema, trigger, and compliance verification for Two-Way Teacher–Family
 * Messaging and Weekly Family Digests ({@code V089}):
 * <ul>
 *   <li>{@code V089} schema invariants (4 base tables, zero {@code FLOAT}/{@code REAL}, zero CASCADE/SET NULL,
 *       zero RLS, {@code district_modules('messaging') = 1}, operational unique/filtered indexes);</li>
 *   <li>Permissions {@code 3050–3070} dual-seeded in {@code dbo.permissions} and {@code dbo.role_permissions};</li>
 *   <li>Explicit {@code sis_query} SQL error {@code 229} DENY on all 4 base tables;</li>
 *   <li>{@code dbo.record_changes} audit triggers preserving actor context and hashing
 *       {@code family_messages.original_body} via SHA-256 with ZERO plaintext message body in audit;</li>
 *   <li>Append-only {@code THROW 52089} immutability trigger on {@code dbo.family_digest_runs};</li>
 *   <li>Teacher {@code own_classes} cross-section {@code 403} ({@link MessagingAccessDeniedException}) blocks;</li>
 *   <li>Custody/{@code no_contact}/malformed {@code flags_json} fail-closed blocks;</li>
 *   <li>FERPA Age-18 transfer-of-rights suppression and {@code dbo.student_ferpa_waivers} unblock;</li>
 *   <li>District and per-thread staff quiet-hours deferral;</li>
 *   <li>ZDR translation fail-closed enforcement and verbatim {@code original_body} preservation;</li>
 *   <li>Multilingual Friday digest rendering ({@code en}/{@code es}/{@code ar} RTL/{@code bn}) with strict
 *       anti-stigma financial copy (zero FRPL or waiver labels) and published-only academic filtering.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class FamilyMessagingPrivacySqlTest {

    private static final int SQL_PERMISSION_DENIED = 229;
    private static final int SQL_APPEND_ONLY_IMMUTABLE = 52089;
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(15);
    private static final SisQueryRunner SIS_QUERY = new SisQueryRunner();

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    private static final Instant DAYTIME_FRIDAY =
            ZonedDateTime.of(2026, 11, 20, 14, 0, 0, 0, DETROIT).toInstant();
    private static final Instant QUIET_NIGHT =
            ZonedDateTime.of(2026, 11, 20, 22, 30, 0, 0, DETROIT).toInstant();
    private static final LocalDate FRIDAY_WEEK = LocalDate.of(2026, 11, 20);

    private static final String SENTINEL_AUDIT_BODY = "SENTINEL_PRIVATE_MSG_BODY_7749_DO_NOT_AUDIT_PLAINTEXT";
    private static final String SENTINEL_UNPUBLISHED_TITLE = "SECRET_DRAFT_UNPUBLISHED_QUIZ_4401";

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static MutableClock clock;

    private static OutreachComplianceGuard complianceGuard;
    private static MessagingAccessService accessService;
    private static FamilyDigestPreferenceService preferenceService;
    private static FamilyMessagingService messagingService;
    private static WeeklyFamilyDigestService digestService;

    private static long schoolA;
    private static long schoolB;
    private static long schoolYearId;
    private static long gradingPeriodId;
    private static long sectionA1;
    private static long sectionA2;

    private static long districtAdmin;
    private static long schoolAdminA;
    private static long schoolAdminB;
    private static long counselorA;
    private static long teacherA1;
    private static long teacherA2;

    private static long studentSec1;
    private static long guardianSec1;
    private static long guardianSec1User;

    private static long studentSec2;
    private static long guardianSec2;
    private static long guardianSec2User;

    private static long studentCustody;
    private static long guardianNoContact;
    private static long guardianNoContactUser;
    private static long guardianMalformedFlags;
    private static long guardianNoEdRights;

    private static long studentAdult18;
    private static long guardianAdult18;
    private static long guardianAdult18User;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("t205_msg_privacy");
        tenant = new TenantDescriptor(
                "msg-priv",
                "Messaging Privacy District",
                Set.of("msg-priv.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(8);
        jdbc = JdbcClient.create(ds);

        clock = new MutableClock(DAYTIME_FRIDAY, DETROIT);
        OutreachSettings settings = new OutreachSettings(
                clock, DETROIT, OutreachSettings.DEFAULT_QUIET_START, OutreachSettings.DEFAULT_QUIET_END);
        complianceGuard = new OutreachComplianceGuard(new ContactOptOutService(), settings);
        PortalAccessService portalAccess = new PortalAccessService(clock, new WhatIfCalculator());
        accessService = new MessagingAccessService(new StudentScopeService(), complianceGuard, portalAccess);
        preferenceService = new FamilyDigestPreferenceService(accessService);
        messagingService = new FamilyMessagingService(accessService, preferenceService, complianceGuard);
        digestService = new WeeklyFamilyDigestService(
                accessService, preferenceService, complianceGuard, new WeeklyDigestTemplateRenderer());

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name, state_district_code) VALUES (N'msg-priv', N'Messaging Privacy District', N'82777')");
        schoolA = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Cedar High School', N'07701')");
        schoolB = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Birch Middle School', N'07702')");
        schoolYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long termId = insert(
                "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) "
                        + "VALUES (" + schoolYearId + ", N'Semester 1', '2026-08-25', '2027-01-22')");
        gradingPeriodId = insert(
                "INSERT INTO dbo.grading_periods (school_year_id, school_id, term_id, code, name, starts_on, ends_on) "
                        + "VALUES (" + schoolYearId + ", " + schoolA + ", " + termId + ", N'MP2', N'Marking Period 2', '2026-11-01', '2027-01-22')");

        districtAdmin = seedStaffUser("dadmin@priv.test", "Dana DistrictAdmin", "district_admin", null);
        schoolAdminA = seedStaffUser("sadmin.a@priv.test", "Sam AdminA", "school_admin", schoolA);
        schoolAdminB = seedStaffUser("sadmin.b@priv.test", "Blake AdminB", "school_admin", schoolB);
        counselorA = seedStaffUser("counselor.a@priv.test", "Casey Counselor", "counselor", schoolA);
        teacherA1 = seedStaffUser("teacher.a1@priv.test", "Ms. Alvarez", "teacher", schoolA);
        teacherA2 = seedStaffUser("teacher.a2@priv.test", "Mr. Brooks", "teacher", schoolA);

        long courseMath = insert(
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                        + districtId + ", " + schoolA + ", N'ALG2', N'Algebra II', 1.00)");
        long courseBio = insert(
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                        + districtId + ", " + schoolA + ", N'BIO1', N'Biology I', 1.00)");

        sectionA1 = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) VALUES ("
                        + schoolYearId + ", " + termId + ", " + schoolA + ", " + courseMath + ", N'01', N'101', 1)");
        sectionA2 = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) VALUES ("
                        + schoolYearId + ", " + termId + ", " + schoolA + ", " + courseBio + ", N'02', N'202', 1)");

        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionA1, teacherA1).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionA2, teacherA2).update();

        // Student 1 in sectionA1 (minor, eligible guardian, Spanish preference).
        studentSec1 = seedStudent(schoolA, "PRIV-101", "Sofia", "Mendez", LocalDate.of(2011, 4, 12), "10");
        guardianSec1User = seedPortalUser("sofia.parent@priv.test", "Elena Mendez");
        guardianSec1 = seedGuardian(guardianSec1User, "Elena", "Mendez", "sofia.parent@priv.test", "+17345550201", "es");
        linkGuardian(studentSec1, guardianSec1, "[]", 1);
        rosterStudent(studentSec1, sectionA1);

        // Student 2 in sectionA2 (minor, eligible guardian, English preference).
        studentSec2 = seedStudent(schoolA, "PRIV-102", "Noah", "Patel", LocalDate.of(2011, 9, 20), "10");
        guardianSec2User = seedPortalUser("noah.parent@priv.test", "Priya Patel");
        guardianSec2 = seedGuardian(guardianSec2User, "Priya", "Patel", "noah.parent@priv.test", "+17345550202", "en");
        linkGuardian(studentSec2, guardianSec2, "[]", 1);
        rosterStudent(studentSec2, sectionA2);

        // Student 3 in sectionA1 with custody / malformed flags / educational_rights=0 guardians.
        studentCustody = seedStudent(schoolA, "PRIV-103", "Maya", "Grant", LocalDate.of(2012, 2, 18), "09");
        rosterStudent(studentCustody, sectionA1);

        guardianNoContactUser = seedPortalUser("nocontact.guard@priv.test", "Restricted Parent");
        guardianNoContact = seedGuardian(guardianNoContactUser, "Restricted", "Parent", "nocontact.guard@priv.test", "+17345550203", "en");
        linkGuardian(studentCustody, guardianNoContact, "[\"no_contact\"]", 1);

        long malformedUser = seedPortalUser("malformed.guard@priv.test", "Malformed Parent");
        guardianMalformedFlags = seedGuardian(malformedUser, "Malformed", "Parent", "malformed.guard@priv.test", "+17345550204", "en");
        linkGuardian(studentCustody, guardianMalformedFlags, "[{\"unexpected\":1}]", 1);

        long noEdUser = seedPortalUser("noed.guard@priv.test", "NoEdRights Parent");
        guardianNoEdRights = seedGuardian(noEdUser, "NoEdRights", "Parent", "noed.guard@priv.test", "+17345550205", "en");
        linkGuardian(studentCustody, guardianNoEdRights, "[]", 0);

        // Student 4 in sectionA1: adult age 18 (born 2008-03-01 -> age 18 on 2026-11-20), initially no FERPA waiver.
        studentAdult18 = seedStudent(schoolA, "PRIV-104", "Jordan", "Ellis", LocalDate.of(2008, 3, 1), "12");
        guardianAdult18User = seedPortalUser("ellis.parent@priv.test", "Morgan Ellis");
        guardianAdult18 = seedGuardian(guardianAdult18User, "Morgan", "Ellis", "ellis.parent@priv.test", "+17345550206", "en");
        linkGuardian(studentAdult18, guardianAdult18, "[]", 1);
        rosterStudent(studentAdult18, sectionA1);

        // Seed academic, attendance, financial, AND confidential USDA eligibility records for studentSec1.
        long pubAssign = insert(
                "INSERT INTO dbo.assignments (section_id, grading_period_id, title, points_possible, due_date, published, active) VALUES ("
                        + sectionA1 + ", " + gradingPeriodId + ", N'Quadratic Equations Practice', 40.00, '2026-11-18', 1, 1)");
        long unpubAssign = insert(
                "INSERT INTO dbo.assignments (section_id, grading_period_id, title, points_possible, due_date, published, active) VALUES ("
                        + sectionA1 + ", " + gradingPeriodId + ", N'" + SENTINEL_UNPUBLISHED_TITLE + "', 20.00, '2026-11-19', 0, 1)");
        jdbc.sql("INSERT INTO dbo.gradebook_scores (assignment_id, student_id, status_code) VALUES (?, ?, N'missing'), (?, ?, N'missing')")
                .params(pubAssign, studentSec1, unpubAssign, studentSec1).update();
        jdbc.sql("""
                INSERT INTO dbo.term_marks
                    (student_id, section_id, grading_period_id, school_year_id, school_id, percentage, letter_grade, status)
                VALUES (?, ?, ?, ?, ?, 91.500, N'A-', N'posted')
                """).params(studentSec1, sectionA1, gradingPeriodId, schoolYearId, schoolA).update();
        jdbc.sql("""
                INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, daily_status)
                VALUES (?, ?, '2026-11-16', N'present'),
                       (?, ?, '2026-11-17', N'tardy'),
                       (?, ?, '2026-11-18', N'absent_excused'),
                       (?, ?, '2026-11-19', N'present'),
                       (?, ?, '2026-11-20', N'absent_unexcused')
                """).params(
                        studentSec1, schoolA,
                        studentSec1, schoolA,
                        studentSec1, schoolA,
                        studentSec1, schoolA,
                        studentSec1, schoolA)
                .update();
        jdbc.sql("INSERT INTO dbo.fee_student_accounts (student_id, current_balance) VALUES (?, 35.00)")
                .params(studentSec1).update();
        jdbc.sql("""
                INSERT INTO dbo.cafeteria_accounts
                    (account_type, student_id, school_id, balance_cents, balance_dollars, status)
                VALUES (N'student', ?, ?, 425, 4.25, N'active')
                """).params(studentSec1, schoolA).update();
        // Confidential USDA free-lunch eligibility row: MUST NEVER appear anywhere in weekly digest copy!
        jdbc.sql("""
                INSERT INTO dbo.cafeteria_student_eligibility (
                    student_id, school_year_id, eligibility_status, basis_code,
                    is_cep_identified, effective_from, active, determined_by_user_id
                ) VALUES (?, ?, N'free', N'direct_cert_snap', 1, '2026-08-25', 1, ?)
                """).params(studentSec1, schoolYearId, districtAdmin).update();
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
    void v089SchemaPermissionsSisQueryDenyAuditTriggersAndAppendOnlyImmutabilityHold() throws SQLException {
        List<String> tables = List.of(
                "family_message_threads",
                "family_messages",
                "family_digest_preferences",
                "family_digest_runs");

        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            // 1. All 4 V089 base tables exist.
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.tables
                    WHERE schema_id = SCHEMA_ID(N'dbo')
                      AND name IN (
                          N'family_message_threads',
                          N'family_messages',
                          N'family_digest_preferences',
                          N'family_digest_runs'
                      )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(4);
            }

            // 2. Zero FLOAT / REAL columns across all 4 tables.
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns AS c
                    JOIN sys.types AS t ON t.user_type_id = c.user_type_id
                    WHERE c.object_id IN (
                        OBJECT_ID(N'dbo.family_message_threads'),
                        OBJECT_ID(N'dbo.family_messages'),
                        OBJECT_ID(N'dbo.family_digest_preferences'),
                        OBJECT_ID(N'dbo.family_digest_runs')
                    )
                      AND t.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // 3. Zero ON DELETE CASCADE / SET NULL on any FK.
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (
                        OBJECT_ID(N'dbo.family_message_threads'),
                        OBJECT_ID(N'dbo.family_messages'),
                        OBJECT_ID(N'dbo.family_digest_preferences'),
                        OBJECT_ID(N'dbo.family_digest_runs')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // 4. Zero RLS policies.
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM sys.security_policies")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // 5. Required unique/filtered indexes exist.
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.indexes
                    WHERE name IN (
                        N'ux_fmt_open_pair',
                        N'ix_fm_deferred',
                        N'ux_fdp_guardian_student',
                        N'ux_fdr_idempotent'
                    )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(4);
            }

            // 6. All 3 audit triggers + 1 append-only immutability trigger exist.
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.triggers
                    WHERE name IN (
                        N'trg_family_message_threads_record_changes',
                        N'trg_family_messages_record_changes',
                        N'trg_family_digest_preferences_record_changes',
                        N'trg_family_digest_runs_immutable'
                    )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(4);
            }
        }

        // 7. Module toggle seeded.
        Boolean moduleEnabled = jdbc.sql(
                        "SELECT enabled FROM dbo.district_modules WHERE module_key COLLATE DATABASE_DEFAULT = N'messaging'")
                .query(Boolean.class).single();
        assertThat(moduleEnabled).isTrue();

        // 8. Permissions 3050–3070 dual-seeded in dbo.permissions AND dbo.role_permissions.
        Map<String, Integer> expectedSortOrders = Map.of(
                "messaging.use", 3050,
                "messaging.manage", 3060,
                "messaging.digest_manage", 3070);
        Map<String, Integer> expectedMinRoles = Map.of(
                "messaging.use", 7,
                "messaging.manage", 2,
                "messaging.digest_manage", 2);
        for (var entry : expectedSortOrders.entrySet()) {
            Integer sortOrder = jdbc.sql("SELECT sort_order FROM dbo.permissions WHERE permission_key = ?")
                    .param(entry.getKey()).query(Integer.class).single();
            assertThat(sortOrder).isEqualTo(entry.getValue());

            Integer roleCount = jdbc.sql("SELECT COUNT(*) FROM dbo.role_permissions WHERE permission_key = ?")
                    .param(entry.getKey()).query(Integer.class).single();
            assertThat(roleCount).isGreaterThanOrEqualTo(expectedMinRoles.get(entry.getKey()));
        }

        // 9. Explicit sis_query SQL error 229 DENY on all 4 base tables.
        for (String table : tables) {
            SisQueryException denied = catchThrowableOfType(
                    () -> SIS_QUERY.queryAsUser(tenant, districtAdmin, "SELECT TOP (1) * FROM dbo." + table, QUERY_TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query must be denied on dbo.%s", table).isNotNull();
            assertThat(denied.sqlErrorCode()).as("SQL error 229 on dbo.%s", table).isEqualTo(SQL_PERMISSION_DENIED);
        }

        // 10. dbo.record_changes audit trigger hashes family_messages.original_body via SHA-256 (ZERO plaintext body!).
        MessageThreadDetail detail = messagingService.createOrReuseThread(
                ds, teacherA1,
                new CreateThreadRequest(
                        studentSec1, guardianSec1, sectionA1,
                        "Audit Hash Verification", SENTINEL_AUDIT_BODY, MessagingLanguage.EN));
        long messageId = detail.messages().getLast().id();

        String bodyHash = jdbc.sql("""
                        SELECT TOP (1) new_value
                        FROM dbo.record_changes
                        WHERE table_name = N'family_messages'
                          AND record_id = ?
                          AND column_name = N'original_body_sha256'
                        ORDER BY id DESC
                        """)
                .param(messageId)
                .query(String.class)
                .single();
        assertThat(bodyHash).hasSize(64).matches("[0-9a-f]{64}");

        Long auditActor = jdbc.sql("""
                        SELECT TOP (1) actor_user_id
                        FROM dbo.record_changes
                        WHERE table_name = N'family_messages'
                          AND record_id = ?
                          AND column_name = N'original_body_sha256'
                        ORDER BY id DESC
                        """)
                .param(messageId)
                .query(Long.class)
                .single();
        assertThat(auditActor).isEqualTo(teacherA1);

        Integer plaintextLeaks = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.record_changes
                        WHERE table_name = N'family_messages'
                          AND record_id = ?
                          AND (old_value LIKE ? OR new_value LIKE ?)
                        """)
                .params(messageId, "%" + SENTINEL_AUDIT_BODY + "%", "%" + SENTINEL_AUDIT_BODY + "%")
                .query(Integer.class)
                .single();
        assertThat(plaintextLeaks).isZero();

        // 11. Append-only THROW 52089 immutability on dbo.family_digest_runs (both UPDATE and DELETE fail with 52089).
        DigestRunRecord run = digestService.recordDigestRun(
                ds, FRIDAY_WEEK, schoolA, studentSec1, guardianSec1,
                MessagingLanguage.ES, DigestRunChannel.EMAIL, "sofia.parent@priv.test",
                DigestRunStatus.SENT, new DigestSummaryCounts(1, 2, true), "msg-immut-1");
        assertThat(run.recipientHashSha256()).hasSize(64).doesNotContain("sofia.parent");

        try (Connection conn = ds.getConnection()) {
            try (PreparedStatement upd = conn.prepareStatement(
                    "UPDATE dbo.family_digest_runs SET status = N'failed' WHERE id = ?")) {
                upd.setLong(1, run.id());
                SQLException ex = catchThrowableOfType(upd::executeUpdate, SQLException.class);
                assertThat((Throwable) ex).isNotNull();
                assertThat(ex.getErrorCode()).isEqualTo(SQL_APPEND_ONLY_IMMUTABLE);
            }
            try (PreparedStatement del = conn.prepareStatement(
                    "DELETE FROM dbo.family_digest_runs WHERE id = ?")) {
                del.setLong(1, run.id());
                SQLException ex = catchThrowableOfType(del::executeUpdate, SQLException.class);
                assertThat((Throwable) ex).isNotNull();
                assertThat(ex.getErrorCode()).isEqualTo(SQL_APPEND_ONLY_IMMUTABLE);
            }
        }
    }

    @Test
    @Order(2)
    void ownClassesCrossSectionTeacherBlockAndSchoolScopeIsolationHold() {
        // Teacher A1 teaches sectionA1 (studentSec1), NOT sectionA2 (studentSec2).
        assertThat(accessService.canStaffReachStudent(ds, teacherA1, studentSec1, sectionA1)).isTrue();
        assertThat(accessService.canStaffReachStudent(ds, teacherA1, studentSec2, sectionA2)).isFalse();
        assertThat(accessService.canStaffReachStudent(ds, teacherA1, studentSec2, null)).isFalse();
        assertThat(accessService.canStaffReachStudent(ds, teacherA1, studentSec1, sectionA2)).isFalse();

        // Cross-section createOrReuseThread throws 403 MessagingAccessDeniedException.
        assertThatThrownBy(() -> messagingService.createOrReuseThread(
                        ds, teacherA1,
                        new CreateThreadRequest(
                                studentSec2, guardianSec2, sectionA2,
                                "Unauthorized Cross-Section", "Should be blocked", MessagingLanguage.EN)))
                .isInstanceOf(MessagingAccessDeniedException.class);

        // Teacher A2 creates a thread for studentSec2 -> Teacher A1 cannot read or reply to it.
        MessageThreadDetail teacherA2Thread = messagingService.createOrReuseThread(
                ds, teacherA2,
                new CreateThreadRequest(
                        studentSec2, guardianSec2, sectionA2,
                        "Biology Lab Update", "Noah did well on the lab.", MessagingLanguage.EN));

        assertThatThrownBy(() -> messagingService.getStaffThreadDetail(
                        ds, teacherA1, teacherA2Thread.thread().id(), false))
                .isInstanceOf(MessagingAccessDeniedException.class);
        assertThatThrownBy(() -> messagingService.postStaffReply(
                        ds, teacherA1,
                        new ReplyMessageRequest(teacherA2Thread.thread().id(), "Sneaky reply", MessagingLanguage.EN)))
                .isInstanceOf(MessagingAccessDeniedException.class);

        // School A registrar/admin CAN reach both students in schoolA (counselor reach is caseload-scoped);
        // School B admin is blocked.
        assertThat(accessService.canStaffReachStudent(ds, schoolAdminA, studentSec1, null)).isTrue();
        assertThat(accessService.canStaffReachStudent(ds, schoolAdminA, studentSec2, null)).isTrue();
        assertThat(accessService.canStaffReachStudent(ds, districtAdmin, studentSec2, null)).isTrue();
        assertThat(accessService.canStaffReachStudent(ds, schoolAdminB, studentSec1, null)).isFalse();
        assertThatThrownBy(() -> messagingService.getStaffThreadDetail(
                        ds, schoolAdminB, teacherA2Thread.thread().id(), false))
                .isInstanceOf(MessagingAccessDeniedException.class);
    }

    @Test
    @Order(3)
    void custodyNoContactMalformedFlagsAndMissingEducationalRightsFailClosed() {
        for (long blockedGuardian : List.of(guardianNoContact, guardianMalformedFlags, guardianNoEdRights)) {
            GuardianPrivacyCheck check = accessService.checkGuardianPrivacy(ds, studentCustody, blockedGuardian);
            assertThat(check.allowed()).isFalse();
            assertThat(check.custodyBlocked()).isTrue();

            assertThatThrownBy(() -> messagingService.createOrReuseThread(
                            ds, teacherA1,
                            new CreateThreadRequest(
                                    studentCustody, blockedGuardian, sectionA1,
                                    "Blocked Contact", "Must fail closed", MessagingLanguage.EN)))
                    .isInstanceOf(MessagingPolicyBlockedException.class);
        }

        // Weekly digest candidate preparation flags custodyBlocked=true with null payload.
        List<DigestDispatchCandidate> candidates =
                digestService.prepareWeeklyDigestCandidates(ds, FRIDAY_WEEK, schoolA);
        assertThat(candidates)
                .filteredOn(c -> c.studentId() == studentCustody && c.guardianId() == guardianNoContact)
                .singleElement()
                .satisfies(c -> {
                    assertThat(c.custodyBlocked()).isTrue();
                    assertThat(c.payload()).isNull();
                });

        // Custody-restricted guardian cannot open or list restricted threads via guardian portal.
        assertThat(messagingService.listGuardianThreads(ds, guardianNoContactUser)).isEmpty();
    }

    @Test
    @Order(4)
    void ferpaAge18SuppressesUntilActiveWaiverUnblocks() {
        // 1. Without waiver: adult student (18+) is blocked for both messaging and weekly digests.
        GuardianPrivacyCheck blockedCheck = accessService.checkGuardianPrivacy(ds, studentAdult18, guardianAdult18);
        assertThat(blockedCheck.allowed()).isFalse();
        assertThat(blockedCheck.ferpaAge18Blocked()).isTrue();
        assertThat(blockedCheck.adultStudent()).isTrue();
        assertThat(blockedCheck.ferpaWaiverActive()).isFalse();

        assertThatThrownBy(() -> messagingService.createOrReuseThread(
                        ds, teacherA1,
                        new CreateThreadRequest(
                                studentAdult18, guardianAdult18, sectionA1,
                                "Senior Check-In", "Blocked without FERPA waiver", MessagingLanguage.EN)))
                .isInstanceOf(MessagingPolicyBlockedException.class)
                .extracting(ex -> ((MessagingPolicyBlockedException) ex).reasonCode())
                .isEqualTo("ferpa_age_18");

        List<DigestDispatchCandidate> beforeWaiver =
                digestService.prepareWeeklyDigestCandidates(ds, FRIDAY_WEEK, schoolA);
        assertThat(beforeWaiver)
                .filteredOn(c -> c.studentId() == studentAdult18 && c.guardianId() == guardianAdult18)
                .singleElement()
                .satisfies(c -> {
                    assertThat(c.ferpaAge18Blocked()).isTrue();
                    assertThat(c.payload()).isNull();
                });

        // 2. Record active, unrevoked FERPA adult consent waiver -> immediately unblocks messaging & digests!
        long waiverId = jdbc.sql("""
                        INSERT INTO dbo.student_ferpa_waivers
                            (student_id, guardian_id, waiver_type, effective_on, expires_on, recorded_by_user_id)
                        VALUES (?, ?, N'student_consent', '2026-09-01', NULL, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(studentAdult18, guardianAdult18, schoolAdminA)
                .query(Long.class)
                .single();
        assertThat(waiverId).isPositive();

        GuardianPrivacyCheck unblockedCheck = accessService.checkGuardianPrivacy(ds, studentAdult18, guardianAdult18);
        assertThat(unblockedCheck.allowed()).isTrue();
        assertThat(unblockedCheck.ferpaAge18Blocked()).isFalse();
        assertThat(unblockedCheck.ferpaWaiverActive()).isTrue();

        MessageThreadDetail unblockedThread = messagingService.createOrReuseThread(
                ds, teacherA1,
                new CreateThreadRequest(
                        studentAdult18, guardianAdult18, sectionA1,
                        "Senior Graduation Check", "Waiver active — welcome!", MessagingLanguage.EN));
        assertThat(unblockedThread.ferpaAge18Locked()).isFalse();
        assertThat(unblockedThread.canReply()).isTrue();

        FamilyMessageView guardianReply = messagingService.postGuardianReply(
                ds, guardianAdult18User,
                new ReplyMessageRequest(unblockedThread.thread().id(), "Thank you!", MessagingLanguage.EN));
        assertThat(guardianReply.originalBody()).isEqualTo("Thank you!");

        List<DigestDispatchCandidate> afterWaiver =
                digestService.prepareWeeklyDigestCandidates(ds, FRIDAY_WEEK, schoolA);
        assertThat(afterWaiver)
                .filteredOn(c -> c.studentId() == studentAdult18 && c.guardianId() == guardianAdult18)
                .singleElement()
                .satisfies(c -> {
                    assertThat(c.ferpaAge18Blocked()).isFalse();
                    assertThat(c.payload()).isNotNull();
                });

        // 3. Revoking waiver re-locks guardian view with zero leaked message bodies!
        jdbc.sql("UPDATE dbo.student_ferpa_waivers SET revoked_at = SYSUTCDATETIME(), revoked_by_user_id = ? WHERE id = ?")
                .params(schoolAdminA, waiverId).update();

        MessageThreadDetail relockedView = messagingService.getGuardianThreadDetail(
                ds, guardianAdult18User, unblockedThread.thread().id(), false);
        assertThat(relockedView.ferpaAge18Locked()).isTrue();
        assertThat(relockedView.canReply()).isFalse();
        assertThat(relockedView.messages()).isEmpty();
        assertThat(relockedView.thread().lastMessagePreview()).isNull();
    }

    @Test
    @Order(5)
    void quietHoursDeferExternalNotificationsWhilePersistingInPortalImmediately() {
        try {
            // 1. District quiet hours (22:30 Detroit -> defers to 08:00 next morning).
            clock.set(QUIET_NIGHT);
            MessageThreadDetail nightThread = messagingService.createOrReuseThread(
                    ds, teacherA1,
                    new CreateThreadRequest(
                            studentSec1, guardianSec1, sectionA1,
                            "Evening Homework Note", "Please bring your calculator tomorrow.",
                            MessagingLanguage.EN,
                            new StaffQuietHours(LocalTime.of(18, 0), LocalTime.of(7, 30), "America/Detroit")));
            FamilyMessageView deferredMsg = nightThread.messages().getLast();
            assertThat(deferredMsg.notifyStatus()).isEqualTo(MessageNotifyStatus.DEFERRED_QUIET_HOURS);
            assertThat(deferredMsg.deferredUntil())
                    .isEqualTo(ZonedDateTime.of(2026, 11, 21, 8, 0, 0, 0, DETROIT).toInstant());

            // Message is immediately visible in guardian portal despite quiet-hours notification deferral!
            MessageThreadDetail guardianView = messagingService.getGuardianThreadDetail(
                    ds, guardianSec1User, nightThread.thread().id(), false);
            assertThat(guardianView.messages())
                    .extracting(FamilyMessageView::originalBody)
                    .contains("Please bring your calculator tomorrow.");

            // 2. Per-thread staff quiet hours (18:00–07:30 Detroit): guardian reply at 19:00 defers to 07:30!
            clock.set(ZonedDateTime.of(2026, 11, 20, 19, 0, 0, 0, DETROIT).toInstant());
            FamilyMessageView guardianReply = messagingService.postGuardianReply(
                    ds, guardianSec1User,
                    new ReplyMessageRequest(nightThread.thread().id(), "Gracias, lo traerá.", MessagingLanguage.ES));
            assertThat(guardianReply.notifyStatus()).isEqualTo(MessageNotifyStatus.DEFERRED_QUIET_HOURS);
            assertThat(guardianReply.deferredUntil())
                    .isEqualTo(ZonedDateTime.of(2026, 11, 21, 7, 30, 0, 0, DETROIT).toInstant());
        } finally {
            clock.set(DAYTIME_FRIDAY);
        }
    }

    @Test
    @Order(6)
    void zdrTranslationFailsClosedWhenDisabledOrUnverifiedAndPreservesOriginalVerbatim() {
        clock.set(ZonedDateTime.of(2026, 11, 21, 10, 0, 0, 0, DETROIT).toInstant());
        String originalEnglish = "Please review Chapter 4 problems before Friday's quiz.";

        // 1. Fail-closed when AiProvider reports NOT_VERIFIED ZDR (even with translationEnabled=true).
        AtomicInteger unverifiedCalls = new AtomicInteger();
        AiProvider unverifiedProvider = new StubAiProvider(AiProvider.ZdrStatus.NOT_VERIFIED, req -> {
            unverifiedCalls.incrementAndGet();
            return new AiProvider.AiResponse("SHOULD_NEVER_RUN", 10, 10);
        });
        FamilyMessagingService unverifiedSvc = new FamilyMessagingService(
                accessService, preferenceService, complianceGuard,
                new AiProviderTranslator(unverifiedProvider), true);
        assertThat(unverifiedSvc.isTranslationActive()).isFalse();

        MessageThreadDetail unverifiedDetail = unverifiedSvc.createOrReuseThread(
                ds, teacherA1,
                new CreateThreadRequest(
                        studentSec1, guardianSec1, sectionA1,
                        "ZDR Unverified Test", originalEnglish, MessagingLanguage.EN));
        FamilyMessageView unverifiedMsg = unverifiedDetail.messages().getLast();
        assertThat(unverifiedCalls.get()).isZero();
        assertThat(unverifiedMsg.originalBody()).isEqualTo(originalEnglish);
        assertThat(unverifiedMsg.translatedBody()).isNull();
        assertThat(unverifiedMsg.translatedLanguage()).isNull();
        assertThat(unverifiedMsg.translationProvider()).isEqualTo(TranslationProvider.NONE);

        // 2. Fail-closed when translationEnabled=false even if AiProvider is ZDR-verified.
        AtomicInteger disabledCalls = new AtomicInteger();
        AiProvider verifiedProvider = new StubAiProvider(AiProvider.ZdrStatus.VERIFIED, req -> {
            disabledCalls.incrementAndGet();
            return new AiProvider.AiResponse("Por favor revisa los problemas del Capítulo 4 antes del examen del viernes.", 20, 22);
        });
        FamilyMessagingService disabledSvc = new FamilyMessagingService(
                accessService, preferenceService, complianceGuard,
                new AiProviderTranslator(verifiedProvider), false);
        assertThat(disabledSvc.isTranslationActive()).isFalse();

        FamilyMessageView disabledReply = disabledSvc.postStaffReply(
                ds, teacherA1,
                new ReplyMessageRequest(unverifiedDetail.thread().id(), originalEnglish, MessagingLanguage.EN));
        assertThat(disabledCalls.get()).isZero();
        assertThat(disabledReply.originalBody()).isEqualTo(originalEnglish);
        assertThat(disabledReply.translatedBody()).isNull();
        assertThat(disabledReply.translationProvider()).isEqualTo(TranslationProvider.NONE);

        // 3. Verified ZDR + translationEnabled=true translates EN -> ES AND preserves original_body verbatim!
        FamilyMessagingService activeZdrSvc = new FamilyMessagingService(
                accessService, preferenceService, complianceGuard,
                new AiProviderTranslator(verifiedProvider, TranslationProvider.BEDROCK_ZDR), true);
        assertThat(activeZdrSvc.isTranslationActive()).isTrue();

        FamilyMessageView translatedReply = activeZdrSvc.postStaffReply(
                ds, teacherA1,
                new ReplyMessageRequest(unverifiedDetail.thread().id(), originalEnglish, MessagingLanguage.EN));
        assertThat(disabledCalls.get()).isEqualTo(1);
        assertThat(translatedReply.originalLanguage()).isEqualTo(MessagingLanguage.EN);
        assertThat(translatedReply.originalBody()).isEqualTo(originalEnglish);
        assertThat(translatedReply.translatedLanguage()).isEqualTo(MessagingLanguage.ES);
        assertThat(translatedReply.translatedBody())
                .isEqualTo("Por favor revisa los problemas del Capítulo 4 antes del examen del viernes.");
        assertThat(translatedReply.translationProvider()).isEqualTo(TranslationProvider.BEDROCK_ZDR);
    }

    @Test
    @Order(7)
    void fridayDigestRendersAllFourLanguagesWithRtlForArabicAndZeroAntiStigmaOrUnpublishedLeakage() {
        clock.set(DAYTIME_FRIDAY);
        List<String> forbiddenStigmaTokens = List.of(
                "frpl",
                "free lunch",
                "reduced lunch",
                "reduced-price",
                "free/reduced",
                "direct_cert",
                "snap",
                "cep",
                "waiver",
                "fee waiver",
                "economically disadvantaged",
                "poverty",
                SENTINEL_UNPUBLISHED_TITLE.toLowerCase(Locale.ROOT));

        for (MessagingLanguage lang : List.of(
                MessagingLanguage.EN, MessagingLanguage.ES, MessagingLanguage.AR, MessagingLanguage.BN)) {
            preferenceService.upsertGuardianPreference(
                    ds, guardianSec1User,
                    new UpsertDigestPreferenceRequest(
                            studentSec1, true, DigestDeliveryChannel.EMAIL, lang, true, true, true));

            FamilyDigestPreference effective =
                    preferenceService.getEffectivePreference(ds, guardianSec1, studentSec1);
            WeeklyDigestPayload payload =
                    digestService.buildDigestPayload(ds, guardianSec1, studentSec1, FRIDAY_WEEK, effective);

            // Published missing assignment included; unpublished draft strictly excluded!
            assertThat(payload.missingAssignments())
                    .extracting(m -> m.title())
                    .containsExactly("Quadratic Equations Practice")
                    .doesNotContain(SENTINEL_UNPUBLISHED_TITLE);
            assertThat(payload.courseGrades())
                    .singleElement()
                    .satisfies(g -> {
                        assertThat(g.courseCode()).isEqualTo("ALG2");
                        assertThat(g.letterGrade()).isEqualTo("A-");
                        assertThat(g.percentage()).isEqualByComparingTo(new BigDecimal("91.50"));
                    });
            assertThat(payload.attendance().daysRecorded()).isEqualTo(5);
            assertThat(payload.attendance().daysPresent()).isEqualTo(2);
            assertThat(payload.attendance().daysTardy()).isEqualTo(1);
            assertThat(payload.attendance().totalAbsences()).isEqualTo(2);
            assertThat(payload.balances().feeBalanceDue()).isEqualByComparingTo(new BigDecimal("35.00"));
            assertThat(payload.balances().cafeteriaBalanceDollars()).isEqualByComparingTo(new BigDecimal("4.25"));

            RenderedWeeklyDigest rendered = digestService.templateRenderer().render(payload);
            assertThat(rendered.language()).isEqualTo(lang);
            if (lang == MessagingLanguage.AR) {
                assertThat(rendered.direction()).isEqualTo("rtl");
                assertThat(rendered.htmlBody()).contains("dir=\"rtl\" lang=\"ar\"");
            } else {
                assertThat(rendered.direction()).isEqualTo("ltr");
                assertThat(rendered.htmlBody()).contains("dir=\"ltr\" lang=\"" + lang.code() + "\"");
            }

            String combined = (rendered.subject() + "\n" + rendered.textBody() + "\n"
                    + rendered.htmlBody() + "\n" + rendered.smsSummary()).toLowerCase(Locale.ROOT);
            assertThat(combined).contains("$35.00").contains("$4.25");
            for (String forbidden : forbiddenStigmaTokens) {
                assertThat(combined)
                        .as("Digest in %s must NEVER contain '%s'", lang.code(), forbidden)
                        .doesNotContain(forbidden);
            }
        }
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private static final class StubAiProvider implements AiProvider {
        private final ZdrStatus status;
        private final java.util.function.Function<AiRequest, AiResponse> handler;

        StubAiProvider(ZdrStatus status, java.util.function.Function<AiRequest, AiResponse> handler) {
            this.status = status;
            this.handler = handler;
        }

        @Override
        public String providerId() {
            return "stub-ai-provider";
        }

        @Override
        public ZdrStatus zdrStatus() {
            return status;
        }

        @Override
        public AiResponse complete(AiRequest request) {
            return handler.apply(request);
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;

        MutableClock(Instant initial, ZoneId zone) {
            this.current = new AtomicReference<>(initial);
            this.zone = zone;
        }

        void set(Instant next) {
            current.set(next);
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId targetZone) {
            return new MutableClockView(current, targetZone);
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    private static final class MutableClockView extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;

        MutableClockView(AtomicReference<Instant> current, ZoneId zone) {
            this.current = current;
            this.zone = zone;
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId targetZone) {
            return new MutableClockView(current, targetZone);
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    private static long seedStaffUser(String email, String displayName, String roleKey, Long schoolId) {
        long userId = jdbc.sql(
                        "INSERT INTO dbo.users (email, display_name, status) VALUES (?, ?, N'active'); SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .params(email, displayName)
                .query(Long.class)
                .single();
        if (schoolId == null) {
            jdbc.sql("""
                    INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                    SELECT ?, r.id, NULL, 1 FROM dbo.roles AS r WHERE r.role_key = ?
                    """)
                    .params(userId, roleKey)
                    .update();
        } else {
            jdbc.sql("""
                    INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                    SELECT ?, r.id, ?, 1 FROM dbo.roles AS r WHERE r.role_key = ?
                    """)
                    .params(userId, schoolId, roleKey)
                    .update();
            jdbc.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)")
                    .params(userId, schoolId)
                    .update();
        }
        return userId;
    }

    private static long seedPortalUser(String email, String displayName) {
        return jdbc.sql(
                        "INSERT INTO dbo.users (email, display_name, status) VALUES (?, ?, N'active'); SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .params(email, displayName)
                .query(Long.class)
                .single();
    }

    private static long seedStudent(
            long schoolId, String sisId, String firstName, String lastName, LocalDate birthDate, String grade) {
        long studentId = jdbc.sql("""
                        INSERT INTO dbo.students
                            (school_id, sis_id, first_name, last_name, birth_date, grade_level, status)
                        VALUES (?, ?, ?, ?, ?, ?, N'active');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(schoolId, sisId, firstName, lastName, Date.valueOf(birthDate), grade)
                .query(Long.class)
                .single();
        jdbc.sql("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, start_date, end_date, status, is_primary, enrollment_role, fte)
                VALUES (?, ?, ?, ?, '2026-08-25', NULL, N'active', 1, N'home', 1.00)
                """)
                .params(studentId, schoolId, schoolYearId, grade)
                .update();
        return studentId;
    }

    private static long seedGuardian(
            long userId, String firstName, String lastName, String email, String mobile, String preferredLanguage) {
        return jdbc.sql("""
                        INSERT INTO dbo.guardians
                            (user_id, first_name, last_name, email, phone_mobile, preferred_phone_kind, preferred_language)
                        VALUES (?, ?, ?, ?, ?, N'mobile', ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(userId, firstName, lastName, email, mobile, preferredLanguage)
                .query(Long.class)
                .single();
    }

    private static void linkGuardian(long studentId, long guardianId, String flagsJson, int educationalRights) {
        jdbc.sql("""
                INSERT INTO dbo.student_guardians
                    (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json)
                VALUES (?, ?, N'Parent', ?, 1, ?)
                """)
                .params(studentId, guardianId, educationalRights, flagsJson)
                .update();
    }

    private static void rosterStudent(long studentId, long sectionId) {
        jdbc.sql("""
                INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status)
                VALUES (?, ?, '2026-08-25', N'active')
                """)
                .params(studentId, sectionId)
                .update();
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .query(Long.class)
                .single();
    }
}
