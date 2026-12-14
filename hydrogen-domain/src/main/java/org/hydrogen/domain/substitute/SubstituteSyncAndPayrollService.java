package org.hydrogen.domain.substitute;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.dataworkspace.DataWorkspaceCsvExporter;
import org.hydrogen.domain.substitute.SubstituteAccessService.DeskAccess;
import org.hydrogen.domain.substitute.SubstituteModels.SubstituteActor;
import org.hydrogen.domain.substitute.SubstitutePhase2Models.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Substitute Console Phase 2 domain service:
 * <ul>
 *   <li>Vendor CSV absence import dry-run and idempotent commit ({@code Frontline/Aesop}, {@code Red Rover},
 *       {@code EDUStaff}, {@code Generic CSV}) with school-scoping and duplicate external-job protection;</li>
 *   <li>Signed inbound webhook endpoint management (AES-256-GCM encrypted secrets via {@link AuthSecrets}) and
 *       HMAC-SHA256 verified ingestion with ±300s replay protection;</li>
 *   <li>Payroll coverage reconciliation and formula-safe RFC-4180 CSV export (exact {@link BigDecimal} units &amp; hours);</li>
 *   <li>End-of-Day substitute period feedback recording, scoped viewing, and teacher/admin acknowledgement
 *       (never creates {@code dbo.discipline_incidents} rows).</li>
 * </ul>
 */
public class SubstituteSyncAndPayrollService {

    public static final long WEBHOOK_REPLAY_WINDOW_SECONDS = 300L;

    private static final BigDecimal UNIT_FULL_DAY = new BigDecimal("1.00");
    private static final BigDecimal UNIT_HALF_DAY = new BigDecimal("0.50");
    private static final BigDecimal UNIT_PER_PERIOD = new BigDecimal("0.20");
    private static final BigDecimal HOURS_FULL_DAY = new BigDecimal("7.50");
    private static final BigDecimal HOURS_HALF_DAY = new BigDecimal("3.75");
    private static final BigDecimal HOURS_PER_PERIOD = new BigDecimal("1.25");

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<Long>> LONG_LIST = new TypeReference<>() {};
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final DateTimeFormatter TS_LABEL = DateTimeFormatter.ofPattern("MMM d, h:mm a", Locale.US);
    private static final DateTimeFormatter DAY_LABEL = DateTimeFormatter.ofPattern("EEE, MMM d, yyyy", Locale.US);
    private static final DateTimeFormatter TIME_LABEL = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
    private static final DateTimeFormatter[] FLEX_DATES = new DateTimeFormatter[] {
        DateTimeFormatter.ISO_LOCAL_DATE,
        DateTimeFormatter.ofPattern("M/d/yyyy", Locale.US),
        DateTimeFormatter.ofPattern("MM/dd/yyyy", Locale.US),
        DateTimeFormatter.ofPattern("M-d-yyyy", Locale.US)
    };

    private final SubstituteAccessService access;
    private final Supplier<AuthSecrets> secretsSupplier;
    private final Clock clock;
    private final ZoneId districtZone;
    private final SecureRandom random = new SecureRandom();
    private final DataWorkspaceCsvExporter csvExporter = new DataWorkspaceCsvExporter();

    public SubstituteSyncAndPayrollService(
            SubstituteAccessService access,
            Supplier<AuthSecrets> secretsSupplier,
            Clock clock,
            ZoneId districtZone) {
        this.access = Objects.requireNonNull(access, "access");
        this.secretsSupplier = Objects.requireNonNull(secretsSupplier, "secretsSupplier");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    public LocalDate today() {
        return LocalDate.now(clock.withZone(districtZone));
    }

    public static String webhookSecretContext(String districtSlug, long endpointId) {
        return "substitute_inbound_webhooks|" + districtSlug + "|" + endpointId;
    }

    // ---- 1. Absence CSV Import (Dry-Run Preview & Idempotent Commit) ------------------------------------

    public AbsenceImportResult previewAbsenceCsv(
            DataSource ds,
            long actorUserId,
            long schoolId,
            String preset,
            String csvText,
            CsvColumnMapping customOverrides) {
        return runAbsenceCsvImport(ds, actorUserId, schoolId, preset, csvText, customOverrides, false);
    }

    public AbsenceImportResult commitAbsenceCsv(
            DataSource ds,
            long actorUserId,
            long schoolId,
            String preset,
            String csvText,
            CsvColumnMapping customOverrides) {
        return runAbsenceCsvImport(ds, actorUserId, schoolId, preset, csvText, customOverrides, true);
    }

    private AbsenceImportResult runAbsenceCsvImport(
            DataSource ds,
            long actorUserId,
            long schoolId,
            String preset,
            String csvText,
            CsvColumnMapping customOverrides,
            boolean commit) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccess(ds, actorUserId);
        if (!desk.can(SubstituteAccessService.PERM_IMPORT, schoolId)) {
            throw new SecurityException("Not authorized to import substitute coverage for school " + schoolId);
        }
        if (csvText == null || csvText.isBlank()) {
            throw new IllegalArgumentException("Upload or paste a CSV file with at least one header and data row.");
        }

        String normalizedPreset = normalizePreset(preset);
        String dbVendor = SubstitutePhase2Models.toDbVendor(normalizedPreset);
        CsvColumnMapping mapping = CsvColumnMapping.forPreset(normalizedPreset).mergeOverrides(customOverrides);
        List<Map<String, String>> parsedRows = parseCsvToRows(csvText);
        if (parsedRows.isEmpty()) {
            throw new IllegalArgumentException("CSV contains no data rows.");
        }

        List<NormalizedImportRecord> normalized = new ArrayList<>(parsedRows.size());
        for (int i = 0; i < parsedRows.size(); i++) {
            Map<String, String> r = parsedRows.get(i);
            normalized.add(mapCsvRow(i + 2, r, mapping));
        }

        if (!commit) {
            JdbcClient jdbc = JdbcClient.create(ds);
            ReconcileOutcome out = reconcileRecords(jdbc, null, schoolId, dbVendor, normalized, false);
            return new AbsenceImportResult(
                    false, null, normalizedPreset, dbVendor, schoolId,
                    normalized.size(), out.created(), out.updated(), out.unchanged(),
                    out.cancelled(), out.errors(), out.previewRows(), out.errorSummary());
        }

        return SubstituteDb.inTransaction(ds, actorUserId, jdbc -> {
            ReconcileOutcome out = reconcileRecords(jdbc, actorUserId, schoolId, dbVendor, normalized, true);
            long runId = recordImportRun(jdbc, schoolId, dbVendor, "csv_upload", null, actorUserId, out);
            return new AbsenceImportResult(
                    true, runId, normalizedPreset, dbVendor, schoolId,
                    normalized.size(), out.created(), out.updated(), out.unchanged(),
                    out.cancelled(), out.errors(), out.previewRows(), out.errorSummary());
        });
    }

    public List<ImportRunSummary> listRecentImportRuns(DataSource ds, long actorUserId, Long schoolId, int limit) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccess(ds, actorUserId);
        if (!desk.canAny(SubstituteAccessService.PERM_IMPORT) && !desk.canAny(SubstituteAccessService.PERM_DESK)) {
            throw new SecurityException("Not authorized to view substitute import runs.");
        }
        int capped = Math.max(1, Math.min(limit, 100));
        JdbcClient jdbc = JdbcClient.create(ds);
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (""").append(capped).append("""
                ) ir.id, ir.school_id, sc.name AS school_name, ir.vendor, ir.source_kind,
                       ir.status, ir.stats_json, ir.error_summary, ir.started_at
                FROM dbo.substitute_import_runs AS ir
                LEFT JOIN dbo.schools AS sc ON sc.id = ir.school_id
                WHERE 1 = 1
                """);
        if (schoolId != null && schoolId > 0) {
            if (!desk.can(SubstituteAccessService.PERM_IMPORT, schoolId)
                    && !desk.can(SubstituteAccessService.PERM_DESK, schoolId)) {
                throw new SecurityException("Not authorized for school " + schoolId);
            }
            sql.append(" AND (ir.school_id = ? OR ir.school_id IS NULL)");
            params.add(schoolId);
        } else if (!desk.districtWideDesk() && !Boolean.TRUE.equals(desk.districtWide().get(SubstituteAccessService.PERM_IMPORT))) {
            Set<Long> allowed = new LinkedHashSet<>(desk.deskSchoolIds());
            allowed.addAll(desk.schoolIds().getOrDefault(SubstituteAccessService.PERM_IMPORT, Set.of()));
            if (allowed.isEmpty()) {
                return List.of();
            }
            sql.append(" AND ir.school_id IN (");
            appendPlaceholders(sql, allowed.size());
            sql.append(")");
            params.addAll(allowed);
        }
        sql.append(" ORDER BY ir.started_at DESC, ir.id DESC");

        return jdbc.sql(sql.toString()).params(params)
                .query((rs, n) -> {
                    long sid = rs.getLong("school_id");
                    Long schoolVal = rs.wasNull() ? null : sid;
                    Map<String, Object> stats = parseJsonMap(rs.getString("stats_json"));
                    LocalDateTime started = rs.getObject("started_at", LocalDateTime.class);
                    Instant startedAt = started != null ? started.toInstant(ZoneOffset.UTC) : clock.instant();
                    return new ImportRunSummary(
                            rs.getLong("id"),
                            schoolVal,
                            rs.getString("school_name") != null ? rs.getString("school_name") : "All schools",
                            rs.getString("vendor"),
                            rs.getString("source_kind"),
                            rs.getString("status"),
                            intStat(stats, "created"),
                            intStat(stats, "updated"),
                            intStat(stats, "unchanged"),
                            intStat(stats, "cancelled"),
                            intStat(stats, "errors"),
                            rs.getString("error_summary"),
                            startedAt,
                            formatInstant(startedAt));
                })
                .list();
    }

    // ---- 2. Signed Inbound Webhooks (AES-256-GCM Secret Storage + HMAC-SHA256 Verification) -------------

    public List<WebhookEndpointSummary> listWebhookEndpoints(DataSource ds, long actorUserId, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccess(ds, actorUserId);
        if (!desk.canAny(SubstituteAccessService.PERM_IMPORT)) {
            throw new SecurityException("Not authorized to manage substitute webhooks.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT w.id, w.school_id, sc.name AS school_name, w.vendor, w.label,
                       w.active, w.last_received_at, w.created_at
                FROM dbo.substitute_inbound_webhooks AS w
                LEFT JOIN dbo.schools AS sc ON sc.id = w.school_id
                WHERE 1 = 1
                """);
        boolean districtWideImport = Boolean.TRUE.equals(desk.districtWide().get(SubstituteAccessService.PERM_IMPORT));
        if (schoolId != null && schoolId > 0) {
            if (!desk.can(SubstituteAccessService.PERM_IMPORT, schoolId)) {
                throw new SecurityException("Not authorized for school " + schoolId);
            }
            sql.append(" AND (w.school_id = ? OR w.school_id IS NULL)");
            params.add(schoolId);
        } else if (!districtWideImport) {
            Set<Long> allowed = desk.schoolIds().getOrDefault(SubstituteAccessService.PERM_IMPORT, Set.of());
            if (allowed.isEmpty()) {
                return List.of();
            }
            sql.append(" AND w.school_id IN (");
            appendPlaceholders(sql, allowed.size());
            sql.append(")");
            params.addAll(allowed);
        }
        sql.append(" ORDER BY w.active DESC, w.id DESC");

        return jdbc.sql(sql.toString()).params(params)
                .query((rs, n) -> {
                    long id = rs.getLong("id");
                    long sid = rs.getLong("school_id");
                    Long schoolVal = rs.wasNull() ? null : sid;
                    String vendor = rs.getString("vendor");
                    LocalDateTime lastRec = rs.getObject("last_received_at", LocalDateTime.class);
                    Instant lastAt = lastRec != null ? lastRec.toInstant(ZoneOffset.UTC) : null;
                    LocalDateTime created = rs.getObject("created_at", LocalDateTime.class);
                    Instant createdAt = created != null ? created.toInstant(ZoneOffset.UTC) : clock.instant();
                    return new WebhookEndpointSummary(
                            id,
                            schoolVal,
                            rs.getString("school_name") != null ? rs.getString("school_name") : "All schools",
                            vendor,
                            SubstitutePhase2Models.WEBHOOK_VENDORS.getOrDefault(vendor, vendor),
                            rs.getString("label"),
                            rs.getBoolean("active"),
                            lastAt,
                            lastAt != null ? formatInstant(lastAt) : "Never received",
                            createdAt,
                            "/webhooks/substitutes/imports/" + id);
                })
                .list();
    }

    public CreatedWebhookEndpoint createWebhookEndpoint(
            DataSource ds, String districtSlug, long actorUserId, Long schoolId, String vendor, String label) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(districtSlug, "districtSlug");
        DeskAccess desk = access.deskAccess(ds, actorUserId);
        if (schoolId == null) {
            if (!Boolean.TRUE.equals(desk.districtWide().get(SubstituteAccessService.PERM_IMPORT))) {
                throw new SecurityException("District-wide webhooks require district-wide substitutes.import permission.");
            }
        } else if (!desk.can(SubstituteAccessService.PERM_IMPORT, schoolId)) {
            throw new SecurityException("Not authorized to create webhook endpoint for school " + schoolId);
        }
        String cleanLabel = SubstituteDb.clean(label);
        if (cleanLabel == null || cleanLabel.length() > 120) {
            throw new IllegalArgumentException("Provide a webhook label between 1 and 120 characters.");
        }
        String dbVendor = SubstitutePhase2Models.toWebhookVendor(vendor);
        String plaintextSecret = generateSecretHex();
        AuthSecrets secrets = secretsSupplier.get();

        long id = SubstituteDb.inTransaction(ds, actorUserId, jdbc -> {
            byte[] placeholder = new byte[] {0};
            Long insertedId = jdbc.sql("""
                            INSERT INTO dbo.substitute_inbound_webhooks (
                                school_id, vendor, label, secret_ciphertext, active, created_by_user_id
                            ) VALUES (?, ?, ?, ?, 1, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                    .params(SubstituteDb.bigint(schoolId), dbVendor, cleanLabel, placeholder, actorUserId)
                    .query(Long.class)
                    .single();
            byte[] ciphertext = secrets.encrypt(
                    plaintextSecret.getBytes(StandardCharsets.UTF_8),
                    webhookSecretContext(districtSlug, insertedId));
            jdbc.sql("UPDATE dbo.substitute_inbound_webhooks SET secret_ciphertext = ? WHERE id = ?")
                    .params(ciphertext, insertedId)
                    .update();
            return insertedId;
        });

        return new CreatedWebhookEndpoint(
                id, schoolId, dbVendor, cleanLabel, plaintextSecret, "/webhooks/substitutes/imports/" + id);
    }

    public CreatedWebhookEndpoint rotateWebhookSecret(
            DataSource ds, String districtSlug, long actorUserId, long endpointId) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(districtSlug, "districtSlug");
        DeskAccess desk = access.deskAccess(ds, actorUserId);
        WebhookRow row = loadWebhookRow(JdbcClient.create(ds), endpointId)
                .orElseThrow(() -> new IllegalArgumentException("Webhook endpoint not found: " + endpointId));
        authorizeWebhookManage(desk, row.schoolId());

        String newSecret = generateSecretHex();
        AuthSecrets secrets = secretsSupplier.get();
        byte[] ciphertext = secrets.encrypt(
                newSecret.getBytes(StandardCharsets.UTF_8),
                webhookSecretContext(districtSlug, endpointId));

        SubstituteDb.inTransaction(ds, actorUserId, jdbc -> {
            jdbc.sql("""
                    UPDATE dbo.substitute_inbound_webhooks
                    SET secret_ciphertext = ?, updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """).params(ciphertext, endpointId).update();
            return null;
        });

        return new CreatedWebhookEndpoint(
                row.id(), row.schoolId(), row.vendor(), row.label(), newSecret, "/webhooks/substitutes/imports/" + row.id());
    }

    public void setWebhookActive(DataSource ds, long actorUserId, long endpointId, boolean active) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccess(ds, actorUserId);
        WebhookRow row = loadWebhookRow(JdbcClient.create(ds), endpointId)
                .orElseThrow(() -> new IllegalArgumentException("Webhook endpoint not found: " + endpointId));
        authorizeWebhookManage(desk, row.schoolId());
        SubstituteDb.inTransaction(ds, actorUserId, jdbc -> {
            jdbc.sql("""
                    UPDATE dbo.substitute_inbound_webhooks
                    SET active = ?, updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """).params(active, endpointId).update();
            return null;
        });
    }

    /**
     * Verifies HMAC-SHA256 signature and timestamp freshness on an inbound vendor absence webhook,
     * reconciles the payload into {@code dbo.substitute_assignments}, and logs {@code dbo.substitute_import_runs}.
     */
    public WebhookIngestResult ingestSignedWebhook(
            DataSource ds,
            String districtSlug,
            long endpointId,
            String timestampHeader,
            String signatureHeader,
            byte[] rawBody,
            String contentType) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(districtSlug, "districtSlug");
        if (!access.moduleEnabled(ds)) {
            throw new SecurityException("Substitutes module is disabled.");
        }
        if (rawBody == null || rawBody.length == 0) {
            throw new IllegalArgumentException("Webhook payload body is empty.");
        }

        JdbcClient readJdbc = JdbcClient.create(ds);
        WebhookRow endpoint = loadWebhookRow(readJdbc, endpointId)
                .orElseThrow(() -> new SecurityException("Unknown webhook endpoint."));
        if (!endpoint.active()) {
            throw new SecurityException("Webhook endpoint is disabled.");
        }

        // 1. Replay-window timestamp validation (±300 seconds).
        if (timestampHeader == null || timestampHeader.isBlank()) {
            throw new SecurityException("Missing X-Hydrogen-Timestamp header.");
        }
        long tsEpoch;
        try {
            tsEpoch = Long.parseLong(timestampHeader.trim());
        } catch (NumberFormatException e) {
            throw new SecurityException("Invalid X-Hydrogen-Timestamp header.");
        }
        long skew = Math.abs(clock.instant().getEpochSecond() - tsEpoch);
        if (skew > WEBHOOK_REPLAY_WINDOW_SECONDS) {
            throw new SecurityException("Webhook timestamp outside replay window.");
        }

        // 2. Decrypt endpoint secret under district + endpoint AAD and verify constant-time HMAC-SHA256.
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw new SecurityException("Missing X-Hydrogen-Signature header.");
        }
        byte[] secretBytes;
        try {
            secretBytes = secretsSupplier.get().decrypt(
                    endpoint.secretCiphertext(), webhookSecretContext(districtSlug, endpointId));
        } catch (IllegalArgumentException e) {
            throw new SecurityException("Webhook secret decryption failed.", e);
        }

        String providedHex = signatureHeader.trim();
        if (providedHex.toLowerCase(Locale.ROOT).startsWith("sha256=")) {
            providedHex = providedHex.substring(7).trim();
        }
        byte[] providedSig;
        try {
            providedSig = HexFormat.of().parseHex(providedHex);
        } catch (IllegalArgumentException e) {
            throw new SecurityException("Malformed X-Hydrogen-Signature hex.");
        }
        byte[] expectedSig = computeWebhookHmac(secretBytes, timestampHeader.trim(), rawBody);
        if (!MessageDigest.isEqual(expectedSig, providedSig)) {
            throw new SecurityException("Invalid webhook HMAC-SHA256 signature.");
        }

        // 3. Parse JSON or CSV payload and reconcile inside a single transaction.
        String bodyText = new String(rawBody, StandardCharsets.UTF_8);
        ParsedWebhookPayload payload = parseWebhookPayload(bodyText, contentType, endpoint.vendor(), endpoint.schoolId());
        if (payload.schoolId() == null || payload.schoolId() <= 0) {
            throw new IllegalArgumentException("Webhook payload must specify a valid schoolId.");
        }
        if (endpoint.schoolId() != null && !endpoint.schoolId().equals(payload.schoolId())) {
            throw new SecurityException("Webhook endpoint is scoped to school " + endpoint.schoolId()
                    + " and cannot write to school " + payload.schoolId());
        }

        LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        return SubstituteDb.inTransaction(ds, null, jdbc -> {
            ReconcileOutcome out = reconcileRecords(
                    jdbc, null, payload.schoolId(), endpoint.vendor(), payload.records(), true);
            jdbc.sql("UPDATE dbo.substitute_inbound_webhooks SET last_received_at = ?, updated_at = ? WHERE id = ?")
                    .params(Timestamp.valueOf(nowUtc), Timestamp.valueOf(nowUtc), endpointId)
                    .update();
            long runId = recordImportRun(jdbc, payload.schoolId(), endpoint.vendor(), "webhook", endpointId, null, out);
            String status = out.runStatus();
            String msg = "Processed " + payload.records().size() + " event(s): "
                    + out.created() + " created, " + out.updated() + " updated, "
                    + out.unchanged() + " unchanged, " + out.cancelled() + " cancelled, "
                    + out.errors() + " error(s).";
            return new WebhookIngestResult(
                    runId, endpointId, status, out.created(), out.updated(),
                    out.unchanged(), out.cancelled(), out.errors(), msg);
        });
    }

    /** Computes the expected {@code sha256=<hex>} header value for signing inbound substitute webhooks. */
    public static String signWebhookPayload(String plaintextSecret, long epochSeconds, byte[] rawBody) {
        byte[] mac = computeWebhookHmac(
                plaintextSecret.getBytes(StandardCharsets.UTF_8), Long.toString(epochSeconds), rawBody);
        return "sha256=" + HexFormat.of().formatHex(mac);
    }

    private static byte[] computeWebhookHmac(byte[] secretBytes, String timestampHeader, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secretBytes, "HmacSHA256"));
            mac.update(timestampHeader.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) '.');
            mac.update(rawBody);
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 failed", e);
        }
    }

    // ---- 3. Payroll Coverage Reconciliation & Formula-Safe CSV Export ----------------------------------

    public PayrollSummary loadPayrollSummary(
            DataSource ds,
            long actorUserId,
            LocalDate fromDate,
            LocalDate toDate,
            Long schoolId,
            String vendorFilter) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccess(ds, actorUserId);
        if (!desk.canAny(SubstituteAccessService.PERM_DESK)) {
            throw new SecurityException("Not authorized to view substitute payroll reconciliation.");
        }

        LocalDate today = today();
        LocalDate start = fromDate != null ? fromDate : today.minusDays(13);
        LocalDate end = toDate != null ? toDate : today;
        if (end.isBefore(start)) {
            throw new IllegalArgumentException("Pay period end date must be on or after start date.");
        }

        List<Object> params = new ArrayList<>();
        params.add(Date.valueOf(end));
        params.add(Date.valueOf(start));
        StringBuilder sql = new StringBuilder("""
                SELECT sa.id, sa.school_id, sc.name AS school_name, sa.starts_on, sa.ends_on,
                       sa.coverage_tier, sa.coverage_span, sa.external_vendor, sa.external_job_id,
                       absent_u.display_name AS absent_teacher_name,
                       COALESCE(sub_u.display_name COLLATE DATABASE_DEFAULT,
                                NULLIF(LTRIM(RTRIM(COALESCE(sa.substitute_first_name COLLATE DATABASE_DEFAULT, N'') + N' ' + COALESCE(sa.substitute_last_name COLLATE DATABASE_DEFAULT, N''))), N''),
                                N'Unfilled') AS sub_name,
                       COALESCE(sub_u.email COLLATE DATABASE_DEFAULT, sa.substitute_email COLLATE DATABASE_DEFAULT, N'') AS sub_email,
                       (SELECT COUNT(*) FROM dbo.substitute_assignment_sections sas WHERE sas.assignment_id = sa.id) AS section_count,
                       ve.checked_in_at, ve.checked_out_at,
                       (SELECT COUNT(*) FROM dbo.attendance_submissions sub
                        WHERE sub.substitute_assignment_id = sa.id) AS sheets_submitted
                FROM dbo.substitute_assignments AS sa
                JOIN dbo.schools AS sc ON sc.id = sa.school_id
                JOIN dbo.users AS absent_u ON absent_u.id = sa.absent_teacher_user_id
                LEFT JOIN dbo.users AS sub_u ON sub_u.id = sa.substitute_user_id
                LEFT JOIN dbo.visitor_entries AS ve ON ve.id = sa.visitor_entry_id
                WHERE sa.status <> N'cancelled'
                  AND sa.starts_on <= ?
                  AND sa.ends_on >= ?
                """);

        if (schoolId != null && schoolId > 0) {
            if (!desk.can(SubstituteAccessService.PERM_DESK, schoolId)) {
                throw new SecurityException("Not authorized to view payroll for school " + schoolId);
            }
            sql.append(" AND sa.school_id = ?");
            params.add(schoolId);
        } else if (!desk.districtWideDesk()) {
            Set<Long> allowed = desk.deskSchoolIds();
            if (allowed.isEmpty()) {
                return new PayrollSummary(start, end, schoolId, vendorFilter, 0,
                        BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP),
                        BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP), 0, List.of());
            }
            sql.append(" AND sa.school_id IN (");
            appendPlaceholders(sql, allowed.size());
            sql.append(")");
            params.addAll(allowed);
        }

        String normalizedVendor = SubstituteDb.clean(vendorFilter);
        if (normalizedVendor != null) {
            sql.append(" AND sa.external_vendor = ?");
            params.add(SubstitutePhase2Models.toDbVendor(normalizedVendor));
        }

        sql.append(" ORDER BY sa.starts_on DESC, sc.name ASC, sa.id DESC");

        List<PayrollRow> rows = JdbcClient.create(ds).sql(sql.toString()).params(params)
                .query((rs, n) -> {
                    LocalDate sDate = rs.getDate("starts_on").toLocalDate();
                    LocalDate eDate = rs.getDate("ends_on").toLocalDate();
                    // Clip assignment span to requested pay period and count weekdays (Mon-Fri), minimum 1.
                    LocalDate effStart = sDate.isBefore(start) ? start : sDate;
                    LocalDate effEnd = eDate.isAfter(end) ? end : eDate;
                    int coveredDays = countCoveredWeekdays(effStart, effEnd);

                    String tier = rs.getString("coverage_tier");
                    String span = rs.getString("coverage_span");
                    int sectionCount = Math.max(1, rs.getInt("section_count"));
                    BigDecimal units = calculateUnits(tier, span, sectionCount, coveredDays);
                    BigDecimal hours = calculateHours(tier, span, sectionCount, coveredDays);

                    LocalDateTime checkInDt = rs.getObject("checked_in_at", LocalDateTime.class);
                    LocalDateTime checkOutDt = rs.getObject("checked_out_at", LocalDateTime.class);
                    String checkInLbl = checkInDt != null ? formatTime(checkInDt.toInstant(ZoneOffset.UTC)) : "—";
                    String checkOutLbl = checkOutDt != null ? formatTime(checkOutDt.toInstant(ZoneOffset.UTC)) : "—";
                    int sheets = rs.getInt("sheets_submitted");

                    String recStatus;
                    String recLabel;
                    if (SubstituteModels.TIER_UNFILLED.equals(tier)) {
                        recStatus = "unfilled";
                        recLabel = "Unfilled";
                    } else if (SubstituteModels.TIER_DAY_PASS.equals(tier) && checkInDt == null && sheets == 0) {
                        recStatus = "missing_checkin";
                        recLabel = "Missing desk check-in";
                    } else if (sheets == 0) {
                        recStatus = "missing_attendance";
                        recLabel = "No roll-call recorded";
                    } else {
                        recStatus = "verified";
                        recLabel = "Verified";
                    }

                    return new PayrollRow(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            sDate,
                            eDate,
                            coveredDays,
                            tier,
                            SubstituteModels.TIERS.getOrDefault(tier, tier),
                            span,
                            SubstituteModels.SPANS.getOrDefault(span, span),
                            rs.getString("external_vendor"),
                            rs.getString("external_job_id"),
                            rs.getString("absent_teacher_name"),
                            rs.getString("sub_name"),
                            rs.getString("sub_email"),
                            sectionCount,
                            units,
                            hours,
                            checkInLbl,
                            checkOutLbl,
                            sheets,
                            recStatus,
                            recLabel);
                })
                .list();

        BigDecimal totalUnits = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        BigDecimal totalHours = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        int exceptions = 0;
        for (PayrollRow row : rows) {
            totalUnits = totalUnits.add(row.coverageUnits());
            totalHours = totalHours.add(row.estimatedHours());
            if (!"verified".equals(row.reconciliationStatus())) {
                exceptions++;
            }
        }

        return new PayrollSummary(
                start, end, schoolId, normalizedVendor,
                rows.size(), totalUnits, totalHours, exceptions, rows);
    }

    /**
     * Generates an OWASP formula-safe RFC-4180 CSV export of substitute payroll coverage units &amp; hours.
     * Neutralizes all spreadsheet formula triggers ({@code =}, {@code +}, {@code -}, {@code @}, {@code \t}, {@code \r})
     * and strips control characters before UTF-8 CRLF serialization.
     */
    public PayrollExportResult exportPayrollCsv(
            DataSource ds,
            long actorUserId,
            LocalDate fromDate,
            LocalDate toDate,
            Long schoolId,
            String vendorFilter) {
        PayrollSummary summary = loadPayrollSummary(ds, actorUserId, fromDate, toDate, schoolId, vendorFilter);
        List<String> columns = List.of(
                "AssignmentID", "School", "StartDate", "EndDate", "CoveredDays",
                "CoverageTier", "CoverageSpan", "Vendor", "ExternalJobID",
                "AbsentTeacher", "SubstituteName", "SubstituteEmail",
                "SectionsCovered", "CoverageUnits", "EstimatedHours",
                "CheckInTime", "CheckOutTime", "AttendanceSheets", "ReconciliationStatus");

        List<Map<String, Object>> csvRows = new ArrayList<>(summary.rows().size());
        for (PayrollRow r : summary.rows()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("AssignmentID", r.assignmentId());
            m.put("School", stripControlChars(r.schoolName()));
            m.put("StartDate", r.startsOn().toString());
            m.put("EndDate", r.endsOn().toString());
            m.put("CoveredDays", r.coveredDays());
            m.put("CoverageTier", r.coverageTier());
            m.put("CoverageSpan", r.coverageSpan());
            m.put("Vendor", stripControlChars(r.externalVendor() == null ? "" : r.externalVendor()));
            m.put("ExternalJobID", stripControlChars(r.externalJobId() == null ? "" : r.externalJobId()));
            m.put("AbsentTeacher", stripControlChars(r.absentTeacherName()));
            m.put("SubstituteName", stripControlChars(r.substituteName()));
            m.put("SubstituteEmail", stripControlChars(r.substituteEmail() == null ? "" : r.substituteEmail()));
            m.put("SectionsCovered", r.sectionCount());
            m.put("CoverageUnits", r.coverageUnits().toPlainString());
            m.put("EstimatedHours", r.estimatedHours().toPlainString());
            m.put("CheckInTime", stripControlChars(r.visitorCheckInLabel()));
            m.put("CheckOutTime", stripControlChars(r.visitorCheckOutLabel()));
            m.put("AttendanceSheets", r.attendanceSheetsSubmitted());
            m.put("ReconciliationStatus", r.reconciliationStatus());
            csvRows.add(m);
        }

        String csv = csvExporter.export(columns, csvRows);
        String fileName = "substitute-payroll-" + summary.fromDate() + "-to-" + summary.toDate() + ".csv";
        return new PayrollExportResult(fileName, csv.getBytes(StandardCharsets.UTF_8), summary.rows().size());
    }

    // ---- 4. End-of-Day Substitute Feedback (dbo.substitute_period_notes) --------------------------------

    /**
     * Records or updates an End-of-Day substitute period note. Strictly writes ONLY to
     * {@code dbo.substitute_period_notes} (NEVER creates {@code dbo.discipline_incidents} rows!).
     */
    public long recordPeriodNote(DataSource ds, SubstituteActor actor, PeriodNoteInput input) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(input, "input");
        if (!access.moduleEnabled(ds)) {
            throw new SecurityException("Substitutes module is disabled.");
        }
        String rating = input.overallRating() == null ? "" : input.overallRating().trim().toLowerCase(Locale.ROOT);
        if (!SubstitutePhase2Models.VALID_RATINGS.contains(rating)) {
            throw new IllegalArgumentException("Choose how the period went (smooth, minor_issues, or needed_support).");
        }
        LocalDate noteDate = input.noteDate() != null ? input.noteDate() : today();
        String workCompleted = truncate(SubstituteDb.clean(input.workCompleted()), 2000);
        String shoutOuts = truncate(SubstituteDb.clean(input.shoutOuts()), 1000);
        String headsUp = input.flagForAdmin() ? truncate(SubstituteDb.clean(input.adminHeadsUpNote()), 1000) : null;
        if (input.flagForAdmin() && headsUp == null) {
            throw new IllegalArgumentException("Add a brief heads-up note when flagging for school administration.");
        }

        JdbcClient readJdbc = JdbcClient.create(ds);
        record AssignMeta(long schoolId, Long subUserId, String status) {}
        AssignMeta meta = readJdbc.sql("""
                        SELECT sa.school_id, sa.substitute_user_id, sa.status
                        FROM dbo.substitute_assignments AS sa
                        JOIN dbo.substitute_assignment_sections AS sas
                            ON sas.assignment_id = sa.id AND sas.section_id = ?
                        WHERE sa.id = ?
                        """)
                .params(input.sectionId(), input.assignmentId())
                .query((rs, n) -> {
                    long su = rs.getLong("substitute_user_id");
                    return new AssignMeta(rs.getLong("school_id"), rs.wasNull() ? null : su, rs.getString("status"));
                })
                .optional()
                .orElseThrow(() -> new SecurityException("Section is not covered by this substitute assignment."));

        if ("cancelled".equalsIgnoreCase(meta.status())) {
            throw new SecurityException("Cannot submit feedback on a cancelled coverage assignment.");
        }
        if (actor.isPass()) {
            if (!Objects.equals(actor.passAssignmentId(), input.assignmentId())) {
                throw new SecurityException("Day Pass is not scoped to assignment " + input.assignmentId());
            }
        } else if (actor.userId() == null || !Objects.equals(actor.userId(), meta.subUserId())) {
            throw new SecurityException("Actor is not the assigned substitute for assignment " + input.assignmentId());
        }

        // Validate that any flagged student IDs are actually enrolled in this section.
        List<Long> validFlagged = new ArrayList<>();
        if (!input.flaggedStudentIds().isEmpty()) {
            Set<Long> roster = new LinkedHashSet<>(readJdbc.sql("""
                            SELECT student_id FROM dbo.student_schedules
                            WHERE section_id = ? AND status = N'active'
                            """).param(input.sectionId()).query(Long.class).list());
            for (Long sid : input.flaggedStudentIds()) {
                if (sid != null && roster.contains(sid) && !validFlagged.contains(sid)) {
                    validFlagged.add(sid);
                }
            }
        }
        String flaggedJson = toJson(validFlagged);
        String submitterName = truncate(
                actor.displayName() != null && !actor.displayName().isBlank() ? actor.displayName() : "Substitute",
                200);

        return SubstituteDb.inTransaction(ds, actor.userId(), jdbc -> {
            Optional<Long> existing = jdbc.sql("""
                            SELECT id FROM dbo.substitute_period_notes
                            WHERE assignment_id = ? AND section_id = ? AND note_date = ?
                            """)
                    .params(input.assignmentId(), input.sectionId(), Date.valueOf(noteDate))
                    .query(Long.class)
                    .optional();

            if (existing.isPresent()) {
                jdbc.sql("""
                        UPDATE dbo.substitute_period_notes
                        SET overall_rating = ?, work_completed = ?, shout_outs = ?,
                            flag_for_admin = ?, admin_heads_up_note = ?, flagged_student_ids_json = ?,
                            submitted_by_display_name = ?, updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(rating, SubstituteDb.text(workCompleted), SubstituteDb.text(shoutOuts),
                                input.flagForAdmin(), SubstituteDb.text(headsUp), flaggedJson,
                                submitterName, existing.get())
                        .update();
                return existing.get();
            }

            return jdbc.sql("""
                    INSERT INTO dbo.substitute_period_notes (
                        assignment_id, section_id, school_id, note_date,
                        submitted_by_user_id, submitted_by_pass_id, submitted_by_display_name,
                        overall_rating, work_completed, shout_outs,
                        flag_for_admin, admin_heads_up_note, flagged_student_ids_json
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)
                    .params(input.assignmentId(), input.sectionId(), meta.schoolId(), Date.valueOf(noteDate),
                            SubstituteDb.bigint(actor.userId()), SubstituteDb.bigint(actor.passId()), submitterName,
                            rating, SubstituteDb.text(workCompleted), SubstituteDb.text(shoutOuts),
                            input.flagForAdmin(), SubstituteDb.text(headsUp), flaggedJson)
                    .query(Long.class)
                    .single();
        });
    }

    public FeedbackDashboardView loadFeedbackDashboard(
            DataSource ds,
            long actorUserId,
            Long schoolId,
            LocalDate fromDate,
            LocalDate toDate,
            boolean flaggedOnly,
            boolean unreadOnly) {
        Objects.requireNonNull(ds, "ds");
        if (!access.moduleEnabled(ds)) {
            throw new SecurityException("Substitutes module is disabled.");
        }
        if (access.isSubstituteOnlyAccount(ds, actorUserId)) {
            throw new SecurityException("Substitute accounts cannot open the school feedback dashboard.");
        }

        DeskAccess desk = access.deskAccess(ds, actorUserId);
        boolean isAdminView = desk.canAny(SubstituteAccessService.PERM_DESK);
        LocalDate end = toDate != null ? toDate : today();
        LocalDate start = fromDate != null ? fromDate : end.minusDays(14);

        List<Object> params = new ArrayList<>();
        params.add(Date.valueOf(start));
        params.add(Date.valueOf(end));
        StringBuilder sql = new StringBuilder("""
                SELECT n.id, n.assignment_id, n.section_id, n.school_id, sc.name AS school_name,
                       n.note_date,
                       (c.title COLLATE DATABASE_DEFAULT) + N' ' + (s.section_number COLLATE DATABASE_DEFAULT)
                           + COALESCE(N' · ' + (bp.name COLLATE DATABASE_DEFAULT), N'') AS section_label,
                       sa.absent_teacher_user_id,
                       absent_u.display_name AS absent_teacher_name,
                       n.submitted_by_display_name, n.overall_rating,
                       n.work_completed, n.shout_outs,
                       n.flag_for_admin, n.admin_heads_up_note, n.flagged_student_ids_json,
                       n.teacher_reviewed_at, tr_u.display_name AS teacher_reviewer_name,
                       n.admin_reviewed_at, ar_u.display_name AS admin_reviewer_name
                FROM dbo.substitute_period_notes AS n
                JOIN dbo.substitute_assignments AS sa ON sa.id = n.assignment_id
                JOIN dbo.schools AS sc ON sc.id = n.school_id
                JOIN dbo.sections AS s ON s.id = n.section_id
                JOIN dbo.courses AS c ON c.id = s.course_id
                LEFT JOIN dbo.bell_periods AS bp ON bp.id = s.bell_period_id
                JOIN dbo.users AS absent_u ON absent_u.id = sa.absent_teacher_user_id
                LEFT JOIN dbo.users AS tr_u ON tr_u.id = n.teacher_reviewed_by_user_id
                LEFT JOIN dbo.users AS ar_u ON ar_u.id = n.admin_reviewed_by_user_id
                WHERE n.note_date >= ? AND n.note_date <= ?
                """);

        if (isAdminView) {
            if (schoolId != null && schoolId > 0) {
                if (!desk.can(SubstituteAccessService.PERM_DESK, schoolId)) {
                    throw new SecurityException("Not authorized to view substitute feedback for school " + schoolId);
                }
                sql.append(" AND n.school_id = ?");
                params.add(schoolId);
            } else if (!desk.districtWideDesk()) {
                Set<Long> allowed = desk.deskSchoolIds();
                if (allowed.isEmpty()) {
                    return new FeedbackDashboardView(0, 0, 0, 0, List.of(), false, true);
                }
                sql.append(" AND n.school_id IN (");
                appendPlaceholders(sql, allowed.size());
                sql.append(")");
                params.addAll(allowed);
            }
        } else {
            // Returning teacher view: strictly only notes for their own covered absences!
            sql.append(" AND sa.absent_teacher_user_id = ?");
            params.add(actorUserId);
        }

        sql.append(" ORDER BY n.note_date DESC, n.flag_for_admin DESC, n.id DESC");

        JdbcClient jdbc = JdbcClient.create(ds);
        record RawNote(
                long id, long assignmentId, long sectionId, long schoolId, String schoolName,
                LocalDate noteDate, String sectionLabel, long absentTeacherId, String absentTeacherName,
                String submittedByName, String rating, String workCompleted, String shoutOuts,
                boolean flagForAdmin, String headsUp, List<Long> flaggedIds,
                Instant teacherReviewedAt, String teacherReviewerName,
                Instant adminReviewedAt, String adminReviewerName) {}

        List<RawNote> rawNotes = jdbc.sql(sql.toString()).params(params)
                .query((rs, n) -> {
                    LocalDateTime trAt = rs.getObject("teacher_reviewed_at", LocalDateTime.class);
                    LocalDateTime arAt = rs.getObject("admin_reviewed_at", LocalDateTime.class);
                    return new RawNote(
                            rs.getLong("id"), rs.getLong("assignment_id"), rs.getLong("section_id"),
                            rs.getLong("school_id"), rs.getString("school_name"),
                            rs.getDate("note_date").toLocalDate(), rs.getString("section_label"),
                            rs.getLong("absent_teacher_user_id"), rs.getString("absent_teacher_name"),
                            rs.getString("submitted_by_display_name"), rs.getString("overall_rating"),
                            rs.getString("work_completed"), rs.getString("shout_outs"),
                            rs.getBoolean("flag_for_admin"), rs.getString("admin_heads_up_note"),
                            parseLongList(rs.getString("flagged_student_ids_json")),
                            trAt != null ? trAt.toInstant(ZoneOffset.UTC) : null, rs.getString("teacher_reviewer_name"),
                            arAt != null ? arAt.toInstant(ZoneOffset.UTC) : null, rs.getString("admin_reviewer_name"));
                })
                .list();

        Set<Long> allFlaggedIds = new LinkedHashSet<>();
        for (RawNote rn : rawNotes) {
            allFlaggedIds.addAll(rn.flaggedIds());
        }
        Map<Long, String> studentNames = loadStudentNames(jdbc, allFlaggedIds);

        int total = 0;
        int unread = 0;
        int flagged = 0;
        int smooth = 0;
        List<PeriodNoteSummary> summaries = new ArrayList<>();
        for (RawNote rn : rawNotes) {
            total++;
            if (rn.flagForAdmin()) {
                flagged++;
            }
            if (SubstitutePhase2Models.RATING_SMOOTH.equals(rn.rating())) {
                smooth++;
            }
            boolean isUnread = isAdminView
                    ? (rn.flagForAdmin() && rn.adminReviewedAt() == null)
                            || (rn.absentTeacherId() == actorUserId && rn.teacherReviewedAt() == null)
                    : rn.teacherReviewedAt() == null;
            if (isUnread) {
                unread++;
            }
            if (flaggedOnly && !rn.flagForAdmin()) {
                continue;
            }
            if (unreadOnly && !isUnread) {
                continue;
            }
            List<String> names = rn.flaggedIds().stream()
                    .map(id -> studentNames.getOrDefault(id, "Student #" + id))
                    .toList();
            summaries.add(new PeriodNoteSummary(
                    rn.id(), rn.assignmentId(), rn.sectionId(), rn.schoolId(), rn.schoolName(),
                    rn.noteDate(), DAY_LABEL.format(rn.noteDate()), rn.sectionLabel(),
                    rn.absentTeacherName(), rn.submittedByName(),
                    rn.rating(), SubstitutePhase2Models.ratingLabel(rn.rating()),
                    rn.workCompleted(), rn.shoutOuts(),
                    rn.flagForAdmin(), rn.headsUp(), names,
                    rn.teacherReviewedAt(), rn.teacherReviewerName(),
                    rn.adminReviewedAt(), rn.adminReviewerName(),
                    isUnread));
        }

        return new FeedbackDashboardView(
                total, unread, flagged, smooth, summaries,
                desk.districtWideDesk(), isAdminView);
    }

    public void acknowledgeNote(DataSource ds, long actorUserId, long noteId) {
        Objects.requireNonNull(ds, "ds");
        if (!access.moduleEnabled(ds)) {
            throw new SecurityException("Substitutes module is disabled.");
        }
        JdbcClient readJdbc = JdbcClient.create(ds);
        record NoteAuth(long schoolId, long absentTeacherId) {}
        NoteAuth note = readJdbc.sql("""
                        SELECT n.school_id, sa.absent_teacher_user_id
                        FROM dbo.substitute_period_notes AS n
                        JOIN dbo.substitute_assignments AS sa ON sa.id = n.assignment_id
                        WHERE n.id = ?
                        """)
                .param(noteId)
                .query((rs, n) -> new NoteAuth(rs.getLong("school_id"), rs.getLong("absent_teacher_user_id")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Substitute note not found: " + noteId));

        DeskAccess desk = access.deskAccess(ds, actorUserId);
        boolean isTeacher = note.absentTeacherId() == actorUserId;
        boolean isAdmin = desk.can(SubstituteAccessService.PERM_DESK, note.schoolId());
        if (!isTeacher && !isAdmin) {
            throw new SecurityException("Not authorized to acknowledge substitute note " + noteId);
        }

        LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        SubstituteDb.inTransaction(ds, actorUserId, jdbc -> {
            if (isTeacher && isAdmin) {
                jdbc.sql("""
                        UPDATE dbo.substitute_period_notes
                        SET teacher_reviewed_at = COALESCE(teacher_reviewed_at, ?),
                            teacher_reviewed_by_user_id = COALESCE(teacher_reviewed_by_user_id, ?),
                            admin_reviewed_at = COALESCE(admin_reviewed_at, ?),
                            admin_reviewed_by_user_id = COALESCE(admin_reviewed_by_user_id, ?),
                            updated_at = ?
                        WHERE id = ?
                        """)
                        .params(Timestamp.valueOf(nowUtc), actorUserId,
                                Timestamp.valueOf(nowUtc), actorUserId,
                                Timestamp.valueOf(nowUtc), noteId)
                        .update();
            } else if (isTeacher) {
                jdbc.sql("""
                        UPDATE dbo.substitute_period_notes
                        SET teacher_reviewed_at = COALESCE(teacher_reviewed_at, ?),
                            teacher_reviewed_by_user_id = COALESCE(teacher_reviewed_by_user_id, ?),
                            updated_at = ?
                        WHERE id = ?
                        """)
                        .params(Timestamp.valueOf(nowUtc), actorUserId, Timestamp.valueOf(nowUtc), noteId)
                        .update();
            } else {
                jdbc.sql("""
                        UPDATE dbo.substitute_period_notes
                        SET admin_reviewed_at = COALESCE(admin_reviewed_at, ?),
                            admin_reviewed_by_user_id = COALESCE(admin_reviewed_by_user_id, ?),
                            updated_at = ?
                        WHERE id = ?
                        """)
                        .params(Timestamp.valueOf(nowUtc), actorUserId, Timestamp.valueOf(nowUtc), noteId)
                        .update();
            }
            return null;
        });
    }

    // ---- Internal Reconciliation Engine (Shared by CSV Import & Signed Webhooks) ------------------------

    private record NormalizedImportRecord(
            int rowNumber,
            String externalJobId,
            String teacherEmail,
            String teacherStaffId,
            LocalDate startsOn,
            LocalDate endsOn,
            String coverageSpan,
            String subFirstName,
            String subLastName,
            String subEmail,
            boolean cancelled,
            String parseError) {}

    private record ReconcileOutcome(
            int created,
            int updated,
            int unchanged,
            int cancelled,
            int errors,
            List<ImportPreviewRow> previewRows,
            String errorSummary) {

        String runStatus() {
            if (errors == 0) return "succeeded";
            if (created > 0 || updated > 0 || unchanged > 0 || cancelled > 0) return "partial";
            return "failed";
        }
    }

    private ReconcileOutcome reconcileRecords(
            JdbcClient jdbc,
            Long actorUserId,
            long schoolId,
            String dbVendor,
            List<NormalizedImportRecord> records,
            boolean commit) {
        Long schoolYearId = jdbc.sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC")
                .query(Long.class).optional().orElse(null);

        int created = 0;
        int updated = 0;
        int unchanged = 0;
        int cancelled = 0;
        int errors = 0;
        List<ImportPreviewRow> preview = new ArrayList<>(records.size());
        List<String> errorMessages = new ArrayList<>();
        Set<String> seenKeysInBatch = new LinkedHashSet<>();

        for (NormalizedImportRecord rec : records) {
            String teacherLookup = rec.teacherEmail() != null ? rec.teacherEmail()
                    : (rec.teacherStaffId() != null ? rec.teacherStaffId() : "");
            if (rec.parseError() != null) {
                errors++;
                errorMessages.add("Row " + rec.rowNumber() + ": " + rec.parseError());
                preview.add(new ImportPreviewRow(
                        rec.rowNumber(), safeStr(rec.externalJobId()), teacherLookup, "",
                        rec.startsOn(), rec.endsOn(), rec.coverageSpan(), "", "", "error", rec.parseError()));
                continue;
            }
            if (rec.externalJobId() == null) {
                errors++;
                String msg = "Missing external job ID.";
                errorMessages.add("Row " + rec.rowNumber() + ": " + msg);
                preview.add(new ImportPreviewRow(
                        rec.rowNumber(), "", teacherLookup, "",
                        rec.startsOn(), rec.endsOn(), rec.coverageSpan(), "", "", "error", msg));
                continue;
            }
            String batchKey = (rec.externalJobId().toLowerCase(Locale.ROOT) + "|" + rec.startsOn());
            if (!seenKeysInBatch.add(batchKey)) {
                errors++;
                String msg = "Duplicate job ID " + rec.externalJobId() + " for " + rec.startsOn() + " in same import.";
                errorMessages.add("Row " + rec.rowNumber() + ": " + msg);
                preview.add(new ImportPreviewRow(
                        rec.rowNumber(), rec.externalJobId(), teacherLookup, "",
                        rec.startsOn(), rec.endsOn(), rec.coverageSpan(), "", "", "error", msg));
                continue;
            }

            // Look up existing non-cancelled assignment matching (school_id, external_vendor, external_job_id, starts_on).
            record ExistingAssign(
                    long id, long absentTeacherId, String tier, String span, LocalDate endsOn,
                    Long subUserId, String subFirst, String subLast, String subEmail) {}
            Optional<ExistingAssign> existingOpt = jdbc.sql("""
                            SELECT id, absent_teacher_user_id, coverage_tier, coverage_span, ends_on,
                                   substitute_user_id, substitute_first_name, substitute_last_name, substitute_email
                            FROM dbo.substitute_assignments
                            WHERE school_id = ?
                              AND external_vendor = ?
                              AND external_job_id = ?
                              AND starts_on = ?
                              AND status <> N'cancelled'
                            """)
                    .params(schoolId, dbVendor, rec.externalJobId(), Date.valueOf(rec.startsOn()))
                    .query((rs, n) -> {
                        long su = rs.getLong("substitute_user_id");
                        boolean suNull = rs.wasNull();
                        return new ExistingAssign(
                                rs.getLong("id"), rs.getLong("absent_teacher_user_id"),
                                rs.getString("coverage_tier"), rs.getString("coverage_span"),
                                rs.getDate("ends_on").toLocalDate(),
                                suNull ? null : su,
                                rs.getString("substitute_first_name"),
                                rs.getString("substitute_last_name"),
                                rs.getString("substitute_email"));
                    })
                    .optional();

            if (rec.cancelled()) {
                if (existingOpt.isEmpty()) {
                    unchanged++;
                    preview.add(new ImportPreviewRow(
                            rec.rowNumber(), rec.externalJobId(), teacherLookup, "",
                            rec.startsOn(), rec.endsOn(), rec.coverageSpan(), "", "",
                            "unchanged", "Already cancelled or absent in system."));
                } else {
                    if (commit) {
                        cancelImportedAssignment(jdbc, existingOpt.get().id());
                    }
                    cancelled++;
                    preview.add(new ImportPreviewRow(
                            rec.rowNumber(), rec.externalJobId(), teacherLookup, "",
                            rec.startsOn(), rec.endsOn(), rec.coverageSpan(), existingOpt.get().tier(), "",
                            "cancel", "Will cancel active coverage assignment #" + existingOpt.get().id() + "."));
                }
                continue;
            }

            // Resolve absent teacher by email or state_staff_id.
            Optional<UserRef> teacherOpt = findTeacher(jdbc, rec.teacherEmail(), rec.teacherStaffId());
            if (teacherOpt.isEmpty()) {
                errors++;
                String msg = "Teacher not found (" + teacherLookup + ").";
                errorMessages.add("Row " + rec.rowNumber() + ": " + msg);
                preview.add(new ImportPreviewRow(
                        rec.rowNumber(), rec.externalJobId(), teacherLookup, "",
                        rec.startsOn(), rec.endsOn(), rec.coverageSpan(), "", "", "error", msg));
                continue;
            }
            UserRef absentTeacher = teacherOpt.get();

            // Resolve teacher's active sections at this school for the requested span.
            List<Long> sectionIds = findTeacherSectionsAtSchool(jdbc, absentTeacher.id(), schoolId, rec.coverageSpan());
            if (sectionIds.isEmpty()) {
                errors++;
                String msg = absentTeacher.displayName() + " has no active sections at this school.";
                errorMessages.add("Row " + rec.rowNumber() + ": " + msg);
                preview.add(new ImportPreviewRow(
                        rec.rowNumber(), rec.externalJobId(), teacherLookup, absentTeacher.displayName(),
                        rec.startsOn(), rec.endsOn(), rec.coverageSpan(), "", "", "error", msg));
                continue;
            }

            // Resolve substitute tier & identity.
            ResolvedSub resolvedSub = resolveSubstitute(jdbc, schoolId, absentTeacher.id(),
                    rec.subEmail(), rec.subFirstName(), rec.subLastName());

            if (existingOpt.isPresent()) {
                ExistingAssign ex = existingOpt.get();
                boolean same = ex.absentTeacherId() == absentTeacher.id()
                        && Objects.equals(ex.tier(), resolvedSub.tier())
                        && Objects.equals(ex.span(), rec.coverageSpan())
                        && Objects.equals(ex.endsOn(), rec.endsOn())
                        && Objects.equals(ex.subUserId(), resolvedSub.userId())
                        && Objects.equals(safeStr(ex.subFirst()), safeStr(resolvedSub.firstName()))
                        && Objects.equals(safeStr(ex.subLast()), safeStr(resolvedSub.lastName()))
                        && Objects.equals(safeStr(ex.subEmail()), safeStr(resolvedSub.email()));
                if (same) {
                    unchanged++;
                    preview.add(new ImportPreviewRow(
                            rec.rowNumber(), rec.externalJobId(), teacherLookup, absentTeacher.displayName(),
                            rec.startsOn(), rec.endsOn(), rec.coverageSpan(), resolvedSub.tier(),
                            resolvedSub.displayLabel(), "unchanged", "Matches existing assignment #" + ex.id() + "."));
                } else {
                    if (commit) {
                        updateImportedAssignment(jdbc, ex.id(), schoolId, absentTeacher.id(),
                                rec, resolvedSub, sectionIds);
                    }
                    updated++;
                    preview.add(new ImportPreviewRow(
                            rec.rowNumber(), rec.externalJobId(), teacherLookup, absentTeacher.displayName(),
                            rec.startsOn(), rec.endsOn(), rec.coverageSpan(), resolvedSub.tier(),
                            resolvedSub.displayLabel(), "update",
                            "Updates assignment #" + ex.id() + " (" + sectionIds.size() + " section(s))."));
                }
            } else {
                if (commit) {
                    insertImportedAssignment(jdbc, schoolId, schoolYearId, actorUserId, dbVendor,
                            absentTeacher.id(), rec, resolvedSub, sectionIds);
                }
                created++;
                preview.add(new ImportPreviewRow(
                        rec.rowNumber(), rec.externalJobId(), teacherLookup, absentTeacher.displayName(),
                        rec.startsOn(), rec.endsOn(), rec.coverageSpan(), resolvedSub.tier(),
                        resolvedSub.displayLabel(), "create",
                        "Creates " + resolvedSub.tier() + " across " + sectionIds.size() + " section(s)."));
            }
        }

        String summary = errorMessages.isEmpty() ? null
                : truncate(String.join(" | ", errorMessages), 2000);
        return new ReconcileOutcome(created, updated, unchanged, cancelled, errors, preview, summary);
    }

    private record ResolvedSub(
            String tier, Long userId, String firstName, String lastName, String email, String displayLabel) {}

    private ResolvedSub resolveSubstitute(
            JdbcClient jdbc, long schoolId, long absentTeacherId,
            String subEmail, String subFirst, String subLast) {
        String cleanEmail = SubstituteDb.clean(subEmail);
        String cleanFirst = truncate(SubstituteDb.clean(subFirst), 100);
        String cleanLast = truncate(SubstituteDb.clean(subLast), 100);

        if (cleanEmail != null) {
            record Candidate(long id, String displayName, String email, boolean isSubRole, boolean isStaffAtSchool) {}
            Optional<Candidate> found = jdbc.sql("""
                            SELECT TOP (1) u.id, u.display_name, u.email,
                                   CASE WHEN EXISTS (
                                       SELECT 1 FROM dbo.user_role_assignments ura
                                       JOIN dbo.roles r ON r.id = ura.role_id
                                       WHERE ura.user_id = u.id AND ura.active = 1
                                         AND r.role_key = N'substitute'
                                         AND (ura.school_id IS NULL OR ura.school_id = ?)
                                   ) THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS is_sub,
                                   CASE WHEN EXISTS (
                                       SELECT 1 FROM dbo.user_role_assignments ura
                                       WHERE ura.user_id = u.id AND ura.active = 1
                                         AND (ura.school_id IS NULL OR ura.school_id = ?)
                                   ) THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS is_staff
                            FROM dbo.users AS u
                            WHERE LOWER(u.email) = LOWER(?) AND u.status = N'active'
                            """)
                    .params(schoolId, schoolId, cleanEmail)
                    .query((rs, n) -> new Candidate(
                            rs.getLong("id"), rs.getString("display_name"), rs.getString("email"),
                            rs.getBoolean("is_sub"), rs.getBoolean("is_staff")))
                    .optional();

            if (found.isPresent() && found.get().id() != absentTeacherId) {
                Candidate c = found.get();
                if (c.isSubRole()) {
                    return new ResolvedSub(SubstituteModels.TIER_SUB_ACCOUNT, c.id(),
                            cleanFirst, cleanLast, c.email(), c.displayName());
                }
                if (c.isStaffAtSchool()) {
                    return new ResolvedSub(SubstituteModels.TIER_INTERNAL_PREP, c.id(),
                            cleanFirst, cleanLast, c.email(), c.displayName());
                }
            }
        }

        if (cleanFirst != null && cleanLast != null) {
            return new ResolvedSub(SubstituteModels.TIER_DAY_PASS, null,
                    cleanFirst, cleanLast, cleanEmail, cleanFirst + " " + cleanLast);
        }
        return new ResolvedSub(SubstituteModels.TIER_UNFILLED, null, null, null, cleanEmail, "Unfilled");
    }

    private void insertImportedAssignment(
            JdbcClient jdbc,
            long schoolId,
            Long schoolYearId,
            Long actorUserId,
            String dbVendor,
            long absentTeacherId,
            NormalizedImportRecord rec,
            ResolvedSub sub,
            List<Long> sectionIds) {
        Long assignId = jdbc.sql("""
                        INSERT INTO dbo.substitute_assignments (
                            school_id, school_year_id, absent_teacher_user_id,
                            coverage_tier, coverage_span,
                            substitute_user_id, substitute_first_name, substitute_last_name, substitute_email,
                            starts_on, ends_on, allow_gradebook,
                            external_vendor, external_job_id, status, created_by_user_id
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, N'active', ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .params(schoolId, SubstituteDb.bigint(schoolYearId), absentTeacherId,
                        sub.tier(), rec.coverageSpan(),
                        SubstituteDb.bigint(sub.userId()), SubstituteDb.text(sub.firstName()),
                        SubstituteDb.text(sub.lastName()), SubstituteDb.text(sub.email()),
                        Date.valueOf(rec.startsOn()), Date.valueOf(rec.endsOn()),
                        dbVendor, rec.externalJobId(), SubstituteDb.bigint(actorUserId))
                .query(Long.class)
                .single();

        syncAssignmentSections(jdbc, assignId, sub, rec.startsOn(), rec.endsOn(), sectionIds);
    }

    private void updateImportedAssignment(
            JdbcClient jdbc,
            long assignmentId,
            long schoolId,
            long absentTeacherId,
            NormalizedImportRecord rec,
            ResolvedSub sub,
            List<Long> sectionIds) {
        // Deactivate any previous section_teachers rows linked to this assignment before re-syncing.
        deactivateLinkedSectionTeachers(jdbc, assignmentId);
        jdbc.sql("DELETE FROM dbo.substitute_assignment_sections WHERE assignment_id = ?")
                .param(assignmentId).update();

        jdbc.sql("""
                UPDATE dbo.substitute_assignments
                SET absent_teacher_user_id = ?, coverage_tier = ?, coverage_span = ?,
                    substitute_user_id = ?, substitute_first_name = ?, substitute_last_name = ?, substitute_email = ?,
                    ends_on = ?, updated_at = SYSUTCDATETIME()
                WHERE id = ? AND school_id = ?
                """)
                .params(absentTeacherId, sub.tier(), rec.coverageSpan(),
                        SubstituteDb.bigint(sub.userId()), SubstituteDb.text(sub.firstName()),
                        SubstituteDb.text(sub.lastName()), SubstituteDb.text(sub.email()),
                        Date.valueOf(rec.endsOn()), assignmentId, schoolId)
                .update();

        syncAssignmentSections(jdbc, assignmentId, sub, rec.startsOn(), rec.endsOn(), sectionIds);
    }

    private void cancelImportedAssignment(JdbcClient jdbc, long assignmentId) {
        deactivateLinkedSectionTeachers(jdbc, assignmentId);
        jdbc.sql("""
                UPDATE dbo.substitute_day_passes
                SET revoked_at = SYSUTCDATETIME(), revoke_reason = N'assignment_cancelled'
                WHERE assignment_id = ? AND revoked_at IS NULL
                """).param(assignmentId).update();
        jdbc.sql("""
                UPDATE dbo.substitute_assignments
                SET status = N'cancelled', updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """).param(assignmentId).update();
    }

    private void syncAssignmentSections(
            JdbcClient jdbc, long assignmentId, ResolvedSub sub,
            LocalDate startsOn, LocalDate endsOn, List<Long> sectionIds) {
        boolean rostered = (SubstituteModels.TIER_SUB_ACCOUNT.equals(sub.tier())
                || SubstituteModels.TIER_INTERNAL_PREP.equals(sub.tier())) && sub.userId() != null;
        for (Long secId : sectionIds) {
            Long stId = null;
            if (rostered) {
                Optional<Long> existingSt = jdbc.sql("""
                                SELECT id FROM dbo.section_teachers
                                WHERE section_id = ? AND user_id = ? AND teacher_role = N'substitute'
                                  AND active = 1 AND starts_on = ? AND ends_on = ?
                                """)
                        .params(secId, sub.userId(), Date.valueOf(startsOn), Date.valueOf(endsOn))
                        .query(Long.class)
                        .optional();
                if (existingSt.isPresent()) {
                    stId = existingSt.get();
                } else {
                    stId = jdbc.sql("""
                                    INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, ends_on, active)
                                    VALUES (?, ?, N'substitute', ?, ?, 1);
                                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                    """)
                            .params(secId, sub.userId(), Date.valueOf(startsOn), Date.valueOf(endsOn))
                            .query(Long.class)
                            .single();
                }
            }
            jdbc.sql("""
                    INSERT INTO dbo.substitute_assignment_sections (assignment_id, section_id, section_teacher_id)
                    VALUES (?, ?, ?)
                    """)
                    .params(assignmentId, secId, SubstituteDb.bigint(stId))
                    .update();
        }
    }

    private void deactivateLinkedSectionTeachers(JdbcClient jdbc, long assignmentId) {
        jdbc.sql("""
                UPDATE st
                SET st.active = 0, st.updated_at = SYSUTCDATETIME()
                FROM dbo.section_teachers AS st
                JOIN dbo.substitute_assignment_sections AS sas ON sas.section_teacher_id = st.id
                WHERE sas.assignment_id = ? AND st.teacher_role = N'substitute' AND st.active = 1
                """).param(assignmentId).update();
    }

    private long recordImportRun(
            JdbcClient jdbc, Long schoolId, String vendor, String sourceKind,
            Long webhookEndpointId, Long actorUserId, ReconcileOutcome out) {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("created", out.created());
        stats.put("updated", out.updated());
        stats.put("unchanged", out.unchanged());
        stats.put("cancelled", out.cancelled());
        stats.put("errors", out.errors());
        LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        return jdbc.sql("""
                        INSERT INTO dbo.substitute_import_runs (
                            school_id, vendor, source_kind, webhook_endpoint_id, triggered_by_user_id,
                            status, stats_json, error_summary, started_at, finished_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .params(SubstituteDb.bigint(schoolId), vendor, sourceKind,
                        SubstituteDb.bigint(webhookEndpointId), SubstituteDb.bigint(actorUserId),
                        out.runStatus(), toJson(stats), SubstituteDb.text(out.errorSummary()),
                        Timestamp.valueOf(nowUtc), Timestamp.valueOf(nowUtc))
                .query(Long.class)
                .single();
    }

    // ---- Internal Lookup & Parsing Helpers --------------------------------------------------------------

    private Optional<UserRef> findTeacher(JdbcClient jdbc, String email, String staffId) {
        if (email != null) {
            Optional<UserRef> byEmail = jdbc.sql("""
                            SELECT TOP (1) id, display_name, email FROM dbo.users
                            WHERE LOWER(email) = LOWER(?) AND status = N'active'
                            """)
                    .param(email)
                    .query((rs, n) -> new UserRef(rs.getLong("id"), rs.getString("display_name"), rs.getString("email")))
                    .optional();
            if (byEmail.isPresent()) {
                return byEmail;
            }
        }
        if (staffId != null) {
            return jdbc.sql("""
                            SELECT TOP (1) id, display_name, email FROM dbo.users
                            WHERE state_staff_id = ? AND status = N'active'
                            """)
                    .param(staffId)
                    .query((rs, n) -> new UserRef(rs.getLong("id"), rs.getString("display_name"), rs.getString("email")))
                    .optional();
        }
        return Optional.empty();
    }

    private record UserRef(long id, String displayName, String email) {}

    private List<Long> findTeacherSectionsAtSchool(
            JdbcClient jdbc, long teacherUserId, long schoolId, String coverageSpan) {
        record SecInfo(long id, LocalTime startsAt, LocalTime endsAt) {}
        List<SecInfo> all = jdbc.sql("""
                        SELECT s.id, bp.starts_at, bp.ends_at
                        FROM dbo.section_teachers AS st
                        JOIN dbo.sections AS s ON s.id = st.section_id AND s.active = 1
                        LEFT JOIN dbo.bell_periods AS bp ON bp.id = s.bell_period_id
                        WHERE st.user_id = ?
                          AND st.active = 1
                          AND st.teacher_role IN (N'primary', N'co_teacher')
                          AND COALESCE(s.host_school_id, s.school_id) = ?
                        ORDER BY bp.sort_order ASC, s.id ASC
                        """)
                .params(teacherUserId, schoolId)
                .query((rs, n) -> {
                    java.sql.Time st = rs.getTime("starts_at");
                    java.sql.Time et = rs.getTime("ends_at");
                    return new SecInfo(
                            rs.getLong("id"),
                            st != null ? st.toLocalTime() : null,
                            et != null ? et.toLocalTime() : null);
                })
                .list();

        if (all.isEmpty()) {
            return List.of();
        }
        if ("am_half".equals(coverageSpan)) {
            List<Long> am = all.stream()
                    .filter(s -> s.startsAt() == null || s.startsAt().isBefore(LocalTime.NOON))
                    .map(SecInfo::id).toList();
            return am.isEmpty() ? List.of(all.getFirst().id()) : am;
        }
        if ("pm_half".equals(coverageSpan)) {
            List<Long> pm = all.stream()
                    .filter(s -> s.endsAt() == null || !s.endsAt().isBefore(LocalTime.NOON))
                    .map(SecInfo::id).toList();
            return pm.isEmpty() ? List.of(all.getLast().id()) : pm;
        }
        return all.stream().map(SecInfo::id).toList();
    }

    private record WebhookRow(
            long id, Long schoolId, String vendor, String label, byte[] secretCiphertext, boolean active) {}

    private Optional<WebhookRow> loadWebhookRow(JdbcClient jdbc, long endpointId) {
        return jdbc.sql("""
                        SELECT id, school_id, vendor, label, secret_ciphertext, active
                        FROM dbo.substitute_inbound_webhooks
                        WHERE id = ?
                        """)
                .param(endpointId)
                .query((rs, n) -> {
                    long sid = rs.getLong("school_id");
                    return new WebhookRow(
                            rs.getLong("id"), rs.wasNull() ? null : sid,
                            rs.getString("vendor"), rs.getString("label"),
                            rs.getBytes("secret_ciphertext"), rs.getBoolean("active"));
                })
                .optional();
    }

    private void authorizeWebhookManage(DeskAccess desk, Long schoolId) {
        if (schoolId == null) {
            if (!Boolean.TRUE.equals(desk.districtWide().get(SubstituteAccessService.PERM_IMPORT))) {
                throw new SecurityException("Not authorized to manage district-wide webhooks.");
            }
        } else if (!desk.can(SubstituteAccessService.PERM_IMPORT, schoolId)) {
            throw new SecurityException("Not authorized to manage webhooks for school " + schoolId);
        }
    }

    private record ParsedWebhookPayload(Long schoolId, List<NormalizedImportRecord> records) {}

    private ParsedWebhookPayload parseWebhookPayload(
            String bodyText, String contentType, String vendor, Long defaultSchoolId) {
        String trimmed = bodyText.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            JsonNode root = JSON.readTree(trimmed);
            Long schoolId = defaultSchoolId;
            JsonNode arrayNode;
            if (root.isArray()) {
                arrayNode = root;
            } else {
                if (root.has("schoolId") && root.get("schoolId").isNumber()) {
                    schoolId = root.get("schoolId").asLong();
                } else if (root.has("school_id") && root.get("school_id").isNumber()) {
                    schoolId = root.get("school_id").asLong();
                }
                if (root.has("absences") && root.get("absences").isArray()) {
                    arrayNode = root.get("absences");
                } else if (root.has("events") && root.get("events").isArray()) {
                    arrayNode = root.get("events");
                } else if (root.has("assignments") && root.get("assignments").isArray()) {
                    arrayNode = root.get("assignments");
                } else {
                    // Single event object.
                    List<NormalizedImportRecord> single = List.of(mapJsonNode(1, root));
                    return new ParsedWebhookPayload(schoolId, single);
                }
            }
            List<NormalizedImportRecord> out = new ArrayList<>();
            int idx = 1;
            for (JsonNode item : arrayNode) {
                if (schoolId == null && item.has("schoolId") && item.get("schoolId").isNumber()) {
                    schoolId = item.get("schoolId").asLong();
                }
                out.add(mapJsonNode(idx++, item));
            }
            return new ParsedWebhookPayload(schoolId, out);
        }

        // CSV webhook body.
        CsvColumnMapping mapping = CsvColumnMapping.forPreset(vendor);
        List<Map<String, String>> rows = parseCsvToRows(bodyText);
        List<NormalizedImportRecord> recs = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            recs.add(mapCsvRow(i + 2, rows.get(i), mapping));
        }
        return new ParsedWebhookPayload(defaultSchoolId, recs);
    }

    private NormalizedImportRecord mapJsonNode(int rowNum, JsonNode node) {
        String jobId = truncate(firstJsonText(node, "externalJobId", "external_job_id", "jobId", "job_id", "confirmationNumber"), 80);
        String teacherEmail = firstJsonText(node, "teacherEmail", "teacher_email", "absentTeacherEmail");
        String teacherStaffId = firstJsonText(node, "teacherStaffId", "teacher_staff_id", "pic", "employeeId");
        String startsRaw = firstJsonText(node, "startsOn", "starts_on", "date", "startDate", "absenceDate");
        String endsRaw = firstJsonText(node, "endsOn", "ends_on", "endDate");
        String spanRaw = firstJsonText(node, "coverageSpan", "coverage_span", "span", "duration");
        String subFirst = firstJsonText(node, "substituteFirstName", "substitute_first_name", "subFirstName");
        String subLast = firstJsonText(node, "substituteLastName", "substitute_last_name", "subLastName");
        String subEmail = firstJsonText(node, "substituteEmail", "substitute_email", "subEmail");
        String statusRaw = firstJsonText(node, "status", "eventType", "action");
        return buildNormalizedRecord(rowNum, jobId, teacherEmail, teacherStaffId,
                startsRaw, endsRaw, spanRaw, subFirst, subLast, subEmail, statusRaw);
    }

    private NormalizedImportRecord mapCsvRow(int rowNum, Map<String, String> row, CsvColumnMapping m) {
        String jobId = truncate(getCol(row, m.jobIdCol(), "job_id", "confirmation #", "assignment id", "external_job_id"), 80);
        String teacherEmail = getCol(row, m.teacherEmailCol(), "teacher_email", "absent employee email", "email");
        String teacherStaffId = getCol(row, m.teacherStaffIdCol(), "teacher_staff_id", "employee id", "pic", "state_staff_id");
        String startsRaw = getCol(row, m.startsOnCol(), "starts_on", "absence date", "start date", "date");
        String endsRaw = getCol(row, m.endsOnCol(), "ends_on", "end date");
        String spanRaw = getCol(row, m.spanCol(), "span", "duration", "day type", "coverage_span");
        String subFirst = getCol(row, m.subFirstCol(), "sub_first_name", "substitute first name", "sub first");
        String subLast = getCol(row, m.subLastCol(), "sub_last_name", "substitute last name", "sub last");
        String subEmail = getCol(row, m.subEmailCol(), "sub_email", "substitute email");
        String statusRaw = getCol(row, m.statusCol(), "status", "job status");
        return buildNormalizedRecord(rowNum, jobId, teacherEmail, teacherStaffId,
                startsRaw, endsRaw, spanRaw, subFirst, subLast, subEmail, statusRaw);
    }

    private NormalizedImportRecord buildNormalizedRecord(
            int rowNum, String jobId, String teacherEmail, String teacherStaffId,
            String startsRaw, String endsRaw, String spanRaw,
            String subFirst, String subLast, String subEmail, String statusRaw) {
        LocalDate startsOn = parseFlexibleDate(startsRaw);
        if (startsOn == null) {
            return new NormalizedImportRecord(rowNum, jobId, teacherEmail, teacherStaffId,
                    null, null, "full_day", subFirst, subLast, subEmail, false,
                    "Missing or invalid start date (" + safeStr(startsRaw) + ").");
        }
        LocalDate endsOn = endsRaw != null ? parseFlexibleDate(endsRaw) : startsOn;
        if (endsOn == null) {
            return new NormalizedImportRecord(rowNum, jobId, teacherEmail, teacherStaffId,
                    startsOn, null, "full_day", subFirst, subLast, subEmail, false,
                    "Invalid end date (" + endsRaw + ").");
        }
        if (endsOn.isBefore(startsOn)) {
            return new NormalizedImportRecord(rowNum, jobId, teacherEmail, teacherStaffId,
                    startsOn, endsOn, "full_day", subFirst, subLast, subEmail, false,
                    "End date precedes start date.");
        }
        boolean cancelled = isCancelledStatus(statusRaw);
        String span = normalizeSpan(spanRaw);
        return new NormalizedImportRecord(rowNum, jobId, teacherEmail, teacherStaffId,
                startsOn, endsOn, span, subFirst, subLast, subEmail, cancelled, null);
    }

    private static boolean isCancelledStatus(String raw) {
        if (raw == null) return false;
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return lower.contains("cancel") || lower.contains("delete") || lower.equals("removed");
    }

    private static String normalizeSpan(String raw) {
        if (raw == null || raw.isBlank()) return "full_day";
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if (lower.contains("am") || lower.contains("morning")) return "am_half";
        if (lower.contains("pm") || lower.contains("afternoon")) return "pm_half";
        if (lower.contains("period") || lower.contains("split")) return "period_split";
        return "full_day";
    }

    private static String normalizePreset(String raw) {
        if (raw == null || raw.isBlank()) return SubstitutePhase2Models.PRESET_GENERIC_CSV;
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "frontline", "aesop" -> SubstitutePhase2Models.PRESET_FRONTLINE;
            case "red_rover", "redrover" -> SubstitutePhase2Models.PRESET_RED_ROVER;
            case "edustaff" -> SubstitutePhase2Models.PRESET_EDUSTAFF;
            default -> SubstitutePhase2Models.PRESET_GENERIC_CSV;
        };
    }

    private static LocalDate parseFlexibleDate(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim();
        for (DateTimeFormatter f : FLEX_DATES) {
            try {
                return LocalDate.parse(s, f);
            } catch (DateTimeParseException ignored) {
                // try next format
            }
        }
        return null;
    }

    private static BigDecimal calculateUnits(String tier, String span, int sectionCount, int coveredDays) {
        if (SubstituteModels.TIER_UNFILLED.equals(tier)) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        BigDecimal perDay = switch (span == null ? "full_day" : span) {
            case "am_half", "pm_half" -> UNIT_HALF_DAY;
            case "period_split" -> UNIT_PER_PERIOD.multiply(BigDecimal.valueOf(sectionCount));
            default -> UNIT_FULL_DAY;
        };
        return perDay.multiply(BigDecimal.valueOf(coveredDays)).setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal calculateHours(String tier, String span, int sectionCount, int coveredDays) {
        if (SubstituteModels.TIER_UNFILLED.equals(tier)) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        BigDecimal perDay = switch (span == null ? "full_day" : span) {
            case "am_half", "pm_half" -> HOURS_HALF_DAY;
            case "period_split" -> HOURS_PER_PERIOD.multiply(BigDecimal.valueOf(sectionCount));
            default -> HOURS_FULL_DAY;
        };
        return perDay.multiply(BigDecimal.valueOf(coveredDays)).setScale(2, RoundingMode.HALF_UP);
    }

    private static int countCoveredWeekdays(LocalDate start, LocalDate end) {
        if (end.isBefore(start)) return 0;
        long total = ChronoUnit.DAYS.between(start, end) + 1;
        if (total <= 1) return 1;
        int weekdays = 0;
        LocalDate cur = start;
        while (!cur.isAfter(end)) {
            var dow = cur.getDayOfWeek();
            if (dow != java.time.DayOfWeek.SATURDAY && dow != java.time.DayOfWeek.SUNDAY) {
                weekdays++;
            }
            cur = cur.plusDays(1);
        }
        return Math.max(1, weekdays);
    }

    private static List<Map<String, String>> parseCsvToRows(String csvText) {
        String clean = csvText;
        if (!clean.isEmpty() && clean.charAt(0) == '\uFEFF') {
            clean = clean.substring(1);
        }
        List<List<String>> grid = parseRfc4180(clean);
        if (grid.size() < 2) {
            return List.of();
        }
        List<String> headers = grid.getFirst().stream()
                .map(h -> h == null ? "" : h.trim().toLowerCase(Locale.ROOT))
                .toList();
        List<Map<String, String>> rows = new ArrayList<>();
        for (int i = 1; i < grid.size(); i++) {
            List<String> cells = grid.get(i);
            boolean allBlank = cells.stream().allMatch(c -> c == null || c.isBlank());
            if (allBlank) continue;
            Map<String, String> row = new LinkedHashMap<>();
            for (int c = 0; c < headers.size(); c++) {
                String val = c < cells.size() ? cells.get(c) : "";
                row.put(headers.get(c), val == null ? "" : val.trim());
            }
            rows.add(row);
        }
        return rows;
    }

    private static List<List<String>> parseRfc4180(String text) {
        List<List<String>> rows = new ArrayList<>();
        List<String> currentRow = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < len && text.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(ch);
                }
            } else {
                if (ch == '"') {
                    inQuotes = true;
                } else if (ch == ',') {
                    currentRow.add(field.toString());
                    field.setLength(0);
                } else if (ch == '\r') {
                    if (i + 1 < len && text.charAt(i + 1) == '\n') {
                        i++;
                    }
                    currentRow.add(field.toString());
                    field.setLength(0);
                    rows.add(currentRow);
                    currentRow = new ArrayList<>();
                } else if (ch == '\n') {
                    currentRow.add(field.toString());
                    field.setLength(0);
                    rows.add(currentRow);
                    currentRow = new ArrayList<>();
                } else {
                    field.append(ch);
                }
            }
        }
        if (field.length() > 0 || !currentRow.isEmpty()) {
            currentRow.add(field.toString());
            rows.add(currentRow);
        }
        return rows;
    }

    private static String getCol(Map<String, String> row, String primary, String... fallbacks) {
        if (primary != null && !primary.isBlank()) {
            String v = row.get(primary.trim().toLowerCase(Locale.ROOT));
            if (v != null && !v.isBlank()) return v.trim();
        }
        for (String fb : fallbacks) {
            String v = row.get(fb.toLowerCase(Locale.ROOT));
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }

    private static String firstJsonText(JsonNode node, String... keys) {
        for (String k : keys) {
            JsonNode v = node.get(k);
            if (v != null && !v.isNull()) {
                String txt = v.asString();
                if (txt != null && !txt.isBlank()) return txt.trim();
            }
        }
        return null;
    }

    private Map<Long, String> loadStudentNames(JdbcClient jdbc, Set<Long> ids) {
        if (ids.isEmpty()) return Map.of();
        Map<Long, String> out = new LinkedHashMap<>();
        jdbc.sql("SELECT id, last_name, first_name FROM dbo.students WHERE id IN (:ids)")
                .param("ids", ids)
                .query((rs, n) -> {
                    out.put(rs.getLong("id"), rs.getString("last_name") + ", " + rs.getString("first_name"));
                    return null;
                })
                .list();
        return out;
    }

    private String generateSecretHex() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private String formatInstant(Instant instant) {
        return TS_LABEL.format(ZonedDateTime.ofInstant(instant, districtZone));
    }

    private String formatTime(Instant instant) {
        return TIME_LABEL.format(ZonedDateTime.ofInstant(instant, districtZone));
    }

    private static String stripControlChars(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= 0x20 || c == '\t' || c == '\n' || c == '\r') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String toJson(Object obj) {
        return JSON.writeValueAsString(obj);
    }

    private static Map<String, Object> parseJsonMap(String raw) {
        if (raw == null || raw.isBlank()) return Map.of();
        try {
            return JSON.readValue(raw, MAP_TYPE);
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private static List<Long> parseLongList(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            return JSON.readValue(raw, LONG_LIST);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static int intStat(Map<String, Object> stats, String key) {
        Object v = stats.get(key);
        return v instanceof Number n ? n.intValue() : 0;
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String safeStr(String s) {
        return s == null ? "" : s;
    }

    private static void appendPlaceholders(StringBuilder sql, int count) {
        for (int i = 0; i < count; i++) {
            if (i > 0) sql.append(',');
            sql.append('?');
        }
    }
}
