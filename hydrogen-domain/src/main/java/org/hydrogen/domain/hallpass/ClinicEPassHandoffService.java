package org.hydrogen.domain.hallpass;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.hallpass.HallPassModels.PendingClinicArrivalRow;
import org.hydrogen.domain.health.HealthAccessService;
import org.hydrogen.domain.health.HealthAccessService.DeskAccess;
import org.hydrogen.domain.health.HealthPhase2Models.CheckInRequest;
import org.hydrogen.domain.health.HealthPhase2Service;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Tier-3-isolated Clinic E-Pass Handoff service ({@code V085}).
 *
 * <p>Restricted exclusively to clinic operations staff holding {@code health.clinic_log} with reach to the
 * target school. Bridges classroom Clinic E-Passes to {@link HealthPhase2Service#checkInVisit} without
 * exposing any clinical fields ({@code chief_complaint_code}, vitals, {@code assessment_summary},
 * {@code action_taken}, MAR, or Tier-3 {@code health_clinical_notes}) back to teacher, kiosk, or student
 * hall pass surfaces.
 */
public class ClinicEPassHandoffService {

    private static final String PERM_CLINIC_LOG = "health.clinic_log";
    private static final String NEUTRAL_EPASS_ARRIVAL_CODE = "epass_arrival";

    private final HallPassAccessService hallPassAccessService;
    private final HealthAccessService healthAccessService;
    private final HealthPhase2Service healthPhase2Service;

    public ClinicEPassHandoffService(
            HallPassAccessService hallPassAccessService,
            HealthAccessService healthAccessService,
            HealthPhase2Service healthPhase2Service) {
        this.hallPassAccessService = Objects.requireNonNull(hallPassAccessService, "hallPassAccessService");
        this.healthAccessService = Objects.requireNonNull(healthAccessService, "healthAccessService");
        this.healthPhase2Service = Objects.requireNonNull(healthPhase2Service, "healthPhase2Service");
    }

    public List<PendingClinicArrivalRow> listExpectedClinicArrivals(
            DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        requireClinicLogForSchool(ds, actorUserId, schoolId);
        if (!hallPassAccessService.isModuleEnabled(ds)) {
            return List.of();
        }
        return JdbcClient.create(ds)
                .sql(CLINIC_ARRIVAL_SELECT + """
                        WHERE hp.school_id = ?
                          AND hp.status IN (N'active', N'overdue')
                          AND hp.clinic_arrival_status IN (N'pending_clinic', N'arrived_clinic')
                        ORDER BY CASE WHEN hp.clinic_arrival_status = N'pending_clinic' THEN 0 ELSE 1 END,
                                 hp.issued_at ASC, hp.id ASC
                        """)
                .param(schoolId)
                .query(ClinicEPassHandoffService::mapPendingClinicArrival)
                .list();
    }

    public PendingClinicArrivalRow receiveInClinic(DataSource ds, long actorUserId, long passId) {
        Objects.requireNonNull(ds, "ds");
        if (passId <= 0) {
            throw new IllegalArgumentException("passId must be positive.");
        }
        if (!hallPassAccessService.isModuleEnabled(ds)) {
            throw new SecurityException("Hall Pass module is not enabled.");
        }

        ClinicPassMeta meta = loadClinicPassMeta(ds, passId);
        requireClinicLogForSchool(ds, actorUserId, meta.schoolId());

        if (!"active".equals(meta.status()) && !"overdue".equals(meta.status())) {
            throw new IllegalArgumentException("Hall pass is already closed.");
        }
        if ("none".equals(meta.clinicArrivalStatus())) {
            throw new IllegalArgumentException("This hall pass is not a Clinic E-Pass.");
        }
        if (!"pending_clinic".equals(meta.clinicArrivalStatus())) {
            throw new IllegalArgumentException("Student has already been received in the clinic for this pass.");
        }

        long visitId = healthPhase2Service.checkInVisit(
                ds,
                actorUserId,
                new CheckInRequest(meta.studentId(), NEUTRAL_EPASS_ARRIVAL_CODE, null, null, null, null));

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                boolean prevAuto = conn.getAutoCommit();
                if (prevAuto) {
                    conn.setAutoCommit(false);
                }
                boolean committed = false;
                try {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.hall_passes
                               SET clinic_visit_id = ?,
                                   clinic_arrival_status = N'arrived_clinic',
                                   updated_at = SYSUTCDATETIME()
                             WHERE id = ?
                               AND status IN (N'active', N'overdue')
                               AND clinic_arrival_status = N'pending_clinic'
                            """)) {
                        ps.setLong(1, visitId);
                        ps.setLong(2, passId);
                        if (ps.executeUpdate() != 1) {
                            throw new IllegalArgumentException("Clinic E-Pass was already received or closed.");
                        }
                    }
                    if (prevAuto) {
                        conn.commit();
                    }
                    committed = true;
                } finally {
                    if (prevAuto) {
                        if (!committed) {
                            try {
                                conn.rollback();
                            } catch (SQLException ignored) {
                                // Primary error takes precedence.
                            }
                        }
                        try {
                            conn.setAutoCommit(true);
                        } catch (SQLException ignored) {
                            // Handled on release.
                        }
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to link clinic visit to Clinic E-Pass", e);
        }

        return loadPendingClinicArrival(ds, passId);
    }

    public PendingClinicArrivalRow returnFromClinic(DataSource ds, long actorUserId, long passId) {
        Objects.requireNonNull(ds, "ds");
        if (passId <= 0) {
            throw new IllegalArgumentException("passId must be positive.");
        }
        if (!hallPassAccessService.isModuleEnabled(ds)) {
            throw new SecurityException("Hall Pass module is not enabled.");
        }

        ClinicPassMeta meta = loadClinicPassMeta(ds, passId);
        requireClinicLogForSchool(ds, actorUserId, meta.schoolId());

        if (!"active".equals(meta.status()) && !"overdue".equals(meta.status())) {
            throw new IllegalArgumentException("Hall pass is already closed.");
        }
        if ("none".equals(meta.clinicArrivalStatus())) {
            throw new IllegalArgumentException("This hall pass is not a Clinic E-Pass.");
        }

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                boolean prevAuto = conn.getAutoCommit();
                if (prevAuto) {
                    conn.setAutoCommit(false);
                }
                boolean committed = false;
                try {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.hall_passes
                               SET clinic_arrival_status = N'returned_from_clinic',
                                   status = N'completed',
                                   returned_at = SYSUTCDATETIME(),
                                   returned_by_user_id = ?,
                                   updated_at = SYSUTCDATETIME()
                             WHERE id = ?
                               AND status IN (N'active', N'overdue')
                               AND clinic_arrival_status IN (N'pending_clinic', N'arrived_clinic')
                            """)) {
                        ps.setLong(1, actorUserId);
                        ps.setLong(2, passId);
                        if (ps.executeUpdate() != 1) {
                            throw new IllegalArgumentException("Clinic E-Pass is already closed.");
                        }
                    }
                    if (prevAuto) {
                        conn.commit();
                    }
                    committed = true;
                } finally {
                    if (prevAuto) {
                        if (!committed) {
                            try {
                                conn.rollback();
                            } catch (SQLException ignored) {
                                // Primary error takes precedence.
                            }
                        }
                        try {
                            conn.setAutoCommit(true);
                        } catch (SQLException ignored) {
                            // Handled on release.
                        }
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to complete Clinic E-Pass return", e);
        }

        return loadPendingClinicArrival(ds, passId);
    }

    // ---- Internals -----------------------------------------------------------------------------------------

    private record ClinicPassMeta(long passId, long schoolId, long studentId, String status, String clinicArrivalStatus) {}

    private static final String CLINIC_ARRIVAL_SELECT = """
            SELECT hp.id AS pass_id, hp.school_id, hp.student_id,
                   st.last_name + N', ' + st.first_name AS student_name,
                   st.sis_id AS student_sis_id,
                   hp.origin_room, d.name AS destination_name,
                   hp.issued_at, hp.expected_return_at,
                   hp.clinic_arrival_status, hp.clinic_visit_id
            FROM dbo.hall_passes AS hp
            JOIN dbo.students AS st ON st.id = hp.student_id
            JOIN dbo.hall_pass_destinations AS d ON d.id = hp.destination_id
            """;

    private void requireClinicLogForSchool(DataSource ds, long actorUserId, long schoolId) {
        if (actorUserId <= 0 || schoolId <= 0) {
            throw new SecurityException("Not authorized to access the Clinic E-Pass queue.");
        }
        DeskAccess desk = healthAccessService.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canViewClinicOps() || !desk.allowsSchool(schoolId)) {
            throw new SecurityException("Not authorized to access the Clinic E-Pass queue for school " + schoolId);
        }
        Integer holdsClinicLog = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND (ura.school_id IS NULL OR ura.school_id = ?)
                          AND rp.permission_key = ?
                        """)
                .params(actorUserId, schoolId, PERM_CLINIC_LOG)
                .query(Integer.class)
                .single();
        if (holdsClinicLog == null || holdsClinicLog == 0) {
            throw new SecurityException("Permission " + PERM_CLINIC_LOG + " is required for school " + schoolId);
        }
    }

    private static ClinicPassMeta loadClinicPassMeta(DataSource ds, long passId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, school_id, student_id, status, clinic_arrival_status
                        FROM dbo.hall_passes
                        WHERE id = ?
                        """)
                .param(passId)
                .query((rs, n) -> new ClinicPassMeta(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getLong("student_id"),
                        rs.getString("status"),
                        rs.getString("clinic_arrival_status")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Hall pass not found."));
    }

    private static PendingClinicArrivalRow loadPendingClinicArrival(DataSource ds, long passId) {
        return JdbcClient.create(ds)
                .sql(CLINIC_ARRIVAL_SELECT + " WHERE hp.id = ?")
                .param(passId)
                .query(ClinicEPassHandoffService::mapPendingClinicArrival)
                .optional()
                .orElseThrow(() -> new IllegalStateException("Hall pass disappeared after clinic handoff update."));
    }

    private static PendingClinicArrivalRow mapPendingClinicArrival(ResultSet rs, int rowNum) throws SQLException {
        long visitIdVal = rs.getLong("clinic_visit_id");
        Long clinicVisitId = rs.wasNull() ? null : visitIdVal;
        return new PendingClinicArrivalRow(
                rs.getLong("pass_id"),
                rs.getLong("school_id"),
                rs.getLong("student_id"),
                rs.getString("student_name"),
                rs.getString("student_sis_id"),
                rs.getString("origin_room"),
                rs.getString("destination_name"),
                toUtcInstant(rs.getTimestamp("issued_at")),
                toUtcInstant(rs.getTimestamp("expected_return_at")),
                rs.getString("clinic_arrival_status"),
                clinicVisitId);
    }

    private static Instant toUtcInstant(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }
}
