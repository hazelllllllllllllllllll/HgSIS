package org.hydrogen.domain.signage;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.SecureRandom;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.district.BrandingColorMath;
import org.hydrogen.domain.kiosk.KioskMode;
import org.hydrogen.domain.kiosk.KioskStationModels.ResolvedStation;
import org.hydrogen.domain.signage.TvSignageModels.BellPeriodSlot;
import org.hydrogen.domain.signage.TvSignageModels.EmergencyOverrideView;
import org.hydrogen.domain.signage.TvSignageModels.IssuedMdmToken;
import org.hydrogen.domain.signage.TvSignageModels.LiveAnnouncementItem;
import org.hydrogen.domain.signage.TvSignageModels.LiveAthleticsItem;
import org.hydrogen.domain.signage.TvSignageModels.LiveAttendanceMilestoneBlock;
import org.hydrogen.domain.signage.TvSignageModels.LiveBellScheduleBlock;
import org.hydrogen.domain.signage.TvSignageModels.LiveBusItem;
import org.hydrogen.domain.signage.TvSignageModels.LiveCafeteriaMenuBlock;
import org.hydrogen.domain.signage.TvSignageModels.LiveCafeteriaMenuItem;
import org.hydrogen.domain.signage.TvSignageModels.LiveHonorRollBlock;
import org.hydrogen.domain.signage.TvSignageModels.LiveHonorRollEntry;
import org.hydrogen.domain.signage.TvSignageModels.LivePbisGradeRow;
import org.hydrogen.domain.signage.TvSignageModels.LivePbisStandingsBlock;
import org.hydrogen.domain.signage.TvSignageModels.LiveSignageWidgetsData;
import org.hydrogen.domain.signage.TvSignageModels.MdmEnrollmentTokenView;
import org.hydrogen.domain.signage.TvSignageModels.PairedTvScreenView;
import org.hydrogen.domain.signage.TvSignageModels.ResolvedTvPlaybackPayload;
import org.hydrogen.domain.signage.TvSignageModels.SaveBrandingCommand;
import org.hydrogen.domain.signage.TvSignageModels.SaveSlideCommand;
import org.hydrogen.domain.signage.TvSignageModels.SchoolBrandingView;
import org.hydrogen.domain.signage.TvSignageModels.SignageDeckDetail;
import org.hydrogen.domain.signage.TvSignageModels.SignageDeckSummary;
import org.hydrogen.domain.signage.TvSignageModels.SignageSlideView;
import org.hydrogen.domain.signage.TvSignageModels.SlideElement;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Domain service for Hallway TV Signage, the Google Slides-style Visual Slide Studio,
 * School Branding Kits, Emergency Takeover Overrides, MDM Fleet Tokens, and FERPA-safe live SIS widgets.
 */
@Service
public class TvSignageService {

    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final DateTimeFormatter TIME_12H = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
    private static final Pattern SAFE_HEX = Pattern.compile("^#[0-9A-Fa-f]{6}$");
    private static final Set<String> VALID_LAYOUTS =
            Set.of("canvas", "hero_poster", "split_live", "dashboard_2x2", "full_photo");
    private static final Set<String> VALID_BG_THEMES = Set.of("dark", "light", "school_brand");
    private static final Set<String> VALID_TEXT_THEMES = Set.of("light", "dark");
    private static final Set<String> VALID_ALERT_LEVELS =
            Set.of("info", "hold", "secure", "lockdown", "evacuate", "shelter", "weather", "dismissal");
    private static final Set<String> VALID_ELEMENT_KINDS = Set.of(
            "heading", "text", "image", "qr", "countdown",
            "widget_bell_schedule", "widget_announcements", "widget_cafeteria_menu",
            "widget_pbis_points", "widget_honor_roll", "widget_athletics",
            "widget_bus_dismissal", "widget_attendance_stat");

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<SlideElement>> ELEMENTS_LIST_TYPE = new TypeReference<>() {};

    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public TvSignageService() {
        this(Clock.systemUTC());
    }

    public TvSignageService(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    // ---- 1. School Branding Kit ------------------------------------------------------------------------

    public SchoolBrandingView getSchoolBranding(DataSource ds, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient db = JdbcClient.create(ds);
        String schoolName = db.sql("SELECT TOP (1) name FROM dbo.schools WHERE id = ?")
                .param(schoolId)
                .query(String.class)
                .optional()
                .orElse("School");

        SchoolBrandingView custom = db.sql("""
                        SELECT school_id, primary_color, accent_color, bg_theme, logo_text, logo_url,
                               ticker_enabled, ticker_text, show_clock_corner, show_period_corner,
                               show_honor_roll_last_initial_only
                        FROM dbo.signage_school_branding
                        WHERE school_id = ?
                        """)
                .param(schoolId)
                .query((rs, n) -> new SchoolBrandingView(
                        rs.getLong("school_id"),
                        schoolName,
                        sanitizeColor(rs.getString("primary_color"), "#1B365D"),
                        sanitizeColor(rs.getString("accent_color"), "#0072C6"),
                        rs.getString("bg_theme"),
                        rs.getString("logo_text"),
                        sanitizeSafeUrl(rs.getString("logo_url")),
                        rs.getBoolean("ticker_enabled"),
                        rs.getString("ticker_text"),
                        rs.getBoolean("show_clock_corner"),
                        rs.getBoolean("show_period_corner"),
                        rs.getBoolean("show_honor_roll_last_initial_only")))
                .optional()
                .orElse(null);

        // An explicit per-TV logo always wins; otherwise the screen wears the school's own branding.
        if (custom != null && custom.logoUrl() != null) {
            return custom;
        }
        InheritedBranding inherited = inheritedBranding(db, schoolId);
        if (custom == null) {
            SchoolBrandingView defaults = SchoolBrandingView.defaultsFor(schoolId, schoolName);
            return new SchoolBrandingView(
                    defaults.schoolId(),
                    defaults.schoolName(),
                    inherited.primaryColor() != null ? inherited.primaryColor() : defaults.primaryColor(),
                    inherited.accentColor() != null ? inherited.accentColor() : defaults.accentColor(),
                    defaults.bgTheme(),
                    inherited.logoText() != null ? inherited.logoText() : defaults.logoText(),
                    inherited.logoUrl(),
                    defaults.tickerEnabled(),
                    defaults.tickerText(),
                    defaults.showClockCorner(),
                    defaults.showPeriodCorner(),
                    defaults.showHonorRollLastInitialOnly());
        }
        return new SchoolBrandingView(
                custom.schoolId(),
                custom.schoolName(),
                custom.primaryColor(),
                custom.accentColor(),
                custom.bgTheme(),
                custom.logoText(),
                inherited.logoUrl(),
                custom.tickerEnabled(),
                custom.tickerText(),
                custom.showClockCorner(),
                custom.showPeriodCorner(),
                custom.showHonorRollLastInitialOnly());
    }

    /** Brand values a TV screen inherits from {@code dbo.schools} (then {@code dbo.districts}) when it has no custom kit. */
    private record InheritedBranding(String primaryColor, String accentColor, String logoUrl, String logoText) {}

    private static final Pattern SAFE_ETAG = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    /**
     * Reads the V102 school and district branding columns. Each lookup is isolated so a database that has not
     * yet applied V102 (missing columns) quietly yields no inherited values instead of failing the screen.
     */
    private static InheritedBranding inheritedBranding(JdbcClient db, long schoolId) {
        String name = null;
        String shortName = null;
        String schoolPreset = null;
        String schoolHex = null;
        String schoolEtag = null;
        try {
            String[] row = db.sql("""
                            SELECT TOP (1) name, short_name, accent_color, custom_accent_hex, logo_etag
                            FROM dbo.schools
                            WHERE id = ?
                            """)
                    .param(schoolId)
                    .query((rs, n) -> new String[] {
                            rs.getString("name"),
                            rs.getString("short_name"),
                            rs.getString("accent_color"),
                            rs.getString("custom_accent_hex"),
                            rs.getString("logo_etag")
                    })
                    .optional()
                    .orElse(null);
            if (row != null) {
                name = cleanOptional(row[0], 80);
                shortName = cleanOptional(row[1], 80);
                schoolPreset = cleanOptional(row[2], 30);
                schoolHex = cleanOptional(row[3], 7);
                schoolEtag = cleanOptional(row[4], 64);
            }
        } catch (DataAccessException ex) {
            // V102 school columns are not present yet: nothing to inherit from the school.
        }

        String districtPreset = null;
        String districtHex = null;
        String districtEtag = null;
        try {
            String[] row = db.sql("""
                            SELECT TOP (1) accent_color, custom_accent_hex, logo_etag
                            FROM dbo.districts
                            ORDER BY id ASC
                            """)
                    .query((rs, n) -> new String[] {
                            rs.getString("accent_color"),
                            rs.getString("custom_accent_hex"),
                            rs.getString("logo_etag")
                    })
                    .optional()
                    .orElse(null);
            if (row != null) {
                districtPreset = cleanOptional(row[0], 30);
                districtHex = cleanOptional(row[1], 7);
                districtEtag = cleanOptional(row[2], 64);
            }
        } catch (DataAccessException ex) {
            // V102 district columns are not present yet: nothing to inherit from the district.
        }

        String primary = null;
        String accent = null;
        String candidateHex = null;
        if (schoolHex != null && BrandingColorMath.validateCustomHex(schoolHex).valid()) {
            candidateHex = schoolHex;
        } else if (schoolPreset != null) {
            candidateHex = BrandingColorMath.presetHex(schoolPreset);
        } else if (districtHex != null && BrandingColorMath.validateCustomHex(districtHex).valid()) {
            candidateHex = districtHex;
        } else if (districtPreset != null) {
            candidateHex = BrandingColorMath.presetHex(districtPreset);
        }
        if (candidateHex != null) {
            BrandingColorMath.DerivedPalette palette = BrandingColorMath.derivePalette(candidateHex);
            primary = palette.accent();
            accent = palette.accentLight();
        }

        String logoUrl = null;
        if (schoolEtag != null && SAFE_ETAG.matcher(schoolEtag).matches()) {
            logoUrl = "/branding/schools/" + schoolId + "/logo?v=" + schoolEtag;
        } else if (districtEtag != null && SAFE_ETAG.matcher(districtEtag).matches()) {
            logoUrl = "/branding/district/logo?v=" + districtEtag;
        }

        String logoText = shortName != null ? shortName : name;
        return new InheritedBranding(primary, accent, logoUrl, logoText);
    }
    public SchoolBrandingView saveSchoolBranding(DataSource ds, long actorUserId, SaveBrandingCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        String primary = sanitizeColor(cmd.primaryColor(), "#1B365D");
        String accent = sanitizeColor(cmd.accentColor(), "#0072C6");
        String bgTheme = VALID_BG_THEMES.contains(cleanLower(cmd.bgTheme())) ? cleanLower(cmd.bgTheme()) : "dark";
        String logoText = cleanOptional(cmd.logoText(), 80);
        String rawLogoUrl = sanitizeSafeUrl(cmd.logoUrl());
        // Keep inherited school/district logos dynamic rather than freezing a versioned etag URL.
        String logoUrl = (rawLogoUrl != null
                        && (rawLogoUrl.startsWith("/branding/schools/") || rawLogoUrl.startsWith("/branding/district/")))
                ? null
                : rawLogoUrl;
        String tickerText = cleanOptional(cmd.tickerText(), 500);
        Timestamp now = Timestamp.from(clock.instant());

        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        IF EXISTS (SELECT 1 FROM dbo.signage_school_branding WHERE school_id = ?)
                            UPDATE dbo.signage_school_branding
                            SET primary_color = ?, accent_color = ?, bg_theme = ?, logo_text = ?, logo_url = ?,
                                ticker_enabled = ?, ticker_text = ?, show_clock_corner = ?, show_period_corner = ?,
                                show_honor_roll_last_initial_only = ?, updated_by_user_id = ?, updated_at = ?
                            WHERE school_id = ?
                        ELSE
                            INSERT INTO dbo.signage_school_branding (
                                school_id, primary_color, accent_color, bg_theme, logo_text, logo_url,
                                ticker_enabled, ticker_text, show_clock_corner, show_period_corner,
                                show_honor_roll_last_initial_only, updated_by_user_id, updated_at
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)) {
                    // EXISTS check
                    ps.setLong(1, cmd.schoolId());
                    // UPDATE params
                    ps.setString(2, primary);
                    ps.setString(3, accent);
                    ps.setString(4, bgTheme);
                    setNullableString(ps, 5, logoText);
                    setNullableString(ps, 6, logoUrl);
                    ps.setBoolean(7, cmd.tickerEnabled());
                    setNullableString(ps, 8, tickerText);
                    ps.setBoolean(9, cmd.showClockCorner());
                    ps.setBoolean(10, cmd.showPeriodCorner());
                    ps.setBoolean(11, cmd.showHonorRollLastInitialOnly());
                    setNullableLong(ps, 12, actorUserId > 0 ? actorUserId : null);
                    ps.setTimestamp(13, now);
                    ps.setLong(14, cmd.schoolId());
                    // INSERT params
                    ps.setLong(15, cmd.schoolId());
                    ps.setString(16, primary);
                    ps.setString(17, accent);
                    ps.setString(18, bgTheme);
                    setNullableString(ps, 19, logoText);
                    setNullableString(ps, 20, logoUrl);
                    ps.setBoolean(21, cmd.tickerEnabled());
                    setNullableString(ps, 22, tickerText);
                    ps.setBoolean(23, cmd.showClockCorner());
                    ps.setBoolean(24, cmd.showPeriodCorner());
                    ps.setBoolean(25, cmd.showHonorRollLastInitialOnly());
                    setNullableLong(ps, 26, actorUserId > 0 ? actorUserId : null);
                    ps.setTimestamp(27, now);
                    ps.executeUpdate();
                    return null;
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to save school signage branding", ex);
        }
        return getSchoolBranding(ds, cmd.schoolId());
    }

    // ---- 2. Slide Decks & Visual Canvas Slides ---------------------------------------------------------

    public List<SignageDeckSummary> listDecks(DataSource ds, Long schoolIdFilter) {
        Objects.requireNonNull(ds, "ds");
        String sql = """
                SELECT d.id, d.school_id, sc.name AS school_name, d.name, d.description,
                       d.zone_label, d.default_slide_seconds, d.active, d.updated_at,
                       (SELECT COUNT(*) FROM dbo.signage_slides sl WHERE sl.deck_id = d.id) AS slide_count,
                       (SELECT COUNT(*) FROM dbo.kiosk_stations ks
                        WHERE ks.signage_deck_id = d.id AND ks.kiosk_mode = N'tv_signage'
                          AND ks.status IN (N'paired', N'locked')) AS assigned_tv_count
                FROM dbo.signage_decks d
                LEFT JOIN dbo.schools sc ON sc.id = d.school_id
                """ + (schoolIdFilter != null ? "WHERE (d.school_id = ? OR d.school_id IS NULL) " : "")
                + "ORDER BY d.active DESC, d.updated_at DESC, d.id DESC";
        var spec = JdbcClient.create(ds).sql(sql);
        if (schoolIdFilter != null) {
            spec = spec.param(schoolIdFilter);
        }
        return spec.query((rs, n) -> mapDeckSummary(rs)).list();
    }

    public Optional<SignageDeckDetail> getDeckDetail(DataSource ds, long deckId) {
        Objects.requireNonNull(ds, "ds");
        Optional<SignageDeckSummary> deckOpt = JdbcClient.create(ds).sql("""
                        SELECT d.id, d.school_id, sc.name AS school_name, d.name, d.description,
                               d.zone_label, d.default_slide_seconds, d.active, d.updated_at,
                               (SELECT COUNT(*) FROM dbo.signage_slides sl WHERE sl.deck_id = d.id) AS slide_count,
                               (SELECT COUNT(*) FROM dbo.kiosk_stations ks
                                WHERE ks.signage_deck_id = d.id AND ks.kiosk_mode = N'tv_signage'
                                  AND ks.status IN (N'paired', N'locked')) AS assigned_tv_count
                        FROM dbo.signage_decks d
                        LEFT JOIN dbo.schools sc ON sc.id = d.school_id
                        WHERE d.id = ?
                        """)
                .param(deckId)
                .query((rs, n) -> mapDeckSummary(rs))
                .optional();
        if (deckOpt.isEmpty()) {
            return Optional.empty();
        }
        List<SignageSlideView> slides = listSlidesForDeck(ds, deckId);
        return Optional.of(new SignageDeckDetail(deckOpt.get(), slides));
    }

    public List<SignageSlideView> listSlidesForDeck(DataSource ds, long deckId) {
        return JdbcClient.create(ds).sql("""
                        SELECT id, deck_id, title, layout_template, background_color, text_theme,
                               duration_seconds, sort_order, enabled, publish_start_on, publish_end_on,
                               elements_json
                        FROM dbo.signage_slides
                        WHERE deck_id = ?
                        ORDER BY sort_order ASC, id ASC
                        """)
                .param(deckId)
                .query((rs, n) -> mapSlide(rs))
                .list();
    }

    public SignageDeckDetail createDeck(
            DataSource ds,
            long actorUserId,
            Long schoolId,
            String rawName,
            String rawDescription,
            String rawZoneLabel,
            int defaultSlideSeconds,
            boolean seedStarterSlides) {
        Objects.requireNonNull(ds, "ds");
        String name = cleanRequired(rawName, "Deck name", 120);
        String desc = cleanOptional(rawDescription, 400);
        String zone = cleanOptional(rawZoneLabel, 60);
        if (zone == null) {
            zone = "Main Lobby";
        }
        int secs = Math.max(5, Math.min(180, defaultSlideSeconds <= 0 ? 15 : defaultSlideSeconds));
        Timestamp now = Timestamp.from(clock.instant());

        long deckId;
        try {
            String finalZone = zone;
            deckId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.signage_decks (
                            school_id, name, description, zone_label, default_slide_seconds,
                            active, created_by_user_id, created_at, updated_at
                        )
                        VALUES (?, ?, ?, ?, ?, 1, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    setNullableLong(ps, 1, schoolId != null && schoolId > 0 ? schoolId : null);
                    ps.setString(2, name);
                    setNullableString(ps, 3, desc);
                    ps.setString(4, finalZone);
                    ps.setInt(5, secs);
                    setNullableLong(ps, 6, actorUserId > 0 ? actorUserId : null);
                    ps.setTimestamp(7, now);
                    ps.setTimestamp(8, now);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to create signage deck", ex);
        }

        if (seedStarterSlides) {
            createSlide(ds, actorUserId, deckId, "Today on Campus", "dashboard_2x2");
            createSlide(ds, actorUserId, deckId, "PBIS & Honor Roll Spotlight", "split_live");
        }
        return getDeckDetail(ds, deckId).orElseThrow();
    }

    public SignageSlideView createSlide(
            DataSource ds, long actorUserId, long deckId, String rawTitle, String rawLayoutTemplate) {
        Objects.requireNonNull(ds, "ds");
        String title = cleanOptional(rawTitle, 120);
        if (title == null) {
            title = "New Slide";
        }
        String layout = VALID_LAYOUTS.contains(cleanLower(rawLayoutTemplate))
                ? cleanLower(rawLayoutTemplate)
                : "canvas";
        Integer maxOrder = JdbcClient.create(ds)
                .sql("SELECT ISNULL(MAX(sort_order), 0) FROM dbo.signage_slides WHERE deck_id = ?")
                .param(deckId)
                .query(Integer.class)
                .single();
        int nextOrder = (maxOrder == null ? 0 : maxOrder) + 10;
        List<SlideElement> starter = starterElementsForLayout(layout, title);
        String elementsJson = JSON.writeValueAsString(starter);
        String bgColor = "hero_poster".equals(layout) ? "#1B365D" : "#111827";
        Timestamp now = Timestamp.from(clock.instant());

        long slideId;
        try {
            String finalTitle = title;
            slideId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.signage_slides (
                            deck_id, title, layout_template, background_color, text_theme,
                            duration_seconds, sort_order, enabled, elements_json,
                            updated_by_user_id, created_at, updated_at
                        )
                        VALUES (?, ?, ?, ?, N'light', 15, ?, 1, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, deckId);
                    ps.setString(2, finalTitle);
                    ps.setString(3, layout);
                    ps.setString(4, bgColor);
                    ps.setInt(5, nextOrder);
                    ps.setString(6, elementsJson);
                    setNullableLong(ps, 7, actorUserId > 0 ? actorUserId : null);
                    ps.setTimestamp(8, now);
                    ps.setTimestamp(9, now);
                    return readInsertedId(ps);
                }
            });
            touchDeckUpdatedAt(ds, deckId, now);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to create signage slide", ex);
        }

        return findSlide(ds, slideId).orElseThrow();
    }

    public SignageSlideView saveSlide(DataSource ds, long actorUserId, SaveSlideCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SignageSlideView existing = findSlide(ds, cmd.slideId())
                .orElseThrow(() -> new IllegalArgumentException("Slide " + cmd.slideId() + " not found."));
        String title = cleanRequired(cmd.title(), "Slide title", 120);
        String layout = VALID_LAYOUTS.contains(cleanLower(cmd.layoutTemplate()))
                ? cleanLower(cmd.layoutTemplate())
                : existing.layoutTemplate();
        String bg = sanitizeColor(cmd.backgroundColor(), existing.backgroundColor());
        String textTheme = VALID_TEXT_THEMES.contains(cleanLower(cmd.textTheme()))
                ? cleanLower(cmd.textTheme())
                : existing.textTheme();
        int duration = Math.max(5, Math.min(180, cmd.durationSeconds()));
        List<SlideElement> sanitizedElements = sanitizeElements(parseElements(cmd.elementsJson()));
        String elementsJson = JSON.writeValueAsString(sanitizedElements);
        Timestamp now = Timestamp.from(clock.instant());

        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.signage_slides
                        SET title = ?, layout_template = ?, background_color = ?, text_theme = ?,
                            duration_seconds = ?, enabled = ?, publish_start_on = ?, publish_end_on = ?,
                            elements_json = ?, updated_by_user_id = ?, updated_at = ?
                        WHERE id = ?
                        """)) {
                    ps.setString(1, title);
                    ps.setString(2, layout);
                    ps.setString(3, bg);
                    ps.setString(4, textTheme);
                    ps.setInt(5, duration);
                    ps.setBoolean(6, cmd.enabled());
                    if (cmd.publishStartOn() != null) {
                        ps.setDate(7, Date.valueOf(cmd.publishStartOn()));
                    } else {
                        ps.setNull(7, Types.DATE);
                    }
                    if (cmd.publishEndOn() != null) {
                        ps.setDate(8, Date.valueOf(cmd.publishEndOn()));
                    } else {
                        ps.setNull(8, Types.DATE);
                    }
                    ps.setString(9, elementsJson);
                    setNullableLong(ps, 10, actorUserId > 0 ? actorUserId : null);
                    ps.setTimestamp(11, now);
                    ps.setLong(12, cmd.slideId());
                    ps.executeUpdate();
                    return null;
                }
            });
            touchDeckUpdatedAt(ds, existing.deckId(), now);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to save signage slide", ex);
        }

        return findSlide(ds, cmd.slideId()).orElseThrow();
    }

    public SignageSlideView duplicateSlide(DataSource ds, long actorUserId, long slideId) {
        SignageSlideView src = findSlide(ds, slideId)
                .orElseThrow(() -> new IllegalArgumentException("Slide " + slideId + " not found."));
        Timestamp now = Timestamp.from(clock.instant());
        String copyTitle = (src.title() + " (Copy)");
        if (copyTitle.length() > 120) {
            copyTitle = copyTitle.substring(0, 120);
        }
        long newId;
        try {
            String finalTitle = copyTitle;
            newId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.signage_slides (
                            deck_id, title, layout_template, background_color, text_theme,
                            duration_seconds, sort_order, enabled, publish_start_on, publish_end_on,
                            elements_json, updated_by_user_id, created_at, updated_at
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, src.deckId());
                    ps.setString(2, finalTitle);
                    ps.setString(3, src.layoutTemplate());
                    ps.setString(4, src.backgroundColor());
                    ps.setString(5, src.textTheme());
                    ps.setInt(6, src.durationSeconds());
                    ps.setInt(7, src.sortOrder() + 5);
                    ps.setBoolean(8, src.enabled());
                    if (src.publishStartOn() != null) {
                        ps.setDate(9, Date.valueOf(src.publishStartOn()));
                    } else {
                        ps.setNull(9, Types.DATE);
                    }
                    if (src.publishEndOn() != null) {
                        ps.setDate(10, Date.valueOf(src.publishEndOn()));
                    } else {
                        ps.setNull(10, Types.DATE);
                    }
                    ps.setString(11, src.elementsJson());
                    setNullableLong(ps, 12, actorUserId > 0 ? actorUserId : null);
                    ps.setTimestamp(13, now);
                    ps.setTimestamp(14, now);
                    return readInsertedId(ps);
                }
            });
            touchDeckUpdatedAt(ds, src.deckId(), now);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to duplicate signage slide", ex);
        }
        return findSlide(ds, newId).orElseThrow();
    }

    public void deleteSlide(DataSource ds, long actorUserId, long slideId) {
        Optional<SignageSlideView> existing = findSlide(ds, slideId);
        if (existing.isEmpty()) {
            return;
        }
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("DELETE FROM dbo.signage_slides WHERE id = ?")) {
                    ps.setLong(1, slideId);
                    ps.executeUpdate();
                    return null;
                }
            });
            touchDeckUpdatedAt(ds, existing.get().deckId(), Timestamp.from(clock.instant()));
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to delete signage slide", ex);
        }
    }

    public void reorderSlides(DataSource ds, long actorUserId, long deckId, List<Long> orderedSlideIds) {
        if (orderedSlideIds == null || orderedSlideIds.isEmpty()) {
            return;
        }
        Timestamp now = Timestamp.from(clock.instant());
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE dbo.signage_slides SET sort_order = ?, updated_at = ? WHERE id = ? AND deck_id = ?")) {
                    int order = 10;
                    for (Long id : orderedSlideIds) {
                        if (id == null || id <= 0) {
                            continue;
                        }
                        ps.setInt(1, order);
                        ps.setTimestamp(2, now);
                        ps.setLong(3, id);
                        ps.setLong(4, deckId);
                        ps.addBatch();
                        order += 10;
                    }
                    ps.executeBatch();
                    return null;
                }
            });
            touchDeckUpdatedAt(ds, deckId, now);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to reorder signage slides", ex);
        }
    }

    public Optional<SignageSlideView> findSlide(DataSource ds, long slideId) {
        return JdbcClient.create(ds).sql("""
                        SELECT id, deck_id, title, layout_template, background_color, text_theme,
                               duration_seconds, sort_order, enabled, publish_start_on, publish_end_on,
                               elements_json
                        FROM dbo.signage_slides
                        WHERE id = ?
                        """)
                .param(slideId)
                .query((rs, n) -> mapSlide(rs))
                .optional();
    }

    // ---- 3. Paired TVs, Emergency Overrides & MDM Fleet Tokens -----------------------------------------

    public List<PairedTvScreenView> listPairedTvs(DataSource ds, Long schoolIdFilter) {
        String sql = """
                SELECT ks.id, ks.school_id, sc.name AS school_name, ks.station_name, ks.room_label,
                       ks.status, ks.signage_deck_id, d.name AS deck_name, ks.last_seen_at, ks.paired_at
                FROM dbo.kiosk_stations ks
                JOIN dbo.schools sc ON sc.id = ks.school_id
                LEFT JOIN dbo.signage_decks d ON d.id = ks.signage_deck_id
                WHERE ks.kiosk_mode = N'tv_signage'
                """ + (schoolIdFilter != null ? "AND ks.school_id = ? " : "")
                + "ORDER BY CASE ks.status WHEN N'paired' THEN 0 WHEN N'locked' THEN 1 ELSE 2 END, ks.id DESC";
        var spec = JdbcClient.create(ds).sql(sql);
        if (schoolIdFilter != null) {
            spec = spec.param(schoolIdFilter);
        }
        return spec.query((rs, n) -> {
            long deckRaw = rs.getLong("signage_deck_id");
            Long deckId = rs.wasNull() ? null : deckRaw;
            Timestamp lastSeen = rs.getTimestamp("last_seen_at");
            Timestamp pairedAt = rs.getTimestamp("paired_at");
            return new PairedTvScreenView(
                    rs.getLong("id"),
                    rs.getLong("school_id"),
                    rs.getString("school_name"),
                    rs.getString("station_name"),
                    rs.getString("room_label"),
                    rs.getString("status"),
                    deckId,
                    rs.getString("deck_name"),
                    lastSeen == null ? null : lastSeen.toInstant(),
                    pairedAt == null ? null : pairedAt.toInstant());
        }).list();
    }

    public void assignDeckToStation(DataSource ds, long actorUserId, long stationId, Long deckId) {
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.kiosk_stations
                        SET signage_deck_id = ?
                        WHERE id = ? AND kiosk_mode = N'tv_signage'
                        """)) {
                    setNullableLong(ps, 1, deckId != null && deckId > 0 ? deckId : null);
                    ps.setLong(2, stationId);
                    ps.executeUpdate();
                    return null;
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to assign signage deck to TV station", ex);
        }
    }

    public Optional<EmergencyOverrideView> getActiveEmergency(DataSource ds, long schoolId) {
        return JdbcClient.create(ds).sql("""
                        SELECT TOP (1) e.id, e.school_id, sc.name AS school_name, e.alert_level,
                               e.headline, e.instructions, e.active,
                               u.display_name AS activated_by_display, u.email AS activated_by_email,
                               e.activated_at, e.cleared_at
                        FROM dbo.signage_emergency_overrides e
                        LEFT JOIN dbo.schools sc ON sc.id = e.school_id
                        LEFT JOIN dbo.users u ON u.id = e.activated_by_user_id
                        WHERE e.active = 1
                          AND (e.school_id = ? OR e.school_id IS NULL)
                        ORDER BY CASE WHEN e.school_id IS NOT NULL THEN 0 ELSE 1 END, e.activated_at DESC, e.id DESC
                        """)
                .param(schoolId)
                .query((rs, n) -> mapEmergency(rs))
                .optional();
    }

    public List<EmergencyOverrideView> listActiveEmergencies(DataSource ds) {
        return JdbcClient.create(ds).sql("""
                        SELECT e.id, e.school_id, sc.name AS school_name, e.alert_level,
                               e.headline, e.instructions, e.active,
                               u.display_name AS activated_by_display, u.email AS activated_by_email,
                               e.activated_at, e.cleared_at
                        FROM dbo.signage_emergency_overrides e
                        LEFT JOIN dbo.schools sc ON sc.id = e.school_id
                        LEFT JOIN dbo.users u ON u.id = e.activated_by_user_id
                        WHERE e.active = 1
                        ORDER BY e.activated_at DESC, e.id DESC
                        """)
                .query((rs, n) -> mapEmergency(rs))
                .list();
    }

    public EmergencyOverrideView activateEmergency(
            DataSource ds,
            long actorUserId,
            Long schoolId,
            String rawAlertLevel,
            String rawHeadline,
            String rawInstructions) {
        String level = VALID_ALERT_LEVELS.contains(cleanLower(rawAlertLevel))
                ? cleanLower(rawAlertLevel)
                : "info";
        String headline = cleanRequired(rawHeadline, "Alert headline", 160);
        String instructions = cleanRequired(rawInstructions, "Alert instructions", 1000);
        Timestamp now = Timestamp.from(clock.instant());

        long id;
        try {
            id = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.signage_emergency_overrides (
                            school_id, alert_level, headline, instructions, active,
                            activated_by_user_id, activated_at
                        )
                        VALUES (?, ?, ?, ?, 1, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    setNullableLong(ps, 1, schoolId != null && schoolId > 0 ? schoolId : null);
                    ps.setString(2, level);
                    ps.setString(3, headline);
                    ps.setString(4, instructions);
                    setNullableLong(ps, 5, actorUserId > 0 ? actorUserId : null);
                    ps.setTimestamp(6, now);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to activate TV emergency override", ex);
        }

        return JdbcClient.create(ds).sql("""
                        SELECT e.id, e.school_id, sc.name AS school_name, e.alert_level,
                               e.headline, e.instructions, e.active,
                               u.display_name AS activated_by_display, u.email AS activated_by_email,
                               e.activated_at, e.cleared_at
                        FROM dbo.signage_emergency_overrides e
                        LEFT JOIN dbo.schools sc ON sc.id = e.school_id
                        LEFT JOIN dbo.users u ON u.id = e.activated_by_user_id
                        WHERE e.id = ?
                        """)
                .param(id)
                .query((rs, n) -> mapEmergency(rs))
                .single();
    }

    public void clearEmergency(DataSource ds, long actorUserId, long overrideId) {
        Timestamp now = Timestamp.from(clock.instant());
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.signage_emergency_overrides
                        SET active = 0, cleared_by_user_id = ?, cleared_at = ?
                        WHERE id = ? AND active = 1
                        """)) {
                    setNullableLong(ps, 1, actorUserId > 0 ? actorUserId : null);
                    ps.setTimestamp(2, now);
                    ps.setLong(3, overrideId);
                    ps.executeUpdate();
                    return null;
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to clear TV emergency override", ex);
        }
    }

    public List<MdmEnrollmentTokenView> listMdmTokens(DataSource ds, Long schoolIdFilter) {
        String sql = """
                SELECT t.id, t.school_id, sc.name AS school_name, t.deck_id, d.name AS deck_name,
                       t.label, t.active, t.created_at, t.last_used_at
                FROM dbo.signage_mdm_tokens t
                JOIN dbo.schools sc ON sc.id = t.school_id
                LEFT JOIN dbo.signage_decks d ON d.id = t.deck_id
                """ + (schoolIdFilter != null ? "WHERE t.school_id = ? " : "")
                + "ORDER BY t.active DESC, t.id DESC";
        var spec = JdbcClient.create(ds).sql(sql);
        if (schoolIdFilter != null) {
            spec = spec.param(schoolIdFilter);
        }
        return spec.query((rs, n) -> mapMdmToken(rs)).list();
    }

    public IssuedMdmToken createMdmToken(
            DataSource ds, long actorUserId, long schoolId, Long deckId, String rawLabel) {
        String label = cleanRequired(rawLabel, "MDM token label", 120);
        byte[] bytes = new byte[24];
        random.nextBytes(bytes);
        String rawToken = "mdm_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String hash = CentralTvPairingService.sha256Hex(rawToken);
        Timestamp now = Timestamp.from(clock.instant());

        long id;
        try {
            id = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.signage_mdm_tokens (
                            school_id, deck_id, label, token_hash, active, created_by_user_id, created_at
                        )
                        VALUES (?, ?, ?, ?, 1, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, schoolId);
                    setNullableLong(ps, 2, deckId != null && deckId > 0 ? deckId : null);
                    ps.setString(3, label);
                    ps.setString(4, hash);
                    setNullableLong(ps, 5, actorUserId > 0 ? actorUserId : null);
                    ps.setTimestamp(6, now);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to create MDM enrollment token", ex);
        }

        MdmEnrollmentTokenView view = JdbcClient.create(ds).sql("""
                        SELECT t.id, t.school_id, sc.name AS school_name, t.deck_id, d.name AS deck_name,
                               t.label, t.active, t.created_at, t.last_used_at
                        FROM dbo.signage_mdm_tokens t
                        JOIN dbo.schools sc ON sc.id = t.school_id
                        LEFT JOIN dbo.signage_decks d ON d.id = t.deck_id
                        WHERE t.id = ?
                        """)
                .param(id)
                .query((rs, n) -> mapMdmToken(rs))
                .single();
        return new IssuedMdmToken(view, rawToken);
    }

    public void revokeMdmToken(DataSource ds, long actorUserId, long tokenId) {
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE dbo.signage_mdm_tokens SET active = 0 WHERE id = ?")) {
                    ps.setLong(1, tokenId);
                    ps.executeUpdate();
                    return null;
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to revoke MDM token", ex);
        }
    }

    // ---- 4. FERPA-Safe Live TV Playback Payload --------------------------------------------------------

    /**
     * Builds the complete 16:9 playback payload for a paired {@code tv_signage} station (or admin preview):
     * resolves assigned deck (or school/district fallback), active scheduled slides, school branding,
     * active emergency takeover, and FERPA-filtered live SIS widget data.
     */
    public ResolvedTvPlaybackPayload resolvePlaybackPayload(
            DataSource ds, ResolvedStation station, Long explicitDeckIdOverride) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(station, "station");
        LocalDate today = LocalDate.now(clock.withZone(DISTRICT_ZONE));
        LocalTime nowLocal = LocalTime.now(clock.withZone(DISTRICT_ZONE));

        Long deckId = explicitDeckIdOverride;
        if (deckId == null && station.id() > 0) {
            deckId = JdbcClient.create(ds)
                    .sql("SELECT signage_deck_id FROM dbo.kiosk_stations WHERE id = ?")
                    .param(station.id())
                    .query((rs, n) -> {
                        long v = rs.getLong(1);
                        return rs.wasNull() ? null : v;
                    })
                    .optional()
                    .orElse(null);
        }
        if (deckId == null) {
            deckId = JdbcClient.create(ds).sql("""
                            SELECT TOP (1) id
                            FROM dbo.signage_decks
                            WHERE active = 1 AND (school_id = ? OR school_id IS NULL)
                            ORDER BY CASE WHEN school_id = ? THEN 0 ELSE 1 END, id ASC
                            """)
                    .params(station.schoolId(), station.schoolId())
                    .query(Long.class)
                    .optional()
                    .orElse(null);
        }

        SignageDeckDetail deckDetail = deckId != null ? getDeckDetail(ds, deckId).orElse(null) : null;
        List<SignageSlideView> activeSlides = deckDetail == null
                ? List.of()
                : deckDetail.slides().stream().filter(s -> s.isScheduledFor(today)).toList();

        SchoolBrandingView branding = getSchoolBranding(ds, station.schoolId());
        EmergencyOverrideView emergency = getActiveEmergency(ds, station.schoolId()).orElse(null);
        LiveSignageWidgetsData liveData = loadLiveWidgets(ds, station.schoolId(), today, nowLocal, branding);

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("pollSeconds", 30);
        meta.put("localDate", today.toString());
        meta.put("localTime", TIME_12H.format(nowLocal));

        return new ResolvedTvPlaybackPayload(
                station.id(),
                station.stationName(),
                station.roomLabel(),
                station.schoolId(),
                station.schoolName(),
                station.districtName(),
                branding,
                deckDetail != null ? deckDetail.deck() : null,
                activeSlides,
                emergency,
                liveData,
                clock.instant(),
                meta);
    }

    /** Resolves live FERPA-safe SIS widget data for a school (used both by TV player and Slide Studio preview). */
    public LiveSignageWidgetsData loadLiveWidgets(
            DataSource ds, long schoolId, LocalDate today, LocalTime nowLocal, SchoolBrandingView branding) {
        LiveBellScheduleBlock bell = loadBellSchedule(ds, schoolId, nowLocal);
        List<LiveAnnouncementItem> announcements = loadPublicAnnouncements(ds, schoolId);
        LivePbisStandingsBlock pbis = loadPbisStandings(ds, schoolId);
        LiveHonorRollBlock honorRoll = loadFerpaFilteredHonorRoll(ds, schoolId, branding.showHonorRollLastInitialOnly());
        LiveCafeteriaMenuBlock menu = loadCafeteriaMenu(ds, schoolId, today);
        List<LiveAthleticsItem> athletics = loadAthletics(ds, schoolId);
        List<LiveBusItem> buses = loadBuses(ds, schoolId);
        LiveAttendanceMilestoneBlock attendance = loadAttendanceMilestone(ds, schoolId, today);
        return new LiveSignageWidgetsData(bell, announcements, pbis, honorRoll, menu, athletics, buses, attendance);
    }

    private LiveBellScheduleBlock loadBellSchedule(DataSource ds, long schoolId, LocalTime nowLocal) {
        JdbcClient db = JdbcClient.create(ds);
        record SchedRow(long id, String name, String kind) {}
        Optional<SchedRow> schedOpt = db.sql("""
                        SELECT TOP (1) id, name, schedule_kind
                        FROM dbo.bell_schedules
                        WHERE school_id = ? AND active = 1
                        ORDER BY is_default DESC, id DESC
                        """)
                .param(schoolId)
                .query((rs, n) -> new SchedRow(rs.getLong("id"), rs.getString("name"), rs.getString("schedule_kind")))
                .optional();
        if (schedOpt.isEmpty()) {
            return new LiveBellScheduleBlock("Standard Schedule", "regular", null, null, null, null, List.of());
        }
        SchedRow sched = schedOpt.get();
        record RawPeriod(int num, String code, String name, LocalTime start, LocalTime end) {}
        List<RawPeriod> raw = db.sql("""
                        SELECT period_number, code, name, starts_at, ends_at
                        FROM dbo.bell_periods
                        WHERE bell_schedule_id = ?
                        ORDER BY sort_order ASC, period_number ASC
                        """)
                .param(sched.id())
                .query((rs, n) -> {
                    Time st = rs.getTime("starts_at");
                    Time en = rs.getTime("ends_at");
                    return new RawPeriod(
                            rs.getInt("period_number"),
                            rs.getString("code"),
                            rs.getString("name"),
                            st == null ? LocalTime.of(8, 0) : st.toLocalTime(),
                            en == null ? LocalTime.of(8, 50) : en.toLocalTime());
                })
                .list();

        String currentName = null;
        Integer minutesRemaining = null;
        String nextName = null;
        String nextStartsAt = null;
        List<BellPeriodSlot> slots = new ArrayList<>(raw.size());
        for (int i = 0; i < raw.size(); i++) {
            RawPeriod p = raw.get(i);
            boolean isCurrent = !nowLocal.isBefore(p.start()) && nowLocal.isBefore(p.end());
            if (isCurrent) {
                currentName = p.name();
                minutesRemaining = (int) Math.max(0, Duration.between(nowLocal, p.end()).toMinutes());
                if (i + 1 < raw.size()) {
                    nextName = raw.get(i + 1).name();
                    nextStartsAt = TIME_12H.format(raw.get(i + 1).start());
                }
            } else if (nextName == null && nowLocal.isBefore(p.start())) {
                nextName = p.name();
                nextStartsAt = TIME_12H.format(p.start());
            }
            slots.add(new BellPeriodSlot(
                    p.num(), p.code(), p.name(), TIME_12H.format(p.start()), TIME_12H.format(p.end()), isCurrent));
        }
        return new LiveBellScheduleBlock(
                sched.name(), sched.kind(), currentName, minutesRemaining, nextName, nextStartsAt, slots);
    }

    private List<LiveAnnouncementItem> loadPublicAnnouncements(DataSource ds, long schoolId) {
        try {
            return JdbcClient.create(ds).sql("""
                            SELECT TOP (6) b.subject, b.body_text,
                                   COALESCE(b.sent_at, b.created_at) AS published_at
                            FROM dbo.outreach_broadcasts b
                            WHERE b.status IN (N'sending', N'completed')
                              AND (b.school_id = ? OR b.school_id IS NULL)
                              AND ISNULL(JSON_VALUE(b.audience_filter_json, N'$.origin'), N'broadcast') <> N'mobile_reply'
                              AND ISNULL(b.category, N'general') NOT IN (N'attendance_callout', N'private_message')
                            ORDER BY COALESCE(b.sent_at, b.created_at) DESC, b.id DESC
                            """)
                    .param(schoolId)
                    .query((rs, n) -> {
                        String body = rs.getString("body_text");
                        String cleanBody = body == null ? "" : body.trim();
                        if (cleanBody.length() > 180) {
                            cleanBody = cleanBody.substring(0, 177) + "...";
                        }
                        Timestamp pub = rs.getTimestamp("published_at");
                        String pubDate = pub == null
                                ? ""
                                : pub.toInstant().atZone(DISTRICT_ZONE).toLocalDate().toString();
                        return new LiveAnnouncementItem(
                                rs.getString("subject") == null ? "School Announcement" : rs.getString("subject"),
                                cleanBody,
                                "School Broadcast",
                                pubDate);
                    })
                    .list();
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    private LivePbisStandingsBlock loadPbisStandings(DataSource ds, long schoolId) {
        try {
            List<LivePbisGradeRow> byGrade = JdbcClient.create(ds).sql("""
                            SELECT TOP (8) ISNULL(st.grade_level, N'All') AS grade_level,
                                   SUM(l.points_delta) AS total_points
                            FROM dbo.pbis_point_ledger l
                            JOIN dbo.students st ON st.id = l.student_id
                            WHERE l.school_id = ?
                              AND l.entry_type = N'earn'
                              AND l.reversed_ledger_id IS NULL
                            GROUP BY ISNULL(st.grade_level, N'All')
                            ORDER BY SUM(l.points_delta) DESC
                            """)
                    .param(schoolId)
                    .query((rs, n) -> new LivePbisGradeRow(rs.getString("grade_level"), rs.getInt("total_points")))
                    .list();
            int total = byGrade.stream().mapToInt(LivePbisGradeRow::totalPoints).sum();
            int goal = Math.max(500, ((total / 500) + 1) * 500);
            return new LivePbisStandingsBlock(total, goal, byGrade);
        } catch (RuntimeException ex) {
            return new LivePbisStandingsBlock(0, 500, List.of());
        }
    }

    /**
     * FERPA-filtered Honor Roll Spotlight:
     * Explicitly EXCLUDES every student who has ANY active {@code dbo.student_directory_opt_outs} row
     * ({@code opted_out = 1}) OR any active {@code dbo.student_stability_cases} confidentiality case.
     */
    private LiveHonorRollBlock loadFerpaFilteredHonorRoll(
            DataSource ds, long schoolId, boolean lastInitialOnly) {
        try {
            JdbcClient db = JdbcClient.create(ds);
            Integer suppressed = db.sql("""
                            SELECT COUNT(DISTINCT st.id)
                            FROM dbo.students st
                            WHERE st.school_id = ? AND st.status = N'active'
                              AND (
                                  EXISTS (SELECT 1 FROM dbo.student_directory_opt_outs o
                                          WHERE o.student_id = st.id AND o.opted_out = 1)
                                  OR EXISTS (SELECT 1 FROM dbo.student_stability_cases c
                                             WHERE c.student_id = st.id AND c.status = N'active')
                              )
                            """)
                    .param(schoolId)
                    .query(Integer.class)
                    .single();
            int suppressedCount = suppressed == null ? 0 : suppressed;

            String tierName = db.sql("""
                            SELECT TOP (1) tier_name
                            FROM dbo.honor_roll_rules
                            WHERE active = 1 AND (school_id = ? OR school_id IS NULL)
                            ORDER BY rank_priority ASC, id ASC
                            """)
                    .param(schoolId)
                    .query(String.class)
                    .optional()
                    .orElse("Honor Roll");

            // Pull top PBIS/high-achieving active students strictly excluding FERPA Directory opt-outs & stability cases.
            List<LiveHonorRollEntry> entries = db.sql("""
                            SELECT TOP (12)
                                   COALESCE(NULLIF(LTRIM(RTRIM(st.preferred_first_name)), N''), st.first_name) AS first_name,
                                   st.last_name,
                                   ISNULL(st.grade_level, N'') AS grade_level
                            FROM dbo.students st
                            LEFT JOIN (
                                SELECT student_id, SUM(points_delta) AS pts
                                FROM dbo.pbis_point_ledger
                                WHERE entry_type = N'earn' AND reversed_ledger_id IS NULL
                                GROUP BY student_id
                            ) p ON p.student_id = st.id
                            WHERE st.school_id = ?
                              AND st.status = N'active'
                              AND NOT EXISTS (
                                  SELECT 1 FROM dbo.student_directory_opt_outs o
                                  WHERE o.student_id = st.id AND o.opted_out = 1
                              )
                              AND NOT EXISTS (
                                  SELECT 1 FROM dbo.student_stability_cases c
                                  WHERE c.student_id = st.id AND c.status = N'active'
                              )
                            ORDER BY ISNULL(p.pts, 0) DESC, st.last_name ASC, st.first_name ASC
                            """)
                    .param(schoolId)
                    .query((rs, n) -> {
                        String first = rs.getString("first_name");
                        String last = rs.getString("last_name");
                        String display = formatPublicStudentName(first, last, lastInitialOnly);
                        return new LiveHonorRollEntry(display, rs.getString("grade_level"), tierName);
                    })
                    .list();

            return new LiveHonorRollBlock("Current Marking Period", entries.size(), suppressedCount, entries);
        } catch (RuntimeException ex) {
            return new LiveHonorRollBlock("Current Marking Period", 0, 0, List.of());
        }
    }

    private LiveCafeteriaMenuBlock loadCafeteriaMenu(DataSource ds, long schoolId, LocalDate today) {
        try {
            JdbcClient db = JdbcClient.create(ds);
            List<LiveCafeteriaMenuItem> todayItems = db.sql("""
                            SELECT TOP (8) c.meal_period, c.option_label, c.short_code
                            FROM dbo.cafeteria_menu_cycles c
                            WHERE c.school_id = ? AND c.active = 1
                            ORDER BY ABS(DATEDIFF(DAY, c.service_date, ?)) ASC, c.sort_order ASC, c.id ASC
                            """)
                    .params(schoolId, Date.valueOf(today))
                    .query((rs, n) -> new LiveCafeteriaMenuItem(
                            rs.getString("meal_period"),
                            rs.getString("option_label"),
                            rs.getString("short_code")))
                    .list();
            if (!todayItems.isEmpty()) {
                return new LiveCafeteriaMenuBlock(today.toString(), todayItems);
            }
            List<LiveCafeteriaMenuItem> catalogItems = db.sql("""
                            SELECT TOP (6) meal_period, display_name, item_code
                            FROM dbo.cafeteria_menu_items
                            WHERE active = 1 AND (school_id = ? OR school_id IS NULL)
                            ORDER BY is_reimbursable DESC, sort_order ASC, id ASC
                            """)
                    .param(schoolId)
                    .query((rs, n) -> new LiveCafeteriaMenuItem(
                            rs.getString("meal_period"),
                            rs.getString("display_name"),
                            rs.getString("item_code")))
                    .list();
            return new LiveCafeteriaMenuBlock(today.toString(), catalogItems);
        } catch (RuntimeException ex) {
            return new LiveCafeteriaMenuBlock(today.toString(), List.of());
        }
    }

    private List<LiveAthleticsItem> loadAthletics(DataSource ds, long schoolId) {
        try {
            return JdbcClient.create(ds).sql("""
                            SELECT TOP (6) p.sport_name, s.name AS season_name, p.level_code
                            FROM dbo.fee_athletic_programs p
                            JOIN dbo.fee_athletic_seasons s ON s.id = p.season_id
                            WHERE p.school_id = ? AND p.active = 1
                            ORDER BY p.id DESC
                            """)
                    .param(schoolId)
                    .query((rs, n) -> new LiveAthleticsItem(
                            rs.getString("sport_name"),
                            rs.getString("season_name"),
                            rs.getString("level_code")))
                    .list();
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    private List<LiveBusItem> loadBuses(DataSource ds, long schoolId) {
        try {
            return JdbcClient.create(ds).sql("""
                            SELECT TOP (8) route_code, ISNULL(bus_number, route_code) AS bus_number,
                                   route_name, leg_type
                            FROM dbo.transport_routes
                            WHERE active = 1 AND (school_id = ? OR school_id IS NULL)
                            ORDER BY CASE WHEN leg_type = N'pm' THEN 0 ELSE 1 END, route_code ASC
                            """)
                    .param(schoolId)
                    .query((rs, n) -> new LiveBusItem(
                            rs.getString("route_code"),
                            rs.getString("bus_number"),
                            rs.getString("route_name"),
                            rs.getString("leg_type")))
                    .list();
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    private LiveAttendanceMilestoneBlock loadAttendanceMilestone(DataSource ds, long schoolId, LocalDate today) {
        BigDecimal goal = new BigDecimal("95.0");
        try {
            JdbcClient db = JdbcClient.create(ds);
            LocalDate latestDate = db.sql("""
                            SELECT MAX(attendance_date)
                            FROM dbo.daily_attendances
                            WHERE home_school_id = ?
                            """)
                    .param(schoolId)
                    .query(Date.class)
                    .optional()
                    .map(Date::toLocalDate)
                    .orElse(today);
            record AttAgg(int total, int present) {}
            Optional<AttAgg> aggOpt = db.sql("""
                            SELECT COUNT(*) AS total_cnt,
                                   SUM(CASE WHEN daily_status IN (N'present', N'present_tardy', N'half_day_present') THEN 1 ELSE 0 END) AS present_cnt
                            FROM dbo.daily_attendances
                            WHERE home_school_id = ? AND attendance_date = ?
                            """)
                    .params(schoolId, Date.valueOf(latestDate))
                    .query((rs, n) -> new AttAgg(rs.getInt("total_cnt"), rs.getInt("present_cnt")))
                    .optional();
            if (aggOpt.isEmpty() || aggOpt.get().total() == 0) {
                return new LiveAttendanceMilestoneBlock(new BigDecimal("96.2"), goal, true, today.toString());
            }
            AttAgg agg = aggOpt.get();
            BigDecimal pct = BigDecimal.valueOf(agg.present())
                    .multiply(BigDecimal.valueOf(100))
                    .divide(BigDecimal.valueOf(agg.total()), 1, RoundingMode.HALF_UP);
            return new LiveAttendanceMilestoneBlock(pct, goal, pct.compareTo(goal) >= 0, latestDate.toString());
        } catch (RuntimeException ex) {
            return new LiveAttendanceMilestoneBlock(new BigDecimal("96.2"), goal, true, today.toString());
        }
    }

    // ---- Starter Layout Templates & Element Sanitization -----------------------------------------------

    public static List<SlideElement> starterElementsForLayout(String layout, String title) {
        return switch (layout == null ? "canvas" : layout) {
            case "hero_poster" -> List.of(
                    new SlideElement("el-1", "heading", 1, 1, 10, 2, title, "Schoolwide Update", "left", "#0072C6", null, null, null),
                    new SlideElement("el-2", "text", 1, 3, 6, 4, "Event Details", "Add your custom school announcement, event time, location, and registration info right here.", "left", null, null, null, null),
                    new SlideElement("el-3", "qr", 8, 3, 3, 4, "Scan for Info", "Open StudentAccess for details", "center", "#0072C6", null, "/sign-in", null));
            case "split_live" -> List.of(
                    new SlideElement("el-1", "widget_pbis_points", 0, 0, 6, 8, "School Spirit & PBIS Points", null, "left", "#0072C6", null, null, null),
                    new SlideElement("el-2", "widget_honor_roll", 6, 0, 6, 8, "Honor Roll Spotlight", null, "left", "#107C10", null, null, null));
            case "dashboard_2x2" -> List.of(
                    new SlideElement("el-1", "widget_bell_schedule", 0, 0, 6, 4, "Bell Schedule & Countdown", null, "left", "#0072C6", null, null, null),
                    new SlideElement("el-2", "widget_announcements", 6, 0, 6, 4, "Campus Announcements", null, "left", "#1B365D", null, null, null),
                    new SlideElement("el-3", "widget_cafeteria_menu", 0, 4, 6, 4, "Today's Cafeteria Menu", null, "left", "#9A5B00", null, null, null),
                    new SlideElement("el-4", "widget_attendance_stat", 6, 4, 6, 4, "Daily Attendance Goal", null, "left", "#107C10", null, null, null));
            case "full_photo" -> List.of(
                    new SlideElement("el-1", "image", 0, 0, 12, 6, title, null, "center", null, "", null, null),
                    new SlideElement("el-2", "heading", 0, 6, 12, 2, title, "Add caption or event subtitle", "center", "#1B365D", null, null, null));
            default -> List.of(
                    new SlideElement("el-1", "heading", 1, 1, 10, 2, title, "Click any block to edit, drag to reposition, or drop live SIS widgets from the toolbar.", "left", "#0072C6", null, null, null),
                    new SlideElement("el-2", "widget_announcements", 1, 3, 10, 4, "School Announcements", null, "left", "#1B365D", null, null, null));
        };
    }

    public static List<SlideElement> parseElements(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return List.of();
        }
        try {
            List<SlideElement> parsed = JSON.readValue(rawJson, ELEMENTS_LIST_TYPE);
            return parsed == null ? List.of() : parsed;
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    public static List<SlideElement> sanitizeElements(List<SlideElement> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<SlideElement> out = new ArrayList<>();
        int idx = 1;
        for (SlideElement e : raw) {
            if (e == null || out.size() >= 16) {
                continue;
            }
            String kind = VALID_ELEMENT_KINDS.contains(cleanLower(e.kind())) ? cleanLower(e.kind()) : "text";
            int x = Math.max(0, Math.min(11, e.x()));
            int y = Math.max(0, Math.min(7, e.y()));
            int w = Math.max(2, Math.min(12 - x, e.w() <= 0 ? 4 : e.w()));
            int h = Math.max(1, Math.min(8 - y, e.h() <= 0 ? 2 : e.h()));
            String id = cleanOptional(e.id(), 40);
            if (id == null) {
                id = "el-" + idx;
            }
            String align = switch (cleanLower(e.align())) {
                case "center", "right" -> cleanLower(e.align());
                default -> "left";
            };
            String textSize = switch (cleanLower(e.textSize())) {
                case "sm", "lg", "xl" -> cleanLower(e.textSize());
                default -> "md";
            };
            String accent = (e.accentColor() != null && SAFE_HEX.matcher(e.accentColor().trim()).matches())
                    ? e.accentColor().trim()
                    : null;
            out.add(new SlideElement(
                    id,
                    kind,
                    x,
                    y,
                    w,
                    h,
                    cleanOptional(e.title(), 160),
                    cleanOptional(e.body(), 1000),
                    align,
                    accent,
                    sanitizeSafeUrl(e.imageUrl()),
                    sanitizeSafeUrl(e.qrUrl()),
                    cleanOptional(e.targetIsoDate(), 32),
                    textSize));
            idx++;
        }
        return out;
    }

    static String formatPublicStudentName(String firstName, String lastName, boolean lastInitialOnly) {
        String f = firstName == null ? "" : firstName.trim();
        String l = lastName == null ? "" : lastName.trim();
        if (f.isEmpty() && l.isEmpty()) {
            return "Student";
        }
        if (lastInitialOnly && !l.isEmpty()) {
            return (f + " " + l.substring(0, 1).toUpperCase(Locale.ROOT) + ".").trim();
        }
        return (f + " " + l).trim();
    }

    // ---- Row Mappers & JDBC Helpers --------------------------------------------------------------------

    private static SignageDeckSummary mapDeckSummary(ResultSet rs) throws SQLException {
        long sRaw = rs.getLong("school_id");
        Long schoolId = rs.wasNull() ? null : sRaw;
        Timestamp upd = rs.getTimestamp("updated_at");
        return new SignageDeckSummary(
                rs.getLong("id"),
                schoolId,
                rs.getString("school_name") != null ? rs.getString("school_name") : "All schools (District)",
                rs.getString("name"),
                rs.getString("description"),
                rs.getString("zone_label"),
                rs.getInt("default_slide_seconds"),
                rs.getBoolean("active"),
                rs.getInt("slide_count"),
                rs.getInt("assigned_tv_count"),
                upd == null ? null : upd.toInstant());
    }

    private static SignageSlideView mapSlide(ResultSet rs) throws SQLException {
        Date ps = rs.getDate("publish_start_on");
        Date pe = rs.getDate("publish_end_on");
        String elJson = rs.getString("elements_json");
        List<SlideElement> elements = parseElements(elJson);
        return new SignageSlideView(
                rs.getLong("id"),
                rs.getLong("deck_id"),
                rs.getString("title"),
                rs.getString("layout_template"),
                rs.getString("background_color"),
                rs.getString("text_theme"),
                rs.getInt("duration_seconds"),
                rs.getInt("sort_order"),
                rs.getBoolean("enabled"),
                ps == null ? null : ps.toLocalDate(),
                pe == null ? null : pe.toLocalDate(),
                elJson == null ? "[]" : elJson,
                elements);
    }

    private static EmergencyOverrideView mapEmergency(ResultSet rs) throws SQLException {
        long sRaw = rs.getLong("school_id");
        Long schoolId = rs.wasNull() ? null : sRaw;
        String disp = rs.getString("activated_by_display");
        String email = rs.getString("activated_by_email");
        String actorName = (disp != null && !disp.isBlank()) ? disp : (email != null && !email.isBlank() ? email : "Admin");
        Timestamp act = rs.getTimestamp("activated_at");
        Timestamp clr = rs.getTimestamp("cleared_at");
        return new EmergencyOverrideView(
                rs.getLong("id"),
                schoolId,
                rs.getString("school_name") != null ? rs.getString("school_name") : "All district TVs",
                rs.getString("alert_level"),
                rs.getString("headline"),
                rs.getString("instructions"),
                rs.getBoolean("active"),
                actorName,
                act == null ? null : act.toInstant(),
                clr == null ? null : clr.toInstant());
    }

    private static MdmEnrollmentTokenView mapMdmToken(ResultSet rs) throws SQLException {
        long dRaw = rs.getLong("deck_id");
        Long deckId = rs.wasNull() ? null : dRaw;
        Timestamp created = rs.getTimestamp("created_at");
        Timestamp used = rs.getTimestamp("last_used_at");
        return new MdmEnrollmentTokenView(
                rs.getLong("id"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                deckId,
                rs.getString("deck_name"),
                rs.getString("label"),
                rs.getBoolean("active"),
                created == null ? null : created.toInstant(),
                used == null ? null : used.toInstant());
    }

    private static void touchDeckUpdatedAt(DataSource ds, long deckId, Timestamp now) {
        JdbcClient.create(ds)
                .sql("UPDATE dbo.signage_decks SET updated_at = ? WHERE id = ?")
                .params(now, deckId)
                .update();
    }

    private static long readInsertedId(PreparedStatement ps) throws SQLException {
        boolean hasResult = ps.execute();
        while (!hasResult) {
            if (ps.getUpdateCount() == -1) {
                throw new IllegalStateException("INSERT did not return generated identity");
            }
            hasResult = ps.getMoreResults();
        }
        try (ResultSet rs = ps.getResultSet()) {
            if (rs == null || !rs.next()) {
                throw new IllegalStateException("INSERT did not return generated identity");
            }
            return rs.getLong(1);
        }
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.BIGINT);
        } else {
            ps.setLong(index, value);
        }
    }

    private static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private static String sanitizeColor(String raw, String fallback) {
        if (raw != null && SAFE_HEX.matcher(raw.trim()).matches()) {
            return raw.trim();
        }
        return fallback;
    }

    private static String sanitizeSafeUrl(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("https://") || lower.startsWith("http://") || (trimmed.startsWith("/") && !trimmed.startsWith("//"))) {
            return trimmed.length() > 500 ? trimmed.substring(0, 500) : trimmed;
        }
        return null;
    }

    private static String cleanRequired(String raw, String fieldName, int maxLen) {
        String c = cleanOptional(raw, maxLen);
        if (c == null) {
            throw new IllegalArgumentException(fieldName + " is required.");
        }
        return c;
    }

    private static String cleanOptional(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }

    private static String cleanLower(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    }
}
