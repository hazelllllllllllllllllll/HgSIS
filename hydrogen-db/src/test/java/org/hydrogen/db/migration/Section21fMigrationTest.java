package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.query.SisQueryRunner.SisQueryException;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server migration verification for
 * {@code V066__section_21f_virtual_and_two_way_interactions.sql}:
 * <ul>
 *   <li>Dual-seeded permissions {@code academics.section_21f_manage} ({@code 2630}) and
 *       {@code attendance.virtual_twi_log} ({@code 2640}) in both {@code dbo.permissions} and
 *       {@code dbo.role_permissions};</li>
 *   <li>All 8 Michigan MCL 388.1621f statutory denial reason CHECK constraint values (and rejection
 *       of non-statutory values);</li>
 *   <li>{@code count_week_number} {@code 1..4} CHECK constraint on
 *       {@code dbo.virtual_two_way_interactions};</li>
 *   <li>Set-based {@code dbo.record_changes} audit triggers capturing {@code actor_user_id} on
 *       both tables;</li>
 *   <li>Explicit {@code DENY} to {@code sis_query} (SQL Server error {@code 229}) on both base
 *       tables and {@code ON DELETE NO ACTION} on every foreign key.</li>
 * </ul>
 */
class Section21fMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final int CHECK_CONSTRAINT_VIOLATION = 547;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static final List<String> ALL_EIGHT_STATUTORY_DENIAL_CODES = List.of(
            "previously_gained_credit",
            "not_capable_generating_credit",
            "inconsistent_with_grad_plan",
            "not_enrolled_prior_term",
            "failed_previous_virtual",
            "missing_prerequisite",
            "cost_exceeds_statutory_cap",
            "enrollment_limit_exceeded");

    private static String db;
    private static DriverManagerDataSource ds;

    private static long districtId;
    private static long schoolId;
    private static long schoolYearId;
    private static long adminUserId;
    private static long mentorUserId;
    private static long studentId;
    private static long guardianId;
    private static long courseId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("v066_section21f");
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        MIGRATOR.migrateDistrict(district(db), ds);

        districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'sec21f-v066', N'Huron Valley Schools')");
        schoolId = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Huron High School', N'06601')");
        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)");

        adminUserId = insert("INSERT INTO dbo.users (email, display_name, status) "
                + "VALUES (N'admin@sec21f.test', N'Alex Admin', N'active')");
        mentorUserId = insert("INSERT INTO dbo.users (email, display_name, status, state_staff_id) "
                + "VALUES (N'mentor@sec21f.test', N'Taylor Mentor', N'active', N'912345')");
        assignRole(adminUserId, "district_admin", null);
        assignRole(mentorUserId, "teacher", schoolId);

        studentId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, birth_date) "
                + "VALUES (" + schoolId + ", N'S21F-1001', N'Maya', N'Lin', N'11', '2010-03-14')");
        guardianId = insert("INSERT INTO dbo.guardians (first_name, last_name, email) "
                + "VALUES (N'Grace', N'Lin', N'grace.lin@sec21f.test')");
        courseId = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, department, credits, delivery_mode) "
                + "VALUES (" + districtId + ", " + schoolId + ", N'V21F-101', N'AP Psychology (Virtual)', N'Social Studies', 1.00, N'section_21f_virtual')");
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionsAreDualSeededAndSynced() throws SQLException {
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        SELECT permission_key, area, sort_order, default_role_keys
                        FROM dbo.permissions
                        WHERE permission_key IN (N'academics.section_21f_manage', N'attendance.virtual_twi_log')
                        ORDER BY sort_order
                        """);
                ResultSet rs = ps.executeQuery()) {
            List<String> keys = new ArrayList<>();
            while (rs.next()) {
                String key = rs.getString("permission_key");
                String area = rs.getString("area");
                int sortOrder = rs.getInt("sort_order");
                String defaults = rs.getString("default_role_keys");
                keys.add(key);

                if ("academics.section_21f_manage".equals(key)) {
                    assertThat(area).isEqualTo("grading");
                    assertThat(sortOrder).isEqualTo(2630);
                    assertThat(Set.of(defaults.split(","))).containsExactlyInAnyOrder(
                            "district_admin", "school_admin", "counselor", "registrar");
                } else if ("attendance.virtual_twi_log".equals(key)) {
                    assertThat(area).isEqualTo("daily");
                    assertThat(sortOrder).isEqualTo(2640);
                    assertThat(Set.of(defaults.split(","))).containsExactlyInAnyOrder(
                            "district_admin", "school_admin", "counselor", "teacher");
                }

                Set<String> expectedRoles = Set.of(defaults.split(","));
                Set<String> actualRoles = roleKeysForPermission(conn, key);
                assertThat(actualRoles).as("role_permissions for " + key).containsAll(expectedRoles);
            }
            assertThat(keys).containsExactly("academics.section_21f_manage", "attendance.virtual_twi_log");
        }
    }

    @Test
    void allEightStatutoryDenialReasonCodesPassAndInvalidCodeIsRejected() throws SQLException {
        for (int i = 0; i < ALL_EIGHT_STATUTORY_DENIAL_CODES.size(); i++) {
            String reason = ALL_EIGHT_STATUTORY_DENIAL_CODES.get(i);
            long id = insert("""
                    INSERT INTO dbo.section_21f_requests
                        (student_id, school_year_id, term_code, course_id, parent_consent_given,
                         parent_consent_by_guardian_id, status, denial_reason_code,
                         denial_written_notice_sent_on, isd_appeal_rights_included, decided_by_user_id)
                    VALUES (%d, %d, N'S1-DENY-%d', %d, 1, %d, N'denied', N'%s', '2026-09-15', 1, %d)
                    """.formatted(studentId, schoolYearId, i, courseId, guardianId, reason, adminUserId));
            assertThat(id).isPositive();
        }

        SQLException invalidReason = catchThrowableOfType(() -> execute("""
                INSERT INTO dbo.section_21f_requests
                    (student_id, school_year_id, term_code, course_id, parent_consent_given,
                     status, denial_reason_code)
                VALUES (%d, %d, N'S1-BAD', %d, 1, N'denied', N'administrative_preference')
                """.formatted(studentId, schoolYearId, courseId)), SQLException.class);
        assertThat((Throwable) invalidReason).isNotNull();
        assertThat(invalidReason.getErrorCode()).isEqualTo(CHECK_CONSTRAINT_VIOLATION);

        SQLException invalidStatus = catchThrowableOfType(() -> execute("""
                INSERT INTO dbo.section_21f_requests
                    (student_id, school_year_id, term_code, course_id, parent_consent_given, status)
                VALUES (%d, %d, N'S1-BAD-ST', %d, 1, N'waitlisted')
                """.formatted(studentId, schoolYearId, courseId)), SQLException.class);
        assertThat((Throwable) invalidStatus).isNotNull();
        assertThat(invalidStatus.getErrorCode()).isEqualTo(CHECK_CONSTRAINT_VIOLATION);
    }

    @Test
    void countWeekNumberOneToFourCheckIsEnforced() throws SQLException {
        long requestId = insert("""
                INSERT INTO dbo.section_21f_requests
                    (student_id, school_year_id, term_code, course_id, parent_consent_given,
                     mentor_user_id, status)
                VALUES (%d, %d, N'S1-TWI', %d, 1, %d, N'approved')
                """.formatted(studentId, schoolYearId, courseId, mentorUserId));

        for (int week = 1; week <= 4; week++) {
            long twiId = insert("""
                    INSERT INTO dbo.virtual_two_way_interactions
                        (section_21f_request_id, student_id, count_week_number, week_starts_on, week_ends_on,
                         mentor_user_id, interaction_at, channel, two_way_verified, course_content_summary)
                    VALUES (%d, %d, %d, DATEADD(DAY, %d, '2026-10-07'), DATEADD(DAY, %d, '2026-10-07'),
                            %d, '2026-10-08T14:30:00', N'lms_message', 1, N'Discussed Unit %d progress and quiz review.')
                    """.formatted(requestId, studentId, week, (week - 1) * 7, (week - 1) * 7 + 6, mentorUserId, week));
            assertThat(twiId).isPositive();
        }

        SQLException weekZero = catchThrowableOfType(() -> execute("""
                INSERT INTO dbo.virtual_two_way_interactions
                    (section_21f_request_id, student_id, count_week_number, week_starts_on, week_ends_on,
                     mentor_user_id, interaction_at, channel, two_way_verified, course_content_summary)
                VALUES (%d, %d, 0, '2026-09-30', '2026-10-06', %d, '2026-10-01T10:00:00', N'email', 1, N'Invalid week 0')
                """.formatted(requestId, studentId, mentorUserId)), SQLException.class);
        assertThat((Throwable) weekZero).isNotNull();
        assertThat(weekZero.getErrorCode()).isEqualTo(CHECK_CONSTRAINT_VIOLATION);

        SQLException weekFive = catchThrowableOfType(() -> execute("""
                INSERT INTO dbo.virtual_two_way_interactions
                    (section_21f_request_id, student_id, count_week_number, week_starts_on, week_ends_on,
                     mentor_user_id, interaction_at, channel, two_way_verified, course_content_summary)
                VALUES (%d, %d, 5, '2026-11-04', '2026-11-10', %d, '2026-11-05T10:00:00', N'email', 1, N'Invalid week 5')
                """.formatted(requestId, studentId, mentorUserId)), SQLException.class);
        assertThat((Throwable) weekFive).isNotNull();
        assertThat(weekFive.getErrorCode()).isEqualTo(CHECK_CONSTRAINT_VIOLATION);

        SQLException badChannel = catchThrowableOfType(() -> execute("""
                INSERT INTO dbo.virtual_two_way_interactions
                    (section_21f_request_id, student_id, count_week_number, week_starts_on, week_ends_on,
                     mentor_user_id, interaction_at, channel, two_way_verified, course_content_summary)
                VALUES (%d, %d, 1, '2026-10-07', '2026-10-13', %d, '2026-10-08T10:00:00', N'sms_blast', 1, N'Invalid channel')
                """.formatted(requestId, studentId, mentorUserId)), SQLException.class);
        assertThat((Throwable) badChannel).isNotNull();
        assertThat(badChannel.getErrorCode()).isEqualTo(CHECK_CONSTRAINT_VIOLATION);
    }

    @Test
    void auditTriggersCaptureActorOnBothTablesAndAllForeignKeysUseNoAction() throws SQLException {
        ActorContextConnection audited = new ActorContextConnection(ds);
        long reqId = audited.callAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.section_21f_requests
                        (student_id, school_year_id, term_code, course_id, provider_name,
                         parent_consent_given, status)
                    VALUES (?, ?, N'S2-AUDIT', ?, N'Michigan Virtual', 1, N'requested');
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                ps.setLong(1, studentId);
                ps.setLong(2, schoolYearId);
                ps.setLong(3, courseId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        });

        audited.runAs(adminUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.section_21f_requests
                    SET status = N'approved', mentor_user_id = ?, decided_by_user_id = ?, decided_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setLong(1, mentorUserId);
                ps.setLong(2, adminUserId);
                ps.setLong(3, reqId);
                ps.executeUpdate();
            }
        });

        long twiId = audited.callAs(mentorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.virtual_two_way_interactions
                        (section_21f_request_id, student_id, count_week_number, week_starts_on, week_ends_on,
                         mentor_user_id, interaction_at, channel, two_way_verified, course_content_summary)
                    VALUES (?, ?, 1, '2027-02-10', '2027-02-16', ?, '2027-02-11T15:00:00', N'video_call', 1,
                            N'Reviewed Chapter 3 lab rubric with student response.');
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                ps.setLong(1, reqId);
                ps.setLong(2, studentId);
                ps.setLong(3, mentorUserId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        });

        try (Connection conn = ds.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT COUNT(*)
                    FROM dbo.record_changes
                    WHERE table_name = N'section_21f_requests'
                      AND record_id = ?
                      AND operation = 'UPDATE'
                      AND column_name = N'status'
                      AND old_value = N'requested'
                      AND new_value = N'approved'
                      AND actor_user_id = ?
                    """)) {
                ps.setLong(1, reqId);
                ps.setLong(2, adminUserId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    assertThat(rs.getInt(1)).isEqualTo(1);
                }
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT COUNT(*)
                    FROM dbo.record_changes
                    WHERE table_name = N'virtual_two_way_interactions'
                      AND record_id = ?
                      AND operation = 'INSERT'
                      AND column_name = N'channel'
                      AND new_value = N'video_call'
                      AND actor_user_id = ?
                    """)) {
                ps.setLong(1, twiId);
                ps.setLong(2, mentorUserId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    assertThat(rs.getInt(1)).isEqualTo(1);
                }
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (
                        OBJECT_ID(N'dbo.section_21f_requests'),
                        OBJECT_ID(N'dbo.virtual_two_way_interactions')
                    )
                      AND delete_referential_action <> 0
                    """);
                    ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(rs.getInt(1)).as("all foreign keys must use ON DELETE NO ACTION").isZero();
            }
        }
    }

    @Test
    void sisQueryIsDeniedBothBaseTables() {
        TenantDescriptor tenant = district(db);
        for (String table : List.of("dbo.section_21f_requests", "dbo.virtual_two_way_interactions")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(tenant, adminUserId, "SELECT TOP (1) * FROM " + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on " + table).isNotNull();
            assertThat(sqlErrorCode(denied)).isEqualTo(PERMISSION_DENIED);
        }
    }

    private static int sqlErrorCode(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx) {
                return sqlEx.getErrorCode();
            }
            cur = cur.getCause();
        }
        return -1;
    }

    private static Set<String> roleKeysForPermission(Connection conn, String permissionKey) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT r.role_key
                FROM dbo.role_permissions rp
                JOIN dbo.roles r ON r.id = rp.role_id
                WHERE rp.permission_key = ?
                """)) {
            ps.setString(1, permissionKey);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
        }
        return Set.copyOf(out);
    }

    private static void assignRole(long userId, String roleKey, Long schoolId) throws SQLException {
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key = ?
                        """)) {
            ps.setLong(1, userId);
            if (schoolId == null) {
                ps.setNull(2, java.sql.Types.BIGINT);
            } else {
                ps.setLong(2, schoolId);
            }
            ps.setString(3, roleKey);
            ps.executeUpdate();
        }
    }

    private static long insert(String sql) throws SQLException {
        try (Connection conn = DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
                Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Connection conn = DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
                Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private static TenantDescriptor district(String dbName) {
        return new TenantDescriptor(
                "sec21f-v066",
                "Huron Valley Schools",
                Set.of("sec21f-v066.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }
}
