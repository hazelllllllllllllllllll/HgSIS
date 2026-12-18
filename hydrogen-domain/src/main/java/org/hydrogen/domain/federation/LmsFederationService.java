package org.hydrogen.domain.federation;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.federation.LmsFederationModels.ActiveUserRef;
import org.hydrogen.domain.federation.LmsFederationModels.ActorContext;
import org.hydrogen.domain.federation.LmsFederationModels.FederationSettingsView;
import org.hydrogen.domain.federation.LmsFederationModels.GradePassbackReceipt;
import org.hydrogen.domain.federation.LmsFederationModels.GradePassbackRequest;
import org.hydrogen.domain.federation.LmsFederationModels.LmsHomeSummary;
import org.hydrogen.domain.federation.LmsFederationModels.RecentPassbackRow;
import org.hydrogen.domain.federation.LmsFederationModels.SaveFederationSettingsRequest;
import org.hydrogen.domain.federation.LmsFederationModels.SchoolLmsTrackView;
import org.hydrogen.domain.federation.LmsFederationModels.SsoLaunchRedirect;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyMaterialZeroizer;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.dr.crypto.WrappedDek;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Domain service for Hydrogen SIS &harr; Hydrogen LMS Federation ({@code V074}):
 * <ul>
 *   <li>Manages singleton district Unified Suite Mode settings in {@code dbo.lms_federation_settings},
 *       encrypting the shared HMAC secret at rest with AES-256-GCM envelope v2 ({@link DistrictEnvelopeCipher});</li>
 *   <li>Verifies inbound LMS-to-SIS HMAC-SHA256 signatures in constant time ({@link MessageDigest#isEqual})
 *       with &plusmn;5 minute replay-protection skew checks;</li>
 *   <li>Records idempotent grade passbacks in {@code dbo.lms_grade_passbacks} and upserts matching
 *       {@code dbo.assignments} / {@code dbo.gradebook_scores} rows when {@code grade_passback_enabled = 1};</li>
 *   <li>Resolves the Unified Class Workspace {@code Coursework} pivot link when enabled.</li>
 * </ul>
 */
@Service
public class LmsFederationService {

    public static final String CRYPTO_PURPOSE_SHARED_SECRET = "lms-federation-shared-secret";
    public static final String PROP_FEDERATION_KEK = "hydrogen.federation.kek";
    public static final String PROP_FEDERATION_KEK_VERSION = "hydrogen.federation.kek-version";
    public static final String DEFAULT_KEK_VERSION = "kek-v1";
    public static final long HMAC_CLOCK_SKEW_SECONDS = 300L;
    public static final long SSO_LAUNCH_TTL_SECONDS = 60L;
    public static final String DEFAULT_LMS_NEXT_PATH = "/lms/";

    private static final int ENVELOPE_SCHEMA_VERSION = 2;
    private static final int MAX_LMS_URL_LENGTH = 500;
    private static final int MAX_SECRET_LENGTH = 512;
    private static final int MAX_LMS_NEXT_PATH_LENGTH = 2048;
    private static final int MAX_TRACK_LABEL_LENGTH = 80;
    private static final byte[] EMPTY_BODY = new byte[0];
    private static final String LMS_HOME_SUMMARY_PATH = "/api/federation/home-summary";
    private static final Duration LMS_CONNECT_TIMEOUT = Duration.ofMillis(1500);
    private static final Duration LMS_READ_TIMEOUT = Duration.ofMillis(2000);
    private static final Set<String> ADMIN_ROLE_KEYS = Set.of(
            "district_admin", "school_admin", "principal", "superintendent", "registrar");
    private static final Set<String> GUARDIAN_ROLE_KEYS = Set.of("guardian", "parent");
    private static final int SQL_INVALID_COLUMN_NAME = 207;
    private static final int SQL_INVALID_OBJECT_NAME = 208;
    private static final int SQL_UNIQUE_INDEX_VIOLATION = 2601;
    private static final int SQL_UNIQUE_KEY_VIOLATION = 2627;
    private static final String CONFORMANCE_KEK_LABEL = "hydrogen-conformance-only-lms-federation-kek";
    private static final BigDecimal MAX_POINTS = new BigDecimal("999999.99");

    private static final Logger log = LoggerFactory.getLogger(LmsFederationService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(LMS_CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private final DistrictEnvelopeCipher cipher;
    private final Clock clock;
    private final String lmsInternalUrl;
    private final ConcurrentHashMap<String, WrappedDek> dekCache = new ConcurrentHashMap<>();

    @Autowired
    public LmsFederationService(
            ObjectProvider<KeyRing> customKeyRing,
            Environment environment,
            @Value("${hydrogen.sis.lms-internal-url:}") String lmsInternalUrl) {
        this(buildCipher(environment, customKeyRing), Clock.systemUTC(), lmsInternalUrl);
    }

    public LmsFederationService(ObjectProvider<KeyRing> customKeyRing, Environment environment) {
        this(buildCipher(environment, customKeyRing), Clock.systemUTC(), null);
    }

    public LmsFederationService(DistrictEnvelopeCipher cipher, Clock clock) {
        this(cipher, clock, null);
    }

    public LmsFederationService(DistrictEnvelopeCipher cipher, Clock clock, String lmsInternalUrl) {
        this.cipher = Objects.requireNonNull(cipher, "cipher");
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.lmsInternalUrl = normalizeInternalUrl(lmsInternalUrl);
    }

    public LmsFederationService(KeyRing keyRing, Clock clock) {
        this(new DistrictEnvelopeCipher(Objects.requireNonNull(keyRing, "keyRing")), clock, null);
    }

    // ---- 1. Permission & Settings Management -----------------------------------------------------------

    /** Returns {@code true} when {@code actorUserId} holds active {@code integrations.lms_federation_manage}. */
    public boolean hasManagePermission(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return false;
        }
        try {
            Long count = JdbcClient.create(ds).sql("""
                            SELECT COUNT(*)
                            FROM dbo.user_role_assignments ura
                            JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id
                            JOIN dbo.users u ON u.id = ura.user_id
                            WHERE ura.user_id = ?
                              AND ura.active = 1
                              AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                              AND u.status = N'active'
                              AND rp.permission_key COLLATE DATABASE_DEFAULT = ?
                            """)
                    .params(actorUserId, LmsFederationModels.PERM_MANAGE)
                    .query(Long.class)
                    .single();
            return count != null && count > 0;
        } catch (DataAccessException ex) {
            if (isMissingObjectOrColumn(ex)) {
                return false;
            }
            throw ex;
        }
    }

    /**
     * Loads the write-only district LMS federation settings view. Gracefully returns disabled defaults on
     * pre-V074 databases.
     */
    public FederationSettingsView loadSettings(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<RawSettingsRow> rowOpt = loadRawSettings(jdbc);
        if (rowOpt.isEmpty()) {
            return FederationSettingsView.DISABLED_DEFAULT;
        }
        RawSettingsRow row = rowOpt.get();
        return new FederationSettingsView(
                row.enabled(),
                row.lmsBaseUrl(),
                row.sharedSecretCiphertext() != null && !row.sharedSecretCiphertext().isBlank(),
                row.courseworkTabEnabled(),
                row.gradePassbackEnabled(),
                row.updatedAt());
    }

    /** Convenience overload delegating to {@link #saveSettings(DataSource, ActorContext, SaveFederationSettingsRequest)}. */
    public FederationSettingsView saveSettings(
            DataSource ds, long actorUserId, SaveFederationSettingsRequest req) {
        return saveSettings(ds, new ActorContext(actorUserId), req);
    }

    /**
     * Validates and persists district LMS federation settings under {@link ActorContextConnection} audit attribution.
     * Requires {@code integrations.lms_federation_manage}. Blank secret input preserves the existing encrypted secret
     * unless {@code clearSecret} is {@code true}.
     */
    public FederationSettingsView saveSettings(
            DataSource ds, ActorContext actor, SaveFederationSettingsRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        if (actor == null || actor.userId() <= 0 || !hasManagePermission(ds, actor.userId())) {
            throw new SecurityException("Missing required permission: " + LmsFederationModels.PERM_MANAGE);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        if (!hasFederationTables(jdbc)) {
            throw new IllegalStateException("LMS federation settings require district migration V074.");
        }

        String normalizedUrl = validateAndNormalizeLmsBaseUrl(req.lmsBaseUrl());
        if (req.enabled() && normalizedUrl == null) {
            throw new IllegalArgumentException(
                    "Enter a valid Hydrogen LMS base URL (https:// or http://localhost) before enabling Unified Suite Mode.");
        }

        RawSettingsRow existing = loadRawSettings(jdbc).orElse(null);
        String slug = resolveDistrictSlug(jdbc);

        String effectiveCiphertext;
        if (req.clearSecret()) {
            effectiveCiphertext = null;
        } else if (req.newSharedSecretOrNull() != null && !req.newSharedSecretOrNull().isBlank()) {
            String trimmedSecret = req.newSharedSecretOrNull().trim();
            if (trimmedSecret.length() > MAX_SECRET_LENGTH) {
                throw new IllegalArgumentException("Shared federation secret must be at most " + MAX_SECRET_LENGTH + " characters.");
            }
            effectiveCiphertext = encryptValue(
                    slug, CRYPTO_PURPOSE_SHARED_SECRET, sharedSecretAadContext(slug), trimmedSecret);
        } else {
            effectiveCiphertext = existing != null ? existing.sharedSecretCiphertext() : null;
        }

        if (req.enabled() && (effectiveCiphertext == null || effectiveCiphertext.isBlank())) {
            throw new IllegalArgumentException(
                    "Configure a shared HMAC secret before enabling Unified Suite Mode.");
        }

        String finalCiphertext = effectiveCiphertext;
        try {
            new ActorContextConnection(ds).callAs(actor.userId(), conn -> {
                int updated;
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.lms_federation_settings
                        SET enabled = ?,
                            lms_base_url = ?,
                            shared_secret_ciphertext = ?,
                            coursework_tab_enabled = ?,
                            grade_passback_enabled = ?,
                            updated_by_user_id = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = 1
                        """)) {
                    ps.setBoolean(1, req.enabled());
                    setNullableString(ps, 2, normalizedUrl);
                    setNullableString(ps, 3, finalCiphertext);
                    ps.setBoolean(4, req.courseworkTabEnabled());
                    ps.setBoolean(5, req.gradePassbackEnabled());
                    ps.setLong(6, actor.userId());
                    updated = ps.executeUpdate();
                }
                if (updated == 0) {
                    try (PreparedStatement ins = conn.prepareStatement("""
                            INSERT INTO dbo.lms_federation_settings
                                (id, enabled, lms_base_url, shared_secret_ciphertext,
                                 coursework_tab_enabled, grade_passback_enabled, updated_by_user_id, updated_at)
                            VALUES (1, ?, ?, ?, ?, ?, ?, SYSUTCDATETIME())
                            """)) {
                        ins.setBoolean(1, req.enabled());
                        setNullableString(ins, 2, normalizedUrl);
                        setNullableString(ins, 3, finalCiphertext);
                        ins.setBoolean(4, req.courseworkTabEnabled());
                        ins.setBoolean(5, req.gradePassbackEnabled());
                        ins.setLong(6, actor.userId());
                        ins.executeUpdate();
                    }
                }
                return null;
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to save LMS federation settings", ex);
        }

        return loadSettings(ds);
    }

    /**
     * Resolves the Unified Class Workspace {@code Coursework} pivot link for {@code sectionId}, or {@code null}
     * when federation or the Coursework tab is disabled or unconfigured.
     */
    public String resolveCourseworkUrl(DataSource ds, long sectionId) {
        if (ds == null || sectionId <= 0) {
            return null;
        }
        FederationSettingsView settings = loadSettings(ds);
        if (!settings.enabled() || !settings.courseworkTabEnabled()
                || settings.lmsBaseUrl() == null || settings.lmsBaseUrl().isBlank()) {
            return null;
        }
        String base = stripTrailingSlashes(settings.lmsBaseUrl().trim());
        return base + "/lms/classes/" + sectionId + "/coursework";
    }

    /** Resolves an active SIS user by case-insensitive email address for federated LMS requests. */
    public Optional<ActiveUserRef> findActiveUserByEmail(DataSource ds, String email) {
        Objects.requireNonNull(ds, "ds");
        if (email == null || email.isBlank()) {
            return Optional.empty();
        }
        return JdbcClient.create(ds).sql("""
                        SELECT TOP (1) id, email, display_name
                        FROM dbo.users
                        WHERE LOWER(email) = LOWER(?)
                          AND status = N'active'
                        ORDER BY id ASC
                        """)
                .param(email.trim())
                .query((rs, n) -> new ActiveUserRef(
                        rs.getLong("id"),
                        rs.getString("email"),
                        rs.getString("display_name")))
                .optional();
    }

    // ---- 1b. SIS -> LMS Single Sign-On Launch Handoff --------------------------------------------------

    /**
     * Returns {@code true} when LMS federation is enabled and fully configured (base URL and shared secret
     * present) for the given district database. Safe to call during sign-in routing; returns {@code false}
     * if settings are absent or incomplete.
     */
    public boolean isFederationActive(DataSource ds) {
        if (ds == null) {
            return false;
        }
        Optional<RawSettingsRow> settingsOpt = loadRawSettings(JdbcClient.create(ds));
        if (settingsOpt.isEmpty()) {
            return false;
        }
        RawSettingsRow settings = settingsOpt.get();
        return settings.enabled()
                && settings.lmsBaseUrl() != null && !settings.lmsBaseUrl().isBlank()
                && settings.sharedSecretCiphertext() != null && !settings.sharedSecretCiphertext().isBlank();
    }

    // ---- 1c. Per-School LMS Tracks & Unified Home Summary (V078) ---------------------------------------

    /** Lists all active schools in the district with their per-school LMS toggle and track label. */
    public List<SchoolLmsTrackView> listSchoolLmsTracks(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        try {
            return jdbc.sql("""
                            SELECT id, name, state_school_code, track_label, lms_enabled
                            FROM dbo.schools
                            WHERE active = 1
                            ORDER BY name ASC, id ASC
                            """)
                    .query((rs, n) -> new SchoolLmsTrackView(
                            rs.getLong("id"),
                            safeStr(rs.getString("name")),
                            trimToNull(rs.getString("state_school_code"), 20),
                            trimToNull(rs.getString("track_label"), MAX_TRACK_LABEL_LENGTH),
                            rs.getBoolean("lms_enabled")))
                    .list();
        } catch (DataAccessException ex) {
            if (isMissingObjectOrColumn(ex)) {
                return jdbc.sql("""
                                SELECT id, name, state_school_code
                                FROM dbo.schools
                                WHERE active = 1
                                ORDER BY name ASC, id ASC
                                """)
                        .query((rs, n) -> new SchoolLmsTrackView(
                                rs.getLong("id"),
                                safeStr(rs.getString("name")),
                                trimToNull(rs.getString("state_school_code"), 20),
                                null,
                                true))
                        .list();
            }
            throw ex;
        }
    }

    /**
     * Lists active schools accessible to {@code userId}:
     * <ul>
     *   <li>District-wide role holders ({@code school_id IS NULL}) see all active schools;</li>
     *   <li>School-scoped role holders see their assigned active schools;</li>
     *   <li>Portal-only guardians and student portal accounts see their linked active student(s)' schools.</li>
     * </ul>
     */
    public List<SchoolLmsTrackView> listAccessibleSchoolTracks(DataSource ds, long userId) {
        if (ds == null || userId <= 0) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        try {
            return jdbc.sql("""
                            SELECT s.id,
                                   s.name,
                                   s.state_school_code,
                                   s.track_label,
                                   s.lms_enabled
                            FROM dbo.schools AS s
                            WHERE s.active = 1
                              AND EXISTS (
                                  SELECT 1
                                  FROM dbo.users AS u
                                  WHERE u.id = ?
                                    AND u.status = N'active'
                              )
                              AND (
                                  EXISTS (
                                      SELECT 1
                                      FROM dbo.user_role_assignments AS ura
                                      WHERE ura.user_id = ?
                                        AND ura.active = 1
                                        AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                                        AND (ura.school_id IS NULL OR ura.school_id = s.id)
                                  )
                                  OR EXISTS (
                                      SELECT 1
                                      FROM dbo.guardians AS g
                                      JOIN dbo.student_guardians AS sg ON sg.guardian_id = g.id AND sg.ended_at IS NULL
                                      JOIN dbo.students AS st ON st.id = sg.student_id
                                      WHERE g.user_id = ?
                                        AND st.status = N'active'
                                        AND st.school_id = s.id
                                  )
                                  OR EXISTS (
                                      SELECT 1
                                      FROM dbo.students AS st
                                      JOIN dbo.users AS su ON su.id = ? AND su.status = N'active'
                                      WHERE st.status = N'active'
                                        AND st.school_id = s.id
                                        AND (
                                            TRY_CAST(JSON_VALUE(st.custom_fields_json, N'$.portalUserId') AS BIGINT) = su.id
                                            OR (st.edlink_id IS NOT NULL
                                                AND su.edlink_id IS NOT NULL
                                                AND st.edlink_id COLLATE DATABASE_DEFAULT = su.edlink_id COLLATE DATABASE_DEFAULT)
                                            OR EXISTS (
                                                SELECT 1
                                                FROM dbo.student_portal_accounts AS spa
                                                WHERE spa.student_id = st.id
                                                  AND spa.user_id = su.id
                                                  AND spa.enabled = 1
                                            )
                                        )
                                  )
                              )
                            ORDER BY s.name ASC, s.id ASC
                            """)
                    .params(userId, userId, userId, userId)
                    .query((rs, n) -> new SchoolLmsTrackView(
                            rs.getLong("id"),
                            safeStr(rs.getString("name")),
                            trimToNull(rs.getString("state_school_code"), 20),
                            trimToNull(rs.getString("track_label"), MAX_TRACK_LABEL_LENGTH),
                            rs.getBoolean("lms_enabled")))
                    .list();
        } catch (DataAccessException ex) {
            if (isMissingObjectOrColumn(ex)) {
                return jdbc.sql("""
                                SELECT s.id,
                                       s.name,
                                       s.state_school_code
                                FROM dbo.schools AS s
                                WHERE s.active = 1
                                  AND EXISTS (
                                      SELECT 1
                                      FROM dbo.user_role_assignments AS ura
                                      JOIN dbo.users AS u ON u.id = ura.user_id
                                      WHERE ura.user_id = ?
                                        AND ura.active = 1
                                        AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                                        AND u.status = N'active'
                                        AND (ura.school_id IS NULL OR ura.school_id = s.id)
                                  )
                                ORDER BY s.name ASC, s.id ASC
                                """)
                        .param(userId)
                        .query((rs, n) -> new SchoolLmsTrackView(
                                rs.getLong("id"),
                                safeStr(rs.getString("name")),
                                trimToNull(rs.getString("state_school_code"), 20),
                                null,
                                true))
                        .list();
            }
            throw ex;
        }
    }

    /**
     * Returns {@code true} when {@code userId} holds an active district-wide role ({@code school_id IS NULL})
     * and the district has more than one active school.
     */
    public boolean hasDistrictWideScope(DataSource ds, long userId) {
        if (ds == null || userId <= 0) {
            return false;
        }
        try {
            Integer result = JdbcClient.create(ds).sql("""
                            SELECT CASE
                                WHEN EXISTS (
                                    SELECT 1
                                    FROM dbo.user_role_assignments AS ura
                                    JOIN dbo.users AS u ON u.id = ura.user_id
                                    WHERE ura.user_id = ?
                                      AND ura.active = 1
                                      AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                                      AND ura.school_id IS NULL
                                      AND u.status = N'active'
                                )
                                AND (SELECT COUNT(*) FROM dbo.schools WHERE active = 1) > 1
                                THEN 1 ELSE 0
                            END
                            """)
                    .param(userId)
                    .query(Integer.class)
                    .single();
            return result != null && result == 1;
        } catch (DataAccessException ex) {
            if (isMissingObjectOrColumn(ex)) {
                return false;
            }
            throw ex;
        }
    }

    /**
     * Persists per-school {@code lms_enabled} flags and optional {@code track_label} values on
     * {@code dbo.schools} inside {@link ActorContextConnection} audit attribution.
     * Requires {@code integrations.lms_federation_manage}.
     */
    public void saveSchoolLmsTracks(
            DataSource ds,
            ActorContext actor,
            Map<Long, Boolean> enabledBySchoolId,
            Map<Long, String> trackLabelsBySchoolId) {
        Objects.requireNonNull(ds, "ds");
        if (actor == null || actor.userId() <= 0 || !hasManagePermission(ds, actor.userId())) {
            throw new SecurityException("Missing required permission: " + LmsFederationModels.PERM_MANAGE);
        }
        Set<Long> schoolIds = new LinkedHashSet<>();
        if (enabledBySchoolId != null) {
            for (Long id : enabledBySchoolId.keySet()) {
                if (id != null && id > 0) {
                    schoolIds.add(id);
                }
            }
        }
        if (trackLabelsBySchoolId != null) {
            for (Long id : trackLabelsBySchoolId.keySet()) {
                if (id != null && id > 0) {
                    schoolIds.add(id);
                }
            }
        }
        if (schoolIds.isEmpty()) {
            return;
        }

        try {
            new ActorContextConnection(ds).callAs(actor.userId(), conn -> {
                boolean originalAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    try (PreparedStatement updBoth = conn.prepareStatement("""
                                    UPDATE dbo.schools
                                    SET lms_enabled = ?,
                                        track_label = ?,
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ? AND active = 1
                                    """);
                            PreparedStatement updEnabledOnly = conn.prepareStatement("""
                                    UPDATE dbo.schools
                                    SET lms_enabled = ?,
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ? AND active = 1
                                    """);
                            PreparedStatement updLabelOnly = conn.prepareStatement("""
                                    UPDATE dbo.schools
                                    SET track_label = ?,
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ? AND active = 1
                                    """)) {
                        for (Long schoolId : schoolIds) {
                            boolean hasEnabled = enabledBySchoolId != null && enabledBySchoolId.containsKey(schoolId);
                            boolean hasLabel = trackLabelsBySchoolId != null && trackLabelsBySchoolId.containsKey(schoolId);
                            if (hasEnabled && hasLabel) {
                                updBoth.setBoolean(1, Boolean.TRUE.equals(enabledBySchoolId.get(schoolId)));
                                setNullableString(updBoth, 2, trimToNull(trackLabelsBySchoolId.get(schoolId), MAX_TRACK_LABEL_LENGTH));
                                updBoth.setLong(3, schoolId);
                                updBoth.executeUpdate();
                            } else if (hasEnabled) {
                                updEnabledOnly.setBoolean(1, Boolean.TRUE.equals(enabledBySchoolId.get(schoolId)));
                                updEnabledOnly.setLong(2, schoolId);
                                updEnabledOnly.executeUpdate();
                            } else if (hasLabel) {
                                setNullableString(updLabelOnly, 1, trimToNull(trackLabelsBySchoolId.get(schoolId), MAX_TRACK_LABEL_LENGTH));
                                updLabelOnly.setLong(2, schoolId);
                                updLabelOnly.executeUpdate();
                            }
                        }
                    }
                    conn.commit();
                    return null;
                } catch (SQLException | RuntimeException ex) {
                    try {
                        conn.rollback();
                    } catch (SQLException suppressed) {
                        ex.addSuppressed(suppressed);
                    }
                    if (ex instanceof RuntimeException rt) {
                        throw rt;
                    }
                    throw ex;
                } finally {
                    try {
                        conn.setAutoCommit(originalAutoCommit);
                    } catch (SQLException ignored) {
                        // Best-effort cleanup.
                    }
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to save per-school LMS track settings", ex);
        }
    }

    /**
     * Returns {@code true} when LMS federation is active for the district AND:
     * <ul>
     *   <li>for district-wide scope ({@code activeSchoolId == null}), at least one active school has {@code lms_enabled = 1};</li>
     *   <li>for a single active school ({@code activeSchoolId != null}), that school has {@code lms_enabled = 1}.</li>
     * </ul>
     */
    public boolean isLmsEnabledForScope(DataSource ds, Long activeSchoolId) {
        if (!isFederationActive(ds)) {
            return false;
        }
        if (activeSchoolId != null && activeSchoolId <= 0) {
            return false;
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        try {
            Integer result;
            if (activeSchoolId == null) {
                result = jdbc.sql("""
                                SELECT CASE WHEN EXISTS (
                                    SELECT 1 FROM dbo.schools WHERE active = 1 AND lms_enabled = 1
                                ) THEN 1 ELSE 0 END
                                """)
                        .query(Integer.class)
                        .single();
            } else {
                result = jdbc.sql("""
                                SELECT CASE WHEN EXISTS (
                                    SELECT 1 FROM dbo.schools WHERE id = ? AND active = 1 AND lms_enabled = 1
                                ) THEN 1 ELSE 0 END
                                """)
                        .param(activeSchoolId)
                        .query(Integer.class)
                        .single();
            }
            return result != null && result == 1;
        } catch (DataAccessException ex) {
            if (isMissingObjectOrColumn(ex)) {
                return true;
            }
            throw ex;
        }
    }

    /**
     * Fetches a compact live LMS home summary from Hydrogen LMS over HMAC-SHA256-signed
     * {@code GET /api/federation/home-summary?actorEmail=...} with tight 1.5s connect / 2s read timeouts.
     * Strictly fail-open: returns {@link LmsHomeSummary#unavailable(String)} on any network, timeout,
     * configuration, or non-200 error so SIS {@code /home} never slows down or fails.
     */
    public LmsHomeSummary fetchLmsHomeSummary(DataSource ds, String actorEmail, String fallbackSchoolName) {
        if (!isFederationActive(ds)) {
            return LmsHomeSummary.unavailable(fallbackSchoolName);
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<RawSettingsRow> settingsOpt = loadRawSettings(jdbc);
        if (settingsOpt.isEmpty()) {
            return LmsHomeSummary.unavailable(fallbackSchoolName);
        }
        RawSettingsRow settings = settingsOpt.get();
        if (!settings.enabled()
                || settings.lmsBaseUrl() == null || settings.lmsBaseUrl().isBlank()
                || settings.sharedSecretCiphertext() == null || settings.sharedSecretCiphertext().isBlank()) {
            return LmsHomeSummary.unavailable(fallbackSchoolName);
        }

        String effectiveBase = (lmsInternalUrl != null && !lmsInternalUrl.isBlank())
                ? lmsInternalUrl
                : stripTrailingSlashes(settings.lmsBaseUrl().trim());
        String slug = resolveDistrictSlug(jdbc);

        byte[] secretBytes;
        try {
            secretBytes = decryptValueBytes(
                    settings.sharedSecretCiphertext(),
                    slug,
                    CRYPTO_PURPOSE_SHARED_SECRET,
                    sharedSecretAadContext(slug));
        } catch (RuntimeException ex) {
            log.debug("Failed to decrypt LMS federation shared secret for home summary in district {}: {}", slug, ex.getMessage());
            return LmsHomeSummary.unavailable(fallbackSchoolName);
        }
        if (secretBytes == null || isBlankUtf8(secretBytes)) {
            KeyMaterialZeroizer.wipe(secretBytes);
            return LmsHomeSummary.unavailable(fallbackSchoolName);
        }

        String encodedEmail = URLEncoder.encode(actorEmail == null ? "" : actorEmail.trim(), StandardCharsets.UTF_8);
        String signedTarget = LMS_HOME_SUMMARY_PATH + "?actorEmail=" + encodedEmail;
        String ts = String.valueOf(clock.instant().getEpochSecond());
        String nonce = java.util.UUID.randomUUID().toString();
        byte[] canonical = canonicalSigningInput(ts, "GET", signedTarget, EMPTY_BODY);
        String signatureHeader;
        try {
            byte[] digest = hmacSha256(secretBytes, canonical);
            signatureHeader = "sha256=" + HexFormat.of().formatHex(digest);
        } finally {
            KeyMaterialZeroizer.wipe(secretBytes);
        }

        try {
            URI uri = URI.create(effectiveBase + signedTarget);
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(LMS_READ_TIMEOUT)
                    .header("X-Hydrogen-Timestamp", ts)
                    .header("X-Hydrogen-Signature", signatureHeader)
                    .header("X-Hydrogen-Nonce", nonce)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                log.debug("LMS home summary returned HTTP {} for district {}", response.statusCode(), slug);
                return LmsHomeSummary.unavailable(fallbackSchoolName);
            }
            JsonNode root = JSON.readTree(response.body());
            if (root == null || !root.isObject()) {
                return LmsHomeSummary.unavailable(fallbackSchoolName);
            }
            String schoolName = root.path("schoolName").asString("");
            if (schoolName.isBlank()) {
                schoolName = fallbackSchoolName == null ? "" : fallbackSchoolName;
            }
            String actorRole = root.path("actorRole").asString("");
            return new LmsHomeSummary(
                    true,
                    schoolName,
                    actorRole,
                    root.path("pendingGradingCount").asInt(0),
                    root.path("openAlertsCount").asInt(0),
                    root.path("openHelpRequestsCount").asInt(0),
                    root.path("activeStudentsOnline").asInt(0),
                    root.path("onSiteTodayCount").asInt(0),
                    root.path("missingTwoWayCount").asInt(0),
                    root.path("activeCoursesCount").asInt(0),
                    root.path("activeEnrollmentsCount").asInt(0),
                    root.path("totalStudentsCount").asInt(0),
                    root.path("pinOnlyStudentsCount").asInt(0),
                    root.path("actionCenterRunsToday").asInt(0));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.debug("Interrupted fetching LMS home summary for district {}: {}", slug, ex.getMessage());
            return LmsHomeSummary.unavailable(fallbackSchoolName);
        } catch (Exception ex) {
            log.debug("LMS home summary unavailable for district {}: {}", slug, ex.getMessage());
            return LmsHomeSummary.unavailable(fallbackSchoolName);
        }
    }

    /**
     * Mints a short-lived (60s) HMAC-SHA256-signed SSO launch redirect URL for an active SIS user
     * transitioning into Hydrogen LMS.
     *
     * <p>Returns {@link Optional#empty()} when LMS federation is disabled, {@code lms_base_url} or the shared
     * secret is unconfigured, or {@code actorUserId} is not an active user in {@code dbo.users}.
     */
    public Optional<SsoLaunchRedirect> mintSsoLaunchRedirect(
            DataSource ds, String districtSlug, long actorUserId, String requestedNextPath) {
        if (ds == null || actorUserId <= 0) {
            return Optional.empty();
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<RawSettingsRow> settingsOpt = loadRawSettings(jdbc);
        if (settingsOpt.isEmpty()) {
            return Optional.empty();
        }
        RawSettingsRow settings = settingsOpt.get();
        if (!settings.enabled()
                || settings.lmsBaseUrl() == null || settings.lmsBaseUrl().isBlank()
                || settings.sharedSecretCiphertext() == null || settings.sharedSecretCiphertext().isBlank()) {
            return Optional.empty();
        }

        Optional<ActiveUserRef> userOpt = findActiveUserById(jdbc, actorUserId);
        if (userOpt.isEmpty()) {
            return Optional.empty();
        }
        ActiveUserRef user = userOpt.get();
        if (user.email() == null || user.email().isBlank()) {
            return Optional.empty();
        }

        List<String> activeRoleKeys = loadActiveRoleKeys(jdbc, actorUserId);
        String lmsRole = activeRoleKeys.isEmpty()
                ? resolvePortalFallbackLmsRole(jdbc, actorUserId)
                : mapSisRolesToLmsRole(activeRoleKeys);
        String nextPath = sanitizeLmsNextPath(requestedNextPath);
        String dbSlug = resolveDistrictSlug(jdbc);
        String effectiveSlug = (districtSlug != null && !districtSlug.isBlank())
                ? districtSlug.trim()
                : dbSlug;

        byte[] secretBytes;
        try {
            secretBytes = decryptValueBytes(
                    settings.sharedSecretCiphertext(),
                    dbSlug,
                    CRYPTO_PURPOSE_SHARED_SECRET,
                    sharedSecretAadContext(dbSlug));
        } catch (RuntimeException ex) {
            log.warn("Failed to decrypt LMS federation shared secret for SSO launch in district {}", dbSlug);
            return Optional.empty();
        }
        if (secretBytes == null || isBlankUtf8(secretBytes)) {
            KeyMaterialZeroizer.wipe(secretBytes);
            return Optional.empty();
        }

        String jti = UUID.randomUUID().toString();
        Instant expiresAt = clock.instant().plusSeconds(SSO_LAUNCH_TTL_SECONDS).truncatedTo(ChronoUnit.SECONDS);
        String trimmedEmail = user.email().trim();
        String displayName = (user.displayName() != null && !user.displayName().isBlank())
                ? user.displayName().trim()
                : trimmedEmail;

        ObjectNode payload = JSON.createObjectNode();
        payload.put("v", 1);
        payload.put("jti", jti);
        payload.put("email", trimmedEmail);
        payload.put("displayName", displayName);
        payload.put("role", lmsRole);
        payload.put("sisUserId", user.userId());
        payload.put("districtSlug", effectiveSlug);
        payload.put("exp", expiresAt.getEpochSecond());
        payload.put("next", nextPath);

        byte[] jsonBytes = JSON.writeValueAsBytes(payload);
        String payloadB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(jsonBytes);
        byte[] sigBytes;
        try {
            sigBytes = hmacSha256(secretBytes, payloadB64.getBytes(StandardCharsets.UTF_8));
        } finally {
            KeyMaterialZeroizer.wipe(secretBytes);
        }

        String sigHex = HexFormat.of().formatHex(sigBytes);
        String token = payloadB64 + "." + sigHex;
        String baseUrl = stripTrailingSlashes(settings.lmsBaseUrl().trim());
        String redirectUrl = baseUrl + "/lms/sso/callback?token=" + URLEncoder.encode(token, StandardCharsets.UTF_8);

        return Optional.of(new SsoLaunchRedirect(redirectUrl, jti, expiresAt, lmsRole, nextPath));
    }

    /**
     * Sanitizes a requested relative path inside Hydrogen LMS for SSO launch handoff.
     * Allows only safe relative {@code /...} paths (rejecting {@code //}, backslashes, ASCII control
     * characters, and embedded {@code ://} schemes), defaulting to {@value #DEFAULT_LMS_NEXT_PATH}.
     */
    public static String sanitizeLmsNextPath(String rawNextPath) {
        if (rawNextPath == null) {
            return DEFAULT_LMS_NEXT_PATH;
        }
        String candidate = rawNextPath.trim();
        if (candidate.isEmpty() || candidate.length() > MAX_LMS_NEXT_PATH_LENGTH) {
            return DEFAULT_LMS_NEXT_PATH;
        }
        for (int i = 0; i < candidate.length(); i++) {
            char c = candidate.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '\\') {
                return DEFAULT_LMS_NEXT_PATH;
            }
        }
        if (!candidate.startsWith("/") || candidate.startsWith("//") || candidate.contains("://")) {
            return DEFAULT_LMS_NEXT_PATH;
        }
        return candidate;
    }

    /** Maps a user's active SIS {@code role_key} list to the highest-priority Hydrogen LMS role. */
    static String mapSisRolesToLmsRole(List<String> sisRoleKeys) {
        if (sisRoleKeys == null || sisRoleKeys.isEmpty()) {
            return "mentor";
        }
        String bestRole = null;
        int bestPriority = 0;
        for (String rawKey : sisRoleKeys) {
            if (rawKey == null || rawKey.isBlank()) {
                continue;
            }
            String key = rawKey.trim().toLowerCase(Locale.ROOT);
            String mapped;
            int priority;
            if (ADMIN_ROLE_KEYS.contains(key)) {
                mapped = "admin";
                priority = 4;
            } else if (GUARDIAN_ROLE_KEYS.contains(key)) {
                mapped = "guardian";
                priority = 2;
            } else if ("student".equals(key)) {
                mapped = "student";
                priority = 1;
            } else {
                mapped = "mentor";
                priority = 3;
            }
            if (priority > bestPriority) {
                bestPriority = priority;
                bestRole = mapped;
            }
        }
        return bestRole != null ? bestRole : "mentor";
    }

    /**
     * Resolves an LMS role for accounts without staff {@code dbo.user_role_assignments} rows:
     * guardians map to {@code guardian}, student portal accounts map to {@code student}, and any
     * remaining active directory users fall back to {@code mentor}.
     */
    private static String resolvePortalFallbackLmsRole(JdbcClient jdbc, long actorUserId) {
        Integer isGuardian = jdbc.sql(
                        "SELECT CASE WHEN EXISTS (SELECT 1 FROM dbo.guardians WHERE user_id = ?) THEN 1 ELSE 0 END")
                .param(actorUserId)
                .query(Integer.class)
                .single();
        if (isGuardian != null && isGuardian == 1) {
            return "guardian";
        }
        Integer isStudent = jdbc.sql("""
                        SELECT CASE WHEN EXISTS (
                            SELECT 1 FROM dbo.students
                            WHERE status = N'active'
                              AND TRY_CAST(JSON_VALUE(custom_fields_json, N'$.portalUserId') AS BIGINT) = ?
                        ) THEN 1 ELSE 0 END
                        """)
                .param(actorUserId)
                .query(Integer.class)
                .single();
        if (isStudent != null && isStudent == 1) {
            return "student";
        }
        return "mentor";
    }

    // ---- 2. Constant-Time HMAC-SHA256 Verification -----------------------------------------------------

    /**
     * Computes the canonical federation HMAC-SHA256 signature header value ({@code "sha256=<64-char-hex>"})
     * over {@code "<timestamp>\n<METHOD>\n<path>\n<sha256Hex(body)>"}.
     */
    public static String computeHmacSignature(
            String secret, String timestamp, String method, String path, byte[] body) {
        Objects.requireNonNull(secret, "secret");
        Objects.requireNonNull(timestamp, "timestamp");
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(path, "path");
        byte[] canonical = canonicalSigningInput(timestamp.trim(), method, path, body);
        byte[] digest = hmacSha256(secret.getBytes(StandardCharsets.UTF_8), canonical);
        return "sha256=" + HexFormat.of().formatHex(digest);
    }

    /**
     * Verifies an inbound LMS-to-SIS HMAC-SHA256 signature using constant-time {@link MessageDigest#isEqual}.
     * Rejects missing/disabled settings, missing secret, malformed timestamps, and clock skew &gt; 5 minutes.
     */
    public boolean verifyHmacSignature(
            DataSource ds,
            String timestampHeader,
            String signatureHeader,
            String method,
            String path,
            byte[] body) {
        if (ds == null
                || timestampHeader == null || timestampHeader.isBlank()
                || signatureHeader == null || signatureHeader.isBlank()
                || method == null || method.isBlank()
                || path == null || path.isBlank()) {
            return false;
        }
        String trimmedTs = timestampHeader.trim();
        Optional<Instant> parsedTs = parseTimestamp(trimmedTs);
        if (parsedTs.isEmpty()) {
            return false;
        }
        long driftSeconds = Math.abs(ChronoUnit.SECONDS.between(parsedTs.get(), clock.instant()));
        if (driftSeconds > HMAC_CLOCK_SKEW_SECONDS) {
            return false;
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<RawSettingsRow> settingsOpt = loadRawSettings(jdbc);
        if (settingsOpt.isEmpty()) {
            return false;
        }
        RawSettingsRow settings = settingsOpt.get();
        if (!settings.enabled()
                || settings.sharedSecretCiphertext() == null
                || settings.sharedSecretCiphertext().isBlank()) {
            return false;
        }

        String slug = resolveDistrictSlug(jdbc);
        String secret;
        try {
            secret = decryptValue(
                    settings.sharedSecretCiphertext(),
                    slug,
                    CRYPTO_PURPOSE_SHARED_SECRET,
                    sharedSecretAadContext(slug));
        } catch (RuntimeException ex) {
            log.warn("Failed to decrypt LMS federation shared secret for district {}", slug);
            return false;
        }
        if (secret == null || secret.isBlank()) {
            return false;
        }

        byte[] canonical = canonicalSigningInput(trimmedTs, method, path, body);
        byte[] expectedDigest = hmacSha256(secret.getBytes(StandardCharsets.UTF_8), canonical);

        String normalizedHeader = stripSignaturePrefix(signatureHeader.trim());
        if (normalizedHeader.isEmpty()) {
            return false;
        }
        if (normalizedHeader.length() == 64 && normalizedHeader.matches("^[0-9a-fA-F]{64}$")) {
            byte[] providedDigest = HexFormat.of().parseHex(normalizedHeader);
            return MessageDigest.isEqual(expectedDigest, providedDigest);
        }
        try {
            byte[] providedBase64 = Base64.getDecoder().decode(normalizedHeader);
            if (providedBase64.length == expectedDigest.length) {
                return MessageDigest.isEqual(expectedDigest, providedBase64);
            }
        } catch (IllegalArgumentException ignored) {
            // Invalid encoding -> reject.
        }
        return false;
    }

    // ---- 3. Idempotent Gradebook Passback & Recent Audit Listing ---------------------------------------

    /**
     * Records an inbound LMS grade passback idempotently on {@code idempotency_key}. Verifies the student is
     * actively enrolled in {@code sectionId}, persists the passback ledger row in {@code dbo.lms_grade_passbacks},
     * and upserts the matching {@code dbo.assignments} and {@code dbo.gradebook_scores} rows in the section's
     * active open grading period when {@code grade_passback_enabled = 1}.
     */
    public GradePassbackReceipt recordAndApplyPassback(DataSource ds, GradePassbackRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");

        String idempotencyKey = trimToNull(req.idempotencyKey(), 128);
        if (idempotencyKey == null) {
            throw new IllegalArgumentException("idempotencyKey is required.");
        }
        if (req.sectionId() <= 0) {
            throw new IllegalArgumentException("sectionId must be positive.");
        }
        if (req.studentId() <= 0) {
            throw new IllegalArgumentException("studentId must be positive.");
        }
        String externalKey = trimToNull(req.externalAssignmentKey(), 128);
        if (externalKey == null) {
            throw new IllegalArgumentException("externalAssignmentKey is required.");
        }
        String assignmentTitle = trimToNull(req.assignmentTitle(), 200);
        if (assignmentTitle == null) {
            throw new IllegalArgumentException("assignmentTitle is required.");
        }
        String categoryName = trimToNull(req.categoryName(), 120);
        if (req.pointsPossible() == null
                || req.pointsPossible().compareTo(BigDecimal.ZERO) < 0
                || req.pointsPossible().compareTo(MAX_POINTS) > 0) {
            throw new IllegalArgumentException("pointsPossible must be between 0.00 and 999999.99.");
        }
        BigDecimal pointsPossible = req.pointsPossible().setScale(2, RoundingMode.HALF_UP);
        BigDecimal pointsEarned = null;
        if (req.pointsEarned() != null) {
            if (req.pointsEarned().compareTo(BigDecimal.ZERO) < 0
                    || req.pointsEarned().compareTo(MAX_POINTS) > 0) {
                throw new IllegalArgumentException("pointsEarned must be between 0.00 and 999999.99.");
            }
            pointsEarned = req.pointsEarned().setScale(2, RoundingMode.HALF_UP);
        }
        String status = normalizePassbackStatus(req.status());
        String letterGrade = trimToNull(req.letterGrade(), 16);
        Instant gradedAt = req.gradedAt() != null ? req.gradedAt() : clock.instant();

        JdbcClient jdbc = JdbcClient.create(ds);
        if (!hasFederationTables(jdbc)) {
            throw new IllegalStateException("LMS grade passback requires district migration V074.");
        }

        // Fast idempotency pre-check before touching enrollment or gradebook tables.
        Optional<Long> existingId = findPassbackIdByIdempotencyKey(jdbc, idempotencyKey);
        if (existingId.isPresent()) {
            return new GradePassbackReceipt(
                    true, true, existingId.get(), "Duplicate grade passback ignored (idempotent).");
        }

        // Verify the student is actively enrolled in the target section.
        Integer enrolled = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.student_schedules
                        WHERE section_id = ?
                          AND student_id = ?
                          AND status = N'active'
                        """)
                .params(req.sectionId(), req.studentId())
                .query(Integer.class)
                .single();
        if (enrolled == null || enrolled == 0) {
            throw new IllegalArgumentException(
                    "Student " + req.studentId() + " is not actively enrolled in section " + req.sectionId() + ".");
        }

        FederationSettingsView settings = loadSettings(ds);
        Timestamp gradedTs = Timestamp.valueOf(LocalDateTime.ofInstant(gradedAt, ZoneOffset.UTC));
        LocalDate gradedDate = gradedAt.atOffset(ZoneOffset.UTC).toLocalDate();

        try (Connection conn = ds.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                long passbackId;
                try (PreparedStatement ins = conn.prepareStatement("""
                        INSERT INTO dbo.lms_grade_passbacks (
                            idempotency_key, section_id, student_id, external_assignment_key,
                            assignment_title, category_name, points_earned, points_possible,
                            status, is_final_grade, letter_grade, graded_at
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ins.setString(1, idempotencyKey);
                    ins.setLong(2, req.sectionId());
                    ins.setLong(3, req.studentId());
                    ins.setString(4, externalKey);
                    ins.setString(5, assignmentTitle);
                    setNullableString(ins, 6, categoryName);
                    setNullableDecimal(ins, 7, pointsEarned);
                    ins.setBigDecimal(8, pointsPossible);
                    ins.setString(9, status);
                    ins.setBoolean(10, req.isFinalGrade());
                    setNullableString(ins, 11, letterGrade);
                    ins.setTimestamp(12, gradedTs);
                    passbackId = readInsertedId(ins);
                } catch (SQLException ex) {
                    if (isUniqueConstraintViolation(ex)) {
                        conn.rollback();
                        long dupId = findPassbackIdByIdempotencyKey(jdbc, idempotencyKey).orElse(0L);
                        return new GradePassbackReceipt(
                                true, true, dupId, "Duplicate grade passback ignored (idempotent).");
                    }
                    throw ex;
                }

                boolean applied = false;
                if (settings.gradePassbackEnabled()) {
                    Long gradingPeriodId = resolveOpenGradingPeriodId(conn, req.sectionId(), gradedDate);
                    if (gradingPeriodId != null) {
                        Long categoryId = categoryName != null
                                ? resolveOrCreateCategoryId(conn, req.sectionId(), categoryName)
                                : null;
                        long assignmentId = upsertAssignment(
                                conn, req.sectionId(), gradingPeriodId, categoryId,
                                externalKey, assignmentTitle, pointsPossible);
                        long scoreId = upsertGradebookScore(
                                conn, assignmentId, req.studentId(), pointsEarned, status);

                        try (PreparedStatement upd = conn.prepareStatement("""
                                UPDATE dbo.lms_grade_passbacks
                                SET applied_assignment_id = ?,
                                    applied_score_id = ?
                                WHERE id = ?
                                """)) {
                            upd.setLong(1, assignmentId);
                            upd.setLong(2, scoreId);
                            upd.setLong(3, passbackId);
                            upd.executeUpdate();
                        }
                        applied = true;
                    }
                }

                conn.commit();
                String message = applied
                        ? "Grade passback recorded and applied to SIS gradebook."
                        : "Grade passback recorded (gradebook auto-apply skipped).";
                return new GradePassbackReceipt(true, false, passbackId, message);
            } catch (SQLException | RuntimeException ex) {
                try {
                    conn.rollback();
                } catch (SQLException suppressed) {
                    ex.addSuppressed(suppressed);
                }
                if (ex instanceof RuntimeException rt) {
                    throw rt;
                }
                throw new IllegalStateException("Failed to record LMS grade passback", ex);
            } finally {
                try {
                    conn.setAutoCommit(originalAutoCommit);
                } catch (SQLException ignored) {
                    // Best-effort connection cleanup.
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Database error during LMS grade passback", ex);
        }
    }

    /** Lists the most recent LMS grade passbacks (clamped to {@code 1..200}) for the District settings UI. */
    public List<RecentPassbackRow> listRecentPassbacks(DataSource ds, int limit) {
        Objects.requireNonNull(ds, "ds");
        int capped = limit <= 0 ? 50 : Math.min(limit, 200);
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!hasFederationTables(jdbc)) {
            return List.of();
        }
        try {
            return jdbc.sql("""
                            SELECT TOP (?)
                                   p.id,
                                   p.idempotency_key,
                                   p.section_id,
                                   c.course_code,
                                   c.title AS course_title,
                                   s.section_number,
                                   p.student_id,
                                   st.first_name,
                                   st.last_name,
                                   p.external_assignment_key,
                                   p.assignment_title,
                                   p.category_name,
                                   p.points_earned,
                                   p.points_possible,
                                   p.status,
                                   p.is_final_grade,
                                   p.letter_grade,
                                   p.graded_at,
                                   p.received_at,
                                   p.applied_assignment_id,
                                   p.applied_score_id
                            FROM dbo.lms_grade_passbacks AS p
                            JOIN dbo.sections AS s ON s.id = p.section_id
                            JOIN dbo.courses AS c ON c.id = s.course_id
                            JOIN dbo.students AS st ON st.id = p.student_id
                            ORDER BY p.received_at DESC, p.id DESC
                            """)
                    .param(capped)
                    .query((rs, n) -> {
                        String secLabel = safeStr(rs.getString("course_code")) + " "
                                + safeStr(rs.getString("course_title")) + " (\u00A7"
                                + safeStr(rs.getString("section_number")) + ")";
                        String studentName = (safeStr(rs.getString("last_name")) + ", "
                                + safeStr(rs.getString("first_name"))).trim();
                        long appAssign = rs.getLong("applied_assignment_id");
                        Long appliedAssignmentId = rs.wasNull() ? null : appAssign;
                        long appScore = rs.getLong("applied_score_id");
                        Long appliedScoreId = rs.wasNull() ? null : appScore;
                        return new RecentPassbackRow(
                                rs.getLong("id"),
                                rs.getString("idempotency_key"),
                                rs.getLong("section_id"),
                                secLabel.trim(),
                                rs.getLong("student_id"),
                                studentName,
                                rs.getString("external_assignment_key"),
                                rs.getString("assignment_title"),
                                rs.getString("category_name"),
                                rs.getBigDecimal("points_earned"),
                                rs.getBigDecimal("points_possible"),
                                rs.getString("status"),
                                rs.getBoolean("is_final_grade"),
                                rs.getString("letter_grade"),
                                readUtcInstant(rs, "graded_at"),
                                readUtcInstant(rs, "received_at"),
                                appliedAssignmentId,
                                appliedScoreId);
                    })
                    .list();
        } catch (DataAccessException ex) {
            if (isMissingObjectOrColumn(ex)) {
                return List.of();
            }
            throw ex;
        }
    }

    // ---- Gradebook Upsert Helpers ----------------------------------------------------------------------

    private static Long resolveOpenGradingPeriodId(Connection conn, long sectionId, LocalDate targetDate)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) gp.id
                FROM dbo.sections s
                JOIN dbo.grading_periods gp
                  ON gp.school_year_id = s.school_year_id
                 AND (gp.school_id IS NULL
                      OR gp.school_id = COALESCE(s.host_school_id, s.school_id)
                      OR gp.school_id = s.school_id)
                 AND (gp.term_id IS NULL OR s.term_id IS NULL OR gp.term_id = s.term_id)
                WHERE s.id = ?
                  AND gp.status = N'open'
                ORDER BY CASE WHEN ? BETWEEN gp.starts_on AND gp.ends_on THEN 0 ELSE 1 END,
                         CASE WHEN gp.school_id IS NOT NULL THEN 0 ELSE 1 END,
                         CASE WHEN gp.term_id IS NOT NULL THEN 0 ELSE 1 END,
                         gp.starts_on DESC,
                         gp.id DESC
                """)) {
            ps.setLong(1, sectionId);
            ps.setDate(2, Date.valueOf(targetDate));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private static Long resolveOrCreateCategoryId(Connection conn, long sectionId, String rawCategoryName)
            throws SQLException {
        String name = trimToNull(rawCategoryName, 100);
        if (name == null) {
            return null;
        }
        try (PreparedStatement find = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.assignment_categories
                WHERE section_id = ? AND active = 1 AND LOWER(name) = LOWER(?)
                ORDER BY id ASC
                """)) {
            find.setLong(1, sectionId);
            find.setString(2, name);
            try (ResultSet rs = find.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong(1);
                }
            }
        }
        try (PreparedStatement ins = conn.prepareStatement("""
                INSERT INTO dbo.assignment_categories
                    (section_id, name, weight_percent, drop_lowest, sort_order, active)
                VALUES (?, ?, 0.000, 0, 100, 1);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """)) {
            ins.setLong(1, sectionId);
            ins.setString(2, name);
            return readInsertedId(ins);
        }
    }

    private static long upsertAssignment(
            Connection conn,
            long sectionId,
            long gradingPeriodId,
            Long categoryId,
            String externalKey,
            String title,
            BigDecimal pointsPossible) throws SQLException {
        // 1. Check if a previous passback for (section_id, external_assignment_key) already linked an active assignment.
        Long existingAssignmentId = null;
        try (PreparedStatement prev = conn.prepareStatement("""
                SELECT TOP (1) a.id
                FROM dbo.lms_grade_passbacks p
                JOIN dbo.assignments a ON a.id = p.applied_assignment_id
                WHERE p.section_id = ?
                  AND p.external_assignment_key = ?
                  AND p.applied_assignment_id IS NOT NULL
                  AND a.section_id = ?
                  AND a.active = 1
                ORDER BY p.id DESC
                """)) {
            prev.setLong(1, sectionId);
            prev.setString(2, externalKey);
            prev.setLong(3, sectionId);
            try (ResultSet rs = prev.executeQuery()) {
                if (rs.next()) {
                    existingAssignmentId = rs.getLong(1);
                }
            }
        }

        // 2. Otherwise match by (section_id, grading_period_id, title) when active.
        if (existingAssignmentId == null) {
            try (PreparedStatement byTitle = conn.prepareStatement("""
                    SELECT TOP (1) id
                    FROM dbo.assignments
                    WHERE section_id = ?
                      AND grading_period_id = ?
                      AND active = 1
                      AND title = ?
                    ORDER BY id ASC
                    """)) {
                byTitle.setLong(1, sectionId);
                byTitle.setLong(2, gradingPeriodId);
                byTitle.setString(3, title);
                try (ResultSet rs = byTitle.executeQuery()) {
                    if (rs.next()) {
                        existingAssignmentId = rs.getLong(1);
                    }
                }
            }
        }

        if (existingAssignmentId != null) {
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.assignments
                    SET title = ?,
                        points_possible = ?,
                        category_id = COALESCE(?, category_id),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ? AND section_id = ?
                    """)) {
                upd.setString(1, title);
                upd.setBigDecimal(2, pointsPossible);
                setNullableLong(upd, 3, categoryId);
                upd.setLong(4, existingAssignmentId);
                upd.setLong(5, sectionId);
                upd.executeUpdate();
            }
            return existingAssignmentId;
        }

        try (PreparedStatement ins = conn.prepareStatement("""
                INSERT INTO dbo.assignments (
                    section_id, grading_period_id, category_id, title, description,
                    points_possible, published, published_at, counts_in_grade, extra_credit,
                    sort_order, active
                )
                VALUES (?, ?, ?, ?, ?, ?, 1, SYSUTCDATETIME(), 1, 0, 100, 1);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """)) {
            ins.setLong(1, sectionId);
            ins.setLong(2, gradingPeriodId);
            setNullableLong(ins, 3, categoryId);
            ins.setString(4, title);
            ins.setString(5, "Synced from Hydrogen LMS (" + externalKey + ")");
            ins.setBigDecimal(6, pointsPossible);
            return readInsertedId(ins);
        }
    }

    private static long upsertGradebookScore(
            Connection conn,
            long assignmentId,
            long studentId,
            BigDecimal pointsEarned,
            String passbackStatus) throws SQLException {
        String gradebookStatus = mapPassbackStatusToGradebookStatus(passbackStatus);
        Long existingScoreId = null;
        try (PreparedStatement find = conn.prepareStatement("""
                SELECT id
                FROM dbo.gradebook_scores
                WHERE assignment_id = ? AND student_id = ?
                """)) {
            find.setLong(1, assignmentId);
            find.setLong(2, studentId);
            try (ResultSet rs = find.executeQuery()) {
                if (rs.next()) {
                    existingScoreId = rs.getLong(1);
                }
            }
        }

        if (existingScoreId != null) {
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.gradebook_scores
                    SET raw_score = ?,
                        status_code = ?,
                        recorded_at = SYSUTCDATETIME(),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                setNullableDecimal(upd, 1, pointsEarned);
                upd.setString(2, gradebookStatus);
                upd.setLong(3, existingScoreId);
                upd.executeUpdate();
            }
            return existingScoreId;
        }

        try (PreparedStatement ins = conn.prepareStatement("""
                INSERT INTO dbo.gradebook_scores (assignment_id, student_id, raw_score, status_code)
                VALUES (?, ?, ?, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """)) {
            ins.setLong(1, assignmentId);
            ins.setLong(2, studentId);
            setNullableDecimal(ins, 3, pointsEarned);
            ins.setString(4, gradebookStatus);
            return readInsertedId(ins);
        }
    }

    static String mapPassbackStatusToGradebookStatus(String passbackStatus) {
        return switch (passbackStatus) {
            case "missing" -> "missing";
            case "excused" -> "exempt";
            case "incomplete" -> "incomplete";
            default -> "scored";
        };
    }

    // ---- Encryption & Validation Helpers ---------------------------------------------------------------

    public static String sharedSecretAadContext(String districtSlug) {
        return normalizeSlug(districtSlug) + "|lms_federation_settings|1|shared_secret";
    }

    static String validateAndNormalizeLmsBaseUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return null;
        }
        String trimmed = stripTrailingSlashes(rawUrl.trim());
        if (trimmed.length() > MAX_LMS_URL_LENGTH) {
            throw new IllegalArgumentException("LMS base URL must be at most " + MAX_LMS_URL_LENGTH + " characters.");
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("LMS base URL is not a valid URL.", ex);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("LMS base URL must include a valid host.");
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("LMS base URL must not contain embedded credentials.");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("LMS base URL must not contain query parameters or fragments.");
        }
        if ("https".equals(scheme)) {
            return trimmed;
        }
        if ("http".equals(scheme) && isLocalhostHost(host)) {
            return trimmed;
        }
        throw new IllegalArgumentException(
                "LMS base URL must use https:// (or http://localhost / http://127.0.0.1 for local development).");
    }

    private static boolean isLocalhostHost(String rawHost) {
        String h = rawHost.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        return "localhost".equals(h) || "127.0.0.1".equals(h) || "::1".equals(h);
    }

    private static String normalizePassbackStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("status is required (scored, missing, excused, or incomplete).");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!LmsFederationModels.VALID_PASSBACK_STATUSES.contains(normalized)) {
            throw new IllegalArgumentException("Unsupported passback status: " + raw);
        }
        return normalized;
    }

    private String encryptValue(String districtSlug, String purpose, String aadContext, String plaintext) {
        String cacheKey = districtSlug + "|" + purpose;
        WrappedDek dek = dekCache.compute(cacheKey, (k, existing) -> {
            if (existing == null || cipher.needsRewrap(existing)) {
                return cipher.generateDek(districtSlug, purpose);
            }
            return existing;
        });
        byte[] ct = cipher.encrypt(dek, plaintext.getBytes(StandardCharsets.UTF_8), aadContext);
        ObjectNode node = JSON.createObjectNode();
        node.put("v", ENVELOPE_SCHEMA_VERSION);
        node.put("dek", dek.encode());
        node.put("ct", Base64.getUrlEncoder().withoutPadding().encodeToString(ct));
        return JSON.writeValueAsString(node);
    }

    private String decryptValue(String envelopeJson, String expectedSlug, String expectedPurpose, String expectedAad) {
        byte[] plain = decryptValueBytes(envelopeJson, expectedSlug, expectedPurpose, expectedAad);
        try {
            return new String(plain, StandardCharsets.UTF_8);
        } finally {
            KeyMaterialZeroizer.wipe(plain);
        }
    }

    private byte[] decryptValueBytes(String envelopeJson, String expectedSlug, String expectedPurpose, String expectedAad) {
        if (envelopeJson == null || envelopeJson.isBlank()) {
            throw new EnvelopeCryptoException("Encrypted federation secret is empty.");
        }
        JsonNode root;
        try {
            root = JSON.readTree(envelopeJson);
        } catch (RuntimeException ex) {
            throw new EnvelopeCryptoException("Encrypted federation secret envelope is malformed.", ex);
        }
        if (root == null || root.path("v").asInt(-1) != ENVELOPE_SCHEMA_VERSION) {
            throw new EnvelopeCryptoException("Unsupported federation secret envelope version.");
        }
        WrappedDek dek = WrappedDek.decode(root.path("dek").asString(""));
        if (!dek.districtSlug().equals(expectedSlug) || !expectedPurpose.equals(dek.purpose())) {
            throw new EnvelopeCryptoException("Federation secret envelope binding mismatch.");
        }
        byte[] ct = Base64.getUrlDecoder().decode(root.path("ct").asString(""));
        return cipher.decrypt(dek, ct, expectedAad);
    }

    private static DistrictEnvelopeCipher buildCipher(
            Environment environment, ObjectProvider<KeyRing> customKeyRing) {
        KeyRing provided = customKeyRing != null ? customKeyRing.getIfAvailable() : null;
        if (provided != null) {
            return new DistrictEnvelopeCipher(provided);
        }
        String version = environment.getProperty(PROP_FEDERATION_KEK_VERSION, DEFAULT_KEK_VERSION).trim();
        for (String prop : List.of(
                PROP_FEDERATION_KEK,
                "hydrogen.auth.secret-key",
                "hydrogen.transportation.sftp.kek",
                "hydrogen.sped.clinical-notes.kek")) {
            String rawBase64 = environment.getProperty(prop, "");
            if (rawBase64 != null && !rawBase64.isBlank()) {
                byte[] raw = Base64.getDecoder().decode(rawBase64.trim());
                try {
                    return new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey(version, raw)));
                } finally {
                    KeyMaterialZeroizer.wipe(raw);
                }
            }
        }
        if (environment.acceptsProfiles(Profiles.of("conformance", "test"))) {
            byte[] key = sha256(CONFORMANCE_KEK_LABEL + ":" + version);
            try {
                return new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey(version, key)));
            } finally {
                KeyMaterialZeroizer.wipe(key);
            }
        }
        if (isFirstRunSetup(environment)) {
            KeyEncryptionKey locked = KeyEncryptionKey.generate(version);
            locked.destroy();
            return new DistrictEnvelopeCipher(KeyRing.of(locked));
        }
        throw new IllegalStateException(
                "Missing " + PROP_FEDERATION_KEK + " (or hydrogen.auth.secret-key): "
                        + "configure a base64-encoded 32-byte AES-256 KEK for LMS federation secret encryption.");
    }

    private static boolean isFirstRunSetup(Environment environment) {
        if (!environment.getProperty("hydrogen.setup.enabled", Boolean.class, false)) {
            return false;
        }
        String tenancyMode = environment.getProperty("hydrogen.tenancy.mode", "");
        if (tenancyMode != null && !tenancyMode.isBlank()) {
            return false;
        }
        String configuredTokenFile = environment.getProperty("hydrogen.setup.token-file", "");
        Path tokenFile;
        if (configuredTokenFile != null && !configuredTokenFile.isBlank()) {
            tokenFile = Path.of(configuredTokenFile.trim()).toAbsolutePath();
        } else if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("win")) {
            tokenFile = Path.of("C:\\ProgramData\\HydrogenSIS\\setup-token.txt").toAbsolutePath();
        } else {
            tokenFile = Path.of(System.getProperty("java.io.tmpdir"), "hydrogen-setup", "setup-token.txt").toAbsolutePath();
        }
        return !Files.exists(tokenFile.resolveSibling("setup.lock"));
    }

    // ---- Low-Level SQL & Crypto Helpers ----------------------------------------------------------------

    private record RawSettingsRow(
            boolean enabled,
            String lmsBaseUrl,
            String sharedSecretCiphertext,
            boolean courseworkTabEnabled,
            boolean gradePassbackEnabled,
            Instant updatedAt) {}

    private Optional<ActiveUserRef> findActiveUserById(JdbcClient jdbc, long actorUserId) {
        try {
            return jdbc.sql("""
                            SELECT id, email, display_name
                            FROM dbo.users
                            WHERE id = ?
                              AND status = N'active'
                            """)
                    .param(actorUserId)
                    .query((rs, n) -> new ActiveUserRef(
                            rs.getLong("id"),
                            rs.getString("email"),
                            rs.getString("display_name")))
                    .optional();
        } catch (DataAccessException ex) {
            if (isMissingObjectOrColumn(ex)) {
                return Optional.empty();
            }
            throw ex;
        }
    }

    private List<String> loadActiveRoleKeys(JdbcClient jdbc, long actorUserId) {
        try {
            return jdbc.sql("""
                            SELECT r.role_key
                            FROM dbo.user_role_assignments ura
                            JOIN dbo.roles r ON r.id = ura.role_id
                            WHERE ura.user_id = ?
                              AND ura.active = 1
                              AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                            """)
                    .param(actorUserId)
                    .query(String.class)
                    .list();
        } catch (DataAccessException ex) {
            if (isMissingObjectOrColumn(ex)) {
                return List.of();
            }
            throw ex;
        }
    }

    private static boolean isBlankUtf8(byte[] bytes) {
        for (byte b : bytes) {
            if (!Character.isWhitespace((char) (b & 0xFF))) {
                return false;
            }
        }
        return true;
    }

    private Optional<RawSettingsRow> loadRawSettings(JdbcClient jdbc) {
        try {
            return jdbc.sql("""
                            SELECT enabled,
                                   lms_base_url,
                                   shared_secret_ciphertext,
                                   coursework_tab_enabled,
                                   grade_passback_enabled,
                                   updated_at
                            FROM dbo.lms_federation_settings
                            WHERE id = 1
                            """)
                    .query((rs, n) -> new RawSettingsRow(
                            rs.getBoolean("enabled"),
                            rs.getString("lms_base_url"),
                            rs.getString("shared_secret_ciphertext"),
                            rs.getBoolean("coursework_tab_enabled"),
                            rs.getBoolean("grade_passback_enabled"),
                            readUtcInstant(rs, "updated_at")))
                    .optional();
        } catch (DataAccessException ex) {
            if (isMissingObjectOrColumn(ex)) {
                return Optional.empty();
            }
            throw ex;
        }
    }

    private static boolean hasFederationTables(JdbcClient jdbc) {
        Integer present = jdbc.sql("""
                        SELECT CASE
                            WHEN OBJECT_ID(N'dbo.lms_federation_settings', N'U') IS NOT NULL
                             AND OBJECT_ID(N'dbo.lms_grade_passbacks', N'U') IS NOT NULL
                            THEN 1 ELSE 0
                        END
                        """)
                .query(Integer.class)
                .optional()
                .orElse(0);
        return present != null && present == 1;
    }

    private static Optional<Long> findPassbackIdByIdempotencyKey(JdbcClient jdbc, String idempotencyKey) {
        return jdbc.sql("SELECT id FROM dbo.lms_grade_passbacks WHERE idempotency_key = ?")
                .param(idempotencyKey)
                .query(Long.class)
                .optional();
    }

    private static String resolveDistrictSlug(JdbcClient jdbc) {
        Optional<String> dbSlug = jdbc.sql("SELECT TOP (1) slug FROM dbo.districts ORDER BY id ASC")
                .query(String.class)
                .optional()
                .filter(s -> s != null && !s.isBlank());
        if (dbSlug.isPresent()) {
            return normalizeSlug(dbSlug.get());
        }
        return normalizeSlug(TenantContext.current().map(TenantDescriptor::slug).orElse("default"));
    }

    private static byte[] canonicalSigningInput(String timestamp, String method, String path, byte[] body) {
        byte[] safeBody = body == null ? new byte[0] : body;
        String bodyHash = HexFormat.of().formatHex(sha256(safeBody));
        String canonical = timestamp + "\n" + method.trim().toUpperCase(Locale.ROOT) + "\n" + path + "\n" + bodyHash;
        return canonical.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] hmacSha256(byte[] key, byte[] payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(payload);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }

    private static byte[] sha256(String text) {
        return sha256(text.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static Optional<Instant> parseTimestamp(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            long val = Long.parseLong(raw);
            return Optional.of(Math.abs(val) >= 100_000_000_000L
                    ? Instant.ofEpochMilli(val)
                    : Instant.ofEpochSecond(val));
        } catch (NumberFormatException ignored) {
            try {
                return Optional.of(Instant.parse(raw));
            } catch (DateTimeParseException ignored2) {
                try {
                    return Optional.of(OffsetDateTime.parse(raw).toInstant());
                } catch (DateTimeParseException ignored3) {
                    return Optional.empty();
                }
            }
        }
    }

    private static String stripSignaturePrefix(String header) {
        String lower = header.toLowerCase(Locale.ROOT);
        if (lower.startsWith("sha256=")) {
            return header.substring("sha256=".length()).trim();
        }
        if (lower.startsWith("hmac-sha256=")) {
            return header.substring("hmac-sha256=".length()).trim();
        }
        return header;
    }

    private static String stripTrailingSlashes(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }

    private static String normalizeInternalUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return stripTrailingSlashes(raw.trim());
    }

    private static Instant readUtcInstant(ResultSet rs, String col) throws SQLException {
        Timestamp ts = rs.getTimestamp(col);
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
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

    private static boolean isUniqueConstraintViolation(SQLException ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof SQLException sqlEx) {
                int code = sqlEx.getErrorCode();
                if (code == SQL_UNIQUE_INDEX_VIOLATION || code == SQL_UNIQUE_KEY_VIOLATION) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isMissingObjectOrColumn(DataAccessException ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof SQLException sqlEx) {
                int code = sqlEx.getErrorCode();
                if (code == SQL_INVALID_OBJECT_NAME || code == SQL_INVALID_COLUMN_NAME) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String normalizeSlug(String slug) {
        if (slug == null || slug.isBlank()) {
            return "default";
        }
        return slug.trim().toLowerCase(Locale.ROOT);
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }

    private static String trimToNull(String s, int max) {
        if (s == null || s.isBlank()) {
            return null;
        }
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long v) throws SQLException {
        if (v == null) {
            ps.setNull(idx, Types.BIGINT);
        } else {
            ps.setLong(idx, v);
        }
    }

    private static void setNullableString(PreparedStatement ps, int idx, String v) throws SQLException {
        if (v == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, v);
        }
    }

    private static void setNullableDecimal(PreparedStatement ps, int idx, BigDecimal v) throws SQLException {
        if (v == null) {
            ps.setNull(idx, Types.DECIMAL);
        } else {
            ps.setBigDecimal(idx, v);
        }
    }
}
