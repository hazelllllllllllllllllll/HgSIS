package org.hydrogen.domain.schedulebuilder;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TimeZone;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.schedulebuilder.ConflictMatrixEngine.RequestFact;
import org.hydrogen.domain.schedulebuilder.ConflictMatrixEngine.SectionFact;
import org.hydrogen.domain.schedulebuilder.MasterScheduleSolver.SectionPlacementMove;
import org.hydrogen.domain.schedulebuilder.MasterScheduleSolver.SlotCandidate;
import org.hydrogen.domain.schedulebuilder.MasterScheduleSolver.SolvableSection;
import org.hydrogen.domain.schedulebuilder.MasterScheduleSolver.SolverDiagnostics;
import org.hydrogen.domain.schedulebuilder.MasterScheduleSolver.SolverMode;
import org.hydrogen.domain.schedulebuilder.MasterScheduleSolver.SolverResult;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.ConflictMatrixReport;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.ConflictPair;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.PlacementAssignment;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.ScenarioSummary;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.TeacherOption;
import org.hydrogen.domain.scheduling.SchedulingScopeService;
import org.hydrogen.domain.scheduling.SchedulingScopeService.SchoolScope;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Interactive Master Schedule Grid Board domain service ({@code V093}).
 *
 * <p>Provides Teacher &times; Period and Room &times; Period grid snapshots with live collision tagging,
 * section relocation, section lock/pin toggling, and transactional algorithmic solver execution backed by
 * {@link MasterScheduleSolver} and {@code dbo.scenario_solver_runs}.
 */
public class MasterGridService {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TimeZone UTC = TimeZone.getTimeZone("UTC");

    private final SchedulingScopeService scope;

    public MasterGridService(SchedulingScopeService scope) {
        this.scope = Objects.requireNonNull(scope, "scope");
    }

    // ---- Public Grid & Solver Models --------------------------------------------------------------------

    public record GridSectionCard(
            long id,
            long scenarioId,
            long courseId,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            long bellPeriodId,
            String periodCode,
            String periodName,
            String rotationDayCode,
            Long teacherUserId,
            String teacherName,
            String room,
            int maxSeats,
            int placedSeats,
            boolean locked,
            Long publishedSectionId,
            List<String> collisionKinds) {

        public GridSectionCard {
            collisionKinds = collisionKinds == null ? List.of() : List.copyOf(collisionKinds);
        }

        public String dayDisplay() {
            return rotationDayCode == null || rotationDayCode.isBlank() ? "Daily" : "Day " + rotationDayCode;
        }

        public boolean hasCollision() {
            return !collisionKinds.isEmpty();
        }

        public BigDecimal fillRatePct() {
            if (maxSeats <= 0) {
                return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
            }
            return BigDecimal.valueOf(placedSeats)
                    .multiply(new BigDecimal("100"))
                    .divide(BigDecimal.valueOf(maxSeats), 2, RoundingMode.HALF_UP);
        }
    }

    public record GridPeriodColumn(
            long bellPeriodId,
            int periodNumber,
            String code,
            String name,
            int sortOrder) {}

    public record GridTeacherLane(
            Long teacherUserId,
            String teacherName,
            List<GridSectionCard> sections) {

        public GridTeacherLane {
            sections = sections == null ? List.of() : List.copyOf(sections);
        }
    }

    public record GridRoomLane(
            String roomLabel,
            List<GridSectionCard> sections) {

        public GridRoomLane {
            sections = sections == null ? List.of() : List.copyOf(sections);
        }
    }

    public record SolverRunSummary(
            long id,
            long scenarioId,
            String runMode,
            int sectionsPlaced,
            int primaryPlaced,
            int primaryTotal,
            BigDecimal placementRatePct,
            BigDecimal loadVariance,
            String diagnosticsJson,
            long triggeredByUserId,
            String triggeredByName,
            Instant createdAt) {}

    public record GridSnapshot(
            ScenarioSummary summary,
            List<GridPeriodColumn> periods,
            List<String> rotationDays,
            List<GridSectionCard> sections,
            List<GridTeacherLane> teacherLanes,
            List<GridRoomLane> roomLanes,
            List<TeacherOption> availableTeachers,
            ConflictMatrixReport conflictReport,
            BigDecimal currentLoadVariance,
            SolverRunSummary latestSolverRun,
            List<SolverRunSummary> recentSolverRuns,
            boolean canEdit) {

        public GridSnapshot {
            periods = List.copyOf(periods);
            rotationDays = List.copyOf(rotationDays);
            sections = List.copyOf(sections);
            teacherLanes = List.copyOf(teacherLanes);
            roomLanes = List.copyOf(roomLanes);
            availableTeachers = List.copyOf(availableTeachers);
            recentSolverRuns = List.copyOf(recentSolverRuns);
        }
    }

    public record SolverRunRecord(
            long runId,
            long scenarioId,
            SolverMode mode,
            int sectionsMoved,
            int primaryPlaced,
            int primaryTotal,
            BigDecimal placementRatePct,
            BigDecimal loadVariance,
            SolverDiagnostics diagnostics,
            ConflictMatrixReport conflictReport,
            Instant createdAt) {}

    // ---- Queries ----------------------------------------------------------------------------------------

    /**
     * Loads the complete Teacher &times; Period and Room &times; Period master-schedule grid snapshot for
     * {@code scenarioId}, including live collision badges, load variance, and recent solver runs.
     */
    public Optional<GridSnapshot> getGridSnapshot(DataSource ds, long userId, long scenarioId) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope view = requireViewScope(ds, userId);
        SchoolScope edit = scope.masterEditScope(ds, userId);
        JdbcClient jdbc = JdbcClient.create(ds);

        Optional<ScenarioSummary> summaryOpt = loadScenarioSummary(jdbc, scenarioId);
        if (summaryOpt.isEmpty()) {
            return Optional.empty();
        }
        ScenarioSummary summary = summaryOpt.get();
        if (!view.allows(summary.schoolId())) {
            throw new SecurityException("Not authorized to view schedule grid for scenario " + scenarioId);
        }

        List<GridPeriodColumn> periods = loadSchoolPeriods(jdbc, summary.schoolId());
        List<RawSection> rawSections = loadRawSections(jdbc, scenarioId);
        List<RequestFact> requests = loadRequestFacts(jdbc, summary.schoolId(), summary.schoolYearId());
        List<SectionFact> sectionFacts = rawSections.stream().map(RawSection::toSectionFact).toList();
        ConflictMatrixReport conflictReport = ConflictMatrixEngine.analyze(requests, sectionFacts);

        Map<Long, List<String>> collisionKindsBySection = computeCollisionKinds(rawSections, conflictReport);
        List<GridSectionCard> cards = rawSections.stream()
                .map(r -> r.toCard(collisionKindsBySection.getOrDefault(r.id(), List.of())))
                .toList();

        List<PlacementAssignment> existingPlacements = loadExistingPlacements(jdbc, scenarioId);
        List<SolvableSection> solvables = rawSections.stream().map(RawSection::toSolvableSection).toList();
        BigDecimal currentVariance = MasterScheduleSolver.computeLoadVariance(solvables, existingPlacements);

        List<String> rotationDays = loadRotationDayCodes(jdbc, summary.schoolId(), summary.schoolYearId(), rawSections);
        List<TeacherOption> availableTeachers = loadTeachers(jdbc);
        List<GridTeacherLane> teacherLanes = buildTeacherLanes(cards);
        List<GridRoomLane> roomLanes = buildRoomLanes(cards);
        List<SolverRunSummary> recentRuns = loadRecentSolverRuns(jdbc, scenarioId, 10);
        SolverRunSummary latestRun = recentRuns.isEmpty() ? null : recentRuns.getFirst();

        boolean canEdit = edit.allows(summary.schoolId()) && "draft".equals(summary.status());

        return Optional.of(new GridSnapshot(
                summary,
                periods,
                rotationDays,
                cards,
                teacherLanes,
                roomLanes,
                availableTeachers,
                conflictReport,
                currentVariance,
                latestRun,
                recentRuns,
                canEdit));
    }

    public List<SolverRunSummary> listSolverRuns(DataSource ds, long userId, long scenarioId) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope view = requireViewScope(ds, userId);
        JdbcClient jdbc = JdbcClient.create(ds);
        ScenarioSummary summary = loadScenarioSummary(jdbc, scenarioId)
                .orElseThrow(() -> new IllegalArgumentException("Scenario not found: " + scenarioId));
        if (!view.allows(summary.schoolId())) {
            throw new SecurityException("Not authorized to view solver runs for scenario " + scenarioId);
        }
        return loadRecentSolverRuns(jdbc, scenarioId, 25);
    }

    // ---- Mutations --------------------------------------------------------------------------------------

    /**
     * Relocates an unlocked draft section to a new period/rotation slot and optionally updates its assigned
     * teacher and room inside an audited {@link ActorContextConnection} transaction.
     */
    public GridSectionCard moveSection(
            DataSource ds,
            long userId,
            long scenarioId,
            long scenarioSectionId,
            long targetBellPeriodId,
            String targetRotationDayCode,
            Long teacherUserId,
            String room) {
        Objects.requireNonNull(ds, "ds");
        ScenarioSummary scen = requireDraftScenarioForEdit(ds, userId, scenarioId);
        JdbcClient jdbc = JdbcClient.create(ds);

        verifyPeriodBelongsToSchool(jdbc, scen.schoolId(), targetBellPeriodId);
        Long normalizedTeacherId = (teacherUserId == null || teacherUserId <= 0) ? null : teacherUserId;
        String normalizedDay = normalizeDay(targetRotationDayCode);
        String normalizedRoom = trimToNull(room, 40);

        try {
            new ActorContextConnection(ds).callAs(userId, conn -> {
                inTransaction(conn, c -> {
                    try (PreparedStatement check = c.prepareStatement("""
                            SELECT is_locked
                            FROM dbo.scenario_sections WITH (UPDLOCK, HOLDLOCK)
                            WHERE scenario_id = ? AND id = ?
                            """)) {
                        check.setLong(1, scenarioId);
                        check.setLong(2, scenarioSectionId);
                        try (ResultSet rs = check.executeQuery()) {
                            if (!rs.next()) {
                                throw new IllegalArgumentException(
                                        "Draft section " + scenarioSectionId + " not found in scenario " + scenarioId);
                            }
                            if (rs.getBoolean(1)) {
                                throw new IllegalStateException(
                                        "Draft section " + scenarioSectionId + " is locked; unlock it before moving.");
                            }
                        }
                    }

                    try (PreparedStatement upd = c.prepareStatement("""
                            UPDATE dbo.scenario_sections
                               SET bell_period_id = ?,
                                   rotation_day_code = ?,
                                   teacher_user_id = ?,
                                   room = ?,
                                   updated_at = SYSUTCDATETIME()
                             WHERE scenario_id = ? AND id = ?
                            """)) {
                        upd.setLong(1, targetBellPeriodId);
                        setNullableString(upd, 2, normalizedDay);
                        if (normalizedTeacherId == null) {
                            upd.setNull(3, Types.BIGINT);
                        } else {
                            upd.setLong(3, normalizedTeacherId);
                        }
                        setNullableString(upd, 4, normalizedRoom);
                        upd.setLong(5, scenarioId);
                        upd.setLong(6, scenarioSectionId);
                        upd.executeUpdate();
                    }

                    touchScenario(c, scenarioId);
                    return null;
                });
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to move draft section " + scenarioSectionId, e);
        }

        return reloadSectionCard(jdbc, scen, scenarioSectionId);
    }

    /**
     * Pins or unpins a draft section so {@link MasterScheduleSolver} preserves its slot during solver runs.
     */
    public GridSectionCard toggleSectionLock(
            DataSource ds, long userId, long scenarioId, long scenarioSectionId, boolean locked) {
        Objects.requireNonNull(ds, "ds");
        ScenarioSummary scen = requireDraftScenarioForEdit(ds, userId, scenarioId);
        JdbcClient jdbc = JdbcClient.create(ds);

        try {
            new ActorContextConnection(ds).callAs(userId, conn -> {
                inTransaction(conn, c -> {
                    int updated;
                    try (PreparedStatement upd = c.prepareStatement("""
                            UPDATE dbo.scenario_sections
                               SET is_locked = ?,
                                   updated_at = SYSUTCDATETIME()
                             WHERE scenario_id = ? AND id = ?
                            """)) {
                        upd.setBoolean(1, locked);
                        upd.setLong(2, scenarioId);
                        upd.setLong(3, scenarioSectionId);
                        updated = upd.executeUpdate();
                    }
                    if (updated == 0) {
                        throw new IllegalArgumentException(
                                "Draft section " + scenarioSectionId + " not found in scenario " + scenarioId);
                    }
                    touchScenario(c, scenarioId);
                    return null;
                });
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to toggle lock on draft section " + scenarioSectionId, e);
        }

        return reloadSectionCard(jdbc, scen, scenarioSectionId);
    }

    /**
     * Runs {@link MasterScheduleSolver} in {@code mode} and atomically persists updated section slots,
     * student seat placements, scenario placement rate, and a {@code dbo.scenario_solver_runs} audit record.
     */
    public SolverRunRecord runSolverAndPersist(
            DataSource ds, long userId, long scenarioId, SolverMode mode) {
        Objects.requireNonNull(ds, "ds");
        SolverMode effectiveMode = mode == null ? SolverMode.PLACE_AND_LOAD : mode;
        ScenarioSummary scen = requireDraftScenarioForEdit(ds, userId, scenarioId);
        JdbcClient jdbc = JdbcClient.create(ds);

        List<GridPeriodColumn> periods = loadSchoolPeriods(jdbc, scen.schoolId());
        List<RawSection> rawSections = loadRawSections(jdbc, scenarioId);
        List<RequestFact> requests = loadRequestFacts(jdbc, scen.schoolId(), scen.schoolYearId());
        List<SlotCandidate> slots = buildCandidateSlots(jdbc, scen.schoolId(), scen.schoolYearId(), periods, rawSections);
        List<SolvableSection> solvables = rawSections.stream().map(RawSection::toSolvableSection).toList();

        SolverResult solved = MasterScheduleSolver.solve(requests, solvables, slots, effectiveMode);
        String diagnosticsJson = JSON.writeValueAsString(solved.diagnostics());

        try {
            return new ActorContextConnection(ds).callAs(userId, conn ->
                    inTransaction(conn, c -> {
                        // Lock scenario row to serialize concurrent solver runs or publish attempts.
                        try (PreparedStatement lock = c.prepareStatement(
                                "SELECT status FROM dbo.schedule_scenarios WITH (UPDLOCK, HOLDLOCK) WHERE id = ?")) {
                            lock.setLong(1, scenarioId);
                            try (ResultSet rs = lock.executeQuery()) {
                                if (!rs.next()) {
                                    throw new IllegalArgumentException("Scenario not found: " + scenarioId);
                                }
                                String status = rs.getString(1);
                                if (!"draft".equals(status)) {
                                    throw new IllegalStateException(
                                            "Scenario is already " + status + " and cannot be modified.");
                                }
                            }
                        }

                        // Persist relocated unlocked section slots.
                        if (!solved.sectionMoves().isEmpty()) {
                            try (PreparedStatement updSec = c.prepareStatement("""
                                    UPDATE dbo.scenario_sections
                                       SET bell_period_id = ?,
                                           rotation_day_code = ?,
                                           updated_at = SYSUTCDATETIME()
                                     WHERE scenario_id = ? AND id = ? AND is_locked = 0
                                    """)) {
                                for (SectionPlacementMove move : solved.sectionMoves()) {
                                    updSec.setLong(1, move.toBellPeriodId());
                                    setNullableString(updSec, 2, move.toRotationDayCode());
                                    updSec.setLong(3, scenarioId);
                                    updSec.setLong(4, move.sectionId());
                                    updSec.executeUpdate();
                                }
                            }
                        }

                        // Replace scenario student seat placements.
                        try (PreparedStatement delPl = c.prepareStatement(
                                "DELETE FROM dbo.scenario_placements WHERE scenario_id = ?")) {
                            delPl.setLong(1, scenarioId);
                            delPl.executeUpdate();
                        }

                        try (PreparedStatement insPl = c.prepareStatement("""
                                INSERT INTO dbo.scenario_placements (
                                    scenario_id, student_id, scenario_section_id, course_request_id, placement_status
                                )
                                VALUES (?, ?, ?, ?, N'placed')
                                """)) {
                            for (PlacementAssignment p : solved.seatLoadResult().placements()) {
                                insPl.setLong(1, scenarioId);
                                insPl.setLong(2, p.studentId());
                                insPl.setLong(3, p.scenarioSectionId());
                                if (p.courseRequestId() == null) {
                                    insPl.setNull(4, Types.BIGINT);
                                } else {
                                    insPl.setLong(4, p.courseRequestId());
                                }
                                insPl.executeUpdate();
                            }
                        }

                        // Update scenario summary metrics.
                        try (PreparedStatement updScen = c.prepareStatement("""
                                UPDATE dbo.schedule_scenarios
                                   SET last_loaded_at = SYSUTCDATETIME(),
                                       placement_rate_pct = ?,
                                       updated_at = SYSUTCDATETIME()
                                 WHERE id = ?
                                """)) {
                            updScen.setBigDecimal(1, solved.seatLoadResult().placementRatePct());
                            updScen.setLong(2, scenarioId);
                            updScen.executeUpdate();
                        }

                        // Record audit run in dbo.scenario_solver_runs via SCOPE_IDENTITY().
                        long runId;
                        try (PreparedStatement insRun = c.prepareStatement("""
                                INSERT INTO dbo.scenario_solver_runs (
                                    scenario_id, run_mode, sections_placed, primary_placed, primary_total,
                                    placement_rate_pct, load_variance, diagnostics_json, triggered_by_user_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?);
                                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                """)) {
                            insRun.setLong(1, scenarioId);
                            insRun.setString(2, effectiveMode.dbValue());
                            insRun.setInt(3, solved.solvedSections().size());
                            insRun.setInt(4, solved.seatLoadResult().placedPrimaryRequests());
                            insRun.setInt(5, solved.seatLoadResult().totalPrimaryRequests());
                            insRun.setBigDecimal(6, solved.seatLoadResult().placementRatePct());
                            insRun.setBigDecimal(7, solved.loadVariance());
                            insRun.setString(8, diagnosticsJson);
                            insRun.setLong(9, userId);
                            runId = readInsertedId(insRun);
                        }

                        Instant createdAt = Instant.now();
                        try (PreparedStatement readTs = c.prepareStatement(
                                "SELECT created_at FROM dbo.scenario_solver_runs WHERE id = ?")) {
                            readTs.setLong(1, runId);
                            try (ResultSet rs = readTs.executeQuery()) {
                                if (rs.next()) {
                                    Instant dbTs = readUtcInstant(rs, "created_at");
                                    if (dbTs != null) {
                                        createdAt = dbTs;
                                    }
                                }
                            }
                        }

                        return new SolverRunRecord(
                                runId,
                                scenarioId,
                                effectiveMode,
                                solved.sectionMoves().size(),
                                solved.seatLoadResult().placedPrimaryRequests(),
                                solved.seatLoadResult().totalPrimaryRequests(),
                                solved.seatLoadResult().placementRatePct(),
                                solved.loadVariance(),
                                solved.diagnostics(),
                                solved.conflictReport(),
                                createdAt);
                    }));
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to execute master schedule solver for scenario " + scenarioId, e);
        }
    }

    // ---- Internal loaders & helpers ---------------------------------------------------------------------

    private record RawSection(
            long id,
            long scenarioId,
            long courseId,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            long bellPeriodId,
            String periodCode,
            String periodName,
            String rotationDayCode,
            Long teacherUserId,
            String teacherName,
            String room,
            int maxSeats,
            int placedSeats,
            boolean locked,
            Long publishedSectionId) {

        SectionFact toSectionFact() {
            return new SectionFact(
                    id, courseId, courseCode, courseTitle, sectionNumber,
                    bellPeriodId, periodCode, rotationDayCode, teacherUserId, teacherName, room, maxSeats);
        }

        SolvableSection toSolvableSection() {
            return new SolvableSection(
                    id, courseId, courseCode, courseTitle, sectionNumber,
                    bellPeriodId, periodCode, rotationDayCode, teacherUserId, teacherName, room, maxSeats, locked);
        }

        GridSectionCard toCard(List<String> collisionKinds) {
            return new GridSectionCard(
                    id, scenarioId, courseId, courseCode, courseTitle, sectionNumber,
                    bellPeriodId, periodCode, periodName, rotationDayCode,
                    teacherUserId, teacherName, room, maxSeats, placedSeats, locked, publishedSectionId, collisionKinds);
        }
    }

    private GridSectionCard reloadSectionCard(JdbcClient jdbc, ScenarioSummary scen, long scenarioSectionId) {
        List<RawSection> rawSections = loadRawSections(jdbc, scen.id());
        List<RequestFact> requests = loadRequestFacts(jdbc, scen.schoolId(), scen.schoolYearId());
        ConflictMatrixReport report = ConflictMatrixEngine.analyze(
                requests, rawSections.stream().map(RawSection::toSectionFact).toList());
        Map<Long, List<String>> collisions = computeCollisionKinds(rawSections, report);
        return rawSections.stream()
                .filter(r -> r.id() == scenarioSectionId)
                .findFirst()
                .map(r -> r.toCard(collisions.getOrDefault(r.id(), List.of())))
                .orElseThrow(() -> new IllegalArgumentException("Draft section not found: " + scenarioSectionId));
    }

    private SchoolScope requireViewScope(DataSource ds, long userId) {
        SchoolScope s = scope.masterViewScope(ds, userId);
        if (s.isNone()) {
            throw new SecurityException("Not authorized to view Master Schedule Grid");
        }
        return s;
    }

    private SchoolScope requireEditScope(DataSource ds, long userId) {
        SchoolScope s = scope.masterEditScope(ds, userId);
        if (s.isNone()) {
            throw new SecurityException("Not authorized to edit Master Schedule Grid");
        }
        return s;
    }

    private ScenarioSummary requireDraftScenarioForEdit(DataSource ds, long userId, long scenarioId) {
        SchoolScope edit = requireEditScope(ds, userId);
        ScenarioSummary summary = loadScenarioSummary(JdbcClient.create(ds), scenarioId)
                .orElseThrow(() -> new IllegalArgumentException("Scenario not found: " + scenarioId));
        if (!edit.allows(summary.schoolId())) {
            throw new SecurityException("Not authorized to edit schedule scenario " + scenarioId);
        }
        if (!"draft".equals(summary.status())) {
            throw new IllegalStateException(
                    "Scenario '" + summary.name() + "' is " + summary.status() + " and cannot be modified.");
        }
        return summary;
    }

    private static Optional<ScenarioSummary> loadScenarioSummary(JdbcClient jdbc, long scenarioId) {
        return jdbc.sql("""
                        SELECT ss.id, ss.school_id, sc.name AS school_name, ss.school_year_id, sy.name AS school_year_name,
                               ss.term_id, t.name AS term_name, ss.name, ss.status, ss.placement_rate_pct,
                               ss.last_loaded_at, ss.published_at,
                               ISNULL(sec.cnt, 0) AS section_count,
                               ISNULL(sec.seats, 0) AS total_seats,
                               ISNULL(pl.cnt, 0) AS placed_count
                        FROM dbo.schedule_scenarios AS ss
                        JOIN dbo.schools AS sc ON sc.id = ss.school_id
                        JOIN dbo.school_years AS sy ON sy.id = ss.school_year_id
                        LEFT JOIN dbo.terms AS t ON t.id = ss.term_id
                        OUTER APPLY (
                            SELECT COUNT(*) AS cnt, ISNULL(SUM(max_seats), 0) AS seats
                            FROM dbo.scenario_sections WHERE scenario_id = ss.id
                        ) AS sec
                        OUTER APPLY (
                            SELECT COUNT(*) AS cnt FROM dbo.scenario_placements WHERE scenario_id = ss.id
                        ) AS pl
                        WHERE ss.id = ?
                        """)
                .param(scenarioId)
                .query((rs, n) -> {
                    long tId = rs.getLong("term_id");
                    Long termId = rs.wasNull() ? null : tId;
                    BigDecimal rate = rs.getBigDecimal("placement_rate_pct");
                    Instant loadedAt = readUtcInstant(rs, "last_loaded_at");
                    Instant publishedAt = readUtcInstant(rs, "published_at");
                    return new ScenarioSummary(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            rs.getLong("school_year_id"),
                            rs.getString("school_year_name"),
                            termId,
                            rs.getString("term_name"),
                            rs.getString("name"),
                            rs.getString("status"),
                            rs.getInt("section_count"),
                            rs.getInt("total_seats"),
                            rs.getInt("placed_count"),
                            rate,
                            loadedAt,
                            publishedAt);
                })
                .optional();
    }

    private static List<GridPeriodColumn> loadSchoolPeriods(JdbcClient jdbc, long schoolId) {
        return jdbc.sql("""
                        SELECT bp.id, bp.period_number, bp.code, bp.name, bp.sort_order
                        FROM dbo.bell_periods AS bp
                        JOIN dbo.bell_schedules AS bs ON bs.id = bp.bell_schedule_id
                        WHERE bs.school_id = ? AND bs.active = 1
                        ORDER BY bs.is_default DESC, bp.sort_order ASC, bp.period_number ASC, bp.id ASC
                        """)
                .param(schoolId)
                .query((rs, n) -> new GridPeriodColumn(
                        rs.getLong("id"),
                        rs.getInt("period_number"),
                        rs.getString("code"),
                        rs.getString("name"),
                        rs.getInt("sort_order")))
                .list();
    }

    private static void verifyPeriodBelongsToSchool(JdbcClient jdbc, long schoolId, long bellPeriodId) {
        int count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.bell_periods AS bp
                        JOIN dbo.bell_schedules AS bs ON bs.id = bp.bell_schedule_id
                        WHERE bp.id = ? AND bs.school_id = ? AND bs.active = 1
                        """)
                .params(bellPeriodId, schoolId)
                .query(Integer.class)
                .single();
        if (count == 0) {
            throw new IllegalArgumentException(
                    "Bell period " + bellPeriodId + " is not an active period at school " + schoolId);
        }
    }

    private static List<RawSection> loadRawSections(JdbcClient jdbc, long scenarioId) {
        return jdbc.sql("""
                        SELECT s.id, s.scenario_id, s.course_id, c.course_code, c.title AS course_title,
                               s.section_number, s.bell_period_id, bp.code AS period_code, bp.name AS period_name,
                               s.rotation_day_code, s.teacher_user_id, u.display_name AS teacher_name,
                               s.room, s.max_seats, s.is_locked, s.published_section_id,
                               (SELECT COUNT(*) FROM dbo.scenario_placements pl WHERE pl.scenario_section_id = s.id) AS placed_seats
                        FROM dbo.scenario_sections AS s
                        JOIN dbo.courses AS c ON c.id = s.course_id
                        JOIN dbo.bell_periods AS bp ON bp.id = s.bell_period_id
                        LEFT JOIN dbo.users AS u ON u.id = s.teacher_user_id
                        WHERE s.scenario_id = ?
                        ORDER BY bp.sort_order ASC, c.course_code ASC, s.section_number ASC, s.id ASC
                        """)
                .param(scenarioId)
                .query((rs, n) -> {
                    long tId = rs.getLong("teacher_user_id");
                    Long teacherId = rs.wasNull() ? null : tId;
                    long pubId = rs.getLong("published_section_id");
                    Long publishedSectionId = rs.wasNull() ? null : pubId;
                    return new RawSection(
                            rs.getLong("id"),
                            rs.getLong("scenario_id"),
                            rs.getLong("course_id"),
                            rs.getString("course_code"),
                            rs.getString("course_title"),
                            rs.getString("section_number"),
                            rs.getLong("bell_period_id"),
                            rs.getString("period_code"),
                            rs.getString("period_name"),
                            normalizeDay(rs.getString("rotation_day_code")),
                            teacherId,
                            rs.getString("teacher_name"),
                            rs.getString("room"),
                            rs.getInt("max_seats"),
                            rs.getInt("placed_seats"),
                            rs.getBoolean("is_locked"),
                            publishedSectionId);
                })
                .list();
    }

    private static List<RequestFact> loadRequestFacts(JdbcClient jdbc, long schoolId, long schoolYearId) {
        return jdbc.sql("""
                        SELECT cr.id, cr.student_id, cr.course_id, c.course_code, c.title, cr.priority
                        FROM dbo.course_requests AS cr
                        JOIN dbo.courses AS c ON c.id = cr.course_id
                        WHERE cr.school_id = ? AND cr.school_year_id = ?
                          AND cr.request_status COLLATE DATABASE_DEFAULT = N'active'
                        ORDER BY cr.student_id, cr.id
                        """)
                .params(schoolId, schoolYearId)
                .query((rs, n) -> new RequestFact(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        rs.getLong("course_id"),
                        rs.getString("course_code"),
                        rs.getString("title"),
                        rs.getString("priority")))
                .list();
    }

    private static List<PlacementAssignment> loadExistingPlacements(JdbcClient jdbc, long scenarioId) {
        return jdbc.sql("""
                        SELECT student_id, scenario_section_id, course_request_id
                        FROM dbo.scenario_placements
                        WHERE scenario_id = ?
                        ORDER BY id
                        """)
                .param(scenarioId)
                .query((rs, n) -> {
                    long reqId = rs.getLong("course_request_id");
                    Long courseRequestId = rs.wasNull() ? null : reqId;
                    return new PlacementAssignment(
                            rs.getLong("student_id"),
                            rs.getLong("scenario_section_id"),
                            courseRequestId);
                })
                .list();
    }

    private static List<String> loadRotationDayCodes(
            JdbcClient jdbc, long schoolId, long schoolYearId, List<RawSection> rawSections) {
        Set<String> codes = new LinkedHashSet<>();
        List<String> calendarCodes = jdbc.sql("""
                        SELECT DISTINCT day_code
                        FROM dbo.rotation_days
                        WHERE school_id = ? AND school_year_id = ? AND in_session = 1
                          AND day_code IS NOT NULL AND LEN(LTRIM(RTRIM(day_code))) > 0
                        ORDER BY day_code ASC
                        """)
                .params(schoolId, schoolYearId)
                .query(String.class)
                .list();
        for (String c : calendarCodes) {
            String norm = normalizeDay(c);
            if (norm != null) {
                codes.add(norm);
            }
        }
        for (RawSection s : rawSections) {
            if (s.rotationDayCode() != null) {
                codes.add(s.rotationDayCode());
            }
        }
        return List.copyOf(codes);
    }

    private static List<SlotCandidate> buildCandidateSlots(
            JdbcClient jdbc,
            long schoolId,
            long schoolYearId,
            List<GridPeriodColumn> periods,
            List<RawSection> rawSections) {
        List<SlotCandidate> slots = new ArrayList<>();
        boolean anyRotating = rawSections.stream().anyMatch(s -> s.rotationDayCode() != null);
        boolean anyDaily = rawSections.stream().anyMatch(s -> s.rotationDayCode() == null);
        List<String> dayCodes = anyRotating ? loadRotationDayCodes(jdbc, schoolId, schoolYearId, rawSections) : List.of();

        for (GridPeriodColumn p : periods) {
            if (!anyRotating || anyDaily) {
                slots.add(new SlotCandidate(p.bellPeriodId(), p.code(), null));
            }
            for (String day : dayCodes) {
                slots.add(new SlotCandidate(p.bellPeriodId(), p.code(), day));
            }
        }
        return slots;
    }

    private static List<TeacherOption> loadTeachers(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT DISTINCT u.id, u.display_name, u.email
                        FROM dbo.users AS u
                        JOIN dbo.user_role_assignments AS ura ON ura.user_id = u.id AND ura.active = 1
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        WHERE u.status COLLATE DATABASE_DEFAULT = N'active'
                          AND r.role_key COLLATE DATABASE_DEFAULT IN (N'teacher', N'school_admin', N'district_admin')
                        ORDER BY u.display_name, u.email
                        """)
                .query((rs, n) -> new TeacherOption(
                        rs.getLong("id"), rs.getString("display_name"), rs.getString("email")))
                .list();
    }

    private static List<SolverRunSummary> loadRecentSolverRuns(JdbcClient jdbc, long scenarioId, int limit) {
        return jdbc.sql("""
                        SELECT TOP (?) r.id, r.scenario_id, r.run_mode, r.sections_placed,
                               r.primary_placed, r.primary_total, r.placement_rate_pct, r.load_variance,
                               r.diagnostics_json, r.triggered_by_user_id, u.display_name AS triggered_by_name,
                               r.created_at
                        FROM dbo.scenario_solver_runs AS r
                        JOIN dbo.users AS u ON u.id = r.triggered_by_user_id
                        WHERE r.scenario_id = ?
                        ORDER BY r.created_at DESC, r.id DESC
                        """)
                .params(limit, scenarioId)
                .query((rs, n) -> new SolverRunSummary(
                        rs.getLong("id"),
                        rs.getLong("scenario_id"),
                        rs.getString("run_mode"),
                        rs.getInt("sections_placed"),
                        rs.getInt("primary_placed"),
                        rs.getInt("primary_total"),
                        rs.getBigDecimal("placement_rate_pct"),
                        rs.getBigDecimal("load_variance"),
                        rs.getString("diagnostics_json"),
                        rs.getLong("triggered_by_user_id"),
                        rs.getString("triggered_by_name"),
                        readUtcInstant(rs, "created_at")))
                .list();
    }

    private static Map<Long, List<String>> computeCollisionKinds(
            List<RawSection> sections, ConflictMatrixReport report) {
        Map<Long, Set<String>> kinds = new HashMap<>();

        // Teacher & room overlaps.
        for (int i = 0; i < sections.size(); i++) {
            RawSection a = sections.get(i);
            for (int j = i + 1; j < sections.size(); j++) {
                RawSection b = sections.get(j);
                if (!ConflictMatrixEngine.slotsOverlap(
                        a.bellPeriodId(), a.rotationDayCode(), b.bellPeriodId(), b.rotationDayCode())) {
                    continue;
                }
                if (a.teacherUserId() != null && a.teacherUserId().equals(b.teacherUserId())) {
                    kinds.computeIfAbsent(a.id(), k -> new LinkedHashSet<>()).add("teacher");
                    kinds.computeIfAbsent(b.id(), k -> new LinkedHashSet<>()).add("teacher");
                }
                String ra = normalizeRoom(a.room());
                String rb = normalizeRoom(b.room());
                if (ra != null && ra.equals(rb)) {
                    kinds.computeIfAbsent(a.id(), k -> new LinkedHashSet<>()).add("room");
                    kinds.computeIfAbsent(b.id(), k -> new LinkedHashSet<>()).add("room");
                }
            }
        }

        // Singleton pair hard collisions.
        Set<Long> collidingSingletonCourses = new LinkedHashSet<>();
        for (ConflictPair cp : report.conflicts()) {
            if (cp.hardSingletonCollision()) {
                collidingSingletonCourses.add(cp.courseAId());
                collidingSingletonCourses.add(cp.courseBId());
            }
        }
        if (!collidingSingletonCourses.isEmpty()) {
            for (RawSection s : sections) {
                if (collidingSingletonCourses.contains(s.courseId())) {
                    kinds.computeIfAbsent(s.id(), k -> new LinkedHashSet<>()).add("singleton_pair");
                }
            }
        }

        Map<Long, List<String>> out = new HashMap<>();
        for (var e : kinds.entrySet()) {
            out.put(e.getKey(), List.copyOf(e.getValue()));
        }
        return out;
    }

    private static List<GridTeacherLane> buildTeacherLanes(List<GridSectionCard> cards) {
        Map<Long, List<GridSectionCard>> byTeacher = new LinkedHashMap<>();
        Map<Long, String> nameById = new HashMap<>();
        List<GridSectionCard> unassigned = new ArrayList<>();

        for (GridSectionCard card : cards) {
            if (card.teacherUserId() == null) {
                unassigned.add(card);
            } else {
                byTeacher.computeIfAbsent(card.teacherUserId(), k -> new ArrayList<>()).add(card);
                nameById.putIfAbsent(
                        card.teacherUserId(),
                        card.teacherName() != null ? card.teacherName() : "Teacher #" + card.teacherUserId());
            }
        }

        List<GridTeacherLane> lanes = new ArrayList<>();
        byTeacher.entrySet().stream()
                .sorted(Comparator.comparing(e -> nameById.get(e.getKey()), String.CASE_INSENSITIVE_ORDER))
                .forEach(e -> lanes.add(new GridTeacherLane(e.getKey(), nameById.get(e.getKey()), e.getValue())));
        if (!unassigned.isEmpty()) {
            lanes.add(new GridTeacherLane(null, "Unassigned Teacher", unassigned));
        }
        return lanes;
    }

    private static List<GridRoomLane> buildRoomLanes(List<GridSectionCard> cards) {
        Map<String, List<GridSectionCard>> byRoom = new LinkedHashMap<>();
        Map<String, String> labelByNorm = new HashMap<>();
        List<GridSectionCard> unassigned = new ArrayList<>();

        for (GridSectionCard card : cards) {
            String norm = normalizeRoom(card.room());
            if (norm == null) {
                unassigned.add(card);
            } else {
                byRoom.computeIfAbsent(norm, k -> new ArrayList<>()).add(card);
                labelByNorm.putIfAbsent(norm, card.room().trim());
            }
        }

        List<GridRoomLane> lanes = new ArrayList<>();
        byRoom.entrySet().stream()
                .sorted(Comparator.comparing(e -> labelByNorm.get(e.getKey()), String.CASE_INSENSITIVE_ORDER))
                .forEach(e -> lanes.add(new GridRoomLane(labelByNorm.get(e.getKey()), e.getValue())));
        if (!unassigned.isEmpty()) {
            lanes.add(new GridRoomLane("Unassigned Room", unassigned));
        }
        return lanes;
    }

    @FunctionalInterface
    private interface TxCallback<T> {
        T run(Connection conn) throws SQLException;
    }

    private static <T> T inTransaction(Connection conn, TxCallback<T> work) throws SQLException {
        boolean prevAutoCommit = conn.getAutoCommit();
        if (prevAutoCommit) {
            conn.setAutoCommit(false);
        }
        try {
            T result = work.run(conn);
            if (prevAutoCommit) {
                conn.commit();
            }
            return result;
        } catch (Throwable t) {
            if (prevAutoCommit) {
                try {
                    conn.rollback();
                } catch (SQLException rb) {
                    t.addSuppressed(rb);
                }
            }
            if (t instanceof SQLException se) {
                throw se;
            }
            if (t instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException(t);
        } finally {
            if (prevAutoCommit) {
                conn.setAutoCommit(true);
            }
        }
    }

    private static void touchScenario(Connection conn, long scenarioId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE dbo.schedule_scenarios SET updated_at = SYSUTCDATETIME() WHERE id = ?")) {
            ps.setLong(1, scenarioId);
            ps.executeUpdate();
        }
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
                throw new SQLException("INSERT did not return SCOPE_IDENTITY()");
            }
            hasResult = ps.getMoreResults();
        }
    }

    private static Calendar utcCalendar() {
        return Calendar.getInstance(UTC);
    }

    private static Instant readUtcInstant(ResultSet rs, String column) throws SQLException {
        Timestamp ts = rs.getTimestamp(column, utcCalendar());
        return ts == null ? null : ts.toInstant();
    }

    private static void setNullableString(PreparedStatement ps, int idx, String value) throws SQLException {
        if (value == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, value);
        }
    }

    private static String normalizeDay(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String clean = raw.trim().toUpperCase(Locale.ROOT);
        return clean.length() > 16 ? clean.substring(0, 16) : clean;
    }

    private static String normalizeRoom(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    private static String trimToNull(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String t = raw.trim();
        if (t.isEmpty()) {
            return null;
        }
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }
}
