package org.hydrogen.domain.assets;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.TabularReportDocument;
import org.hydrogen.domain.assets.AssetAccessService.DeskAccess;
import org.hydrogen.domain.assets.AssetModels.ActiveAssignmentSummary;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Zero-egress PDF document generator for 1:1 Devices, Chromebooks &amp; Asset Tracking ({@code V032}),
 * rendered directly through {@link PdfDocumentRenderer} (OpenHTMLtoPDF with XXE lock, fail-closed URI
 * resolver, LiberationSans CMAP check, and sanitized {@code Hydrogen SIS} metadata).
 *
 * <p>Uses plain ASCII/Latin badges ({@code [YES]}, {@code [NO]}, {@code [ ]}) so every glyph passes
 * the embedded font CMAP verification unconditionally.
 */
public class AssetPdfService {

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US);

    private final AssetAccessService access;
    private final PdfDocumentRenderer renderer;
    private final Clock clock;
    private final ZoneId districtZone;

    public AssetPdfService(
            AssetAccessService access,
            PdfDocumentRenderer renderer,
            Clock clock,
            ZoneId districtZone) {
        this.access = Objects.requireNonNull(access, "access");
        this.renderer = Objects.requireNonNull(renderer, "renderer");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    /**
     * 1. Checkout Receipt PDF ({@code GET /assets/assignments/{assignmentId}/receipt/pdf}).
     */
    public byte[] renderCheckoutReceiptPdf(
            DataSource ds, long actorUserId, String districtName, long assignmentId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || (!desk.canDesk() && !desk.canKioskScan() && !desk.canViewStudent())) {
            throw new SecurityException("Not authorized to print asset checkout receipts.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        record Row(
                long assignmentId, long schoolId, String schoolName, String buildingCode, String schoolYearName,
                String assetTag, String serialNumber, String category, String manufacturer, String modelName,
                String conditionGrade, int replacementCents, int chargerCents,
                String assignmentKind, Timestamp checkedOutAt, Date dueOn,
                boolean chargerIssued, boolean caseIssued,
                Long studentId, String sisId, String firstName, String lastName, String gradeLevel,
                String aupStatus, boolean adpEnrolled) {}

        Row row = jdbc.sql("""
                SELECT aa.id AS assignment_id, aa.school_id, sc.name AS school_name, sc.state_school_code,
                       sy.name AS school_year_name,
                       a.asset_tag, a.serial_number, a.category, am.manufacturer, am.model_name,
                       a.condition_grade, am.default_replacement_cost_cents, am.default_charger_cost_cents,
                       aa.assignment_kind, aa.checked_out_at, aa.due_on, aa.charger_issued, aa.case_issued,
                       aa.student_id, st.sis_id, st.first_name, st.last_name, st.grade_level,
                       COALESCE(agr.aup_status, N'pending') AS aup_status,
                       ISNULL(agr.adp_enrolled, CAST(0 AS BIT)) AS adp_enrolled
                FROM dbo.asset_assignments AS aa
                JOIN dbo.assets AS a ON a.id = aa.asset_id
                JOIN dbo.asset_models AS am ON am.id = a.model_id
                JOIN dbo.schools AS sc ON sc.id = aa.school_id
                JOIN dbo.school_years AS sy ON sy.id = aa.school_year_id
                LEFT JOIN dbo.students AS st ON st.id = aa.student_id
                LEFT JOIN dbo.asset_agreements AS agr
                    ON agr.student_id = aa.student_id AND agr.school_year_id = aa.school_year_id
                WHERE aa.id = ?
                """)
                .param(assignmentId)
                .query((rs, n) -> {
                    long stId = rs.getLong("student_id");
                    boolean stNull = rs.wasNull();
                    return new Row(
                            rs.getLong("assignment_id"), rs.getLong("school_id"),
                            rs.getString("school_name"), rs.getString("state_school_code"),
                            rs.getString("school_year_name"),
                            rs.getString("asset_tag"), rs.getString("serial_number"),
                            rs.getString("category"), rs.getString("manufacturer"), rs.getString("model_name"),
                            rs.getString("condition_grade"),
                            rs.getInt("default_replacement_cost_cents"), rs.getInt("default_charger_cost_cents"),
                            rs.getString("assignment_kind"), rs.getTimestamp("checked_out_at"), rs.getDate("due_on"),
                            rs.getBoolean("charger_issued"), rs.getBoolean("case_issued"),
                            stNull ? null : stId, rs.getString("sis_id"),
                            rs.getString("first_name"), rs.getString("last_name"), rs.getString("grade_level"),
                            rs.getString("aup_status"), rs.getBoolean("adp_enrolled"));
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Assignment not found."));

        if (!desk.allowsSchool(row.schoolId())) {
            throw new SecurityException("Not authorized to print a receipt for another school.");
        }

        String modelDisplay = combineManufacturerModel(row.manufacturer(), row.modelName());
        String borrower = row.studentId() != null
                ? sanitizeAscii(row.firstName() + " " + row.lastName())
                : "Staff borrower";
        String checkoutDate = row.checkedOutAt() == null
                ? LocalDate.now(clock.withZone(districtZone)).format(DATE_FMT)
                : row.checkedOutAt().toInstant().atZone(districtZone).toLocalDate().format(DATE_FMT);
        String dueText = row.dueOn() == null ? "End of school year" : row.dueOn().toLocalDate().format(DATE_FMT);

        List<List<String>> rows = List.of(
                List.of("Student Name", borrower),
                List.of("Student ID / Grade", safe(row.sisId()) + " / Grade " + safe(row.gradeLevel())),
                List.of("School / Year", safe(row.schoolName()) + " / " + safe(row.schoolYearName())),
                List.of("Asset Tag", safe(row.assetTag())),
                List.of("Serial Number", safe(row.serialNumber())),
                List.of("Category / Model", AssetModels.categoryLabel(row.category()) + " - " + modelDisplay),
                List.of("Assignment Kind", AssetModels.assignmentKindLabel(row.assignmentKind())),
                List.of("Checkout Date / Due Date", checkoutDate + " / " + dueText),
                List.of("Condition at Checkout", safe(row.conditionGrade())),
                List.of("Accessories Checklist",
                        "Charger: " + (row.chargerIssued() ? "[YES]" : "[NO]")
                                + "   Case: " + (row.caseIssued() ? "[YES]" : "[NO]")),
                List.of("Agreement / Damage Plan",
                        "AUP: " + safe(row.aupStatus())
                                + "   ADP: " + (row.adpEnrolled() ? "[ENROLLED]" : "[NOT ENROLLED]")),
                List.of("Replacement Cost Notice",
                        "Device: " + AssetModels.formatCents(row.replacementCents())
                                + "   Charger: " + AssetModels.formatCents(row.chargerCents())),
                List.of("Student Signature / Date", "________________________________________   Date: ____________"),
                List.of("Guardian Signature / Date", "________________________________________   Date: ____________"));

        TabularReportDocument doc = new TabularReportDocument(
                "Equipment Checkout Receipt",
                "Assignment #" + row.assignmentId() + " - Asset Tag " + safe(row.assetTag()),
                clock.instant(),
                new DistrictHeader(safeDistrict(districtName), "", safe(row.schoolName()), safe(row.buildingCode())),
                List.of("Field", "Details"),
                rows);
        return renderer.renderPdf(doc);
    }

    /**
     * 2. Batch June Collection Checklist PDF ({@code GET /assets/sessions/{sessionId}/checklist/pdf}).
     */
    public byte[] renderCollectionChecklistPdf(
            DataSource ds, long actorUserId, String districtName, long sessionId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireDeskAccess(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);

        record SessionMeta(long id, long schoolId, String schoolName, String buildingCode,
                           String title, String kind, String yearName) {}
        SessionMeta meta = jdbc.sql("""
                SELECT cs.id, cs.school_id, sc.name AS school_name, sc.state_school_code,
                       cs.title, cs.session_kind, sy.name AS year_name
                FROM dbo.asset_collection_sessions AS cs
                JOIN dbo.schools AS sc ON sc.id = cs.school_id
                JOIN dbo.school_years AS sy ON sy.id = cs.school_year_id
                WHERE cs.id = ?
                """)
                .param(sessionId)
                .query((rs, n) -> new SessionMeta(
                        rs.getLong("id"), rs.getLong("school_id"), rs.getString("school_name"),
                        rs.getString("state_school_code"), rs.getString("title"),
                        rs.getString("session_kind"), rs.getString("year_name")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Collection session not found."));

        if (!desk.allowsSchool(meta.schoolId())) {
            throw new SecurityException("Not authorized to print a checklist for another school.");
        }

        List<List<String>> rows = jdbc.sql("""
                SELECT st.grade_level, st.last_name, st.first_name, st.sis_id,
                       a.asset_tag, a.serial_number, am.manufacturer, am.model_name,
                       aa.charger_issued, aa.case_issued
                FROM dbo.asset_assignments AS aa
                JOIN dbo.assets AS a ON a.id = aa.asset_id
                JOIN dbo.asset_models AS am ON am.id = a.model_id
                JOIN dbo.students AS st ON st.id = aa.student_id
                WHERE aa.school_id = ?
                  AND aa.returned_at IS NULL
                ORDER BY st.grade_level, st.last_name, st.first_name, a.asset_tag
                """)
                .param(meta.schoolId())
                .query((rs, n) -> {
                    String student = sanitizeAscii(rs.getString("last_name") + ", " + rs.getString("first_name"))
                            + " (" + safe(rs.getString("sis_id")) + ")";
                    String model = combineManufacturerModel(rs.getString("manufacturer"), rs.getString("model_name"));
                    String checks = "[ ] Dev  "
                            + (rs.getBoolean("charger_issued") ? "[ ] Chg  " : "")
                            + (rs.getBoolean("case_issued") ? "[ ] Case  " : "")
                            + "[ ] Good  [ ] Dmg ___";
                    return List.of(
                            safe(rs.getString("grade_level")),
                            student,
                            safe(rs.getString("asset_tag")),
                            safe(rs.getString("serial_number")),
                            model,
                            checks,
                            "______");
                })
                .list();

        if (rows.isEmpty()) {
            rows = List.of(List.of("-", "No currently checked-out items at this school.", "-", "-", "-", "-", "-"));
        }

        TabularReportDocument doc = new TabularReportDocument(
                "Equipment Collection Checklist",
                sanitizeAscii(meta.title()) + " - " + safe(meta.schoolName()) + " (" + safe(meta.yearName()) + ")",
                clock.instant(),
                new DistrictHeader(safeDistrict(districtName), "", safe(meta.schoolName()), safe(meta.buildingCode())),
                List.of("Grade", "Student", "Asset Tag", "Serial", "Model", "Collection Check", "Initials"),
                rows);
        return renderer.renderPdf(doc);
    }

    /**
     * 3. Withdrawal / Transfer Equipment Clearance Slip PDF
     * ({@code GET /students/{studentId}/assets/clearance/pdf} and {@code GET /assets/withdrawals/slip?student=...}).
     */
    public byte[] renderWithdrawalClearanceSlipPdf(
            DataSource ds, long actorUserId, String districtName, long studentId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled()
                || (!desk.canWithdrawalClearance() && !desk.canViewStudent() && !desk.canDesk())) {
            throw new SecurityException("Not authorized to print withdrawal clearance slips.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        record Stu(long id, String sisId, String firstName, String lastName, String gradeLevel,
                   long schoolId, String schoolName, String buildingCode, String status) {}
        Stu stu = jdbc.sql("""
                SELECT st.id, st.sis_id, st.first_name, st.last_name, st.grade_level,
                       st.school_id, sc.name AS school_name, sc.state_school_code, st.status
                FROM dbo.students AS st
                JOIN dbo.schools AS sc ON sc.id = st.school_id
                WHERE st.id = ?
                """)
                .param(studentId)
                .query((rs, n) -> new Stu(
                        rs.getLong("id"), rs.getString("sis_id"), rs.getString("first_name"),
                        rs.getString("last_name"), rs.getString("grade_level"),
                        rs.getLong("school_id"), rs.getString("school_name"),
                        rs.getString("state_school_code"), rs.getString("status")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found."));

        LocalDate today = LocalDate.now(clock.withZone(districtZone));
        List<ActiveAssignmentSummary> items = AssetInventoryService.loadActiveAssignmentsForStudent(jdbc, studentId, today);
        boolean allowed = desk.allowsSchool(stu.schoolId())
                || items.stream().anyMatch(i -> desk.allowsSchool(i.schoolId()));
        if (!allowed) {
            throw new SecurityException("Not authorized to print a clearance slip for another school.");
        }

        List<List<String>> rows = new ArrayList<>();
        int totalCents = 0;
        for (ActiveAssignmentSummary item : items) {
            totalCents += Math.max(0, item.replacementCostCents());
            String accessories = (item.chargerIssued() ? "Charger " : "") + (item.caseIssued() ? "Case" : "");
            if (accessories.isBlank()) {
                accessories = "None";
            }
            rows.add(List.of(
                    safe(item.assetTag()),
                    safe(item.serialNumber()),
                    AssetModels.categoryLabel(item.category()) + " - " + sanitizeAscii(item.modelDisplay()),
                    accessories.trim(),
                    AssetModels.formatCents(item.replacementCostCents()),
                    "[ ] Returned   [ ] Missing"));
        }
        if (rows.isEmpty()) {
            rows.add(List.of("CLEARED", "-", "No unreturned district equipment on file.", "-", "$0.00", "[YES] Cleared"));
        } else {
            rows.add(List.of(
                    "TOTAL",
                    items.size() + " item(s)",
                    "Return equipment to Tech Desk or Media Center",
                    "",
                    AssetModels.formatCents(totalCents),
                    "Tech Sign-Off: ______________"));
        }

        String subtitle = sanitizeAscii(stu.firstName() + " " + stu.lastName())
                + " | Student ID " + safe(stu.sisId())
                + " | Grade " + safe(stu.gradeLevel())
                + " | Status: " + safe(stu.status())
                + " | Issued " + today.format(DATE_FMT);

        TabularReportDocument doc = new TabularReportDocument(
                "Equipment Withdrawal Clearance Slip",
                subtitle,
                clock.instant(),
                new DistrictHeader(safeDistrict(districtName), "", safe(stu.schoolName()), safe(stu.buildingCode())),
                List.of("Asset Tag", "Serial", "Equipment", "Accessories", "Est. Value", "Tech Desk Verification"),
                rows);
        return renderer.renderPdf(doc);
    }

    private static String combineManufacturerModel(String mfg, String model) {
        String cleanMfg = sanitizeAscii(mfg);
        String cleanModel = sanitizeAscii(model);
        if (!cleanMfg.isEmpty() && !cleanModel.toLowerCase(Locale.ROOT).startsWith(cleanMfg.toLowerCase(Locale.ROOT))) {
            return cleanMfg + " " + cleanModel;
        }
        return cleanModel;
    }

    private static String safeDistrict(String name) {
        String clean = sanitizeAscii(name);
        return clean.isEmpty() ? "Hydrogen School District" : clean;
    }

    private static String safe(String value) {
        String clean = sanitizeAscii(value);
        return clean.isEmpty() ? "-" : clean;
    }

    /** Strips non-Latin-1 characters outside LiberationSans basic coverage so PDF CMAP check never rejects. */
    private static String sanitizeAscii(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= 0x20 && c <= 0xFF) {
                sb.append(c);
            } else if (c == '\u2013' || c == '\u2014') {
                sb.append('-');
            } else if (c == '\u2018' || c == '\u2019') {
                sb.append('\'');
            } else if (c == '\u201C' || c == '\u201D') {
                sb.append('"');
            } else if (c == '\u00B7') {
                sb.append('-');
            } else if (Character.isWhitespace(c)) {
                sb.append(' ');
            }
        }
        return sb.toString().trim();
    }
}
