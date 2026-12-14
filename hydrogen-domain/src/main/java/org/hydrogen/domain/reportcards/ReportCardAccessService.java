package org.hydrogen.domain.reportcards;

import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.reportcards.ReportCardModels.DeskAccess;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Authorization for the K-12 report card desk. Report cards are core academic functionality, so nothing here
 * depends on the {@code standards_grading} module. Desk reach comes from the {@code report_cards.*} permissions on
 * active role assignments (district-wide when the assignment has no school); teachers may also open published
 * snapshots of students in their active sections.
 */
public class ReportCardAccessService {

    public DeskAccess deskAccess(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (userId <= 0) {
            return DeskAccess.denied();
        }
        record Row(Long schoolId, String perm) {}
        var rows = JdbcClient.create(ds)
                .sql("""
                        SELECT ura.school_id, rp.permission_key
                        FROM dbo.user_role_assignments ura
                        JOIN dbo.users u ON u.id = ura.user_id AND u.status = N'active'
                        JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id
                        WHERE ura.user_id = ? AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key LIKE N'report_cards.%'
                        """)
                .param(userId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    return new Row(rs.wasNull() ? null : s, rs.getString("permission_key"));
                })
                .list();
        boolean desk = false;
        boolean publish = false;
        boolean bulk = false;
        boolean configure = false;
        boolean districtWide = false;
        Set<Long> schools = new LinkedHashSet<>();
        for (Row r : rows) {
            switch (r.perm()) {
                case "report_cards.desk" -> desk = true;
                case "report_cards.publish" -> publish = true;
                case "report_cards.bulk_print" -> bulk = true;
                case "report_cards.configure" -> configure = true;
                default -> { }
            }
            if (r.schoolId() == null) {
                districtWide = true;
            } else {
                schools.add(r.schoolId());
            }
        }
        if (!(desk || publish || bulk || configure)) {
            return DeskAccess.denied();
        }
        return new DeskAccess(desk, publish, bulk, configure, districtWide, Set.copyOf(schools));
    }

    /** Desk reach to the owning (primary enrollment) school, or an active teacher of the student. */
    public boolean canViewSnapshot(DataSource ds, long userId, long studentId, long schoolId) {
        DeskAccess desk = deskAccess(ds, userId);
        if (desk.canDesk() && desk.allowsSchool(schoolId)) {
            return true;
        }
        Integer n = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.student_schedules ss
                        WHERE ss.student_id = ? AND ss.status = N'active'
                          AND EXISTS (
                              SELECT 1
                              FROM dbo.section_teachers st
                              JOIN dbo.users u ON u.id = st.user_id AND u.status = N'active'
                              WHERE st.section_id = ss.section_id AND st.user_id = ? AND st.active = 1
                                AND (st.ends_on IS NULL OR st.ends_on >= CAST(SYSUTCDATETIME() AS DATE))
                          )
                        """)
                .params(studentId, userId)
                .query(Integer.class)
                .single();
        return n != null && n > 0;
    }

    public boolean standardsModuleEnabled(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'standards_grading'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }
}
