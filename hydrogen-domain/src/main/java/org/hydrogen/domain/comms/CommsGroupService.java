package org.hydrogen.domain.comms;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.comms.CommsModels.CommsGroupDetail;
import org.hydrogen.domain.comms.CommsModels.CommsGroupMemberView;
import org.hydrogen.domain.comms.CommsModels.CommsGroupView;
import org.hydrogen.domain.comms.CommsModels.CreateGroupCommand;
import org.hydrogen.domain.outreach.OutreachAccessDeniedException;
import org.hydrogen.domain.outreach.OutreachAccessService;
import org.hydrogen.domain.outreach.OutreachAccessService.SchoolScope;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Manages custom communication groups ({@code dbo.comms_groups} and {@code dbo.comms_group_members})
 * such as athletics teams, band, robotics, bus routes, PTO, and staff teams so coaches and advisors
 * can message families inside the district hub instead of external apps.
 */
public class CommsGroupService {

    private final OutreachAccessService accessService;

    public CommsGroupService(OutreachAccessService accessService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
    }

    public List<CommsGroupView> listGroups(DataSource ds, long actorUserId, Long schoolIdFilter) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope scope = resolveCommsScope(ds, actorUserId);
        List<CommsGroupView> all = JdbcClient.create(ds).sql("""
                        SELECT g.id, g.school_id, s.name AS school_name, g.name, g.slug, g.group_type,
                               g.description, g.allow_family_replies, g.active, g.created_at,
                               (SELECT COUNT(*) FROM dbo.comms_group_members m WHERE m.group_id = g.id) AS member_count,
                               (SELECT COUNT(*) FROM dbo.comms_group_members m
                                 WHERE m.group_id = g.id AND m.role = N'moderator') AS moderator_count
                        FROM dbo.comms_groups g
                        LEFT JOIN dbo.schools s ON s.id = g.school_id
                        WHERE g.active = 1
                        ORDER BY g.name ASC
                        """)
                .query((rs, n) -> mapGroup(rs))
                .list();

        return all.stream()
                .filter(g -> scope.districtWide()
                        || g.schoolId() == null
                        || scope.allowsSchool(g.schoolId())
                        || isGroupModerator(ds, g.id(), actorUserId))
                .filter(g -> schoolIdFilter == null
                        || g.schoolId() == null
                        || Objects.equals(g.schoolId(), schoolIdFilter))
                .toList();
    }

    public Optional<CommsGroupDetail> getGroupDetail(DataSource ds, long actorUserId, long groupId) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope scope = resolveCommsScope(ds, actorUserId);
        Optional<CommsGroupView> groupOpt = JdbcClient.create(ds).sql("""
                        SELECT g.id, g.school_id, s.name AS school_name, g.name, g.slug, g.group_type,
                               g.description, g.allow_family_replies, g.active, g.created_at,
                               (SELECT COUNT(*) FROM dbo.comms_group_members m WHERE m.group_id = g.id) AS member_count,
                               (SELECT COUNT(*) FROM dbo.comms_group_members m
                                 WHERE m.group_id = g.id AND m.role = N'moderator') AS moderator_count
                        FROM dbo.comms_groups g
                        LEFT JOIN dbo.schools s ON s.id = g.school_id
                        WHERE g.id = ?
                        """)
                .param(groupId)
                .query((rs, n) -> mapGroup(rs))
                .optional();
        if (groupOpt.isEmpty()) {
            return Optional.empty();
        }
        CommsGroupView group = groupOpt.get();
        if (!scope.districtWide()
                && group.schoolId() != null
                && !scope.allowsSchool(group.schoolId())
                && !isGroupModerator(ds, groupId, actorUserId)) {
            throw new OutreachAccessDeniedException("Not authorized to view this communication group.");
        }

        List<CommsGroupMemberView> members = JdbcClient.create(ds).sql("""
                        SELECT m.id, m.group_id, m.member_kind, m.user_id, m.student_id, m.guardian_id,
                               m.role, m.created_at,
                               COALESCE(u.display_name COLLATE DATABASE_DEFAULT,
                                        CONCAT(st.first_name, N' ', st.last_name) COLLATE DATABASE_DEFAULT,
                                        CONCAT(gu.first_name, N' ', gu.last_name) COLLATE DATABASE_DEFAULT,
                                        N'Member') AS display_name,
                               COALESCE(u.email COLLATE DATABASE_DEFAULT,
                                        CASE WHEN st.grade_level IS NOT NULL THEN CONCAT(N'Grade ', st.grade_level) COLLATE DATABASE_DEFAULT END,
                                        gu.email COLLATE DATABASE_DEFAULT,
                                        gu.phone_mobile COLLATE DATABASE_DEFAULT,
                                        N'') AS secondary_label
                        FROM dbo.comms_group_members m
                        LEFT JOIN dbo.users u ON u.id = m.user_id
                        LEFT JOIN dbo.students st ON st.id = m.student_id
                        LEFT JOIN dbo.guardians gu ON gu.id = m.guardian_id
                        WHERE m.group_id = ?
                        ORDER BY CASE WHEN m.role = N'moderator' THEN 0 ELSE 1 END,
                                 m.member_kind ASC, display_name ASC
                        """)
                .param(groupId)
                .query((rs, n) -> new CommsGroupMemberView(
                        rs.getLong("id"),
                        rs.getLong("group_id"),
                        rs.getString("member_kind"),
                        getNullableLong(rs, "user_id"),
                        getNullableLong(rs, "student_id"),
                        getNullableLong(rs, "guardian_id"),
                        rs.getString("display_name"),
                        rs.getString("secondary_label"),
                        rs.getString("role"),
                        toInstant(rs.getTimestamp("created_at"))))
                .list();

        return Optional.of(new CommsGroupDetail(group, members));
    }

    public CommsGroupView createGroup(DataSource ds, long actorUserId, CreateGroupCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        requireGroupManagePermission(ds, actorUserId, cmd.schoolId());

        String name = cleanRequired(cmd.name(), "Group name", 120);
        String groupType = normalizeGroupType(cmd.groupType());
        String description = cleanOptional(cmd.description(), 500);
        String baseSlug = slugify(name);
        String slug = ensureUniqueSlug(ds, cmd.schoolId(), baseSlug);

        long id;
        try {
            id = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                long newId;
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.comms_groups (
                            school_id, name, slug, group_type, description,
                            allow_family_replies, active, created_by_user_id, created_at, updated_at
                        )
                        VALUES (?, ?, ?, ?, ?, ?, 1, ?, SYSUTCDATETIME(), SYSUTCDATETIME());
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    setNullableLong(ps, 1, cmd.schoolId());
                    ps.setString(2, name);
                    ps.setString(3, slug);
                    ps.setString(4, groupType);
                    if (description == null) {
                        ps.setNull(5, Types.NVARCHAR);
                    } else {
                        ps.setString(5, description);
                    }
                    ps.setBoolean(6, cmd.allowFamilyReplies());
                    ps.setLong(7, actorUserId);
                    newId = readInsertedId(ps);
                }
                // Automatically add creator as moderator so they can post immediately
                try (PreparedStatement modPs = conn.prepareStatement("""
                        INSERT INTO dbo.comms_group_members (
                            group_id, member_kind, user_id, role, added_by_user_id, created_at
                        )
                        VALUES (?, N'staff', ?, N'moderator', ?, SYSUTCDATETIME())
                        """)) {
                    modPs.setLong(1, newId);
                    modPs.setLong(2, actorUserId);
                    modPs.setLong(3, actorUserId);
                    modPs.executeUpdate();
                }
                return newId;
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to create communication group", ex);
        }

        return getGroupDetail(ds, actorUserId, id).orElseThrow().group();
    }

    public void addMember(
            DataSource ds,
            long actorUserId,
            long groupId,
            String memberKind,
            long targetId,
            String role) {
        Objects.requireNonNull(ds, "ds");
        CommsGroupView group = requireGroupManageable(ds, actorUserId, groupId);
        String kind = memberKind == null ? "" : memberKind.trim().toLowerCase(Locale.ROOT);
        if (!"staff".equals(kind) && !"student".equals(kind) && !"guardian".equals(kind)) {
            throw new IllegalArgumentException("Unsupported member kind: " + memberKind);
        }
        String normalizedRole = "staff".equals(kind) && "moderator".equalsIgnoreCase(role)
                ? "moderator"
                : "member";

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                String existsSql = switch (kind) {
                    case "staff" -> "SELECT 1 FROM dbo.comms_group_members WHERE group_id = ? AND user_id = ?";
                    case "student" -> "SELECT 1 FROM dbo.comms_group_members WHERE group_id = ? AND student_id = ?";
                    default -> "SELECT 1 FROM dbo.comms_group_members WHERE group_id = ? AND guardian_id = ?";
                };
                try (PreparedStatement check = conn.prepareStatement(existsSql)) {
                    check.setLong(1, group.id());
                    check.setLong(2, targetId);
                    try (ResultSet rs = check.executeQuery()) {
                        if (rs.next()) {
                            if ("staff".equals(kind)) {
                                try (PreparedStatement upd = conn.prepareStatement("""
                                        UPDATE dbo.comms_group_members
                                           SET role = ?
                                         WHERE group_id = ? AND user_id = ?
                                        """)) {
                                    upd.setString(1, normalizedRole);
                                    upd.setLong(2, group.id());
                                    upd.setLong(3, targetId);
                                    upd.executeUpdate();
                                }
                            }
                            return;
                        }
                    }
                }
                try (PreparedStatement ins = conn.prepareStatement("""
                        INSERT INTO dbo.comms_group_members (
                            group_id, member_kind, user_id, student_id, guardian_id, role, added_by_user_id, created_at
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, SYSUTCDATETIME())
                        """)) {
                    ins.setLong(1, group.id());
                    ins.setString(2, kind);
                    setNullableLong(ins, 3, "staff".equals(kind) ? targetId : null);
                    setNullableLong(ins, 4, "student".equals(kind) ? targetId : null);
                    setNullableLong(ins, 5, "guardian".equals(kind) ? targetId : null);
                    ins.setString(6, normalizedRole);
                    ins.setLong(7, actorUserId);
                    ins.executeUpdate();
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to add member to communication group", ex);
        }
    }

    /** Bulk-adds all active students in a school/grade into a group (e.g., Grade 11, Band, Bus). */
    public int addStudentsByGrade(
            DataSource ds, long actorUserId, long groupId, Long schoolId, String gradeLevel) {
        Objects.requireNonNull(ds, "ds");
        CommsGroupView group = requireGroupManageable(ds, actorUserId, groupId);
        String grade = cleanRequired(gradeLevel, "Grade level", 16);
        Long targetSchool = group.schoolId() != null ? group.schoolId() : schoolId;
        if (group.schoolId() != null && schoolId != null && !Objects.equals(group.schoolId(), schoolId)) {
            throw new OutreachAccessDeniedException("Cannot add students from a different school into a school-scoped group.");
        }
        requireGroupManagePermission(ds, actorUserId, targetSchool);
        List<Long> studentIds = targetSchool != null
                ? JdbcClient.create(ds).sql("""
                                SELECT s.id
                                FROM dbo.students s
                                WHERE s.status = N'active'
                                  AND s.school_id = ?
                                  AND s.grade_level COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                                """)
                        .params(targetSchool, grade)
                        .query(Long.class)
                        .list()
                : JdbcClient.create(ds).sql("""
                                SELECT s.id
                                FROM dbo.students s
                                WHERE s.status = N'active'
                                  AND s.grade_level COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                                """)
                        .param(grade)
                        .query(Long.class)
                        .list();

        int added = 0;
        for (Long studentId : studentIds) {
            addMember(ds, actorUserId, groupId, "student", studentId, "member");
            added++;
        }
        return added;
    }

    public void removeMember(DataSource ds, long actorUserId, long groupId, long membershipId) {
        Objects.requireNonNull(ds, "ds");
        requireGroupManageable(ds, actorUserId, groupId);
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM dbo.comms_group_members WHERE id = ? AND group_id = ?")) {
                    ps.setLong(1, membershipId);
                    ps.setLong(2, groupId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to remove group member", ex);
        }
    }

    public void archiveGroup(DataSource ds, long actorUserId, long groupId) {
        Objects.requireNonNull(ds, "ds");
        requireGroupManageable(ds, actorUserId, groupId);
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE dbo.comms_groups SET active = 0, updated_at = SYSUTCDATETIME() WHERE id = ?")) {
                    ps.setLong(1, groupId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to archive communication group", ex);
        }
    }

    public boolean isGroupModerator(DataSource ds, long groupId, long userId) {
        Integer found = JdbcClient.create(ds).sql("""
                        SELECT TOP (1) 1
                        FROM dbo.comms_group_members
                        WHERE group_id = ? AND user_id = ? AND role = N'moderator'
                        """)
                .params(groupId, userId)
                .query(Integer.class)
                .optional()
                .orElse(null);
        return found != null;
    }

    public boolean canPostToGroup(DataSource ds, long actorUserId, long groupId) {
        if (isGroupModerator(ds, groupId, actorUserId)) {
            return true;
        }
        Long schoolId = JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.comms_groups WHERE id = ? AND active = 1")
                .param(groupId)
                .query((rs, n) -> getNullableLong(rs, "school_id"))
                .optional()
                .orElse(null);
        SchoolScope scope = resolveCommsScope(ds, actorUserId);
        return scope.districtWide() || (schoolId != null && scope.allowsSchool(schoolId));
    }

    // ---- Internal helpers ------------------------------------------------------------------------------

    private SchoolScope resolveCommsScope(DataSource ds, long actorUserId) {
        try {
            return accessService.requireUseScope(ds, actorUserId);
        } catch (OutreachAccessDeniedException ignored) {
            // Allow teachers/advisors who hold comms.post or comms.groups_manage without full outreach.use
            List<Long> scopedSchools = JdbcClient.create(ds).sql("""
                            SELECT DISTINCT ura.school_id
                            FROM dbo.user_role_assignments ura
                            JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id
                            WHERE ura.user_id = ?
                              AND ura.active = 1
                              AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                              AND rp.permission_key IN (N'comms.post', N'comms.hub_manage', N'comms.groups_manage')
                            """)
                    .param(actorUserId)
                    .query((rs, n) -> getNullableLong(rs, "school_id"))
                    .list();
            if (scopedSchools.isEmpty()) {
                throw new OutreachAccessDeniedException("Missing communications hub permission.");
            }
            if (scopedSchools.stream().anyMatch(Objects::isNull)) {
                return new SchoolScope(true, java.util.Set.of());
            }
            return new SchoolScope(false, java.util.Set.copyOf(scopedSchools));
        }
    }

    private void requireGroupManagePermission(DataSource ds, long actorUserId, Long schoolId) {
        List<Long> allowedSchools = JdbcClient.create(ds).sql("""
                        SELECT DISTINCT ura.school_id
                        FROM dbo.user_role_assignments ura
                        JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key IN (N'comms.groups_manage', N'comms.hub_manage', N'outreach.manage')
                        """)
                .param(actorUserId)
                .query((rs, n) -> getNullableLong(rs, "school_id"))
                .list();
        if (allowedSchools.isEmpty()) {
            throw new OutreachAccessDeniedException("Missing permission: comms.groups_manage");
        }
        boolean districtWide = allowedSchools.stream().anyMatch(Objects::isNull);
        if (!districtWide && (schoolId == null || !allowedSchools.contains(schoolId))) {
            throw new OutreachAccessDeniedException("Not authorized to manage groups for this school.");
        }
    }

    private CommsGroupView requireGroupManageable(DataSource ds, long actorUserId, long groupId) {
        CommsGroupView group = JdbcClient.create(ds).sql("""
                        SELECT g.id, g.school_id, s.name AS school_name, g.name, g.slug, g.group_type,
                               g.description, g.allow_family_replies, g.active, g.created_at,
                               0 AS member_count, 0 AS moderator_count
                        FROM dbo.comms_groups g
                        LEFT JOIN dbo.schools s ON s.id = g.school_id
                        WHERE g.id = ?
                        """)
                .param(groupId)
                .query((rs, n) -> mapGroup(rs))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Communication group not found: " + groupId));
        if (!isGroupModerator(ds, groupId, actorUserId)) {
            requireGroupManagePermission(ds, actorUserId, group.schoolId());
        }
        return group;
    }

    private static String ensureUniqueSlug(DataSource ds, Long schoolId, String baseSlug) {
        String candidate = baseSlug;
        for (int i = 2; i <= 50; i++) {
            Integer exists = schoolId != null
                    ? JdbcClient.create(ds)
                            .sql("SELECT TOP (1) 1 FROM dbo.comms_groups WHERE school_id = ? AND slug = ?")
                            .params(schoolId, candidate)
                            .query(Integer.class)
                            .optional()
                            .orElse(null)
                    : JdbcClient.create(ds)
                            .sql("SELECT TOP (1) 1 FROM dbo.comms_groups WHERE school_id IS NULL AND slug = ?")
                            .param(candidate)
                            .query(Integer.class)
                            .optional()
                            .orElse(null);
            if (exists == null) {
                return candidate;
            }
            candidate = (baseSlug.length() > 72 ? baseSlug.substring(0, 72) : baseSlug) + "-" + i;
        }
        return baseSlug + "-" + System.currentTimeMillis() % 10000;
    }

    private static CommsGroupView mapGroup(ResultSet rs) throws SQLException {
        return new CommsGroupView(
                rs.getLong("id"),
                getNullableLong(rs, "school_id"),
                rs.getString("school_name"),
                rs.getString("name"),
                rs.getString("slug"),
                rs.getString("group_type"),
                rs.getString("description"),
                rs.getBoolean("allow_family_replies"),
                rs.getBoolean("active"),
                rs.getInt("member_count"),
                rs.getInt("moderator_count"),
                toInstant(rs.getTimestamp("created_at")));
    }

    private static String normalizeGroupType(String raw) {
        if (raw == null || raw.isBlank()) {
            return "custom";
        }
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        return CommsModels.VALID_GROUP_TYPES.contains(clean) ? clean : "custom";
    }

    private static String slugify(String name) {
        String s = name.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        if (s.isEmpty()) {
            return "group";
        }
        return s.length() > 75 ? s.substring(0, 75) : s;
    }

    private static String cleanRequired(String raw, String field, int maxLen) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(field + " is required.");
        }
        String t = raw.trim();
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }

    private static String cleanOptional(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String t = raw.trim();
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }

    private static Long getNullableLong(ResultSet rs, String col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long val) throws SQLException {
        if (val == null || val <= 0) {
            ps.setNull(idx, Types.BIGINT);
        } else {
            ps.setLong(idx, val);
        }
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private static long readInsertedId(PreparedStatement ps) throws SQLException {
        boolean hasResult = ps.execute();
        while (true) {
            if (hasResult) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs.next()) {
                        return rs.getLong(1);
                    }
                }
            } else if (ps.getUpdateCount() == -1) {
                throw new SQLException("No generated identity returned.");
            }
            hasResult = ps.getMoreResults();
        }
    }
}
