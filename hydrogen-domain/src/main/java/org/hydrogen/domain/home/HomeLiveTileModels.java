package org.hydrogen.domain.home;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable view and persistence models for the modular Home Live Tile dashboard ({@code dbo.user_home_tiles}, V048).
 *
 * <p>Every tile carries aggregate metrics and concise status lines only — never individual student names — so Home
 * remains safe on classroom displays. Status tones exclude the confidential accent hue reserved for Tier-3
 * compartments.
 */
public final class HomeLiveTileModels {

    private HomeLiveTileModels() {}

    public static final String DEFAULT_TILE_KEY = "default";

    /** High-level grouping shown on tiles and in the Add Tile catalog picker. */
    public enum TileCategory {
        REPORT("Report"),
        STATUS("Status"),
        OPERATIONS("Operations");

        private final String label;

        TileCategory(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** Flat semantic tone for a live tile indicator (strictly non-confidential palette). */
    public enum StatusTone {
        OK("ok", "Healthy"),
        WARN("warn", "Attention"),
        ALERT("alert", "Urgent"),
        NEUTRAL("neutral", "Status");

        private final String cssKey;
        private final String label;

        StatusTone(String cssKey, String label) {
            this.cssKey = cssKey;
            this.label = label;
        }

        public String cssKey() {
            return cssKey;
        }

        public String label() {
            return label;
        }
    }

    /** Supported {@code dbo.user_home_tiles.tile_kind} values matching the V048 CHECK constraint. */
    public enum TileKind {
        SAVED_REPORT(
                "saved_report",
                TileCategory.REPORT,
                "Saved report",
                "Live summary from a saved or AI-built report.",
                "analytics",
                "/reports",
                1),
        SYSTEM_STATUS(
                "system_status",
                TileCategory.STATUS,
                "Integrations & sync",
                "Health of connected external services and open sync issues.",
                "sync",
                "/integrations",
                1),
        CALENDAR_PROGRESS(
                "calendar_progress",
                TileCategory.STATUS,
                "Instructional calendar",
                "Elapsed instructional days and weather waivers against statutory targets.",
                "calendar_month",
                "/district/calendar",
                1),
        COVERAGE_TODAY(
                "coverage_today",
                TileCategory.OPERATIONS,
                "Substitute coverage",
                "Today's filled and unfilled teacher coverage assignments.",
                "supervisor_account",
                "/substitutes",
                1),
        DISMISSAL_TODAY(
                "dismissal_today",
                TileCategory.OPERATIONS,
                "Daily dismissal",
                "Pending and approved same-day student dismissal changes.",
                "route",
                "/dismissal",
                1),
        CAFETERIA_TODAY(
                "cafeteria_today",
                TileCategory.OPERATIONS,
                "Cafeteria service",
                "Meals served today, open serving shifts, and POS sync status.",
                "receipt_long",
                "/cafeteria",
                1),
        SPED_COMPLIANCE(
                "sped_compliance",
                TileCategory.OPERATIONS,
                "Special ed timelines",
                "Active referrals, evaluations, and upcoming compliance clocks.",
                "fact_check",
                "/sped/compliance",
                1),
        COMMS_HEALTH(
                "comms_health",
                TileCategory.STATUS,
                "Communications health",
                "Email and SMS provider readiness and 24-hour delivery rate.",
                "campaign",
                "/district/communications",
                1);

        private final String key;
        private final TileCategory category;
        private final String defaultTitle;
        private final String description;
        private final String icon;
        private final String defaultHref;
        private final int defaultSpan;

        TileKind(
                String key,
                TileCategory category,
                String defaultTitle,
                String description,
                String icon,
                String defaultHref,
                int defaultSpan) {
            this.key = key;
            this.category = category;
            this.defaultTitle = defaultTitle;
            this.description = description;
            this.icon = icon;
            this.defaultHref = defaultHref;
            this.defaultSpan = defaultSpan;
        }

        public String key() {
            return key;
        }

        public TileCategory category() {
            return category;
        }

        public String defaultTitle() {
            return defaultTitle;
        }

        public String description() {
            return description;
        }

        public String icon() {
            return icon;
        }

        public String defaultHref() {
            return defaultHref;
        }

        public int defaultSpan() {
            return defaultSpan;
        }

        public boolean isBuiltIn() {
            return this != SAVED_REPORT;
        }

        public static Optional<TileKind> fromKey(String raw) {
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            String normalized = raw.trim().toLowerCase(Locale.ROOT);
            for (TileKind kind : values()) {
                if (kind.key.equals(normalized)) {
                    return Optional.of(kind);
                }
            }
            return Optional.empty();
        }
    }

    /** One persisted row from {@code dbo.user_home_tiles}. */
    public record PinnedTileRow(
            long id,
            long userId,
            String tileKind,
            String tileKey,
            String titleOverride,
            int sizeSpan,
            int sortOrder) {

        public PinnedTileRow {
            Objects.requireNonNull(tileKind, "tileKind");
            Objects.requireNonNull(tileKey, "tileKey");
            sizeSpan = sizeSpan == 2 ? 2 : 1;
        }
    }

    /** One evaluated live tile ready for rendering on Home. */
    public record LiveTileView(
            Long id,
            String tileKind,
            String tileKey,
            String title,
            TileCategory category,
            String primaryValue,
            String secondaryLine,
            StatusTone statusTone,
            String href,
            int sizeSpan,
            String icon,
            boolean pinned) {

        public LiveTileView {
            Objects.requireNonNull(tileKind, "tileKind");
            Objects.requireNonNull(tileKey, "tileKey");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(category, "category");
            Objects.requireNonNull(primaryValue, "primaryValue");
            secondaryLine = secondaryLine == null ? "" : secondaryLine;
            statusTone = statusTone == null ? StatusTone.NEUTRAL : statusTone;
            Objects.requireNonNull(href, "href");
            sizeSpan = sizeSpan == 2 ? 2 : 1;
            icon = (icon == null || icon.isBlank()) ? "grid_view" : icon;
        }
    }

    /** One tile option displayed inside the "+ Add tile" picker. */
    public record CatalogEntry(
            String tileKind,
            String tileKey,
            String title,
            String description,
            TileCategory category,
            String icon,
            int defaultSpan,
            boolean alreadyPinned) {

        public CatalogEntry {
            Objects.requireNonNull(tileKind, "tileKind");
            Objects.requireNonNull(tileKey, "tileKey");
            Objects.requireNonNull(title, "title");
            description = description == null ? "" : description;
            Objects.requireNonNull(category, "category");
            icon = (icon == null || icon.isBlank()) ? "grid_view" : icon;
            defaultSpan = defaultSpan == 2 ? 2 : 1;
        }
    }

    /** Complete live tile section payload for Home rendering. */
    public record LiveTileBoard(
            List<LiveTileView> tiles,
            List<CatalogEntry> catalog,
            boolean customized,
            boolean canCreateAiReport) {

        public static final LiveTileBoard EMPTY = new LiveTileBoard(List.of(), List.of(), false, false);

        public LiveTileBoard {
            tiles = tiles == null ? List.of() : List.copyOf(tiles);
            catalog = catalog == null ? List.of() : List.copyOf(catalog);
        }

        public boolean hasCatalogAdditions() {
            for (CatalogEntry entry : catalog) {
                if (!entry.alreadyPinned()) {
                    return true;
                }
            }
            return false;
        }

        public boolean isVisible() {
            return !tiles.isEmpty() || hasCatalogAdditions() || canCreateAiReport;
        }
    }
}
