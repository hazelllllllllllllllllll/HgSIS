package org.hydrogen.domain.fees;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.fees.FeeModels.*;
import org.hydrogen.domain.fees.FeePhase2Models.PortalWaiverRequestSummary;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.hydrogen.domain.portals.PortalAccessService.ViewerRole;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.dr.crypto.WrappedDek;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Tier-3 encrypted confidential waiver entitlement and hardship-request service backed by {@code hydrogen-dr}
 * ({@link DistrictEnvelopeCipher} AES-256-GCM envelope v2 encryption).
 *
 * <p>Plaintext notes and hardship evidence are encrypted in JVM memory BEFORE SQL {@code INSERT}.
 * GCM AAD binds every record to {@code districtSlug|studentId|schoolYearId|recordKind} (lowercased).
 * Operational assessment code calls {@link #resolveActiveEntitlementTier(DataSource, long, long, LocalDate)},
 * which returns ONLY a neutral {@link WaiverTier} enum so zero FRPL, SNAP, TANF, income, or homeless strings
 * ever leak into operational ledger postings, receipts, coach rosters, or {@code reporting_fees.*} views.
 */
public class FeeWaiverCipherService {

    public static final String CRYPTO_PURPOSE = "fees-waiver-confidential";
    public static final String RECORD_KIND_ENTITLEMENT = "waiver_entitlement";
    public static final String RECORD_KIND_REQUEST = "waiver_request";

    public static final Set<String> VALID_TIERS = Set.of("tier_a_full", "tier_b_partial");
    public static final Set<String> VALID_BASES = Set.of(
            "district_waiver_program", "mckinney_vento_foster", "hardship_approved", "nutrition_bridge");
    public static final Set<String> VALID_CHANNELS = Set.of("front_desk", "parent_portal", "student_portal");

    private static final int ENVELOPE_SCHEMA_VERSION = 2;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<Long>> LONG_LIST = new TypeReference<>() {};
    private static final DateTimeFormatter REQ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final FeeAccessService access;
    private final DistrictEnvelopeCipher cipher;
    private final ConcurrentHashMap<String, WrappedDek> districtDeks = new ConcurrentHashMap<>();

    public FeeWaiverCipherService(FeeAccessService access, DistrictEnvelopeCipher cipher) {
        this.access = Objects.requireNonNull(access, "access");
        this.cipher = Objects.requireNonNull(cipher, "cipher");
    }

    /** Creates an instance backed by an ephemeral in-memory KEK for integration tests outside {@code hydrogen-dr}. */
    public static FeeWaiverCipherService forEphemeralTest(FeeAccessService access) {
        return new FeeWaiverCipherService(
                access, new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v1"))));
    }

    public static String aadContext(String districtSlug, long studentId, long schoolYearId, String recordKind) {
        return normalizeSlug(districtSlug) + "|" + studentId + "|" + schoolYearId + "|" + normalizeKind(recordKind);
    }

    // ---- Internal neutral tier lookup for automatic operational assessment (zero FRPL leakage) ---------

    /**
     * Resolves ONLY the neutral automatic waiver tier for a student on {@code onDate}.
     * Never returns {@code basis_category} or decrypted notes.
     */
    public WaiverTier resolveActiveEntitlementTier(
            DataSource ds, long studentId, long schoolYearId, LocalDate onDate) {
        Objects.requireNonNull(ds, "ds");
        LocalDate effectiveDate = onDate != null ? onDate : LocalDate.now();
        Optional<String> tier = JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (1) waiver_tier
                        FROM dbo.fee_waiver_entitlements
                        WHERE student_id = ?
                          AND school_year_id = ?
                          AND active = 1
                          AND effective_from <= ?
                          AND (effective_to IS NULL OR effective_to >= ?)
                        ORDER BY id DESC
                        """)
                .params(studentId, schoolYearId, Date.valueOf(effectiveDate), Date.valueOf(effectiveDate))
                .query(String.class)
                .optional();
        if (tier.isEmpty()) {
            return WaiverTier.NONE;
        }
        return switch (tier.get()) {
            case "tier_a_full" -> WaiverTier.TIER_A_FULL;
            case "tier_b_partial" -> WaiverTier.TIER_B_PARTIAL;
            default -> WaiverTier.NONE;
        };
    }

    // ---- Tier-3 Confidential Entitlements (fees.waiver_entitlements_confidential ONLY) -----------------

    public long grantEntitlement(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            CreateWaiverEntitlementRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        var stuAccess = access.studentAccessFor(ds, actorUserId, req.studentId());
        if (!stuAccess.moduleEnabled() || !stuAccess.canManageConfidentialEntitlements()) {
            throw new SecurityException("Not authorized to manage Tier-3 confidential waiver entitlements.");
        }
        String tier = requireAllowed(req.waiverTier(), VALID_TIERS, "Waiver tier");
        String basis = requireAllowed(req.basisCategory(), VALID_BASES, "Basis category");
        LocalDate from = req.effectiveFrom() != null ? req.effectiveFrom() : LocalDate.now();
        if (req.effectiveTo() != null && req.effectiveTo().isBefore(from)) {
            throw new IllegalArgumentException("Effective end date cannot precede effective start date.");
        }
        long schoolYearId = currentSchoolYearId(ds);
        String slug = normalizeSlug(districtSlug);

        // USDA 7 CFR 245.6(h)-(k): nutrition_bridge fee waivers REQUIRE an active, unrevoked written
        // parental disclosure consent (program_scope = 'fee_waiver') and an append-only disclosure log entry.
        Long verifiedConsentId = null;
        Long verifiedAgreementId = null;
        if ("nutrition_bridge".equals(basis)) {
            JdbcClient jdbc = JdbcClient.create(ds);
            verifiedConsentId = jdbc.sql("""
                            SELECT TOP (1) id
                            FROM dbo.cafeteria_disclosure_consents
                            WHERE student_id = ?
                              AND school_year_id = ?
                              AND program_scope = N'fee_waiver'
                              AND consented = 1
                              AND revoked_on IS NULL
                            ORDER BY signed_on DESC, id DESC
                            """)
                    .params(req.studentId(), schoolYearId)
                    .query(Long.class)
                    .optional()
                    .orElseThrow(() -> new IllegalStateException(
                            "USDA 7 CFR 245.6(h) requires an active, unrevoked written parental disclosure consent "
                                    + "(program_scope = 'fee_waiver') before granting a nutrition_bridge fee waiver."));
            verifiedAgreementId = jdbc.sql("""
                            SELECT TOP (1) id
                            FROM dbo.cafeteria_disclosure_agreements
                            WHERE active = 1
                              AND purpose_code = N'fee_waiver'
                              AND expires_on >= CAST(SYSUTCDATETIME() AS DATE)
                            ORDER BY expires_on DESC, id DESC
                            """)
                    .query(Long.class)
                    .optional()
                    .orElse(null);
        }

        String ciphertext = null;
        String kekVersion = null;
        if (req.notesPlaintext() != null && !req.notesPlaintext().isBlank()) {
            WrappedDek dek = currentDekForDistrict(slug);
            String aad = aadContext(slug, req.studentId(), schoolYearId, RECORD_KIND_ENTITLEMENT);
            byte[] encrypted = cipher.encrypt(dek, req.notesPlaintext().trim().getBytes(StandardCharsets.UTF_8), aad);
            ciphertext = encodeEnvelope(dek, encrypted);
            kekVersion = dek.kekVersion();
        }

        final String finalCiphertext = ciphertext;
        final String finalKekVersion = kekVersion;
        final Long finalConsentId = verifiedConsentId;
        final Long finalAgreementId = verifiedAgreementId;
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                // Deactivate any prior active entitlement for this student and school year before inserting new one.
                try (PreparedStatement deact = conn.prepareStatement("""
                        UPDATE dbo.fee_waiver_entitlements
                        SET active = 0, updated_at = SYSUTCDATETIME()
                        WHERE student_id = ? AND school_year_id = ? AND active = 1
                        """)) {
                    deact.setLong(1, req.studentId());
                    deact.setLong(2, schoolYearId);
                    deact.executeUpdate();
                }
                long insertedId;
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.fee_waiver_entitlements
                            (student_id, school_year_id, waiver_tier, basis_category, effective_from, effective_to,
                             active, notes_ciphertext, kek_version, granted_by_user_id)
                        VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, req.studentId());
                    ps.setLong(2, schoolYearId);
                    ps.setString(3, tier);
                    ps.setString(4, basis);
                    ps.setDate(5, Date.valueOf(from));
                    if (req.effectiveTo() == null) {
                        ps.setNull(6, Types.DATE);
                    } else {
                        ps.setDate(6, Date.valueOf(req.effectiveTo()));
                    }
                    if (finalCiphertext == null) {
                        ps.setNull(7, Types.NVARCHAR);
                        ps.setNull(8, Types.NVARCHAR);
                    } else {
                        ps.setString(7, finalCiphertext);
                        ps.setString(8, finalKekVersion);
                    }
                    ps.setLong(9, actorUserId);
                    insertedId = readInsertedId(ps);
                }
                if ("nutrition_bridge".equals(basis)) {
                    try (PreparedStatement logPs = conn.prepareStatement("""
                            INSERT INTO dbo.cafeteria_disclosure_log
                                (student_id, consent_id, agreement_id, recipient_program, disclosed_by_user_id)
                            VALUES (?, ?, ?, N'Student Fee Waiver Program', ?)
                            """)) {
                        logPs.setLong(1, req.studentId());
                        if (finalConsentId == null) {
                            logPs.setNull(2, Types.BIGINT);
                        } else {
                            logPs.setLong(2, finalConsentId);
                        }
                        if (finalAgreementId == null) {
                            logPs.setNull(3, Types.BIGINT);
                        } else {
                            logPs.setLong(3, finalAgreementId);
                        }
                        logPs.setLong(4, actorUserId);
                        logPs.executeUpdate();
                    }
                }
                return insertedId;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save confidential waiver entitlement", e);
        }
    }

    public void deactivateEntitlement(DataSource ds, long actorUserId, long entitlementId) {
        Objects.requireNonNull(ds, "ds");
        Long studentId = JdbcClient.create(ds)
                .sql("SELECT student_id FROM dbo.fee_waiver_entitlements WHERE id = ?")
                .param(entitlementId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Waiver entitlement not found: " + entitlementId));
        var stuAccess = access.studentAccessFor(ds, actorUserId, studentId);
        if (!stuAccess.moduleEnabled() || !stuAccess.canManageConfidentialEntitlements()) {
            throw new SecurityException("Not authorized to deactivate confidential waiver entitlement.");
        }
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.fee_waiver_entitlements
                        SET active = 0, updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    ps.setLong(1, entitlementId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to deactivate confidential waiver entitlement", e);
        }
    }

    public List<ConfidentialWaiverEntitlement> listDecryptedEntitlements(
            DataSource ds, String districtSlug, long actorUserId, Long schoolIdFilter) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageConfidentialEntitlements()) {
            throw new SecurityException("Not authorized to view Tier-3 confidential waiver entitlements.");
        }
        if (schoolIdFilter != null && !desk.allowsSchool(schoolIdFilter)) {
            throw new SecurityException("Not authorized for school " + schoolIdFilter);
        }
        long schoolYearId = currentSchoolYearId(ds);
        String slug = normalizeSlug(districtSlug);
        var scope = access.studentViewFilter(ds, actorUserId);
        if (scope.isNone()) {
            return List.of();
        }
        List<Object> params = new ArrayList<>();
        params.add(schoolYearId);
        StringBuilder sql = new StringBuilder("""
                SELECT e.id, e.student_id, s.sis_id,
                       (s.last_name COLLATE DATABASE_DEFAULT + N', ' + s.first_name COLLATE DATABASE_DEFAULT) AS display_name,
                       e.school_year_id, e.waiver_tier, e.basis_category, e.effective_from, e.effective_to,
                       e.active, e.notes_ciphertext, e.kek_version, u.display_name AS granted_by
                FROM dbo.fee_waiver_entitlements AS e
                JOIN dbo.students AS s ON s.id = e.student_id
                LEFT JOIN dbo.users AS u ON u.id = e.granted_by_user_id
                WHERE e.school_year_id = ?
                """);
        if (schoolIdFilter != null) {
            sql.append(" AND s.school_id = ? ");
            params.add(schoolIdFilter);
        }
        sql.append(" AND ").append(scope.sql());
        params.addAll(scope.params());
        sql.append(" ORDER BY e.active DESC, s.last_name, s.first_name");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    long id = rs.getLong("id");
                    long studentId = rs.getLong("student_id");
                    long sy = rs.getLong("school_year_id");
                    Date effFrom = rs.getDate("effective_from");
                    Date effTo = rs.getDate("effective_to");
                    String rawCt = rs.getString("notes_ciphertext");
                    String notes = null;
                    if (rawCt != null && !rawCt.isBlank()) {
                        String aad = aadContext(slug, studentId, sy, RECORD_KIND_ENTITLEMENT);
                        notes = decryptEnvelope(rawCt, aad);
                    }
                    return new ConfidentialWaiverEntitlement(
                            id,
                            studentId,
                            rs.getString("sis_id"),
                            rs.getString("display_name"),
                            sy,
                            rs.getString("waiver_tier"),
                            rs.getString("basis_category"),
                            effFrom != null ? effFrom.toLocalDate() : null,
                            effTo != null ? effTo.toLocalDate() : null,
                            rs.getBoolean("active"),
                            notes,
                            rs.getString("kek_version"),
                            rs.getString("granted_by"));
                })
                .list();
    }

    // ---- Tier-3 Confidential Hardship / Waiver Requests (fees.waivers_review) --------------------------

    public long submitWaiverRequest(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            CreateWaiverRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        var stuAccess = access.studentAccessFor(ds, actorUserId, req.studentId());
        if (!stuAccess.moduleEnabled()
                || !(stuAccess.canReviewWaivers() || stuAccess.canManageConfidentialEntitlements() || stuAccess.canViewAccounts())) {
            throw new SecurityException("Not authorized to submit a fee waiver request for student " + req.studentId());
        }
        String channel = requireAllowed(req.submissionChannel(), VALID_CHANNELS, "Submission channel");
        if (req.evidencePlaintext() == null || req.evidencePlaintext().isBlank()) {
            throw new IllegalArgumentException("Hardship or waiver details are required.");
        }
        long schoolId = JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(req.studentId())
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + req.studentId()));
        long schoolYearId = currentSchoolYearId(ds);
        String slug = normalizeSlug(districtSlug);

        List<Long> obIds = req.obligationIds() == null ? List.of() : req.obligationIds().stream().distinct().toList();
        String obJson = JSON.writeValueAsString(obIds);
        String reqNumber = "WVR-" + LocalDate.now().format(REQ_DATE) + "-"
                + UUID.randomUUID().toString().substring(0, 6).toUpperCase(Locale.ROOT);

        WrappedDek dek = currentDekForDistrict(slug);
        String aad = aadContext(slug, req.studentId(), schoolYearId, RECORD_KIND_REQUEST);
        byte[] encrypted = cipher.encrypt(dek, req.evidencePlaintext().trim().getBytes(StandardCharsets.UTF_8), aad);
        String payload = encodeEnvelope(dek, encrypted);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.fee_waiver_requests
                            (request_number, student_id, school_id, school_year_id, submitted_by_user_id,
                             submission_channel, obligation_ids_json, evidence_ciphertext, kek_version, status)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, N'pending');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setString(1, reqNumber);
                    ps.setLong(2, req.studentId());
                    ps.setLong(3, schoolId);
                    ps.setLong(4, schoolYearId);
                    ps.setLong(5, actorUserId);
                    ps.setString(6, channel);
                    ps.setString(7, obJson);
                    ps.setString(8, payload);
                    ps.setString(9, dek.kekVersion());
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save confidential fee waiver request", e);
        }
    }

    /**
     * Submits a Tier-3 confidential fee-adjustment request from Parent Portal or Student Portal,
     * strictly gated by {@link PortalAccessService} (FERPA Age-18) and encrypted immediately in JVM
     * memory via {@link DistrictEnvelopeCipher} before SQL {@code INSERT}.
     */
    public long submitPortalWaiverRequest(
            DataSource ds,
            String districtSlug,
            PortalAccessService portalAccess,
            long portalUserId,
            long studentId,
            List<Long> obligationIds,
            String evidencePlaintext) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(portalAccess, "portalAccess");
        if (!access.isModuleEnabled(ds)) {
            throw new SecurityException("Fees module is not enabled.");
        }
        AccessDecision decision = portalAccess.authorizeStudentAccess(ds, portalUserId, studentId);
        if (!decision.allowed()) {
            throw new SecurityException("Not authorized to submit a confidential fee adjustment request for this student.");
        }
        if (evidencePlaintext == null || evidencePlaintext.isBlank()) {
            throw new IllegalArgumentException("Please include a brief reason for your request.");
        }
        String channel = decision.viewerRole() == ViewerRole.STUDENT ? "student_portal" : "parent_portal";
        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));

        List<Long> cleanObIds = new ArrayList<>();
        if (obligationIds != null && !obligationIds.isEmpty()) {
            for (Long obId : obligationIds.stream().filter(Objects::nonNull).distinct().toList()) {
                Integer valid = jdbc.sql("""
                                SELECT COUNT(*)
                                FROM dbo.fee_student_obligations AS ob
                                JOIN dbo.fee_catalog_items AS cat ON cat.id = ob.fee_catalog_id
                                WHERE ob.id = ?
                                  AND ob.student_id = ?
                                  AND ob.remaining_balance > 0.00
                                  AND ob.status IN (N'open', N'partially_paid')
                                  AND cat.waiver_eligible = 1
                                """)
                        .params(obId, studentId)
                        .query(Integer.class)
                        .single();
                if (valid == null || valid == 0) {
                    throw new IllegalArgumentException("Selected fee item is not eligible for a confidential adjustment request.");
                }
                cleanObIds.add(obId);
            }
        }

        long schoolYearId = currentSchoolYearId(ds);
        String slug = normalizeSlug(districtSlug);
        String obJson = JSON.writeValueAsString(cleanObIds);
        String reqNumber = "WVR-" + LocalDate.now().format(REQ_DATE) + "-"
                + UUID.randomUUID().toString().substring(0, 6).toUpperCase(Locale.ROOT);

        WrappedDek dek = currentDekForDistrict(slug);
        String aad = aadContext(slug, studentId, schoolYearId, RECORD_KIND_REQUEST);
        byte[] encrypted = cipher.encrypt(dek, evidencePlaintext.trim().getBytes(StandardCharsets.UTF_8), aad);
        String payload = encodeEnvelope(dek, encrypted);

        try {
            return new ActorContextConnection(ds).callAs(portalUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.fee_waiver_requests
                            (request_number, student_id, school_id, school_year_id, submitted_by_user_id,
                             submission_channel, obligation_ids_json, evidence_ciphertext, kek_version, status)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, N'pending');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setString(1, reqNumber);
                    ps.setLong(2, studentId);
                    ps.setLong(3, schoolId);
                    ps.setLong(4, schoolYearId);
                    ps.setLong(5, portalUserId);
                    ps.setString(6, channel);
                    ps.setString(7, obJson);
                    ps.setString(8, payload);
                    ps.setString(9, dek.kekVersion());
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save portal confidential fee adjustment request", e);
        }
    }

    /**
     * Lists neutral status summaries for confidential waiver requests visible to a portal user across
     * {@code permittedStudentIds}. NEVER decrypts or returns {@code evidence_ciphertext}.
     */
    public List<PortalWaiverRequestSummary> listPortalWaiverRequests(
            DataSource ds, List<Long> permittedStudentIds) {
        Objects.requireNonNull(ds, "ds");
        if (permittedStudentIds == null || permittedStudentIds.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("""
                SELECT r.id, r.request_number, r.student_id,
                       (s.first_name COLLATE DATABASE_DEFAULT + N' ' + s.last_name COLLATE DATABASE_DEFAULT) AS display_name,
                       r.status, r.submitted_at, r.guardian_response_note
                FROM dbo.fee_waiver_requests AS r
                JOIN dbo.students AS s ON s.id = r.student_id
                WHERE r.student_id IN (
                """);
        FeeLedgerService.appendPlaceholders(sql, permittedStudentIds.size());
        sql.append(") ORDER BY r.submitted_at DESC, r.id DESC");
        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(new ArrayList<>(permittedStudentIds))
                .query((rs, n) -> {
                    Timestamp ts = rs.getTimestamp("submitted_at");
                    return new PortalWaiverRequestSummary(
                            rs.getLong("id"),
                            rs.getString("request_number"),
                            rs.getLong("student_id"),
                            rs.getString("display_name"),
                            rs.getString("status"),
                            ts != null ? ts.toInstant() : Instant.now(),
                            rs.getString("guardian_response_note"));
                })
                .list();
    }

    public List<ConfidentialWaiverRequest> listWaiverRequests(
            DataSource ds, String districtSlug, long actorUserId, Long schoolIdFilter, String statusFilter, boolean decryptEvidence) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !(desk.canReviewWaivers() || desk.canManageConfidentialEntitlements())) {
            throw new SecurityException("Not authorized to view confidential fee waiver requests.");
        }
        if (schoolIdFilter != null && !desk.allowsSchool(schoolIdFilter)) {
            throw new SecurityException("Not authorized for school " + schoolIdFilter);
        }
        var scope = access.studentViewFilter(ds, actorUserId);
        if (scope.isNone()) {
            return List.of();
        }
        String slug = normalizeSlug(districtSlug);
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT r.id, r.request_number, r.student_id, s.sis_id,
                       (s.last_name COLLATE DATABASE_DEFAULT + N', ' + s.first_name COLLATE DATABASE_DEFAULT) AS display_name,
                       r.school_id, sc.name AS school_name, r.school_year_id, r.submission_channel,
                       r.obligation_ids_json, r.evidence_ciphertext, r.kek_version, r.status,
                       r.approved_pct, u.display_name AS reviewed_by, r.reviewed_at,
                       r.guardian_response_note, r.submitted_at
                FROM dbo.fee_waiver_requests AS r
                JOIN dbo.students AS s ON s.id = r.student_id
                JOIN dbo.schools AS sc ON sc.id = r.school_id
                LEFT JOIN dbo.users AS u ON u.id = r.reviewed_by_user_id
                WHERE 1 = 1
                """);
        if (schoolIdFilter != null) {
            sql.append(" AND r.school_id = ? ");
            params.add(schoolIdFilter);
        }
        if (statusFilter != null && !statusFilter.isBlank() && !"all".equalsIgnoreCase(statusFilter)) {
            sql.append(" AND r.status = ? ");
            params.add(statusFilter.trim().toLowerCase(Locale.ROOT));
        }
        sql.append(" AND ").append(scope.sql());
        params.addAll(scope.params());
        sql.append(" ORDER BY CASE WHEN r.status = N'pending' THEN 0 ELSE 1 END, r.submitted_at ASC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapRequest(rs, slug, decryptEvidence))
                .list();
    }

    public ConfidentialWaiverRequest loadDecryptedRequest(
            DataSource ds, String districtSlug, long actorUserId, long requestId) {
        Objects.requireNonNull(ds, "ds");
        String slug = normalizeSlug(districtSlug);
        ConfidentialWaiverRequest req = JdbcClient.create(ds)
                .sql("""
                        SELECT r.id, r.request_number, r.student_id, s.sis_id,
                               (s.last_name COLLATE DATABASE_DEFAULT + N', ' + s.first_name COLLATE DATABASE_DEFAULT) AS display_name,
                               r.school_id, sc.name AS school_name, r.school_year_id, r.submission_channel,
                               r.obligation_ids_json, r.evidence_ciphertext, r.kek_version, r.status,
                               r.approved_pct, u.display_name AS reviewed_by, r.reviewed_at,
                               r.guardian_response_note, r.submitted_at
                        FROM dbo.fee_waiver_requests AS r
                        JOIN dbo.students AS s ON s.id = r.student_id
                        JOIN dbo.schools AS sc ON sc.id = r.school_id
                        LEFT JOIN dbo.users AS u ON u.id = r.reviewed_by_user_id
                        WHERE r.id = ?
                        """)
                .param(requestId)
                .query((rs, n) -> mapRequest(rs, slug, false))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Waiver request not found: " + requestId));

        var stuAccess = access.studentAccessFor(ds, actorUserId, req.studentId());
        if (!stuAccess.moduleEnabled() || !(stuAccess.canReviewWaivers() || stuAccess.canManageConfidentialEntitlements())) {
            throw new SecurityException("Not authorized to decrypt confidential fee waiver request " + requestId);
        }

        // Now decrypt after authorization passes.
        String rawCt = JdbcClient.create(ds)
                .sql("SELECT evidence_ciphertext FROM dbo.fee_waiver_requests WHERE id = ?")
                .param(requestId)
                .query(String.class)
                .single();
        String aad = aadContext(slug, req.studentId(), req.schoolYearId(), RECORD_KIND_REQUEST);
        String plaintext = decryptEnvelope(rawCt, aad);

        return new ConfidentialWaiverRequest(
                req.id(), req.requestNumber(), req.studentId(), req.sisId(), req.studentDisplayName(),
                req.schoolId(), req.schoolName(), req.schoolYearId(), req.submissionChannel(),
                req.obligationIds(), plaintext, req.kekVersion(), req.status(), req.approvedPct(),
                req.reviewedByName(), req.reviewedAt(), req.guardianResponseNote(), req.submittedAt());
    }

    /** Records reviewer decision on {@code dbo.fee_waiver_requests}; ledger waiver credits are posted by {@link FeeLedgerService}. */
    void markRequestReviewed(
            DataSource ds,
            long actorUserId,
            long requestId,
            String status,
            BigDecimal approvedPct,
            String guardianResponseNote) {
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.fee_waiver_requests
                        SET status = ?, approved_pct = ?, reviewed_by_user_id = ?, reviewed_at = SYSUTCDATETIME(),
                            guardian_response_note = ?, updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    ps.setString(1, status);
                    if (approvedPct == null) {
                        ps.setNull(2, Types.DECIMAL);
                    } else {
                        ps.setBigDecimal(2, FeeModels.money(approvedPct));
                    }
                    ps.setLong(3, actorUserId);
                    if (guardianResponseNote == null || guardianResponseNote.isBlank()) {
                        ps.setNull(4, Types.NVARCHAR);
                    } else {
                        String trimmed = guardianResponseNote.trim();
                        ps.setString(4, trimmed.length() > 500 ? trimmed.substring(0, 500) : trimmed);
                    }
                    ps.setLong(5, requestId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update waiver request status", e);
        }
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private ConfidentialWaiverRequest mapRequest(ResultSet rs, String slug, boolean decryptEvidence) throws SQLException {
        long id = rs.getLong("id");
        long studentId = rs.getLong("student_id");
        long sy = rs.getLong("school_year_id");
        String rawJson = rs.getString("obligation_ids_json");
        List<Long> obIds = (rawJson == null || rawJson.isBlank()) ? List.of() : JSON.readValue(rawJson, LONG_LIST);
        String evidence = null;
        if (decryptEvidence) {
            String rawCt = rs.getString("evidence_ciphertext");
            if (rawCt != null && !rawCt.isBlank()) {
                evidence = decryptEnvelope(rawCt, aadContext(slug, studentId, sy, RECORD_KIND_REQUEST));
            }
        }
        Timestamp revTs = rs.getTimestamp("reviewed_at");
        Timestamp subTs = rs.getTimestamp("submitted_at");
        return new ConfidentialWaiverRequest(
                id,
                rs.getString("request_number"),
                studentId,
                rs.getString("sis_id"),
                rs.getString("display_name"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                sy,
                rs.getString("submission_channel"),
                obIds,
                evidence,
                rs.getString("kek_version"),
                rs.getString("status"),
                rs.getBigDecimal("approved_pct"),
                rs.getString("reviewed_by"),
                revTs != null ? revTs.toInstant() : null,
                rs.getString("guardian_response_note"),
                subTs != null ? subTs.toInstant() : Instant.now());
    }

    private WrappedDek currentDekForDistrict(String districtSlug) {
        return districtDeks.computeIfAbsent(districtSlug, s -> cipher.generateDek(s, CRYPTO_PURPOSE));
    }

    private static String encodeEnvelope(WrappedDek dek, byte[] ciphertext) {
        ObjectNode node = JSON.createObjectNode();
        node.put("v", ENVELOPE_SCHEMA_VERSION);
        node.put("dek", dek.encode());
        node.put("ct", Base64.getUrlEncoder().withoutPadding().encodeToString(ciphertext));
        return JSON.writeValueAsString(node);
    }

    private String decryptEnvelope(String envelopeJson, String expectedAad) {
        try {
            JsonNode node = JSON.readTree(envelopeJson);
            if (node == null || node.path("v").asInt(-1) != ENVELOPE_SCHEMA_VERSION) {
                throw new EnvelopeCryptoException("Unsupported confidential waiver envelope version");
            }
            WrappedDek dek = WrappedDek.decode(node.path("dek").asString(""));
            byte[] ct = Base64.getUrlDecoder().decode(node.path("ct").asString(""));
            byte[] plain = cipher.decrypt(dek, ct, expectedAad);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (EnvelopeCryptoException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new EnvelopeCryptoException("Failed to decrypt confidential waiver envelope", e);
        }
    }

    private static long currentSchoolYearId(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC")
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("No school year configured."));
    }

    private static long readInsertedId(PreparedStatement ps) throws SQLException {
        boolean hasResult = ps.execute();
        while (true) {
            if (hasResult) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs.next()) return rs.getLong(1);
                }
            } else if (ps.getUpdateCount() == -1) {
                throw new SQLException("INSERT did not return SCOPE_IDENTITY()");
            }
            hasResult = ps.getMoreResults();
        }
    }

    private static String normalizeSlug(String slug) {
        if (slug == null || slug.isBlank()) throw new IllegalArgumentException("District slug is required.");
        return slug.trim().toLowerCase(Locale.ROOT);
    }

    private static String normalizeKind(String kind) {
        if (kind == null || kind.isBlank()) throw new IllegalArgumentException("Record kind is required.");
        return kind.trim().toLowerCase(Locale.ROOT);
    }

    private static String requireAllowed(String value, Set<String> allowed, String label) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(label + " is required.");
        }
        String clean = value.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(clean)) {
            throw new IllegalArgumentException("Unsupported " + label.toLowerCase(Locale.ROOT) + ": " + value);
        }
        return clean;
    }
}
