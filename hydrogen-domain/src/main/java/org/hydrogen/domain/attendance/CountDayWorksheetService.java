package org.hydrogen.domain.attendance;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.Form4061WorksheetPacketDocument;
import org.hydrogen.documents.Form4061WorksheetPacketDocument.BuildingSummaryRow;
import org.hydrogen.documents.Form4061WorksheetPacketDocument.Ds4061Summary;
import org.hydrogen.documents.Form4061WorksheetPacketDocument.WorksheetARow;
import org.hydrogen.documents.Form4061WorksheetPacketDocument.WorksheetBRow;
import org.hydrogen.documents.Form4061WorksheetPacketRenderer;
import org.hydrogen.domain.attendance.CountDayAuditModels.CountDayAccessDeniedException;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Domain service for Michigan Form DS-4061, Worksheet A (Gen-Ed &amp; Shared-Time FTE by Grade &amp; Residency),
 * and Worksheet B (Special Education Section 52 &amp; Section 53a FTE) calculation, persistence in
 * {@code dbo.count_day_worksheets}, certification, and B&amp;W PDF + RFC-4180 CSV packet rendering ({@code V083}).
 *
 * <p><b>Exact Numeric &amp; Privacy Invariants:</b>
 * <ul>
 *   <li>All FTE arithmetic uses exact {@link BigDecimal} scale 4 ({@code DECIMAL(10,4)}); zero {@code float}/{@code double}.</li>
 *   <li>For every eligible student determination, {@code genEdFte + sharedTimeFte + spedSec52Fte + spedSec53aFte}
 *       equals {@code claimed_fte} identically, guaranteeing {@code Worksheet A + Worksheet B == DS-4061 == count_day_audits.total_claimed_fte}.</li>
 *   <li>Reads strictly operational pupil-accounting tables — zero Tier-3 clinical, health, counseling,
 *       or housing-stability records are ever queried.</li>
 *   <li>Timestamps are persisted via {@code SYSUTCDATETIME()} and read back via
 *       {@code ts.toLocalDateTime().toInstant(ZoneOffset.UTC)}.</li>
 * </ul>
 */
@Service
public class CountDayWorksheetService {

    public static final String FORM_DS4061 = "ds4061";
    public static final String FORM_WORKSHEET_A = "worksheet_a";
    public static final String FORM_WORKSHEET_B = "worksheet_b";

    private static final BigDecimal ZERO_FTE = new BigDecimal("0.0000");
    private static final BigDecimal HUNDRED = new BigDecimal("100.00");
    private static final Set<String> SEC53A_RESIDENCY_CODES = Set.of("09", "10", "11");
    private static final Set<String> SEC53A_PROGRAM_CODES = Set.of("210", "220", "230");

    private final Form4061WorksheetPacketRenderer packetRenderer;
    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    public CountDayWorksheetService() {
        this(new Form4061WorksheetPacketRenderer());
    }

    CountDayWorksheetService(Form4061WorksheetPacketRenderer packetRenderer) {
        this.packetRenderer = Objects.requireNonNull(packetRenderer, "packetRenderer");
    }

    public record WorksheetRow(
            long id,
            long auditId,
            Long schoolId,
            String schoolName,
            String buildingCode,
            String formCode,
            int headcount,
            BigDecimal genEdFte,
            BigDecimal spedSec52Fte,
            BigDecimal spedSec53aFte,
            BigDecimal sharedTimeFte,
            BigDecimal totalFte,
            String breakdownJson,
            String packetSha256,
            String status,
            Long preparedByUserId,
            Instant preparedAt,
            Long certifiedByUserId,
            String certifiedByName,
            Instant certifiedAt) {}

    public record Form4061PacketResult(
            long auditId,
            String pdfFileName,
            byte[] pdfBytes,
            String csvFileName,
            byte[] csvBytes,
            String packetSha256,
            Form4061WorksheetPacketDocument document) {}

    public List<WorksheetRow> listWorksheetsForAudit(DataSource ds, long auditId) {
        Objects.requireNonNull(ds, "ds");
        if (auditId <= 0) {
            return List.of();
        }
        try (Connection conn = ds.getConnection()) {
            return listWorksheetsInternal(conn, auditId);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list Form 4061 worksheets for audit " + auditId, e);
        }
    }

    public List<WorksheetRow> calculateAndSaveWorksheets(DataSource ds, long actorUserId, long auditId) {
        Objects.requireNonNull(ds, "ds");
        requireCalculateAccess(ds, actorUserId);
        if (auditId <= 0) {
            throw new IllegalArgumentException("auditId must be positive.");
        }

        return AttendanceDb.auditedInTransaction(ds, actorUserId, conn -> {
            AuditMeta audit = loadAuditMeta(conn, auditId);
            if (audit == null) {
                throw new IllegalArgumentException("Count Day audit not found: " + auditId);
            }

            // Certified worksheets are immutable audit artifacts.
            List<WorksheetRow> existing = listWorksheetsInternal(conn, auditId);
            boolean anyCertified = existing.stream()
                    .anyMatch(w -> "certified".equalsIgnoreCase(w.status()));
            if (anyCertified) {
                throw new IllegalStateException(
                        "Certified Form 4061 worksheets are immutable and cannot be recalculated.");
            }

            ComputedPacket computed = computePacketFromDeterminations(conn, audit);

            String ds4061Json = jsonMapper.writeValueAsString(computed.ds4061().buildings());
            String wsAJson = jsonMapper.writeValueAsString(computed.worksheetARows());
            String wsBJson = jsonMapper.writeValueAsString(computed.worksheetBRows());

            String canonicalPayload = ds4061Json + "\n" + wsAJson + "\n" + wsBJson;
            String packetSha256 = sha256Hex(canonicalPayload.getBytes(StandardCharsets.UTF_8));

            upsertWorksheetRow(
                    conn,
                    auditId,
                    FORM_DS4061,
                    computed.ds4061().totalHeadcount(),
                    computed.ds4061().genEdFte(),
                    computed.ds4061().spedSec52Fte(),
                    computed.ds4061().spedSec53aFte(),
                    computed.ds4061().sharedTimeFte(),
                    computed.ds4061().totalFte(),
                    ds4061Json,
                    packetSha256,
                    actorUserId);

            upsertWorksheetRow(
                    conn,
                    auditId,
                    FORM_WORKSHEET_A,
                    computed.wsAHeadcount(),
                    computed.ds4061().genEdFte(),
                    ZERO_FTE,
                    ZERO_FTE,
                    computed.ds4061().sharedTimeFte(),
                    computed.ds4061().genEdFte().add(computed.ds4061().sharedTimeFte()).setScale(4, RoundingMode.HALF_UP),
                    wsAJson,
                    packetSha256,
                    actorUserId);

            upsertWorksheetRow(
                    conn,
                    auditId,
                    FORM_WORKSHEET_B,
                    computed.wsBHeadcount(),
                    ZERO_FTE,
                    computed.ds4061().spedSec52Fte(),
                    computed.ds4061().spedSec53aFte(),
                    ZERO_FTE,
                    computed.ds4061().spedSec52Fte().add(computed.ds4061().spedSec53aFte()).setScale(4, RoundingMode.HALF_UP),
                    wsBJson,
                    packetSha256,
                    actorUserId);

            return listWorksheetsInternal(conn, auditId);
        });
    }

    public WorksheetRow certifyWorksheet(DataSource ds, long actorUserId, long worksheetId) {
        Objects.requireNonNull(ds, "ds");
        requireCertifyAccess(ds, actorUserId);
        if (worksheetId <= 0) {
            throw new IllegalArgumentException("worksheetId must be positive.");
        }

        return AttendanceDb.auditedInTransaction(ds, actorUserId, conn -> {
            WorksheetRow current = loadWorksheetById(conn, worksheetId);
            if (current == null) {
                throw new IllegalArgumentException("Count Day worksheet not found: " + worksheetId);
            }
            if ("certified".equalsIgnoreCase(current.status())) {
                return current;
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.count_day_worksheets
                    SET status = N'certified',
                        certified_by_user_id = ?,
                        certified_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setLong(1, actorUserId);
                ps.setLong(2, worksheetId);
                ps.executeUpdate();
            }

            return loadWorksheetById(conn, worksheetId);
        });
    }

    public Form4061PacketResult renderPacketPdfAndCsv(DataSource ds, long auditId) {
        Objects.requireNonNull(ds, "ds");
        if (auditId <= 0) {
            throw new IllegalArgumentException("auditId must be positive.");
        }

        try (Connection conn = ds.getConnection()) {
            AuditMeta audit = loadAuditMeta(conn, auditId);
            if (audit == null) {
                throw new IllegalArgumentException("Count Day audit not found: " + auditId);
            }
            DistrictHeader districtHeader = loadDistrictHeader(conn);
            List<WorksheetRow> saved = listWorksheetsInternal(conn, auditId);

            WorksheetRow dsRow = findByForm(saved, FORM_DS4061);
            WorksheetRow wsARow = findByForm(saved, FORM_WORKSHEET_A);
            WorksheetRow wsBRow = findByForm(saved, FORM_WORKSHEET_B);

            Ds4061Summary ds4061;
            List<WorksheetARow> worksheetARows;
            List<WorksheetBRow> worksheetBRows;
            String packetStatus;
            String certifiedByName = null;
            Instant certifiedAt = null;
            String packetSha256;

            if (dsRow != null && wsARow != null && wsBRow != null) {
                List<BuildingSummaryRow> buildings = parseBreakdown(
                        dsRow.breakdownJson(), new TypeReference<List<BuildingSummaryRow>>() {});
                worksheetARows = parseBreakdown(
                        wsARow.breakdownJson(), new TypeReference<List<WorksheetARow>>() {});
                worksheetBRows = parseBreakdown(
                        wsBRow.breakdownJson(), new TypeReference<List<WorksheetBRow>>() {});
                ds4061 = new Ds4061Summary(
                        dsRow.headcount(),
                        dsRow.genEdFte(),
                        dsRow.spedSec52Fte(),
                        dsRow.spedSec53aFte(),
                        dsRow.sharedTimeFte(),
                        dsRow.totalFte(),
                        buildings);
                boolean allCertified = "certified".equalsIgnoreCase(dsRow.status())
                        && "certified".equalsIgnoreCase(wsARow.status())
                        && "certified".equalsIgnoreCase(wsBRow.status());
                packetStatus = allCertified ? "certified" : "draft";
                certifiedByName = dsRow.certifiedByName();
                certifiedAt = dsRow.certifiedAt();
                packetSha256 = dsRow.packetSha256();
            } else {
                ComputedPacket computed = computePacketFromDeterminations(conn, audit);
                ds4061 = computed.ds4061();
                worksheetARows = computed.worksheetARows();
                worksheetBRows = computed.worksheetBRows();
                packetStatus = "draft";
                String canonical = jsonMapper.writeValueAsString(ds4061.buildings()) + "\n"
                        + jsonMapper.writeValueAsString(worksheetARows) + "\n"
                        + jsonMapper.writeValueAsString(worksheetBRows);
                packetSha256 = sha256Hex(canonical.getBytes(StandardCharsets.UTF_8));
            }

            Form4061WorksheetPacketDocument document = new Form4061WorksheetPacketDocument(
                    districtHeader,
                    audit.schoolYearName(),
                    formatCycleLabel(audit.cycleKind()),
                    audit.countDate(),
                    LocalDate.now(ZoneOffset.UTC),
                    packetStatus,
                    certifiedByName,
                    certifiedAt,
                    packetSha256,
                    ds4061,
                    worksheetARows,
                    worksheetBRows);

            byte[] pdfBytes = packetRenderer.renderPdf(document);
            byte[] csvBytes = packetRenderer.renderCsvBytes(document);
            String baseName = "mi-form4061-" + audit.cycleKind() + "-" + audit.countDate();
            return new Form4061PacketResult(
                    auditId,
                    baseName + ".pdf",
                    pdfBytes,
                    baseName + ".csv",
                    csvBytes,
                    packetSha256,
                    document);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to render Form 4061 packet for audit " + auditId, e);
        }
    }

    // ---- Computation Engine (Exact BigDecimal Scale 4) --------------------------------------------------

    private ComputedPacket computePacketFromDeterminations(Connection conn, AuditMeta audit) throws SQLException {
        // Strictly operational pupil-accounting tables only — zero Tier-3 narratives or sealed tables.
        String sql = """
                SELECT
                    d.student_id,
                    d.school_id,
                    sch.name AS school_name,
                    COALESCE(
                        NULLIF(LTRIM(RTRIM(eem.entity_code)) COLLATE DATABASE_DEFAULT, N''),
                        NULLIF(LTRIM(RTRIM(sch.state_school_code)) COLLATE DATABASE_DEFAULT, N''),
                        N'00000'
                    ) AS building_code,
                    COALESCE(NULLIF(LTRIM(RTRIM(d.grade_level)) COLLATE DATABASE_DEFAULT, N''), N'UG') AS grade_level,
                    d.claimed_fte,
                    COALESCE(NULLIF(LTRIM(RTRIM(enr.residency_code)) COLLATE DATABASE_DEFAULT, N''), N'14') AS residency_code,
                    enr.enrollment_role,
                    enr.state_fields_json AS enrollment_state_json,
                    CASE WHEN sp.id IS NOT NULL THEN 1 ELSE 0 END AS has_active_iep,
                    sp.primary_disability_code,
                    sp.primary_program_service_code,
                    sp.lre_gen_ed_pct,
                    sp.summary_json AS iep_summary_json
                FROM dbo.count_day_student_determinations AS d
                JOIN dbo.schools AS sch ON sch.id = d.school_id
                OUTER APPLY (
                    SELECT TOP (1) ee.entity_code
                    FROM dbo.cepi_eem_entities AS ee
                    WHERE ee.school_id = sch.id AND ee.active = 1
                    ORDER BY ee.id ASC
                ) AS eem
                OUTER APPLY (
                    SELECT TOP (1) e.residency_code, e.enrollment_role, e.state_fields_json
                    FROM dbo.enrollments AS e
                    WHERE e.student_id = d.student_id
                      AND (e.school_year_id = ? OR e.school_year_id IS NULL)
                    ORDER BY e.is_primary DESC, e.start_date DESC, e.id DESC
                ) AS enr
                OUTER APPLY (
                    SELECT TOP (1)
                        p.id, p.primary_disability_code, p.primary_program_service_code,
                        p.lre_gen_ed_pct, p.summary_json
                    FROM dbo.support_plans AS p
                    WHERE p.student_id = d.student_id
                      AND p.plan_type COLLATE DATABASE_DEFAULT = N'iep'
                      AND p.status COLLATE DATABASE_DEFAULT = N'active'
                    ORDER BY p.updated_at DESC, p.id DESC
                ) AS sp
                WHERE d.audit_id = ?
                  AND d.claimed_fte > 0.0000
                ORDER BY building_code ASC, grade_level ASC, d.student_id ASC
                """;

        int totalHeadcount = 0;
        int wsAHeadcount = 0;
        int wsBHeadcount = 0;
        BigDecimal totalGenEd = ZERO_FTE;
        BigDecimal totalShared = ZERO_FTE;
        BigDecimal totalSec52 = ZERO_FTE;
        BigDecimal totalSec53a = ZERO_FTE;

        Map<String, BuildingAccum> buildingMap = new LinkedHashMap<>();
        Map<String, WsAAccum> wsAMap = new LinkedHashMap<>();
        Map<String, WsBAccum> wsBMap = new LinkedHashMap<>();

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, audit.schoolYearId());
            ps.setLong(2, audit.id());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String buildingCode = rs.getString("building_code");
                    String schoolName = rs.getString("school_name");
                    String gradeLevel = rs.getString("grade_level");
                    BigDecimal claimedFte = rs.getBigDecimal("claimed_fte").setScale(4, RoundingMode.HALF_UP);
                    String residencyCode = rs.getString("residency_code");
                    String enrollmentRole = rs.getString("enrollment_role");
                    JsonNode enrollmentJson = parseJsonSafe(rs.getString("enrollment_state_json"));
                    boolean hasActiveIep = rs.getInt("has_active_iep") == 1;
                    String disabilityCode = trimToNull(rs.getString("primary_disability_code"));
                    String programCode = trimToNull(rs.getString("primary_program_service_code"));
                    BigDecimal lreGenEdPct = rs.getBigDecimal("lre_gen_ed_pct");
                    JsonNode iepJson = parseJsonSafe(rs.getString("iep_summary_json"));

                    boolean isSharedTime = "nonpublic_shared_time".equalsIgnoreCase(enrollmentRole)
                            || "06".equals(residencyCode);

                    BigDecimal genEdFte = ZERO_FTE;
                    BigDecimal sharedTimeFte = ZERO_FTE;
                    BigDecimal sec52Fte = ZERO_FTE;
                    BigDecimal sec53aFte = ZERO_FTE;

                    if (!hasActiveIep) {
                        if (isSharedTime) {
                            sharedTimeFte = claimedFte;
                        } else {
                            genEdFte = claimedFte;
                        }
                    } else {
                        boolean isSec53a = isSection53aPlacement(residencyCode, programCode, enrollmentJson, iepJson);
                        BigDecimal spedPortion;
                        BigDecimal genPortion;
                        if (lreGenEdPct != null
                                && lreGenEdPct.compareTo(BigDecimal.ZERO) > 0
                                && lreGenEdPct.compareTo(HUNDRED) < 0) {
                            BigDecimal spedPct = HUNDRED.subtract(lreGenEdPct);
                            spedPortion = claimedFte.multiply(spedPct)
                                    .divide(HUNDRED, 4, RoundingMode.HALF_UP);
                            genPortion = claimedFte.subtract(spedPortion).setScale(4, RoundingMode.HALF_UP);
                        } else if (lreGenEdPct != null && lreGenEdPct.compareTo(HUNDRED) >= 0) {
                            spedPortion = ZERO_FTE;
                            genPortion = claimedFte;
                        } else {
                            spedPortion = claimedFte;
                            genPortion = ZERO_FTE;
                        }

                        if (isSec53a) {
                            sec53aFte = spedPortion;
                        } else {
                            sec52Fte = spedPortion;
                        }
                        if (genPortion.compareTo(ZERO_FTE) > 0) {
                            if (isSharedTime) {
                                sharedTimeFte = genPortion;
                            } else {
                                genEdFte = genPortion;
                            }
                        }
                    }

                    totalHeadcount++;
                    totalGenEd = totalGenEd.add(genEdFte);
                    totalShared = totalShared.add(sharedTimeFte);
                    totalSec52 = totalSec52.add(sec52Fte);
                    totalSec53a = totalSec53a.add(sec53aFte);

                    String bKey = buildingCode + "|" + schoolName;
                    BuildingAccum bAcc = buildingMap.computeIfAbsent(
                            bKey, k -> new BuildingAccum(buildingCode, schoolName));
                    bAcc.add(genEdFte, sec52Fte, sec53aFte, sharedTimeFte);

                    BigDecimal wsAContribution = genEdFte.add(sharedTimeFte).setScale(4, RoundingMode.HALF_UP);
                    if (wsAContribution.compareTo(ZERO_FTE) > 0) {
                        wsAHeadcount++;
                        String aKey = buildingCode + "|" + gradeLevel + "|" + residencyCode;
                        WsAAccum aAcc = wsAMap.computeIfAbsent(
                                aKey,
                                k -> new WsAAccum(
                                        buildingCode,
                                        schoolName,
                                        gradeLevel,
                                        residencyCode,
                                        residencyLabel(residencyCode)));
                        aAcc.add(genEdFte, sharedTimeFte);
                    }

                    BigDecimal wsBContribution = sec52Fte.add(sec53aFte).setScale(4, RoundingMode.HALF_UP);
                    if (wsBContribution.compareTo(ZERO_FTE) > 0) {
                        wsBHeadcount++;
                        String disKey = disabilityCode == null ? "UNSPEC" : disabilityCode;
                        String progKey = programCode == null ? "UNSPEC" : programCode;
                        String spKey = buildingCode + "|" + gradeLevel + "|" + disKey + "|" + progKey;
                        WsBAccum spAcc = wsBMap.computeIfAbsent(
                                spKey,
                                k -> new WsBAccum(
                                        buildingCode,
                                        schoolName,
                                        gradeLevel,
                                        disabilityCode == null ? "" : disabilityCode,
                                        programCode == null ? "" : programCode));
                        spAcc.add(sec52Fte, sec53aFte);
                    }
                }
            }
        }

        List<BuildingSummaryRow> buildings = buildingMap.values().stream()
                .map(BuildingAccum::toRow)
                .sorted(Comparator.comparing(BuildingSummaryRow::buildingCode)
                        .thenComparing(BuildingSummaryRow::schoolName))
                .toList();

        List<WorksheetARow> wsARows = wsAMap.values().stream()
                .map(WsAAccum::toRow)
                .sorted(Comparator.comparing(WorksheetARow::buildingCode)
                        .thenComparing(WorksheetARow::gradeLevel)
                        .thenComparing(WorksheetARow::residencyCode))
                .toList();

        List<WorksheetBRow> wsBRows = wsBMap.values().stream()
                .map(WsBAccum::toRow)
                .sorted(Comparator.comparing(WorksheetBRow::buildingCode)
                        .thenComparing(WorksheetBRow::gradeLevel)
                        .thenComparing(WorksheetBRow::disabilityCode)
                        .thenComparing(WorksheetBRow::programCode))
                .toList();

        BigDecimal totalFte = totalGenEd.add(totalShared).add(totalSec52).add(totalSec53a)
                .setScale(4, RoundingMode.HALF_UP);
        Ds4061Summary summary = new Ds4061Summary(
                totalHeadcount,
                totalGenEd.setScale(4, RoundingMode.HALF_UP),
                totalSec52.setScale(4, RoundingMode.HALF_UP),
                totalSec53a.setScale(4, RoundingMode.HALF_UP),
                totalShared.setScale(4, RoundingMode.HALF_UP),
                totalFte,
                buildings);

        return new ComputedPacket(summary, wsAHeadcount, wsBHeadcount, wsARows, wsBRows);
    }

    private static boolean isSection53aPlacement(
            String residencyCode,
            String programCode,
            JsonNode enrollmentJson,
            JsonNode iepJson) {
        if (residencyCode != null && SEC53A_RESIDENCY_CODES.contains(residencyCode.strip())) {
            return true;
        }
        if (programCode != null && SEC53A_PROGRAM_CODES.contains(programCode.strip())) {
            return true;
        }
        return hasSec53aMarker(enrollmentJson) || hasSec53aMarker(iepJson);
    }

    private static boolean hasSec53aMarker(JsonNode node) {
        if (node == null || !node.isObject()) {
            return false;
        }
        if (jsonBool(node, "section_53a") || jsonBool(node, "sec53a")) {
            return true;
        }
        JsonNode funding = node.get("funding_section");
        if (funding == null || funding.isNull()) {
            return false;
        }
        String text = funding.asString();
        return text != null && "53a".equalsIgnoreCase(text.strip());
    }

    private static boolean jsonBool(JsonNode node, String field) {
        JsonNode val = node.get(field);
        if (val == null || val.isNull()) {
            return false;
        }
        if (val.isBoolean()) {
            return val.asBoolean();
        }
        String text = val.asString();
        return text != null && ("true".equalsIgnoreCase(text.strip()) || "1".equals(text.strip()));
    }

    // ---- Persistence & Query Helpers --------------------------------------------------------------------

    private static void upsertWorksheetRow(
            Connection conn,
            long auditId,
            String formCode,
            int headcount,
            BigDecimal genEdFte,
            BigDecimal spedSec52Fte,
            BigDecimal spedSec53aFte,
            BigDecimal sharedTimeFte,
            BigDecimal totalFte,
            String breakdownJson,
            String packetSha256,
            long actorUserId) throws SQLException {
        Long existingId = null;
        try (PreparedStatement find = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.count_day_worksheets
                WHERE audit_id = ?
                  AND school_id IS NULL
                  AND form_code COLLATE DATABASE_DEFAULT = ?
                ORDER BY id ASC
                """)) {
            find.setLong(1, auditId);
            find.setString(2, formCode);
            try (ResultSet rs = find.executeQuery()) {
                if (rs.next()) {
                    existingId = rs.getLong("id");
                }
            }
        }

        if (existingId != null) {
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.count_day_worksheets
                    SET headcount = ?,
                        gen_ed_fte = ?,
                        sped_sec52_fte = ?,
                        sped_sec53a_fte = ?,
                        shared_time_fte = ?,
                        total_fte = ?,
                        breakdown_json = ?,
                        packet_sha256 = ?,
                        status = N'draft',
                        prepared_by_user_id = ?,
                        prepared_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setInt(1, headcount);
                upd.setBigDecimal(2, genEdFte.setScale(4, RoundingMode.HALF_UP));
                upd.setBigDecimal(3, spedSec52Fte.setScale(4, RoundingMode.HALF_UP));
                upd.setBigDecimal(4, spedSec53aFte.setScale(4, RoundingMode.HALF_UP));
                upd.setBigDecimal(5, sharedTimeFte.setScale(4, RoundingMode.HALF_UP));
                upd.setBigDecimal(6, totalFte.setScale(4, RoundingMode.HALF_UP));
                upd.setString(7, breakdownJson);
                upd.setString(8, packetSha256);
                upd.setLong(9, actorUserId);
                upd.setLong(10, existingId);
                upd.executeUpdate();
            }
        } else {
            try (PreparedStatement ins = conn.prepareStatement("""
                    INSERT INTO dbo.count_day_worksheets
                        (audit_id, school_id, form_code, headcount,
                         gen_ed_fte, sped_sec52_fte, sped_sec53a_fte, shared_time_fte, total_fte,
                         breakdown_json, packet_sha256, status, prepared_by_user_id, prepared_at)
                    VALUES (?, NULL, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'draft', ?, SYSUTCDATETIME())
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ins.setLong(1, auditId);
                ins.setString(2, formCode);
                ins.setInt(3, headcount);
                ins.setBigDecimal(4, genEdFte.setScale(4, RoundingMode.HALF_UP));
                ins.setBigDecimal(5, spedSec52Fte.setScale(4, RoundingMode.HALF_UP));
                ins.setBigDecimal(6, spedSec53aFte.setScale(4, RoundingMode.HALF_UP));
                ins.setBigDecimal(7, sharedTimeFte.setScale(4, RoundingMode.HALF_UP));
                ins.setBigDecimal(8, totalFte.setScale(4, RoundingMode.HALF_UP));
                ins.setString(9, breakdownJson);
                ins.setString(10, packetSha256);
                ins.setLong(11, actorUserId);
                ins.executeUpdate();
            }
        }
    }

    private static List<WorksheetRow> listWorksheetsInternal(Connection conn, long auditId) throws SQLException {
        String sql = """
                SELECT w.id, w.audit_id, w.school_id, sch.name AS school_name, sch.state_school_code AS building_code,
                       w.form_code, w.headcount, w.gen_ed_fte, w.sped_sec52_fte, w.sped_sec53a_fte,
                       w.shared_time_fte, w.total_fte, w.breakdown_json, w.packet_sha256, w.status,
                       w.prepared_by_user_id, w.prepared_at, w.certified_by_user_id,
                       cu.display_name AS certified_by_name, w.certified_at
                FROM dbo.count_day_worksheets AS w
                LEFT JOIN dbo.schools AS sch ON sch.id = w.school_id
                LEFT JOIN dbo.users AS cu ON cu.id = w.certified_by_user_id
                WHERE w.audit_id = ?
                ORDER BY CASE w.form_code COLLATE DATABASE_DEFAULT
                             WHEN N'ds4061' THEN 1
                             WHEN N'worksheet_a' THEN 2
                             WHEN N'worksheet_b' THEN 3
                             ELSE 4
                         END,
                         CASE WHEN w.school_id IS NULL THEN 0 ELSE 1 END,
                         w.id ASC
                """;
        List<WorksheetRow> rows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, auditId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(mapWorksheetRow(rs));
                }
            }
        }
        return rows;
    }

    private static WorksheetRow loadWorksheetById(Connection conn, long worksheetId) throws SQLException {
        String sql = """
                SELECT w.id, w.audit_id, w.school_id, sch.name AS school_name, sch.state_school_code AS building_code,
                       w.form_code, w.headcount, w.gen_ed_fte, w.sped_sec52_fte, w.sped_sec53a_fte,
                       w.shared_time_fte, w.total_fte, w.breakdown_json, w.packet_sha256, w.status,
                       w.prepared_by_user_id, w.prepared_at, w.certified_by_user_id,
                       cu.display_name AS certified_by_name, w.certified_at
                FROM dbo.count_day_worksheets AS w
                LEFT JOIN dbo.schools AS sch ON sch.id = w.school_id
                LEFT JOIN dbo.users AS cu ON cu.id = w.certified_by_user_id
                WHERE w.id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, worksheetId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapWorksheetRow(rs) : null;
            }
        }
    }

    private static WorksheetRow mapWorksheetRow(ResultSet rs) throws SQLException {
        return new WorksheetRow(
                rs.getLong("id"),
                rs.getLong("audit_id"),
                getNullableLong(rs, "school_id"),
                rs.getString("school_name"),
                rs.getString("building_code"),
                rs.getString("form_code"),
                rs.getInt("headcount"),
                rs.getBigDecimal("gen_ed_fte").setScale(4, RoundingMode.HALF_UP),
                rs.getBigDecimal("sped_sec52_fte").setScale(4, RoundingMode.HALF_UP),
                rs.getBigDecimal("sped_sec53a_fte").setScale(4, RoundingMode.HALF_UP),
                rs.getBigDecimal("shared_time_fte").setScale(4, RoundingMode.HALF_UP),
                rs.getBigDecimal("total_fte").setScale(4, RoundingMode.HALF_UP),
                rs.getString("breakdown_json"),
                trimToNull(rs.getString("packet_sha256")),
                rs.getString("status"),
                getNullableLong(rs, "prepared_by_user_id"),
                toUtcInstant(rs.getTimestamp("prepared_at")),
                getNullableLong(rs, "certified_by_user_id"),
                rs.getString("certified_by_name"),
                toUtcInstant(rs.getTimestamp("certified_at")));
    }

    private static AuditMeta loadAuditMeta(Connection conn, long auditId) throws SQLException {
        String sql = """
                SELECT a.id, a.school_year_id, sy.name AS school_year_name, a.cycle_kind, a.count_date, a.status
                FROM dbo.count_day_audits AS a
                JOIN dbo.school_years AS sy ON sy.id = a.school_year_id
                WHERE a.id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, auditId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new AuditMeta(
                        rs.getLong("id"),
                        rs.getLong("school_year_id"),
                        rs.getString("school_year_name"),
                        rs.getString("cycle_kind"),
                        rs.getDate("count_date").toLocalDate(),
                        rs.getString("status"));
            }
        }
    }

    private static DistrictHeader loadDistrictHeader(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT TOP (1) name, state_district_code FROM dbo.districts ORDER BY id ASC");
                ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                String name = rs.getString("name");
                String code = rs.getString("state_district_code");
                return new DistrictHeader(
                        (name == null || name.isBlank()) ? "Michigan School District" : name,
                        code == null ? "" : code,
                        "",
                        "");
            }
        }
        return new DistrictHeader("Michigan School District", "", "", "");
    }

    // ---- Authorization ----------------------------------------------------------------------------------

    private void requireCalculateAccess(DataSource ds, long actorUserId) {
        if (!hasAnyPermission(ds, actorUserId, List.of(
                "attendance.count_day_audit",
                "attendance.count_day_certify",
                "state_reporting.cepi_manage",
                "state_reporting.cepi_certify"))) {
            throw new CountDayAccessDeniedException(
                    "You are not authorized to calculate Form DS-4061 / Worksheet A & B packets.");
        }
    }

    private void requireCertifyAccess(DataSource ds, long actorUserId) {
        if (!hasAnyPermission(ds, actorUserId, List.of(
                "attendance.count_day_certify",
                "state_reporting.cepi_certify"))) {
            throw new CountDayAccessDeniedException(
                    "You are not authorized to certify Form DS-4061 / Worksheet A & B packets.");
        }
    }

    private boolean hasAnyPermission(DataSource ds, long actorUserId, List<String> permissionKeys) {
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
            throw new IllegalStateException("Failed to evaluate worksheet permission.", e);
        }
    }

    // ---- Internal Accumulators & Helpers ----------------------------------------------------------------

    private record AuditMeta(
            long id,
            long schoolYearId,
            String schoolYearName,
            String cycleKind,
            LocalDate countDate,
            String status) {}

    private record ComputedPacket(
            Ds4061Summary ds4061,
            int wsAHeadcount,
            int wsBHeadcount,
            List<WorksheetARow> worksheetARows,
            List<WorksheetBRow> worksheetBRows) {}

    private static final class BuildingAccum {
        final String buildingCode;
        final String schoolName;
        int headcount = 0;
        BigDecimal genEd = ZERO_FTE;
        BigDecimal sec52 = ZERO_FTE;
        BigDecimal sec53a = ZERO_FTE;
        BigDecimal shared = ZERO_FTE;

        BuildingAccum(String buildingCode, String schoolName) {
            this.buildingCode = buildingCode;
            this.schoolName = schoolName;
        }

        void add(BigDecimal g, BigDecimal s52, BigDecimal s53a, BigDecimal sh) {
            headcount++;
            genEd = genEd.add(g);
            sec52 = sec52.add(s52);
            sec53a = sec53a.add(s53a);
            shared = shared.add(sh);
        }

        BuildingSummaryRow toRow() {
            BigDecimal total = genEd.add(sec52).add(sec53a).add(shared).setScale(4, RoundingMode.HALF_UP);
            return new BuildingSummaryRow(
                    buildingCode,
                    schoolName,
                    headcount,
                    genEd.setScale(4, RoundingMode.HALF_UP),
                    sec52.setScale(4, RoundingMode.HALF_UP),
                    sec53a.setScale(4, RoundingMode.HALF_UP),
                    shared.setScale(4, RoundingMode.HALF_UP),
                    total);
        }
    }

    private static final class WsAAccum {
        final String buildingCode;
        final String schoolName;
        final String gradeLevel;
        final String residencyCode;
        final String residencyLabel;
        int headcount = 0;
        BigDecimal genEd = ZERO_FTE;
        BigDecimal shared = ZERO_FTE;

        WsAAccum(
                String buildingCode,
                String schoolName,
                String gradeLevel,
                String residencyCode,
                String residencyLabel) {
            this.buildingCode = buildingCode;
            this.schoolName = schoolName;
            this.gradeLevel = gradeLevel;
            this.residencyCode = residencyCode;
            this.residencyLabel = residencyLabel;
        }

        void add(BigDecimal g, BigDecimal sh) {
            headcount++;
            genEd = genEd.add(g);
            shared = shared.add(sh);
        }

        WorksheetARow toRow() {
            BigDecimal total = genEd.add(shared).setScale(4, RoundingMode.HALF_UP);
            return new WorksheetARow(
                    buildingCode,
                    schoolName,
                    gradeLevel,
                    residencyCode,
                    residencyLabel,
                    headcount,
                    genEd.setScale(4, RoundingMode.HALF_UP),
                    shared.setScale(4, RoundingMode.HALF_UP),
                    total);
        }
    }

    private static final class WsBAccum {
        final String buildingCode;
        final String schoolName;
        final String gradeLevel;
        final String disabilityCode;
        final String programCode;
        int sec52Count = 0;
        BigDecimal sec52Fte = ZERO_FTE;
        int sec53aCount = 0;
        BigDecimal sec53aFte = ZERO_FTE;

        WsBAccum(
                String buildingCode,
                String schoolName,
                String gradeLevel,
                String disabilityCode,
                String programCode) {
            this.buildingCode = buildingCode;
            this.schoolName = schoolName;
            this.gradeLevel = gradeLevel;
            this.disabilityCode = disabilityCode;
            this.programCode = programCode;
        }

        void add(BigDecimal s52, BigDecimal s53a) {
            if (s52.compareTo(ZERO_FTE) > 0) {
                sec52Count++;
                sec52Fte = sec52Fte.add(s52);
            }
            if (s53a.compareTo(ZERO_FTE) > 0) {
                sec53aCount++;
                sec53aFte = sec53aFte.add(s53a);
            }
        }

        WorksheetBRow toRow() {
            BigDecimal total = sec52Fte.add(sec53aFte).setScale(4, RoundingMode.HALF_UP);
            return new WorksheetBRow(
                    buildingCode,
                    schoolName,
                    gradeLevel,
                    disabilityCode,
                    programCode,
                    sec52Count,
                    sec52Fte.setScale(4, RoundingMode.HALF_UP),
                    sec53aCount,
                    sec53aFte.setScale(4, RoundingMode.HALF_UP),
                    total);
        }
    }

    private <T> List<T> parseBreakdown(String json, TypeReference<List<T>> typeRef) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return jsonMapper.readValue(json, typeRef);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private JsonNode parseJsonSafe(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return jsonMapper.readTree(raw);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static WorksheetRow findByForm(List<WorksheetRow> rows, String formCode) {
        for (WorksheetRow row : rows) {
            if (row.schoolId() == null && formCode.equalsIgnoreCase(row.formCode())) {
                return row;
            }
        }
        return null;
    }

    private static String residencyLabel(String code) {
        if (code == null || code.isBlank()) {
            return "Resident";
        }
        return switch (code.strip()) {
            case "14" -> "Resident";
            case "02" -> "Section 105 Schools of Choice";
            case "03" -> "Section 105c Schools of Choice";
            case "04" -> "Nonresident (Cooperative / Release)";
            case "06" -> "Nonpublic Shared-Time";
            case "07" -> "Nonresident Tuition";
            case "08" -> "Home-Schooled Nonpublic";
            case "09" -> "Section 53a Court-Placed";
            case "10" -> "Section 53a State Agency";
            case "11" -> "Section 53a Residential";
            default -> "Residency Code " + code.strip();
        };
    }

    private static String formatCycleLabel(String cycleKind) {
        if (cycleKind == null) {
            return "Pupil Membership Count";
        }
        return switch (cycleKind.strip().toLowerCase(Locale.ROOT)) {
            case "fall_october" -> "Fall October Count";
            case "spring_february" -> "Spring February Count";
            default -> cycleKind.strip();
        };
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable in JVM.", e);
        }
    }

    private static Instant toUtcInstant(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }

    private static Long getNullableLong(ResultSet rs, String col) throws SQLException {
        long val = rs.getLong(col);
        return rs.wasNull() ? null : val;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
