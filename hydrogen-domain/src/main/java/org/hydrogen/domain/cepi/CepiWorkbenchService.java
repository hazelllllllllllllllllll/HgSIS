package org.hydrogen.domain.cepi;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.cepi.mi.CepiCollectionFamily;
import org.hydrogen.cepi.mi.CepiGradeCodes;
import org.hydrogen.cepi.mi.cteis.CteisExporter;
import org.hydrogen.cepi.mi.cteis.CteisRecord;
import org.hydrogen.cepi.mi.cteis.CteisSubmission;
import org.hydrogen.cepi.mi.earlyroster.EarlyRosterStudentRecord;
import org.hydrogen.cepi.mi.earlyroster.EarlyRosterSubmission;
import org.hydrogen.cepi.mi.earlyroster.EarlyRosterXmlGenerator;
import org.hydrogen.cepi.mi.eem.EemEntity;
import org.hydrogen.cepi.mi.eem.EemEntityStatus;
import org.hydrogen.cepi.mi.eem.EemEntityType;
import org.hydrogen.cepi.mi.eem.EemValidator;
import org.hydrogen.cepi.mi.gad.GadCohortRecord;
import org.hydrogen.cepi.mi.gad.GadExitStatusCodes;
import org.hydrogen.cepi.mi.gad.GadSubmission;
import org.hydrogen.cepi.mi.gad.GadXmlGenerator;
import org.hydrogen.cepi.mi.msds.MsdsCollectionType;
import org.hydrogen.cepi.mi.msds.MsdsDisciplineIncident;
import org.hydrogen.cepi.mi.msds.MsdsStudentRecord;
import org.hydrogen.cepi.mi.msds.MsdsSubmission;
import org.hydrogen.cepi.mi.msds.MsdsXmlGenerator;
import org.hydrogen.cepi.mi.rep.RepStaffRecord;
import org.hydrogen.cepi.mi.rep.RepSubmission;
import org.hydrogen.cepi.mi.rep.RepTabFileExporter;
import org.hydrogen.cepi.mi.rep.RepXmlGenerator;
import org.hydrogen.cepi.mi.tsdl.TsdlCompletionStatus;
import org.hydrogen.cepi.mi.tsdl.TsdlCourseRecord;
import org.hydrogen.cepi.mi.tsdl.TsdlSubmission;
import org.hydrogen.cepi.mi.tsdl.TsdlXmlGenerator;
import org.hydrogen.cepi.mi.validation.CepiSeverity;
import org.hydrogen.cepi.mi.validation.CepiSubmissionValidator;
import org.hydrogen.cepi.mi.validation.CepiValidationIssue;
import org.hydrogen.cepi.mi.validation.CepiValidationReport;
import org.hydrogen.cepi.mi.xml.CepiXmlVerifier;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CepiAccessDeniedException;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CepiDashboardSnapshot;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CepiXmlDownload;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CollectionRunDetail;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CollectionRunSummary;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CreateSection25eClaimRequest;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.EemEntityView;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.PriorRunDiffSummary;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.Section25eClaimView;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.UicImportResult;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.UicQueueItemView;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.UpsertEemEntityRequest;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.ValidationIssueView;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Live domain assembler and workbench service for Michigan CEPI MSDS (Fall/Spring/EOY/SRM/Early Childhood),
 * TSDL, REP, EEM registry, UIC resolution queue, and Section 25e claims ({@code V053}).
 *
 * <p>Privacy invariant: economically disadvantaged and McKinney-Vento indicators are read strictly as
 * boolean eligibility flags from {@code dbo.cafeteria_student_eligibility} and
 * {@code dbo.student_stability_cases}. Household income, confidential narratives, and Tier-3 ciphertext
 * are never selected or persisted into CEPI snapshots.
 */
@Service
public class CepiWorkbenchService {

    private static final Pattern TEN_DIGITS = Pattern.compile("^\\d{10}$");
    private static final Pattern SIX_DIGITS = Pattern.compile("^\\d{6}$");
    private static final Pattern FIVE_DIGITS = Pattern.compile("^\\d{5}$");
    private static final Pattern INDEXED_PATH = Pattern.compile("^(students|records|staff)\\[(\\d+)\\]$");
    private static final DateTimeFormatter BATCH_KEY_FMT =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC);

    private static final Set<String> VALID_COLLECTION_TYPES = Set.of(
            "fall_general", "spring_general", "eoy_general", "srm", "tsdl",
            "early_childhood", "rep", "rep_fall", "rep_eoy", "cteis",
            "early_roster", "gad");
    private static final Set<String> VALID_EEM_TYPES = Set.of(
            "isd", "lea_district", "psa_district", "school_building", "program");
    private static final Set<String> VALID_25E_STATUSES = Set.of(
            "draft", "submitted", "approved", "denied", "withdrawn");
    private static final Set<String> FAILING_GRADES = Set.of("F", "E", "NC", "U", "WF", "FAIL");
    private static final Set<String> INCOMPLETE_GRADES = Set.of("I", "IN", "INC");
    private static final Set<String> AUDIT_GRADES = Set.of("AU", "AUDIT");
    private static final Set<String> VIRTUAL_DELIVERY_MODES = Set.of(
            "section_21f_virtual", "section_21f", "virtual", "hybrid", "blended");
    private static final BigDecimal ONE_FTE = new BigDecimal("1.00");
    private static final BigDecimal ZERO_DEC = new BigDecimal("0.00");
    private static final BigDecimal HUNDRED = new BigDecimal("100.00");
    private static final int MAX_SAMPLE_CHANGES = 15;

    private final MsdsXmlGenerator msdsXmlGenerator = new MsdsXmlGenerator();
    private final TsdlXmlGenerator tsdlXmlGenerator = new TsdlXmlGenerator();
    private final RepXmlGenerator repXmlGenerator = new RepXmlGenerator();
    private final RepTabFileExporter repTabFileExporter = new RepTabFileExporter();
    private final CteisExporter cteisExporter = new CteisExporter();
    private final CepiSubmissionValidator validator = new CepiSubmissionValidator();
    private final CepiGadCohortService gadCohortService = new CepiGadCohortService();
    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    public CepiWorkbenchService() {}

    // ---- Authorization ----------------------------------------------------------------------------------

    public boolean hasViewAccess(DataSource ds, long actorUserId) {
        return hasAnyPermission(ds, actorUserId, List.of(
                CepiWorkbenchModels.PERM_CEPI_VIEW,
                CepiWorkbenchModels.PERM_CEPI_MANAGE,
                CepiWorkbenchModels.PERM_CEPI_CERTIFY));
    }

    public boolean hasManageAccess(DataSource ds, long actorUserId) {
        return hasAnyPermission(ds, actorUserId, List.of(
                CepiWorkbenchModels.PERM_CEPI_MANAGE,
                CepiWorkbenchModels.PERM_CEPI_CERTIFY));
    }

    public boolean hasCertifyAccess(DataSource ds, long actorUserId) {
        return hasAnyPermission(ds, actorUserId, List.of(CepiWorkbenchModels.PERM_CEPI_CERTIFY));
    }

    public boolean hasXmlExportAccess(DataSource ds, long actorUserId) {
        return hasAnyPermission(ds, actorUserId, List.of(CepiWorkbenchModels.PERM_CEPI_XML_EXPORT));
    }

    private void requireViewAccess(DataSource ds, long actorUserId) {
        if (!hasViewAccess(ds, actorUserId)) {
            throw new CepiAccessDeniedException("You do not have permission to view the CEPI State Reporting Workbench.");
        }
    }

    private void requireManageAccess(DataSource ds, long actorUserId) {
        if (!hasManageAccess(ds, actorUserId)) {
            throw new CepiAccessDeniedException("You do not have permission to manage CEPI collections or workbench records.");
        }
    }

    private void requireCertifyAccess(DataSource ds, long actorUserId) {
        if (!hasCertifyAccess(ds, actorUserId)) {
            throw new CepiAccessDeniedException("You do not have permission to certify CEPI state submissions.");
        }
    }

    private void requireXmlExportAccess(DataSource ds, long actorUserId) {
        if (!hasXmlExportAccess(ds, actorUserId)) {
            throw new CepiAccessDeniedException("You do not have permission to export unredacted CEPI submission XML.");
        }
    }

    private boolean hasAnyPermission(DataSource ds, long actorUserId, List<String> permissionKeys) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || permissionKeys.isEmpty()) {
            return false;
        }
        String placeholders = String.join(", ", permissionKeys.stream().map(k -> "?").toList());
        String sql = """
                SELECT TOP (1) 1
                FROM dbo.user_role_assignments AS ura
                JOIN dbo.users AS u
                  ON u.id = ura.user_id
                 AND u.status COLLATE DATABASE_DEFAULT = N'active'
                JOIN dbo.role_permissions AS rp
                  ON rp.role_id = ura.role_id
                WHERE ura.user_id = ?
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                  AND rp.permission_key COLLATE DATABASE_DEFAULT IN (%s)
                """.formatted(placeholders);
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, actorUserId);
            for (int i = 0; i < permissionKeys.size(); i++) {
                ps.setString(i + 2, permissionKeys.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to evaluate CEPI permission check.", e);
        }
    }

    // ---- Dashboard --------------------------------------------------------------------------------------

    public CepiDashboardSnapshot loadDashboard(DataSource ds, long actorUserId, Long selectedRunId) {
        Objects.requireNonNull(ds, "ds");
        requireViewAccess(ds, actorUserId);

        boolean canManage = hasManageAccess(ds, actorUserId);
        boolean canCertify = hasCertifyAccess(ds, actorUserId);

        try (Connection conn = ds.getConnection()) {
            SchoolYearInfo year = loadCurrentSchoolYear(conn);
            DistrictEemInfo districtEem = resolveDistrictEemInfo(conn);
            List<CollectionRunSummary> recentRuns = listRecentRuns(conn, 50);

            int totalRuns = countInt(conn, "SELECT COUNT(*) FROM dbo.cepi_collection_runs");
            int certifiedRuns = countInt(conn,
                    "SELECT COUNT(*) FROM dbo.cepi_collection_runs WHERE status COLLATE DATABASE_DEFAULT = N'certified'");
            int openErrorsLatest = recentRuns.isEmpty() ? 0 : recentRuns.getFirst().openErrorCount();
            int missingUicCount = countMissingUicStudents(conn);
            int activeSection25eCount = year == null ? 0 : countActiveSection25e(conn, year.id());

            CollectionRunDetail selectedRun = null;
            Long effectiveRunId = selectedRunId != null
                    ? selectedRunId
                    : (recentRuns.isEmpty() ? null : recentRuns.getFirst().id());
            if (effectiveRunId != null) {
                selectedRun = loadRunDetailInternal(conn, effectiveRunId);
            }

            return new CepiDashboardSnapshot(
                    year == null ? 0L : year.id(),
                    year == null ? "" : year.name(),
                    districtEem.code(),
                    canManage,
                    canCertify,
                    totalRuns,
                    certifiedRuns,
                    openErrorsLatest,
                    missingUicCount,
                    activeSection25eCount,
                    recentRuns,
                    selectedRun);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load CEPI dashboard snapshot.", e);
        }
    }

    // ---- Generate & Validate Collection Run -------------------------------------------------------------

    public CollectionRunDetail generateAndValidateRun(
            DataSource ds, long actorUserId, String collectionType, String notes) {
        Objects.requireNonNull(ds, "ds");
        requireManageAccess(ds, actorUserId);

        String normalizedType = normalizeCollectionType(collectionType);
        String cleanNotes = truncate(trimToNull(notes), 500);

        try {
            long runId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                SchoolYearInfo year = loadCurrentSchoolYear(conn);
                if (year == null) {
                    throw new IllegalStateException("No school year is configured for this district.");
                }
                DistrictEemInfo districtEem = resolveDistrictEemInfo(conn);
                EemValidator eemValidator = loadEemValidator(conn, districtEem.code());
                String cepiSchoolYear = formatCepiSchoolYear(year);
                LocalDate submissionDate = LocalDate.now(ZoneOffset.UTC);

                AssemblyResult assembly = switch (normalizedType) {
                    case "fall_general", "spring_general", "eoy_general", "srm", "early_childhood" ->
                            assembleMsds(conn, year, districtEem, eemValidator, normalizedType, cepiSchoolYear, submissionDate);
                    case "tsdl" ->
                            assembleTsdl(conn, year, districtEem, eemValidator, cepiSchoolYear, submissionDate);
                    case "rep", "rep_fall", "rep_eoy" ->
                            assembleRep(conn, year, districtEem, eemValidator, normalizedType, cepiSchoolYear, submissionDate);
                    case "cteis" ->
                            assembleCteis(conn, year, districtEem, eemValidator, cepiSchoolYear, submissionDate);
                    case "early_roster" ->
                            assembleEarlyRoster(conn, year, districtEem, eemValidator, cepiSchoolYear);
                    case "gad" ->
                            assembleGad(conn, year, districtEem, eemValidator, cepiSchoolYear);
                    default -> throw new IllegalArgumentException("Unsupported CEPI collection type: " + collectionType);
                };

                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    long insertedRunId = insertCollectionRun(conn, year.id(), normalizedType, districtEem.code(),
                            assembly, actorUserId, cleanNotes);
                    insertStudentSnapshots(conn, insertedRunId, assembly.studentSnapshots());
                    insertValidationIssues(conn, insertedRunId, assembly.issues());
                    conn.commit();
                    return insertedRunId;
                } catch (Throwable t) {
                    try {
                        conn.rollback();
                    } catch (SQLException rollbackEx) {
                        t.addSuppressed(rollbackEx);
                    }
                    throw t;
                } finally {
                    conn.setAutoCommit(prevAuto);
                }
            });

            try (Connection conn = ds.getConnection()) {
                return loadRunDetailInternal(conn, runId);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to generate and validate CEPI collection run.", e);
        }
    }

    // ---- Resolve Validation Issue -----------------------------------------------------------------------

    public void resolveIssue(DataSource ds, long actorUserId, long runId, long issueId, String reason) {
        Objects.requireNonNull(ds, "ds");
        requireManageAccess(ds, actorUserId);

        String cleanReason = truncate(trimToNull(reason), 300);
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                String runStatus = null;
                boolean xmlVerified = false;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT status, xml_verified FROM dbo.cepi_collection_runs WHERE id = ?")) {
                    ps.setLong(1, runId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            throw new IllegalArgumentException("CEPI collection run not found: " + runId);
                        }
                        runStatus = rs.getString("status");
                        xmlVerified = rs.getBoolean("xml_verified");
                    }
                }
                if ("certified".equalsIgnoreCase(runStatus)) {
                    throw new IllegalStateException("Certified CEPI runs are immutable; issues cannot be modified.");
                }

                // P1-09: Block manual resolution of ERROR-severity findings (WARNING only).
                String issueSeverity;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT severity FROM dbo.cepi_validation_issues WHERE id = ? AND run_id = ?")) {
                    ps.setLong(1, issueId);
                    ps.setLong(2, runId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            throw new IllegalArgumentException("Validation issue " + issueId + " not found on run " + runId);
                        }
                        issueSeverity = rs.getString("severity");
                    }
                }
                if ("error".equalsIgnoreCase(issueSeverity)) {
                    throw new IllegalArgumentException(
                            "Error-severity findings must be fixed in source records and re-validated.");
                }

                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    int updated;
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.cepi_validation_issues
                            SET resolved = 1,
                                suppression_reason = ?,
                                resolved_by_user_id = ?,
                                resolved_at = SYSUTCDATETIME()
                            WHERE id = ? AND run_id = ?
                              AND severity COLLATE DATABASE_DEFAULT <> N'error'
                            """)) {
                        if (cleanReason == null) {
                            ps.setNull(1, Types.NVARCHAR);
                        } else {
                            ps.setString(1, cleanReason);
                        }
                        ps.setLong(2, actorUserId);
                        ps.setLong(3, issueId);
                        ps.setLong(4, runId);
                        updated = ps.executeUpdate();
                    }
                    if (updated == 0) {
                        throw new IllegalArgumentException("Validation issue " + issueId + " not found on run " + runId);
                    }

                    if ("draft".equalsIgnoreCase(runStatus) && xmlVerified) {
                        int openErrors = countOpenErrors(conn, runId);
                        if (openErrors == 0) {
                            try (PreparedStatement ps = conn.prepareStatement(
                                    "UPDATE dbo.cepi_collection_runs SET status = N'validated' WHERE id = ?")) {
                                ps.setLong(1, runId);
                                ps.executeUpdate();
                            }
                        }
                    }
                    conn.commit();
                } catch (Throwable t) {
                    try {
                        conn.rollback();
                    } catch (SQLException rollbackEx) {
                        t.addSuppressed(rollbackEx);
                    }
                    throw t;
                } finally {
                    conn.setAutoCommit(prevAuto);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to resolve CEPI validation issue.", e);
        }
    }

    // ---- Certify Collection Run -------------------------------------------------------------------------

    public CollectionRunSummary certifyRun(DataSource ds, long actorUserId, long runId) {
        Objects.requireNonNull(ds, "ds");
        requireCertifyAccess(ds, actorUserId);

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                String currentStatus;
                boolean xmlVerified;
                String xmlPayload;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT status, xml_verified, xml_payload FROM dbo.cepi_collection_runs WHERE id = ?")) {
                    ps.setLong(1, runId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            throw new IllegalArgumentException("CEPI collection run not found: " + runId);
                        }
                        currentStatus = rs.getString("status");
                        xmlVerified = rs.getBoolean("xml_verified");
                        xmlPayload = rs.getString("xml_payload");
                    }
                }
                int openErrors = countOpenErrors(conn, runId);
                if (openErrors > 0) {
                    throw new IllegalStateException(
                            "Cannot certify CEPI run " + runId + ": " + openErrors + " open error(s) remain.");
                }
                if (!xmlVerified || xmlPayload == null || xmlPayload.isBlank()) {
                    throw new IllegalStateException(
                            "Cannot certify CEPI run " + runId + ": XML payload has not passed structural and XSD verification.");
                }
                if (!"certified".equalsIgnoreCase(currentStatus)) {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.cepi_collection_runs
                            SET status = N'certified',
                                certified_by_user_id = ?,
                                certified_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        ps.setLong(1, actorUserId);
                        ps.setLong(2, runId);
                        ps.executeUpdate();
                    }
                }
            });

            try (Connection conn = ds.getConnection()) {
                CollectionRunSummary summary = loadRunSummaryInternal(conn, runId);
                if (summary == null) {
                    throw new IllegalArgumentException("CEPI collection run not found: " + runId);
                }
                return summary;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to certify CEPI collection run.", e);
        }
    }

    // ---- Download Run XML -------------------------------------------------------------------------------

    public CepiXmlDownload downloadRunXml(DataSource ds, long actorUserId, long runId) {
        Objects.requireNonNull(ds, "ds");
        requireXmlExportAccess(ds, actorUserId);

        try {
            CepiXmlDownload download;
            String currentStatus;
            try (Connection conn = ds.getConnection();
                    PreparedStatement ps = conn.prepareStatement("""
                            SELECT r.id, r.collection_type, r.status, r.district_eem_code,
                                   sy.name AS school_year_name, r.xml_payload, r.xml_sha256_hex, r.xml_verified
                            FROM dbo.cepi_collection_runs AS r
                            JOIN dbo.school_years AS sy ON sy.id = r.school_year_id
                            WHERE r.id = ?
                            """)) {
                ps.setLong(1, runId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new IllegalArgumentException("CEPI collection run not found: " + runId);
                    }
                    String xml = rs.getString("xml_payload");
                    if (xml == null || xml.isBlank()) {
                        throw new IllegalStateException("CEPI run " + runId + " does not contain an XML payload.");
                    }
                    currentStatus = rs.getString("status");
                    String type = rs.getString("collection_type");
                    String eemCode = sanitizeFileToken(rs.getString("district_eem_code"), "00000");
                    String yearToken = sanitizeFileToken(rs.getString("school_year_name"), "year");
                    String sha = trimToNull(rs.getString("xml_sha256_hex"));
                    if (sha == null) {
                        sha = sha256Hex(xml.getBytes(StandardCharsets.UTF_8));
                    }
                    boolean verified = rs.getBoolean("xml_verified");
                    String fileName = "cepi-" + type + "-" + eemCode + "-" + yearToken + "-run" + runId + ".xml";
                    download = new CepiXmlDownload(runId, fileName, xml, sha, verified);
                }
            }

            if ("validated".equalsIgnoreCase(currentStatus)) {
                new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.cepi_collection_runs
                            SET status = N'exported'
                            WHERE id = ? AND status COLLATE DATABASE_DEFAULT = N'validated'
                            """)) {
                        ps.setLong(1, runId);
                        ps.executeUpdate();
                    }
                });
            }
            return download;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to download CEPI run XML.", e);
        }
    }

    /**
     * Exports Michigan CEPI REP Fall or EOY assignments in official tab-delimited flat-file format
     * (6-digit PIC and 5-digit assignment code).
     */
    public byte[] exportRepTabFile(DataSource ds, long actorUserId, String collectionType) {
        Objects.requireNonNull(ds, "ds");
        requireXmlExportAccess(ds, actorUserId);

        String normalized = normalizeCollectionType(collectionType == null ? "rep_fall" : collectionType);
        if (!"rep".equals(normalized) && !"rep_fall".equals(normalized) && !"rep_eoy".equals(normalized)) {
            throw new IllegalArgumentException("REP tab export requires rep, rep_fall, or rep_eoy.");
        }
        try (Connection conn = ds.getConnection()) {
            SchoolYearInfo year = loadCurrentSchoolYear(conn);
            if (year == null) {
                throw new IllegalStateException("No school year is configured for this district.");
            }
            DistrictEemInfo districtEem = resolveDistrictEemInfo(conn);
            RepLoadedData loaded = loadRepRecords(conn, year, districtEem);
            String period = "rep_eoy".equals(normalized) ? "EOY" : "Fall";
            RepSubmission submission = new RepSubmission(
                    formatCepiSchoolYear(year),
                    period,
                    districtEem.code(),
                    LocalDate.now(ZoneOffset.UTC),
                    loaded.records());
            return repTabFileExporter.exportTabDelimitedBytes(submission);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to export REP tab-delimited file.", e);
        }
    }

    /**
     * Exports MDE OCTE CTEIS CTE student course records as RFC 4180 CSV.
     */
    public byte[] exportCteisCsv(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        requireXmlExportAccess(ds, actorUserId);

        try (Connection conn = ds.getConnection()) {
            SchoolYearInfo year = loadCurrentSchoolYear(conn);
            if (year == null) {
                throw new IllegalStateException("No school year is configured for this district.");
            }
            DistrictEemInfo districtEem = resolveDistrictEemInfo(conn);
            CteisLoadedData loaded = loadCteisRecords(conn, year, districtEem);
            CteisSubmission submission = new CteisSubmission(
                    formatCepiSchoolYear(year),
                    districtEem.code(),
                    LocalDate.now(ZoneOffset.UTC),
                    loaded.records());
            return cteisExporter.generateCsvBytes(submission);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to export CTEIS CSV.", e);
        }
    }

    // ---- EEM Entities -----------------------------------------------------------------------------------

    public List<EemEntityView> listEemEntities(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        requireViewAccess(ds, actorUserId);

        String sql = """
                SELECT e.id, e.entity_code, e.entity_name, e.entity_type, e.parent_district_code,
                       e.school_id, s.name AS school_name, e.grade_range, e.active, e.updated_at
                FROM dbo.cepi_eem_entities AS e
                LEFT JOIN dbo.schools AS s ON s.id = e.school_id
                ORDER BY CASE e.entity_type
                             WHEN N'isd' THEN 1
                             WHEN N'lea_district' THEN 2
                             WHEN N'psa_district' THEN 3
                             WHEN N'school_building' THEN 4
                             ELSE 5
                         END,
                         e.entity_code ASC
                """;
        List<EemEntityView> result = new ArrayList<>();
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                result.add(mapEemEntity(rs));
            }
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list CEPI EEM entities.", e);
        }
    }

    public EemEntityView upsertEemEntity(DataSource ds, long actorUserId, UpsertEemEntityRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        requireManageAccess(ds, actorUserId);

        String code = trimToNull(req.entityCode());
        if (code == null || code.length() > 10) {
            throw new IllegalArgumentException("EEM entity code is required and must be at most 10 characters.");
        }
        String name = trimToNull(req.entityName());
        if (name == null || name.length() > 160) {
            throw new IllegalArgumentException("EEM entity name is required and must be at most 160 characters.");
        }
        String type = trimToNull(req.entityType());
        if (type == null || !VALID_EEM_TYPES.contains(type.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("Unsupported EEM entity type: " + req.entityType());
        }
        String normalizedType = type.toLowerCase(Locale.ROOT);
        String parentCode = truncate(trimToNull(req.parentDistrictCode()), 10);
        String gradeRange = truncate(trimToNull(req.gradeRange()), 32);

        try {
            long entityId = new ActorContextConnection(ds).callAs(actorUserId, conn ->
                    upsertEemEntityInternal(conn, code, name, normalizedType, parentCode,
                            req.schoolId(), gradeRange, req.active(), actorUserId));
            try (Connection conn = ds.getConnection();
                    PreparedStatement ps = conn.prepareStatement("""
                            SELECT e.id, e.entity_code, e.entity_name, e.entity_type, e.parent_district_code,
                                   e.school_id, s.name AS school_name, e.grade_range, e.active, e.updated_at
                            FROM dbo.cepi_eem_entities AS e
                            LEFT JOIN dbo.schools AS s ON s.id = e.school_id
                            WHERE e.id = ?
                            """)) {
                ps.setLong(1, entityId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new IllegalStateException("Saved EEM entity could not be reloaded: " + entityId);
                    }
                    return mapEemEntity(rs);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save CEPI EEM entity.", e);
        }
    }

    public int syncEemEntitiesFromSchools(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        requireManageAccess(ds, actorUserId);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    int synced = 0;
                    String districtCode = null;

                    try (PreparedStatement ps = conn.prepareStatement(
                            "SELECT TOP (1) name, state_district_code FROM dbo.districts ORDER BY id ASC");
                            ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            String code = trimToNull(rs.getString("state_district_code"));
                            String name = trimToNull(rs.getString("name"));
                            if (code != null && code.length() <= 10) {
                                districtCode = code;
                                upsertEemEntityInternal(
                                        conn, code, name != null ? truncate(name, 160) : code,
                                        "lea_district", null, null, null, true, actorUserId);
                                synced++;
                            }
                        }
                    }

                    try (PreparedStatement ps = conn.prepareStatement("""
                            SELECT id, name, state_school_code, entity_type, active
                            FROM dbo.schools
                            WHERE state_school_code IS NOT NULL
                              AND LEN(LTRIM(RTRIM(state_school_code))) > 0
                            ORDER BY id ASC
                            """);
                            ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            long schoolId = rs.getLong("id");
                            String name = trimToNull(rs.getString("name"));
                            String stateCode = trimToNull(rs.getString("state_school_code"));
                            String schoolEntityType = trimToNull(rs.getString("entity_type"));
                            boolean active = rs.getBoolean("active");
                            if (stateCode == null || stateCode.length() > 10) {
                                continue;
                            }
                            String eemType = "unique_education_provider".equalsIgnoreCase(schoolEntityType)
                                    ? "program"
                                    : "school_building";
                            upsertEemEntityInternal(
                                    conn, stateCode, name != null ? truncate(name, 160) : stateCode,
                                    eemType, districtCode, schoolId, null, active, actorUserId);
                            synced++;
                        }
                    }

                    conn.commit();
                    return synced;
                } catch (Throwable t) {
                    try {
                        conn.rollback();
                    } catch (SQLException rollbackEx) {
                        t.addSuppressed(rollbackEx);
                    }
                    throw t;
                } finally {
                    conn.setAutoCommit(prevAuto);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to synchronize EEM entities from schools.", e);
        }
    }

    // ---- UIC Resolution Queue ---------------------------------------------------------------------------

    public List<UicQueueItemView> listUicQueue(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        requireViewAccess(ds, actorUserId);

        String sql = """
                SELECT q.id, q.student_id, s.first_name, s.last_name, s.sis_id, s.birth_date,
                       s.grade_level, sch.name AS school_name, q.request_batch_key,
                       q.status, q.matched_uic, q.notes, q.created_at, q.resolved_at
                FROM dbo.cepi_uic_resolution_queue AS q
                JOIN dbo.students AS s ON s.id = q.student_id
                JOIN dbo.schools AS sch ON sch.id = s.school_id
                WHERE s.merged_into_student_id IS NULL
                ORDER BY CASE q.status
                             WHEN N'pending_request' THEN 1
                             WHEN N'exported' THEN 2
                             WHEN N'error' THEN 3
                             ELSE 4
                         END,
                         q.created_at DESC,
                         q.id DESC
                """;
        List<UicQueueItemView> items = new ArrayList<>();
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                items.add(new UicQueueItemView(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        formatName(rs.getString("first_name"), rs.getString("last_name")),
                        rs.getString("sis_id"),
                        toLocalDate(rs.getDate("birth_date")),
                        rs.getString("grade_level"),
                        rs.getString("school_name"),
                        rs.getString("request_batch_key"),
                        rs.getString("status"),
                        rs.getString("matched_uic"),
                        rs.getString("notes"),
                        toInstant(rs.getTimestamp("created_at")),
                        toInstant(rs.getTimestamp("resolved_at"))));
            }
            return items;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list UIC resolution queue.", e);
        }
    }

    public int scanMissingUicsIntoQueue(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        requireManageAccess(ds, actorUserId);

        String sql = """
                INSERT INTO dbo.cepi_uic_resolution_queue (student_id, status, notes)
                SELECT s.id, N'pending_request', N'Missing or invalid 10-digit Michigan UIC'
                FROM dbo.students AS s
                WHERE s.status COLLATE DATABASE_DEFAULT = N'active'
                  AND s.merged_into_student_id IS NULL
                  AND (
                      COALESCE(
                          NULLIF(LTRIM(RTRIM(s.state_student_id)) COLLATE DATABASE_DEFAULT, N''),
                          NULLIF(LTRIM(RTRIM(s.uic)) COLLATE DATABASE_DEFAULT, N'')
                      ) IS NULL
                      OR LEN(COALESCE(
                          NULLIF(LTRIM(RTRIM(s.state_student_id)) COLLATE DATABASE_DEFAULT, N''),
                          NULLIF(LTRIM(RTRIM(s.uic)) COLLATE DATABASE_DEFAULT, N'')
                      )) <> 10
                      OR COALESCE(
                          NULLIF(LTRIM(RTRIM(s.state_student_id)) COLLATE DATABASE_DEFAULT, N''),
                          NULLIF(LTRIM(RTRIM(s.uic)) COLLATE DATABASE_DEFAULT, N'')
                      ) LIKE N'%[^0-9]%'
                  )
                  AND NOT EXISTS (
                      SELECT 1
                      FROM dbo.cepi_uic_resolution_queue AS q
                      WHERE q.student_id = s.id
                        AND q.status COLLATE DATABASE_DEFAULT IN (N'pending_request', N'exported')
                  )
                """;
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    return ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to scan missing UICs into resolution queue.", e);
        }
    }

    public byte[] exportUicRequestCsv(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        requireManageAccess(ds, actorUserId);

        String batchKey = "UIC-" + BATCH_KEY_FMT.format(Instant.now());
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                List<Long> exportedQueueIds = new ArrayList<>();
                StringBuilder csv = new StringBuilder(1024);
                csv.append("LocalID,StudentID,LastName,FirstName,MiddleName,BirthDate,Gender,GradeLevel,SchoolCode,SchoolName\r\n");

                try (PreparedStatement ps = conn.prepareStatement("""
                        SELECT q.id AS queue_id, s.id AS student_id, s.sis_id, s.last_name, s.first_name,
                               s.middle_name, s.birth_date, s.gender, s.grade_level,
                               sch.state_school_code, sch.name AS school_name
                        FROM dbo.cepi_uic_resolution_queue AS q
                        JOIN dbo.students AS s ON s.id = q.student_id
                        JOIN dbo.schools AS sch ON sch.id = s.school_id
                        WHERE q.status COLLATE DATABASE_DEFAULT IN (N'pending_request', N'exported')
                          AND s.merged_into_student_id IS NULL
                        ORDER BY s.last_name ASC, s.first_name ASC, s.id ASC
                        """);
                        ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        exportedQueueIds.add(rs.getLong("queue_id"));
                        LocalDate dob = toLocalDate(rs.getDate("birth_date"));
                        csv.append(csvCell(rs.getString("sis_id"))).append(',')
                                .append(csvCell(Long.toString(rs.getLong("student_id")))).append(',')
                                .append(csvCell(rs.getString("last_name"))).append(',')
                                .append(csvCell(rs.getString("first_name"))).append(',')
                                .append(csvCell(rs.getString("middle_name"))).append(',')
                                .append(csvCell(dob == null ? "" : dob.toString())).append(',')
                                .append(csvCell(normalizeGender(rs.getString("gender")))).append(',')
                                .append(csvCell(normalizeGradeCode(rs.getString("grade_level")))).append(',')
                                .append(csvCell(rs.getString("state_school_code"))).append(',')
                                .append(csvCell(rs.getString("school_name"))).append("\r\n");
                    }
                }

                if (!exportedQueueIds.isEmpty()) {
                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.cepi_uic_resolution_queue
                            SET status = N'exported',
                                request_batch_key = ?
                            WHERE id = ?
                            """)) {
                        for (Long qId : exportedQueueIds) {
                            upd.setString(1, batchKey);
                            upd.setLong(2, qId);
                            upd.addBatch();
                        }
                        upd.executeBatch();
                    }
                }
                return csv.toString().getBytes(StandardCharsets.UTF_8);
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to export UIC request CSV.", e);
        }
    }

    public UicImportResult importMatchedUicsCsv(DataSource ds, long actorUserId, String csvContent) {
        Objects.requireNonNull(ds, "ds");
        requireManageAccess(ds, actorUserId);

        if (csvContent == null || csvContent.isBlank()) {
            return new UicImportResult(0, 0, 1, List.of("CSV content is empty."));
        }

        List<List<String>> rows = parseCsv(csvContent);
        if (rows.isEmpty()) {
            return new UicImportResult(0, 0, 1, List.of("CSV content has no rows."));
        }

        Map<String, Integer> headerIndex = new HashMap<>();
        List<String> headers = rows.getFirst();
        for (int i = 0; i < headers.size(); i++) {
            String h = stripLeadingFormulaQuote(headers.get(i))
                    .replace("\uFEFF", "")
                    .trim()
                    .toLowerCase(Locale.ROOT)
                    .replaceAll("[\\s_-]+", "");
            headerIndex.putIfAbsent(h, i);
        }

        Integer localIdCol = firstPresent(headerIndex, "localid", "sisid", "localstudentid");
        Integer studentIdCol = firstPresent(headerIndex, "studentid", "id");
        Integer uicCol = firstPresent(headerIndex, "uic", "matcheduic", "statestudentid", "michiganuic");
        if ((localIdCol == null && studentIdCol == null) || uicCol == null) {
            return new UicImportResult(0, 0, 1, List.of(
                    "CSV header must include UIC and either LocalID or StudentID."));
        }

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                int matched = 0;
                int skipped = 0;
                int errors = 0;
                List<String> messages = new ArrayList<>();

                for (int r = 1; r < rows.size(); r++) {
                    List<String> row = rows.get(r);
                    if (row.stream().allMatch(c -> c == null || c.isBlank())) {
                        continue;
                    }
                    int lineNo = r + 1;
                    String rawLocalId = localIdCol != null && localIdCol < row.size()
                            ? stripLeadingFormulaQuote(row.get(localIdCol)).trim() : "";
                    String rawStudentId = studentIdCol != null && studentIdCol < row.size()
                            ? stripLeadingFormulaQuote(row.get(studentIdCol)).trim() : "";
                    String rawUic = uicCol < row.size()
                            ? stripLeadingFormulaQuote(row.get(uicCol)).trim() : "";

                    if (rawUic.isEmpty()) {
                        skipped++;
                        continue;
                    }

                    Long studentId = resolveStudentForUicImport(conn, rawStudentId, rawLocalId);
                    if (studentId == null) {
                        errors++;
                        messages.add("Row " + lineNo + ": student not found (LocalID='" + rawLocalId
                                + "', StudentID='" + rawStudentId + "').");
                        continue;
                    }

                    if (!TEN_DIGITS.matcher(rawUic).matches()) {
                        errors++;
                        messages.add("Row " + lineNo + ": invalid 10-digit UIC '" + rawUic + "'.");
                        markQueueRowError(conn, studentId, "Invalid 10-digit UIC in import: " + truncate(rawUic, 40));
                        continue;
                    }

                    Long ownerId = findUicOwnerStudentId(conn, rawUic);
                    if (ownerId != null && !ownerId.equals(studentId)) {
                        errors++;
                        messages.add("Row " + lineNo + ": UIC " + rawUic + " is already assigned to another student.");
                        markQueueRowError(conn, studentId, "UIC conflict with student #" + ownerId);
                        continue;
                    }

                    boolean prevAuto = conn.getAutoCommit();
                    conn.setAutoCommit(false);
                    try {
                        try (PreparedStatement ps = conn.prepareStatement("""
                                UPDATE dbo.students
                                SET state_student_id = ?,
                                    uic = ?,
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)) {
                            ps.setString(1, rawUic);
                            ps.setString(2, rawUic);
                            ps.setLong(3, studentId);
                            ps.executeUpdate();
                        }

                        int queueUpdated;
                        try (PreparedStatement ps = conn.prepareStatement("""
                                UPDATE dbo.cepi_uic_resolution_queue
                                SET status = N'matched',
                                    matched_uic = ?,
                                    notes = N'Matched via UIC CSV import',
                                    resolved_at = SYSUTCDATETIME(),
                                    resolved_by_user_id = ?
                                WHERE student_id = ?
                                  AND status COLLATE DATABASE_DEFAULT IN (N'pending_request', N'exported', N'error')
                                """)) {
                            ps.setString(1, rawUic);
                            ps.setLong(2, actorUserId);
                            ps.setLong(3, studentId);
                            queueUpdated = ps.executeUpdate();
                        }
                        if (queueUpdated == 0) {
                            try (PreparedStatement ps = conn.prepareStatement("""
                                    INSERT INTO dbo.cepi_uic_resolution_queue
                                        (student_id, status, matched_uic, notes, resolved_at, resolved_by_user_id)
                                    VALUES (?, N'matched', ?, N'Matched via UIC CSV import', SYSUTCDATETIME(), ?)
                                    """)) {
                                ps.setLong(1, studentId);
                                ps.setString(2, rawUic);
                                ps.setLong(3, actorUserId);
                                ps.executeUpdate();
                            }
                        }

                        conn.commit();
                        matched++;
                    } catch (Throwable t) {
                        try {
                            conn.rollback();
                        } catch (SQLException rollbackEx) {
                            t.addSuppressed(rollbackEx);
                        }
                        errors++;
                        messages.add("Row " + lineNo + ": failed to save UIC " + rawUic + ".");
                    } finally {
                        conn.setAutoCommit(prevAuto);
                    }
                }

                return new UicImportResult(matched, skipped, errors, messages);
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to import matched UIC CSV.", e);
        }
    }

    // ---- Section 25e Claims -----------------------------------------------------------------------------

    public List<Section25eClaimView> listSection25eClaims(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        requireViewAccess(ds, actorUserId);

        String sql = """
                SELECT c.id, c.school_year_id, c.student_id, s.first_name, s.last_name, s.sis_id,
                       COALESCE(
                           NULLIF(LTRIM(RTRIM(s.state_student_id)) COLLATE DATABASE_DEFAULT, N''),
                           NULLIF(LTRIM(RTRIM(s.uic)) COLLATE DATABASE_DEFAULT, N'')
                       ) AS resolved_uic,
                       c.prior_district_code, c.prior_district_name, c.enrollment_date,
                       c.first_day_in_attendance, c.claimed_fte, c.fall_claimed_fte,
                       c.submitted_within_30_days, c.status, c.notes, c.updated_at
                FROM dbo.cepi_section_25e_claims AS c
                JOIN dbo.students AS s ON s.id = c.student_id
                ORDER BY c.updated_at DESC, c.id DESC
                """;
        List<Section25eClaimView> claims = new ArrayList<>();
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                claims.add(mapSection25eClaim(rs));
            }
            return claims;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list Section 25e claims.", e);
        }
    }

    public Section25eClaimView createSection25eClaim(
            DataSource ds, long actorUserId, CreateSection25eClaimRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        requireManageAccess(ds, actorUserId);

        if (req.studentId() <= 0) {
            throw new IllegalArgumentException("A valid studentId is required.");
        }
        String priorCode = trimToNull(req.priorDistrictCode());
        if (priorCode == null || !FIVE_DIGITS.matcher(priorCode).matches()) {
            throw new IllegalArgumentException("Prior district EEM code must be exactly 5 digits.");
        }
        String priorName = trimToNull(req.priorDistrictName());
        if (priorName == null || priorName.length() > 160) {
            throw new IllegalArgumentException("Prior district name is required (max 160 characters).");
        }
        if (req.enrollmentDate() == null) {
            throw new IllegalArgumentException("Enrollment date is required for a Section 25e claim.");
        }
        LocalDate firstDayInAttendance = req.firstDayInAttendance() != null
                ? req.firstDayInAttendance()
                : req.enrollmentDate();
        if (firstDayInAttendance.isBefore(req.enrollmentDate())) {
            throw new IllegalArgumentException(
                    "First day in attendance (" + firstDayInAttendance + ") cannot precede enrollment date ("
                            + req.enrollmentDate() + ").");
        }
        BigDecimal fte = req.claimedFte() == null ? ONE_FTE : req.claimedFte().setScale(2, RoundingMode.HALF_UP);
        if (fte.compareTo(ZERO_DEC) <= 0 || fte.compareTo(ONE_FTE) > 0) {
            throw new IllegalArgumentException("Claimed FTE must be greater than 0.00 and at most 1.00.");
        }
        BigDecimal explicitFallFte = req.fallClaimedFte() == null
                ? null
                : req.fallClaimedFte().setScale(4, RoundingMode.HALF_UP);
        if (explicitFallFte != null
                && (explicitFallFte.compareTo(ZERO_DEC) < 0 || explicitFallFte.compareTo(ONE_FTE) > 0)) {
            throw new IllegalArgumentException("Fall claimed FTE must be between 0.0000 and 1.0000.");
        }
        long daysSinceFirstAttendance = ChronoUnit.DAYS.between(firstDayInAttendance, LocalDate.now(ZoneOffset.UTC));
        boolean submittedWithin30Days = daysSinceFirstAttendance <= 30L;
        String cleanNotes = truncate(trimToNull(req.notes()), 500);

        try {
            long claimId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                SchoolYearInfo year = loadCurrentSchoolYear(conn);
                if (year == null) {
                    throw new IllegalStateException("No school year is configured for this district.");
                }
                BigDecimal effectiveFallFte = explicitFallFte != null
                        ? explicitFallFte
                        : lookupFallClaimedFte(conn, year.id(), req.studentId());
                if (effectiveFallFte != null && fte.compareTo(effectiveFallFte) > 0) {
                    throw new IllegalArgumentException(
                            "Section 25e claimed FTE (" + fte.toPlainString()
                                    + ") cannot exceed Fall claimed FTE (" + effectiveFallFte.toPlainString() + ").");
                }
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.cepi_section_25e_claims
                            (school_year_id, student_id, prior_district_code, prior_district_name,
                             enrollment_date, first_day_in_attendance, claimed_fte, fall_claimed_fte,
                             submitted_within_30_days, status, notes, created_by_user_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, N'draft', ?, ?)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, year.id());
                    ps.setLong(2, req.studentId());
                    ps.setString(3, priorCode);
                    ps.setString(4, priorName);
                    ps.setDate(5, Date.valueOf(req.enrollmentDate()));
                    ps.setDate(6, Date.valueOf(firstDayInAttendance));
                    ps.setBigDecimal(7, fte);
                    if (effectiveFallFte == null) {
                        ps.setNull(8, Types.DECIMAL);
                    } else {
                        ps.setBigDecimal(8, effectiveFallFte);
                    }
                    ps.setBoolean(9, submittedWithin30Days);
                    if (cleanNotes == null) {
                        ps.setNull(10, Types.NVARCHAR);
                    } else {
                        ps.setString(10, cleanNotes);
                    }
                    ps.setLong(11, actorUserId);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("Failed to obtain generated Section 25e claim ID.");
                        }
                        return keys.getLong(1);
                    }
                }
            });
            return loadSection25eClaimById(ds, claimId);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create Section 25e claim.", e);
        }
    }

    public Section25eClaimView updateSection25eStatus(
            DataSource ds, long actorUserId, long claimId, String newStatus, String notes) {
        Objects.requireNonNull(ds, "ds");
        requireManageAccess(ds, actorUserId);

        String normalized = trimToNull(newStatus);
        if (normalized == null || !VALID_25E_STATUSES.contains(normalized.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("Unsupported Section 25e status: " + newStatus);
        }
        String statusValue = normalized.toLowerCase(Locale.ROOT);
        String cleanNotes = truncate(trimToNull(notes), 500);

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                int updated;
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.cepi_section_25e_claims
                        SET status = ?,
                            notes = CASE WHEN ? IS NOT NULL THEN ? ELSE notes END,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    ps.setString(1, statusValue);
                    if (cleanNotes == null) {
                        ps.setNull(2, Types.NVARCHAR);
                        ps.setNull(3, Types.NVARCHAR);
                    } else {
                        ps.setString(2, cleanNotes);
                        ps.setString(3, cleanNotes);
                    }
                    ps.setLong(4, claimId);
                    updated = ps.executeUpdate();
                }
                if (updated == 0) {
                    throw new IllegalArgumentException("Section 25e claim not found: " + claimId);
                }
            });
            return loadSection25eClaimById(ds, claimId);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update Section 25e claim status.", e);
        }
    }

    // ---- MSDS Live Assembler ----------------------------------------------------------------------------

    private AssemblyResult assembleMsds(
            Connection conn,
            SchoolYearInfo year,
            DistrictEemInfo districtEem,
            EemValidator eemValidator,
            String collectionType,
            String cepiSchoolYear,
            LocalDate submissionDate) throws SQLException {

        // For Fall/Spring General Collections, join verified Count Day determinations when present.
        Map<Long, CountDayDetermination> countDayByStudent = Map.of();
        if ("fall_general".equals(collectionType) || "spring_general".equals(collectionType)) {
            String cycleKind = "fall_general".equals(collectionType) ? "fall_october" : "spring_february";
            countDayByStudent = loadCountDayDeterminations(conn, year.id(), cycleKind);
        }

        Map<Long, PrimaryContactInfo> contactsByStudent = loadPrimaryContacts(conn);
        Map<Long, List<MsdsDisciplineIncident>> disciplineByStudent =
                loadReportableDisciplineIncidents(conn, year.id());
        Map<Long, Section25eSrmInfo> section25ByStudent = "srm".equals(collectionType)
                ? loadActiveSection25eByStudent(conn, year.id())
                : Map.of();

        // Privacy-strict query: ONLY structured CEPI indicators; ZERO household income,
        // nutrition basis codes, confidential narratives, or Tier-3 ciphertext.
        String sql = """
                SELECT
                    s.id AS student_id,
                    s.sis_id,
                    COALESCE(
                        NULLIF(LTRIM(RTRIM(s.state_student_id)) COLLATE DATABASE_DEFAULT, N''),
                        NULLIF(LTRIM(RTRIM(s.uic)) COLLATE DATABASE_DEFAULT, N'')
                    ) AS resolved_uic,
                    s.first_name,
                    s.middle_name,
                    s.last_name,
                    s.generation_code,
                    s.birth_date,
                    s.gender,
                    COALESCE(e.grade_level COLLATE DATABASE_DEFAULT, s.grade_level COLLATE DATABASE_DEFAULT) AS grade_level,
                    s.state_fields_json AS student_state_json,
                    e.id AS enrollment_id,
                    COALESCE(e.school_id, s.school_id) AS effective_school_id,
                    e.start_date AS entry_date,
                    e.end_date AS exit_date,
                    e.entry_code,
                    e.exit_code,
                    e.residency_code,
                    e.resident_lea_number,
                    e.fte AS enrollment_fte,
                    e.enrollment_role,
                    e.state_fields_json AS enrollment_state_json,
                    COALESCE(
                        NULLIF(LTRIM(RTRIM(eem.entity_code)) COLLATE DATABASE_DEFAULT, N''),
                        NULLIF(LTRIM(RTRIM(sch.state_school_code)) COLLATE DATABASE_DEFAULT, N'')
                    ) AS building_code,
                    sped.status AS sped_status,
                    sped.primary_disability_code,
                    sped.primary_program_service_code,
                    sped.lre_code,
                    sped.exited_on AS sped_exited_on,
                    sped.exit_reason_code AS sped_exit_reason_code,
                    CASE WHEN sped.id IS NOT NULL AND sped.status COLLATE DATABASE_DEFAULT = N'active' THEN 1 ELSE 0 END AS sped_flag,
                    el.el_status,
                    el.home_language_code,
                    el.primary_language_code,
                    el.entry_date AS el_entry_date,
                    el.exit_date AS el_exit_date,
                    el.flep_monitoring_year,
                    el.title_iii_program_code,
                    CASE WHEN el.el_status COLLATE DATABASE_DEFAULT = N'active_el' THEN 1 ELSE 0 END AS el_flag,
                    CASE WHEN caf.econ_code IN (N'F', N'R') THEN 1 ELSE 0 END AS econ_disadv,
                    caf.econ_code,
                    CASE WHEN stab.has_homeless = 1 THEN 1 ELSE 0 END AS homeless_flag,
                    stab.nighttime_residence_code,
                    COALESCE(stab.unaccompanied_youth, 0) AS unaccompanied_youth,
                    att.days_attended,
                    att.days_possible,
                    CASE WHEN irip.id IS NOT NULL THEN 1 ELSE 0 END AS irip_active,
                    irip.irip_identified_on,
                    irip.irip_focus_area,
                    COALESCE(irip.irip_read_at_home_provided, 0) AS irip_read_at_home_provided,
                    CASE WHEN edp.id IS NOT NULL OR pco.id IS NOT NULL THEN 1 ELSE 0 END AS pc_active,
                    pco.modification_basis AS pc_basis,
                    pco.approved_on AS pc_approved_on
                FROM dbo.students AS s
                LEFT JOIN dbo.enrollments AS e
                  ON e.student_id = s.id
                 AND (e.school_year_id = ? OR e.school_year_id IS NULL)
                JOIN dbo.schools AS sch
                  ON sch.id = COALESCE(e.school_id, s.school_id)
                OUTER APPLY (
                    SELECT TOP (1) ee.entity_code
                    FROM dbo.cepi_eem_entities AS ee
                    WHERE ee.school_id = sch.id AND ee.active = 1
                    ORDER BY ee.id ASC
                ) AS eem
                OUTER APPLY (
                    SELECT TOP (1)
                        sp.id, sp.status, sp.primary_disability_code,
                        sp.primary_program_service_code, sp.lre_code,
                        sp.exited_on, sp.exit_reason_code
                    FROM dbo.support_plans AS sp
                    WHERE sp.student_id = s.id
                      AND sp.plan_type COLLATE DATABASE_DEFAULT = N'iep'
                      AND (
                          sp.status COLLATE DATABASE_DEFAULT = N'active'
                          OR (sp.status COLLATE DATABASE_DEFAULT = N'exited' AND sp.exited_on BETWEEN ? AND ?)
                      )
                    ORDER BY CASE sp.status COLLATE DATABASE_DEFAULT WHEN N'active' THEN 1 ELSE 2 END,
                             sp.updated_at DESC, sp.id DESC
                ) AS sped
                OUTER APPLY (
                    SELECT TOP (1)
                        elp.id, elp.el_status, elp.home_language_code, elp.primary_language_code,
                        elp.entry_date, elp.exit_date, elp.flep_monitoring_year, elp.title_iii_program_code
                    FROM dbo.student_el_profiles AS elp
                    WHERE elp.student_id = s.id
                      AND (
                          elp.el_status COLLATE DATABASE_DEFAULT IN (N'active_el', N'flep_monitoring')
                          OR (elp.el_status COLLATE DATABASE_DEFAULT = N'exited_monitored' AND elp.exit_date BETWEEN ? AND ?)
                      )
                    ORDER BY elp.id DESC
                ) AS el
                OUTER APPLY (
                    SELECT TOP (1)
                        CASE ce.eligibility_status COLLATE DATABASE_DEFAULT
                            WHEN N'free' THEN N'F'
                            WHEN N'reduced' THEN N'R'
                            ELSE N'N'
                        END AS econ_code
                    FROM dbo.cafeteria_student_eligibility AS ce
                    WHERE ce.student_id = s.id
                      AND ce.school_year_id = ?
                      AND ce.active = 1
                    ORDER BY ce.effective_from DESC, ce.id DESC
                ) AS caf
                OUTER APPLY (
                    SELECT TOP (1)
                        1 AS has_homeless,
                        sc.nighttime_residence_code,
                        sc.unaccompanied_youth
                    FROM dbo.student_stability_cases AS sc
                    WHERE sc.student_id = s.id
                      AND sc.school_year_id = ?
                      AND sc.program_type COLLATE DATABASE_DEFAULT = N'mckinney_vento'
                      AND sc.status COLLATE DATABASE_DEFAULT = N'active'
                    ORDER BY sc.identified_on DESC, sc.id DESC
                ) AS stab
                OUTER APPLY (
                    SELECT
                        SUM(CASE da.daily_status
                            WHEN N'present' THEN CAST(1.00 AS DECIMAL(6,2))
                            WHEN N'tardy' THEN CAST(1.00 AS DECIMAL(6,2))
                            WHEN N'half_day_present' THEN CAST(0.50 AS DECIMAL(6,2))
                            ELSE CAST(0.00 AS DECIMAL(6,2))
                        END) AS days_attended,
                        CAST(COUNT(*) AS DECIMAL(6,2)) AS days_possible
                    FROM dbo.daily_attendances AS da
                    WHERE da.student_id = s.id
                      AND da.attendance_date BETWEEN ? AND ?
                      AND da.daily_status COLLATE DATABASE_DEFAULT <> N'not_in_session'
                ) AS att
                OUTER APPLY (
                    SELECT TOP (1) mip.id, mip.irip_identified_on, mip.irip_focus_area, mip.irip_read_at_home_provided
                    FROM dbo.mtss_intervention_plans AS mip
                    WHERE mip.student_id = s.id
                      AND mip.school_year_id = ?
                      AND mip.domain COLLATE DATABASE_DEFAULT = N'reading_irip'
                      AND mip.status COLLATE DATABASE_DEFAULT = N'active'
                    ORDER BY mip.starts_on DESC, mip.id DESC
                ) AS irip
                OUTER APPLY (
                    SELECT TOP (1) edp.id
                    FROM dbo.student_edps AS edp
                    WHERE edp.student_id = s.id
                      AND edp.school_year_id = ?
                      AND edp.personal_curriculum_active = 1
                    ORDER BY edp.id DESC
                ) AS edp
                OUTER APPLY (
                    SELECT TOP (1) pco.id, pco.modification_basis, pco.approved_on
                    FROM dbo.student_personal_curriculum_overrides AS pco
                    WHERE pco.student_id = s.id
                      AND pco.active = 1
                    ORDER BY pco.approved_on DESC, pco.id DESC
                ) AS pco
                WHERE s.merged_into_student_id IS NULL
                  AND (
                      e.id IS NOT NULL
                      OR s.status COLLATE DATABASE_DEFAULT = N'active'
                  )
                ORDER BY s.last_name ASC, s.first_name ASC, s.id ASC, e.is_primary DESC, e.id ASC
                """;

        List<MsdsStudentRecord> records = new ArrayList<>();
        List<IndexedTarget> targets = new ArrayList<>();
        List<IssueRow> extraIssues = new ArrayList<>();
        Map<Long, SnapshotRow> snapshotsByStudent = new LinkedHashMap<>();

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, year.id());
            ps.setDate(2, Date.valueOf(year.startsOn()));
            ps.setDate(3, Date.valueOf(year.endsOn()));
            ps.setDate(4, Date.valueOf(year.startsOn()));
            ps.setDate(5, Date.valueOf(year.endsOn()));
            ps.setLong(6, year.id());
            ps.setLong(7, year.id());
            ps.setDate(8, Date.valueOf(year.startsOn()));
            ps.setDate(9, Date.valueOf(year.endsOn()));
            ps.setLong(10, year.id());
            ps.setLong(11, year.id());

            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long studentId = rs.getLong("student_id");
                    String localId = rs.getString("sis_id");
                    String uic = trimToNull(rs.getString("resolved_uic"));
                    String firstName = rs.getString("first_name");
                    String middleName = rs.getString("middle_name");
                    String lastName = rs.getString("last_name");
                    String suffix = rs.getString("generation_code");
                    LocalDate dob = toLocalDate(rs.getDate("birth_date"));
                    String gender = normalizeGender(rs.getString("gender"));
                    String gradeCode = normalizeGradeCode(rs.getString("grade_level"));

                    if ("early_childhood".equals(collectionType) && !"30".equals(gradeCode)) {
                        continue;
                    }

                    // Exclude students determined ineligible on the latest Count Day audit for Fall/Spring General.
                    CountDayDetermination countDet = countDayByStudent.get(studentId);
                    if (countDet != null && "ineligible".equalsIgnoreCase(countDet.auditStatus())) {
                        continue;
                    }

                    String buildingCode = trimToNull(rs.getString("building_code"));
                    LocalDate entryDate = toLocalDate(rs.getDate("entry_date"));
                    if (entryDate == null) {
                        entryDate = year.startsOn();
                    }
                    LocalDate exitDate = toLocalDate(rs.getDate("exit_date"));

                    JsonNode studentState = parseJsonSafe(rs.getString("student_state_json"));
                    JsonNode enrollState = parseJsonSafe(rs.getString("enrollment_state_json"));

                    String entryCode = firstNonBlank(
                            trimToNull(rs.getString("entry_code")),
                            jsonText(enrollState, "entry_code"),
                            "10");
                    String exitCode = firstNonBlank(
                            trimToNull(rs.getString("exit_code")),
                            jsonText(enrollState, "exit_code"),
                            exitDate != null ? "19" : null);
                    String residencyCode = firstNonBlank(
                            trimToNull(rs.getString("residency_code")),
                            jsonText(enrollState, "residency_code"),
                            jsonText(studentState, "residency_code"),
                            MsdsStudentRecord.DEFAULT_RESIDENT_CODE);
                    String residentLeaNumber = firstNonBlank(
                            trimToNull(rs.getString("resident_lea_number")),
                            jsonText(enrollState, "resident_lea_number"),
                            districtEem.code());

                    BigDecimal fte;
                    if (countDet != null && countDet.claimedFte() != null
                            && countDet.claimedFte().compareTo(ZERO_DEC) > 0) {
                        fte = countDet.claimedFte().setScale(2, RoundingMode.HALF_UP);
                    } else {
                        fte = rs.getBigDecimal("enrollment_fte");
                        if (fte == null) {
                            fte = ONE_FTE;
                        } else {
                            fte = fte.setScale(2, RoundingMode.HALF_UP);
                        }
                    }
                    boolean nonpublicSharedTime = "nonpublic_shared_time".equalsIgnoreCase(rs.getString("enrollment_role"));

                    BigDecimal daysAttended = rs.getBigDecimal("days_attended");
                    BigDecimal daysPossible = rs.getBigDecimal("days_possible");
                    BigDecimal attendancePct = null;
                    if (daysPossible != null && daysPossible.compareTo(ZERO_DEC) > 0) {
                        if (daysAttended == null) {
                            daysAttended = ZERO_DEC;
                        }
                        if (daysAttended.compareTo(daysPossible) > 0) {
                            daysAttended = daysPossible;
                        }
                        attendancePct = daysAttended.multiply(HUNDRED)
                                .divide(daysPossible, 2, RoundingMode.HALF_UP);
                    } else {
                        daysAttended = null;
                        daysPossible = null;
                    }

                    boolean sped = rs.getInt("sped_flag") == 1;
                    String primaryDisability = trimToNull(rs.getString("primary_disability_code"));
                    String spedProgramServiceCode = trimToNull(rs.getString("primary_program_service_code"));
                    String spedSettingCode = trimToNull(rs.getString("lre_code"));
                    LocalDate spedExitDate = toLocalDate(rs.getDate("sped_exited_on"));
                    String spedExitReason = trimToNull(rs.getString("sped_exit_reason_code"));

                    boolean el = rs.getInt("el_flag") == 1;
                    String homeLang = trimToNull(rs.getString("home_language_code"));
                    String primaryLang = trimToNull(rs.getString("primary_language_code"));
                    LocalDate elEntryDate = toLocalDate(rs.getDate("el_entry_date"));
                    LocalDate elExitDate = toLocalDate(rs.getDate("el_exit_date"));
                    Integer flepYear = getNullableInt(rs, "flep_monitoring_year");
                    String elProgramCode = trimToNull(rs.getString("title_iii_program_code"));

                    boolean econDisadv = rs.getInt("econ_disadv") == 1;
                    String frlCode = trimToNull(rs.getString("econ_code"));
                    boolean homeless = rs.getInt("homeless_flag") == 1;
                    String nighttimeResidence = mapNighttimeResidenceCode(rs.getString("nighttime_residence_code"));
                    boolean unaccompaniedYouth = rs.getInt("unaccompanied_youth") == 1;

                    String ethnicCode = firstNonBlank(
                            jsonText(studentState, "ethnic_code"),
                            jsonText(studentState, "race_ethnicity_code"),
                            MsdsStudentRecord.DEFAULT_ETHNIC_CODE);
                    boolean hispanicOrLatino = jsonBool(studentState, "hispanic_latino")
                            || jsonBool(studentState, "hispanic_or_latino");

                    PrimaryContactInfo contact = contactsByStudent.get(studentId);
                    List<MsdsDisciplineIncident> incidents =
                            disciplineByStudent.getOrDefault(studentId, List.of());

                    boolean iripActive = rs.getInt("irip_active") == 1;
                    LocalDate iripIdentifiedDate = toLocalDate(rs.getDate("irip_identified_on"));
                    String iripFocusArea = trimToNull(rs.getString("irip_focus_area"));
                    boolean iripReadAtHome = rs.getInt("irip_read_at_home_provided") == 1;

                    boolean pcActive = rs.getInt("pc_active") == 1;
                    String pcBasis = trimToNull(rs.getString("pc_basis"));
                    LocalDate pcApprovedOn = toLocalDate(rs.getDate("pc_approved_on"));

                    Section25eSrmInfo sec25 = section25ByStudent.get(studentId);
                    String label = formatName(firstName, lastName) + " (" + localId + ")";
                    if (sec25 != null && !sec25.submittedWithin30Days()) {
                        extraIssues.add(new IssueRow(
                                "warning",
                                "SECTION_25E_PAST_30_DAYS",
                                "student",
                                studentId,
                                truncate(label, 160),
                                "Section 25e claim was recorded more than 30 calendar days after first day in attendance ("
                                        + sec25.firstDayInAttendance() + ").",
                                "/state-reporting/cepi/section-25e"));
                    }

                    MsdsStudentRecord rec = new MsdsStudentRecord(
                            uic,
                            localId,
                            firstName,
                            middleName,
                            lastName,
                            suffix,
                            dob,
                            gender,
                            districtEem.code(),
                            buildingCode,
                            gradeCode,
                            entryDate,
                            entryCode,
                            exitDate,
                            exitCode,
                            residencyCode,
                            fte,
                            nonpublicSharedTime,
                            daysAttended,
                            daysPossible,
                            attendancePct,
                            sped,
                            primaryDisability,
                            spedProgramServiceCode,
                            el,
                            frlCode,
                            homeless,
                            nighttimeResidence,
                            residentLeaNumber,
                            ethnicCode,
                            hispanicOrLatino,
                            contact == null ? null : contact.contactName(),
                            contact == null ? null : contact.addressStreet(),
                            contact == null ? null : contact.addressCity(),
                            contact == null ? null : contact.addressState(),
                            contact == null ? null : contact.addressZip(),
                            contact == null ? null : contact.primaryPhone(),
                            contact == null ? null : contact.contactEmail(),
                            spedSettingCode,
                            spedExitDate,
                            spedExitReason,
                            primaryLang,
                            homeLang,
                            elEntryDate,
                            elExitDate,
                            flepYear,
                            elProgramCode,
                            unaccompaniedYouth,
                            incidents,
                            iripActive,
                            iripIdentifiedDate,
                            iripFocusArea,
                            iripReadAtHome,
                            pcActive,
                            pcBasis,
                            pcApprovedOn,
                            sec25 == null ? null : sec25.priorDistrictCode(),
                            sec25 == null ? null : sec25.firstDayInAttendance(),
                            sec25 == null ? null : sec25.enrollmentDate(),
                            sec25 == null ? null : sec25.claimedFte(),
                            sec25 != null && sec25.submittedWithin30Days());
                    records.add(rec);

                    targets.add(new IndexedTarget("student", studentId, label, "/students/" + studentId));

                    // Aggregate snapshot cleanly per unique student_id (only non-sensitive CEPI indicators).
                    SnapshotRow existing = snapshotsByStudent.get(studentId);
                    if (existing == null) {
                        BigDecimal clampedFte = clampFte(fte);
                        snapshotsByStudent.put(studentId, new SnapshotRow(
                                studentId,
                                uic,
                                buildingCode,
                                gradeCode,
                                clampedFte,
                                exitCode,
                                econDisadv,
                                sped,
                                el,
                                homeless,
                                buildStudentSnapshotJson(gradeCode, buildingCode, clampedFte, exitCode,
                                        econDisadv, sped, el, homeless)));
                    } else {
                        BigDecimal summedFte = clampFte(existing.fteClaimed().add(fte));
                        snapshotsByStudent.put(studentId, new SnapshotRow(
                                existing.studentId(),
                                existing.uic(),
                                existing.buildingEemCode(),
                                existing.gradeCode(),
                                summedFte,
                                existing.exitStatusCode(),
                                existing.econDisadv() || econDisadv,
                                existing.spedFlag() || sped,
                                existing.elFlag() || el,
                                existing.homelessFlag() || homeless,
                                buildStudentSnapshotJson(existing.gradeCode(), existing.buildingEemCode(),
                                        summedFte, existing.exitStatusCode(),
                                        existing.econDisadv() || econDisadv,
                                        existing.spedFlag() || sped,
                                        existing.elFlag() || el,
                                        existing.homelessFlag() || homeless)));
                    }
                }
            }
        }

        MsdsCollectionType msdsType = switch (collectionType) {
            case "fall_general" -> MsdsCollectionType.FALL_GENERAL;
            case "spring_general" -> MsdsCollectionType.SPRING_GENERAL;
            case "eoy_general" -> MsdsCollectionType.EOY_GENERAL;
            case "srm" -> MsdsCollectionType.SRM;
            case "early_childhood" -> MsdsCollectionType.EARLY_CHILDHOOD;
            default -> MsdsCollectionType.FALL_GENERAL;
        };
        String period = switch (collectionType) {
            case "fall_general" -> "Fall";
            case "spring_general" -> "Spring";
            case "eoy_general" -> "EOY";
            case "srm" -> "SRM";
            case "early_childhood" -> "EarlyChildhood";
            default -> "General";
        };

        MsdsSubmission submission = new MsdsSubmission(
                msdsType,
                period,
                cepiSchoolYear,
                districtEem.code(),
                districtEem.submittingEntityTypeCode(),
                submissionDate,
                records);

        CepiValidationReport report = validator.validateMsds(submission, eemValidator);
        String xml = msdsXmlGenerator.generateXml(submission);
        byte[] xmlBytes = xml.getBytes(StandardCharsets.UTF_8);
        String sha256 = sha256Hex(xmlBytes);
        List<CepiValidationIssue> xmlIssues = CepiXmlVerifier.verifyStructure(xmlBytes, CepiCollectionFamily.MSDS);
        boolean xmlVerified = xmlIssues.stream().noneMatch(i -> i.severity() == CepiSeverity.ERROR);

        List<IssueRow> issueRows = mapValidationIssues(report, xmlIssues, targets, districtEem.label());
        issueRows.addAll(extraIssues);
        return new AssemblyResult(
                records.size(),
                xml,
                sha256,
                xmlVerified,
                new ArrayList<>(snapshotsByStudent.values()),
                issueRows);
    }

    // ---- TSDL Live Assembler ----------------------------------------------------------------------------

    private AssemblyResult assembleTsdl(
            Connection conn,
            SchoolYearInfo year,
            DistrictEemInfo districtEem,
            EemValidator eemValidator,
            String cepiSchoolYear,
            LocalDate submissionDate) throws SQLException {

        String sql = """
                SELECT
                    ss.student_id,
                    s.sis_id,
                    s.first_name,
                    s.last_name,
                    COALESCE(
                        NULLIF(LTRIM(RTRIM(s.state_student_id)) COLLATE DATABASE_DEFAULT, N''),
                        NULLIF(LTRIM(RTRIM(s.uic)) COLLATE DATABASE_DEFAULT, N'')
                    ) AS student_uic,
                    sec.id AS section_id,
                    sec.section_number,
                    c.course_code,
                    c.title AS course_title,
                    c.sced_code,
                    c.credits AS course_credits,
                    c.gpa_weight_tier,
                    c.department,
                    c.delivery_mode,
                    c.cte_cip_code AS course_cte_cip_code,
                    c.cte_psn AS course_cte_psn,
                    scde.program_type AS scde_program_type,
                    scde.cte_cip_code AS scde_cte_cip_code,
                    scde.cte_psn AS scde_cte_psn,
                    COALESCE(
                        NULLIF(LTRIM(RTRIM(t.code)) COLLATE DATABASE_DEFAULT, N''),
                        NULLIF(LTRIM(RTRIM(t.name)) COLLATE DATABASE_DEFAULT, N'')
                    ) AS term_code,
                    COALESCE(
                        NULLIF(LTRIM(RTRIM(eem.entity_code)) COLLATE DATABASE_DEFAULT, N''),
                        NULLIF(LTRIM(RTRIM(sch.state_school_code)) COLLATE DATABASE_DEFAULT, N'')
                    ) AS building_code,
                    ss.status AS schedule_status,
                    tch.user_id AS teacher_user_id,
                    tch.display_name AS teacher_name,
                    tch.teacher_pic,
                    tm.letter_grade,
                    tm.credits_attempted,
                    tm.credits_earned
                FROM dbo.student_schedules AS ss
                JOIN dbo.sections AS sec
                  ON sec.id = ss.section_id
                 AND sec.school_year_id = ?
                JOIN dbo.courses AS c ON c.id = sec.course_id
                JOIN dbo.students AS s ON s.id = ss.student_id
                JOIN dbo.schools AS sch ON sch.id = COALESCE(sec.host_school_id, sec.school_id)
                LEFT JOIN dbo.terms AS t ON t.id = sec.term_id
                OUTER APPLY (
                    SELECT TOP (1) ee.entity_code
                    FROM dbo.cepi_eem_entities AS ee
                    WHERE ee.school_id = sch.id AND ee.active = 1
                    ORDER BY ee.id ASC
                ) AS eem
                OUTER APPLY (
                    SELECT TOP (1)
                        u.id AS user_id,
                        u.display_name,
                        COALESCE(
                            NULLIF(LTRIM(RTRIM(sp.pic)) COLLATE DATABASE_DEFAULT, N''),
                            NULLIF(LTRIM(RTRIM(u.state_staff_id)) COLLATE DATABASE_DEFAULT, N'')
                        ) AS teacher_pic
                    FROM dbo.section_teachers AS st
                    JOIN dbo.users AS u ON u.id = st.user_id
                    LEFT JOIN dbo.staff_profiles AS sp ON sp.user_id = u.id
                    WHERE st.section_id = sec.id
                      AND st.active = 1
                    ORDER BY CASE st.teacher_role WHEN N'primary' THEN 1 WHEN N'co_teacher' THEN 2 ELSE 3 END, st.id ASC
                ) AS tch
                OUTER APPLY (
                    SELECT TOP (1) m.letter_grade, m.credits_attempted, m.credits_earned
                    FROM dbo.term_marks AS m
                    WHERE m.student_id = ss.student_id
                      AND m.section_id = sec.id
                    ORDER BY CASE m.status WHEN N'approved' THEN 1 WHEN N'posted' THEN 2 ELSE 3 END,
                             m.updated_at DESC, m.id DESC
                ) AS tm
                OUTER APPLY (
                    SELECT TOP (1) e2.program_type, e2.cte_cip_code, e2.cte_psn
                    FROM dbo.student_cte_dual_enrollments AS e2
                    WHERE e2.student_id = ss.student_id
                      AND e2.school_year_id = ?
                      AND e2.course_id = c.id
                    ORDER BY e2.updated_at DESC, e2.id DESC
                ) AS scde
                WHERE s.merged_into_student_id IS NULL
                ORDER BY s.last_name ASC, s.first_name ASC, c.course_code ASC, sec.id ASC
                """;

        List<TsdlCourseRecord> records = new ArrayList<>();
        List<IndexedTarget> targets = new ArrayList<>();

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, year.id());
            ps.setLong(2, year.id());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long studentId = rs.getLong("student_id");
                    long sectionId = rs.getLong("section_id");
                    Long teacherUserId = getNullableLong(rs, "teacher_user_id");
                    String uic = trimToNull(rs.getString("student_uic"));
                    String pic = trimToNull(rs.getString("teacher_pic"));
                    String buildingCode = trimToNull(rs.getString("building_code"));
                    String scedCode = trimToNull(rs.getString("sced_code"));
                    String subjectArea = scedCode != null && scedCode.length() >= 2 && FIVE_DIGITS.matcher(scedCode).matches()
                            ? scedCode.substring(0, 2)
                            : null;
                    String localCourseId = rs.getString("course_code");
                    String localCourseTitle = rs.getString("course_title");
                    String gradeMark = trimToNull(rs.getString("letter_grade"));
                    String scheduleStatus = rs.getString("schedule_status");
                    String completionStatus = resolveTsdlCompletionStatus(scheduleStatus, gradeMark);

                    BigDecimal attempted = rs.getBigDecimal("credits_attempted");
                    if (attempted == null || attempted.compareTo(ZERO_DEC) == 0) {
                        BigDecimal courseCredits = rs.getBigDecimal("course_credits");
                        attempted = courseCredits != null ? courseCredits : ONE_FTE;
                    }
                    attempted = attempted.setScale(2, RoundingMode.HALF_UP);

                    BigDecimal earned = rs.getBigDecimal("credits_earned");
                    if (earned == null) {
                        earned = "CP".equals(completionStatus) ? attempted : ZERO_DEC;
                    }
                    earned = earned.setScale(2, RoundingMode.HALF_UP);
                    if (earned.compareTo(attempted) > 0) {
                        earned = attempted;
                    }

                    String deliveryMode = trimToNull(rs.getString("delivery_mode"));
                    String scdeProgramType = trimToNull(rs.getString("scde_program_type"));
                    boolean dualEnrollment = "dual_enrollment".equalsIgnoreCase(rs.getString("gpa_weight_tier"))
                            || "dual_enrollment".equalsIgnoreCase(deliveryMode)
                            || "early_middle_college".equalsIgnoreCase(deliveryMode)
                            || "dual_enrollment".equalsIgnoreCase(scdeProgramType)
                            || "early_middle_college".equalsIgnoreCase(scdeProgramType);
                    boolean virtualDelivery = (deliveryMode != null
                            && VIRTUAL_DELIVERY_MODES.contains(deliveryMode.toLowerCase(Locale.ROOT)))
                            || "section_21f_virtual".equalsIgnoreCase(scdeProgramType);
                    String cteCipCode = firstNonBlank(
                            trimToNull(rs.getString("course_cte_cip_code")),
                            trimToNull(rs.getString("scde_cte_cip_code")));
                    String ctePsn = firstNonBlank(
                            trimToNull(rs.getString("course_cte_psn")),
                            trimToNull(rs.getString("scde_cte_psn")));
                    boolean cte = cteCipCode != null
                            || ctePsn != null
                            || "cte".equalsIgnoreCase(scdeProgramType)
                            || (rs.getString("department") != null
                                    && rs.getString("department").toUpperCase(Locale.ROOT).contains("CTE"));
                    String termCode = trimToNull(rs.getString("term_code"));

                    records.add(new TsdlCourseRecord(
                            uic,
                            pic,
                            districtEem.code(),
                            buildingCode,
                            scedCode,
                            subjectArea,
                            localCourseId,
                            localCourseTitle,
                            completionStatus,
                            attempted,
                            earned,
                            gradeMark,
                            dualEnrollment,
                            virtualDelivery,
                            cte,
                            termCode,
                            cteCipCode,
                            ctePsn));

                    String studentLabel = formatName(rs.getString("first_name"), rs.getString("last_name"))
                            + " / " + localCourseId;
                    targets.add(new IndexedTarget(
                            "section", sectionId, studentLabel, "/scheduling/sections/" + sectionId,
                            studentId, teacherUserId, trimToNull(rs.getString("teacher_name"))));
                }
            }
        }

        TsdlSubmission submission = new TsdlSubmission(
                cepiSchoolYear,
                "Annual",
                districtEem.code(),
                submissionDate,
                records);

        CepiValidationReport report = validator.validateTsdl(submission, eemValidator);
        String xml = tsdlXmlGenerator.generateXml(submission);
        byte[] xmlBytes = xml.getBytes(StandardCharsets.UTF_8);
        String sha256 = sha256Hex(xmlBytes);
        List<CepiValidationIssue> xmlIssues = CepiXmlVerifier.verifyStructure(xmlBytes, CepiCollectionFamily.TSDL);
        boolean xmlVerified = xmlIssues.stream().noneMatch(i -> i.severity() == CepiSeverity.ERROR);

        List<IssueRow> issueRows = mapValidationIssues(report, xmlIssues, targets, districtEem.label());
        return new AssemblyResult(records.size(), xml, sha256, xmlVerified, List.of(), issueRows);
    }

    // ---- REP Live Assembler (rep, rep_fall, rep_eoy) ----------------------------------------------------

    private AssemblyResult assembleRep(
            Connection conn,
            SchoolYearInfo year,
            DistrictEemInfo districtEem,
            EemValidator eemValidator,
            String collectionType,
            String cepiSchoolYear,
            LocalDate submissionDate) throws SQLException {

        RepLoadedData loaded = loadRepRecords(conn, year, districtEem);
        String period = "rep_eoy".equals(collectionType) ? "EOY" : "Fall";

        RepSubmission submission = new RepSubmission(
                cepiSchoolYear,
                period,
                districtEem.code(),
                submissionDate,
                loaded.records());

        CepiValidationReport report = validator.validateRep(submission, eemValidator);
        String xml = repXmlGenerator.generateXml(submission);
        byte[] xmlBytes = xml.getBytes(StandardCharsets.UTF_8);
        String sha256 = sha256Hex(xmlBytes);
        List<CepiValidationIssue> xmlIssues = CepiXmlVerifier.verifyStructure(xmlBytes, CepiCollectionFamily.REP);
        boolean xmlVerified = xmlIssues.stream().noneMatch(i -> i.severity() == CepiSeverity.ERROR);

        List<IssueRow> issueRows = mapValidationIssues(report, xmlIssues, loaded.targets(), districtEem.label());
        issueRows.addAll(loaded.extraIssues());
        return new AssemblyResult(loaded.records().size(), xml, sha256, xmlVerified, List.of(), issueRows);
    }

    private RepLoadedData loadRepRecords(
            Connection conn,
            SchoolYearInfo year,
            DistrictEemInfo districtEem) throws SQLException {
        String sql = """
                SELECT
                    ra.id AS assignment_id,
                    ra.user_id,
                    u.display_name,
                    COALESCE(
                        NULLIF(LTRIM(RTRIM(sp.pic)) COLLATE DATABASE_DEFAULT, N''),
                        NULLIF(LTRIM(RTRIM(u.state_staff_id)) COLLATE DATABASE_DEFAULT, N'')
                    ) AS staff_pic,
                    sp.legal_first_name,
                    sp.legal_middle_name,
                    sp.legal_last_name,
                    sp.legal_name_suffix,
                    sp.birth_date,
                    ra.rep_assignment_code,
                    ra.rep_field_code,
                    ra.grade_span,
                    ra.fte,
                    COALESCE(
                        NULLIF(LTRIM(RTRIM(eem.entity_code)) COLLATE DATABASE_DEFAULT, N''),
                        NULLIF(LTRIM(RTRIM(sch.state_school_code)) COLLATE DATABASE_DEFAULT, N'')
                    ) AS building_code,
                    cred.status AS credential_status,
                    cred.credential_number,
                    cred.endorsements_json
                FROM dbo.staff_rep_assignments AS ra
                JOIN dbo.users AS u ON u.id = ra.user_id
                LEFT JOIN dbo.staff_profiles AS sp ON sp.user_id = u.id
                JOIN dbo.schools AS sch ON sch.id = ra.school_id
                OUTER APPLY (
                    SELECT TOP (1) ee.entity_code
                    FROM dbo.cepi_eem_entities AS ee
                    WHERE ee.school_id = sch.id AND ee.active = 1
                    ORDER BY ee.id ASC
                ) AS eem
                OUTER APPLY (
                    SELECT TOP (1) sc.status, sc.credential_number, sc.endorsements_json
                    FROM dbo.staff_credentials AS sc
                    WHERE sc.user_id = u.id
                    ORDER BY CASE sc.status COLLATE DATABASE_DEFAULT
                                 WHEN N'active' THEN 1
                                 WHEN N'pending_renewal' THEN 2
                                 WHEN N'expired' THEN 3
                                 ELSE 4
                             END,
                             sc.expires_on DESC,
                             sc.id DESC
                ) AS cred
                WHERE ra.school_year_id = ?
                  AND ra.active = 1
                ORDER BY COALESCE(sp.legal_last_name COLLATE DATABASE_DEFAULT, u.display_name COLLATE DATABASE_DEFAULT) ASC,
                         ra.id ASC
                """;

        List<RepStaffRecord> records = new ArrayList<>();
        List<IndexedTarget> targets = new ArrayList<>();
        List<IssueRow> extraIssues = new ArrayList<>();

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, year.id());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long userId = rs.getLong("user_id");
                    String displayName = rs.getString("display_name");
                    String firstName = trimToNull(rs.getString("legal_first_name"));
                    String lastName = trimToNull(rs.getString("legal_last_name"));
                    if (firstName == null || lastName == null) {
                        String[] parts = splitDisplayName(displayName);
                        if (firstName == null) {
                            firstName = parts[0];
                        }
                        if (lastName == null) {
                            lastName = parts[1];
                        }
                    }

                    String pic = trimToNull(rs.getString("staff_pic"));
                    String buildingCode = trimToNull(rs.getString("building_code"));
                    String assignmentCode = trimToNull(rs.getString("rep_assignment_code"));
                    String fieldCode = trimToNull(rs.getString("rep_field_code"));
                    String gradeSpan = trimToNull(rs.getString("grade_span"));
                    BigDecimal fte = rs.getBigDecimal("fte");
                    fte = fte == null ? ONE_FTE : fte.setScale(2, RoundingMode.HALF_UP);

                    String credStatus = mapRepCredentialStatus(rs.getString("credential_status"));
                    String certNumber = trimToNull(rs.getString("credential_number"));
                    String endorsementsJson = rs.getString("endorsements_json");

                    records.add(new RepStaffRecord(
                            pic,
                            firstName,
                            trimToNull(rs.getString("legal_middle_name")),
                            lastName,
                            trimToNull(rs.getString("legal_name_suffix")),
                            toLocalDate(rs.getDate("birth_date")),
                            districtEem.code(),
                            buildingCode,
                            assignmentCode,
                            fte,
                            credStatus,
                            certNumber,
                            fieldCode,
                            gradeSpan,
                            null,
                            null));

                    String label = formatName(firstName, lastName)
                            + (pic != null ? " (PIC " + pic + ")" : " (No PIC)");
                    targets.add(new IndexedTarget("staff", userId, label, "/staff/" + userId));

                    // P1-08: Validate strict 6-digit Michigan PIC format for REP.
                    if (pic != null && !SIX_DIGITS.matcher(pic).matches()) {
                        extraIssues.add(new IssueRow(
                                "error",
                                "REP_INVALID_PIC_LENGTH",
                                "staff",
                                userId,
                                truncate(label, 160),
                                "Michigan REP PIC must be exactly 6 numeric digits (found length " + pic.length() + ").",
                                "/staff/" + userId));
                    }

                    // P1-08: Endorsement matching where staff_credentials exist.
                    if (fieldCode != null && endorsementsJson != null && !endorsementsJson.isBlank()) {
                        if (!hasMatchingEndorsement(endorsementsJson, fieldCode)) {
                            extraIssues.add(new IssueRow(
                                    "warning",
                                    "REP_ENDORSEMENT_MISMATCH",
                                    "staff",
                                    userId,
                                    truncate(label, 160),
                                    "Assigned REP field code '" + fieldCode
                                            + "' does not match educator endorsements on file in staff_credentials.",
                                    "/staff/" + userId));
                        }
                    }
                }
            }
        }
        return new RepLoadedData(records, targets, extraIssues);
    }

    // ---- CTEIS Live Assembler (P0-12: MDE OCTE CTEIS) ---------------------------------------------------

    private AssemblyResult assembleCteis(
            Connection conn,
            SchoolYearInfo year,
            DistrictEemInfo districtEem,
            EemValidator eemValidator,
            String cepiSchoolYear,
            LocalDate submissionDate) throws SQLException {

        CteisLoadedData loaded = loadCteisRecords(conn, year, districtEem);
        CteisSubmission submission = new CteisSubmission(
                cepiSchoolYear,
                districtEem.code(),
                submissionDate,
                loaded.records());

        CepiValidationReport report = validator.validateCteis(submission, eemValidator);
        String xml = cteisExporter.generateXml(submission);
        byte[] xmlBytes = xml.getBytes(StandardCharsets.UTF_8);
        String sha256 = sha256Hex(xmlBytes);
        List<CepiValidationIssue> xmlIssues = CepiXmlVerifier.verifyStructure(xmlBytes, CepiCollectionFamily.CTEIS);
        boolean xmlVerified = xmlIssues.stream().noneMatch(i -> i.severity() == CepiSeverity.ERROR);

        List<IssueRow> issueRows = mapValidationIssues(report, xmlIssues, loaded.targets(), districtEem.label());
        return new AssemblyResult(loaded.records().size(), xml, sha256, xmlVerified, List.of(), issueRows);
    }

    // ---- Early Roster Live Assembler (V083 / SY 2026-27) ------------------------------------------------

    private AssemblyResult assembleEarlyRoster(
            Connection conn,
            SchoolYearInfo year,
            DistrictEemInfo districtEem,
            EemValidator eemValidator,
            String cepiSchoolYear) throws SQLException {

        // Privacy-strict query: ONLY core Early Roster demographics & enrollment date;
        // zero household income, confidential narratives, or Tier-3 ciphertext.
        String sql = """
                SELECT
                    s.id AS student_id,
                    s.sis_id,
                    COALESCE(
                        NULLIF(LTRIM(RTRIM(s.state_student_id)) COLLATE DATABASE_DEFAULT, N''),
                        NULLIF(LTRIM(RTRIM(s.uic)) COLLATE DATABASE_DEFAULT, N'')
                    ) AS resolved_uic,
                    s.last_name,
                    s.first_name,
                    s.birth_date,
                    COALESCE(e.grade_level COLLATE DATABASE_DEFAULT, s.grade_level COLLATE DATABASE_DEFAULT) AS grade_level,
                    COALESCE(
                        NULLIF(LTRIM(RTRIM(eem.entity_code)) COLLATE DATABASE_DEFAULT, N''),
                        NULLIF(LTRIM(RTRIM(sch.state_school_code)) COLLATE DATABASE_DEFAULT, N'')
                    ) AS building_code,
                    e.start_date AS enrollment_date
                FROM dbo.students AS s
                LEFT JOIN dbo.enrollments AS e
                  ON e.student_id = s.id
                 AND (e.school_year_id = ? OR e.school_year_id IS NULL)
                JOIN dbo.schools AS sch
                  ON sch.id = COALESCE(e.school_id, s.school_id)
                OUTER APPLY (
                    SELECT TOP (1) ee.entity_code
                    FROM dbo.cepi_eem_entities AS ee
                    WHERE ee.school_id = sch.id AND ee.active = 1
                    ORDER BY ee.id ASC
                ) AS eem
                WHERE s.merged_into_student_id IS NULL
                  AND (
                      e.id IS NOT NULL
                      OR s.status COLLATE DATABASE_DEFAULT = N'active'
                  )
                ORDER BY s.last_name ASC, s.first_name ASC, s.id ASC, e.is_primary DESC, e.id ASC
                """;

        List<EarlyRosterStudentRecord> records = new ArrayList<>();
        List<IndexedTarget> targets = new ArrayList<>();
        List<CepiValidationIssue> validationIssues = new ArrayList<>();
        Map<Long, SnapshotRow> snapshotsByStudent = new LinkedHashMap<>();
        Set<Long> seenStudents = new HashSet<>();

        if (districtEem.code() == null || !FIVE_DIGITS.matcher(districtEem.code()).matches()) {
            validationIssues.add(CepiValidationIssue.error(
                    "EARLY_ROSTER_INVALID_DISTRICT_CODE", "submission", "submittingEntityCode",
                    "Submitting district EEM code must be exactly 5 digits."));
        } else if (eemValidator != null) {
            validationIssues.addAll(eemValidator.validateDistrict(
                    districtEem.code(), "submission", "submittingEntityCode"));
        }

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, year.id());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long studentId = rs.getLong("student_id");
                    if (!seenStudents.add(studentId)) {
                        continue;
                    }
                    String localId = rs.getString("sis_id");
                    String uic = trimToNull(rs.getString("resolved_uic"));
                    String lastName = trimToNull(rs.getString("last_name"));
                    String firstName = trimToNull(rs.getString("first_name"));
                    LocalDate dob = toLocalDate(rs.getDate("birth_date"));
                    String gradeCode = normalizeGradeCode(rs.getString("grade_level"));
                    String buildingCode = trimToNull(rs.getString("building_code"));
                    LocalDate enrollmentDate = toLocalDate(rs.getDate("enrollment_date"));
                    if (enrollmentDate == null) {
                        enrollmentDate = year.startsOn();
                    }

                    int idx = records.size();
                    String path = "students[" + idx + "]";
                    if (uic == null || !TEN_DIGITS.matcher(uic).matches()) {
                        validationIssues.add(CepiValidationIssue.error(
                                "EARLY_ROSTER_INVALID_UIC", path, "uic",
                                "Michigan Early Roster requires a valid 10-digit numeric UIC."));
                    }
                    if (lastName == null) {
                        validationIssues.add(CepiValidationIssue.error(
                                "EARLY_ROSTER_REQUIRED_FIELD", path, "lastName",
                                "Student legal last name is required."));
                    }
                    if (firstName == null) {
                        validationIssues.add(CepiValidationIssue.error(
                                "EARLY_ROSTER_REQUIRED_FIELD", path, "firstName",
                                "Student legal first name is required."));
                    }
                    if (dob == null) {
                        validationIssues.add(CepiValidationIssue.error(
                                "EARLY_ROSTER_REQUIRED_FIELD", path, "birthDate",
                                "Student birth date is required."));
                    }
                    if (enrollmentDate == null) {
                        validationIssues.add(CepiValidationIssue.error(
                                "EARLY_ROSTER_REQUIRED_FIELD", path, "enrollmentDate",
                                "Student enrollment date is required."));
                    }
                    if (!CepiGradeCodes.isValid(gradeCode)) {
                        validationIssues.add(CepiValidationIssue.error(
                                "EARLY_ROSTER_INVALID_GRADE", path, "gradeLevel",
                                "Invalid Michigan CEPI grade code: '" + gradeCode + "'."));
                    }
                    if (buildingCode == null || !FIVE_DIGITS.matcher(buildingCode).matches()) {
                        validationIssues.add(CepiValidationIssue.error(
                                "EARLY_ROSTER_INVALID_BUILDING_CODE", path, "buildingCode",
                                "Building EEM code must be exactly 5 digits."));
                    } else if (eemValidator != null && districtEem.code() != null
                            && FIVE_DIGITS.matcher(districtEem.code()).matches()) {
                        validationIssues.addAll(eemValidator.validateBuilding(
                                districtEem.code(), buildingCode, gradeCode, path));
                    }

                    records.add(new EarlyRosterStudentRecord(
                            uic,
                            localId,
                            lastName,
                            firstName,
                            dob,
                            gradeCode,
                            buildingCode,
                            enrollmentDate));
                    String label = formatName(firstName, lastName) + " (" + localId + ")";
                    targets.add(new IndexedTarget("student", studentId, label, "/students/" + studentId));
                    snapshotsByStudent.put(studentId, new SnapshotRow(
                            studentId,
                            uic,
                            buildingCode,
                            gradeCode,
                            ONE_FTE,
                            null,
                            false,
                            false,
                            false,
                            false,
                            buildStudentSnapshotJson(gradeCode, buildingCode, ONE_FTE, null,
                                    false, false, false, false)));
                }
            }
        }

        if (records.isEmpty()) {
            validationIssues.add(CepiValidationIssue.warning(
                    "EARLY_ROSTER_EMPTY_SUBMISSION", "submission", "students",
                    "Early Roster submission contains zero student records."));
        }

        EarlyRosterSubmission submission = new EarlyRosterSubmission(districtEem.code(), cepiSchoolYear, records);
        String xml = EarlyRosterXmlGenerator.generate(submission);
        byte[] xmlBytes = xml.getBytes(StandardCharsets.UTF_8);
        String sha256 = sha256Hex(xmlBytes);
        List<CepiValidationIssue> xmlIssues =
                CepiXmlVerifier.verifyStructure(xmlBytes, CepiCollectionFamily.EARLY_ROSTER);
        boolean xmlVerified = xmlIssues.stream().noneMatch(i -> i.severity() == CepiSeverity.ERROR);

        CepiValidationReport report = CepiValidationReport.of(validationIssues);
        List<IssueRow> issueRows = mapValidationIssues(report, xmlIssues, targets, districtEem.label());
        return new AssemblyResult(
                records.size(),
                xml,
                sha256,
                xmlVerified,
                new ArrayList<>(snapshotsByStudent.values()),
                issueRows);
    }

    // ---- GAD (Graduation & Dropout) Live Assembler (V083 / SY 2026-27) ----------------------------------

    private AssemblyResult assembleGad(
            Connection conn,
            SchoolYearInfo year,
            DistrictEemInfo districtEem,
            EemValidator eemValidator,
            String cepiSchoolYear) throws SQLException {

        List<CepiGadCohortService.GadAssembledRow> assembledRows =
                gadCohortService.loadAssembledGadRows(conn, year.id());
        List<GadCohortRecord> records = new ArrayList<>(assembledRows.size());
        List<IndexedTarget> targets = new ArrayList<>(assembledRows.size());
        List<CepiValidationIssue> validationIssues = new ArrayList<>();
        Map<Long, SnapshotRow> snapshotsByStudent = new LinkedHashMap<>();

        if (districtEem.code() == null || !FIVE_DIGITS.matcher(districtEem.code()).matches()) {
            validationIssues.add(CepiValidationIssue.error(
                    "GAD_INVALID_DISTRICT_CODE", "submission", "submittingEntityCode",
                    "Submitting district EEM code must be exactly 5 digits."));
        } else if (eemValidator != null) {
            validationIssues.addAll(eemValidator.validateDistrict(
                    districtEem.code(), "submission", "submittingEntityCode"));
        }

        for (int i = 0; i < assembledRows.size(); i++) {
            CepiGadCohortService.GadAssembledRow row = assembledRows.get(i);
            GadCohortRecord rec = row.record();
            String path = "records[" + i + "]";

            if (rec.uic() == null || !TEN_DIGITS.matcher(rec.uic()).matches()) {
                validationIssues.add(CepiValidationIssue.error(
                        "GAD_INVALID_UIC", path, "uic",
                        "Michigan GAD cohort record requires a valid 10-digit numeric UIC."));
            }
            if (rec.buildingCode() == null || !FIVE_DIGITS.matcher(rec.buildingCode()).matches()) {
                validationIssues.add(CepiValidationIssue.error(
                        "GAD_INVALID_BUILDING_CODE", path, "buildingCode",
                        "Building EEM code must be exactly 5 digits."));
            } else if (eemValidator != null && districtEem.code() != null
                    && FIVE_DIGITS.matcher(districtEem.code()).matches()) {
                validationIssues.addAll(eemValidator.validateBuilding(
                        districtEem.code(), rec.buildingCode(), row.gradeCode(), path));
            }
            if (rec.cohortYear() < 1990 || rec.cohortYear() > 2100) {
                validationIssues.add(CepiValidationIssue.error(
                        "GAD_INVALID_COHORT_YEAR", path, "cohortYear",
                        "Cohort year must be between 1990 and 2100."));
            }
            if (!GadExitStatusCodes.isValid(rec.exitStatusCode())) {
                validationIssues.add(CepiValidationIssue.error(
                        "GAD_INVALID_EXIT_STATUS", path, "exitStatusCode",
                        "Invalid Michigan CEPI GAD exit status code: '" + rec.exitStatusCode() + "'."));
            }
            if (rec.outcome() == null || !CepiCompletenessModels.VALID_GAD_OUTCOMES.contains(rec.outcome())) {
                validationIssues.add(CepiValidationIssue.error(
                        "GAD_INVALID_OUTCOME", path, "outcome",
                        "Unsupported GAD cohort outcome: '" + rec.outcome() + "'."));
            } else if ((CepiCompletenessModels.GAD_OUTCOME_TRANSFER_VERIFIED.equals(rec.outcome())
                    || CepiCompletenessModels.GAD_OUTCOME_EXEMPT.equals(rec.outcome()))
                    && (!row.verified() || row.transferEvidenceRef() == null)) {
                validationIssues.add(CepiValidationIssue.warning(
                        "GAD_UNVERIFIED_TRANSFER_OR_EXEMPT", path, "outcome",
                        "Transfer or exemption outcome requires supporting documentation and auditor verification."));
            }

            records.add(rec);
            targets.add(new IndexedTarget(
                    "student", row.studentId(), row.studentLabel(), "/state-reporting/cepi/gad"));
            snapshotsByStudent.putIfAbsent(row.studentId(), new SnapshotRow(
                    row.studentId(),
                    rec.uic(),
                    rec.buildingCode(),
                    row.gradeCode(),
                    ONE_FTE,
                    rec.exitStatusCode(),
                    false,
                    false,
                    false,
                    false,
                    buildStudentSnapshotJson(row.gradeCode(), rec.buildingCode(), ONE_FTE,
                            rec.exitStatusCode(), false, false, false, false)));
        }

        if (records.isEmpty()) {
            validationIssues.add(CepiValidationIssue.warning(
                    "GAD_EMPTY_SUBMISSION", "submission", "records",
                    "GAD submission contains zero cohort records; sync high-school cohorts first."));
        }

        GadSubmission submission = new GadSubmission(districtEem.code(), cepiSchoolYear, records);
        String xml = GadXmlGenerator.generate(submission);
        byte[] xmlBytes = xml.getBytes(StandardCharsets.UTF_8);
        String sha256 = sha256Hex(xmlBytes);
        List<CepiValidationIssue> xmlIssues =
                CepiXmlVerifier.verifyStructure(xmlBytes, CepiCollectionFamily.GAD);
        boolean xmlVerified = xmlIssues.stream().noneMatch(i -> i.severity() == CepiSeverity.ERROR);

        CepiValidationReport report = CepiValidationReport.of(validationIssues);
        List<IssueRow> issueRows = mapValidationIssues(report, xmlIssues, targets, districtEem.label());
        return new AssemblyResult(
                records.size(),
                xml,
                sha256,
                xmlVerified,
                new ArrayList<>(snapshotsByStudent.values()),
                issueRows);
    }

    private CteisLoadedData loadCteisRecords(
            Connection conn,
            SchoolYearInfo year,
            DistrictEemInfo districtEem) throws SQLException {
        String sql = """
                SELECT
                    ss.student_id,
                    s.first_name,
                    s.last_name,
                    COALESCE(
                        NULLIF(LTRIM(RTRIM(s.state_student_id)) COLLATE DATABASE_DEFAULT, N''),
                        NULLIF(LTRIM(RTRIM(s.uic)) COLLATE DATABASE_DEFAULT, N'')
                    ) AS student_uic,
                    sec.id AS section_id,
                    c.course_code,
                    c.title AS course_title,
                    c.sced_code,
                    c.credits AS course_credits,
                    COALESCE(
                        NULLIF(LTRIM(RTRIM(c.cte_cip_code)) COLLATE DATABASE_DEFAULT, N''),
                        NULLIF(LTRIM(RTRIM(scde.cte_cip_code)) COLLATE DATABASE_DEFAULT, N'')
                    ) AS resolved_cip_code,
                    COALESCE(
                        NULLIF(LTRIM(RTRIM(c.cte_psn)) COLLATE DATABASE_DEFAULT, N''),
                        NULLIF(LTRIM(RTRIM(scde.cte_psn)) COLLATE DATABASE_DEFAULT, N'')
                    ) AS resolved_psn,
                    scde.cte_status,
                    COALESCE(
                        NULLIF(LTRIM(RTRIM(t.code)) COLLATE DATABASE_DEFAULT, N''),
                        NULLIF(LTRIM(RTRIM(t.name)) COLLATE DATABASE_DEFAULT, N'')
                    ) AS term_code,
                    COALESCE(
                        NULLIF(LTRIM(RTRIM(eem.entity_code)) COLLATE DATABASE_DEFAULT, N''),
                        NULLIF(LTRIM(RTRIM(sch.state_school_code)) COLLATE DATABASE_DEFAULT, N'')
                    ) AS building_code,
                    ss.status AS schedule_status,
                    tch.user_id AS teacher_user_id,
                    tch.display_name AS teacher_name,
                    tch.teacher_pic,
                    tm.letter_grade,
                    tm.credits_earned
                FROM dbo.student_schedules AS ss
                JOIN dbo.sections AS sec
                  ON sec.id = ss.section_id
                 AND sec.school_year_id = ?
                JOIN dbo.courses AS c ON c.id = sec.course_id
                JOIN dbo.students AS s ON s.id = ss.student_id
                JOIN dbo.schools AS sch ON sch.id = COALESCE(sec.host_school_id, sec.school_id)
                LEFT JOIN dbo.terms AS t ON t.id = sec.term_id
                OUTER APPLY (
                    SELECT TOP (1) ee.entity_code
                    FROM dbo.cepi_eem_entities AS ee
                    WHERE ee.school_id = sch.id AND ee.active = 1
                    ORDER BY ee.id ASC
                ) AS eem
                OUTER APPLY (
                    SELECT TOP (1)
                        u.id AS user_id,
                        u.display_name,
                        COALESCE(
                            NULLIF(LTRIM(RTRIM(sp.pic)) COLLATE DATABASE_DEFAULT, N''),
                            NULLIF(LTRIM(RTRIM(u.state_staff_id)) COLLATE DATABASE_DEFAULT, N'')
                        ) AS teacher_pic
                    FROM dbo.section_teachers AS st
                    JOIN dbo.users AS u ON u.id = st.user_id
                    LEFT JOIN dbo.staff_profiles AS sp ON sp.user_id = u.id
                    WHERE st.section_id = sec.id
                      AND st.active = 1
                    ORDER BY CASE st.teacher_role WHEN N'primary' THEN 1 WHEN N'co_teacher' THEN 2 ELSE 3 END, st.id ASC
                ) AS tch
                OUTER APPLY (
                    SELECT TOP (1) m.letter_grade, m.credits_earned
                    FROM dbo.term_marks AS m
                    WHERE m.student_id = ss.student_id
                      AND m.section_id = sec.id
                    ORDER BY CASE m.status WHEN N'approved' THEN 1 WHEN N'posted' THEN 2 ELSE 3 END,
                             m.updated_at DESC, m.id DESC
                ) AS tm
                OUTER APPLY (
                    SELECT TOP (1) e2.cte_cip_code, e2.cte_psn, e2.cte_status
                    FROM dbo.student_cte_dual_enrollments AS e2
                    WHERE e2.student_id = ss.student_id
                      AND e2.school_year_id = ?
                      AND e2.course_id = c.id
                      AND e2.program_type COLLATE DATABASE_DEFAULT = N'cte'
                    ORDER BY e2.updated_at DESC, e2.id DESC
                ) AS scde
                WHERE s.merged_into_student_id IS NULL
                  AND (
                      NULLIF(LTRIM(RTRIM(c.cte_cip_code)) COLLATE DATABASE_DEFAULT, N'') IS NOT NULL
                      OR NULLIF(LTRIM(RTRIM(c.cte_psn)) COLLATE DATABASE_DEFAULT, N'') IS NOT NULL
                      OR NULLIF(LTRIM(RTRIM(scde.cte_cip_code)) COLLATE DATABASE_DEFAULT, N'') IS NOT NULL
                      OR NULLIF(LTRIM(RTRIM(scde.cte_psn)) COLLATE DATABASE_DEFAULT, N'') IS NOT NULL
                  )
                ORDER BY s.last_name ASC, s.first_name ASC, c.course_code ASC, sec.id ASC
                """;

        List<CteisRecord> records = new ArrayList<>();
        List<IndexedTarget> targets = new ArrayList<>();

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, year.id());
            ps.setLong(2, year.id());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long studentId = rs.getLong("student_id");
                    long sectionId = rs.getLong("section_id");
                    Long teacherUserId = getNullableLong(rs, "teacher_user_id");
                    String localCourseId = rs.getString("course_code");
                    String gradeMark = trimToNull(rs.getString("letter_grade"));
                    String completionStatus = resolveTsdlCompletionStatus(rs.getString("schedule_status"), gradeMark);
                    BigDecimal earned = rs.getBigDecimal("credits_earned");
                    if (earned == null) {
                        BigDecimal courseCredits = rs.getBigDecimal("course_credits");
                        earned = "CP".equals(completionStatus) && courseCredits != null ? courseCredits : ZERO_DEC;
                    }
                    earned = earned.setScale(2, RoundingMode.HALF_UP);

                    records.add(new CteisRecord(
                            trimToNull(rs.getString("student_uic")),
                            trimToNull(rs.getString("teacher_pic")),
                            districtEem.code(),
                            trimToNull(rs.getString("building_code")),
                            trimToNull(rs.getString("resolved_cip_code")),
                            trimToNull(rs.getString("resolved_psn")),
                            trimToNull(rs.getString("cte_status")),
                            localCourseId,
                            rs.getString("course_title"),
                            trimToNull(rs.getString("sced_code")),
                            completionStatus,
                            earned,
                            gradeMark,
                            trimToNull(rs.getString("term_code"))));

                    String label = formatName(rs.getString("first_name"), rs.getString("last_name"))
                            + " / " + localCourseId;
                    targets.add(new IndexedTarget(
                            "section", sectionId, label, "/scheduling/sections/" + sectionId,
                            studentId, teacherUserId, trimToNull(rs.getString("teacher_name"))));
                }
            }
        }
        return new CteisLoadedData(records, targets);
    }

    // ---- Validation Issue Mapping & Fix Deep Links ------------------------------------------------------

    private List<IssueRow> mapValidationIssues(
            CepiValidationReport report,
            List<CepiValidationIssue> xmlIssues,
            List<IndexedTarget> targets,
            String districtLabel) {
        List<IssueRow> rows = new ArrayList<>();
        List<CepiValidationIssue> all = new ArrayList<>(report.errors().size() + report.warnings().size() + xmlIssues.size());
        all.addAll(report.errors());
        all.addAll(report.warnings());
        all.addAll(xmlIssues);

        for (CepiValidationIssue issue : all) {
            String severity = issue.severity() == CepiSeverity.ERROR ? "error" : "warning";
            String ruleCode = truncate(issue.code(), 48);
            String message = truncate(issue.message(), 500);

            String entityKind = "district";
            Long entityId = null;
            String entityLabel = districtLabel;
            String fixHref = "/state-reporting/cepi?tab=eem";

            Matcher m = INDEXED_PATH.matcher(issue.recordPath());
            if (m.matches()) {
                int idx = Integer.parseInt(m.group(2));
                if (idx >= 0 && idx < targets.size()) {
                    IndexedTarget target = targets.get(idx);
                    entityKind = target.entityKind();
                    entityId = target.entityId();
                    entityLabel = target.entityLabel();
                    fixHref = resolveFixHref(target, issue);
                    if ("section".equals(target.entityKind())) {
                        if ("uic".equalsIgnoreCase(issue.field()) && target.relatedStudentId() != null) {
                            entityKind = "student";
                            entityId = target.relatedStudentId();
                            fixHref = "/students/" + target.relatedStudentId();
                        } else if ("pic".equalsIgnoreCase(issue.field()) && target.relatedStaffUserId() != null) {
                            entityKind = "staff";
                            entityId = target.relatedStaffUserId();
                            if (target.relatedStaffName() != null) {
                                entityLabel = target.relatedStaffName();
                            }
                            fixHref = "/staff/" + target.relatedStaffUserId();
                        }
                    }
                }
            } else if ("submission".equals(issue.recordPath())) {
                if ("submittingEntityCode".equalsIgnoreCase(issue.field())) {
                    fixHref = "/state-reporting/cepi?tab=eem";
                } else {
                    fixHref = "/state-reporting/cepi";
                }
            }

            rows.add(new IssueRow(
                    severity,
                    ruleCode,
                    entityKind,
                    entityId,
                    truncate(entityLabel, 160),
                    message,
                    truncate(fixHref, 240)));
        }
        return rows;
    }

    private static String resolveFixHref(IndexedTarget target, CepiValidationIssue issue) {
        String code = issue.code();
        if (code.startsWith("EEM_") || code.contains("BUILDING_CODE") || code.contains("DISTRICT_CODE")) {
            return "/state-reporting/cepi?tab=eem";
        }
        if ("MSDS_INVALID_UIC".equals(code)
                || "EARLY_ROSTER_INVALID_UIC".equals(code)
                || "GAD_INVALID_UIC".equals(code)) {
            return target.entityId() != null ? "/students/" + target.entityId() : "/state-reporting/cepi?tab=uic";
        }
        return target.defaultFixHref();
    }

    // ---- Run Persistence & Detail Loading ---------------------------------------------------------------

    private long insertCollectionRun(
            Connection conn,
            long schoolYearId,
            String collectionType,
            String districtEemCode,
            AssemblyResult assembly,
            long actorUserId,
            String notes) throws SQLException {
        int errorCount = (int) assembly.issues().stream().filter(i -> "error".equals(i.severity())).count();
        int warningCount = (int) assembly.issues().stream().filter(i -> "warning".equals(i.severity())).count();
        String status = (errorCount == 0 && assembly.xmlVerified()) ? "validated" : "draft";

        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.cepi_collection_runs
                    (school_year_id, collection_type, schema_version, status, district_eem_code,
                     record_count, error_count, warning_count,
                     xml_payload, xml_sha256_hex, xml_verified,
                     generated_by_user_id, notes)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, schoolYearId);
            ps.setString(2, collectionType);
            ps.setString(3, CepiCompletenessModels.SCHEMA_VERSION_2026_2027);
            ps.setString(4, status);
            ps.setString(5, truncate(districtEemCode == null ? "" : districtEemCode, 10));
            ps.setInt(6, assembly.recordCount());
            ps.setInt(7, errorCount);
            ps.setInt(8, warningCount);
            ps.setString(9, assembly.xmlPayload());
            ps.setString(10, assembly.xmlSha256Hex());
            ps.setBoolean(11, assembly.xmlVerified());
            ps.setLong(12, actorUserId);
            if (notes == null) {
                ps.setNull(13, Types.NVARCHAR);
            } else {
                ps.setString(13, notes);
            }
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new IllegalStateException("Failed to obtain generated CEPI run ID.");
                }
                return keys.getLong(1);
            }
        }
    }

    private void insertStudentSnapshots(Connection conn, long runId, List<SnapshotRow> snapshots) throws SQLException {
        if (snapshots.isEmpty()) {
            return;
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.cepi_collection_student_snapshots
                    (run_id, student_id, uic, building_eem_code, grade_code, fte_claimed,
                     exit_status_code, econ_disadv, sped_flag, el_flag, homeless_flag, snapshot_json)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            for (SnapshotRow snap : snapshots) {
                ps.setLong(1, runId);
                ps.setLong(2, snap.studentId());
                setNullableString(ps, 3, truncate(snap.uic(), 20));
                setNullableString(ps, 4, truncate(snap.buildingEemCode(), 10));
                setNullableString(ps, 5, truncate(snap.gradeCode(), 10));
                ps.setBigDecimal(6, snap.fteClaimed());
                setNullableString(ps, 7, truncate(snap.exitStatusCode(), 10));
                ps.setBoolean(8, snap.econDisadv());
                ps.setBoolean(9, snap.spedFlag());
                ps.setBoolean(10, snap.elFlag());
                ps.setBoolean(11, snap.homelessFlag());
                ps.setString(12, snap.snapshotJson());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private void insertValidationIssues(Connection conn, long runId, List<IssueRow> issues) throws SQLException {
        if (issues.isEmpty()) {
            return;
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.cepi_validation_issues
                    (run_id, severity, rule_code, entity_kind, entity_id, entity_label, message, fix_href)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            for (IssueRow issue : issues) {
                ps.setLong(1, runId);
                ps.setString(2, issue.severity());
                ps.setString(3, issue.ruleCode());
                ps.setString(4, issue.entityKind());
                if (issue.entityId() == null) {
                    ps.setNull(5, Types.BIGINT);
                } else {
                    ps.setLong(5, issue.entityId());
                }
                ps.setString(6, issue.entityLabel());
                ps.setString(7, issue.message());
                setNullableString(ps, 8, issue.fixHref());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private CollectionRunDetail loadRunDetailInternal(Connection conn, long runId) throws SQLException {
        CollectionRunSummary summary = loadRunSummaryInternal(conn, runId);
        if (summary == null) {
            return null;
        }
        List<ValidationIssueView> issues = listValidationIssues(conn, runId);
        PriorRunDiffSummary diff = computePriorRunDiff(conn, summary);
        return new CollectionRunDetail(summary, issues, diff);
    }

    private CollectionRunSummary loadRunSummaryInternal(Connection conn, long runId) throws SQLException {
        String sql = """
                SELECT r.id, r.school_year_id, sy.name AS school_year_name, r.collection_type, r.status,
                       r.district_eem_code, r.record_count, r.error_count, r.warning_count,
                       (SELECT COUNT(*) FROM dbo.cepi_validation_issues AS vi
                         WHERE vi.run_id = r.id AND vi.resolved = 0
                           AND vi.severity COLLATE DATABASE_DEFAULT = N'error') AS open_error_count,
                       (SELECT COUNT(*) FROM dbo.cepi_validation_issues AS vi
                         WHERE vi.run_id = r.id AND vi.resolved = 0
                           AND vi.severity COLLATE DATABASE_DEFAULT = N'warning') AS open_warning_count,
                       r.xml_sha256_hex, r.xml_verified,
                       gu.display_name AS generated_by_name, r.generated_at,
                       cu.display_name AS certified_by_name, r.certified_at, r.notes
                FROM dbo.cepi_collection_runs AS r
                JOIN dbo.school_years AS sy ON sy.id = r.school_year_id
                LEFT JOIN dbo.users AS gu ON gu.id = r.generated_by_user_id
                LEFT JOIN dbo.users AS cu ON cu.id = r.certified_by_user_id
                WHERE r.id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapRunSummary(rs) : null;
            }
        }
    }

    private List<CollectionRunSummary> listRecentRuns(Connection conn, int limit) throws SQLException {
        String sql = """
                SELECT TOP (?) r.id, r.school_year_id, sy.name AS school_year_name, r.collection_type, r.status,
                       r.district_eem_code, r.record_count, r.error_count, r.warning_count,
                       (SELECT COUNT(*) FROM dbo.cepi_validation_issues AS vi
                         WHERE vi.run_id = r.id AND vi.resolved = 0
                           AND vi.severity COLLATE DATABASE_DEFAULT = N'error') AS open_error_count,
                       (SELECT COUNT(*) FROM dbo.cepi_validation_issues AS vi
                         WHERE vi.run_id = r.id AND vi.resolved = 0
                           AND vi.severity COLLATE DATABASE_DEFAULT = N'warning') AS open_warning_count,
                       r.xml_sha256_hex, r.xml_verified,
                       gu.display_name AS generated_by_name, r.generated_at,
                       cu.display_name AS certified_by_name, r.certified_at, r.notes
                FROM dbo.cepi_collection_runs AS r
                JOIN dbo.school_years AS sy ON sy.id = r.school_year_id
                LEFT JOIN dbo.users AS gu ON gu.id = r.generated_by_user_id
                LEFT JOIN dbo.users AS cu ON cu.id = r.certified_by_user_id
                ORDER BY r.generated_at DESC, r.id DESC
                """;
        List<CollectionRunSummary> runs = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    runs.add(mapRunSummary(rs));
                }
            }
        }
        return runs;
    }

    private List<ValidationIssueView> listValidationIssues(Connection conn, long runId) throws SQLException {
        String sql = """
                SELECT id, run_id, severity, rule_code, entity_kind, entity_id, entity_label,
                       message, fix_href, resolved, suppression_reason, resolved_at
                FROM dbo.cepi_validation_issues
                WHERE run_id = ?
                ORDER BY resolved ASC,
                         CASE severity WHEN N'error' THEN 1 ELSE 2 END,
                         id ASC
                """;
        List<ValidationIssueView> issues = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    issues.add(new ValidationIssueView(
                            rs.getLong("id"),
                            rs.getLong("run_id"),
                            rs.getString("severity"),
                            rs.getString("rule_code"),
                            rs.getString("entity_kind"),
                            getNullableLong(rs, "entity_id"),
                            rs.getString("entity_label"),
                            rs.getString("message"),
                            rs.getString("fix_href"),
                            rs.getBoolean("resolved"),
                            rs.getString("suppression_reason"),
                            toInstant(rs.getTimestamp("resolved_at"))));
                }
            }
        }
        return issues;
    }

    private PriorRunDiffSummary computePriorRunDiff(Connection conn, CollectionRunSummary currentRun)
            throws SQLException {
        Long priorRunId = null;
        Instant priorCertifiedAt = null;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id, certified_at
                FROM dbo.cepi_collection_runs
                WHERE collection_type COLLATE DATABASE_DEFAULT = ?
                  AND id < ?
                ORDER BY CASE WHEN status COLLATE DATABASE_DEFAULT = N'certified' THEN 0 ELSE 1 END,
                         generated_at DESC, id DESC
                """)) {
            ps.setString(1, currentRun.collectionType());
            ps.setLong(2, currentRun.id());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    priorRunId = rs.getLong("id");
                    priorCertifiedAt = toInstant(rs.getTimestamp("certified_at"));
                }
            }
        }
        if (priorRunId == null) {
            return new PriorRunDiffSummary(null, null, 0, 0, 0, List.of());
        }

        Map<Long, SnapshotDiffEntry> currentSnaps = loadSnapshotMap(conn, currentRun.id());
        Map<Long, SnapshotDiffEntry> priorSnaps = loadSnapshotMap(conn, priorRunId);

        int added = 0;
        int removed = 0;
        int changed = 0;
        List<String> samples = new ArrayList<>();

        for (Map.Entry<Long, SnapshotDiffEntry> entry : currentSnaps.entrySet()) {
            SnapshotDiffEntry cur = entry.getValue();
            SnapshotDiffEntry prev = priorSnaps.get(entry.getKey());
            if (prev == null) {
                added++;
                if (samples.size() < MAX_SAMPLE_CHANGES) {
                    samples.add("Added: " + cur.studentLabel() + " (grade " + nullDash(cur.gradeCode()) + ")");
                }
            } else {
                List<String> diffs = diffSnapshotFields(prev, cur);
                if (!diffs.isEmpty()) {
                    changed++;
                    if (samples.size() < MAX_SAMPLE_CHANGES) {
                        samples.add("Changed: " + cur.studentLabel() + " (" + String.join(", ", diffs) + ")");
                    }
                }
            }
        }
        for (Map.Entry<Long, SnapshotDiffEntry> entry : priorSnaps.entrySet()) {
            if (!currentSnaps.containsKey(entry.getKey())) {
                removed++;
                if (samples.size() < MAX_SAMPLE_CHANGES) {
                    samples.add("Removed: " + entry.getValue().studentLabel());
                }
            }
        }
        return new PriorRunDiffSummary(priorRunId, priorCertifiedAt, added, removed, changed, samples);
    }

    private Map<Long, SnapshotDiffEntry> loadSnapshotMap(Connection conn, long runId) throws SQLException {
        String sql = """
                SELECT snap.student_id, s.first_name, s.last_name, s.sis_id,
                       snap.uic, snap.building_eem_code, snap.grade_code, snap.fte_claimed,
                       snap.exit_status_code, snap.econ_disadv, snap.sped_flag, snap.el_flag
                FROM dbo.cepi_collection_student_snapshots AS snap
                JOIN dbo.students AS s ON s.id = snap.student_id
                WHERE snap.run_id = ?
                ORDER BY s.last_name ASC, s.first_name ASC, snap.student_id ASC
                """;
        Map<Long, SnapshotDiffEntry> map = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long studentId = rs.getLong("student_id");
                    String label = formatName(rs.getString("first_name"), rs.getString("last_name"))
                            + " (" + rs.getString("sis_id") + ")";
                    map.put(studentId, new SnapshotDiffEntry(
                            studentId,
                            label,
                            trimToNull(rs.getString("uic")),
                            trimToNull(rs.getString("building_eem_code")),
                            trimToNull(rs.getString("grade_code")),
                            rs.getBigDecimal("fte_claimed"),
                            trimToNull(rs.getString("exit_status_code")),
                            rs.getBoolean("econ_disadv"),
                            rs.getBoolean("sped_flag"),
                            rs.getBoolean("el_flag")));
                }
            }
        }
        return map;
    }

    private static List<String> diffSnapshotFields(SnapshotDiffEntry prev, SnapshotDiffEntry cur) {
        List<String> diffs = new ArrayList<>();
        if (!Objects.equals(prev.uic(), cur.uic())) {
            diffs.add("UIC " + nullDash(prev.uic()) + " -> " + nullDash(cur.uic()));
        }
        if (!Objects.equals(prev.buildingEemCode(), cur.buildingEemCode())) {
            diffs.add("building " + nullDash(prev.buildingEemCode()) + " -> " + nullDash(cur.buildingEemCode()));
        }
        if (!Objects.equals(prev.gradeCode(), cur.gradeCode())) {
            diffs.add("grade " + nullDash(prev.gradeCode()) + " -> " + nullDash(cur.gradeCode()));
        }
        if (prev.fteClaimed() != null && cur.fteClaimed() != null
                && prev.fteClaimed().compareTo(cur.fteClaimed()) != 0) {
            diffs.add("FTE " + prev.fteClaimed().toPlainString() + " -> " + cur.fteClaimed().toPlainString());
        }
        if (!Objects.equals(prev.exitStatusCode(), cur.exitStatusCode())) {
            diffs.add("exit " + nullDash(prev.exitStatusCode()) + " -> " + nullDash(cur.exitStatusCode()));
        }
        if (prev.econDisadv() != cur.econDisadv()) {
            diffs.add("econDisadv " + prev.econDisadv() + " -> " + cur.econDisadv());
        }
        if (prev.spedFlag() != cur.spedFlag()) {
            diffs.add("SPED " + prev.spedFlag() + " -> " + cur.spedFlag());
        }
        if (prev.elFlag() != cur.elFlag()) {
            diffs.add("EL " + prev.elFlag() + " -> " + cur.elFlag());
        }
        // P0-10 (42 U.S.C. 11432(g)(3)(G)): NEVER surface per-student homeless_flag diffs in the workbench UI.
        return diffs;
    }

    // ---- EEM Helpers ------------------------------------------------------------------------------------

    private long upsertEemEntityInternal(
            Connection conn,
            String entityCode,
            String entityName,
            String entityType,
            String parentDistrictCode,
            Long schoolId,
            String gradeRange,
            boolean active,
            long actorUserId) throws SQLException {
        Long existingId = null;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM dbo.cepi_eem_entities WHERE entity_code COLLATE DATABASE_DEFAULT = ?")) {
            ps.setString(1, entityCode);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    existingId = rs.getLong("id");
                }
            }
        }

        if (existingId != null) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.cepi_eem_entities
                    SET entity_name = ?,
                        entity_type = ?,
                        parent_district_code = ?,
                        school_id = ?,
                        grade_range = ?,
                        active = ?,
                        updated_by_user_id = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setString(1, entityName);
                ps.setString(2, entityType);
                setNullableString(ps, 3, parentDistrictCode);
                if (schoolId == null) {
                    ps.setNull(4, Types.BIGINT);
                } else {
                    ps.setLong(4, schoolId);
                }
                setNullableString(ps, 5, gradeRange);
                ps.setBoolean(6, active);
                ps.setLong(7, actorUserId);
                ps.setLong(8, existingId);
                ps.executeUpdate();
            }
            return existingId;
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.cepi_eem_entities
                    (entity_code, entity_name, entity_type, parent_district_code, school_id,
                     grade_range, active, updated_by_user_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, entityCode);
            ps.setString(2, entityName);
            ps.setString(3, entityType);
            setNullableString(ps, 4, parentDistrictCode);
            if (schoolId == null) {
                ps.setNull(5, Types.BIGINT);
            } else {
                ps.setLong(5, schoolId);
            }
            setNullableString(ps, 6, gradeRange);
            ps.setBoolean(7, active);
            ps.setLong(8, actorUserId);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new IllegalStateException("Failed to obtain generated EEM entity ID.");
                }
                return keys.getLong(1);
            }
        }
    }

    private EemValidator loadEemValidator(Connection conn, String fallbackDistrictCode) throws SQLException {
        List<EemEntity> entities = new ArrayList<>();
        Set<String> seenDistricts = new HashSet<>();
        Set<String> seenBuildings = new HashSet<>();

        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT entity_code, entity_name, entity_type, parent_district_code, grade_range, active
                FROM dbo.cepi_eem_entities
                ORDER BY id ASC
                """);
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String code = trimToNull(rs.getString("entity_code"));
                String name = trimToNull(rs.getString("entity_name"));
                String type = trimToNull(rs.getString("entity_type"));
                String parent = trimToNull(rs.getString("parent_district_code"));
                String range = trimToNull(rs.getString("grade_range"));
                boolean active = rs.getBoolean("active");
                if (code == null || name == null || type == null) {
                    continue;
                }
                EemEntityStatus status = active ? EemEntityStatus.ACTIVE : EemEntityStatus.CLOSED;
                String[] lowHigh = parseGradeRange(range);

                if ("lea_district".equals(type) || "psa_district".equals(type) || "isd".equals(type)) {
                    if (seenDistricts.add(code)) {
                        EemEntityType eemType = switch (type) {
                            case "psa_district" -> EemEntityType.PUBLIC_SCHOOL_ACADEMY;
                            case "isd" -> EemEntityType.ISD;
                            default -> EemEntityType.DISTRICT;
                        };
                        entities.add(new EemEntity(code, null, name, eemType, status, lowHigh[0], lowHigh[1]));
                    }
                } else {
                    String districtCode = parent != null ? parent : (fallbackDistrictCode == null ? "" : fallbackDistrictCode);
                    if (!districtCode.isBlank() && seenBuildings.add(districtCode + ":" + code)) {
                        EemEntityType eemType = "program".equals(type) ? EemEntityType.PROGRAM : EemEntityType.BUILDING;
                        entities.add(new EemEntity(districtCode, code, name, eemType, status, lowHigh[0], lowHigh[1]));
                    }
                }
            }
        }
        return entities.isEmpty() ? null : new EemValidator(entities);
    }

    private DistrictEemInfo resolveDistrictEemInfo(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) entity_code, entity_name, entity_type
                FROM dbo.cepi_eem_entities
                WHERE active = 1
                  AND entity_type COLLATE DATABASE_DEFAULT IN (N'lea_district', N'psa_district', N'isd')
                ORDER BY CASE entity_type WHEN N'lea_district' THEN 1 WHEN N'psa_district' THEN 2 ELSE 3 END, id ASC
                """);
                ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                String code = rs.getString("entity_code").trim();
                String name = rs.getString("entity_name").trim();
                String type = rs.getString("entity_type").trim();
                String submitType = switch (type) {
                    case "psa_district" -> "P";
                    case "isd" -> "I";
                    default -> "D";
                };
                return new DistrictEemInfo(code, name, submitType);
            }
        }

        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT TOP (1) name, state_district_code FROM dbo.districts ORDER BY id ASC");
                ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                String code = trimToNull(rs.getString("state_district_code"));
                String name = trimToNull(rs.getString("name"));
                return new DistrictEemInfo(code == null ? "" : code, name == null ? "District" : name, "D");
            }
        }
        return new DistrictEemInfo("", "District", "D");
    }

    // ---- Shared DB Lookups ------------------------------------------------------------------------------

    private SchoolYearInfo loadCurrentSchoolYear(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id, name, starts_on, ends_on
                FROM dbo.school_years
                ORDER BY is_current DESC, starts_on DESC, id DESC
                """);
                ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return null;
            }
            return new SchoolYearInfo(
                    rs.getLong("id"),
                    rs.getString("name"),
                    toLocalDate(rs.getDate("starts_on")),
                    toLocalDate(rs.getDate("ends_on")));
        }
    }

    private int countMissingUicStudents(Connection conn) throws SQLException {
        String sql = """
                SELECT COUNT(*)
                FROM dbo.students AS s
                WHERE s.status COLLATE DATABASE_DEFAULT = N'active'
                  AND s.merged_into_student_id IS NULL
                  AND (
                      COALESCE(
                          NULLIF(LTRIM(RTRIM(s.state_student_id)) COLLATE DATABASE_DEFAULT, N''),
                          NULLIF(LTRIM(RTRIM(s.uic)) COLLATE DATABASE_DEFAULT, N'')
                      ) IS NULL
                      OR LEN(COALESCE(
                          NULLIF(LTRIM(RTRIM(s.state_student_id)) COLLATE DATABASE_DEFAULT, N''),
                          NULLIF(LTRIM(RTRIM(s.uic)) COLLATE DATABASE_DEFAULT, N'')
                      )) <> 10
                      OR COALESCE(
                          NULLIF(LTRIM(RTRIM(s.state_student_id)) COLLATE DATABASE_DEFAULT, N''),
                          NULLIF(LTRIM(RTRIM(s.uic)) COLLATE DATABASE_DEFAULT, N'')
                      ) LIKE N'%[^0-9]%'
                  )
                """;
        return countInt(conn, sql);
    }

    private int countActiveSection25e(Connection conn, long schoolYearId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*)
                FROM dbo.cepi_section_25e_claims
                WHERE school_year_id = ?
                  AND status COLLATE DATABASE_DEFAULT IN (N'draft', N'submitted', N'approved')
                """)) {
            ps.setLong(1, schoolYearId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private int countOpenErrors(Connection conn, long runId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*)
                FROM dbo.cepi_validation_issues
                WHERE run_id = ?
                  AND resolved = 0
                  AND severity COLLATE DATABASE_DEFAULT = N'error'
                """)) {
            ps.setLong(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private int countInt(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private Long resolveStudentForUicImport(Connection conn, String rawStudentId, String rawLocalId)
            throws SQLException {
        if (!rawStudentId.isEmpty()) {
            try {
                long parsedId = Long.parseLong(rawStudentId);
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT id FROM dbo.students WHERE id = ? AND merged_into_student_id IS NULL")) {
                    ps.setLong(1, parsedId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            return rs.getLong("id");
                        }
                    }
                }
            } catch (NumberFormatException ignored) {
                // Fall back to LocalID lookup
            }
        }
        if (!rawLocalId.isEmpty()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id FROM dbo.students WHERE sis_id COLLATE DATABASE_DEFAULT = ? AND merged_into_student_id IS NULL")) {
                ps.setString(1, rawLocalId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return rs.getLong("id");
                    }
                }
            }
        }
        return null;
    }

    private Long findUicOwnerStudentId(Connection conn, String uic) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.students
                WHERE merged_into_student_id IS NULL
                  AND (
                      state_student_id COLLATE DATABASE_DEFAULT = ?
                      OR uic COLLATE DATABASE_DEFAULT = ?
                  )
                """)) {
            ps.setString(1, uic);
            ps.setString(2, uic);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong("id") : null;
            }
        }
    }

    private void markQueueRowError(Connection conn, long studentId, String note) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE dbo.cepi_uic_resolution_queue
                SET status = N'error',
                    notes = ?
                WHERE student_id = ?
                  AND status COLLATE DATABASE_DEFAULT IN (N'pending_request', N'exported')
                """)) {
            ps.setString(1, truncate(note, 400));
            ps.setLong(2, studentId);
            ps.executeUpdate();
        }
    }

    private Section25eClaimView loadSection25eClaimById(DataSource ds, long claimId) throws SQLException {
        String sql = """
                SELECT c.id, c.school_year_id, c.student_id, s.first_name, s.last_name, s.sis_id,
                       COALESCE(
                           NULLIF(LTRIM(RTRIM(s.state_student_id)) COLLATE DATABASE_DEFAULT, N''),
                           NULLIF(LTRIM(RTRIM(s.uic)) COLLATE DATABASE_DEFAULT, N'')
                       ) AS resolved_uic,
                       c.prior_district_code, c.prior_district_name, c.enrollment_date,
                       c.first_day_in_attendance, c.claimed_fte, c.fall_claimed_fte,
                       c.submitted_within_30_days, c.status, c.notes, c.updated_at
                FROM dbo.cepi_section_25e_claims AS c
                JOIN dbo.students AS s ON s.id = c.student_id
                WHERE c.id = ?
                """;
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, claimId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("Section 25e claim not found: " + claimId);
                }
                return mapSection25eClaim(rs);
            }
        }
    }

    private BigDecimal lookupFallClaimedFte(Connection conn, long schoolYearId, long studentId) throws SQLException {
        String sql = """
                SELECT TOP (1) d.claimed_fte
                FROM dbo.count_day_student_determinations AS d
                JOIN dbo.count_day_audits AS a ON a.id = d.audit_id
                WHERE a.school_year_id = ?
                  AND a.cycle_kind COLLATE DATABASE_DEFAULT = N'fall_october'
                  AND d.student_id = ?
                  AND d.audit_status COLLATE DATABASE_DEFAULT <> N'ineligible'
                  AND d.claimed_fte > 0.00
                ORDER BY a.count_date DESC, a.id DESC
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, schoolYearId);
            ps.setLong(2, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                BigDecimal val = rs.getBigDecimal("claimed_fte");
                return val == null ? null : val.setScale(4, RoundingMode.HALF_UP);
            }
        }
    }

    private Map<Long, CountDayDetermination> loadCountDayDeterminations(
            Connection conn, long schoolYearId, String cycleKind) throws SQLException {
        Long auditId = null;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.count_day_audits
                WHERE school_year_id = ?
                  AND cycle_kind COLLATE DATABASE_DEFAULT = ?
                ORDER BY count_date DESC, id DESC
                """)) {
            ps.setLong(1, schoolYearId);
            ps.setString(2, cycleKind);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    auditId = rs.getLong("id");
                }
            }
        }
        if (auditId == null) {
            return Map.of();
        }
        Map<Long, CountDayDetermination> map = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT student_id, claimed_fte, audit_status
                FROM dbo.count_day_student_determinations
                WHERE audit_id = ?
                """)) {
            ps.setLong(1, auditId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    map.put(rs.getLong("student_id"), new CountDayDetermination(
                            rs.getBigDecimal("claimed_fte"),
                            trimToNull(rs.getString("audit_status"))));
                }
            }
        }
        return map;
    }

    private Map<Long, PrimaryContactInfo> loadPrimaryContacts(Connection conn) throws SQLException {
        Map<Long, GuardianBrief> guardianByStudent = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT sg.student_id, g.first_name, g.last_name,
                       COALESCE(
                           NULLIF(LTRIM(RTRIM(g.phone_mobile)), N''),
                           NULLIF(LTRIM(RTRIM(g.phone_home)), N''),
                           NULLIF(LTRIM(RTRIM(g.phone_work)), N'')
                       ) AS primary_phone,
                       g.email
                FROM dbo.student_guardians AS sg
                JOIN dbo.guardians AS g ON g.id = sg.guardian_id
                WHERE sg.ended_at IS NULL
                ORDER BY sg.student_id ASC, sg.lives_with DESC, COALESCE(sg.emergency_priority, 99) ASC, sg.id ASC
                """);
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long studentId = rs.getLong("student_id");
                guardianByStudent.putIfAbsent(studentId, new GuardianBrief(
                        formatName(rs.getString("first_name"), rs.getString("last_name")),
                        trimToNull(rs.getString("primary_phone")),
                        trimToNull(rs.getString("email"))));
            }
        }

        // Honor P0-08 ACP & shelter confidentiality: NEVER select actual_address_ciphertext, and
        // suppress raw address columns whenever address_confidentiality_mode = 'shelter_suppressed'.
        Map<Long, AddressBrief> addressByStudent = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT hm.student_id, h.address_confidentiality_mode,
                       h.street_line_1, h.city, h.state_code, h.postal_code
                FROM dbo.household_members AS hm
                JOIN dbo.households AS h ON h.id = hm.household_id
                WHERE hm.student_id IS NOT NULL
                ORDER BY hm.student_id ASC, hm.id ASC
                """);
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long studentId = rs.getLong("student_id");
                String mode = trimToNull(rs.getString("address_confidentiality_mode"));
                if ("shelter_suppressed".equalsIgnoreCase(mode)) {
                    addressByStudent.putIfAbsent(studentId, new AddressBrief(null, null, null, null));
                } else {
                    addressByStudent.putIfAbsent(studentId, new AddressBrief(
                            trimToNull(rs.getString("street_line_1")),
                            trimToNull(rs.getString("city")),
                            trimToNull(rs.getString("state_code")),
                            trimToNull(rs.getString("postal_code"))));
                }
            }
        }

        Set<Long> allIds = new HashSet<>(guardianByStudent.keySet());
        allIds.addAll(addressByStudent.keySet());
        Map<Long, PrimaryContactInfo> result = new HashMap<>();
        for (Long studentId : allIds) {
            GuardianBrief g = guardianByStudent.get(studentId);
            AddressBrief a = addressByStudent.get(studentId);
            result.put(studentId, new PrimaryContactInfo(
                    g == null ? null : g.name(),
                    a == null ? null : a.street(),
                    a == null ? null : a.city(),
                    a == null ? null : a.state(),
                    a == null ? null : a.zip(),
                    g == null ? null : g.phone(),
                    g == null ? null : g.email()));
        }
        return result;
    }

    private Map<Long, List<MsdsDisciplineIncident>> loadReportableDisciplineIncidents(
            Connection conn, long schoolYearId) throws SQLException {
        Map<Long, List<MsdsDisciplineIncident>> map = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT da.student_id, di.occurred_on, di.behavior_code, da.action_type,
                       da.removal_days, di.seclusion_used, di.restraint_used
                FROM dbo.discipline_actions AS da
                JOIN dbo.discipline_incidents AS di ON di.id = da.incident_id
                WHERE di.school_year_id = ?
                  AND (
                      da.removal_days > 0.00
                      OR di.seclusion_used = 1
                      OR di.restraint_used = 1
                      OR da.action_type COLLATE DATABASE_DEFAULT IN (
                          N'in_school_suspension', N'out_of_school_suspension', N'expulsion_hearing'
                      )
                  )
                ORDER BY da.student_id ASC, di.occurred_on ASC, da.id ASC
                """)) {
            ps.setLong(1, schoolYearId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long studentId = rs.getLong("student_id");
                    LocalDate occurredOn = toLocalDate(rs.getDate("occurred_on"));
                    String behaviorCode = trimToNull(rs.getString("behavior_code"));
                    if (occurredOn == null || behaviorCode == null) {
                        continue;
                    }
                    map.computeIfAbsent(studentId, k -> new ArrayList<>()).add(new MsdsDisciplineIncident(
                            occurredOn,
                            behaviorCode,
                            trimToNull(rs.getString("action_type")),
                            rs.getBigDecimal("removal_days"),
                            rs.getBoolean("seclusion_used"),
                            rs.getBoolean("restraint_used")));
                }
            }
        }
        return map;
    }

    private Map<Long, Section25eSrmInfo> loadActiveSection25eByStudent(
            Connection conn, long schoolYearId) throws SQLException {
        Map<Long, Section25eSrmInfo> map = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT c.student_id, c.prior_district_code, c.first_day_in_attendance,
                       c.enrollment_date, c.claimed_fte, c.submitted_within_30_days
                FROM dbo.cepi_section_25e_claims AS c
                WHERE c.school_year_id = ?
                  AND c.status COLLATE DATABASE_DEFAULT IN (N'draft', N'submitted', N'approved')
                ORDER BY c.updated_at DESC, c.id DESC
                """)) {
            ps.setLong(1, schoolYearId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long studentId = rs.getLong("student_id");
                    LocalDate enrollDate = toLocalDate(rs.getDate("enrollment_date"));
                    LocalDate firstDay = toLocalDate(rs.getDate("first_day_in_attendance"));
                    map.putIfAbsent(studentId, new Section25eSrmInfo(
                            trimToNull(rs.getString("prior_district_code")),
                            firstDay != null ? firstDay : enrollDate,
                            enrollDate,
                            rs.getBigDecimal("claimed_fte"),
                            rs.getBoolean("submitted_within_30_days")));
                }
            }
        }
        return map;
    }

    // ---- Row Mappers ------------------------------------------------------------------------------------

    private static CollectionRunSummary mapRunSummary(ResultSet rs) throws SQLException {
        String type = rs.getString("collection_type");
        return new CollectionRunSummary(
                rs.getLong("id"),
                rs.getLong("school_year_id"),
                rs.getString("school_year_name"),
                type,
                collectionLabel(type),
                rs.getString("status"),
                rs.getString("district_eem_code"),
                rs.getInt("record_count"),
                rs.getInt("error_count"),
                rs.getInt("warning_count"),
                rs.getInt("open_error_count"),
                rs.getInt("open_warning_count"),
                trimToNull(rs.getString("xml_sha256_hex")),
                rs.getBoolean("xml_verified"),
                rs.getString("generated_by_name"),
                toInstant(rs.getTimestamp("generated_at")),
                rs.getString("certified_by_name"),
                toInstant(rs.getTimestamp("certified_at")),
                rs.getString("notes"));
    }

    private static EemEntityView mapEemEntity(ResultSet rs) throws SQLException {
        return new EemEntityView(
                rs.getLong("id"),
                rs.getString("entity_code"),
                rs.getString("entity_name"),
                rs.getString("entity_type"),
                rs.getString("parent_district_code"),
                getNullableLong(rs, "school_id"),
                rs.getString("school_name"),
                rs.getString("grade_range"),
                rs.getBoolean("active"),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static Section25eClaimView mapSection25eClaim(ResultSet rs) throws SQLException {
        LocalDate enrollDate = toLocalDate(rs.getDate("enrollment_date"));
        LocalDate firstDay = toLocalDate(rs.getDate("first_day_in_attendance"));
        return new Section25eClaimView(
                rs.getLong("id"),
                rs.getLong("school_year_id"),
                rs.getLong("student_id"),
                formatName(rs.getString("first_name"), rs.getString("last_name")),
                rs.getString("sis_id"),
                trimToNull(rs.getString("resolved_uic")),
                rs.getString("prior_district_code"),
                rs.getString("prior_district_name"),
                enrollDate,
                rs.getBigDecimal("claimed_fte"),
                rs.getString("status"),
                rs.getString("notes"),
                toInstant(rs.getTimestamp("updated_at")),
                firstDay != null ? firstDay : enrollDate,
                rs.getBigDecimal("fall_claimed_fte"),
                rs.getBoolean("submitted_within_30_days"));
    }

    // ---- Formatting & Normalization Helpers -------------------------------------------------------------

    private static String normalizeCollectionType(String raw) {
        String clean = trimToNull(raw);
        if (clean == null) {
            throw new IllegalArgumentException("CEPI collection type is required.");
        }
        String lower = clean.toLowerCase(Locale.ROOT);
        if (!VALID_COLLECTION_TYPES.contains(lower)) {
            throw new IllegalArgumentException("Unsupported CEPI collection type: " + raw);
        }
        return lower;
    }

    private static String collectionLabel(String collectionType) {
        if (collectionType == null) {
            return "";
        }
        return switch (collectionType.toLowerCase(Locale.ROOT)) {
            case "fall_general" -> "Fall General Collection (MSDS)";
            case "spring_general" -> "Spring General Collection (MSDS)";
            case "eoy_general" -> "End-of-Year General Collection (MSDS)";
            case "srm" -> "Student Record Maintenance (SRM)";
            case "early_childhood" -> "Early Childhood Collection (MSDS)";
            case "tsdl" -> "Teacher-Student Data Link (TSDL)";
            case "rep" -> "Registry of Educational Personnel (REP)";
            case "rep_fall" -> "Registry of Educational Personnel — Fall (REP)";
            case "rep_eoy" -> "Registry of Educational Personnel — EOY (REP)";
            case "cteis" -> "Career & Technical Education Information System (CTEIS)";
            case "early_roster" -> "Early Roster Collection (MSDS)";
            case "gad" -> "Graduation & Dropout Cohort Audit (GAD)";
            case "request_for_uic" -> "Request for UIC XML Batch (CEPI)";
            default -> collectionType;
        };
    }

    private static String formatCepiSchoolYear(SchoolYearInfo year) {
        if (year.startsOn() != null && year.endsOn() != null) {
            return year.startsOn().getYear() + "-" + year.endsOn().getYear();
        }
        return year.name();
    }

    private static String normalizeGradeCode(String raw) {
        return CepiGradeCodes.normalize(raw);
    }

    private static String normalizeGender(String raw) {
        String g = trimToNull(raw);
        if (g == null) {
            return null;
        }
        return switch (g.toUpperCase(Locale.ROOT)) {
            case "M", "MALE" -> "M";
            case "F", "FEMALE" -> "F";
            case "X", "NONBINARY", "NON-BINARY", "NB", "OTHER" -> "X";
            default -> g.toUpperCase(Locale.ROOT);
        };
    }

    private static String resolveTsdlCompletionStatus(String scheduleStatus, String letterGrade) {
        String upperGrade = letterGrade == null ? null : letterGrade.trim().toUpperCase(Locale.ROOT);
        if ("dropped".equalsIgnoreCase(scheduleStatus)) {
            if (upperGrade != null && FAILING_GRADES.contains(upperGrade)) {
                return "WF";
            }
            if (upperGrade != null && !upperGrade.isBlank() && !INCOMPLETE_GRADES.contains(upperGrade)) {
                return "WP";
            }
            return "WE";
        }
        if (upperGrade != null) {
            if (FAILING_GRADES.contains(upperGrade)) {
                return "CF";
            }
            if (INCOMPLETE_GRADES.contains(upperGrade)) {
                return "I";
            }
            if (AUDIT_GRADES.contains(upperGrade)) {
                return "AU";
            }
            if ("TO".equals(upperGrade)) {
                return "TO";
            }
            String mapped = TsdlCompletionStatus.fromLegacyToken(upperGrade);
            if (TsdlCompletionStatus.isValidCode(mapped)) {
                return mapped;
            }
        }
        return "CP";
    }

    private static String mapNighttimeResidenceCode(String raw) {
        String clean = trimToNull(raw);
        if (clean == null) {
            return null;
        }
        return switch (clean.toLowerCase(Locale.ROOT)) {
            case "shelter_transitional" -> "10";
            case "doubled_up" -> "11";
            case "hotel_motel" -> "12";
            case "unsheltered" -> "13";
            default -> clean;
        };
    }

    private boolean hasMatchingEndorsement(String endorsementsJson, String fieldCode) {
        JsonNode node = parseJsonSafe(endorsementsJson);
        if (node == null || !node.isArray() || node.isEmpty()) {
            return true;
        }
        String target = fieldCode.trim().toUpperCase(Locale.ROOT);
        for (JsonNode item : node) {
            String token = null;
            if (item.isString()) {
                token = trimToNull(item.asString());
            } else if (item.isObject()) {
                token = firstNonBlank(jsonText(item, "code"), jsonText(item, "endorsement_code"));
            }
            if (token != null && token.toUpperCase(Locale.ROOT).equals(target)) {
                return true;
            }
        }
        return false;
    }

    private static String mapRepCredentialStatus(String dbStatus) {
        if (dbStatus == null) {
            return "NONE";
        }
        return switch (dbStatus.trim().toLowerCase(Locale.ROOT)) {
            case "active" -> "VALID";
            case "pending_renewal" -> "PENDING";
            case "expired" -> "EXPIRED";
            default -> "NONE";
        };
    }

    private static String[] parseGradeRange(String gradeRange) {
        if (gradeRange == null || gradeRange.isBlank()) {
            return new String[] {null, null};
        }
        String[] parts = gradeRange.split("[-–—]");
        if (parts.length == 2) {
            return new String[] {normalizeGradeCode(parts[0]), normalizeGradeCode(parts[1])};
        }
        return new String[] {null, null};
    }

    private static String[] splitDisplayName(String displayName) {
        String clean = trimToNull(displayName);
        if (clean == null) {
            return new String[] {null, null};
        }
        String[] parts = clean.split("\\s+");
        if (parts.length == 1) {
            return new String[] {parts[0], parts[0]};
        }
        return new String[] {parts[0], parts[parts.length - 1]};
    }

    private String buildStudentSnapshotJson(
            String gradeCode,
            String buildingCode,
            BigDecimal fte,
            String exitCode,
            boolean econDisadv,
            boolean sped,
            boolean el,
            boolean homeless) {
        // Strictly non-sensitive CEPI reporting indicators only (zero income or confidential notes).
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("gradeCode", gradeCode);
        payload.put("buildingCode", buildingCode);
        payload.put("fte", fte.toPlainString());
        if (exitCode != null) {
            payload.put("exitStatusCode", exitCode);
        }
        payload.put("econDisadv", econDisadv);
        payload.put("spedFlag", sped);
        payload.put("elFlag", el);
        payload.put("homelessFlag", homeless);
        try {
            return jsonMapper.writeValueAsString(payload);
        } catch (Exception e) {
            return "{}";
        }
    }

    private JsonNode parseJsonSafe(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return jsonMapper.readTree(raw);
        } catch (Exception e) {
            return null;
        }
    }

    private static String jsonText(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode val = node.get(field);
        if (val == null || val.isNull() || !val.isString()) {
            return null;
        }
        return trimToNull(val.asString());
    }

    private static boolean jsonBool(JsonNode node, String field) {
        if (node == null) {
            return false;
        }
        JsonNode val = node.get(field);
        if (val == null || val.isNull()) {
            return false;
        }
        if (val.isBoolean()) {
            return val.asBoolean();
        }
        if (val.isString()) {
            return "true".equalsIgnoreCase(val.asString().trim()) || "1".equals(val.asString().trim());
        }
        return false;
    }

    private static BigDecimal clampFte(BigDecimal fte) {
        if (fte == null || fte.compareTo(ZERO_DEC) < 0) {
            return ZERO_DEC;
        }
        if (fte.compareTo(ONE_FTE) > 0) {
            return ONE_FTE;
        }
        return fte.setScale(2, RoundingMode.HALF_UP);
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /** RFC 4180 CSV cell encoding with spreadsheet formula neutralization. */
    private static String csvCell(String raw) {
        String value = raw == null ? "" : raw;
        if (!value.isEmpty()) {
            char first = value.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
                value = "'" + value;
            }
        }
        boolean needsQuote = value.contains(",") || value.contains("\"")
                || value.contains("\n") || value.contains("\r");
        if (!needsQuote) {
            return value;
        }
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    private static String stripLeadingFormulaQuote(String raw) {
        if (raw == null) {
            return "";
        }
        if (raw.length() >= 2 && raw.charAt(0) == '\'') {
            char second = raw.charAt(1);
            if (second == '=' || second == '+' || second == '-' || second == '@' || second == '\t') {
                return raw.substring(1);
            }
        }
        return raw;
    }

    private static List<List<String>> parseCsv(String content) {
        List<List<String>> rows = new ArrayList<>();
        List<String> currentRow = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;

        for (int i = 0; i < content.length(); i++) {
            char ch = content.charAt(i);
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < content.length() && content.charAt(i + 1) == '"') {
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
                    if (i + 1 < content.length() && content.charAt(i + 1) == '\n') {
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

    private static Integer firstPresent(Map<String, Integer> map, String... keys) {
        for (String key : keys) {
            Integer idx = map.get(key);
            if (idx != null) {
                return idx;
            }
        }
        return null;
    }

    private static String sanitizeFileToken(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String cleaned = raw.trim().replaceAll("[^A-Za-z0-9_-]", "");
        return cleaned.isEmpty() ? fallback : cleaned;
    }

    private static String formatName(String first, String last) {
        String f = trimToNull(first);
        String l = trimToNull(last);
        if (f == null && l == null) {
            return "Unknown";
        }
        if (f == null) {
            return l;
        }
        if (l == null) {
            return f;
        }
        return f + " " + l;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String truncate(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        return value.substring(0, maxLen);
    }

    private static String nullDash(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }

    private static void setNullableString(PreparedStatement ps, int idx, String value) throws SQLException {
        if (value == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, value);
        }
    }

    private static Long getNullableLong(ResultSet rs, String col) throws SQLException {
        long val = rs.getLong(col);
        return rs.wasNull() ? null : val;
    }

    private static Integer getNullableInt(ResultSet rs, String col) throws SQLException {
        int val = rs.getInt(col);
        return rs.wasNull() ? null : val;
    }

    private static LocalDate toLocalDate(Date d) {
        return d == null ? null : d.toLocalDate();
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }

    // ---- Internal Records -------------------------------------------------------------------------------

    private record SchoolYearInfo(long id, String name, LocalDate startsOn, LocalDate endsOn) {}

    private record DistrictEemInfo(String code, String label, String submittingEntityTypeCode) {}

    private record IndexedTarget(
            String entityKind,
            Long entityId,
            String entityLabel,
            String defaultFixHref,
            Long relatedStudentId,
            Long relatedStaffUserId,
            String relatedStaffName) {

        IndexedTarget(String entityKind, Long entityId, String entityLabel, String defaultFixHref) {
            this(entityKind, entityId, entityLabel, defaultFixHref, null, null, null);
        }
    }

    private record SnapshotRow(
            long studentId,
            String uic,
            String buildingEemCode,
            String gradeCode,
            BigDecimal fteClaimed,
            String exitStatusCode,
            boolean econDisadv,
            boolean spedFlag,
            boolean elFlag,
            boolean homelessFlag,
            String snapshotJson) {}

    private record SnapshotDiffEntry(
            long studentId,
            String studentLabel,
            String uic,
            String buildingEemCode,
            String gradeCode,
            BigDecimal fteClaimed,
            String exitStatusCode,
            boolean econDisadv,
            boolean spedFlag,
            boolean elFlag) {}

    private record IssueRow(
            String severity,
            String ruleCode,
            String entityKind,
            Long entityId,
            String entityLabel,
            String message,
            String fixHref) {}

    private record AssemblyResult(
            int recordCount,
            String xmlPayload,
            String xmlSha256Hex,
            boolean xmlVerified,
            List<SnapshotRow> studentSnapshots,
            List<IssueRow> issues) {}

    private record CountDayDetermination(BigDecimal claimedFte, String auditStatus) {}

    private record GuardianBrief(String name, String phone, String email) {}

    private record AddressBrief(String street, String city, String state, String zip) {}

    private record PrimaryContactInfo(
            String contactName,
            String addressStreet,
            String addressCity,
            String addressState,
            String addressZip,
            String primaryPhone,
            String contactEmail) {}

    private record Section25eSrmInfo(
            String priorDistrictCode,
            LocalDate firstDayInAttendance,
            LocalDate enrollmentDate,
            BigDecimal claimedFte,
            boolean submittedWithin30Days) {}

    private record RepLoadedData(
            List<RepStaffRecord> records,
            List<IndexedTarget> targets,
            List<IssueRow> extraIssues) {}

    private record CteisLoadedData(
            List<CteisRecord> records,
            List<IndexedTarget> targets) {}
}
