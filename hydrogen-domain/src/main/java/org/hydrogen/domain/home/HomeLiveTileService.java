package org.hydrogen.domain.home;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.home.HomeLiveTileModels.CatalogEntry;
import org.hydrogen.domain.home.HomeLiveTileModels.LiveTileBoard;
import org.hydrogen.domain.home.HomeLiveTileModels.LiveTileView;
import org.hydrogen.domain.home.HomeLiveTileModels.PinnedTileRow;
import org.hydrogen.domain.home.HomeLiveTileModels.StatusTone;
import org.hydrogen.domain.home.HomeLiveTileModels.TileCategory;
import org.hydrogen.domain.home.HomeLiveTileModels.TileKind;
import org.hydrogen.domain.home.HomeReach.PermissionScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Loads, evaluates, and mutates per-user modular Home Live Tiles ({@code dbo.user_home_tiles}, V048).
 *
 * <p>Every tile evaluator enforces role permissions and school-level {@link HomeReach} scoping, checks district
 * module enablement, and degrades defensively on missing/disabled tables so Home never throws 500. All writes flow
 * through {@link ActorContextConnection} so the SQL Server {@code dbo.record_changes} trigger captures the actor.
 */
@Component
public class HomeLiveTileService {

    private static final Logger log = LoggerFactory.getLogger(HomeLiveTileService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final int SQL_INVALID_OBJECT_NAME = 208;
    private static final int STARTER_LIMIT = 6;
    private static final int REPORT_CATALOG_LIMIT = 24;
    private static final int MAX_KEY_LENGTH = 120;

    private static final List<TileKind> BUILT_IN_PRIORITY = List.of(
            TileKind.CALENDAR_PROGRESS,
            TileKind.COVERAGE_TODAY,
            TileKind.DISMISSAL_TODAY,
            TileKind.SYSTEM_STATUS,
            TileKind.COMMS_HEALTH,
            TileKind.SPED_COMPLIANCE,
            TileKind.CAFETERIA_TODAY);

    private final HomeReachService reaches;
    private final Clock clock;

    @Autowired
    public HomeLiveTileService(
            HomeReachService reaches,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        this(reaches, Clock.system(ZoneId.of(timeZone)));
    }

    public HomeLiveTileService(HomeReachService reaches, Clock clock) {
        this.reaches = Objects.requireNonNull(reaches, "reaches");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Loads the complete live tile board (rendered tiles + picker catalog) for the signed-in user. */
    public LiveTileBoard loadBoard(DataSource ds, HomeReach reach) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Map<String, Boolean> modules = loadModuleFlags(ds);
        List<PinnedTileRow> pinnedRows = loadPinnedRows(ds, reach.userId());
        boolean customized = !pinnedRows.isEmpty();

        List<LiveTileView> tiles = evaluateTiles(ds, reach, modules, pinnedRows);
        Set<String> activePairs = new HashSet<>();
        for (LiveTileView tile : tiles) {
            activePairs.add(pairKey(tile.tileKind(), tile.tileKey()));
        }
        List<CatalogEntry> catalog = buildCatalog(ds, reach, modules, activePairs);
        boolean canCreateAiReport = reach.hasPermission("data.query") && isModuleEnabled(modules, "data_workspace");
        return new LiveTileBoard(tiles, catalog, customized, canCreateAiReport);
    }

    /** Loads evaluated live tiles for {@code reach}, computing a smart starter set when the user has 0 saved rows. */
    public List<LiveTileView> loadTilesForUser(DataSource ds, HomeReach reach) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Map<String, Boolean> modules = loadModuleFlags(ds);
        List<PinnedTileRow> pinnedRows = loadPinnedRows(ds, reach.userId());
        return evaluateTiles(ds, reach, modules, pinnedRows);
    }

    /** Lists all permitted built-in tiles and visible saved reports that {@code reach} can pin to Home. */
    public List<CatalogEntry> availableCatalog(DataSource ds, HomeReach reach) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Map<String, Boolean> modules = loadModuleFlags(ds);
        List<PinnedTileRow> pinnedRows = loadPinnedRows(ds, reach.userId());
        Set<String> activePairs = new HashSet<>();
        if (pinnedRows.isEmpty()) {
            for (LiveTileView starter : buildStarterTiles(ds, reach, modules)) {
                activePairs.add(pairKey(starter.tileKind(), starter.tileKey()));
            }
        } else {
            for (PinnedTileRow row : pinnedRows) {
                activePairs.add(pairKey(row.tileKind(), row.tileKey()));
            }
        }
        return buildCatalog(ds, reach, modules, activePairs);
    }

    /**
     * Adds a tile to the user's Home board. On the user's first customization (0 persisted rows), materializes the
     * permission-gated starter set first so their board grows naturally rather than replacing everything with one tile.
     * Idempotent when the same {@code (tileKind, tileKey)} is already pinned.
     */
    public long addTile(DataSource ds, HomeReach reach, String rawKind, String rawKey, int sizeSpan) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        TileKind kind = TileKind.fromKey(rawKind)
                .orElseThrow(() -> new IllegalArgumentException("Unsupported tile kind: " + rawKind));
        Map<String, Boolean> modules = loadModuleFlags(ds);
        if (!isPermitted(reach, modules, kind)) {
            throw new SecurityException("Not permitted to pin tile kind: " + kind.key());
        }

        String normalizedKey = normalizeTileKey(kind, rawKey);
        if (kind == TileKind.SAVED_REPORT) {
            long reportId = parseReportId(normalizedKey)
                    .orElseThrow(() -> new IllegalArgumentException("Invalid report identifier."));
            if (!isReportVisible(ds, reach.userId(), reportId)) {
                throw new SecurityException("Report is unavailable for this user.");
            }
            normalizedKey = Long.toString(reportId);
        }
        int normalizedSpan = sizeSpan == 2 ? 2 : 1;

        List<StarterSpec> starters = starterSpecsForMaterialization(ds, reach, modules);
        final String targetKind = kind.key();
        final String targetKey = normalizedKey;

        try {
            return new ActorContextConnection(ds).callAs(reach.userId(), conn -> {
                materializeIfEmpty(conn, reach.userId(), starters);
                Long existingId = findTileId(conn, reach.userId(), targetKind, targetKey);
                if (existingId != null) {
                    return existingId;
                }
                int nextSort = nextSortOrder(conn, reach.userId());
                return insertTileRow(conn, reach.userId(), targetKind, targetKey, null, normalizedSpan, nextSort);
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Unable to add Home live tile", e);
        }
    }

    /** Idempotently pins a visible saved or AI-created report ({@code dbo.custom_reports.id}) to Home. */
    public long pinSavedReport(DataSource ds, HomeReach reach, long reportId) {
        if (reportId <= 0) {
            throw new IllegalArgumentException("Report id must be positive.");
        }
        return addTile(ds, reach, TileKind.SAVED_REPORT.key(), Long.toString(reportId), 1);
    }

    /** Removes one pinned tile belonging to {@code reach.userId()}. */
    public boolean removeTile(DataSource ds, HomeReach reach, long tileId) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        if (tileId <= 0) {
            return false;
        }
        try {
            return new ActorContextConnection(ds).callAs(reach.userId(), conn -> {
                int deleted;
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM dbo.user_home_tiles WHERE id = ? AND user_id = ?")) {
                    ps.setLong(1, tileId);
                    ps.setLong(2, reach.userId());
                    deleted = ps.executeUpdate();
                }
                if (deleted > 0) {
                    renormalizeSortOrder(conn, reach.userId());
                }
                return deleted > 0;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Unable to remove Home live tile", e);
        }
    }

    /** Moves a pinned tile one slot {@code up} (earlier) or {@code down} (later). */
    public boolean moveTile(DataSource ds, HomeReach reach, long tileId, String direction) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        if (tileId <= 0 || direction == null) {
            return false;
        }
        String dir = direction.trim().toLowerCase(Locale.ROOT);
        int delta = switch (dir) {
            case "up", "left", "prev" -> -1;
            case "down", "right", "next" -> 1;
            default -> 0;
        };
        if (delta == 0) {
            return false;
        }

        try {
            return new ActorContextConnection(ds).callAs(reach.userId(), conn -> {
                List<PinnedTileRow> rows = selectPinnedRows(conn, reach.userId());
                int idx = -1;
                for (int i = 0; i < rows.size(); i++) {
                    if (rows.get(i).id() == tileId) {
                        idx = i;
                        break;
                    }
                }
                if (idx < 0) {
                    return false;
                }
                int swapIdx = idx + delta;
                if (swapIdx < 0 || swapIdx >= rows.size()) {
                    return false;
                }
                List<PinnedTileRow> reordered = new ArrayList<>(rows);
                PinnedTileRow moving = reordered.get(idx);
                reordered.set(idx, reordered.get(swapIdx));
                reordered.set(swapIdx, moving);
                writeSortOrders(conn, reach.userId(), reordered);
                return true;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Unable to reorder Home live tiles", e);
        }
    }

    /** Toggles a pinned tile's column span between {@code 1} (standard) and {@code 2} (wide). */
    public boolean toggleSize(DataSource ds, HomeReach reach, long tileId) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        if (tileId <= 0) {
            return false;
        }
        try {
            return new ActorContextConnection(ds).callAs(reach.userId(), conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.user_home_tiles
                           SET size_span = CASE WHEN size_span = 2 THEN 1 ELSE 2 END,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ? AND user_id = ?
                        """)) {
                    ps.setLong(1, tileId);
                    ps.setLong(2, reach.userId());
                    return ps.executeUpdate() > 0;
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Unable to resize Home live tile", e);
        }
    }

    /** Convenience overload computing {@link HomeReach} from {@code userId}. */
    public LiveTileBoard loadBoard(DataSource ds, long userId) {
        return loadBoard(ds, reaches.reachOf(ds, userId));
    }

    // ---- Evaluation & starter selection -------------------------------------------------------------------

    private List<LiveTileView> evaluateTiles(
            DataSource ds, HomeReach reach, Map<String, Boolean> modules, List<PinnedTileRow> pinnedRows) {
        if (pinnedRows.isEmpty()) {
            return buildStarterTiles(ds, reach, modules);
        }
        List<LiveTileView> out = new ArrayList<>(pinnedRows.size());
        for (PinnedTileRow row : pinnedRows) {
            Optional<TileKind> kindOpt = TileKind.fromKey(row.tileKind());
            if (kindOpt.isEmpty()) {
                continue;
            }
            TileKind kind = kindOpt.get();
            if (!isPermitted(reach, modules, kind)) {
                continue;
            }
            LiveTileView tile = evaluateSingle(
                    ds, reach, modules, kind, row.tileKey(), row.titleOverride(), row.sizeSpan(), row.id(), true);
            if (tile != null) {
                out.add(tile);
            }
        }
        return List.copyOf(out);
    }

    private List<LiveTileView> buildStarterTiles(
            DataSource ds, HomeReach reach, Map<String, Boolean> modules) {
        List<LiveTileView> out = new ArrayList<>();
        for (TileKind kind : BUILT_IN_PRIORITY) {
            if (out.size() >= STARTER_LIMIT) {
                break;
            }
            if (!isPermitted(reach, modules, kind)) {
                continue;
            }
            LiveTileView tile = evaluateSingle(
                    ds, reach, modules, kind, HomeLiveTileModels.DEFAULT_TILE_KEY, null, kind.defaultSpan(), null, false);
            if (tile != null) {
                out.add(tile);
            }
        }
        if (out.size() < STARTER_LIMIT && isPermitted(reach, modules, TileKind.SAVED_REPORT)) {
            int remaining = Math.min(2, STARTER_LIMIT - out.size());
            for (SavedReportSummary report : listVisibleReports(ds, reach.userId(), remaining)) {
                LiveTileView tile = evaluateSavedReport(
                        ds, reach, report.id(), null, 1, null, false);
                if (tile != null) {
                    out.add(tile);
                }
            }
        }
        return List.copyOf(out);
    }

    private record StarterSpec(String tileKind, String tileKey, int sizeSpan) {}

    private List<StarterSpec> starterSpecsForMaterialization(
            DataSource ds, HomeReach reach, Map<String, Boolean> modules) {
        List<StarterSpec> specs = new ArrayList<>();
        for (TileKind kind : BUILT_IN_PRIORITY) {
            if (specs.size() >= STARTER_LIMIT) {
                break;
            }
            if (isPermitted(reach, modules, kind)) {
                specs.add(new StarterSpec(kind.key(), HomeLiveTileModels.DEFAULT_TILE_KEY, kind.defaultSpan()));
            }
        }
        if (specs.size() < STARTER_LIMIT && isPermitted(reach, modules, TileKind.SAVED_REPORT)) {
            int remaining = Math.min(2, STARTER_LIMIT - specs.size());
            for (SavedReportSummary report : listVisibleReports(ds, reach.userId(), remaining)) {
                specs.add(new StarterSpec(TileKind.SAVED_REPORT.key(), Long.toString(report.id()), 1));
            }
        }
        return specs;
    }

    private List<CatalogEntry> buildCatalog(
            DataSource ds, HomeReach reach, Map<String, Boolean> modules, Set<String> activePairs) {
        List<CatalogEntry> catalog = new ArrayList<>();
        for (TileKind kind : BUILT_IN_PRIORITY) {
            if (!isPermitted(reach, modules, kind)) {
                continue;
            }
            boolean pinned = activePairs.contains(pairKey(kind.key(), HomeLiveTileModels.DEFAULT_TILE_KEY));
            catalog.add(new CatalogEntry(
                    kind.key(),
                    HomeLiveTileModels.DEFAULT_TILE_KEY,
                    kind.defaultTitle(),
                    kind.description(),
                    kind.category(),
                    kind.icon(),
                    kind.defaultSpan(),
                    pinned));
        }
        if (isPermitted(reach, modules, TileKind.SAVED_REPORT)) {
            for (SavedReportSummary report : listVisibleReports(ds, reach.userId(), REPORT_CATALOG_LIMIT)) {
                String key = Long.toString(report.id());
                boolean pinned = activePairs.contains(pairKey(TileKind.SAVED_REPORT.key(), key));
                String desc = report.description() != null && !report.description().isBlank()
                        ? truncate(report.description().trim(), 96)
                        : (report.sharedWithDistrict() ? "Shared district report" : "Personal saved report");
                catalog.add(new CatalogEntry(
                        TileKind.SAVED_REPORT.key(),
                        key,
                        report.title(),
                        desc,
                        TileCategory.REPORT,
                        TileKind.SAVED_REPORT.icon(),
                        1,
                        pinned));
            }
        }
        return List.copyOf(catalog);
    }

    private LiveTileView evaluateSingle(
            DataSource ds,
            HomeReach reach,
            Map<String, Boolean> modules,
            TileKind kind,
            String tileKey,
            String titleOverride,
            int sizeSpan,
            Long id,
            boolean pinned) {
        try {
            return switch (kind) {
                case SYSTEM_STATUS -> evaluateSystemStatus(ds, titleOverride, sizeSpan, id, pinned);
                case CALENDAR_PROGRESS -> evaluateCalendarProgress(ds, titleOverride, sizeSpan, id, pinned);
                case COVERAGE_TODAY -> evaluateCoverageToday(ds, reach, titleOverride, sizeSpan, id, pinned);
                case DISMISSAL_TODAY -> evaluateDismissalToday(ds, reach, titleOverride, sizeSpan, id, pinned);
                case CAFETERIA_TODAY -> evaluateCafeteriaToday(ds, reach, titleOverride, sizeSpan, id, pinned);
                case SPED_COMPLIANCE -> evaluateSpedCompliance(ds, reach, titleOverride, sizeSpan, id, pinned);
                case COMMS_HEALTH -> evaluateCommsHealth(ds, titleOverride, sizeSpan, id, pinned);
                case SAVED_REPORT -> {
                    Optional<Long> reportId = parseReportId(tileKey);
                    if (reportId.isEmpty()) {
                        yield null;
                    }
                    yield evaluateSavedReport(ds, reach, reportId.get(), titleOverride, sizeSpan, id, pinned);
                }
            };
        } catch (Exception e) {
            log.debug("Live tile {} ({}) degraded gracefully: {}", kind.key(), tileKey, e.getMessage());
            return new LiveTileView(
                    id,
                    kind.key(),
                    tileKey,
                    effectiveTitle(titleOverride, kind.defaultTitle()),
                    kind.category(),
                    "Unavailable",
                    "Data source not yet initialized",
                    StatusTone.NEUTRAL,
                    kind.defaultHref(),
                    sizeSpan,
                    kind.icon(),
                    pinned);
        }
    }

    // ---- Individual live tile evaluators ------------------------------------------------------------------

    private LiveTileView evaluateSystemStatus(
            DataSource ds, String titleOverride, int sizeSpan, Long id, boolean pinned) {
        JdbcClient jdbc = JdbcClient.create(ds);
        int[] connCounts = jdbc.sql("""
                SELECT
                    COALESCE(SUM(CASE WHEN status <> N'disabled' THEN 1 ELSE 0 END), 0) AS active_count,
                    COALESCE(SUM(CASE WHEN status = N'connected' AND (last_health_ok IS NULL OR last_health_ok = 1) THEN 1 ELSE 0 END), 0) AS healthy_count,
                    COALESCE(SUM(CASE WHEN status = N'attention' OR last_health_ok = 0 THEN 1 ELSE 0 END), 0) AS attention_count
                FROM dbo.integration_connections
                """)
                .query((rs, n) -> new int[] {
                        rs.getInt("active_count"), rs.getInt("healthy_count"), rs.getInt("attention_count")
                })
                .single();

        int[] issueCounts = jdbc.sql("""
                SELECT
                    COUNT(*) AS open_issues,
                    COALESCE(SUM(CASE WHEN severity = N'critical' THEN 1 ELSE 0 END), 0) AS critical_issues
                FROM dbo.integration_attention_items
                WHERE resolved_at IS NULL
                """)
                .query((rs, n) -> new int[] {rs.getInt("open_issues"), rs.getInt("critical_issues")})
                .single();

        int active = connCounts[0];
        int healthy = connCounts[1];
        int attention = connCounts[2];
        int openIssues = issueCounts[0];
        int criticalIssues = issueCounts[1];

        String primary;
        String secondary;
        StatusTone tone;
        if (active == 0) {
            primary = "0 active";
            secondary = "No external connections configured";
            tone = StatusTone.NEUTRAL;
        } else if (criticalIssues > 0 || attention > 0) {
            int degraded = Math.max(openIssues, attention);
            primary = degraded + (degraded == 1 ? " needs attention" : " need attention");
            secondary = healthy + " of " + active + " healthy";
            tone = criticalIssues > 0 ? StatusTone.ALERT : StatusTone.WARN;
        } else if (openIssues > 0) {
            primary = openIssues + (openIssues == 1 ? " sync warning" : " sync warnings");
            secondary = healthy + " of " + active + " healthy";
            tone = StatusTone.WARN;
        } else {
            primary = healthy + " / " + active + " Healthy";
            secondary = "All connected services operational";
            tone = StatusTone.OK;
        }

        return new LiveTileView(
                id,
                TileKind.SYSTEM_STATUS.key(),
                HomeLiveTileModels.DEFAULT_TILE_KEY,
                effectiveTitle(titleOverride, TileKind.SYSTEM_STATUS.defaultTitle()),
                TileKind.SYSTEM_STATUS.category(),
                primary,
                secondary,
                tone,
                TileKind.SYSTEM_STATUS.defaultHref(),
                sizeSpan,
                TileKind.SYSTEM_STATUS.icon(),
                pinned);
    }

    private LiveTileView evaluateCalendarProgress(
            DataSource ds, String titleOverride, int sizeSpan, Long id, boolean pinned) {
        JdbcClient jdbc = JdbcClient.create(ds);
        LocalDate today = LocalDate.now(clock);

        Optional<SchoolYearInfo> yearOpt = jdbc.sql("""
                SELECT TOP (1) id, name, starts_on, ends_on
                FROM dbo.school_years
                WHERE is_current = 1
                ORDER BY id DESC
                """)
                .query((rs, n) -> new SchoolYearInfo(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getDate("starts_on") == null ? null : rs.getDate("starts_on").toLocalDate(),
                        rs.getDate("ends_on") == null ? null : rs.getDate("ends_on").toLocalDate()))
                .optional();

        if (yearOpt.isEmpty()) {
            return new LiveTileView(
                    id,
                    TileKind.CALENDAR_PROGRESS.key(),
                    HomeLiveTileModels.DEFAULT_TILE_KEY,
                    effectiveTitle(titleOverride, TileKind.CALENDAR_PROGRESS.defaultTitle()),
                    TileKind.CALENDAR_PROGRESS.category(),
                    "No active year",
                    "Configure a current school year",
                    StatusTone.WARN,
                    TileKind.CALENDAR_PROGRESS.defaultHref(),
                    sizeSpan,
                    TileKind.CALENDAR_PROGRESS.icon(),
                    pinned);
        }

        SchoolYearInfo sy = yearOpt.get();
        int[] policy = loadCalendarPolicy(jdbc);
        int reqDays = policy[0];
        int maxForgiven = policy[1];

        int[] counts = jdbc.sql("""
                SELECT
                    COALESCE(SUM(CASE WHEN calendar_date <= :today
                        AND day_type IN (N'instructional', N'half_day', N'count_day', N'delayed_start',
                                         N'early_release_weather', N'pd_counted', N'forgiven_weather', N'forgiven_waiver')
                        THEN 1 ELSE 0 END), 0) AS completed_days,
                    COALESCE(SUM(CASE WHEN day_type IN (N'instructional', N'half_day', N'count_day', N'delayed_start',
                                         N'early_release_weather', N'pd_counted', N'forgiven_weather', N'forgiven_waiver')
                        THEN 1 ELSE 0 END), 0) AS planned_days,
                    COALESCE(SUM(CASE WHEN day_type IN (N'forgiven_weather', N'forgiven_waiver')
                        THEN 1 ELSE 0 END), 0) AS forgiven_days
                FROM dbo.calendar_days
                WHERE school_year_id = :sy AND school_id IS NULL
                """)
                .param("today", today)
                .param("sy", sy.id())
                .query((rs, n) -> new int[] {
                        rs.getInt("completed_days"), rs.getInt("planned_days"), rs.getInt("forgiven_days")
                })
                .single();

        int completed = counts[0];
        int planned = counts[1];
        int forgiven = counts[2];

        String primary;
        String secondary;
        StatusTone tone;
        if (planned == 0 && sy.startsOn() != null && sy.endsOn() != null) {
            int weekdayElapsed = countWeekdaysBetween(sy.startsOn(), today.isBefore(sy.endsOn()) ? today : sy.endsOn());
            primary = weekdayElapsed + " / " + reqDays + " days";
            secondary = sy.name() + " · estimated from term dates";
            tone = StatusTone.NEUTRAL;
        } else {
            primary = completed + " / " + reqDays + " days";
            if (forgiven > maxForgiven) {
                secondary = sy.name() + " · " + forgiven + " weather/waiver days (limit " + maxForgiven + ")";
                tone = StatusTone.WARN;
            } else if (planned > 0 && planned < reqDays) {
                secondary = sy.name() + " · " + planned + " scheduled (below " + reqDays + ")";
                tone = StatusTone.WARN;
            } else {
                secondary = sy.name() + " · " + forgiven + " forgiven " + (forgiven == 1 ? "day" : "days");
                tone = StatusTone.OK;
            }
        }

        return new LiveTileView(
                id,
                TileKind.CALENDAR_PROGRESS.key(),
                HomeLiveTileModels.DEFAULT_TILE_KEY,
                effectiveTitle(titleOverride, TileKind.CALENDAR_PROGRESS.defaultTitle()),
                TileKind.CALENDAR_PROGRESS.category(),
                primary,
                secondary,
                tone,
                TileKind.CALENDAR_PROGRESS.defaultHref(),
                sizeSpan,
                TileKind.CALENDAR_PROGRESS.icon(),
                pinned);
    }

    private int[] loadCalendarPolicy(JdbcClient jdbc) {
        try {
            return jdbc.sql("""
                    SELECT required_instructional_days, max_forgiven_days
                    FROM dbo.district_calendar_policies
                    WHERE id = 1
                    """)
                    .query((rs, n) -> new int[] {rs.getInt(1), rs.getInt(2)})
                    .optional()
                    .orElse(new int[] {180, 6});
        } catch (Exception ignored) {
            return new int[] {180, 6};
        }
    }

    private LiveTileView evaluateCoverageToday(
            DataSource ds, HomeReach reach, String titleOverride, int sizeSpan, Long id, boolean pinned) {
        PermissionScope scope = unionScopes(
                reach.permissionScope("substitutes.desk"),
                reach.permissionScope("substitutes.assign_coverage"));
        LocalDate today = LocalDate.now(clock);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("today", today);
        String schoolClause = scopeClause("school_id", scope, "subSchools", params);

        int[] counts = HomeSql.bind(JdbcClient.create(ds), """
                SELECT
                    COUNT(*) AS total_today,
                    COALESCE(SUM(CASE WHEN coverage_tier <> N'unfilled' THEN 1 ELSE 0 END), 0) AS covered_today,
                    COALESCE(SUM(CASE WHEN coverage_tier = N'unfilled' THEN 1 ELSE 0 END), 0) AS unfilled_today
                FROM dbo.substitute_assignments
                WHERE status = N'active'
                  AND starts_on <= :today
                  AND ends_on >= :today
                  AND\s""" + schoolClause, params)
                .query((rs, n) -> new int[] {
                        rs.getInt("total_today"), rs.getInt("covered_today"), rs.getInt("unfilled_today")
                })
                .single();

        int total = counts[0];
        int covered = counts[1];
        int unfilled = counts[2];

        String primary;
        String secondary;
        StatusTone tone;
        if (total == 0) {
            primary = "0 absences";
            secondary = "No active coverage requests today";
            tone = StatusTone.OK;
        } else if (unfilled > 0) {
            primary = covered + " / " + total + " covered";
            secondary = unfilled + (unfilled == 1 ? " unfilled assignment today" : " unfilled assignments today");
            tone = unfilled >= 3 ? StatusTone.ALERT : StatusTone.WARN;
        } else {
            primary = covered + " / " + total + " covered";
            secondary = "All reported teacher absences filled";
            tone = StatusTone.OK;
        }

        return new LiveTileView(
                id,
                TileKind.COVERAGE_TODAY.key(),
                HomeLiveTileModels.DEFAULT_TILE_KEY,
                effectiveTitle(titleOverride, TileKind.COVERAGE_TODAY.defaultTitle()),
                TileKind.COVERAGE_TODAY.category(),
                primary,
                secondary,
                tone,
                TileKind.COVERAGE_TODAY.defaultHref(),
                sizeSpan,
                TileKind.COVERAGE_TODAY.icon(),
                pinned);
    }

    private LiveTileView evaluateDismissalToday(
            DataSource ds, HomeReach reach, String titleOverride, int sizeSpan, Long id, boolean pinned) {
        PermissionScope scope = reach.permissionScope("transportation.dismissal_desk");
        LocalDate today = LocalDate.now(clock);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("today", today);
        String schoolClause = scopeClause("school_id", scope, "dismSchools", params);

        int[] counts = HomeSql.bind(JdbcClient.create(ds), """
                SELECT
                    COALESCE(SUM(CASE WHEN status = N'pending' THEN 1 ELSE 0 END), 0) AS pending_count,
                    COALESCE(SUM(CASE WHEN status = N'approved' THEN 1 ELSE 0 END), 0) AS approved_count
                FROM dbo.transport_daily_dismissal_exceptions
                WHERE exception_date = :today
                  AND status IN (N'pending', N'approved')
                  AND\s""" + schoolClause, params)
                .query((rs, n) -> new int[] {rs.getInt("pending_count"), rs.getInt("approved_count")})
                .single();

        int pending = counts[0];
        int approved = counts[1];

        String primary;
        String secondary;
        StatusTone tone;
        if (pending > 0) {
            primary = pending + " pending";
            secondary = approved + " approved changes for today";
            tone = StatusTone.WARN;
        } else if (approved > 0) {
            primary = approved + " approved";
            secondary = "All same-day dismissal requests reviewed";
            tone = StatusTone.OK;
        } else {
            primary = "0 changes";
            secondary = "Standard dismissal schedule today";
            tone = StatusTone.NEUTRAL;
        }

        return new LiveTileView(
                id,
                TileKind.DISMISSAL_TODAY.key(),
                HomeLiveTileModels.DEFAULT_TILE_KEY,
                effectiveTitle(titleOverride, TileKind.DISMISSAL_TODAY.defaultTitle()),
                TileKind.DISMISSAL_TODAY.category(),
                primary,
                secondary,
                tone,
                TileKind.DISMISSAL_TODAY.defaultHref(),
                sizeSpan,
                TileKind.DISMISSAL_TODAY.icon(),
                pinned);
    }

    private LiveTileView evaluateCafeteriaToday(
            DataSource ds, HomeReach reach, String titleOverride, int sizeSpan, Long id, boolean pinned) {
        PermissionScope scope = unionScopes(
                reach.permissionScope("cafeteria.desk"),
                reach.permissionScope("cafeteria.pos_operate"),
                reach.permissionScope("cafeteria.accounts_view"));
        LocalDate today = LocalDate.now(clock);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("today", today);
        String schoolClause = scopeClause("school_id", scope, "cafSchools", params);
        JdbcClient jdbc = JdbcClient.create(ds);

        int meals = HomeSql.bind(jdbc, """
                SELECT COUNT(*)
                FROM dbo.cafeteria_pos_sales
                WHERE service_date = :today
                  AND status = N'completed'
                  AND\s""" + schoolClause, params)
                .query(Integer.class).single();

        int openShifts = HomeSql.bind(jdbc, """
                SELECT COUNT(*)
                FROM dbo.cafeteria_pos_shifts
                WHERE service_date = :today
                  AND status = N'open'
                  AND\s""" + schoolClause, params)
                .query(Integer.class).single();

        int conflicts = HomeSql.bind(jdbc, """
                SELECT COUNT(*)
                FROM dbo.cafeteria_sync_conflicts
                WHERE status = N'open'
                  AND\s""" + schoolClause, params)
                .query(Integer.class).single();

        String primary = meals + (meals == 1 ? " meal" : " meals");
        String secondary;
        StatusTone tone;
        if (conflicts > 0) {
            secondary = openShifts + " open " + (openShifts == 1 ? "shift" : "shifts")
                    + " · " + conflicts + (conflicts == 1 ? " sync conflict" : " sync conflicts");
            tone = StatusTone.ALERT;
        } else if (meals > 0 || openShifts > 0) {
            secondary = openShifts + " open " + (openShifts == 1 ? "shift" : "shifts") + " · 0 sync conflicts";
            tone = StatusTone.OK;
        } else {
            secondary = "No POS serving shifts opened today";
            tone = StatusTone.NEUTRAL;
        }

        return new LiveTileView(
                id,
                TileKind.CAFETERIA_TODAY.key(),
                HomeLiveTileModels.DEFAULT_TILE_KEY,
                effectiveTitle(titleOverride, TileKind.CAFETERIA_TODAY.defaultTitle()),
                TileKind.CAFETERIA_TODAY.category(),
                primary,
                secondary,
                tone,
                TileKind.CAFETERIA_TODAY.defaultHref(),
                sizeSpan,
                TileKind.CAFETERIA_TODAY.icon(),
                pinned);
    }

    private LiveTileView evaluateSpedCompliance(
            DataSource ds, HomeReach reach, String titleOverride, int sizeSpan, Long id, boolean pinned) {
        PermissionScope scope = unionScopes(
                reach.permissionScope("sped.referrals_manage"),
                reach.permissionScope("sped.evaluations_manage"),
                reach.permissionScope("sped.compliance_notices"),
                reach.permissionScope("sped.desk"),
                reach.permissionScope("sped.view_plans"),
                reach.permissionScope("sped.manage_iep"),
                reach.permissionScope("sped.manage_504"));
        LocalDate today = LocalDate.now(clock);
        LocalDate soon = today.plusDays(14);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("today", today);
        params.put("soon", soon);
        String schoolClause = scopeClause("school_id", scope, "spedSchools", params);
        JdbcClient jdbc = JdbcClient.create(ds);

        int[] refCounts = HomeSql.bind(jdbc, """
                SELECT
                    COUNT(*) AS open_cnt,
                    COALESCE(SUM(CASE WHEN response_due_on < :today THEN 1 ELSE 0 END), 0) AS overdue_cnt,
                    COALESCE(SUM(CASE WHEN response_due_on >= :today AND response_due_on <= :soon THEN 1 ELSE 0 END), 0) AS soon_cnt
                FROM dbo.sped_referrals
                WHERE status NOT IN (N'completed', N'declined_pwn_issued', N'withdrawn')
                  AND\s""" + schoolClause, params)
                .query((rs, n) -> new int[] {rs.getInt(1), rs.getInt(2), rs.getInt(3)})
                .single();

        int[] evalCounts = HomeSql.bind(jdbc, """
                SELECT
                    COUNT(*) AS open_cnt,
                    COALESCE(SUM(CASE WHEN COALESCE(mutually_extended_due_on, statutory_due_on) < :today THEN 1 ELSE 0 END), 0) AS overdue_cnt,
                    COALESCE(SUM(CASE WHEN COALESCE(mutually_extended_due_on, statutory_due_on) >= :today
                                       AND COALESCE(mutually_extended_due_on, statutory_due_on) <= :soon THEN 1 ELSE 0 END), 0) AS soon_cnt
                FROM dbo.sped_evaluations
                WHERE status NOT IN (N'eligibility_finalized', N'cancelled')
                  AND\s""" + schoolClause, params)
                .query((rs, n) -> new int[] {rs.getInt(1), rs.getInt(2), rs.getInt(3)})
                .single();

        int openTotal = refCounts[0] + evalCounts[0];
        int overdue = refCounts[1] + evalCounts[1];
        int dueSoon = refCounts[2] + evalCounts[2];

        String href = (reach.hasPermission("sped.referrals_manage")
                || reach.hasPermission("sped.evaluations_manage")
                || reach.hasPermission("sped.compliance_notices"))
                ? "/sped/compliance"
                : "/sped";

        String primary;
        String secondary;
        StatusTone tone;
        if (overdue > 0) {
            primary = overdue + " overdue";
            secondary = openTotal + " open cases · " + dueSoon + " due in 14 days";
            tone = StatusTone.ALERT;
        } else if (dueSoon > 0) {
            primary = dueSoon + " due soon";
            secondary = openTotal + " open referrals & evaluations · 0 overdue";
            tone = StatusTone.WARN;
        } else if (openTotal > 0) {
            primary = openTotal + " on track";
            secondary = "All active evaluation clocks within timeline";
            tone = StatusTone.OK;
        } else {
            primary = "All clear";
            secondary = "No open referrals or evaluations";
            tone = StatusTone.NEUTRAL;
        }

        return new LiveTileView(
                id,
                TileKind.SPED_COMPLIANCE.key(),
                HomeLiveTileModels.DEFAULT_TILE_KEY,
                effectiveTitle(titleOverride, TileKind.SPED_COMPLIANCE.defaultTitle()),
                TileKind.SPED_COMPLIANCE.category(),
                primary,
                secondary,
                tone,
                href,
                sizeSpan,
                TileKind.SPED_COMPLIANCE.icon(),
                pinned);
    }

    private LiveTileView evaluateCommsHealth(
            DataSource ds, String titleOverride, int sizeSpan, Long id, boolean pinned) {
        JdbcClient jdbc = JdbcClient.create(ds);
        int[] providers = jdbc.sql("""
                SELECT
                    COALESCE(SUM(CASE WHEN enabled = 1 THEN 1 ELSE 0 END), 0) AS enabled_count,
                    COALESCE(SUM(CASE WHEN enabled = 1 AND last_test_status = N'failed' THEN 1 ELSE 0 END), 0) AS failed_test_count
                FROM dbo.comms_provider_configs
                """)
                .query((rs, n) -> new int[] {rs.getInt("enabled_count"), rs.getInt("failed_test_count")})
                .single();

        int[] events = jdbc.sql("""
                SELECT
                    COALESCE(SUM(CASE WHEN status IN (N'sent', N'delivered') THEN 1 ELSE 0 END), 0) AS delivered_24h,
                    COALESCE(SUM(CASE WHEN status IN (N'failed', N'bounced') THEN 1 ELSE 0 END), 0) AS failed_24h
                FROM dbo.comms_delivery_events
                WHERE created_at >= DATEADD(HOUR, -24, SYSUTCDATETIME())
                """)
                .query((rs, n) -> new int[] {rs.getInt("delivered_24h"), rs.getInt("failed_24h")})
                .single();

        int enabled = providers[0];
        int failedTest = providers[1];
        int delivered24h = events[0];
        int failed24h = events[1];
        int attempted24h = delivered24h + failed24h;

        String primary;
        String secondary;
        StatusTone tone;
        if (enabled == 0 && attempted24h == 0) {
            primary = "Not configured";
            secondary = "Configure SMTP email or SMS relay";
            tone = StatusTone.NEUTRAL;
        } else if (failedTest > 0) {
            primary = "Relay check";
            secondary = failedTest + (failedTest == 1 ? " provider test failed" : " provider tests failed");
            tone = StatusTone.ALERT;
        } else if (attempted24h > 0) {
            int pct = (int) Math.round(100.0 * delivered24h / attempted24h);
            primary = pct + "% delivered";
            secondary = delivered24h + " sent · " + failed24h + " failed (24h)";
            tone = failed24h == 0 ? StatusTone.OK : (pct < 90 ? StatusTone.ALERT : StatusTone.WARN);
        } else {
            primary = enabled + (enabled == 1 ? " relay active" : " relays active");
            secondary = "No dispatches recorded in last 24h";
            tone = StatusTone.OK;
        }

        return new LiveTileView(
                id,
                TileKind.COMMS_HEALTH.key(),
                HomeLiveTileModels.DEFAULT_TILE_KEY,
                effectiveTitle(titleOverride, TileKind.COMMS_HEALTH.defaultTitle()),
                TileKind.COMMS_HEALTH.category(),
                primary,
                secondary,
                tone,
                TileKind.COMMS_HEALTH.defaultHref(),
                sizeSpan,
                TileKind.COMMS_HEALTH.icon(),
                pinned);
    }

    private LiveTileView evaluateSavedReport(
            DataSource ds,
            HomeReach reach,
            long reportId,
            String titleOverride,
            int sizeSpan,
            Long id,
            boolean pinned) {
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<SavedReportRecord> reportOpt = jdbc.sql("""
                SELECT id, title, description, blocks_json, shared_with_district
                FROM dbo.custom_reports
                WHERE id = :reportId
                  AND active = 1
                  AND (owner_user_id = :userId OR shared_with_district = 1)
                """)
                .param("reportId", reportId)
                .param("userId", reach.userId())
                .query((rs, n) -> new SavedReportRecord(
                        rs.getLong("id"),
                        rs.getString("title"),
                        rs.getString("description"),
                        rs.getString("blocks_json"),
                        rs.getBoolean("shared_with_district")))
                .optional();

        if (reportOpt.isEmpty()) {
            return null;
        }
        SavedReportRecord report = reportOpt.get();
        ReportBlockMeta meta = inspectReportBlocks(report.blocksJson());

        Integer lastRowCount = meta.firstSqlHash() == null
                ? null
                : lookupLastReportRowCount(jdbc, reach.userId(), meta.firstSqlHash());

        String primary;
        StatusTone tone;
        if (lastRowCount != null) {
            primary = lastRowCount + (lastRowCount == 1 ? " row" : " rows");
            tone = StatusTone.OK;
        } else {
            primary = meta.blockCount() + (meta.blockCount() == 1 ? " block" : " blocks");
            tone = StatusTone.NEUTRAL;
        }

        String secondary;
        if (report.description() != null && !report.description().isBlank()) {
            secondary = truncate(report.description().trim(), 72);
        } else if (meta.firstBlockTitle() != null && !meta.firstBlockTitle().isBlank()) {
            secondary = truncate(meta.firstBlockTitle(), 64)
                    + (report.sharedWithDistrict() ? " · Shared" : "");
        } else {
            secondary = report.sharedWithDistrict() ? "Shared district report" : "Saved report · Open to run";
        }

        return new LiveTileView(
                id,
                TileKind.SAVED_REPORT.key(),
                Long.toString(report.id()),
                effectiveTitle(titleOverride, report.title()),
                TileCategory.REPORT,
                primary,
                secondary,
                tone,
                "/reports/" + report.id(),
                sizeSpan,
                TileKind.SAVED_REPORT.icon(),
                pinned);
    }

    private Integer lookupLastReportRowCount(JdbcClient jdbc, long userId, String sqlHash) {
        try {
            return jdbc.sql("""
                    SELECT TOP (1) row_count
                    FROM dbo.query_log_entries
                    WHERE user_id = :userId
                      AND source = N'report'
                      AND status = N'succeeded'
                      AND sql_hash = :sqlHash
                      AND row_count IS NOT NULL
                    ORDER BY created_at DESC, id DESC
                    """)
                    .param("userId", userId)
                    .param("sqlHash", sqlHash)
                    .query(Integer.class)
                    .optional()
                    .orElse(null);
        } catch (Exception ignored) {
            return null;
        }
    }

    private record ReportBlockMeta(int blockCount, String firstBlockTitle, String firstSqlHash) {}

    private static ReportBlockMeta inspectReportBlocks(String blocksJson) {
        if (blocksJson == null || blocksJson.isBlank()) {
            return new ReportBlockMeta(0, null, null);
        }
        try {
            JsonNode root = JSON.readTree(blocksJson);
            if (!root.isArray() || root.isEmpty()) {
                return new ReportBlockMeta(0, null, null);
            }
            JsonNode first = root.get(0);
            JsonNode titleNode = first.path("title");
            JsonNode sqlNode = first.path("sql");
            String title = titleNode.isString() ? titleNode.asString() : null;
            String sql = sqlNode.isString() ? sqlNode.asString() : null;
            String hash = (sql != null && !sql.isBlank()) ? sha256Hex(sql) : null;
            return new ReportBlockMeta(root.size(), title, hash);
        } catch (Exception ignored) {
            return new ReportBlockMeta(0, null, null);
        }
    }

    // ---- Permission & module helpers ----------------------------------------------------------------------

    private boolean isPermitted(HomeReach reach, Map<String, Boolean> modules, TileKind kind) {
        return switch (kind) {
            case SAVED_REPORT -> reach.hasPermission("data.query")
                    && isModuleEnabled(modules, "data_workspace");
            case SYSTEM_STATUS -> (reach.hasPermission("integrations.hub")
                    || reach.hasPermission("integrations.manage"))
                    && isModuleEnabled(modules, "integrations");
            case CALENDAR_PROGRESS -> reach.hasPermission("calendar.view")
                    || reach.hasPermission("calendar.manage");
            case COVERAGE_TODAY -> (reach.hasPermission("substitutes.desk")
                    || reach.hasPermission("substitutes.assign_coverage"))
                    && isModuleEnabled(modules, "substitutes");
            case DISMISSAL_TODAY -> reach.hasPermission("transportation.dismissal_desk")
                    && isModuleEnabled(modules, "transportation");
            case CAFETERIA_TODAY -> (reach.hasPermission("cafeteria.desk")
                    || reach.hasPermission("cafeteria.pos_operate")
                    || reach.hasPermission("cafeteria.accounts_view"))
                    && isModuleEnabled(modules, "cafeteria");
            case SPED_COMPLIANCE -> (reach.hasPermission("sped.referrals_manage")
                    || reach.hasPermission("sped.evaluations_manage")
                    || reach.hasPermission("sped.compliance_notices")
                    || reach.hasPermission("sped.desk")
                    || reach.hasPermission("sped.view_plans")
                    || reach.hasPermission("sped.manage_iep")
                    || reach.hasPermission("sped.manage_504"))
                    && isModuleEnabled(modules, "special_ed");
            case COMMS_HEALTH -> (reach.hasPermission("comms.view")
                    || reach.hasPermission("comms.manage"))
                    && isModuleEnabled(modules, "outreach");
        };
    }

    private Map<String, Boolean> loadModuleFlags(DataSource ds) {
        Map<String, Boolean> flags = new HashMap<>();
        try {
            JdbcClient.create(ds)
                    .sql("SELECT module_key, enabled FROM dbo.district_modules")
                    .query(rs -> {
                        String key = rs.getString("module_key");
                        if (key != null) {
                            flags.put(key.trim().toLowerCase(Locale.ROOT), rs.getBoolean("enabled"));
                        }
                    });
        } catch (Exception e) {
            log.debug("Unable to read dbo.district_modules; assuming modules enabled: {}", e.getMessage());
        }
        return flags;
    }

    private static boolean isModuleEnabled(Map<String, Boolean> modules, String key) {
        return modules.getOrDefault(key, Boolean.TRUE);
    }

    private static PermissionScope unionScopes(PermissionScope... scopes) {
        boolean districtWide = false;
        Set<Long> schoolIds = new LinkedHashSet<>();
        for (PermissionScope s : scopes) {
            if (s == null || s.isEmpty()) {
                continue;
            }
            if (s.districtWide()) {
                districtWide = true;
            } else {
                schoolIds.addAll(s.schoolIds());
            }
        }
        return districtWide ? new PermissionScope(true, Set.of()) : new PermissionScope(false, schoolIds);
    }

    private static String scopeClause(String column, PermissionScope scope, String paramName, Map<String, Object> params) {
        if (scope.districtWide()) {
            return "1 = 1";
        }
        params.put(paramName, HomeSql.idsOrNone(scope.schoolIds()));
        return column + " IN (:" + paramName + ")";
    }

    // ---- Persistence helpers (dbo.user_home_tiles & dbo.custom_reports) -----------------------------------

    private List<PinnedTileRow> loadPinnedRows(DataSource ds, long userId) {
        if (userId <= 0) {
            return List.of();
        }
        try (Connection conn = ds.getConnection()) {
            return selectPinnedRows(conn, userId);
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                log.debug("dbo.user_home_tiles not present; falling back to starter live tiles");
                return List.of();
            }
            log.warn("Unable to read dbo.user_home_tiles for user {}: {}", userId, e.getMessage());
            return List.of();
        }
    }

    private static List<PinnedTileRow> selectPinnedRows(Connection conn, long userId) throws SQLException {
        String sql = """
                SELECT id, user_id, tile_kind, tile_key, title_override, size_span, sort_order
                FROM dbo.user_home_tiles
                WHERE user_id = ?
                ORDER BY sort_order ASC, id ASC
                """;
        List<PinnedTileRow> rows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new PinnedTileRow(
                            rs.getLong("id"),
                            rs.getLong("user_id"),
                            rs.getString("tile_kind"),
                            rs.getString("tile_key"),
                            rs.getString("title_override"),
                            rs.getInt("size_span"),
                            rs.getInt("sort_order")));
                }
            }
        }
        return rows;
    }

    private static void materializeIfEmpty(Connection conn, long userId, List<StarterSpec> starters) throws SQLException {
        if (!selectPinnedRows(conn, userId).isEmpty() || starters.isEmpty()) {
            return;
        }
        int order = 10;
        for (StarterSpec spec : starters) {
            if (findTileId(conn, userId, spec.tileKind(), spec.tileKey()) == null) {
                insertTileRow(conn, userId, spec.tileKind(), spec.tileKey(), null, spec.sizeSpan(), order);
                order += 10;
            }
        }
    }

    private static Long findTileId(Connection conn, long userId, String tileKind, String tileKey) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id FROM dbo.user_home_tiles
                WHERE user_id = ? AND tile_kind = ? AND tile_key = ?
                """)) {
            ps.setLong(1, userId);
            ps.setString(2, tileKind);
            ps.setString(3, tileKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private static int nextSortOrder(Connection conn, long userId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COALESCE(MAX(sort_order), 0) + 10 FROM dbo.user_home_tiles WHERE user_id = ?")) {
            ps.setLong(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Math.max(10, rs.getInt(1)) : 10;
            }
        }
    }

    private static long insertTileRow(
            Connection conn,
            long userId,
            String tileKind,
            String tileKey,
            String titleOverride,
            int sizeSpan,
            int sortOrder)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.user_home_tiles
                    (user_id, tile_kind, tile_key, title_override, size_span, sort_order)
                VALUES (?, ?, ?, ?, ?, ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, userId);
            ps.setString(2, tileKind);
            ps.setString(3, tileKey);
            if (titleOverride == null || titleOverride.isBlank()) {
                ps.setNull(4, java.sql.Types.NVARCHAR);
            } else {
                ps.setString(4, truncate(titleOverride.trim(), 120));
            }
            ps.setInt(5, sizeSpan == 2 ? 2 : 1);
            ps.setInt(6, Math.max(0, sortOrder));
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (keys.next()) {
                    return keys.getLong(1);
                }
            }
        }
        Long fallback = findTileId(conn, userId, tileKind, tileKey);
        if (fallback != null) {
            return fallback;
        }
        throw new SQLException("Failed to retrieve generated id for dbo.user_home_tiles");
    }

    private static void renormalizeSortOrder(Connection conn, long userId) throws SQLException {
        List<PinnedTileRow> rows = selectPinnedRows(conn, userId);
        if (!rows.isEmpty()) {
            writeSortOrders(conn, userId, rows);
        }
    }

    private static void writeSortOrders(Connection conn, long userId, List<PinnedTileRow> ordered) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE dbo.user_home_tiles
                   SET sort_order = ?, updated_at = SYSUTCDATETIME()
                 WHERE id = ? AND user_id = ?
                """)) {
            int sort = 10;
            for (PinnedTileRow row : ordered) {
                ps.setInt(1, sort);
                ps.setLong(2, row.id());
                ps.setLong(3, userId);
                ps.addBatch();
                sort += 10;
            }
            ps.executeBatch();
        }
    }

    private record SavedReportSummary(long id, String title, String description, boolean sharedWithDistrict) {}

    private record SavedReportRecord(
            long id, String title, String description, String blocksJson, boolean sharedWithDistrict) {}

    private record SchoolYearInfo(long id, String name, LocalDate startsOn, LocalDate endsOn) {}

    private List<SavedReportSummary> listVisibleReports(DataSource ds, long userId, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        try {
            return JdbcClient.create(ds)
                    .sql("""
                            SELECT TOP (:lim) id, title, description, shared_with_district
                            FROM dbo.custom_reports
                            WHERE active = 1
                              AND (owner_user_id = :userId OR shared_with_district = 1)
                            ORDER BY updated_at DESC, id DESC
                            """)
                    .param("lim", limit)
                    .param("userId", userId)
                    .query((rs, n) -> new SavedReportSummary(
                            rs.getLong("id"),
                            rs.getString("title"),
                            rs.getString("description"),
                            rs.getBoolean("shared_with_district")))
                    .list();
        } catch (Exception e) {
            log.debug("Unable to list dbo.custom_reports for live tiles: {}", e.getMessage());
            return List.of();
        }
    }

    private boolean isReportVisible(DataSource ds, long userId, long reportId) {
        try {
            Integer count = JdbcClient.create(ds)
                    .sql("""
                            SELECT COUNT(*)
                            FROM dbo.custom_reports
                            WHERE id = :reportId
                              AND active = 1
                              AND (owner_user_id = :userId OR shared_with_district = 1)
                            """)
                    .param("reportId", reportId)
                    .param("userId", userId)
                    .query(Integer.class)
                    .single();
            return count != null && count > 0;
        } catch (Exception e) {
            return false;
        }
    }

    // ---- Small utility helpers ----------------------------------------------------------------------------

    private static String normalizeTileKey(TileKind kind, String rawKey) {
        if (kind.isBuiltIn()) {
            return HomeLiveTileModels.DEFAULT_TILE_KEY;
        }
        String trimmed = rawKey == null ? "" : rawKey.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Tile key is required.");
        }
        return truncate(trimmed, MAX_KEY_LENGTH);
    }

    private static Optional<Long> parseReportId(String tileKey) {
        if (tileKey == null || tileKey.isBlank()) {
            return Optional.empty();
        }
        String clean = tileKey.trim();
        if (clean.startsWith("report:")) {
            clean = clean.substring("report:".length());
        }
        try {
            long id = Long.parseLong(clean);
            return id > 0 ? Optional.of(id) : Optional.empty();
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    private static String effectiveTitle(String override, String fallback) {
        return (override != null && !override.isBlank()) ? override.trim() : fallback;
    }

    private static String pairKey(String tileKind, String tileKey) {
        return tileKind.toLowerCase(Locale.ROOT) + "::" + tileKey.toLowerCase(Locale.ROOT);
    }

    private static int countWeekdaysBetween(LocalDate start, LocalDate end) {
        if (start == null || end == null || end.isBefore(start)) {
            return 0;
        }
        int days = 0;
        LocalDate cur = start;
        while (!cur.isAfter(end)) {
            DayOfWeek dow = cur.getDayOfWeek();
            if (dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY) {
                days++;
            }
            cur = cur.plusDays(1);
        }
        return days;
    }

    private static boolean isMissingTable(SQLException e) {
        for (Throwable cur = e; cur != null; cur = cur.getCause()) {
            if (cur instanceof SQLException sqlEx && sqlEx.getErrorCode() == SQL_INVALID_OBJECT_NAME) {
                return true;
            }
        }
        return false;
    }

    private static String truncate(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        return value.substring(0, Math.max(0, maxLen - 1)).trim() + "…";
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
