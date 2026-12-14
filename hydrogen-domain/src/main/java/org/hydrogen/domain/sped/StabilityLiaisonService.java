package org.hydrogen.domain.sped;

import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.CreateStabilityCaseCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.DecryptedStabilityCase;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.GrantStabilityAccessCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StabilityAccessGrant;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StabilityCaseSummary;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StabilityLiaisonDashboard;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.UpdateStabilityCaseCommand;
import org.hydrogen.domain.sped.StabilityAccessService.StabilityAccessDecision;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.WrappedDek;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Tier-3B Sealed Liaison-Only service for McKinney-Vento Homeless and Foster Care cases
 * ({@code dbo.student_stability_cases} and {@code dbo.student_stability_access_grants}).
 *
 * <ul>
 *   <li>Uses a dedicated, independent AES-256-GCM {@link DistrictEnvelopeCipher}
 *       ({@code @Qualifier("stabilityLiaisonCipher")}, configured via
 *       {@code hydrogen.sped.stability-liaison.kek}) that NEVER shares key material with
 *       {@code spedClinicalNoteCipher} or {@code hydrogen.auth.secret-key}.</li>
 *   <li>Binds every encrypted liaison narrative with GCM AAD
 *       {@code district_slug|stability_case:{id}|student:{studentId}} and purpose
 *       {@value #CRYPTO_PURPOSE}, so cross-student, cross-case, or cross-district ciphertext
 *       transplants fail authentication with {@link EnvelopeCryptoException}.</li>
 *   <li>Leaves {@code dbo.record_changes} SHA-256-only per {@code V038}'s
 *       {@code trg_student_stability_cases_record_changes} trigger — plaintext NEVER touches SQL Server.</li>
 *   <li>Enforces strict Tier-3B authorization exclusively through {@link StabilityAccessService} and
 *       serializes writes via {@link AppLockService} ({@code sped:stability:case:{studentId}:{schoolYearId}}, 10s).</li>
 * </ul>
 */
public class StabilityLiaisonService {

    public static final String CRYPTO_PURPOSE = "stability-liaison-notes";
    private static final int ENVELOPE_SCHEMA_VERSION = 2;
    private static final int LOCK_TIMEOUT_SECONDS = 10;
    private static final int IN_CHUNK_SIZE = 500;

    public static final Set<String> VALID_PROGRAM_TYPES = Set.of(
            StabilityAccessService.PROGRAM_MCKINNEY_VENTO,
            StabilityAccessService.PROGRAM_FOSTER_CARE);

    public static final Set<String> VALID_CASE_STATUSES = Set.of("active", "ended");

    public static final Set<String> VALID_NIGHTTIME_RESIDENCE_CODES = Set.of(
            "doubled_up",
            "shelter_transitional",
            "hotel_motel",
            "unsheltered",
            "foster_home",
            "group_home");

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final StabilityAccessService stabilityAccessService;
    private final SpedDistrictSettingsService settingsService;
    private final DistrictEnvelopeCipher cipher;
    private final AppLockService appLockService;
    private final ConcurrentHashMap<String, WrappedDek> districtDeks = new ConcurrentHashMap<>();

    public StabilityLiaisonService(
            StabilityAccessService stabilityAccessService,
            SpedDistrictSettingsService settingsService,
            DistrictEnvelopeCipher stabilityLiaisonCipher,
            AppLockService appLockService) {
        this.stabilityAccessService = Objects.requireNonNull(stabilityAccessService, "stabilityAccessService");
        this.settingsService = Objects.requireNonNull(settingsService, "settingsService");
        this.cipher = Objects.requireNonNull(stabilityLiaisonCipher, "stabilityLiaisonCipher");
        this.appLockService = appLockService;
    }

    /** Exact AAD context string binding a stability case ciphertext to its district, case, and student. */
    public static String caseAadContext(String districtSlug, long stabilityCaseId, long studentId) {
        return normalizeSlug(districtSlug) + "|stability_case:" + stabilityCaseId + "|student:" + studentId;
    }

    /** Exact {@link AppLockService} lock key serializing writes for a student's stability cases in a school year. */
    public static String caseLockKey(long studentId, long schoolYearId) {
        return "sped:stability:case:" + studentId + ":" + schoolYearId;
    }

    // ---- Create, Update & Close Sealed Stability Cases -------------------------------------------------

    /**
     * Creates a Tier-3B McKinney-Vento or Foster Care case, encrypting any liaison narrative in JVM
     * memory with AES-256-GCM before storing ONLY the ciphertext envelope and {@code kek_version}.
     */
    public StabilityCaseSummary createCase(
            DataSource ds, String districtSlug, long actorUserId, CreateStabilityCaseCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        String slug = normalizeSlug(districtSlug);
        String programType = normalizeEnum(cmd.programType(), VALID_PROGRAM_TYPES, "program_type");
        stabilityAccessService.requireProgramManageAccess(ds, actorUserId, programType);

        if (cmd.studentId() <= 0) {
            throw new SpedValidationException("student_id must be positive");
        }
        LocalDate identifiedOn = cmd.identifiedOn() != null ? cmd.identifiedOn() : LocalDate.now();
        String nighttimeCode = cmd.nighttimeResidenceCode() == null || cmd.nighttimeResidenceCode().isBlank()
                ? null
                : normalizeEnum(cmd.nighttimeResidenceCode(), VALID_NIGHTTIME_RESIDENCE_CODES, "nighttime_residence_code");
        String cleanNotes = cmd.notesPlaintext() == null || cmd.notesPlaintext().isBlank()
                ? null
                : cmd.notesPlaintext().trim();

        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolOfOriginId = cmd.schoolOfOriginId() != null && cmd.schoolOfOriginId() > 0
                ? cmd.schoolOfOriginId()
                : resolveStudentSchoolId(jdbc, cmd.studentId());
        long schoolYearId = cmd.schoolYearId() != null && cmd.schoolYearId() > 0
                ? cmd.schoolYearId()
                : settingsService.resolveCurrentSchoolYearId(ds);
        long liaisonUserId = cmd.liaisonUserId() != null && cmd.liaisonUserId() > 0
                ? cmd.liaisonUserId()
                : actorUserId;

        if (cmd.linkedTransportArrangementId() != null) {
            verifyTransportArrangementForStudent(jdbc, cmd.linkedTransportArrangementId(), cmd.studentId());
        }

        String lockKey = caseLockKey(cmd.studentId(), schoolYearId);
        long caseId = inAuditedTx(ds, actorUserId, lockKey, conn -> {
            try (PreparedStatement dup = conn.prepareStatement("""
                    SELECT COUNT(*)
                    FROM dbo.student_stability_cases WITH (UPDLOCK, HOLDLOCK)
                    WHERE student_id = ?
                      AND school_year_id = ?
                      AND program_type = ?
                      AND status = N'active'
                    """)) {
                dup.setLong(1, cmd.studentId());
                dup.setLong(2, schoolYearId);
                dup.setString(3, programType);
                try (ResultSet rs = dup.executeQuery()) {
                    if (rs.next() && rs.getInt(1) > 0) {
                        throw new SpedValidationException(
                                "An active " + programType + " case already exists for student "
                                        + cmd.studentId() + " in school year " + schoolYearId);
                    }
                }
            }

            long insertedId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_stability_cases (
                        student_id, school_year_id, program_type, status, identified_on, exited_on,
                        nighttime_residence_code, unaccompanied_youth, school_of_origin_id,
                        best_interest_determined_on, linked_transport_arrangement_id,
                        liaison_user_id, notes_ciphertext, kek_version
                    )
                    VALUES (?, ?, ?, N'active', ?, NULL, ?, ?, ?, ?, ?, ?, NULL, NULL)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, cmd.studentId());
                ps.setLong(2, schoolYearId);
                ps.setString(3, programType);
                ps.setDate(4, Date.valueOf(identifiedOn));
                setNullableString(ps, 5, nighttimeCode);
                ps.setBoolean(6, cmd.unaccompaniedYouth());
                ps.setLong(7, schoolOfOriginId);
                setNullableDate(ps, 8, cmd.bestInterestDeterminedOn());
                setNullableLong(ps, 9, cmd.linkedTransportArrangementId());
                ps.setLong(10, liaisonUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into student_stability_cases returned no key");
                    }
                    insertedId = keys.getLong(1);
                }
            }

            if (cleanNotes != null) {
                WrappedDek dek = currentDekForDistrict(slug);
                String aad = caseAadContext(slug, insertedId, cmd.studentId());
                byte[] encryptedBytes = cipher.encrypt(dek, cleanNotes.getBytes(StandardCharsets.UTF_8), aad);
                String envelope = encodeEnvelope(dek, encryptedBytes);
                try (PreparedStatement seal = conn.prepareStatement("""
                        UPDATE dbo.student_stability_cases
                        SET notes_ciphertext = ?,
                            kek_version = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    seal.setString(1, envelope);
                    seal.setString(2, dek.kekVersion());
                    seal.setLong(3, insertedId);
                    seal.executeUpdate();
                }
            }
            return insertedId;
        });

        return loadSummaryById(JdbcClient.create(ds), caseId)
                .orElseThrow(() -> new SpedNotFoundException("Stability case " + caseId + " not found"));
    }

    /**
     * Updates a Tier-3B stability case. If {@code cmd.notesPlaintext()} is {@code null}, existing
     * encrypted notes remain untouched; if blank, notes are cleared; if non-blank, re-encrypted with
     * a fresh AES-256-GCM envelope bound to {@code district_slug|stability_case:{id}|student:{studentId}}.
     */
    public StabilityCaseSummary updateCase(
            DataSource ds, String districtSlug, long actorUserId, long caseId, UpdateStabilityCaseCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        String slug = normalizeSlug(districtSlug);
        stabilityAccessService.requireCaseManageAccess(ds, actorUserId, caseId);

        JdbcClient jdbc = JdbcClient.create(ds);
        StabilityCaseSummary existing = loadSummaryById(jdbc, caseId)
                .orElseThrow(() -> new SpedNotFoundException("Stability case " + caseId + " not found"));

        String status = (cmd.status() == null || cmd.status().isBlank())
                ? existing.status()
                : normalizeEnum(cmd.status(), VALID_CASE_STATUSES, "status");
        LocalDate exitedOn = cmd.exitedOn() != null ? cmd.exitedOn() : existing.exitedOn();
        if ("ended".equals(status) && exitedOn == null) {
            LocalDate today = LocalDate.now();
            exitedOn = today.isBefore(existing.identifiedOn()) ? existing.identifiedOn() : today;
        }
        if (exitedOn != null && exitedOn.isBefore(existing.identifiedOn())) {
            throw new SpedValidationException("exited_on cannot precede identified_on");
        }
        if ("active".equals(status)) {
            exitedOn = null;
        }

        String nighttimeCode;
        if (cmd.nighttimeResidenceCode() == null) {
            nighttimeCode = existing.nighttimeResidenceCode();
        } else if (cmd.nighttimeResidenceCode().isBlank()) {
            nighttimeCode = null;
        } else {
            nighttimeCode = normalizeEnum(
                    cmd.nighttimeResidenceCode(), VALID_NIGHTTIME_RESIDENCE_CODES, "nighttime_residence_code");
        }
        boolean unaccompanied = cmd.unaccompaniedYouth() != null
                ? cmd.unaccompaniedYouth()
                : existing.unaccompaniedYouth();
        long schoolOfOriginId = cmd.schoolOfOriginId() != null && cmd.schoolOfOriginId() > 0
                ? cmd.schoolOfOriginId()
                : existing.schoolOfOriginId();
        LocalDate bestInterestOn = cmd.bestInterestDeterminedOn() != null
                ? cmd.bestInterestDeterminedOn()
                : existing.bestInterestDeterminedOn();
        Long transportId = cmd.linkedTransportArrangementId() != null
                ? (cmd.linkedTransportArrangementId() <= 0 ? null : cmd.linkedTransportArrangementId())
                : existing.linkedTransportArrangementId();
        long liaisonUserId = cmd.liaisonUserId() != null && cmd.liaisonUserId() > 0
                ? cmd.liaisonUserId()
                : existing.liaisonUserId();

        if (transportId != null) {
            verifyTransportArrangementForStudent(jdbc, transportId, existing.studentId());
        }

        boolean updateNotes = cmd.notesPlaintext() != null;
        String newEnvelope = null;
        String newKekVersion = null;
        if (updateNotes && !cmd.notesPlaintext().isBlank()) {
            WrappedDek dek = currentDekForDistrict(slug);
            String aad = caseAadContext(slug, caseId, existing.studentId());
            byte[] encryptedBytes = cipher.encrypt(
                    dek, cmd.notesPlaintext().trim().getBytes(StandardCharsets.UTF_8), aad);
            newEnvelope = encodeEnvelope(dek, encryptedBytes);
            newKekVersion = dek.kekVersion();
        }

        final LocalDate finalExitedOn = exitedOn;
        final String finalEnvelope = newEnvelope;
        final String finalKekVersion = newKekVersion;
        String lockKey = caseLockKey(existing.studentId(), existing.schoolYearId());
        inAuditedTx(ds, actorUserId, lockKey, conn -> {
            if (updateNotes) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.student_stability_cases
                        SET status = ?,
                            exited_on = ?,
                            nighttime_residence_code = ?,
                            unaccompanied_youth = ?,
                            school_of_origin_id = ?,
                            best_interest_determined_on = ?,
                            linked_transport_arrangement_id = ?,
                            liaison_user_id = ?,
                            notes_ciphertext = ?,
                            kek_version = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    ps.setString(1, status);
                    setNullableDate(ps, 2, finalExitedOn);
                    setNullableString(ps, 3, nighttimeCode);
                    ps.setBoolean(4, unaccompanied);
                    ps.setLong(5, schoolOfOriginId);
                    setNullableDate(ps, 6, bestInterestOn);
                    setNullableLong(ps, 7, transportId);
                    ps.setLong(8, liaisonUserId);
                    setNullableString(ps, 9, finalEnvelope);
                    setNullableString(ps, 10, finalKekVersion);
                    ps.setLong(11, caseId);
                    ps.executeUpdate();
                }
            } else {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.student_stability_cases
                        SET status = ?,
                            exited_on = ?,
                            nighttime_residence_code = ?,
                            unaccompanied_youth = ?,
                            school_of_origin_id = ?,
                            best_interest_determined_on = ?,
                            linked_transport_arrangement_id = ?,
                            liaison_user_id = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    ps.setString(1, status);
                    setNullableDate(ps, 2, finalExitedOn);
                    setNullableString(ps, 3, nighttimeCode);
                    ps.setBoolean(4, unaccompanied);
                    ps.setLong(5, schoolOfOriginId);
                    setNullableDate(ps, 6, bestInterestOn);
                    setNullableLong(ps, 7, transportId);
                    ps.setLong(8, liaisonUserId);
                    ps.setLong(9, caseId);
                    ps.executeUpdate();
                }
            }
            return null;
        });

        return loadSummaryById(JdbcClient.create(ds), caseId)
                .orElseThrow(() -> new SpedNotFoundException("Stability case " + caseId + " not found"));
    }

    /** Closes (ends) a Tier-3B stability case while preserving its encrypted audit history intact. */
    public StabilityCaseSummary closeCase(DataSource ds, long actorUserId, long caseId, LocalDate exitedOn) {
        Objects.requireNonNull(ds, "ds");
        stabilityAccessService.requireCaseManageAccess(ds, actorUserId, caseId);

        JdbcClient jdbc = JdbcClient.create(ds);
        StabilityCaseSummary existing = loadSummaryById(jdbc, caseId)
                .orElseThrow(() -> new SpedNotFoundException("Stability case " + caseId + " not found"));
        LocalDate effectiveExit = exitedOn != null ? exitedOn : LocalDate.now();
        if (effectiveExit.isBefore(existing.identifiedOn())) {
            throw new SpedValidationException("exited_on cannot precede identified_on");
        }

        String lockKey = caseLockKey(existing.studentId(), existing.schoolYearId());
        inAuditedTx(ds, actorUserId, lockKey, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.student_stability_cases
                    SET status = N'ended',
                        exited_on = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setDate(1, Date.valueOf(effectiveExit));
                ps.setLong(2, caseId);
                ps.executeUpdate();
            }
            return null;
        });

        return loadSummaryById(JdbcClient.create(ds), caseId)
                .orElseThrow(() -> new SpedNotFoundException("Stability case " + caseId + " not found"));
    }

    // ---- Tier-3B Metadata Listing, Dashboard & Decryption ----------------------------------------------

    /**
     * Lists metadata-only stability case summaries visible to {@code actorUserId}.
     * Explicitly throws {@link SpedAccessDeniedException} if the actor lacks Tier-3B liaison access
     * or any active case grant.
     */
    public List<StabilityCaseSummary> listCases(
            DataSource ds,
            long actorUserId,
            Long schoolYearIdFilter,
            String programTypeFilter,
            String statusFilter) {
        Objects.requireNonNull(ds, "ds");
        stabilityAccessService.requireDeskAccess(ds, actorUserId);

        Set<Long> visibleIds = stabilityAccessService.visibleCaseIds(ds, actorUserId);
        if (visibleIds.isEmpty()) {
            return List.of();
        }
        String cleanProgram = (programTypeFilter == null || programTypeFilter.isBlank()
                || "all".equalsIgnoreCase(programTypeFilter.trim()))
                ? null
                : normalizeEnum(programTypeFilter, VALID_PROGRAM_TYPES, "program_type");
        String cleanStatus = (statusFilter == null || statusFilter.isBlank()
                || "all".equalsIgnoreCase(statusFilter.trim()))
                ? null
                : normalizeEnum(statusFilter, VALID_CASE_STATUSES, "status");

        JdbcClient jdbc = JdbcClient.create(ds);
        List<Long> allIds = new ArrayList<>(visibleIds);
        List<StabilityCaseSummary> results = new ArrayList<>();
        for (int start = 0; start < allIds.size(); start += IN_CHUNK_SIZE) {
            List<Long> chunk = allIds.subList(start, Math.min(allIds.size(), start + IN_CHUNK_SIZE));
            StringBuilder sql = new StringBuilder(CASE_SUMMARY_SELECT_SQL + " WHERE sc.id IN (");
            appendPlaceholders(sql, chunk.size());
            sql.append(")");
            List<Object> params = new ArrayList<>(chunk);
            if (schoolYearIdFilter != null && schoolYearIdFilter > 0) {
                sql.append(" AND sc.school_year_id = ?");
                params.add(schoolYearIdFilter);
            }
            if (cleanProgram != null) {
                sql.append(" AND sc.program_type = ?");
                params.add(cleanProgram);
            }
            if (cleanStatus != null) {
                sql.append(" AND sc.status = ?");
                params.add(cleanStatus);
            }
            sql.append(" ORDER BY CASE sc.status WHEN N'active' THEN 0 ELSE 1 END, sc.identified_on DESC, sc.id DESC");
            results.addAll(jdbc.sql(sql.toString()).params(params).query((rs, n) -> mapSummary(rs)).list());
        }
        return List.copyOf(results);
    }

    /** Lists metadata-only stability cases for one student visible to {@code actorUserId}. */
    public List<StabilityCaseSummary> listCasesForStudent(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        stabilityAccessService.requireDeskAccess(ds, actorUserId);
        return listCases(ds, actorUserId, null, null, null).stream()
                .filter(c -> c.studentId() == studentId)
                .toList();
    }

    /** Builds the Tier-3B Liaison Dashboard (strictly rejected for non-liaison roles lacking grants). */
    public StabilityLiaisonDashboard getDashboard(DataSource ds, long actorUserId, Long schoolYearIdFilter) {
        Objects.requireNonNull(ds, "ds");
        stabilityAccessService.requireDeskAccess(ds, actorUserId);

        List<StabilityCaseSummary> cases = listCases(ds, actorUserId, schoolYearIdFilter, null, null);
        int active = 0;
        int ended = 0;
        int mvActive = 0;
        int fcActive = 0;
        int unaccompanied = 0;
        int transportLinked = 0;
        for (StabilityCaseSummary c : cases) {
            if (c.isActive()) {
                active++;
                if (StabilityAccessService.PROGRAM_MCKINNEY_VENTO.equals(c.programType())) {
                    mvActive++;
                } else if (StabilityAccessService.PROGRAM_FOSTER_CARE.equals(c.programType())) {
                    fcActive++;
                }
                if (c.unaccompaniedYouth()) {
                    unaccompanied++;
                }
                if (c.linkedTransportArrangementId() != null) {
                    transportLinked++;
                }
            } else {
                ended++;
            }
        }
        return new StabilityLiaisonDashboard(
                cases.size(),
                active,
                ended,
                mvActive,
                fcActive,
                unaccompanied,
                transportLinked,
                stabilityAccessService.hasLiaisonPermission(ds, actorUserId, StabilityAccessService.PROGRAM_MCKINNEY_VENTO),
                stabilityAccessService.hasLiaisonPermission(ds, actorUserId, StabilityAccessService.PROGRAM_FOSTER_CARE),
                cases);
    }

    /**
     * Decrypts a Tier-3B stability case strictly through {@link StabilityAccessService}.
     *
     * @throws SpedAccessDeniedException if {@code actorUserId} lacks matching liaison permission or active grant
     * @throws EnvelopeCryptoException if ciphertext, KEK version, district slug, case ID, or student ID AAD was tampered with
     */
    public DecryptedStabilityCase decryptCase(
            DataSource ds, String districtSlug, long actorUserId, long caseId) {
        Objects.requireNonNull(ds, "ds");
        String slug = normalizeSlug(districtSlug);
        StabilityAccessDecision decision = stabilityAccessService.requireCaseReadAccess(ds, actorUserId, caseId);

        JdbcClient jdbc = JdbcClient.create(ds);
        record SealedCaseRow(StabilityCaseSummary summary, String ciphertext) {}
        SealedCaseRow row = jdbc.sql(CASE_WITH_CIPHERTEXT_SELECT_SQL + " WHERE sc.id = ?")
                .param(caseId)
                .query((rs, n) -> new SealedCaseRow(mapSummary(rs), rs.getString("notes_ciphertext")))
                .optional()
                .orElseThrow(() -> new SpedNotFoundException("Stability case " + caseId + " not found"));

        String plaintext = null;
        if (row.ciphertext() != null && !row.ciphertext().isBlank()) {
            String expectedAad = caseAadContext(slug, row.summary().id(), row.summary().studentId());
            plaintext = decryptEnvelope(row.ciphertext(), slug, row.summary().kekVersion(), expectedAad);
        }

        List<StabilityAccessGrant> grants = decision.canManageGrants()
                ? loadGrantsForCase(jdbc, caseId)
                : List.of();
        return new DecryptedStabilityCase(row.summary(), plaintext, grants);
    }

    /** Decrypts an AES-256-GCM stability liaison ciphertext envelope under explicit district/case/student AAD. */
    public String decryptEnvelope(
            String storedCiphertext,
            String expectedDistrictSlug,
            String expectedKekVersion,
            String expectedAad) {
        if (storedCiphertext == null || storedCiphertext.isBlank()) {
            throw new EnvelopeCryptoException("Stability case ciphertext is empty");
        }
        JsonNode root;
        try {
            root = JSON.readTree(storedCiphertext);
        } catch (RuntimeException e) {
            throw new EnvelopeCryptoException("Stability case ciphertext envelope is malformed", e);
        }
        if (root == null || root.path("v").asInt(-1) != ENVELOPE_SCHEMA_VERSION) {
            throw new EnvelopeCryptoException("Unsupported stability case ciphertext version");
        }
        String encodedDek = root.path("dek").asString(null);
        String encodedCt = root.path("ct").asString(null);
        if (encodedDek == null || encodedCt == null) {
            throw new EnvelopeCryptoException("Stability case ciphertext envelope missing required fields");
        }
        WrappedDek dek = WrappedDek.decode(encodedDek);
        if (!dek.districtSlug().equals(expectedDistrictSlug)
                || !CRYPTO_PURPOSE.equals(dek.purpose())
                || (expectedKekVersion != null && !dek.kekVersion().equals(expectedKekVersion))) {
            throw new EnvelopeCryptoException(
                    "Authentication failed: wrong stability liaison key, wrong district binding, or corrupted data");
        }
        byte[] ctBytes;
        try {
            ctBytes = Base64.getUrlDecoder().decode(encodedCt);
        } catch (IllegalArgumentException e) {
            throw new EnvelopeCryptoException("Stability case ciphertext is not valid base64url", e);
        }
        byte[] plainBytes = cipher.decrypt(dek, ctBytes, expectedAad);
        return new String(plainBytes, StandardCharsets.UTF_8);
    }

    // ---- Explicit Tier-3B Case Access Grants (Grant & Revoke) ------------------------------------------

    /**
     * Grants explicit, optionally time-limited read/decrypt access on a single stability case to
     * {@code cmd.targetUserId()}. Requires matching liaison permission on the case.
     */
    public StabilityAccessGrant grantAccess(
            DataSource ds, long actorUserId, long caseId, GrantStabilityAccessCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        stabilityAccessService.requireGrantManageAccess(ds, actorUserId, caseId);

        if (cmd.targetUserId() <= 0) {
            throw new SpedValidationException("target_user_id must be positive");
        }
        if (cmd.expiresAt() != null && !cmd.expiresAt().isAfter(Instant.now())) {
            throw new SpedValidationException("expires_at must be in the future");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        StabilityCaseSummary existing = loadSummaryById(jdbc, caseId)
                .orElseThrow(() -> new SpedNotFoundException("Stability case " + caseId + " not found"));
        Integer activeTarget = jdbc.sql("SELECT COUNT(*) FROM dbo.users WHERE id = ? AND status = N'active'")
                .param(cmd.targetUserId())
                .query(Integer.class)
                .single();
        if (activeTarget == null || activeTarget == 0) {
            throw new SpedValidationException("Target user " + cmd.targetUserId() + " is not an active user");
        }

        String lockKey = caseLockKey(existing.studentId(), existing.schoolYearId());
        long grantId = inAuditedTx(ds, actorUserId, lockKey, conn -> {
            // Revoke any existing active grant for (caseId, targetUserId) to satisfy ux_student_stability_grants_active
            // while retaining full audit trail in dbo.record_changes.
            try (PreparedStatement revokeOld = conn.prepareStatement("""
                    UPDATE dbo.student_stability_access_grants
                    SET revoked_at = SYSUTCDATETIME()
                    WHERE stability_case_id = ?
                      AND user_id = ?
                      AND revoked_at IS NULL
                    """)) {
                revokeOld.setLong(1, caseId);
                revokeOld.setLong(2, cmd.targetUserId());
                revokeOld.executeUpdate();
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_stability_access_grants (
                        stability_case_id, user_id, granted_by_user_id, expires_at
                    )
                    VALUES (?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, caseId);
                ps.setLong(2, cmd.targetUserId());
                ps.setLong(3, actorUserId);
                setUtcDateTime(ps, 4, cmd.expiresAt());
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into student_stability_access_grants returned no key");
                    }
                    return keys.getLong(1);
                }
            }
        });

        return loadGrantById(JdbcClient.create(ds), grantId)
                .orElseThrow(() -> new SpedNotFoundException("Stability access grant " + grantId + " not found"));
    }

    /** Immediately revokes an explicit Tier-3B case grant, blocking all subsequent reads/decrypts. */
    public void revokeAccess(DataSource ds, long actorUserId, long caseId, long grantId) {
        Objects.requireNonNull(ds, "ds");
        stabilityAccessService.requireGrantManageAccess(ds, actorUserId, caseId);

        JdbcClient jdbc = JdbcClient.create(ds);
        StabilityCaseSummary existing = loadSummaryById(jdbc, caseId)
                .orElseThrow(() -> new SpedNotFoundException("Stability case " + caseId + " not found"));

        String lockKey = caseLockKey(existing.studentId(), existing.schoolYearId());
        inAuditedTx(ds, actorUserId, lockKey, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.student_stability_access_grants
                    SET revoked_at = SYSUTCDATETIME()
                    WHERE id = ?
                      AND stability_case_id = ?
                      AND revoked_at IS NULL
                    """)) {
                ps.setLong(1, grantId);
                ps.setLong(2, caseId);
                int updated = ps.executeUpdate();
                if (updated == 0) {
                    throw new SpedNotFoundException(
                            "Active stability access grant " + grantId + " not found on case " + caseId);
                }
            }
            return null;
        });
    }

    /** Lists all grants (active and historical) on {@code caseId} for liaison administrators. */
    public List<StabilityAccessGrant> listAccessGrants(DataSource ds, long actorUserId, long caseId) {
        Objects.requireNonNull(ds, "ds");
        stabilityAccessService.requireGrantManageAccess(ds, actorUserId, caseId);
        return loadGrantsForCase(JdbcClient.create(ds), caseId);
    }

    // ---- Internal crypto, transaction, query & JDBC helpers --------------------------------------------

    private WrappedDek currentDekForDistrict(String districtSlug) {
        return districtDeks.compute(districtSlug, (slug, existing) -> {
            if (existing == null || cipher.needsRewrap(existing)) {
                return cipher.generateDek(slug, CRYPTO_PURPOSE);
            }
            return existing;
        });
    }

    private static String encodeEnvelope(WrappedDek dek, byte[] ciphertextBytes) {
        ObjectNode node = JSON.createObjectNode();
        node.put("v", ENVELOPE_SCHEMA_VERSION);
        node.put("dek", dek.encode());
        node.put("ct", Base64.getUrlEncoder().withoutPadding().encodeToString(ciphertextBytes));
        return JSON.writeValueAsString(node);
    }

    private <T> T inAuditedTx(
            DataSource ds,
            long actorUserId,
            String lockKey,
            ActorContextConnection.ConnectionCallback<T> work) {
        if (lockKey != null && appLockService != null) {
            return appLockService.withTransactionLock(ds, lockKey, LOCK_TIMEOUT_SECONDS, jdbc -> {
                try {
                    return new ActorContextConnection(ds).callAs(actorUserId, work);
                } catch (SQLException e) {
                    throw new IllegalStateException("Tier-3B stability liaison write failed", e);
                }
            });
        }
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        return tx.execute(status -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, work);
            } catch (SQLException e) {
                throw new IllegalStateException("Tier-3B stability liaison write failed", e);
            }
        });
    }

    private static final String CASE_SUMMARY_SELECT_SQL = """
            SELECT sc.id, sc.student_id, st.sis_id, st.first_name, st.last_name, st.grade_level,
                   sc.school_year_id, sy.name AS school_year_name, sc.program_type, sc.status,
                   sc.identified_on, sc.exited_on, sc.nighttime_residence_code, sc.unaccompanied_youth,
                   sc.school_of_origin_id, sch.name AS school_of_origin_name,
                   sc.best_interest_determined_on, sc.linked_transport_arrangement_id,
                   sc.liaison_user_id, u.display_name AS liaison_display_name,
                   CAST(CASE WHEN sc.notes_ciphertext IS NOT NULL AND LEN(sc.notes_ciphertext) > 0 THEN 1 ELSE 0 END AS BIT) AS has_encrypted_notes,
                   sc.kek_version, sc.created_at, sc.updated_at
            FROM dbo.student_stability_cases sc
            JOIN dbo.students st ON st.id = sc.student_id
            JOIN dbo.school_years sy ON sy.id = sc.school_year_id
            JOIN dbo.schools sch ON sch.id = sc.school_of_origin_id
            LEFT JOIN dbo.users u ON u.id = sc.liaison_user_id
            """;

    private static final String CASE_WITH_CIPHERTEXT_SELECT_SQL = """
            SELECT sc.id, sc.student_id, st.sis_id, st.first_name, st.last_name, st.grade_level,
                   sc.school_year_id, sy.name AS school_year_name, sc.program_type, sc.status,
                   sc.identified_on, sc.exited_on, sc.nighttime_residence_code, sc.unaccompanied_youth,
                   sc.school_of_origin_id, sch.name AS school_of_origin_name,
                   sc.best_interest_determined_on, sc.linked_transport_arrangement_id,
                   sc.liaison_user_id, u.display_name AS liaison_display_name,
                   CAST(CASE WHEN sc.notes_ciphertext IS NOT NULL AND LEN(sc.notes_ciphertext) > 0 THEN 1 ELSE 0 END AS BIT) AS has_encrypted_notes,
                   sc.kek_version, sc.notes_ciphertext, sc.created_at, sc.updated_at
            FROM dbo.student_stability_cases sc
            JOIN dbo.students st ON st.id = sc.student_id
            JOIN dbo.school_years sy ON sy.id = sc.school_year_id
            JOIN dbo.schools sch ON sch.id = sc.school_of_origin_id
            LEFT JOIN dbo.users u ON u.id = sc.liaison_user_id
            """;

    private Optional<StabilityCaseSummary> loadSummaryById(JdbcClient jdbc, long caseId) {
        return jdbc.sql(CASE_SUMMARY_SELECT_SQL + " WHERE sc.id = ?")
                .param(caseId)
                .query((rs, n) -> mapSummary(rs))
                .optional();
    }

    private List<StabilityAccessGrant> loadGrantsForCase(JdbcClient jdbc, long caseId) {
        Instant now = Instant.now();
        return jdbc.sql("""
                        SELECT g.id, g.stability_case_id, g.user_id,
                               u.display_name AS user_display_name, u.email AS user_email,
                               g.granted_by_user_id, gb.display_name AS granted_by_display_name,
                               g.granted_at, g.expires_at, g.revoked_at
                        FROM dbo.student_stability_access_grants g
                        JOIN dbo.users u ON u.id = g.user_id
                        LEFT JOIN dbo.users gb ON gb.id = g.granted_by_user_id
                        WHERE g.stability_case_id = ?
                        ORDER BY g.granted_at DESC, g.id DESC
                        """)
                .param(caseId)
                .query((rs, n) -> mapGrant(rs, now))
                .list();
    }

    private Optional<StabilityAccessGrant> loadGrantById(JdbcClient jdbc, long grantId) {
        Instant now = Instant.now();
        return jdbc.sql("""
                        SELECT g.id, g.stability_case_id, g.user_id,
                               u.display_name AS user_display_name, u.email AS user_email,
                               g.granted_by_user_id, gb.display_name AS granted_by_display_name,
                               g.granted_at, g.expires_at, g.revoked_at
                        FROM dbo.student_stability_access_grants g
                        JOIN dbo.users u ON u.id = g.user_id
                        LEFT JOIN dbo.users gb ON gb.id = g.granted_by_user_id
                        WHERE g.id = ?
                        """)
                .param(grantId)
                .query((rs, n) -> mapGrant(rs, now))
                .optional();
    }

    private static StabilityCaseSummary mapSummary(ResultSet rs) throws SQLException {
        return new StabilityCaseSummary(
                rs.getLong("id"),
                rs.getLong("student_id"),
                rs.getString("sis_id"),
                rs.getString("first_name"),
                rs.getString("last_name"),
                rs.getString("grade_level"),
                rs.getLong("school_year_id"),
                rs.getString("school_year_name"),
                rs.getString("program_type"),
                rs.getString("status"),
                localDate(rs.getDate("identified_on")),
                localDate(rs.getDate("exited_on")),
                rs.getString("nighttime_residence_code"),
                rs.getBoolean("unaccompanied_youth"),
                rs.getLong("school_of_origin_id"),
                rs.getString("school_of_origin_name"),
                localDate(rs.getDate("best_interest_determined_on")),
                nullableLong(rs, "linked_transport_arrangement_id"),
                rs.getLong("liaison_user_id"),
                rs.getString("liaison_display_name"),
                rs.getBoolean("has_encrypted_notes"),
                rs.getString("kek_version"),
                utcInstant(rs, "created_at"),
                utcInstant(rs, "updated_at"));
    }

    private static StabilityAccessGrant mapGrant(ResultSet rs, Instant now) throws SQLException {
        Instant grantedAt = utcInstant(rs, "granted_at");
        Instant expiresAt = utcInstant(rs, "expires_at");
        Instant revokedAt = utcInstant(rs, "revoked_at");
        boolean active = revokedAt == null && (expiresAt == null || expiresAt.isAfter(now));
        return new StabilityAccessGrant(
                rs.getLong("id"),
                rs.getLong("stability_case_id"),
                rs.getLong("user_id"),
                rs.getString("user_display_name"),
                rs.getString("user_email"),
                rs.getLong("granted_by_user_id"),
                rs.getString("granted_by_display_name"),
                grantedAt,
                expiresAt,
                revokedAt,
                active);
    }

    private static long resolveStudentSchoolId(JdbcClient jdbc, long studentId) {
        Optional<Long> openPrimary = jdbc.sql("""
                        SELECT TOP (1) e.school_id
                        FROM dbo.enrollments e
                        WHERE e.student_id = ? AND e.is_primary = 1 AND e.end_date IS NULL
                        ORDER BY e.start_date DESC, e.id DESC
                        """)
                .param(studentId)
                .query(Long.class)
                .optional();
        if (openPrimary.isPresent()) {
            return openPrimary.get();
        }
        return jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new SpedNotFoundException("Student " + studentId + " not found"));
    }

    private static void verifyTransportArrangementForStudent(
            JdbcClient jdbc, long arrangementId, long studentId) {
        Integer count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.transport_confidential_arrangements
                        WHERE id = ? AND student_id = ?
                        """)
                .params(arrangementId, studentId)
                .query(Integer.class)
                .single();
        if (count == null || count == 0) {
            throw new SpedValidationException(
                    "Confidential transport arrangement " + arrangementId + " does not belong to student " + studentId);
        }
    }

    private static String normalizeSlug(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new SpedValidationException("District slug is required");
        }
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    private static String normalizeEnum(String raw, Set<String> allowed, String field) {
        if (raw == null || raw.isBlank()) {
            throw new SpedValidationException(field + " is required");
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(norm)) {
            throw new SpedValidationException("Invalid " + field + ": " + raw);
        }
        return norm;
    }

    private static void appendPlaceholders(StringBuilder sql, int count) {
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                sql.append(',');
            }
            sql.append('?');
        }
    }

    private static LocalDate localDate(Date d) {
        return d == null ? null : d.toLocalDate();
    }

    private static Instant utcInstant(ResultSet rs, String col) throws SQLException {
        LocalDateTime ldt = rs.getObject(col, LocalDateTime.class);
        return ldt == null ? null : ldt.toInstant(ZoneOffset.UTC);
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long val = rs.getLong(col);
        return rs.wasNull() ? null : val;
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.BIGINT);
        } else {
            ps.setLong(idx, val);
        }
    }

    private static void setNullableDate(PreparedStatement ps, int idx, LocalDate val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.DATE);
        } else {
            ps.setDate(idx, Date.valueOf(val));
        }
    }

    private static void setNullableString(PreparedStatement ps, int idx, String val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, val);
        }
    }

    private static void setUtcDateTime(PreparedStatement ps, int idx, Instant instant) throws SQLException {
        if (instant == null) {
            ps.setNull(idx, Types.TIMESTAMP);
        } else {
            ps.setObject(idx, LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
        }
    }
}
