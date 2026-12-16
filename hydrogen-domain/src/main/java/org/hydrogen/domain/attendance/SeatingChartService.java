package org.hydrogen.domain.attendance;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.domain.attendance.AttendanceQueryService.RosterStudentRow;
import org.hydrogen.domain.attendance.AttendanceQueryService.SectionAttendanceSheet;
import org.hydrogen.domain.attendance.AttendanceQueryService.SectionHeader;
import org.hydrogen.domain.attendance.SeatingChartModels.SeatCellView;
import org.hydrogen.domain.attendance.SeatingChartModels.SeatingChartAccessDeniedException;
import org.hydrogen.domain.attendance.SeatingChartModels.SeatingChartView;
import org.hydrogen.domain.attendance.SeatingChartModels.SeatingMutationResult;
import org.hydrogen.domain.attendance.SeatingChartModels.Tier1SeatIndicators;
import org.hydrogen.domain.attendance.SeatingChartModels.UnassignedRosterStudent;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * Domain service for Track 2C Visual Classroom Seating Chart &amp; Visual Roll Call.
 *
 * <p><b>Smart-Board-Safe Privacy Invariant:</b>
 * <ul>
 *   <li>Default mode ({@code requestedDeskMode == false}) and any request with Privacy Blur active
 *       ({@code privacyBlurred == true}) set {@code deskModeActive = false} and run <b>zero</b> queries against
 *       health alerts, support plans, or EL profiles. Every seat carries {@code deskIndicators = null}.</li>
 *   <li>Opt-in Private Desk Mode ({@code requestedDeskMode == true && !privacyBlurred}) loads ONLY Tier-1
 *       non-clinical indicators ({@code dbo.health_alerts.compact_chip_label}, active {@code dbo.support_plans}
 *       + {@code dbo.plan_accommodation_receipts}, and {@code dbo.student_el_profiles.el_status}) gated by the
 *       actor's permissions. Zero Tier-3 clinical notes, MAR logs, or custody flags are ever queried.</li>
 * </ul>
 */
public class SeatingChartService {

    public static final String PERM_SEATING_CHARTS = "attendance.seating_charts";
    public static final String PERM_HEALTH_SAFETY_ALERTS = "health.view_safety_alerts";
    public static final String PERM_SPED_VIEW_ACCOMMODATIONS = "sped.view_accommodations";

    public static final int DEFAULT_ROWS = 5;
    public static final int DEFAULT_COLS = 6;
    public static final int MIN_DIM = 1;
    public static final int MAX_DIM = 12;

    private final AttendanceAccessService attendanceAccess;
    private final AttendanceQueryService attendanceQueries;
    private final TakeClassAttendanceService takeClassService;

    public SeatingChartService(
            AttendanceAccessService attendanceAccess,
            AttendanceQueryService attendanceQueries,
            TakeClassAttendanceService takeClassService) {
        this.attendanceAccess = Objects.requireNonNull(attendanceAccess, "attendanceAccess");
        this.attendanceQueries = Objects.requireNonNull(attendanceQueries, "attendanceQueries");
        this.takeClassService = Objects.requireNonNull(takeClassService, "takeClassService");
    }

    /**
     * Whether {@code actorUserId} may open and edit the seating chart for {@code sectionId}:
     * requires {@link AttendanceAccessService#canTakeAttendanceForSection} AND either
     * {@code attendance.seating_charts} or clerk coverage ({@code attendance.record_marks}).
     */
    public boolean canUseSeatingChart(DataSource ds, long actorUserId, long sectionId, LocalDate date) {
        Objects.requireNonNull(ds, "ds");
        if (!attendanceAccess.canTakeAttendanceForSection(ds, actorUserId, sectionId, date)) {
            return false;
        }
        return hasPermissionForSection(ds, actorUserId, sectionId, PERM_SEATING_CHARTS)
                || attendanceAccess.canRecordClerkMarksForSection(ds, actorUserId, sectionId);
    }

    private void requireAccess(DataSource ds, long actorUserId, long sectionId, LocalDate date) {
        if (!canUseSeatingChart(ds, actorUserId, sectionId, date)) {
            throw new SeatingChartAccessDeniedException(
                    "You are not authorized to access the seating chart for section " + sectionId + ".");
        }
    }

    /**
     * Loads the classroom seating chart grid, active roster attendance status, and (ONLY when opt-in Private
     * Desk Mode is requested AND Privacy Blur is off) Tier-1 teacher-authorized indicators.
     */
    public Optional<SeatingChartView> loadSeatingChart(
            DataSource ds,
            long actorUserId,
            long sectionId,
            LocalDate attendanceDate,
            boolean requestedDeskMode,
            boolean privacyBlurred) {
        Objects.requireNonNull(ds, "ds");
        LocalDate effectiveDate = attendanceDate == null ? attendanceAccess.today() : attendanceDate;
        requireAccess(ds, actorUserId, sectionId, effectiveDate);

        Optional<SectionAttendanceSheet> sheetOpt = attendanceQueries.loadSectionSheet(ds, sectionId, effectiveDate);
        if (sheetOpt.isEmpty()) {
            return Optional.empty();
        }
        SectionAttendanceSheet sheet = sheetOpt.get();
        SectionHeader sec = sheet.section();

        JdbcClient jdbc = JdbcClient.create(ds);
        ChartMeta chartMeta = loadChartMeta(jdbc, sectionId)
                .orElse(new ChartMeta(0L, DEFAULT_ROWS, DEFAULT_COLS, null));

        Map<Long, RosterStudentRow> rosterByStudentId = new LinkedHashMap<>();
        List<Long> rosterStudentIds = new ArrayList<>(sheet.roster().size());
        for (RosterStudentRow row : sheet.roster()) {
            rosterByStudentId.put(row.studentId(), row);
            rosterStudentIds.add(row.studentId());
        }

        // Load persisted seat assignments if chart exists
        Map<String, Long> studentByCoord = new LinkedHashMap<>();
        Map<Long, String> coordByStudent = new LinkedHashMap<>();
        if (chartMeta.chartId() > 0) {
            jdbc.sql("""
                            SELECT student_id, seat_row, seat_col
                            FROM dbo.section_seat_assignments
                            WHERE chart_id = ?
                            ORDER BY seat_row ASC, seat_col ASC
                            """)
                    .param(chartMeta.chartId())
                    .query((rs, n) -> {
                        long sid = rs.getLong("student_id");
                        int r = rs.getInt("seat_row");
                        int c = rs.getInt("seat_col");
                        if (rosterByStudentId.containsKey(sid)
                                && r >= 1 && r <= chartMeta.rowsCount()
                                && c >= 1 && c <= chartMeta.colsCount()) {
                            String key = r + ":" + c;
                            studentByCoord.put(key, sid);
                            coordByStudent.put(sid, key);
                        }
                        return null;
                    })
                    .list();
        }

        // Hard server-side privacy gate: Desk Mode is ALWAYS forced off when Privacy Blur is active.
        boolean deskModeAllowed = !privacyBlurred;
        boolean deskModeActive = requestedDeskMode && deskModeAllowed;

        // Zero queries against health/support_plans/EL when deskModeActive is false!
        Map<Long, Tier1SeatIndicators> indicatorsByStudent = deskModeActive && !rosterStudentIds.isEmpty()
                ? loadTier1Indicators(ds, jdbc, actorUserId, sectionId, effectiveDate, rosterStudentIds)
                : Map.of();

        List<SeatCellView> cells = new ArrayList<>(chartMeta.rowsCount() * chartMeta.colsCount());
        for (int r = 1; r <= chartMeta.rowsCount(); r++) {
            for (int c = 1; c <= chartMeta.colsCount(); c++) {
                Long sid = studentByCoord.get(r + ":" + c);
                if (sid == null) {
                    cells.add(new SeatCellView(r, c, null, null, null, false, false, null));
                } else {
                    RosterStudentRow stu = rosterByStudentId.get(sid);
                    Tier1SeatIndicators ind = deskModeActive ? indicatorsByStudent.get(sid) : null;
                    cells.add(new SeatCellView(
                            r,
                            c,
                            sid,
                            stu.displayName(),
                            stu.currentCode(),
                            stu.clerkLocked(),
                            stu.deskSet(),
                            ind));
                }
            }
        }

        List<UnassignedRosterStudent> unassigned = new ArrayList<>();
        for (RosterStudentRow stu : sheet.roster()) {
            if (!coordByStudent.containsKey(stu.studentId())) {
                Tier1SeatIndicators ind = deskModeActive ? indicatorsByStudent.get(stu.studentId()) : null;
                unassigned.add(new UnassignedRosterStudent(
                        stu.studentId(),
                        stu.displayName(),
                        stu.currentCode(),
                        stu.clerkLocked(),
                        stu.deskSet(),
                        ind));
            }
        }

        String buildingName = sec.hostSchoolName() != null && !sec.hostSchoolName().isBlank()
                ? sec.hostSchoolName()
                : sec.schoolName();

        return Optional.of(new SeatingChartView(
                chartMeta.chartId(),
                sec.sectionId(),
                sec.courseCode(),
                sec.courseTitle(),
                sec.sectionNumber(),
                sec.room(),
                buildingName,
                sec.periodCode(),
                effectiveDate,
                chartMeta.rowsCount(),
                chartMeta.colsCount(),
                chartMeta.layoutLabel(),
                deskModeActive,
                deskModeAllowed,
                true,
                sec.submitted(),
                sec.submittedByName(),
                sheet.teacherCodes(),
                cells,
                unassigned));
    }

    /** Saves grid dimensions (1..12 rows/cols) and removes out-of-bounds seat assignments cleanly. */
    public SeatingMutationResult saveGridDimensions(
            DataSource ds,
            long actorUserId,
            long sectionId,
            int rowsCount,
            int colsCount,
            String layoutLabel) {
        Objects.requireNonNull(ds, "ds");
        requireAccess(ds, actorUserId, sectionId, attendanceAccess.today());

        if (rowsCount < MIN_DIM || rowsCount > MAX_DIM || colsCount < MIN_DIM || colsCount > MAX_DIM) {
            return SeatingMutationResult.failure(
                    "Grid dimensions must be between " + MIN_DIM + " and " + MAX_DIM + " rows and columns.");
        }
        String cleanLabel = AttendanceDb.clean(layoutLabel);
        if (cleanLabel != null && cleanLabel.length() > 100) {
            cleanLabel = cleanLabel.substring(0, 100);
        }
        final String finalLabel = cleanLabel;

        return AttendanceDb.auditedInTransaction(ds, actorUserId, conn -> {
            JdbcClient jdbc = client(conn);
            Optional<ChartMeta> existing = loadChartMeta(jdbc, sectionId);
            long chartId;
            if (existing.isEmpty()) {
                chartId = AttendanceDb.insertId(jdbc, """
                        INSERT INTO dbo.section_seating_charts
                            (section_id, rows_count, cols_count, layout_label, updated_by_user_id)
                        VALUES (?, ?, ?, ?, ?)
                        """,
                        sectionId, rowsCount, colsCount, AttendanceDb.text(finalLabel), actorUserId);
            } else {
                chartId = existing.get().chartId();
                jdbc.sql("""
                        UPDATE dbo.section_seating_charts
                        SET rows_count = ?, cols_count = ?, layout_label = ?,
                            updated_by_user_id = ?, updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(rowsCount, colsCount, AttendanceDb.text(finalLabel), actorUserId, chartId)
                        .update();
                // Return displaced seats outside the new grid bounds to the unassigned tray.
                jdbc.sql("""
                        DELETE FROM dbo.section_seat_assignments
                        WHERE chart_id = ? AND (seat_row > ? OR seat_col > ?)
                        """)
                        .params(chartId, rowsCount, colsCount)
                        .update();
            }
            return SeatingMutationResult.success(
                    "Seating chart grid saved (" + rowsCount + " rows x " + colsCount + " columns).");
        });
    }

    /**
     * Assigns {@code studentId} to {@code (targetRow, targetCol)}, atomically swapping seats if another student
     * occupies the target seat and {@code studentId} already holds a seat. Passing {@code studentId == null}
     * clears the seat at {@code (targetRow, targetCol)}.
     */
    public SeatingMutationResult assignOrSwapSeat(
            DataSource ds,
            long actorUserId,
            long sectionId,
            Long studentId,
            int targetRow,
            int targetCol) {
        Objects.requireNonNull(ds, "ds");
        requireAccess(ds, actorUserId, sectionId, attendanceAccess.today());

        return AttendanceDb.auditedInTransaction(ds, actorUserId, conn -> {
            JdbcClient jdbc = client(conn);
            ChartMeta chart = ensureChartExists(jdbc, sectionId, actorUserId);

            if (targetRow < 1 || targetRow > chart.rowsCount() || targetCol < 1 || targetCol > chart.colsCount()) {
                return SeatingMutationResult.failure("Selected seat coordinate is outside the current grid.");
            }

            if (studentId == null) {
                jdbc.sql("""
                        DELETE FROM dbo.section_seat_assignments
                        WHERE chart_id = ? AND seat_row = ? AND seat_col = ?
                        """)
                        .params(chart.chartId(), targetRow, targetCol)
                        .update();
                return SeatingMutationResult.success(
                        "Seat " + SeatingChartModels.coordinateLabel(targetRow, targetCol) + " cleared.");
            }

            // Confirm student is actively scheduled in this section.
            Integer enrolled = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.student_schedules ss
                            WHERE ss.section_id = ? AND ss.student_id = ? AND ss.status = N'active'
                            """)
                    .params(sectionId, studentId)
                    .query(Integer.class)
                    .single();
            if (enrolled == null || enrolled == 0) {
                return SeatingMutationResult.failure("Student is not actively scheduled in this section.");
            }

            record SeatRow(long id, long studentId, int row, int col) {}

            Optional<SeatRow> studentCurrent = jdbc.sql("""
                            SELECT id, student_id, seat_row, seat_col
                            FROM dbo.section_seat_assignments
                            WHERE chart_id = ? AND student_id = ?
                            """)
                    .params(chart.chartId(), studentId)
                    .query((rs, n) -> new SeatRow(
                            rs.getLong("id"), rs.getLong("student_id"),
                            rs.getInt("seat_row"), rs.getInt("seat_col")))
                    .optional();

            Optional<SeatRow> targetCurrent = jdbc.sql("""
                            SELECT id, student_id, seat_row, seat_col
                            FROM dbo.section_seat_assignments
                            WHERE chart_id = ? AND seat_row = ? AND seat_col = ?
                            """)
                    .params(chart.chartId(), targetRow, targetCol)
                    .query((rs, n) -> new SeatRow(
                            rs.getLong("id"), rs.getLong("student_id"),
                            rs.getInt("seat_row"), rs.getInt("seat_col")))
                    .optional();

            if (studentCurrent.isPresent()
                    && studentCurrent.get().row() == targetRow
                    && studentCurrent.get().col() == targetCol) {
                return SeatingMutationResult.success("Seat unchanged.");
            }

            // Delete existing rows first so uq_ssa_chart_student and uq_ssa_chart_coord are never violated on swap.
            if (studentCurrent.isPresent()) {
                jdbc.sql("DELETE FROM dbo.section_seat_assignments WHERE id = ?")
                        .param(studentCurrent.get().id())
                        .update();
            }
            if (targetCurrent.isPresent()) {
                jdbc.sql("DELETE FROM dbo.section_seat_assignments WHERE id = ?")
                        .param(targetCurrent.get().id())
                        .update();
            }

            jdbc.sql("""
                    INSERT INTO dbo.section_seat_assignments (chart_id, student_id, seat_row, seat_col)
                    VALUES (?, ?, ?, ?)
                    """)
                    .params(chart.chartId(), studentId, targetRow, targetCol)
                    .update();

            if (targetCurrent.isPresent() && studentCurrent.isPresent()) {
                jdbc.sql("""
                        INSERT INTO dbo.section_seat_assignments (chart_id, student_id, seat_row, seat_col)
                        VALUES (?, ?, ?, ?)
                        """)
                        .params(chart.chartId(), targetCurrent.get().studentId(),
                                studentCurrent.get().row(), studentCurrent.get().col())
                        .update();
                return SeatingMutationResult.success(
                        "Swapped seats " + SeatingChartModels.coordinateLabel(studentCurrent.get().row(), studentCurrent.get().col())
                                + " and " + SeatingChartModels.coordinateLabel(targetRow, targetCol) + ".");
            }

            return SeatingMutationResult.success(
                    "Assigned seat " + SeatingChartModels.coordinateLabel(targetRow, targetCol) + ".");
        });
    }

    /** Swaps the occupants of two seat coordinates (also supports moving an occupant into an empty seat). */
    public SeatingMutationResult swapSeatCoordinates(
            DataSource ds,
            long actorUserId,
            long sectionId,
            int rowA,
            int colA,
            int rowB,
            int colB) {
        Objects.requireNonNull(ds, "ds");
        requireAccess(ds, actorUserId, sectionId, attendanceAccess.today());

        if (rowA == rowB && colA == colB) {
            return SeatingMutationResult.failure("Choose two different seat coordinates to swap.");
        }

        return AttendanceDb.auditedInTransaction(ds, actorUserId, conn -> {
            JdbcClient jdbc = client(conn);
            ChartMeta chart = ensureChartExists(jdbc, sectionId, actorUserId);

            if (rowA < 1 || rowA > chart.rowsCount() || colA < 1 || colA > chart.colsCount()
                    || rowB < 1 || rowB > chart.rowsCount() || colB < 1 || colB > chart.colsCount()) {
                return SeatingMutationResult.failure("Selected seat coordinates are outside the current grid.");
            }

            record SeatRow(long id, long studentId) {}

            Optional<SeatRow> occA = jdbc.sql("""
                            SELECT id, student_id FROM dbo.section_seat_assignments
                            WHERE chart_id = ? AND seat_row = ? AND seat_col = ?
                            """)
                    .params(chart.chartId(), rowA, colA)
                    .query((rs, n) -> new SeatRow(rs.getLong("id"), rs.getLong("student_id")))
                    .optional();

            Optional<SeatRow> occB = jdbc.sql("""
                            SELECT id, student_id FROM dbo.section_seat_assignments
                            WHERE chart_id = ? AND seat_row = ? AND seat_col = ?
                            """)
                    .params(chart.chartId(), rowB, colB)
                    .query((rs, n) -> new SeatRow(rs.getLong("id"), rs.getLong("student_id")))
                    .optional();

            if (occA.isEmpty() && occB.isEmpty()) {
                return SeatingMutationResult.failure("Both selected seats are empty.");
            }

            if (occA.isPresent()) {
                jdbc.sql("DELETE FROM dbo.section_seat_assignments WHERE id = ?").param(occA.get().id()).update();
            }
            if (occB.isPresent()) {
                jdbc.sql("DELETE FROM dbo.section_seat_assignments WHERE id = ?").param(occB.get().id()).update();
            }

            if (occA.isPresent()) {
                jdbc.sql("""
                        INSERT INTO dbo.section_seat_assignments (chart_id, student_id, seat_row, seat_col)
                        VALUES (?, ?, ?, ?)
                        """)
                        .params(chart.chartId(), occA.get().studentId(), rowB, colB)
                        .update();
            }
            if (occB.isPresent()) {
                jdbc.sql("""
                        INSERT INTO dbo.section_seat_assignments (chart_id, student_id, seat_row, seat_col)
                        VALUES (?, ?, ?, ?)
                        """)
                        .params(chart.chartId(), occB.get().studentId(), rowA, colA)
                        .update();
            }

            return SeatingMutationResult.success(
                    "Swapped seats " + SeatingChartModels.coordinateLabel(rowA, colA)
                            + " and " + SeatingChartModels.coordinateLabel(rowB, colB) + ".");
        });
    }

    /** Auto-fills the seating chart left-to-right, top-to-bottom alphabetically by last name, first name, ID. */
    public SeatingMutationResult autoFillAlphabetically(
            DataSource ds, long actorUserId, long sectionId, LocalDate date) {
        Objects.requireNonNull(ds, "ds");
        LocalDate effectiveDate = date == null ? attendanceAccess.today() : date;
        requireAccess(ds, actorUserId, sectionId, effectiveDate);

        return AttendanceDb.auditedInTransaction(ds, actorUserId, conn -> {
            JdbcClient jdbc = client(conn);
            ChartMeta chart = ensureChartExists(jdbc, sectionId, actorUserId);

            List<Long> orderedStudentIds = jdbc.sql("""
                            SELECT ss.student_id
                            FROM dbo.student_schedules ss
                            JOIN dbo.students st ON st.id = ss.student_id
                            WHERE ss.section_id = ?
                              AND ss.status = N'active'
                              AND ss.start_date <= ?
                              AND (ss.end_date IS NULL OR ss.end_date >= ?)
                              AND st.status = N'active'
                            ORDER BY st.last_name ASC, st.first_name ASC, ss.student_id ASC
                            """)
                    .params(sectionId, AttendanceDb.date(effectiveDate), AttendanceDb.date(effectiveDate))
                    .query(Long.class)
                    .list();

            jdbc.sql("DELETE FROM dbo.section_seat_assignments WHERE chart_id = ?")
                    .param(chart.chartId())
                    .update();

            int capacity = chart.rowsCount() * chart.colsCount();
            int placed = 0;
            for (int idx = 0; idx < orderedStudentIds.size() && idx < capacity; idx++) {
                int r = (idx / chart.colsCount()) + 1;
                int c = (idx % chart.colsCount()) + 1;
                jdbc.sql("""
                        INSERT INTO dbo.section_seat_assignments (chart_id, student_id, seat_row, seat_col)
                        VALUES (?, ?, ?, ?)
                        """)
                        .params(chart.chartId(), orderedStudentIds.get(idx), r, c)
                        .update();
                placed++;
            }

            int overflow = Math.max(0, orderedStudentIds.size() - placed);
            String msg = overflow > 0
                    ? "Auto-filled " + placed + " seats alphabetically (" + overflow + " remaining in unseated tray)."
                    : "Auto-filled " + placed + " seats alphabetically.";
            return SeatingMutationResult.success(msg);
        });
    }

    /** Clears all seat assignments in the section's chart, moving every student to the unseated tray. */
    public SeatingMutationResult clearAllSeats(DataSource ds, long actorUserId, long sectionId) {
        Objects.requireNonNull(ds, "ds");
        requireAccess(ds, actorUserId, sectionId, attendanceAccess.today());

        return AttendanceDb.auditedInTransaction(ds, actorUserId, conn -> {
            JdbcClient jdbc = client(conn);
            Optional<ChartMeta> existing = loadChartMeta(jdbc, sectionId);
            if (existing.isEmpty()) {
                return SeatingMutationResult.success("Seating chart is already empty.");
            }
            int removed = jdbc.sql("DELETE FROM dbo.section_seat_assignments WHERE chart_id = ?")
                    .param(existing.get().chartId())
                    .update();
            return SeatingMutationResult.success("Cleared " + removed + " seat assignment" + (removed == 1 ? "" : "s") + ".");
        });
    }

    /** Delegates seating-chart roll-call submission directly to {@link TakeClassAttendanceService}. */
    public TakeClassAttendanceService.SubmitResult submitSeatingRollCall(
            DataSource ds,
            long actorUserId,
            long sectionId,
            LocalDate attendanceDate,
            Map<Long, TakeClassAttendanceService.MarkInput> marks) {
        Objects.requireNonNull(ds, "ds");
        LocalDate effectiveDate = attendanceDate == null ? attendanceAccess.today() : attendanceDate;
        requireAccess(ds, actorUserId, sectionId, effectiveDate);
        return takeClassService.submitSectionAttendance(ds, actorUserId, sectionId, effectiveDate, marks);
    }

    // ---- Private helpers & Tier-1 batched loaders -----------------------------------------------------------

    private record ChartMeta(long chartId, int rowsCount, int colsCount, String layoutLabel) {}

    private static Optional<ChartMeta> loadChartMeta(JdbcClient jdbc, long sectionId) {
        return jdbc.sql("""
                        SELECT id, rows_count, cols_count, layout_label
                        FROM dbo.section_seating_charts
                        WHERE section_id = ?
                        """)
                .param(sectionId)
                .query((rs, n) -> new ChartMeta(
                        rs.getLong("id"),
                        rs.getInt("rows_count"),
                        rs.getInt("cols_count"),
                        rs.getString("layout_label")))
                .optional();
    }

    private static ChartMeta ensureChartExists(JdbcClient jdbc, long sectionId, long actorUserId) {
        Optional<ChartMeta> existing = loadChartMeta(jdbc, sectionId);
        if (existing.isPresent()) {
            return existing.get();
        }
        long id = AttendanceDb.insertId(jdbc, """
                INSERT INTO dbo.section_seating_charts (section_id, rows_count, cols_count, updated_by_user_id)
                VALUES (?, ?, ?, ?)
                """,
                sectionId, DEFAULT_ROWS, DEFAULT_COLS, actorUserId);
        return new ChartMeta(id, DEFAULT_ROWS, DEFAULT_COLS, null);
    }

    /**
     * Runs up to 3 batched OPENJSON queries for ONLY Tier-1 indicators authorized for {@code actorUserId}.
     * Never queries clinical notes, visit logs, MAR records, disability codes, or custody flags.
     */
    private Map<Long, Tier1SeatIndicators> loadTier1Indicators(
            DataSource ds,
            JdbcClient jdbc,
            long actorUserId,
            long sectionId,
            LocalDate effectiveDate,
            List<Long> rosterStudentIds) {
        String idsJson = AttendanceDb.sortedIdsJson(rosterStudentIds);
        boolean isTeacher = attendanceAccess.isAssignedTeacher(ds, actorUserId, sectionId, effectiveDate);
        boolean healthModuleEnabled = Boolean.TRUE.equals(jdbc.sql(
                        "SELECT enabled FROM dbo.district_modules WHERE module_key = N'health'")
                .query(Boolean.class)
                .optional()
                .orElse(false));
        boolean canSeeHealth = healthModuleEnabled
                && (isTeacher || hasPermissionForSection(ds, actorUserId, sectionId, PERM_HEALTH_SAFETY_ALERTS));
        boolean canSeeSped = hasPermissionForSection(ds, actorUserId, sectionId, PERM_SPED_VIEW_ACCOMMODATIONS);
        boolean canSeeEl = isTeacher || hasPermissionForSection(ds, actorUserId, sectionId, PERM_SEATING_CHARTS);

        record HealthInfo(String chipLabel, String severity) {}
        record PlanInfo(String planTypeLabel, boolean receiptAck) {}

        Map<Long, HealthInfo> healthByStudent = new LinkedHashMap<>();
        if (canSeeHealth) {
            jdbc.sql("""
                    SELECT ha.student_id, ha.compact_chip_label, ha.severity
                    FROM dbo.health_alerts ha
                    JOIN dbo.sections sec ON sec.id = ?
                    WHERE ha.active = 1
                      AND ha.student_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(?))
                      AND (sec.host_school_id IS NULL
                           OR ha.school_id = sec.host_school_id
                           OR ha.applies_to_host_schools = 1)
                    ORDER BY CASE ha.severity
                                 WHEN N'life_threatening' THEN 0
                                 WHEN N'high' THEN 1
                                 ELSE 2
                             END, ha.id ASC
                    """)
                    .params(sectionId, idsJson)
                    .query((rs, n) -> {
                        long sid = rs.getLong("student_id");
                        healthByStudent.putIfAbsent(sid,
                                new HealthInfo(rs.getString("compact_chip_label"), rs.getString("severity")));
                        return null;
                    })
                    .list();
        }

        Map<Long, PlanInfo> planByStudent = new LinkedHashMap<>();
        if (canSeeSped) {
            jdbc.sql("""
                    SELECT sp.student_id,
                           sp.plan_type,
                           CASE WHEN EXISTS (
                               SELECT 1
                               FROM dbo.plan_accommodation_receipts par
                               WHERE par.support_plan_id = sp.id
                                 AND par.teacher_user_id = ?
                           ) THEN 1 ELSE 0 END AS receipt_ack
                    FROM dbo.support_plans sp
                    WHERE sp.status = N'active'
                      AND sp.plan_type IN (N'iep', N'plan_504')
                      AND sp.student_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(?))
                    ORDER BY CASE sp.plan_type WHEN N'iep' THEN 0 ELSE 1 END, sp.id ASC
                    """)
                    .params(actorUserId, idsJson)
                    .query((rs, n) -> {
                        long sid = rs.getLong("student_id");
                        String label = "iep".equalsIgnoreCase(rs.getString("plan_type")) ? "IEP" : "504";
                        planByStudent.putIfAbsent(sid, new PlanInfo(label, rs.getInt("receipt_ack") == 1));
                        return null;
                    })
                    .list();
        }

        Map<Long, String> elByStudent = new LinkedHashMap<>();
        if (canSeeEl) {
            jdbc.sql("""
                    SELECT el.student_id, el.el_status
                    FROM dbo.student_el_profiles el
                    WHERE el.el_status IN (N'active_el', N'flep_monitoring')
                      AND el.student_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(?))
                    """)
                    .param(idsJson)
                    .query((rs, n) -> {
                        long sid = rs.getLong("student_id");
                        String chip = "active_el".equalsIgnoreCase(rs.getString("el_status")) ? "EL" : "FLEP";
                        elByStudent.putIfAbsent(sid, chip);
                        return null;
                    })
                    .list();
        }

        Map<Long, Tier1SeatIndicators> result = new LinkedHashMap<>();
        for (Long sid : rosterStudentIds) {
            HealthInfo h = healthByStudent.get(sid);
            PlanInfo p = planByStudent.get(sid);
            String el = elByStudent.get(sid);
            if (h != null || p != null || el != null) {
                result.put(sid, new Tier1SeatIndicators(
                        h != null,
                        h != null ? h.chipLabel() : null,
                        h != null ? h.severity() : null,
                        p != null,
                        p != null ? p.planTypeLabel() : null,
                        p != null && p.receiptAck(),
                        el != null,
                        el));
            }
        }
        return result;
    }

    private static boolean hasPermissionForSection(
            DataSource ds, long actorUserId, long sectionId, String permissionKey) {
        if (actorUserId <= 0 || sectionId <= 0) {
            return false;
        }
        Integer count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.sections s
                        WHERE s.id = ?
                          AND s.active = 1
                          AND EXISTS (
                              SELECT 1
                              FROM dbo.user_role_assignments ura
                              JOIN dbo.users u ON u.id = ura.user_id AND u.status = N'active'
                              JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id
                              WHERE ura.user_id = ?
                                AND ura.active = 1
                                AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                                AND rp.permission_key = ?
                                AND (ura.school_id IS NULL
                                     OR ura.school_id = s.school_id
                                     OR ura.school_id = s.host_school_id)
                          )
                        """)
                .params(sectionId, actorUserId, permissionKey)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private static JdbcClient client(java.sql.Connection conn) {
        return JdbcClient.create(new SingleConnectionDataSource(conn, true));
    }
}
