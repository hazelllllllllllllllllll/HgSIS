package org.hydrogen.domain.registrar;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.ResidencyAddress;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.ResidencyChangeRequestRow;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.ResidencyQueueDashboard;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.SubmitResidencyRequestCommand;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Household residency and address change request workflow ({@code dbo.residency_change_requests},
 * {@code dbo.households}, {@code dbo.household_members}, and optional {@code dbo.student_transport_profiles}).
 *
 * <p>All state-changing writes execute through {@link ActorContextConnection} so SQL Server's
 * {@code dbo.record_changes} audit triggers record {@code sis_actor_user_id}.
 */
@Service
public class ResidencyChangeService {

    private static final String PERM_DISTRICT_SETTINGS = "district.settings";
    private static final Set<String> VALID_STATUS_FILTERS = Set.of("pending", "approved", "denied");
    private static final int MAX_STREET_LENGTH = 200;
    private static final int MAX_CITY_LENGTH = 100;
    private static final int MAX_POSTAL_LENGTH = 10;
    private static final int MAX_NOTE_LENGTH = 1000;
    private static final int MAX_TRANSPORT_NOTE_LENGTH = 1000;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final StudentScopeService studentScopeService;

    @Autowired
    public ResidencyChangeService(StudentScopeService studentScopeService) {
        this.studentScopeService = Objects.requireNonNull(studentScopeService, "studentScopeService");
    }

    public ResidencyChangeService() {
        this(new StudentScopeService());
    }

    /**
     * Returns {@code true} when {@code actorUserId} is an active user holding
     * {@code registrar.residency_review} or {@code district.settings}.
     */
    public boolean canReview(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return false;
        }
        Long count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status COLLATE DATABASE_DEFAULT = N'active'
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (?, ?)
                        """)
                .params(actorUserId, RegistrarDataOpsModels.PERM_RESIDENCY_REVIEW, PERM_DISTRICT_SETTINGS)
                .query(Long.class)
                .single();
        return count != null && count > 0;
    }

    /**
     * Loads the scoped residency change review queue along with pending/approved/denied counts
     * and per-request household sibling counts.
     */
    public ResidencyQueueDashboard loadQueue(
            DataSource ds, long actorUserId, String statusFilter, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        requireReviewAccess(ds, actorUserId);

        ScopeFilter filter = studentScopeService.viewFilter(ds, actorUserId);
        if (filter.isNone()) {
            return new ResidencyQueueDashboard(List.of(), 0, 0, 0, true);
        }

        JdbcClient jdbc = JdbcClient.create(ds);

        // 1. Aggregate status counts across in-scope requests (respecting optional schoolId filter).
        StringBuilder countSql = new StringBuilder("""
                SELECT r.status, COUNT(*) AS cnt
                FROM dbo.residency_change_requests AS r
                JOIN dbo.students AS s ON s.id = r.student_id
                WHERE (%s)
                """.formatted(filter.sql()));
        List<Object> countParams = new ArrayList<>(filter.params());
        if (schoolId != null && schoolId > 0) {
            countSql.append(" AND r.school_id = ?");
            countParams.add(schoolId);
        }
        countSql.append(" GROUP BY r.status");

        int[] statusCounts = new int[3]; // 0=pending, 1=approved, 2=denied
        jdbc.sql(countSql.toString())
                .params(countParams)
                .query((rs, rowNum) -> {
                    String st = trimToEmpty(rs.getString("status")).toLowerCase(Locale.ROOT);
                    int cnt = rs.getInt("cnt");
                    switch (st) {
                        case "pending" -> statusCounts[0] += cnt;
                        case "approved" -> statusCounts[1] += cnt;
                        case "denied" -> statusCounts[2] += cnt;
                        default -> {
                            // Ignore unknown status values
                        }
                    }
                    return null;
                })
                .list();

        // 2. Load detailed queue rows matching optional statusFilter and schoolId.
        String normalizedStatus = normalizeStatusFilter(statusFilter);
        StringBuilder querySql = new StringBuilder(BASE_REQUEST_SELECT)
                .append(" WHERE (")
                .append(filter.sql())
                .append(")");
        List<Object> queryParams = new ArrayList<>(filter.params());
        if (normalizedStatus != null) {
            querySql.append(" AND r.status COLLATE DATABASE_DEFAULT = ?");
            queryParams.add(normalizedStatus);
        }
        if (schoolId != null && schoolId > 0) {
            querySql.append(" AND r.school_id = ?");
            queryParams.add(schoolId);
        }
        querySql.append("""
                 ORDER BY
                    CASE WHEN r.status COLLATE DATABASE_DEFAULT = N'pending' THEN 0 ELSE 1 END,
                    r.created_at DESC,
                    r.id DESC
                """);

        List<ResidencyChangeRequestRow> rows = jdbc.sql(querySql.toString())
                .params(queryParams)
                .query((rs, rowNum) -> mapRequestRow(rs))
                .list();

        return new ResidencyQueueDashboard(rows, statusCounts[0], statusCounts[1], statusCounts[2], true);
    }

    /**
     * Lists all residency change requests submitted for a single student, newest first.
     */
    public List<ResidencyChangeRequestRow> listForStudent(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (studentId <= 0) {
            return List.of();
        }
        return JdbcClient.create(ds)
                .sql(BASE_REQUEST_SELECT + " WHERE r.student_id = ? ORDER BY r.created_at DESC, r.id DESC")
                .param(studentId)
                .query((rs, rowNum) -> mapRequestRow(rs))
                .list();
    }

    /**
     * Submits a new pending residency change request for {@code studentId}, snapshotting the
     * student's current household address into {@code current_address_json}.
     */
    public ResidencyChangeRequestRow submitRequest(
            DataSource ds, long actorUserId, long studentId, SubmitResidencyRequestCommand command) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(command, "command");
        if (actorUserId <= 0) {
            throw new IllegalArgumentException("actorUserId must be positive.");
        }
        if (studentId <= 0) {
            throw new IllegalArgumentException("studentId must be positive.");
        }

        if (!canSubmitForStudent(ds, actorUserId, studentId)) {
            throw new RegistrarDataOpsAccessDeniedException(
                    "You are not authorized to submit a residency change request for student " + studentId + ".");
        }

        ResidencyAddress proposed = validateAndNormalizeAddress(command);
        String cleanNote = truncate(trimToNull(command.note()), MAX_NOTE_LENGTH);

        JdbcClient jdbc = JdbcClient.create(ds);
        StudentSchoolInfo studentInfo = jdbc.sql("""
                        SELECT id, school_id, status
                        FROM dbo.students
                        WHERE id = ?
                        """)
                .param(studentId)
                .query((rs, rowNum) -> new StudentSchoolInfo(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        trimToEmpty(rs.getString("status"))))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));

        if ("merged".equalsIgnoreCase(studentInfo.status())) {
            throw new IllegalStateException("Cannot submit a residency change request for a merged student.");
        }

        ResidencyAddress currentAddress = loadCurrentHouseholdAddress(jdbc, studentId);
        String currentJson = currentAddress == null ? null : toAddressJson(currentAddress);
        String proposedJson = toAddressJson(proposed);

        long requestId;
        try {
            requestId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.residency_change_requests
                            (student_id, school_id, submitted_by_user_id, current_address_json,
                             proposed_address_json, effective_date, status, review_note)
                        VALUES (?, ?, ?, ?, ?, ?, N'pending', ?)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, studentId);
                    ps.setLong(2, studentInfo.schoolId());
                    ps.setLong(3, actorUserId);
                    setNullableString(ps, 4, currentJson);
                    ps.setString(5, proposedJson);
                    if (command.effectiveDate() != null) {
                        ps.setDate(6, Date.valueOf(command.effectiveDate()));
                    } else {
                        ps.setNull(6, Types.DATE);
                    }
                    setNullableString(ps, 7, cleanNote);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new SQLException("Failed to read generated id from dbo.residency_change_requests");
                        }
                        return keys.getLong(1);
                    }
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to submit residency change request for student " + studentId, ex);
        }

        return loadSingleRequest(jdbc, requestId);
    }

    /**
     * Approves a pending residency change request inside one {@link ActorContextConnection}
     * transaction, updating the student's household address (with optional sibling propagation and
     * optional transportation routing-review flagging).
     *
     * @return number of students whose household residency was updated ({@code 1 + siblings})
     */
    public int approveRequest(
            DataSource ds,
            long actorUserId,
            long requestId,
            boolean applyToHouseholdSiblings,
            boolean notifyTransportation,
            String reviewNote) {
        Objects.requireNonNull(ds, "ds");
        requireReviewAccess(ds, actorUserId);
        if (requestId <= 0) {
            throw new IllegalArgumentException("requestId must be positive.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        PendingRequestInfo req = loadRequestForDecision(jdbc, requestId);
        if (!"pending".equalsIgnoreCase(req.status())) {
            throw new IllegalStateException("Residency change request " + requestId + " is already " + req.status() + ".");
        }
        if (!studentScopeService.canView(ds, actorUserId, req.studentId())) {
            throw new RegistrarDataOpsAccessDeniedException(
                    "Student " + req.studentId() + " is outside your residency review scope.");
        }

        ResidencyAddress proposed = parseAddressJson(req.proposedAddressJson());
        if (proposed == null || trimToNull(proposed.streetLine1()) == null) {
            throw new IllegalStateException("Proposed address JSON is missing required street address.");
        }
        String cleanReviewNote = truncate(trimToNull(reviewNote), MAX_NOTE_LENGTH);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean originalAutoCommit = conn.getAutoCommit();
                if (originalAutoCommit) {
                    conn.setAutoCommit(false);
                }
                try {
                    int updated = markRequestApproved(conn, actorUserId, requestId, cleanReviewNote);
                    if (updated != 1) {
                        throw new IllegalStateException(
                                "Residency change request " + requestId + " is no longer pending.");
                    }

                    List<Long> affectedStudentIds = applyApprovedHouseholdUpdate(
                            conn, req.studentId(), proposed, applyToHouseholdSiblings);

                    if (notifyTransportation) {
                        flagTransportationRoutingReview(conn, affectedStudentIds, proposed);
                    }

                    if (originalAutoCommit) {
                        conn.commit();
                    }
                    return affectedStudentIds.size();
                } catch (Throwable t) {
                    if (originalAutoCommit) {
                        try {
                            conn.rollback();
                        } catch (SQLException rollbackEx) {
                            t.addSuppressed(rollbackEx);
                        }
                    }
                    throw t;
                } finally {
                    if (originalAutoCommit) {
                        conn.setAutoCommit(true);
                    }
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to approve residency change request " + requestId, ex);
        }
    }

    /**
     * Denies a pending residency change request with reviewer attribution and review note.
     */
    public void denyRequest(DataSource ds, long actorUserId, long requestId, String reviewNote) {
        Objects.requireNonNull(ds, "ds");
        requireReviewAccess(ds, actorUserId);
        if (requestId <= 0) {
            throw new IllegalArgumentException("requestId must be positive.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        PendingRequestInfo req = loadRequestForDecision(jdbc, requestId);
        if (!"pending".equalsIgnoreCase(req.status())) {
            throw new IllegalStateException("Residency change request " + requestId + " is already " + req.status() + ".");
        }
        if (!studentScopeService.canView(ds, actorUserId, req.studentId())) {
            throw new RegistrarDataOpsAccessDeniedException(
                    "Student " + req.studentId() + " is outside your residency review scope.");
        }

        String cleanReviewNote = truncate(trimToNull(reviewNote), MAX_NOTE_LENGTH);
        try {
            int updated = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.residency_change_requests
                        SET status = N'denied',
                            reviewed_by_user_id = ?,
                            reviewed_at = SYSUTCDATETIME(),
                            review_note = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                          AND status COLLATE DATABASE_DEFAULT = N'pending'
                        """)) {
                    ps.setLong(1, actorUserId);
                    setNullableString(ps, 2, cleanReviewNote);
                    ps.setLong(3, requestId);
                    return ps.executeUpdate();
                }
            });
            if (updated != 1) {
                throw new IllegalStateException("Residency change request " + requestId + " is no longer pending.");
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to deny residency change request " + requestId, ex);
        }
    }

    // ---- Transactional Approval Helpers ------------------------------------------------------------------

    private int markRequestApproved(
            Connection conn, long actorUserId, long requestId, String reviewNote) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE dbo.residency_change_requests
                SET status = N'approved',
                    reviewed_by_user_id = ?,
                    reviewed_at = SYSUTCDATETIME(),
                    review_note = COALESCE(?, review_note),
                    updated_at = SYSUTCDATETIME()
                WHERE id = ?
                  AND status COLLATE DATABASE_DEFAULT = N'pending'
                """)) {
            ps.setLong(1, actorUserId);
            setNullableString(ps, 2, reviewNote);
            ps.setLong(3, requestId);
            return ps.executeUpdate();
        }
    }

    private List<Long> applyApprovedHouseholdUpdate(
            Connection conn,
            long studentId,
            ResidencyAddress proposed,
            boolean applyToHouseholdSiblings) throws SQLException {
        Long existingHouseholdId = findPrimaryHouseholdId(conn, studentId);
        List<Long> affected = new ArrayList<>();
        affected.add(studentId);

        if (existingHouseholdId == null) {
            long newHouseholdId = insertVerifiedHousehold(conn, proposed);
            insertStudentHouseholdMember(conn, newHouseholdId, studentId);
            return affected;
        }

        List<Long> siblingIds = findActiveHouseholdSiblings(conn, existingHouseholdId, studentId);
        if (applyToHouseholdSiblings || siblingIds.isEmpty()) {
            updateVerifiedHousehold(conn, existingHouseholdId, proposed);
            if (applyToHouseholdSiblings) {
                affected.addAll(siblingIds);
            }
            return affected;
        }

        // Student shares a household with siblings, and reviewer chose NOT to propagate to siblings:
        // create a dedicated verified household and move only this student into it.
        long newHouseholdId = insertVerifiedHousehold(conn, proposed);
        try (PreparedStatement moveMember = conn.prepareStatement("""
                UPDATE dbo.household_members
                SET household_id = ?
                WHERE household_id = ?
                  AND student_id = ?
                """)) {
            moveMember.setLong(1, newHouseholdId);
            moveMember.setLong(2, existingHouseholdId);
            moveMember.setLong(3, studentId);
            moveMember.executeUpdate();
        }
        return affected;
    }

    private Long findPrimaryHouseholdId(Connection conn, long studentId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) household_id
                FROM dbo.household_members
                WHERE student_id = ?
                ORDER BY household_id ASC
                """)) {
            ps.setLong(1, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private List<Long> findActiveHouseholdSiblings(
            Connection conn, long householdId, long studentId) throws SQLException {
        List<Long> siblings = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT DISTINCT hm.student_id
                FROM dbo.household_members AS hm
                JOIN dbo.students AS s ON s.id = hm.student_id
                WHERE hm.household_id = ?
                  AND hm.student_id IS NOT NULL
                  AND hm.student_id <> ?
                  AND s.status COLLATE DATABASE_DEFAULT <> N'merged'
                ORDER BY hm.student_id
                """)) {
            ps.setLong(1, householdId);
            ps.setLong(2, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    siblings.add(rs.getLong(1));
                }
            }
        }
        return siblings;
    }

    private long insertVerifiedHousehold(Connection conn, ResidencyAddress address) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.households
                    (street_line_1, street_line_2, city, state_code, postal_code, residency_verified_on, updated_at)
                VALUES (?, ?, ?, ?, ?, CAST(SYSUTCDATETIME() AS DATE), SYSUTCDATETIME())
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, address.streetLine1());
            setNullableString(ps, 2, address.streetLine2());
            ps.setString(3, address.city());
            ps.setString(4, address.stateCode());
            ps.setString(5, address.postalCode());
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new SQLException("Failed to read generated id from dbo.households");
                }
                return keys.getLong(1);
            }
        }
    }

    private void updateVerifiedHousehold(
            Connection conn, long householdId, ResidencyAddress address) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE dbo.households
                SET street_line_1 = ?,
                    street_line_2 = ?,
                    city = ?,
                    state_code = ?,
                    postal_code = ?,
                    residency_verified_on = CAST(SYSUTCDATETIME() AS DATE),
                    updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """)) {
            ps.setString(1, address.streetLine1());
            setNullableString(ps, 2, address.streetLine2());
            ps.setString(3, address.city());
            ps.setString(4, address.stateCode());
            ps.setString(5, address.postalCode());
            ps.setLong(6, householdId);
            ps.executeUpdate();
        }
    }

    private void insertStudentHouseholdMember(Connection conn, long householdId, long studentId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.household_members (household_id, student_id, guardian_id)
                VALUES (?, ?, NULL)
                """)) {
            ps.setLong(1, householdId);
            ps.setLong(2, studentId);
            ps.executeUpdate();
        }
    }

    private void flagTransportationRoutingReview(
            Connection conn, List<Long> affectedStudentIds, ResidencyAddress newAddress) throws SQLException {
        boolean tableExists;
        try (PreparedStatement check = conn.prepareStatement(
                "SELECT CASE WHEN OBJECT_ID(N'dbo.student_transport_profiles', N'U') IS NOT NULL THEN 1 ELSE 0 END");
                ResultSet rs = check.executeQuery()) {
            tableExists = rs.next() && rs.getInt(1) == 1;
        }
        if (!tableExists || affectedStudentIds.isEmpty()) {
            return;
        }

        String reviewTag = "[Residency change approved " + LocalDate.now(ZoneOffset.UTC)
                + " -> " + newAddress.streetLine1() + ", " + newAddress.city()
                + " - routing review requested]";

        for (Long sid : affectedStudentIds) {
            try (PreparedStatement update = conn.prepareStatement("""
                    UPDATE dbo.student_transport_profiles
                    SET eligibility_status = CASE
                            WHEN manual_lock = 0 THEN N'pending_review'
                            ELSE eligibility_status
                        END,
                        notes = LEFT(
                            CASE
                                WHEN notes IS NULL OR LTRIM(RTRIM(notes)) = N'' THEN ?
                                ELSE notes + N' ' + ?
                            END,
                            ?
                        ),
                        updated_at = SYSUTCDATETIME()
                    WHERE student_id = ?
                    """)) {
                update.setString(1, reviewTag);
                update.setString(2, reviewTag);
                update.setInt(3, MAX_TRANSPORT_NOTE_LENGTH);
                update.setLong(4, sid);
                update.executeUpdate();
            }
        }
    }

    // ---- Queries & Helpers -------------------------------------------------------------------------------

    private static final String BASE_REQUEST_SELECT = """
            SELECT
                r.id,
                r.student_id,
                s.first_name AS student_first,
                s.last_name AS student_last,
                s.sis_id AS local_id,
                r.school_id,
                COALESCE(sc.name, N'') AS school_name,
                COALESCE(su.display_name, N'') AS submitted_by_name,
                r.current_address_json,
                r.proposed_address_json,
                r.effective_date,
                r.status,
                r.review_note,
                ru.display_name AS reviewed_by_name,
                r.created_at,
                r.reviewed_at,
                (SELECT COUNT(DISTINCT hm2.student_id)
                 FROM dbo.household_members AS hm1
                 JOIN dbo.household_members AS hm2
                   ON hm2.household_id = hm1.household_id
                  AND hm2.student_id IS NOT NULL
                  AND hm2.student_id <> r.student_id
                 JOIN dbo.students AS sib ON sib.id = hm2.student_id
                 WHERE hm1.student_id = r.student_id
                   AND sib.status COLLATE DATABASE_DEFAULT <> N'merged') AS household_sibling_count
            FROM dbo.residency_change_requests AS r
            JOIN dbo.students AS s ON s.id = r.student_id
            LEFT JOIN dbo.schools AS sc ON sc.id = r.school_id
            LEFT JOIN dbo.users AS su ON su.id = r.submitted_by_user_id
            LEFT JOIN dbo.users AS ru ON ru.id = r.reviewed_by_user_id
            """;

    private record StudentSchoolInfo(long id, long schoolId, String status) {}

    private record PendingRequestInfo(long id, long studentId, String status, String proposedAddressJson) {}

    private boolean canSubmitForStudent(DataSource ds, long actorUserId, long studentId) {
        if (canReview(ds, actorUserId) || studentScopeService.canView(ds, actorUserId, studentId)) {
            return true;
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Integer guardianMatch = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.guardians AS g
                        JOIN dbo.student_guardians AS sg ON sg.guardian_id = g.id
                        JOIN dbo.users AS u ON u.id = g.user_id
                        WHERE g.user_id = ?
                          AND sg.student_id = ?
                          AND sg.ended_at IS NULL
                          AND u.status COLLATE DATABASE_DEFAULT = N'active'
                        """)
                .params(actorUserId, studentId)
                .query(Integer.class)
                .single();
        if (guardianMatch != null && guardianMatch > 0) {
            return true;
        }

        Integer portalMatch = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.student_portal_accounts AS spa
                        JOIN dbo.users AS u ON u.id = spa.user_id
                        WHERE spa.user_id = ?
                          AND spa.student_id = ?
                          AND spa.enabled = 1
                          AND u.status COLLATE DATABASE_DEFAULT = N'active'
                        """)
                .params(actorUserId, studentId)
                .query(Integer.class)
                .single();
        return portalMatch != null && portalMatch > 0;
    }

    private ResidencyAddress loadCurrentHouseholdAddress(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT TOP (1) h.street_line_1, h.street_line_2, h.city, h.state_code, h.postal_code
                        FROM dbo.household_members AS hm
                        JOIN dbo.households AS h ON h.id = hm.household_id
                        WHERE hm.student_id = ?
                        ORDER BY h.id ASC
                        """)
                .param(studentId)
                .query((rs, rowNum) -> new ResidencyAddress(
                        trimToEmpty(rs.getString("street_line_1")),
                        trimToNull(rs.getString("street_line_2")),
                        trimToEmpty(rs.getString("city")),
                        trimToEmpty(rs.getString("state_code")),
                        trimToEmpty(rs.getString("postal_code"))))
                .optional()
                .orElse(null);
    }

    private ResidencyChangeRequestRow loadSingleRequest(JdbcClient jdbc, long requestId) {
        return jdbc.sql(BASE_REQUEST_SELECT + " WHERE r.id = ?")
                .param(requestId)
                .query((rs, rowNum) -> mapRequestRow(rs))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Residency change request not found: " + requestId));
    }

    private PendingRequestInfo loadRequestForDecision(JdbcClient jdbc, long requestId) {
        return jdbc.sql("""
                        SELECT id, student_id, status, proposed_address_json
                        FROM dbo.residency_change_requests
                        WHERE id = ?
                        """)
                .param(requestId)
                .query((rs, rowNum) -> new PendingRequestInfo(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        trimToEmpty(rs.getString("status")),
                        rs.getString("proposed_address_json")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Residency change request not found: " + requestId));
    }

    private static ResidencyChangeRequestRow mapRequestRow(ResultSet rs) throws SQLException {
        return new ResidencyChangeRequestRow(
                rs.getLong("id"),
                rs.getLong("student_id"),
                formatFullName(rs.getString("student_first"), rs.getString("student_last")),
                trimToEmpty(rs.getString("local_id")),
                rs.getLong("school_id"),
                trimToEmpty(rs.getString("school_name")),
                trimToEmpty(rs.getString("submitted_by_name")),
                parseAddressJson(rs.getString("current_address_json")),
                parseAddressJson(rs.getString("proposed_address_json")),
                rs.getObject("effective_date", LocalDate.class),
                trimToEmpty(rs.getString("status")),
                trimToNull(rs.getString("review_note")),
                trimToNull(rs.getString("reviewed_by_name")),
                readUtcInstant(rs, "created_at"),
                readNullableUtcInstant(rs, "reviewed_at"),
                rs.getInt("household_sibling_count"));
    }

    private static ResidencyAddress validateAndNormalizeAddress(SubmitResidencyRequestCommand cmd) {
        String street1 = trimToNull(cmd.streetLine1());
        String street2 = trimToNull(cmd.streetLine2());
        String city = trimToNull(cmd.city());
        String state = trimToNull(cmd.stateCode());
        String postal = trimToNull(cmd.postalCode());

        if (street1 == null || street1.length() > MAX_STREET_LENGTH) {
            throw new IllegalArgumentException("Street address line 1 is required (max " + MAX_STREET_LENGTH + " characters).");
        }
        if (street2 != null && street2.length() > MAX_STREET_LENGTH) {
            throw new IllegalArgumentException("Street address line 2 must be at most " + MAX_STREET_LENGTH + " characters.");
        }
        if (city == null || city.length() > MAX_CITY_LENGTH) {
            throw new IllegalArgumentException("City is required (max " + MAX_CITY_LENGTH + " characters).");
        }
        if (state == null) {
            throw new IllegalArgumentException("2-letter state code is required.");
        }
        state = state.toUpperCase(Locale.ROOT);
        if (!state.matches("[A-Z]{2}")) {
            throw new IllegalArgumentException("State code must be a 2-letter postal abbreviation.");
        }
        if (postal == null || postal.length() > MAX_POSTAL_LENGTH) {
            throw new IllegalArgumentException("Postal code is required (max " + MAX_POSTAL_LENGTH + " characters).");
        }
        return new ResidencyAddress(street1, street2, city, state, postal);
    }

    private static String toAddressJson(ResidencyAddress address) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("streetLine1", address.streetLine1());
        map.put("streetLine2", address.streetLine2());
        map.put("city", address.city());
        map.put("stateCode", address.stateCode());
        map.put("postalCode", address.postalCode());
        return JSON.writeValueAsString(map);
    }

    private static ResidencyAddress parseAddressJson(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return null;
        }
        try {
            Map<String, Object> map = JSON.readValue(rawJson, MAP_TYPE);
            if (map == null || map.isEmpty()) {
                return null;
            }
            return new ResidencyAddress(
                    readMapText(map, "streetLine1", "street_line_1"),
                    trimToNull(readMapText(map, "streetLine2", "street_line_2")),
                    readMapText(map, "city", "city"),
                    readMapText(map, "stateCode", "state_code"),
                    readMapText(map, "postalCode", "postal_code"));
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static String readMapText(Map<String, Object> map, String primaryKey, String fallbackKey) {
        Object val = map.get(primaryKey);
        if (val == null) {
            val = map.get(fallbackKey);
        }
        return val == null ? "" : val.toString().trim();
    }

    private void requireReviewAccess(DataSource ds, long actorUserId) {
        if (!canReview(ds, actorUserId)) {
            throw new RegistrarDataOpsAccessDeniedException(
                    "Residency review requires registrar.residency_review or district.settings.");
        }
    }

    private static String normalizeStatusFilter(String statusFilter) {
        String clean = trimToNull(statusFilter);
        if (clean == null || "all".equalsIgnoreCase(clean)) {
            return null;
        }
        String lower = clean.toLowerCase(Locale.ROOT);
        if (!VALID_STATUS_FILTERS.contains(lower)) {
            throw new IllegalArgumentException("Unsupported status filter: " + statusFilter);
        }
        return lower;
    }

    private static String formatFullName(String firstName, String lastName) {
        String first = trimToEmpty(firstName);
        String last = trimToEmpty(lastName);
        if (first.isEmpty()) {
            return last;
        }
        if (last.isEmpty()) {
            return first;
        }
        return last + ", " + first;
    }

    private static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private static Instant readUtcInstant(ResultSet rs, String column) throws SQLException {
        Instant instant = readNullableUtcInstant(rs, column);
        return instant != null ? instant : Instant.EPOCH;
    }

    private static Instant readNullableUtcInstant(ResultSet rs, String column) throws SQLException {
        LocalDateTime ldt = rs.getObject(column, LocalDateTime.class);
        if (ldt != null) {
            return ldt.toInstant(ZoneOffset.UTC);
        }
        Timestamp ts = rs.getTimestamp(column);
        return ts != null ? ts.toInstant() : null;
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String truncate(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        return value.substring(0, maxLen);
    }
}
