package org.hydrogen.domain.midatahub;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.midatahub.MiDataHubEdFiPayloadValidator.AttendanceInput;
import org.hydrogen.domain.midatahub.MiDataHubEdFiPayloadValidator.CourseInput;
import org.hydrogen.domain.midatahub.MiDataHubEdFiPayloadValidator.PublishPreflightSnapshot;
import org.hydrogen.domain.midatahub.MiDataHubEdFiPayloadValidator.SchoolInput;
import org.hydrogen.domain.midatahub.MiDataHubEdFiPayloadValidator.SectionInput;
import org.hydrogen.domain.midatahub.MiDataHubEdFiPayloadValidator.StudentInput;
import org.hydrogen.domain.midatahub.MiDataHubEdFiPayloadValidator.TermGradeInput;
import org.hydrogen.domain.midatahub.MiDataHubEdFiPayloadValidator.ValidationOutcome;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.ConnectionTestResult;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.MiDataHubSisException;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.PreflightValidationReport;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.PublishRunResult;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.PublishRunView;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.SaveSettingsRequest;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.SettingsView;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.SnackPackCourseRecord;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.SnackPackImportView;
import org.hydrogen.domain.midatahub.MiDataHubSisModels.SnackPackProfile;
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
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Domain service for Michigan Data Hub (MiDataHub) Ed-Fi ODS/API v7.x publishing and Michigan
 * Snack-Pack transfer mobility intake ({@code V076}).
 *
 * <ul>
 *   <li>Encrypts {@code client_secret_enc} at rest using AES-256-GCM envelope v2
 *       ({@link DistrictEnvelopeCipher}, purpose {@value #CRYPTO_PURPOSE_CLIENT_SECRET}) and wipes
 *       sensitive key/secret byte buffers via {@link KeyMaterialZeroizer#wipe(byte[])};</li>
 *   <li>Publishes real SIS district data ({@code dbo.schools}, {@code dbo.courses}, {@code dbo.sections},
 *       {@code dbo.users}/{@code dbo.staff_profiles}, {@code dbo.students}, {@code dbo.enrollments},
 *       {@code dbo.student_schedules}, {@code dbo.attendance_records}, and {@code dbo.term_marks})
 *       in strict Ed-Fi v7.x dependency order with dry-run pre-flight validation and immutable run logs;</li>
 *   <li>Performs FERPA-audited Michigan Snack-Pack transfer lookups by 10-digit UIC under
 *       {@link ActorContextConnection} attribution into {@code dbo.midatahub_snackpack_imports}.</li>
 * </ul>
 */
@Service
public class MiDataHubSisService {

    public static final String CRYPTO_PURPOSE_CLIENT_SECRET = "midatahub-client-secret";
    public static final String PROP_MIDATAHUB_KEK = "hydrogen.midatahub.kek";
    public static final String PROP_MIDATAHUB_KEK_VERSION = "hydrogen.midatahub.kek-version";
    public static final String DEFAULT_KEK_VERSION = "kek-v1";

    private static final int ENVELOPE_SCHEMA_VERSION = 2;
    private static final int MAX_SECRET_LENGTH = 512;
    private static final int MAX_CLIENT_ID_LENGTH = 200;
    private static final int MAX_LEA_CODE_LENGTH = 32;
    private static final int MIN_SCHOOL_YEAR = 2020;
    private static final int MAX_SCHOOL_YEAR = 2100;
    private static final int SQL_INVALID_COLUMN_NAME = 207;
    private static final int SQL_INVALID_OBJECT_NAME = 208;
    private static final String CONFORMANCE_KEK_LABEL = "hydrogen-conformance-only-midatahub-kek";
    private static final Pattern SIX_DIGIT_PIC = Pattern.compile("^[0-9]{6}$");

    private static final Logger log = LoggerFactory.getLogger(MiDataHubSisService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final DistrictEnvelopeCipher cipher;
    private final SisEdFiOdsPublisherClient client;
    private final Clock clock;
    private final ConcurrentHashMap<String, WrappedDek> dekCache = new ConcurrentHashMap<>();

    @Autowired
    public MiDataHubSisService(
            ObjectProvider<KeyRing> customKeyRing,
            ObjectProvider<SisEdFiOdsPublisherClient> customClient,
            Environment environment) {
        this(
                buildCipher(environment, customKeyRing),
                customClient != null
                        ? customClient.getIfAvailable(() -> new SisEdFiOdsPublisherClient(false))
                        : new SisEdFiOdsPublisherClient(false),
                Clock.systemUTC());
    }

    public MiDataHubSisService(
            DistrictEnvelopeCipher cipher,
            SisEdFiOdsPublisherClient client,
            Clock clock) {
        this.cipher = Objects.requireNonNull(cipher, "cipher");
        this.client = Objects.requireNonNull(client, "client");
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public MiDataHubSisService(KeyRing keyRing, SisEdFiOdsPublisherClient client, Clock clock) {
        this(new DistrictEnvelopeCipher(Objects.requireNonNull(keyRing, "keyRing")), client, clock);
    }

    public MiDataHubSisService(KeyRing keyRing, Clock clock) {
        this(keyRing, new SisEdFiOdsPublisherClient(false), clock);
    }

    // ---- 1. Permissions --------------------------------------------------------------------------------

    /** Returns {@code true} when {@code actorUserId} holds active {@code integrations.midatahub_manage}. */
    public boolean hasManagePermission(DataSource ds, long actorUserId) {
        return hasPermission(ds, actorUserId, MiDataHubSisModels.PERM_MANAGE);
    }

    /**
     * Returns {@code true} when {@code actorUserId} holds active {@code integrations.midatahub_snackpack_view}
     * or {@code integrations.midatahub_manage}.
     */
    public boolean hasSnackPackPermission(DataSource ds, long actorUserId) {
        return hasPermission(ds, actorUserId, MiDataHubSisModels.PERM_SNACKPACK_VIEW)
                || hasPermission(ds, actorUserId, MiDataHubSisModels.PERM_MANAGE);
    }

    private boolean hasPermission(DataSource ds, long actorUserId, String permissionKey) {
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
                    .params(actorUserId, permissionKey)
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

    // ---- 2. Settings Management ------------------------------------------------------------------------

    /**
     * Loads the write-only district MiDataHub settings view. Gracefully returns disabled defaults on
     * pre-V076 databases.
     */
    public SettingsView loadSettings(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        Optional<RawSettingsRow> rowOpt = loadRawSettings(JdbcClient.create(ds));
        if (rowOpt.isEmpty()) {
            return SettingsView.DISABLED_DEFAULT;
        }
        RawSettingsRow row = rowOpt.get();
        return new SettingsView(
                row.enabled(),
                row.apiMode(),
                row.apiBaseUrl(),
                row.oauthTokenUrl(),
                row.schoolYear(),
                row.leaCode(),
                row.clientId(),
                row.clientSecretEnc() != null && !row.clientSecretEnc().isBlank(),
                row.publishDemographics(),
                row.publishRosters(),
                row.publishAttendance(),
                row.publishGrades(),
                row.snackpackEnabled(),
                row.lastTestedAt(),
                row.lastTestStatus(),
                row.lastTestMessage(),
                row.lastPublishedAt(),
                row.lastPublishSummaryJson());
    }

    /**
     * Validates and persists singleton district MiDataHub settings under {@link ActorContextConnection}
     * audit attribution. Blank/null {@code clientSecretOrNullToKeep} preserves any existing encrypted secret.
     */
    public SettingsView saveSettings(
            DataSource ds, String districtSlug, long actorUserId, SaveSettingsRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        if (actorUserId <= 0 || !hasManagePermission(ds, actorUserId)) {
            throw new SecurityException("Missing required permission: " + MiDataHubSisModels.PERM_MANAGE);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        if (!hasMiDataHubTables(jdbc)) {
            throw new IllegalStateException("MiDataHub settings require district migration V076.");
        }

        String apiMode = normalizeApiMode(req.apiMode());
        if (req.schoolYear() < MIN_SCHOOL_YEAR || req.schoolYear() > MAX_SCHOOL_YEAR) {
            throw new IllegalArgumentException(
                    "School year must be between " + MIN_SCHOOL_YEAR + " and " + MAX_SCHOOL_YEAR + ".");
        }

        String normalizedApiBaseUrl = normalizeAndValidateOptionalUrl(req.apiBaseUrl());
        String normalizedOauthTokenUrl = normalizeAndValidateOptionalUrl(req.oauthTokenUrl());
        String leaCode = trimToNull(req.leaCode(), MAX_LEA_CODE_LENGTH);
        String clientId = trimToNull(req.clientId(), MAX_CLIENT_ID_LENGTH);

        RawSettingsRow existing = loadRawSettings(jdbc).orElse(null);
        String effectiveSlug = resolveEffectiveSlug(jdbc, districtSlug);

        String effectiveSecretEnc;
        if (req.clientSecretOrNullToKeep() != null && !req.clientSecretOrNullToKeep().isBlank()) {
            String trimmedSecret = req.clientSecretOrNullToKeep().trim();
            if (trimmedSecret.length() > MAX_SECRET_LENGTH) {
                throw new IllegalArgumentException(
                        "MiDataHub client secret must be at most " + MAX_SECRET_LENGTH + " characters.");
            }
            effectiveSecretEnc = encryptValue(
                    effectiveSlug,
                    CRYPTO_PURPOSE_CLIENT_SECRET,
                    clientSecretAadContext(effectiveSlug),
                    trimmedSecret);
        } else {
            effectiveSecretEnc = existing != null ? existing.clientSecretEnc() : null;
        }

        if (req.enabled() && MiDataHubSisModels.API_MODE_EDFI_V7.equals(apiMode)) {
            if (normalizedApiBaseUrl == null) {
                throw new IllegalArgumentException(
                        "Configure a valid MiDataHub API base URL before enabling edfi_v7 mode.");
            }
            if (clientId == null) {
                throw new IllegalArgumentException(
                        "Configure a MiDataHub OAuth2 client ID before enabling edfi_v7 mode.");
            }
            if (effectiveSecretEnc == null || effectiveSecretEnc.isBlank()) {
                throw new IllegalArgumentException(
                        "Configure a MiDataHub OAuth2 client secret before enabling edfi_v7 mode.");
            }
        }

        String finalSecretEnc = effectiveSecretEnc;
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                int updated;
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.midatahub_settings
                        SET enabled = ?,
                            api_mode = ?,
                            api_base_url = ?,
                            oauth_token_url = ?,
                            school_year = ?,
                            lea_code = ?,
                            client_id = ?,
                            client_secret_enc = ?,
                            publish_demographics = ?,
                            publish_rosters = ?,
                            publish_attendance = ?,
                            publish_grades = ?,
                            snackpack_enabled = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = 1
                        """)) {
                    ps.setBoolean(1, req.enabled());
                    ps.setString(2, apiMode);
                    setNullableString(ps, 3, normalizedApiBaseUrl);
                    setNullableString(ps, 4, normalizedOauthTokenUrl);
                    ps.setInt(5, req.schoolYear());
                    setNullableString(ps, 6, leaCode);
                    setNullableString(ps, 7, clientId);
                    setNullableString(ps, 8, finalSecretEnc);
                    ps.setBoolean(9, req.publishDemographics());
                    ps.setBoolean(10, req.publishRosters());
                    ps.setBoolean(11, req.publishAttendance());
                    ps.setBoolean(12, req.publishGrades());
                    ps.setBoolean(13, req.snackpackEnabled());
                    updated = ps.executeUpdate();
                }
                if (updated == 0) {
                    try (PreparedStatement ins = conn.prepareStatement("""
                            INSERT INTO dbo.midatahub_settings (
                                id, enabled, api_mode, api_base_url, oauth_token_url,
                                school_year, lea_code, client_id, client_secret_enc,
                                publish_demographics, publish_rosters, publish_attendance,
                                publish_grades, snackpack_enabled
                            )
                            VALUES (1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)) {
                        ins.setBoolean(1, req.enabled());
                        ins.setString(2, apiMode);
                        setNullableString(ins, 3, normalizedApiBaseUrl);
                        setNullableString(ins, 4, normalizedOauthTokenUrl);
                        ins.setInt(5, req.schoolYear());
                        setNullableString(ins, 6, leaCode);
                        setNullableString(ins, 7, clientId);
                        setNullableString(ins, 8, finalSecretEnc);
                        ins.setBoolean(9, req.publishDemographics());
                        ins.setBoolean(10, req.publishRosters());
                        ins.setBoolean(11, req.publishAttendance());
                        ins.setBoolean(12, req.publishGrades());
                        ins.setBoolean(13, req.snackpackEnabled());
                        ins.executeUpdate();
                    }
                }
                return null;
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to save MiDataHub settings.", ex);
        }

        return loadSettings(ds);
    }

    // ---- 3. Connection Test ----------------------------------------------------------------------------

    /**
     * Tests connectivity against the configured MiDataHub Ed-Fi ODS/API v7.x endpoint (or built-in
     * Sandbox simulator), updates {@code last_tested_at}/{@code last_test_status}/{@code last_test_message},
     * and records an immutable {@code test} entry in {@code dbo.midatahub_publish_runs}.
     */
    public ConnectionTestResult testConnection(DataSource ds, String districtSlug, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || !hasManagePermission(ds, actorUserId)) {
            throw new SecurityException("Missing required permission: " + MiDataHubSisModels.PERM_MANAGE);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        RawSettingsRow settings = loadRawSettings(jdbc)
                .orElseThrow(() -> new IllegalStateException("MiDataHub settings require district migration V076."));

        long startNanos = System.nanoTime();
        String effectiveSlug = resolveEffectiveSlug(jdbc, districtSlug);

        if (MiDataHubSisModels.API_MODE_EDFI_V7.equals(settings.apiMode())) {
            // Hard SSRF & URL check before attempting connection (always throws MiDataHubSisException on SSRF violation).
            if (settings.apiBaseUrl() == null || settings.apiBaseUrl().isBlank()) {
                throw new MiDataHubSisException("MiDataHub API base URL is not configured.");
            }
            client.validateOutboundUrl(settings.apiBaseUrl());
            if (settings.oauthTokenUrl() != null && !settings.oauthTokenUrl().isBlank()) {
                client.validateOutboundUrl(settings.oauthTokenUrl());
            }
        }

        byte[] secretBytes = null;
        try {
            String clientSecret = null;
            if (MiDataHubSisModels.API_MODE_EDFI_V7.equals(settings.apiMode())) {
                if (settings.clientSecretEnc() == null || settings.clientSecretEnc().isBlank()) {
                    throw new MiDataHubSisException("MiDataHub OAuth2 client secret is not configured.");
                }
                secretBytes = decryptValueBytes(
                        settings.clientSecretEnc(),
                        effectiveSlug,
                        CRYPTO_PURPOSE_CLIENT_SECRET,
                        clientSecretAadContext(effectiveSlug));
                clientSecret = new String(secretBytes, StandardCharsets.UTF_8);
            }

            ConnectionTestResult result = client.testConnection(
                    settings.apiMode(),
                    settings.apiBaseUrl(),
                    settings.oauthTokenUrl(),
                    settings.clientId(),
                    clientSecret);

            recordTestOutcome(ds, actorUserId, settings.apiMode(), true, result.message(), result.durationMs(), result);
            return result;
        } catch (MiDataHubSisException ex) {
            // Propagate SSRF / URL-policy blocks directly without masking them as soft connectivity errors.
            if (isSsrfRejection(ex)) {
                throw ex;
            }
            long durationMs = elapsedMs(startNanos);
            String msg = trimToNull(ex.getMessage(), 500);
            if (msg == null) {
                msg = "MiDataHub connection test failed.";
            }
            ConnectionTestResult failed = new ConnectionTestResult(
                    false, settings.apiMode(), null, List.of(), msg, durationMs);
            recordTestOutcome(ds, actorUserId, settings.apiMode(), false, msg, durationMs, failed);
            return failed;
        } finally {
            KeyMaterialZeroizer.wipe(secretBytes);
        }
    }

    // ---- 4. Ed-Fi ODS/API v7.x Publisher (Dry-Run & Live) ----------------------------------------------

    /**
     * Runs offline Michigan CEPI / Ed-Fi ODS/API v7.x pre-flight validation against the current
     * district database without making any outbound network calls or modifying publish history.
     */
    public PreflightValidationReport runPreflightValidation(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        RawSettingsRow settings = loadRawSettings(jdbc).orElse(null);
        int schoolYear = settings != null ? settings.schoolYear() : SettingsView.DISABLED_DEFAULT.schoolYear();
        boolean includeRosters = settings == null || settings.publishRosters();
        boolean includeAttendance = settings == null || settings.publishAttendance();
        boolean includeGrades = settings != null && settings.publishGrades();

        String leaCode = resolveDistrictLeaCode(jdbc, settings != null ? settings.leaCode() : null);
        List<SchoolRow> schools = loadActiveSchools(jdbc);
        List<CourseRow> courses = includeRosters ? loadActiveCourses(jdbc) : List.of();
        List<SectionRow> sections = includeRosters ? loadActiveSections(jdbc) : List.of();
        List<StudentRow> students = loadActiveStudents(jdbc);
        List<AttendanceRow> attendanceRows = includeAttendance ? loadAttendanceRecords(jdbc) : List.of();
        List<TermGradeRow> gradeRows = includeGrades ? loadPostedTermMarks(jdbc) : List.of();

        return evaluatePreflight(
                leaCode, schoolYear, schools, courses, sections, students, attendanceRows, gradeRows).report();
    }

    /**
     * Reads real SIS district data, validates Michigan 10-digit UICs and Ed-Fi v7.x payloads in
     * dependency order, and either previews counts/warnings ({@code dryRun = true}) or pushes to
     * MiDataHub Ed-Fi ODS/API v7.x / Sandbox ({@code dryRun = false}) while logging an immutable run
     * record in {@code dbo.midatahub_publish_runs}.
     */
    public PublishRunResult publishToMiDataHub(
            DataSource ds, String districtSlug, long actorUserId, boolean dryRun) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || !hasManagePermission(ds, actorUserId)) {
            throw new SecurityException("Missing required permission: " + MiDataHubSisModels.PERM_MANAGE);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        RawSettingsRow settings = loadRawSettings(jdbc)
                .orElseThrow(() -> new IllegalStateException("MiDataHub settings require district migration V076."));

        if (!dryRun && !settings.enabled()) {
            throw new MiDataHubSisException(
                    "MiDataHub publishing is disabled in district settings. Enable it or run a dry run first.");
        }

        long startNanos = System.nanoTime();
        String apiMode = settings.apiMode();
        boolean pushLive = !dryRun && MiDataHubSisModels.API_MODE_EDFI_V7.equals(apiMode);
        String effectiveSlug = resolveEffectiveSlug(jdbc, districtSlug);

        String bearerToken = null;
        if (pushLive) {
            if (settings.apiBaseUrl() == null || settings.apiBaseUrl().isBlank()) {
                throw new MiDataHubSisException("MiDataHub API base URL is not configured.");
            }
            client.validateOutboundUrl(settings.apiBaseUrl());
            if (settings.oauthTokenUrl() != null && !settings.oauthTokenUrl().isBlank()) {
                client.validateOutboundUrl(settings.oauthTokenUrl());
            }
            byte[] secretBytes = null;
            try {
                if (settings.clientSecretEnc() == null || settings.clientSecretEnc().isBlank()) {
                    throw new MiDataHubSisException("MiDataHub OAuth2 client secret is not configured.");
                }
                secretBytes = decryptValueBytes(
                        settings.clientSecretEnc(),
                        effectiveSlug,
                        CRYPTO_PURPOSE_CLIENT_SECRET,
                        clientSecretAadContext(effectiveSlug));
                String clientSecret = new String(secretBytes, StandardCharsets.UTF_8);
                bearerToken = client.obtainAccessToken(
                        settings.apiBaseUrl(),
                        settings.oauthTokenUrl(),
                        settings.clientId(),
                        clientSecret);
            } finally {
                KeyMaterialZeroizer.wipe(secretBytes);
            }
        }

        String leaCode = resolveDistrictLeaCode(jdbc, settings.leaCode());
        int leaId = parsePositiveIntOrDefault(leaCode, 99999);
        List<SchoolRow> schools = loadActiveSchools(jdbc);
        List<CourseRow> courses = settings.publishRosters() ? loadActiveCourses(jdbc) : List.of();
        List<SectionRow> sections = settings.publishRosters() ? loadActiveSections(jdbc) : List.of();
        List<StudentRow> allActiveStudents = loadActiveStudents(jdbc);
        List<AttendanceRow> attendanceRows = settings.publishAttendance() ? loadAttendanceRecords(jdbc) : List.of();
        List<TermGradeRow> gradeRows = settings.publishGrades() ? loadPostedTermMarks(jdbc) : List.of();

        ValidationOutcome preflight = evaluatePreflight(
                leaCode,
                settings.schoolYear(),
                schools,
                courses,
                sections,
                allActiveStudents,
                attendanceRows,
                gradeRows);
        PreflightValidationReport preflightReport = preflight.report();
        boolean schoolYearValid = MiDataHubEdFiPayloadValidator.isValidSchoolYear(settings.schoolYear());

        List<String> warnings = new ArrayList<>(preflightReport.warnings());
        List<String> errors = new ArrayList<>(preflightReport.blockingErrors());

        int schoolsPushed = 0;
        int coursesPushed = 0;
        int sectionsPushed = 0;
        int staffPushed = 0;
        int studentsPushed = 0;
        int enrollmentsPushed = 0;
        int attendancePushed = 0;
        int gradesPushed = 0;

        // 1. Schools (always required root education organizations)
        Map<Long, Integer> schoolIdToEdFiId = new HashMap<>();
        for (SchoolRow school : schools) {
            int edFiSchoolId = resolveEdFiSchoolId(school, leaId);
            schoolIdToEdFiId.put(school.id(), edFiSchoolId);
            if (!schoolYearValid) {
                continue;
            }
            ObjectNode payload = buildSchoolPayload(edFiSchoolId, leaId, school);
            if (pushLive) {
                try {
                    client.postEdFiResource(settings.apiBaseUrl(), bearerToken, "schools", payload);
                    schoolsPushed++;
                } catch (MiDataHubSisException ex) {
                    errors.add("schools[" + school.id() + "]: " + ex.getMessage());
                }
            } else {
                schoolsPushed++;
            }
        }
        int defaultSchoolEdFiId = schools.isEmpty() ? leaId * 100 + 1 : schoolIdToEdFiId.get(schools.getFirst().id());

        // 2. Courses, Sections, and Staff (before student-section associations)
        Map<Long, SectionMeta> sectionMetaById = new HashMap<>();
        if (settings.publishRosters() && schoolYearValid) {
            for (CourseRow course : courses) {
                if (preflight.invalidCourseIds().contains(course.id())) {
                    continue;
                }
                int orgId = course.schoolId() != null
                        ? schoolIdToEdFiId.getOrDefault(course.schoolId(), defaultSchoolEdFiId)
                        : leaId;
                ObjectNode payload = buildCoursePayload(course, orgId);
                if (pushLive) {
                    try {
                        client.postEdFiResource(settings.apiBaseUrl(), bearerToken, "courses", payload);
                        coursesPushed++;
                    } catch (MiDataHubSisException ex) {
                        errors.add("courses[" + course.courseCode() + "]: " + ex.getMessage());
                    }
                } else {
                    coursesPushed++;
                }
            }

            for (SectionRow sec : sections) {
                if (preflight.invalidSectionIds().contains(sec.id())) {
                    continue;
                }
                int edFiSchoolId = schoolIdToEdFiId.getOrDefault(sec.schoolId(), defaultSchoolEdFiId);
                String sessionName = (sec.termName() != null && !sec.termName().isBlank())
                        ? sec.termName()
                        : settings.schoolYear() + " School Year";
                String sectionIdentifier = buildSectionIdentifier(sec.courseCode(), sec.sectionNumber(), sec.id());
                sectionMetaById.put(sec.id(), new SectionMeta(edFiSchoolId, sec.courseCode(), sectionIdentifier, sessionName));

                ObjectNode payload = buildSectionPayload(
                        sectionIdentifier, sec.courseCode(), edFiSchoolId, settings.schoolYear(), sessionName);
                if (pushLive) {
                    try {
                        client.postEdFiResource(settings.apiBaseUrl(), bearerToken, "sections", payload);
                        sectionsPushed++;
                    } catch (MiDataHubSisException ex) {
                        errors.add("sections[" + sec.id() + "]: " + ex.getMessage());
                    }
                } else {
                    sectionsPushed++;
                }
            }

            List<StaffRow> staffRows = loadActiveStaff(jdbc);
            for (StaffRow staff : staffRows) {
                if (staff.pic() == null || !SIX_DIGIT_PIC.matcher(staff.pic()).matches()) {
                    warnings.add("Staff member '" + staff.displayName()
                            + "' is missing a 6-digit Michigan PIC; using fallback staffUniqueId STAFF-" + staff.id() + ".");
                }
                ObjectNode payload = buildStaffPayload(staff);
                if (pushLive) {
                    try {
                        client.postEdFiResource(settings.apiBaseUrl(), bearerToken, "staffs", payload);
                        staffPushed++;
                    } catch (MiDataHubSisException ex) {
                        errors.add("staffs[" + staff.id() + "]: " + ex.getMessage());
                    }
                } else {
                    staffPushed++;
                }
            }
        }

        // 3. Students & Demographics (unique, normalized 10-digit Michigan UICs validated by preflight)
        Map<Long, StudentRow> validStudentsById = new HashMap<>();
        for (StudentRow student : allActiveStudents) {
            String normalizedUic = preflight.validNormalizedUicByStudentId().get(student.id());
            if (normalizedUic == null) {
                continue;
            }
            StudentRow normalizedStudent = normalizedUic.equals(student.uic())
                    ? student
                    : new StudentRow(
                            student.id(),
                            student.schoolId(),
                            student.sisId(),
                            normalizedUic,
                            student.firstName(),
                            student.middleName(),
                            student.lastName(),
                            student.birthDate(),
                            student.gender(),
                            student.gradeLevel());
            validStudentsById.put(student.id(), normalizedStudent);
            if (settings.publishDemographics() && schoolYearValid) {
                int edFiSchoolId = schoolIdToEdFiId.getOrDefault(normalizedStudent.schoolId(), defaultSchoolEdFiId);
                ObjectNode studentPayload = buildStudentPayload(normalizedStudent);
                ObjectNode edOrgAssocPayload = buildStudentEdOrgAssocPayload(normalizedStudent, edFiSchoolId);
                if (pushLive) {
                    try {
                        client.postEdFiResource(settings.apiBaseUrl(), bearerToken, "students", studentPayload);
                        client.postEdFiResource(
                                settings.apiBaseUrl(),
                                bearerToken,
                                "studentEducationOrganizationAssociations",
                                edOrgAssocPayload);
                        studentsPushed++;
                    } catch (MiDataHubSisException ex) {
                        errors.add("students[" + normalizedStudent.uic() + "]: " + ex.getMessage());
                    }
                } else {
                    studentsPushed++;
                }
            }
        }

        // 4. School Enrollments (studentSchoolAssociations)
        if ((settings.publishDemographics() || settings.publishRosters()) && schoolYearValid) {
            List<EnrollmentRow> enrollments = loadActiveEnrollments(jdbc);
            for (EnrollmentRow enr : enrollments) {
                StudentRow student = validStudentsById.get(enr.studentId());
                if (student == null) {
                    continue;
                }
                int edFiSchoolId = schoolIdToEdFiId.getOrDefault(enr.schoolId(), defaultSchoolEdFiId);
                ObjectNode payload = buildStudentSchoolAssocPayload(student, enr, edFiSchoolId);
                if (pushLive) {
                    try {
                        client.postEdFiResource(settings.apiBaseUrl(), bearerToken, "studentSchoolAssociations", payload);
                        enrollmentsPushed++;
                    } catch (MiDataHubSisException ex) {
                        errors.add("studentSchoolAssociations[" + enr.id() + "]: " + ex.getMessage());
                    }
                } else {
                    enrollmentsPushed++;
                }
            }
        }

        // 5. Section Enrollments (studentSectionAssociations)
        Map<String, LocalDate> scheduleBeginDates = new HashMap<>();
        if (settings.publishRosters() && schoolYearValid) {
            List<ScheduleRow> schedules = loadActiveSchedules(jdbc);
            for (ScheduleRow sched : schedules) {
                StudentRow student = validStudentsById.get(sched.studentId());
                if (student == null
                        || preflight.invalidSectionIds().contains(sched.sectionId())
                        || sched.courseCode() == null
                        || sched.courseCode().isBlank()) {
                    continue;
                }
                SectionMeta meta = sectionMetaById.get(sched.sectionId());
                if (meta == null) {
                    int edFiSchoolId = schoolIdToEdFiId.getOrDefault(sched.schoolId(), defaultSchoolEdFiId);
                    String sessionName = (sched.termName() != null && !sched.termName().isBlank())
                            ? sched.termName()
                            : settings.schoolYear() + " School Year";
                    meta = new SectionMeta(
                            edFiSchoolId,
                            sched.courseCode(),
                            buildSectionIdentifier(sched.courseCode(), sched.sectionNumber(), sched.sectionId()),
                            sessionName);
                    sectionMetaById.put(sched.sectionId(), meta);
                }
                scheduleBeginDates.put(sched.studentId() + ":" + sched.sectionId(), sched.startDate());
                ObjectNode payload = buildStudentSectionAssocPayload(student, sched, meta, settings.schoolYear());
                if (pushLive) {
                    try {
                        client.postEdFiResource(settings.apiBaseUrl(), bearerToken, "studentSectionAssociations", payload);
                        enrollmentsPushed++;
                    } catch (MiDataHubSisException ex) {
                        errors.add("studentSectionAssociations[" + sched.id() + "]: " + ex.getMessage());
                    }
                } else {
                    enrollmentsPushed++;
                }
            }
        }

        // 6. Attendance Events (studentSchoolAttendanceEvents)
        if (settings.publishAttendance() && schoolYearValid) {
            for (AttendanceRow att : attendanceRows) {
                StudentRow student = validStudentsById.get(att.studentId());
                if (student == null || preflight.invalidAttendanceIds().contains(att.id())) {
                    continue;
                }
                int edFiSchoolId = schoolIdToEdFiId.getOrDefault(att.schoolId(), defaultSchoolEdFiId);
                ObjectNode payload = buildAttendanceEventPayload(student, att, edFiSchoolId, settings.schoolYear());
                if (pushLive) {
                    try {
                        client.postEdFiResource(
                                settings.apiBaseUrl(), bearerToken, "studentSchoolAttendanceEvents", payload);
                        attendancePushed++;
                    } catch (MiDataHubSisException ex) {
                        errors.add("studentSchoolAttendanceEvents[" + att.id() + "]: " + ex.getMessage());
                    }
                } else {
                    attendancePushed++;
                }
            }
        }

        // 7. Posted / Approved Term Grades (grades)
        if (settings.publishGrades() && schoolYearValid) {
            for (TermGradeRow gr : gradeRows) {
                StudentRow student = validStudentsById.get(gr.studentId());
                if (student == null || preflight.invalidGradeIds().contains(gr.id())) {
                    continue;
                }
                int edFiSchoolId = schoolIdToEdFiId.getOrDefault(gr.schoolId(), defaultSchoolEdFiId);
                String sessionName = (gr.termName() != null && !gr.termName().isBlank())
                        ? gr.termName()
                        : settings.schoolYear() + " School Year";
                String sectionIdentifier = buildSectionIdentifier(gr.courseCode(), gr.sectionNumber(), gr.sectionId());
                LocalDate beginDate = scheduleBeginDates.getOrDefault(
                        gr.studentId() + ":" + gr.sectionId(),
                        gr.gradingPeriodBeginDate() != null ? gr.gradingPeriodBeginDate() : LocalDate.of(settings.schoolYear() - 1, 8, 25));

                ObjectNode payload = buildGradePayload(
                        student, gr, edFiSchoolId, settings.schoolYear(), sectionIdentifier, sessionName, beginDate);
                if (pushLive) {
                    try {
                        client.postEdFiResource(settings.apiBaseUrl(), bearerToken, "grades", payload);
                        gradesPushed++;
                    } catch (MiDataHubSisException ex) {
                        errors.add("grades[" + gr.id() + "]: " + ex.getMessage());
                    }
                } else {
                    gradesPushed++;
                }
            }
        }

        long durationMs = elapsedMs(startNanos);
        String status = !errors.isEmpty() ? "failed" : (!warnings.isEmpty() ? "warning" : "ok");
        String runKind = dryRun ? "dry_run" : "publish";

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("dryRun", dryRun);
        summary.put("apiMode", apiMode);
        summary.put("status", status);
        summary.put("schoolsPushed", schoolsPushed);
        summary.put("coursesPushed", coursesPushed);
        summary.put("studentsPushed", studentsPushed);
        summary.put("staffPushed", staffPushed);
        summary.put("sectionsPushed", sectionsPushed);
        summary.put("enrollmentsPushed", enrollmentsPushed);
        summary.put("attendancePushed", attendancePushed);
        summary.put("gradesPushed", gradesPushed);
        summary.put("preflightWarningCount", preflightReport.warningCount());
        summary.put("preflightBlockingErrorCount", preflightReport.blockingErrorCount());
        summary.put("warnings", warnings);
        summary.put("errors", errors);
        String summaryJson = JSON.writeValueAsString(summary);
        String errorSummary = errors.isEmpty() ? null : trimToNull(String.join("; ", errors), 1000);

        long runId = insertPublishRun(
                ds,
                actorUserId,
                runKind,
                apiMode,
                status,
                schoolsPushed,
                studentsPushed,
                staffPushed,
                sectionsPushed,
                enrollmentsPushed,
                attendancePushed,
                gradesPushed,
                warnings.size(),
                errors.size(),
                summaryJson,
                errorSummary,
                durationMs);

        if (!dryRun) {
            updateLastPublishedSummary(ds, actorUserId, summaryJson);
        }

        return new PublishRunResult(
                runId,
                dryRun,
                apiMode,
                status,
                schoolsPushed,
                studentsPushed,
                staffPushed,
                sectionsPushed,
                enrollmentsPushed,
                attendancePushed,
                gradesPushed,
                warnings,
                errors,
                durationMs);
    }

    private static ValidationOutcome evaluatePreflight(
            String leaCode,
            int schoolYear,
            List<SchoolRow> schools,
            List<CourseRow> courses,
            List<SectionRow> sections,
            List<StudentRow> students,
            List<AttendanceRow> attendanceRows,
            List<TermGradeRow> gradeRows) {
        List<SchoolInput> schoolInputs = new ArrayList<>(schools.size());
        for (SchoolRow school : schools) {
            schoolInputs.add(new SchoolInput(school.id(), school.name(), school.stateSchoolCode()));
        }
        List<CourseInput> courseInputs = new ArrayList<>(courses.size());
        for (CourseRow course : courses) {
            courseInputs.add(new CourseInput(course.id(), course.schoolId(), course.courseCode(), course.title()));
        }
        List<SectionInput> sectionInputs = new ArrayList<>(sections.size());
        for (SectionRow sec : sections) {
            sectionInputs.add(new SectionInput(sec.id(), sec.schoolId(), sec.courseCode(), sec.sectionNumber()));
        }
        List<StudentInput> studentInputs = new ArrayList<>(students.size());
        for (StudentRow student : students) {
            studentInputs.add(new StudentInput(
                    student.id(), student.sisId(), student.uic(), student.firstName(), student.lastName()));
        }
        List<AttendanceInput> attendanceInputs = new ArrayList<>(attendanceRows.size());
        for (AttendanceRow att : attendanceRows) {
            String descriptorUri = mapAttendanceCategoryDescriptor(att.attendanceCategory(), att.countsAsPresent());
            attendanceInputs.add(new AttendanceInput(
                    att.id(), att.studentId(), att.schoolId(), att.attendanceDate(), descriptorUri));
        }
        List<TermGradeInput> gradeInputs = new ArrayList<>(gradeRows.size());
        for (TermGradeRow gr : gradeRows) {
            gradeInputs.add(new TermGradeInput(
                    gr.id(), gr.studentId(), gr.sectionId(), gr.courseCode(), gr.percentage(), gr.letterGrade()));
        }
        return MiDataHubEdFiPayloadValidator.evaluate(new PublishPreflightSnapshot(
                leaCode,
                schoolYear,
                schoolInputs,
                courseInputs,
                sectionInputs,
                studentInputs,
                attendanceInputs,
                gradeInputs));
    }

    // ---- 5. Michigan Snack-Pack Transfer Intake --------------------------------------------------------

    /**
     * Normalizes an incoming Michigan 10-digit UIC (trimming whitespace and stripping internal spaces
     * and hyphens) and rejects malformed values with {@link MiDataHubSisException}.
     */
    public static String normalizeSnackPackUic(String rawUic) {
        return MiDataHubEdFiPayloadValidator.requireValidMichiganUic(rawUic);
    }

    /**
     * Sanitizes optional or blank transfer fields on a {@link SnackPackProfile} so audit persistence
     * and callers never encounter {@link NullPointerException} on sparse sending-district payloads.
     */
    public static SnackPackProfile sanitizeSnackPackProfile(
            SnackPackProfile raw,
            String normalizedUic,
            String fallbackApiMode,
            Instant fallbackRetrievedAt) {
        if (raw == null) {
            throw new MiDataHubSisException(
                    "MiDataHub returned an empty Snack-Pack profile for UIC " + normalizedUic + ".");
        }
        String uic = MiDataHubEdFiPayloadValidator.requireValidMichiganUic(
                raw.uic() != null && !raw.uic().isBlank() ? raw.uic() : normalizedUic);
        String firstName = raw.firstName() != null ? raw.firstName().trim() : "";
        String lastName = raw.lastName() != null ? raw.lastName().trim() : "";
        String gradeLevel = trimToNull(raw.gradeLevel(), 20);
        String sourceLeaCode = trimToNull(raw.sourceLeaCode(), 32);
        String sourceDistrictName = trimToNull(raw.sourceDistrictName(), 200);
        String sourceSchoolName = trimToNull(raw.sourceSchoolName(), 200);
        BigDecimal attendanceRatePct = raw.attendanceRatePct() != null
                ? raw.attendanceRatePct().setScale(2, RoundingMode.HALF_UP)
                : null;

        List<SnackPackCourseRecord> cleanCourses = new ArrayList<>();
        if (raw.recentCourses() != null) {
            for (SnackPackCourseRecord course : raw.recentCourses()) {
                if (course == null) {
                    continue;
                }
                String code = course.courseCode() != null ? course.courseCode().trim() : "";
                String title = course.courseTitle() != null ? course.courseTitle().trim() : "";
                if (code.isEmpty() && title.isEmpty()) {
                    continue;
                }
                String term = course.termName() != null ? course.termName().trim() : "";
                String letter = course.letterGrade() != null ? course.letterGrade().trim() : "";
                BigDecimal credits = course.creditsEarned() != null
                        ? course.creditsEarned().setScale(2, RoundingMode.HALF_UP)
                        : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
                cleanCourses.add(new SnackPackCourseRecord(code, title, term, letter, credits));
            }
        }

        String effectiveApiMode = (raw.apiMode() != null && !raw.apiMode().isBlank())
                ? raw.apiMode().trim()
                : fallbackApiMode;
        Instant effectiveRetrievedAt = raw.retrievedAt() != null
                ? raw.retrievedAt()
                : (fallbackRetrievedAt != null ? fallbackRetrievedAt : Instant.now());

        return new SnackPackProfile(
                uic,
                firstName,
                lastName,
                raw.birthDate(),
                gradeLevel,
                sourceLeaCode,
                sourceDistrictName,
                sourceSchoolName,
                attendanceRatePct,
                raw.hasIepIndicator(),
                raw.hasElIndicator(),
                raw.hasStabilityIndicator(),
                cleanCourses,
                effectiveApiMode,
                effectiveRetrievedAt);
    }

    /**
     * Looks up a transferring student's Michigan Snack-Pack profile by 10-digit UIC via MiDataHub
     * (Ed-Fi v7.x or Sandbox), records a FERPA-audited row in {@code dbo.midatahub_snackpack_imports}
     * via {@link ActorContextConnection}, and returns the summary profile (boolean indicators only;
     * never clinical IEP text).
     *
     * <p>Repeatable lookups for the same UIC + API mode + canonical payload refresh the existing
     * import row timestamp cleanly without producing duplicate import state, while still recording
     * each lookup attempt in {@code dbo.midatahub_publish_runs}.
     */
    public SnackPackProfile lookupSnackPackByUic(
            DataSource ds, String districtSlug, long actorUserId, String rawUic) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || !hasSnackPackPermission(ds, actorUserId)) {
            throw new SecurityException("Missing required permission: " + MiDataHubSisModels.PERM_SNACKPACK_VIEW);
        }

        String uic = normalizeSnackPackUic(rawUic);
        JdbcClient jdbc = JdbcClient.create(ds);
        RawSettingsRow settings = loadRawSettings(jdbc)
                .orElseThrow(() -> new IllegalStateException("MiDataHub settings require district migration V076."));

        if (!settings.snackpackEnabled()) {
            throw new MiDataHubSisException("MiDataHub Snack-Pack transfer intake is disabled in district settings.");
        }

        long startNanos = System.nanoTime();
        String effectiveSlug = resolveEffectiveSlug(jdbc, districtSlug);
        String apiMode = settings.apiMode();

        SnackPackProfile rawProfile;
        byte[] secretBytes = null;
        try {
            String clientSecret = null;
            if (MiDataHubSisModels.API_MODE_EDFI_V7.equals(apiMode)) {
                if (settings.apiBaseUrl() == null || settings.apiBaseUrl().isBlank()) {
                    throw new MiDataHubSisException("MiDataHub API base URL is not configured.");
                }
                client.validateOutboundUrl(settings.apiBaseUrl());
                if (settings.oauthTokenUrl() != null && !settings.oauthTokenUrl().isBlank()) {
                    client.validateOutboundUrl(settings.oauthTokenUrl());
                }
                if (settings.clientSecretEnc() == null || settings.clientSecretEnc().isBlank()) {
                    throw new MiDataHubSisException("MiDataHub OAuth2 client secret is not configured.");
                }
                secretBytes = decryptValueBytes(
                        settings.clientSecretEnc(),
                        effectiveSlug,
                        CRYPTO_PURPOSE_CLIENT_SECRET,
                        clientSecretAadContext(effectiveSlug));
                clientSecret = new String(secretBytes, StandardCharsets.UTF_8);
            }

            rawProfile = client.lookupSnackPack(
                    apiMode,
                    settings.apiBaseUrl(),
                    settings.oauthTokenUrl(),
                    settings.clientId(),
                    clientSecret,
                    uic);
        } finally {
            KeyMaterialZeroizer.wipe(secretBytes);
        }

        SnackPackProfile profile = sanitizeSnackPackProfile(rawProfile, uic, apiMode, clock.instant());
        Long localStudentId = findLocalStudentIdByUic(jdbc, uic);
        Map<String, Object> summary = buildSnackPackPayloadSummary(profile);
        String payloadSummaryJson = JSON.writeValueAsString(summary);

        boolean deduplicated;
        try {
            deduplicated = Boolean.TRUE.equals(new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                Long matchingExistingId = null;
                try (PreparedStatement check = conn.prepareStatement("""
                        SELECT TOP (1) id, payload_summary_json
                        FROM dbo.midatahub_snackpack_imports
                        WHERE uic = ?
                          AND api_mode = ?
                        ORDER BY imported_at DESC, id DESC
                        """)) {
                    check.setString(1, uic);
                    check.setString(2, apiMode);
                    try (ResultSet rs = check.executeQuery()) {
                        if (rs.next()) {
                            long existingId = rs.getLong("id");
                            String existingJson = rs.getString("payload_summary_json");
                            if (Objects.equals(existingJson, payloadSummaryJson)) {
                                matchingExistingId = existingId;
                            }
                        }
                    }
                }

                if (matchingExistingId != null) {
                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.midatahub_snackpack_imports
                            SET student_id = ?,
                                imported_by_user_id = ?,
                                imported_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        setNullableLong(upd, 1, localStudentId);
                        upd.setLong(2, actorUserId);
                        upd.setLong(3, matchingExistingId);
                        upd.executeUpdate();
                    }
                    return Boolean.TRUE;
                }

                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.midatahub_snackpack_imports (
                            uic, student_id, source_lea_code, source_district_name, source_school_name,
                            api_mode, payload_summary_json, imported_by_user_id
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setString(1, uic);
                    setNullableLong(ps, 2, localStudentId);
                    setNullableString(ps, 3, trimToNull(profile.sourceLeaCode(), 32));
                    setNullableString(ps, 4, trimToNull(profile.sourceDistrictName(), 200));
                    setNullableString(ps, 5, trimToNull(profile.sourceSchoolName(), 200));
                    ps.setString(6, apiMode);
                    setNullableString(ps, 7, payloadSummaryJson);
                    ps.setLong(8, actorUserId);
                    readInsertedId(ps);
                }
                return Boolean.FALSE;
            }));
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to record FERPA-audited Snack-Pack import.", ex);
        }

        Map<String, Object> runSummary = new LinkedHashMap<>(summary);
        runSummary.put("deduplicated", deduplicated);
        String runSummaryJson = JSON.writeValueAsString(runSummary);

        long durationMs = elapsedMs(startNanos);
        insertPublishRun(
                ds,
                actorUserId,
                "snackpack_lookup",
                apiMode,
                "ok",
                0, 0, 0, 0, 0, 0, 0,
                0, 0,
                runSummaryJson,
                null,
                durationMs);

        return profile;
    }

    private static Map<String, Object> buildSnackPackPayloadSummary(SnackPackProfile profile) {
        List<Map<String, Object>> courseFingerprints = new ArrayList<>(profile.recentCourses().size());
        for (SnackPackCourseRecord c : profile.recentCourses()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("courseCode", c.courseCode());
            item.put("courseTitle", c.courseTitle());
            item.put("termName", c.termName());
            item.put("letterGrade", c.letterGrade());
            item.put("creditsEarned", c.creditsEarned() != null ? c.creditsEarned().toPlainString() : "0.00");
            courseFingerprints.add(item);
        }

        Map<String, Object> digestInput = new LinkedHashMap<>();
        digestInput.put("uic", profile.uic());
        digestInput.put("firstName", profile.firstName());
        digestInput.put("lastName", profile.lastName());
        digestInput.put("birthDate", profile.birthDate() != null ? profile.birthDate().toString() : null);
        digestInput.put("gradeLevel", profile.gradeLevel());
        digestInput.put("sourceLeaCode", profile.sourceLeaCode());
        digestInput.put("sourceDistrictName", profile.sourceDistrictName());
        digestInput.put("sourceSchoolName", profile.sourceSchoolName());
        digestInput.put("attendanceRatePct",
                profile.attendanceRatePct() != null ? profile.attendanceRatePct().toPlainString() : null);
        digestInput.put("hasIepIndicator", profile.hasIepIndicator());
        digestInput.put("hasElIndicator", profile.hasElIndicator());
        digestInput.put("hasStabilityIndicator", profile.hasStabilityIndicator());
        digestInput.put("recentCourses", courseFingerprints);
        digestInput.put("apiMode", profile.apiMode());
        String payloadSha256 = HexFormat.of().formatHex(sha256(JSON.writeValueAsString(digestInput)));

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("uic", profile.uic());
        summary.put("gradeLevel", profile.gradeLevel());
        summary.put("sourceLeaCode", profile.sourceLeaCode());
        summary.put("sourceDistrictName", profile.sourceDistrictName());
        summary.put("sourceSchoolName", profile.sourceSchoolName());
        summary.put("attendanceRatePct", profile.attendanceRatePct());
        summary.put("hasIepIndicator", profile.hasIepIndicator());
        summary.put("hasElIndicator", profile.hasElIndicator());
        summary.put("hasStabilityIndicator", profile.hasStabilityIndicator());
        summary.put("courseCount", profile.recentCourses().size());
        summary.put("apiMode", profile.apiMode());
        summary.put("payloadSha256", payloadSha256);
        return summary;
    }

    // ---- 6. History Listing ----------------------------------------------------------------------------

    /** Lists the most recent MiDataHub runs (clamped to {@code 1..200}) newest first. */
    public List<PublishRunView> listRecentRuns(DataSource ds, int limit) {
        Objects.requireNonNull(ds, "ds");
        int capped = limit <= 0 ? 50 : Math.min(limit, 200);
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!hasMiDataHubTables(jdbc)) {
            return List.of();
        }
        try {
            return jdbc.sql("""
                            SELECT TOP (?)
                                   r.id,
                                   r.run_kind,
                                   r.api_mode,
                                   COALESCE(u.display_name COLLATE DATABASE_DEFAULT, u.email COLLATE DATABASE_DEFAULT, N'System') AS triggered_by_name,
                                   r.status,
                                   r.schools_pushed,
                                   r.students_pushed,
                                   r.staff_pushed,
                                   r.sections_pushed,
                                   r.enrollments_pushed,
                                   r.attendance_pushed,
                                   r.grades_pushed,
                                   r.warning_count,
                                   r.error_count,
                                   r.error_message,
                                   r.duration_ms,
                                   r.started_at
                            FROM dbo.midatahub_publish_runs AS r
                            LEFT JOIN dbo.users AS u ON u.id = r.triggered_by_user_id
                            ORDER BY r.started_at DESC, r.id DESC
                            """)
                    .param(capped)
                    .query((rs, n) -> new PublishRunView(
                            rs.getLong("id"),
                            rs.getString("run_kind"),
                            rs.getString("api_mode"),
                            rs.getString("triggered_by_name"),
                            rs.getString("status"),
                            rs.getInt("schools_pushed"),
                            rs.getInt("students_pushed"),
                            rs.getInt("staff_pushed"),
                            rs.getInt("sections_pushed"),
                            rs.getInt("enrollments_pushed"),
                            rs.getInt("attendance_pushed"),
                            rs.getInt("grades_pushed"),
                            rs.getInt("warning_count"),
                            rs.getInt("error_count"),
                            rs.getString("error_message"),
                            rs.getLong("duration_ms"),
                            readUtcInstant(rs, "started_at")))
                    .list();
        } catch (DataAccessException ex) {
            if (isMissingObjectOrColumn(ex)) {
                return List.of();
            }
            throw ex;
        }
    }

    /** Lists the most recent FERPA-audited Snack-Pack lookups (clamped to {@code 1..200}) newest first. */
    public List<SnackPackImportView> listRecentSnackPackImports(DataSource ds, int limit) {
        Objects.requireNonNull(ds, "ds");
        int capped = limit <= 0 ? 50 : Math.min(limit, 200);
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!hasMiDataHubTables(jdbc)) {
            return List.of();
        }
        try {
            return jdbc.sql("""
                            SELECT TOP (?)
                                   s.id,
                                   s.uic,
                                   s.student_id,
                                   s.source_lea_code,
                                   s.source_district_name,
                                   s.source_school_name,
                                   s.api_mode,
                                   COALESCE(u.display_name COLLATE DATABASE_DEFAULT, u.email COLLATE DATABASE_DEFAULT, N'Staff') AS imported_by_name,
                                   s.imported_at
                            FROM dbo.midatahub_snackpack_imports AS s
                            JOIN dbo.users AS u ON u.id = s.imported_by_user_id
                            ORDER BY s.imported_at DESC, s.id DESC
                            """)
                    .param(capped)
                    .query((rs, n) -> {
                        long rawStudentId = rs.getLong("student_id");
                        Long studentId = rs.wasNull() ? null : rawStudentId;
                        return new SnackPackImportView(
                                rs.getLong("id"),
                                rs.getString("uic"),
                                studentId,
                                rs.getString("source_lea_code"),
                                rs.getString("source_district_name"),
                                rs.getString("source_school_name"),
                                rs.getString("api_mode"),
                                rs.getString("imported_by_name"),
                                readUtcInstant(rs, "imported_at"));
                    })
                    .list();
        } catch (DataAccessException ex) {
            if (isMissingObjectOrColumn(ex)) {
                return List.of();
            }
            throw ex;
        }
    }

    // ---- Ed-Fi v7.x JSON Payload Builders --------------------------------------------------------------

    private static ObjectNode buildSchoolPayload(int edFiSchoolId, int leaId, SchoolRow school) {
        ObjectNode node = JSON.createObjectNode();
        node.put("schoolId", edFiSchoolId);
        node.put("nameOfInstitution", school.name());

        ArrayNode categories = JSON.createArrayNode();
        ObjectNode cat = JSON.createObjectNode();
        cat.put("educationOrganizationCategoryDescriptor",
                "uri://ed-fi.org/EducationOrganizationCategoryDescriptor#School");
        categories.add(cat);
        node.set("educationOrganizationCategories", categories);

        ArrayNode gradeLevels = JSON.createArrayNode();
        ObjectNode gl = JSON.createObjectNode();
        gl.put("gradeLevelDescriptor", "uri://ed-fi.org/GradeLevelDescriptor#Tenth grade");
        gradeLevels.add(gl);
        node.set("gradeLevels", gradeLevels);

        ObjectNode leaRef = JSON.createObjectNode();
        leaRef.put("localEducationAgencyId", leaId);
        node.set("localEducationAgencyReference", leaRef);
        return node;
    }

    private static ObjectNode buildCoursePayload(CourseRow course, int educationOrganizationId) {
        ObjectNode node = JSON.createObjectNode();
        node.put("courseCode", course.courseCode());
        node.put("courseTitle", course.title());
        node.put("numberOfParts", 1);

        ObjectNode orgRef = JSON.createObjectNode();
        orgRef.put("educationOrganizationId", educationOrganizationId);
        node.set("educationOrganizationReference", orgRef);

        ArrayNode idCodes = JSON.createArrayNode();
        ObjectNode idCode = JSON.createObjectNode();
        idCode.put("courseIdentificationSystemDescriptor",
                "uri://ed-fi.org/CourseIdentificationSystemDescriptor#LEA course code");
        idCode.put("identificationCode", course.courseCode());
        idCodes.add(idCode);
        if (course.scedCode() != null && !course.scedCode().isBlank()) {
            ObjectNode sced = JSON.createObjectNode();
            sced.put("courseIdentificationSystemDescriptor",
                    "uri://ed-fi.org/CourseIdentificationSystemDescriptor#SCED course code");
            sced.put("identificationCode", course.scedCode());
            idCodes.add(sced);
        }
        node.set("identificationCodes", idCodes);
        return node;
    }

    private static ObjectNode buildSectionPayload(
            String sectionIdentifier,
            String courseCode,
            int edFiSchoolId,
            int schoolYear,
            String sessionName) {
        ObjectNode node = JSON.createObjectNode();
        node.put("sectionIdentifier", sectionIdentifier);
        ObjectNode offeringRef = JSON.createObjectNode();
        offeringRef.put("localCourseCode", courseCode);
        offeringRef.put("schoolId", edFiSchoolId);
        offeringRef.put("schoolYear", schoolYear);
        offeringRef.put("sessionName", sessionName);
        node.set("courseOfferingReference", offeringRef);
        return node;
    }

    private static ObjectNode buildStaffPayload(StaffRow staff) {
        String staffUniqueId = (staff.pic() != null && !staff.pic().isBlank())
                ? staff.pic()
                : "STAFF-" + staff.id();
        String firstName = staff.legalFirstName();
        String lastName = staff.legalLastName();
        if (firstName == null || lastName == null) {
            String[] split = splitDisplayName(staff.displayName());
            if (firstName == null) {
                firstName = split[0];
            }
            if (lastName == null) {
                lastName = split[1];
            }
        }
        ObjectNode node = JSON.createObjectNode();
        node.put("staffUniqueId", staffUniqueId);
        node.put("firstName", firstName);
        node.put("lastSurname", lastName);
        if (staff.email() != null && !staff.email().isBlank()) {
            ArrayNode emails = JSON.createArrayNode();
            ObjectNode em = JSON.createObjectNode();
            em.put("electronicMailAddress", staff.email());
            em.put("electronicMailTypeDescriptor", "uri://ed-fi.org/ElectronicMailTypeDescriptor#Work");
            emails.add(em);
            node.set("electronicMails", emails);
        }
        return node;
    }

    private static ObjectNode buildStudentPayload(StudentRow student) {
        ObjectNode node = JSON.createObjectNode();
        node.put("studentUniqueId", student.uic());
        node.put("firstName", student.firstName());
        if (student.middleName() != null && !student.middleName().isBlank()) {
            node.put("middleName", student.middleName());
        }
        node.put("lastSurname", student.lastName());
        if (student.birthDate() != null) {
            node.put("birthDate", student.birthDate().toString());
        }
        return node;
    }

    private static ObjectNode buildStudentEdOrgAssocPayload(StudentRow student, int edFiSchoolId) {
        ObjectNode node = JSON.createObjectNode();
        ObjectNode studentRef = JSON.createObjectNode();
        studentRef.put("studentUniqueId", student.uic());
        node.set("studentReference", studentRef);

        ObjectNode orgRef = JSON.createObjectNode();
        orgRef.put("educationOrganizationId", edFiSchoolId);
        node.set("educationOrganizationReference", orgRef);

        node.put("sexDescriptor", mapGenderToSexDescriptor(student.gender()));
        return node;
    }

    private static ObjectNode buildStudentSchoolAssocPayload(
            StudentRow student, EnrollmentRow enr, int edFiSchoolId) {
        ObjectNode node = JSON.createObjectNode();
        ObjectNode studentRef = JSON.createObjectNode();
        studentRef.put("studentUniqueId", student.uic());
        node.set("studentReference", studentRef);

        ObjectNode schoolRef = JSON.createObjectNode();
        schoolRef.put("schoolId", edFiSchoolId);
        node.set("schoolReference", schoolRef);

        node.put("entryDate", enr.startDate().toString());
        String gradeLevel = enr.gradeLevel() != null ? enr.gradeLevel() : student.gradeLevel();
        node.put("entryGradeLevelDescriptor", mapGradeLevelDescriptor(gradeLevel));
        if (enr.endDate() != null) {
            node.put("exitWithdrawDate", enr.endDate().toString());
        }
        return node;
    }

    private static ObjectNode buildStudentSectionAssocPayload(
            StudentRow student, ScheduleRow sched, SectionMeta meta, int schoolYear) {
        ObjectNode node = JSON.createObjectNode();
        ObjectNode studentRef = JSON.createObjectNode();
        studentRef.put("studentUniqueId", student.uic());
        node.set("studentReference", studentRef);

        ObjectNode sectionRef = JSON.createObjectNode();
        sectionRef.put("localCourseCode", meta.courseCode());
        sectionRef.put("schoolId", meta.edFiSchoolId());
        sectionRef.put("schoolYear", schoolYear);
        sectionRef.put("sectionIdentifier", meta.sectionIdentifier());
        sectionRef.put("sessionName", meta.sessionName());
        node.set("sectionReference", sectionRef);

        node.put("beginDate", sched.startDate().toString());
        if (sched.endDate() != null) {
            node.put("endDate", sched.endDate().toString());
        }
        return node;
    }

    private static ObjectNode buildAttendanceEventPayload(
            StudentRow student, AttendanceRow att, int edFiSchoolId, int schoolYear) {
        ObjectNode node = JSON.createObjectNode();
        ObjectNode studentRef = JSON.createObjectNode();
        studentRef.put("studentUniqueId", student.uic());
        node.set("studentReference", studentRef);

        ObjectNode schoolRef = JSON.createObjectNode();
        schoolRef.put("schoolId", edFiSchoolId);
        node.set("schoolReference", schoolRef);

        ObjectNode sessionRef = JSON.createObjectNode();
        sessionRef.put("schoolId", edFiSchoolId);
        sessionRef.put("schoolYear", schoolYear);
        sessionRef.put("sessionName", schoolYear + " School Year");
        node.set("sessionReference", sessionRef);

        node.put("eventDate", att.attendanceDate().toString());
        node.put("attendanceEventCategoryDescriptor",
                mapAttendanceCategoryDescriptor(att.attendanceCategory(), att.countsAsPresent()));
        if (att.comment() != null && !att.comment().isBlank()) {
            node.put("attendanceEventReason", trimToNull(att.comment(), 255));
        }
        return node;
    }

    private static ObjectNode buildGradePayload(
            StudentRow student,
            TermGradeRow gr,
            int edFiSchoolId,
            int schoolYear,
            String sectionIdentifier,
            String sessionName,
            LocalDate beginDate) {
        ObjectNode node = JSON.createObjectNode();
        ObjectNode ssaRef = JSON.createObjectNode();
        ssaRef.put("beginDate", beginDate.toString());
        ssaRef.put("localCourseCode", gr.courseCode());
        ssaRef.put("schoolId", edFiSchoolId);
        ssaRef.put("schoolYear", schoolYear);
        ssaRef.put("sectionIdentifier", sectionIdentifier);
        ssaRef.put("sessionName", sessionName);
        ssaRef.put("studentUniqueId", student.uic());
        node.set("studentSectionAssociationReference", ssaRef);

        ObjectNode gpRef = JSON.createObjectNode();
        gpRef.put("gradingPeriodDescriptor", "uri://ed-fi.org/GradingPeriodDescriptor#Grading Period");
        gpRef.put("gradingPeriodName", gr.gradingPeriodName() != null ? gr.gradingPeriodName() : gr.gradingPeriodCode());
        gpRef.put("schoolId", edFiSchoolId);
        gpRef.put("schoolYear", schoolYear);
        node.set("gradingPeriodReference", gpRef);

        node.put("gradeTypeDescriptor", "uri://ed-fi.org/GradeTypeDescriptor#Grading Period");
        if (gr.letterGrade() != null && !gr.letterGrade().isBlank()) {
            node.put("letterGradeEarned", gr.letterGrade());
        }
        if (gr.percentage() != null) {
            node.put("numericGradeEarned", gr.percentage());
        }
        return node;
    }

    // ---- District Data Loaders (100% Matched to Real SIS Schema) ---------------------------------------

    private record RawSettingsRow(
            boolean enabled,
            String apiMode,
            String apiBaseUrl,
            String oauthTokenUrl,
            int schoolYear,
            String leaCode,
            String clientId,
            String clientSecretEnc,
            boolean publishDemographics,
            boolean publishRosters,
            boolean publishAttendance,
            boolean publishGrades,
            boolean snackpackEnabled,
            Instant lastTestedAt,
            String lastTestStatus,
            String lastTestMessage,
            Instant lastPublishedAt,
            String lastPublishSummaryJson) {}

    private record SchoolRow(long id, String name, String stateSchoolCode, String entityType) {}

    private record CourseRow(long id, Long schoolId, String courseCode, String title, String scedCode) {}

    private record SectionRow(long id, long schoolId, long courseId, String courseCode, String sectionNumber, String termName) {}

    private record SectionMeta(int edFiSchoolId, String courseCode, String sectionIdentifier, String sessionName) {}

    private record StaffRow(
            long id,
            String email,
            String displayName,
            String pic,
            String legalFirstName,
            String legalLastName) {}

    private record StudentRow(
            long id,
            long schoolId,
            String sisId,
            String uic,
            String firstName,
            String middleName,
            String lastName,
            LocalDate birthDate,
            String gender,
            String gradeLevel) {}

    private record EnrollmentRow(
            long id,
            long studentId,
            long schoolId,
            String gradeLevel,
            LocalDate startDate,
            LocalDate endDate) {}

    private record ScheduleRow(
            long id,
            long studentId,
            long sectionId,
            long schoolId,
            String courseCode,
            String sectionNumber,
            String termName,
            LocalDate startDate,
            LocalDate endDate) {}

    private record AttendanceRow(
            long id,
            long studentId,
            long schoolId,
            LocalDate attendanceDate,
            String attendanceCode,
            String attendanceCategory,
            boolean countsAsPresent,
            String comment) {}

    private record TermGradeRow(
            long id,
            long studentId,
            long sectionId,
            long schoolId,
            BigDecimal percentage,
            String letterGrade,
            String gradingPeriodCode,
            String gradingPeriodName,
            LocalDate gradingPeriodBeginDate,
            String courseCode,
            String sectionNumber,
            String termName) {}

    private List<SchoolRow> loadActiveSchools(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT id, name, state_school_code, entity_type
                        FROM dbo.schools
                        WHERE active = 1
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> new SchoolRow(
                        rs.getLong("id"),
                        rs.getString("name"),
                        trimToNull(rs.getString("state_school_code"), 20),
                        rs.getString("entity_type")))
                .list();
    }

    private List<CourseRow> loadActiveCourses(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT id, school_id, course_code, title, sced_code
                        FROM dbo.courses
                        WHERE active = 1
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> {
                    long sch = rs.getLong("school_id");
                    Long schoolId = rs.wasNull() ? null : sch;
                    return new CourseRow(
                            rs.getLong("id"),
                            schoolId,
                            rs.getString("course_code"),
                            rs.getString("title"),
                            trimToNull(rs.getString("sced_code"), 20));
                })
                .list();
    }

    private List<SectionRow> loadActiveSections(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT s.id,
                               s.school_id,
                               s.course_id,
                               c.course_code,
                               s.section_number,
                               t.name AS term_name
                        FROM dbo.sections AS s
                        JOIN dbo.courses AS c ON c.id = s.course_id
                        LEFT JOIN dbo.terms AS t ON t.id = s.term_id
                        WHERE s.active = 1
                        ORDER BY s.id ASC
                        """)
                .query((rs, n) -> new SectionRow(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getLong("course_id"),
                        rs.getString("course_code"),
                        rs.getString("section_number"),
                        rs.getString("term_name")))
                .list();
    }

    private List<StaffRow> loadActiveStaff(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT u.id,
                               u.email,
                               u.display_name,
                               COALESCE(NULLIF(LTRIM(RTRIM(sp.pic)), N''), NULLIF(LTRIM(RTRIM(u.state_staff_id)), N'')) AS staff_pic,
                               sp.legal_first_name,
                               sp.legal_last_name
                        FROM dbo.users AS u
                        LEFT JOIN dbo.staff_profiles AS sp ON sp.user_id = u.id
                        WHERE u.status = N'active'
                          AND (
                              sp.id IS NOT NULL
                              OR EXISTS (SELECT 1 FROM dbo.section_teachers AS st WHERE st.user_id = u.id AND st.active = 1)
                              OR EXISTS (
                                  SELECT 1
                                  FROM dbo.user_role_assignments AS ura
                                  JOIN dbo.roles AS r ON r.id = ura.role_id
                                  WHERE ura.user_id = u.id
                                    AND ura.active = 1
                                    AND LOWER(r.role_key) NOT IN (N'guardian', N'parent', N'student')
                              )
                          )
                        ORDER BY u.id ASC
                        """)
                .query((rs, n) -> new StaffRow(
                        rs.getLong("id"),
                        rs.getString("email"),
                        rs.getString("display_name"),
                        trimToNull(rs.getString("staff_pic"), 32),
                        trimToNull(rs.getString("legal_first_name"), 100),
                        trimToNull(rs.getString("legal_last_name"), 100)))
                .list();
    }

    private List<StudentRow> loadActiveStudents(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT id,
                               school_id,
                               sis_id,
                               COALESCE(NULLIF(LTRIM(RTRIM(state_student_id)), N''), NULLIF(LTRIM(RTRIM(uic)), N'')) AS effective_uic,
                               first_name,
                               middle_name,
                               last_name,
                               birth_date,
                               gender,
                               grade_level
                        FROM dbo.students
                        WHERE status = N'active'
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> new StudentRow(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getString("sis_id"),
                        trimToNull(rs.getString("effective_uic"), 32),
                        rs.getString("first_name"),
                        trimToNull(rs.getString("middle_name"), 100),
                        rs.getString("last_name"),
                        readLocalDate(rs, "birth_date"),
                        trimToNull(rs.getString("gender"), 20),
                        trimToNull(rs.getString("grade_level"), 10)))
                .list();
    }

    private List<EnrollmentRow> loadActiveEnrollments(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT id, student_id, school_id, grade_level, start_date, end_date
                        FROM dbo.enrollments
                        WHERE status = N'active' OR end_date IS NULL
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> new EnrollmentRow(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        rs.getLong("school_id"),
                        trimToNull(rs.getString("grade_level"), 10),
                        readLocalDate(rs, "start_date"),
                        readLocalDate(rs, "end_date")))
                .list();
    }

    private List<ScheduleRow> loadActiveSchedules(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT ss.id,
                               ss.student_id,
                               ss.section_id,
                               sec.school_id,
                               c.course_code,
                               sec.section_number,
                               t.name AS term_name,
                               ss.start_date,
                               ss.end_date
                        FROM dbo.student_schedules AS ss
                        JOIN dbo.sections AS sec ON sec.id = ss.section_id
                        JOIN dbo.courses AS c ON c.id = sec.course_id
                        LEFT JOIN dbo.terms AS t ON t.id = sec.term_id
                        WHERE ss.status = N'active'
                        ORDER BY ss.id ASC
                        """)
                .query((rs, n) -> new ScheduleRow(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        rs.getLong("section_id"),
                        rs.getLong("school_id"),
                        rs.getString("course_code"),
                        rs.getString("section_number"),
                        rs.getString("term_name"),
                        readLocalDate(rs, "start_date"),
                        readLocalDate(rs, "end_date")))
                .list();
    }

    private List<AttendanceRow> loadAttendanceRecords(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT ar.id,
                               ar.student_id,
                               ar.school_id,
                               ar.attendance_date,
                               ac.code AS attendance_code,
                               ac.category AS attendance_category,
                               ac.counts_as_present,
                               ar.comment
                        FROM dbo.attendance_records AS ar
                        JOIN dbo.attendance_codes AS ac ON ac.id = ar.attendance_code_id
                        ORDER BY ar.attendance_date DESC, ar.id ASC
                        """)
                .query((rs, n) -> new AttendanceRow(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        rs.getLong("school_id"),
                        readLocalDate(rs, "attendance_date"),
                        rs.getString("attendance_code"),
                        rs.getString("attendance_category"),
                        rs.getBoolean("counts_as_present"),
                        rs.getString("comment")))
                .list();
    }

    private List<TermGradeRow> loadPostedTermMarks(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT tm.id,
                               tm.student_id,
                               tm.section_id,
                               tm.school_id,
                               tm.percentage,
                               tm.letter_grade,
                               gp.code AS grading_period_code,
                               gp.name AS grading_period_name,
                               gp.starts_on AS grading_period_begin_date,
                               c.course_code,
                               sec.section_number,
                               t.name AS term_name
                        FROM dbo.term_marks AS tm
                        JOIN dbo.grading_periods AS gp ON gp.id = tm.grading_period_id
                        JOIN dbo.sections AS sec ON sec.id = tm.section_id
                        JOIN dbo.courses AS c ON c.id = sec.course_id
                        LEFT JOIN dbo.terms AS t ON t.id = sec.term_id
                        WHERE tm.status IN (N'posted', N'approved')
                        ORDER BY tm.id ASC
                        """)
                .query((rs, n) -> new TermGradeRow(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        rs.getLong("section_id"),
                        rs.getLong("school_id"),
                        rs.getBigDecimal("percentage"),
                        trimToNull(rs.getString("letter_grade"), 10),
                        rs.getString("grading_period_code"),
                        rs.getString("grading_period_name"),
                        readLocalDate(rs, "grading_period_begin_date"),
                        rs.getString("course_code"),
                        rs.getString("section_number"),
                        rs.getString("term_name")))
                .list();
    }

    private Long findLocalStudentIdByUic(JdbcClient jdbc, String uic) {
        return jdbc.sql("""
                        SELECT TOP (1) id
                        FROM dbo.students
                        WHERE REPLACE(REPLACE(LTRIM(RTRIM(COALESCE(state_student_id, N''))), N'-', N''), N' ', N'') = ?
                           OR REPLACE(REPLACE(LTRIM(RTRIM(COALESCE(uic, N''))), N'-', N''), N' ', N'') = ?
                        ORDER BY id ASC
                        """)
                .params(uic, uic)
                .query(Long.class)
                .optional()
                .orElse(null);
    }

    // ---- Database Persistence Helpers ------------------------------------------------------------------

    private void recordTestOutcome(
            DataSource ds,
            long actorUserId,
            String apiMode,
            boolean ok,
            String message,
            long durationMs,
            ConnectionTestResult result) {
        String status = ok ? "ok" : "failed";
        String summaryJson = JSON.writeValueAsString(Map.of(
                "ok", result.ok(),
                "apiMode", result.apiMode(),
                "apiVersion", result.apiVersion() != null ? result.apiVersion() : "",
                "dataModels", result.dataModels(),
                "message", result.message() != null ? result.message() : ""));

        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.midatahub_settings
                        SET last_tested_at = SYSUTCDATETIME(),
                            last_test_status = ?,
                            last_test_message = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = 1
                        """)) {
                    ps.setString(1, status);
                    setNullableString(ps, 2, trimToNull(message, 500));
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException ex) {
            log.warn("Failed to update midatahub_settings test outcome: {}", ex.getMessage());
        }

        insertPublishRun(
                ds,
                actorUserId,
                "test",
                apiMode,
                status,
                0, 0, 0, 0, 0, 0, 0,
                0,
                ok ? 0 : 1,
                summaryJson,
                ok ? null : trimToNull(message, 1000),
                durationMs);
    }

    private long insertPublishRun(
            DataSource ds,
            long actorUserId,
            String runKind,
            String apiMode,
            String status,
            int schoolsPushed,
            int studentsPushed,
            int staffPushed,
            int sectionsPushed,
            int enrollmentsPushed,
            int attendancePushed,
            int gradesPushed,
            int warningCount,
            int errorCount,
            String summaryJson,
            String errorMessage,
            long durationMs) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.midatahub_publish_runs (
                            run_kind, api_mode, triggered_by_user_id, status,
                            schools_pushed, students_pushed, staff_pushed, sections_pushed,
                            enrollments_pushed, attendance_pushed, grades_pushed,
                            warning_count, error_count, summary_json, error_message,
                            duration_ms, finished_at
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSUTCDATETIME());
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setString(1, runKind);
                    ps.setString(2, apiMode);
                    if (actorUserId > 0) {
                        ps.setLong(3, actorUserId);
                    } else {
                        ps.setNull(3, Types.BIGINT);
                    }
                    ps.setString(4, status);
                    ps.setInt(5, schoolsPushed);
                    ps.setInt(6, studentsPushed);
                    ps.setInt(7, staffPushed);
                    ps.setInt(8, sectionsPushed);
                    ps.setInt(9, enrollmentsPushed);
                    ps.setInt(10, attendancePushed);
                    ps.setInt(11, gradesPushed);
                    ps.setInt(12, warningCount);
                    ps.setInt(13, errorCount);
                    setNullableString(ps, 14, summaryJson);
                    setNullableString(ps, 15, trimToNull(errorMessage, 1000));
                    ps.setLong(16, Math.max(0L, durationMs));
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to record MiDataHub publish run.", ex);
        }
    }

    private void updateLastPublishedSummary(DataSource ds, long actorUserId, String summaryJson) {
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.midatahub_settings
                        SET last_published_at = SYSUTCDATETIME(),
                            last_publish_summary_json = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = 1
                        """)) {
                    setNullableString(ps, 1, summaryJson);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException ex) {
            log.warn("Failed to update midatahub_settings last_published_at: {}", ex.getMessage());
        }
    }

    private Optional<RawSettingsRow> loadRawSettings(JdbcClient jdbc) {
        try {
            return jdbc.sql("""
                            SELECT enabled,
                                   api_mode,
                                   api_base_url,
                                   oauth_token_url,
                                   school_year,
                                   lea_code,
                                   client_id,
                                   client_secret_enc,
                                   publish_demographics,
                                   publish_rosters,
                                   publish_attendance,
                                   publish_grades,
                                   snackpack_enabled,
                                   last_tested_at,
                                   last_test_status,
                                   last_test_message,
                                   last_published_at,
                                   last_publish_summary_json
                            FROM dbo.midatahub_settings
                            WHERE id = 1
                            """)
                    .query((rs, n) -> new RawSettingsRow(
                            rs.getBoolean("enabled"),
                            rs.getString("api_mode"),
                            rs.getString("api_base_url"),
                            rs.getString("oauth_token_url"),
                            rs.getInt("school_year"),
                            rs.getString("lea_code"),
                            rs.getString("client_id"),
                            rs.getString("client_secret_enc"),
                            rs.getBoolean("publish_demographics"),
                            rs.getBoolean("publish_rosters"),
                            rs.getBoolean("publish_attendance"),
                            rs.getBoolean("publish_grades"),
                            rs.getBoolean("snackpack_enabled"),
                            readUtcInstant(rs, "last_tested_at"),
                            rs.getString("last_test_status"),
                            rs.getString("last_test_message"),
                            readUtcInstant(rs, "last_published_at"),
                            rs.getString("last_publish_summary_json")))
                    .optional();
        } catch (DataAccessException ex) {
            if (isMissingObjectOrColumn(ex)) {
                return Optional.empty();
            }
            throw ex;
        }
    }

    private static boolean hasMiDataHubTables(JdbcClient jdbc) {
        Integer present = jdbc.sql("""
                        SELECT CASE
                            WHEN OBJECT_ID(N'dbo.midatahub_settings', N'U') IS NOT NULL
                             AND OBJECT_ID(N'dbo.midatahub_publish_runs', N'U') IS NOT NULL
                             AND OBJECT_ID(N'dbo.midatahub_snackpack_imports', N'U') IS NOT NULL
                            THEN 1 ELSE 0
                        END
                        """)
                .query(Integer.class)
                .optional()
                .orElse(0);
        return present != null && present == 1;
    }

    // ---- Envelope Encryption Helpers (Matching LmsFederationService Pattern) ---------------------------

    public static String clientSecretAadContext(String districtSlug) {
        return normalizeSlug(districtSlug) + "|midatahub_settings|1|client_secret";
    }

    private String encryptValue(String districtSlug, String purpose, String aadContext, String plaintext) {
        String cacheKey = districtSlug + "|" + purpose;
        WrappedDek dek = dekCache.compute(cacheKey, (k, existing) -> {
            if (existing == null || cipher.needsRewrap(existing)) {
                return cipher.generateDek(districtSlug, purpose);
            }
            return existing;
        });
        byte[] plainBytes = plaintext.getBytes(StandardCharsets.UTF_8);
        try {
            byte[] ct = cipher.encrypt(dek, plainBytes, aadContext);
            ObjectNode node = JSON.createObjectNode();
            node.put("v", ENVELOPE_SCHEMA_VERSION);
            node.put("dek", dek.encode());
            node.put("ct", Base64.getUrlEncoder().withoutPadding().encodeToString(ct));
            return JSON.writeValueAsString(node);
        } finally {
            KeyMaterialZeroizer.wipe(plainBytes);
        }
    }

    private byte[] decryptValueBytes(String envelopeJson, String expectedSlug, String expectedPurpose, String expectedAad) {
        if (envelopeJson == null || envelopeJson.isBlank()) {
            throw new EnvelopeCryptoException("Encrypted MiDataHub client secret is empty.");
        }
        JsonNode root;
        try {
            root = JSON.readTree(envelopeJson);
        } catch (RuntimeException ex) {
            throw new EnvelopeCryptoException("Encrypted MiDataHub client secret envelope is malformed.", ex);
        }
        if (root == null || root.path("v").asInt(-1) != ENVELOPE_SCHEMA_VERSION) {
            throw new EnvelopeCryptoException("Unsupported MiDataHub client secret envelope version.");
        }
        String encodedDek = root.path("dek").isString() ? root.path("dek").asString() : "";
        String encodedCt = root.path("ct").isString() ? root.path("ct").asString() : "";
        WrappedDek dek = WrappedDek.decode(encodedDek);
        if (!dek.districtSlug().equals(expectedSlug) || !expectedPurpose.equals(dek.purpose())) {
            throw new EnvelopeCryptoException("MiDataHub client secret envelope binding mismatch.");
        }
        byte[] ct = Base64.getUrlDecoder().decode(encodedCt);
        return cipher.decrypt(dek, ct, expectedAad);
    }

    private static DistrictEnvelopeCipher buildCipher(
            Environment environment, ObjectProvider<KeyRing> customKeyRing) {
        KeyRing provided = customKeyRing != null ? customKeyRing.getIfAvailable() : null;
        if (provided != null) {
            return new DistrictEnvelopeCipher(provided);
        }
        String version = environment.getProperty(PROP_MIDATAHUB_KEK_VERSION, DEFAULT_KEK_VERSION).trim();
        for (String prop : List.of(
                PROP_MIDATAHUB_KEK,
                "hydrogen.federation.kek",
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
                "Missing " + PROP_MIDATAHUB_KEK + " (or hydrogen.auth.secret-key): "
                        + "configure a base64-encoded 32-byte AES-256 KEK for MiDataHub secret encryption.");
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

    // ---- Misc Validation & Mapping Helpers -------------------------------------------------------------

    private String normalizeAndValidateOptionalUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return null;
        }
        String trimmed = stripTrailingSlashes(rawUrl.trim());
        client.validateUrlForConfig(trimmed);
        return trimmed;
    }

    private static String normalizeApiMode(String rawMode) {
        if (rawMode == null || rawMode.isBlank()) {
            return MiDataHubSisModels.API_MODE_EDFI_V7;
        }
        String norm = rawMode.trim().toLowerCase(Locale.ROOT);
        if (!MiDataHubSisModels.VALID_API_MODES.contains(norm)) {
            throw new IllegalArgumentException("Unsupported MiDataHub apiMode: " + rawMode);
        }
        return norm;
    }

    private static String resolveEffectiveSlug(JdbcClient jdbc, String explicitSlug) {
        if (explicitSlug != null && !explicitSlug.isBlank()) {
            return normalizeSlug(explicitSlug);
        }
        Optional<String> dbSlug = jdbc.sql("SELECT TOP (1) slug FROM dbo.districts ORDER BY id ASC")
                .query(String.class)
                .optional()
                .filter(s -> s != null && !s.isBlank());
        if (dbSlug.isPresent()) {
            return normalizeSlug(dbSlug.get());
        }
        return normalizeSlug(TenantContext.current().map(TenantDescriptor::slug).orElse("default"));
    }

    private static String resolveDistrictLeaCode(JdbcClient jdbc, String configuredLeaCode) {
        if (configuredLeaCode != null && !configuredLeaCode.isBlank()) {
            return configuredLeaCode.trim();
        }
        try {
            return jdbc.sql("SELECT TOP (1) state_district_code FROM dbo.districts ORDER BY id ASC")
                    .query(String.class)
                    .optional()
                    .map(s -> trimToNull(s, 32))
                    .orElse(null);
        } catch (DataAccessException ignored) {
            return null;
        }
    }

    private static int resolveEdFiSchoolId(SchoolRow school, int leaId) {
        if (school.stateSchoolCode() != null && school.stateSchoolCode().matches("^[0-9]{1,9}$")) {
            int parsed = Integer.parseInt(school.stateSchoolCode());
            if (parsed > 0) {
                return parsed;
            }
        }
        long derived = (leaId * 1000L) + (school.id() % 1000L);
        return (int) Math.min(Integer.MAX_VALUE, Math.max(1L, derived));
    }

    private static int parsePositiveIntOrDefault(String raw, int fallback) {
        if (raw != null && raw.matches("^[0-9]{1,9}$")) {
            int parsed = Integer.parseInt(raw);
            if (parsed > 0) {
                return parsed;
            }
        }
        return fallback;
    }

    private static String buildSectionIdentifier(String courseCode, String sectionNumber, long sectionId) {
        return courseCode + "-" + sectionNumber + "-" + sectionId;
    }

    private static String[] splitDisplayName(String displayName) {
        if (displayName == null || displayName.isBlank()) {
            return new String[] {"Staff", "Member"};
        }
        String trimmed = displayName.trim();
        int space = trimmed.indexOf(' ');
        if (space <= 0) {
            return new String[] {trimmed, trimmed};
        }
        String first = trimmed.substring(0, space).trim();
        String last = trimmed.substring(space + 1).trim();
        return new String[] {first.isEmpty() ? "Staff" : first, last.isEmpty() ? first : last};
    }

    private static String mapGenderToSexDescriptor(String gender) {
        if (gender == null || gender.isBlank()) {
            return "uri://ed-fi.org/SexDescriptor#Not Selected";
        }
        return switch (gender.trim().toLowerCase(Locale.ROOT)) {
            case "f", "female" -> "uri://ed-fi.org/SexDescriptor#Female";
            case "m", "male" -> "uri://ed-fi.org/SexDescriptor#Male";
            default -> "uri://ed-fi.org/SexDescriptor#Not Selected";
        };
    }

    private static String mapGradeLevelDescriptor(String gradeLevel) {
        if (gradeLevel == null || gradeLevel.isBlank()) {
            return "uri://ed-fi.org/GradeLevelDescriptor#Other";
        }
        return switch (gradeLevel.trim().toUpperCase(Locale.ROOT)) {
            case "PK", "PREK" -> "uri://ed-fi.org/GradeLevelDescriptor#Preschool/Prekindergarten";
            case "K", "KG" -> "uri://ed-fi.org/GradeLevelDescriptor#Kindergarten";
            case "1", "01" -> "uri://ed-fi.org/GradeLevelDescriptor#First grade";
            case "2", "02" -> "uri://ed-fi.org/GradeLevelDescriptor#Second grade";
            case "3", "03" -> "uri://ed-fi.org/GradeLevelDescriptor#Third grade";
            case "4", "04" -> "uri://ed-fi.org/GradeLevelDescriptor#Fourth grade";
            case "5", "05" -> "uri://ed-fi.org/GradeLevelDescriptor#Fifth grade";
            case "6", "06" -> "uri://ed-fi.org/GradeLevelDescriptor#Sixth grade";
            case "7", "07" -> "uri://ed-fi.org/GradeLevelDescriptor#Seventh grade";
            case "8", "08" -> "uri://ed-fi.org/GradeLevelDescriptor#Eighth grade";
            case "9", "09" -> "uri://ed-fi.org/GradeLevelDescriptor#Ninth grade";
            case "10" -> "uri://ed-fi.org/GradeLevelDescriptor#Tenth grade";
            case "11" -> "uri://ed-fi.org/GradeLevelDescriptor#Eleventh grade";
            case "12" -> "uri://ed-fi.org/GradeLevelDescriptor#Twelfth grade";
            default -> "uri://ed-fi.org/GradeLevelDescriptor#Other";
        };
    }

    private static String mapAttendanceCategoryDescriptor(String category, boolean countsAsPresent) {
        if (category == null) {
            return countsAsPresent
                    ? "uri://ed-fi.org/AttendanceEventCategoryDescriptor#In Attendance"
                    : "uri://ed-fi.org/AttendanceEventCategoryDescriptor#Unexcused Absence";
        }
        return switch (category.trim().toLowerCase(Locale.ROOT)) {
            case "present", "school_related" -> "uri://ed-fi.org/AttendanceEventCategoryDescriptor#In Attendance";
            case "absent_excused" -> "uri://ed-fi.org/AttendanceEventCategoryDescriptor#Excused Absence";
            case "absent_unexcused" -> "uri://ed-fi.org/AttendanceEventCategoryDescriptor#Unexcused Absence";
            case "tardy", "tardy_excused" -> "uri://ed-fi.org/AttendanceEventCategoryDescriptor#Tardy";
            case "suspended" -> countsAsPresent
                    ? "uri://ed-fi.org/AttendanceEventCategoryDescriptor#In Attendance"
                    : "uri://ed-fi.org/AttendanceEventCategoryDescriptor#Unexcused Absence";
            default -> "uri://ed-fi.org/AttendanceEventCategoryDescriptor#In Attendance";
        };
    }

    private static boolean isSsrfRejection(MiDataHubSisException ex) {
        String msg = ex.getMessage();
        if (msg == null) {
            return false;
        }
        return msg.startsWith("Blocked outbound MiDataHub URL")
                || msg.contains("must use https://")
                || msg.contains("Plain HTTP is only permitted");
    }

    private static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static Instant readUtcInstant(ResultSet rs, String col) throws SQLException {
        Timestamp ts = rs.getTimestamp(col);
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }

    private static LocalDate readLocalDate(ResultSet rs, String col) throws SQLException {
        Date d = rs.getDate(col);
        return d == null ? null : d.toLocalDate();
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

    private static String stripTrailingSlashes(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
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

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
