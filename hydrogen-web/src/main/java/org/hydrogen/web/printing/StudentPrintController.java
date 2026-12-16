package org.hydrogen.web.printing;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.FirstDaySheetDocument;
import org.hydrogen.documents.FirstDaySheetDocument.FirstDayStudentCard;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.StudentSchedulePacketDocument;
import org.hydrogen.documents.StudentSchedulePacketDocument.LayoutMode;
import org.hydrogen.documents.StudentSchedulePacketDocument.ScheduleRow;
import org.hydrogen.documents.StudentSchedulePacketDocument.StudentScheduleCard;
import org.hydrogen.domain.district.DistrictSettingsModels.DistrictTerminology;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.printing.StudentPrintPacketModels.PrintCenterSnapshot;
import org.hydrogen.domain.printing.StudentPrintPacketModels.PrintFilter;
import org.hydrogen.domain.printing.StudentPrintPacketModels.PrintableStudentPacket;
import org.hydrogen.domain.printing.StudentPrintPacketModels.ScheduleEntry;
import org.hydrogen.domain.printing.StudentPrintPacketModels.SortOrder;
import org.hydrogen.domain.printing.StudentPrintPacketService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.hydrogen.web.ui.shell.UiShellContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;

/**
 * Bulk Print Center and single-student print endpoints for Student Schedules and First Day Sheets.
 *
 * <p>Every endpoint enforces signed-in staff access through {@link StudentScopeService}, carries
 * {@link AuditsStudentAccess}, and sets {@code Cache-Control: private, no-store}, {@code Vary: Cookie},
 * and {@code X-Content-Type-Options: nosniff}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "printing")
public class StudentPrintController {

    private static final String DEFAULT_WELCOME_HEADING = "Welcome to School · First Day Sheet";
    private static final String DEFAULT_WELCOME_MESSAGE =
            "Welcome back! Keep this sheet handy during your first week to check your classes, room numbers, "
                    + "dismissal bus route, and Student Portal sign-in instructions.";
    private static final String DEFAULT_APP_BOX_TITLE = "Hydrogen Mobile App — Coming Soon";
    private static final String DEFAULT_APP_BOX_MESSAGE =
            "Our mobile app for iOS and Android is on the way. Until it launches, open the portal link on your "
                    + "phone and tap Add to Home Screen.";

    private final TenantPoolManager pools;
    private final StudentScopeService studentScope;
    private final StudentPrintPacketService packetService;
    private final HomeReachService reachService;
    private final PdfDocumentRenderer pdfRenderer;

    public StudentPrintController(
            TenantPoolManager pools,
            StudentScopeService studentScope,
            StudentPrintPacketService packetService,
            ObjectProvider<HomeReachService> reachServiceProvider,
            ObjectProvider<PdfDocumentRenderer> pdfRendererProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
        this.packetService = Objects.requireNonNull(packetService, "packetService");
        this.reachService = reachServiceProvider != null ? reachServiceProvider.getIfAvailable() : null;
        this.pdfRenderer = pdfRendererProvider != null
                ? pdfRendererProvider.getIfAvailable(PdfDocumentRenderer::new)
                : new PdfDocumentRenderer();
    }

    // ---- Bulk Print Center Workspace -------------------------------------------------------------------

    @GetMapping("/printing")
    @AuditsStudentAccess(action = "viewed_print_center")
    public ModelAndView printCenter(
            @RequestParam(name = "tab", required = false, defaultValue = "schedules") String tab,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "termId", required = false) Long termId,
            @RequestParam(name = "gradeLevel", required = false) String gradeLevel,
            @RequestParam(name = "homeroomSectionId", required = false) Long homeroomSectionId,
            @RequestParam(name = "sortBy", required = false, defaultValue = "HOMEROOM") String sortByRaw,
            @RequestParam(name = "q", required = false) String searchQuery,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        DataSource ds = ds();
        requireStaffStudentScope(ds, actor);

        boolean firstDayTab = "first-day".equalsIgnoreCase(clean(tab));
        SortOrder sortOrder = parseSortOrder(sortByRaw);
        String cleanGrade = clean(gradeLevel);
        String cleanSearch = clean(searchQuery);

        PrintFilter filter = new PrintFilter(
                positiveOrNull(schoolId),
                positiveOrNull(schoolYearId),
                positiveOrNull(termId),
                cleanGrade,
                positiveOrNull(homeroomSectionId),
                List.of(),
                sortOrder,
                cleanSearch);

        PrintCenterSnapshot snapshot = packetService.loadCenter(ds, actor, filter);
        DistrictContactInfo districtInfo = loadDistrictContactInfo(ds, tenant().displayName());

        int withSchedulesCount = 0;
        int portalReadyCount = 0;
        Set<String> homeroomGroups = new LinkedHashSet<>();
        for (PrintableStudentPacket st : snapshot.students()) {
            if (!st.schedule().isEmpty()) {
                withSchedulesCount++;
            }
            if (st.portalProvisioned()) {
                portalReadyCount++;
            }
            String hr = clean(st.homeroomLabel());
            homeroomGroups.add(hr == null ? "Unassigned" : hr);
        }
        int preProvisioningCount = Math.max(0, snapshot.students().size() - portalReadyCount);

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", districtInfo.districtName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", buildCurrentPath(firstDayTab, filter));
        model.put("snapshot", snapshot);
        model.put("selectedSchoolId", filter.schoolId());
        model.put("selectedSchoolYearId", snapshot.selectedSchoolYearId());
        model.put("selectedTermId", snapshot.selectedTermId());
        model.put("selectedGrade", cleanGrade == null ? "" : cleanGrade);
        model.put("selectedHomeroomId", filter.homeroomSectionId());
        model.put("selectedSortBy", sortOrder);
        model.put("searchQuery", cleanSearch == null ? "" : cleanSearch);
        model.put("withSchedulesCount", withSchedulesCount);
        model.put("homeroomGroupCount", homeroomGroups.size());
        model.put("portalReadyCount", portalReadyCount);
        model.put("preProvisioningCount", preProvisioningCount);
        model.put("defaultPortalUrl", defaultPortalUrl(request));
        model.put("defaultSchoolPhone", districtInfo.phone());
        model.put("canViewReportCardPackets", canViewReportCardPackets(ds, actor));
        model.put("errorMessage", null);

        return new ModelAndView(firstDayTab ? "printing/first_day" : "printing/schedules", model);
    }

    // ---- Bulk Schedule Packet PDF & Browser Print Preview ----------------------------------------------

    @PostMapping("/printing/schedules/pdf")
    @AuditsStudentAccess(action = "downloaded_bulk_schedules_pdf")
    public ResponseEntity<byte[]> bulkSchedulesPdf(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "termId", required = false) Long termId,
            @RequestParam(name = "gradeLevel", required = false) String gradeLevel,
            @RequestParam(name = "homeroomSectionId", required = false) Long homeroomSectionId,
            @RequestParam(name = "sortBy", required = false, defaultValue = "HOMEROOM") String sortByRaw,
            @RequestParam(name = "q", required = false) String searchQuery,
            @RequestParam(name = "layoutMode", required = false, defaultValue = "ONE_PER_PAGE") String layoutModeRaw,
            @RequestParam(name = "includeHomeroomDividers", required = false) String includeHomeroomDividersRaw,
            @RequestParam(name = "includeBusSummary", required = false) String includeBusSummaryRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        DataSource ds = ds();
        requireStaffStudentScope(ds, actor);

        StudentSchedulePacketDocument doc = buildBulkScheduleDocument(
                ds,
                actor,
                schoolId,
                schoolYearId,
                termId,
                gradeLevel,
                homeroomSectionId,
                sortByRaw,
                searchQuery,
                layoutModeRaw,
                ticked(includeHomeroomDividersRaw),
                ticked(includeBusSummaryRaw));

        byte[] pdfBytes = pdfRenderer.renderPdf(doc);
        return pdfAttachment("student-schedules-packet.pdf", pdfBytes);
    }

    @PostMapping("/printing/schedules/preview")
    @AuditsStudentAccess(action = "previewed_bulk_schedules")
    public ModelAndView bulkSchedulesPreview(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "termId", required = false) Long termId,
            @RequestParam(name = "gradeLevel", required = false) String gradeLevel,
            @RequestParam(name = "homeroomSectionId", required = false) Long homeroomSectionId,
            @RequestParam(name = "sortBy", required = false, defaultValue = "HOMEROOM") String sortByRaw,
            @RequestParam(name = "q", required = false) String searchQuery,
            @RequestParam(name = "layoutMode", required = false, defaultValue = "ONE_PER_PAGE") String layoutModeRaw,
            @RequestParam(name = "includeHomeroomDividers", required = false) String includeHomeroomDividersRaw,
            @RequestParam(name = "includeBusSummary", required = false) String includeBusSummaryRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        DataSource ds = ds();
        requireStaffStudentScope(ds, actor);

        StudentSchedulePacketDocument doc = buildBulkScheduleDocument(
                ds,
                actor,
                schoolId,
                schoolYearId,
                termId,
                gradeLevel,
                homeroomSectionId,
                sortByRaw,
                searchQuery,
                layoutModeRaw,
                ticked(includeHomeroomDividersRaw),
                ticked(includeBusSummaryRaw));

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("document", doc);
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("backHref", "/printing");
        return new ModelAndView("printing/schedule_print", model);
    }

    // ---- Bulk First Day Sheets PDF & Browser Print Preview ---------------------------------------------

    @PostMapping("/printing/first-day/pdf")
    @AuditsStudentAccess(action = "downloaded_bulk_first_day_pdf")
    public ResponseEntity<byte[]> bulkFirstDayPdf(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "termId", required = false) Long termId,
            @RequestParam(name = "gradeLevel", required = false) String gradeLevel,
            @RequestParam(name = "homeroomSectionId", required = false) Long homeroomSectionId,
            @RequestParam(name = "sortBy", required = false, defaultValue = "HOMEROOM") String sortByRaw,
            @RequestParam(name = "q", required = false) String searchQuery,
            @RequestParam(name = "welcomeHeading", required = false) String welcomeHeading,
            @RequestParam(name = "welcomeMessage", required = false) String welcomeMessage,
            @RequestParam(name = "portalUrl", required = false) String portalUrl,
            @RequestParam(name = "schoolPhone", required = false) String schoolPhone,
            @RequestParam(name = "attendanceLine", required = false) String attendanceLine,
            @RequestParam(name = "appBoxTitle", required = false) String appBoxTitle,
            @RequestParam(name = "appBoxMessage", required = false) String appBoxMessage,
            @RequestParam(name = "includeSchedule", required = false) String includeScheduleRaw,
            @RequestParam(name = "includeBusSummary", required = false) String includeBusSummaryRaw,
            @RequestParam(name = "includeLoginGuide", required = false) String includeLoginGuideRaw,
            @RequestParam(name = "includeAppBox", required = false) String includeAppBoxRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        DataSource ds = ds();
        requireStaffStudentScope(ds, actor);

        FirstDaySheetDocument doc = buildBulkFirstDayDocument(
                ds,
                actor,
                request,
                schoolId,
                schoolYearId,
                termId,
                gradeLevel,
                homeroomSectionId,
                sortByRaw,
                searchQuery,
                welcomeHeading,
                welcomeMessage,
                portalUrl,
                schoolPhone,
                attendanceLine,
                appBoxTitle,
                appBoxMessage,
                ticked(includeScheduleRaw),
                ticked(includeBusSummaryRaw),
                ticked(includeLoginGuideRaw),
                ticked(includeAppBoxRaw));

        byte[] pdfBytes = pdfRenderer.renderPdf(doc);
        return pdfAttachment("first-day-sheets-packet.pdf", pdfBytes);
    }

    @PostMapping("/printing/first-day/preview")
    @AuditsStudentAccess(action = "previewed_bulk_first_day")
    public ModelAndView bulkFirstDayPreview(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "termId", required = false) Long termId,
            @RequestParam(name = "gradeLevel", required = false) String gradeLevel,
            @RequestParam(name = "homeroomSectionId", required = false) Long homeroomSectionId,
            @RequestParam(name = "sortBy", required = false, defaultValue = "HOMEROOM") String sortByRaw,
            @RequestParam(name = "q", required = false) String searchQuery,
            @RequestParam(name = "welcomeHeading", required = false) String welcomeHeading,
            @RequestParam(name = "welcomeMessage", required = false) String welcomeMessage,
            @RequestParam(name = "portalUrl", required = false) String portalUrl,
            @RequestParam(name = "schoolPhone", required = false) String schoolPhone,
            @RequestParam(name = "attendanceLine", required = false) String attendanceLine,
            @RequestParam(name = "appBoxTitle", required = false) String appBoxTitle,
            @RequestParam(name = "appBoxMessage", required = false) String appBoxMessage,
            @RequestParam(name = "includeSchedule", required = false) String includeScheduleRaw,
            @RequestParam(name = "includeBusSummary", required = false) String includeBusSummaryRaw,
            @RequestParam(name = "includeLoginGuide", required = false) String includeLoginGuideRaw,
            @RequestParam(name = "includeAppBox", required = false) String includeAppBoxRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        DataSource ds = ds();
        requireStaffStudentScope(ds, actor);

        FirstDaySheetDocument doc = buildBulkFirstDayDocument(
                ds,
                actor,
                request,
                schoolId,
                schoolYearId,
                termId,
                gradeLevel,
                homeroomSectionId,
                sortByRaw,
                searchQuery,
                welcomeHeading,
                welcomeMessage,
                portalUrl,
                schoolPhone,
                attendanceLine,
                appBoxTitle,
                appBoxMessage,
                ticked(includeScheduleRaw),
                ticked(includeBusSummaryRaw),
                ticked(includeLoginGuideRaw),
                ticked(includeAppBoxRaw));

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("document", doc);
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("backHref", "/printing?tab=first-day");
        return new ModelAndView("printing/first_day_print", model);
    }

    // ---- Individual 1-Click Student Print Endpoints ----------------------------------------------------

    @GetMapping("/students/{studentId}/schedule/pdf")
    @AuditsStudentAccess(action = "downloaded_student_schedule_pdf")
    public ResponseEntity<byte[]> singleStudentSchedulePdf(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "termId", required = false) Long termId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        DataSource ds = ds();
        PrintableStudentPacket packet = requireSingleStudentPacket(ds, actor, studentId, schoolYearId, termId);

        StudentSchedulePacketDocument doc = buildSingleScheduleDocument(ds, packet, schoolYearId, termId);
        byte[] pdfBytes = pdfRenderer.renderPdf(doc);
        String filename = "student-schedule-" + safeFilenamePart(packet.localId(), studentId) + ".pdf";
        return pdfAttachment(filename, pdfBytes);
    }

    @GetMapping("/students/{studentId}/schedule/print")
    @AuditsStudentAccess(action = "previewed_student_schedule")
    public ModelAndView singleStudentSchedulePrint(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "termId", required = false) Long termId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        DataSource ds = ds();
        PrintableStudentPacket packet = requireSingleStudentPacket(ds, actor, studentId, schoolYearId, termId);

        StudentSchedulePacketDocument doc = buildSingleScheduleDocument(ds, packet, schoolYearId, termId);
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("document", doc);
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("backHref", "/students/" + studentId + "/schedule");
        return new ModelAndView("printing/schedule_print", model);
    }

    @GetMapping("/students/{studentId}/first-day-sheet/pdf")
    @AuditsStudentAccess(action = "downloaded_student_first_day_pdf")
    public ResponseEntity<byte[]> singleStudentFirstDayPdf(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "termId", required = false) Long termId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        DataSource ds = ds();
        PrintableStudentPacket packet = requireSingleStudentPacket(ds, actor, studentId, schoolYearId, termId);

        FirstDaySheetDocument doc = buildSingleFirstDayDocument(ds, request, packet, schoolYearId, termId);
        byte[] pdfBytes = pdfRenderer.renderPdf(doc);
        String filename = "first-day-sheet-" + safeFilenamePart(packet.localId(), studentId) + ".pdf";
        return pdfAttachment(filename, pdfBytes);
    }

    @GetMapping("/students/{studentId}/first-day-sheet/print")
    @AuditsStudentAccess(action = "previewed_student_first_day")
    public ModelAndView singleStudentFirstDayPrint(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "termId", required = false) Long termId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        DataSource ds = ds();
        PrintableStudentPacket packet = requireSingleStudentPacket(ds, actor, studentId, schoolYearId, termId);

        FirstDaySheetDocument doc = buildSingleFirstDayDocument(ds, request, packet, schoolYearId, termId);
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("document", doc);
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("backHref", "/students/" + studentId + "/portal-access");
        return new ModelAndView("printing/first_day_print", model);
    }

    // ---- Document Builders -----------------------------------------------------------------------------

    private StudentSchedulePacketDocument buildBulkScheduleDocument(
            DataSource ds,
            long actor,
            Long schoolId,
            Long schoolYearId,
            Long termId,
            String gradeLevel,
            Long homeroomSectionId,
            String sortByRaw,
            String searchQuery,
            String layoutModeRaw,
            boolean includeHomeroomDividers,
            boolean includeBusSummary) {
        PrintFilter filter = new PrintFilter(
                positiveOrNull(schoolId),
                positiveOrNull(schoolYearId),
                positiveOrNull(termId),
                clean(gradeLevel),
                positiveOrNull(homeroomSectionId),
                List.of(),
                parseSortOrder(sortByRaw),
                clean(searchQuery));
        List<PrintableStudentPacket> packets = packetService.assembleBulk(ds, actor, filter);
        YearTermLabels labels = resolveYearTermLabels(ds, filter.schoolYearId(), filter.termId());
        DistrictHeader header = buildDistrictHeader(ds, filter.schoolId(), packets);
        String localIdLabel = activeLocalIdLabel();
        List<StudentScheduleCard> cards = packets.stream()
                .map(p -> toScheduleCard(p, localIdLabel))
                .toList();

        return new StudentSchedulePacketDocument(
                header,
                labels.schoolYearName(),
                labels.termLabel(),
                LocalDate.now(),
                parseLayoutMode(layoutModeRaw),
                includeHomeroomDividers,
                includeBusSummary,
                cards);
    }

    private FirstDaySheetDocument buildBulkFirstDayDocument(
            DataSource ds,
            long actor,
            HttpServletRequest request,
            Long schoolId,
            Long schoolYearId,
            Long termId,
            String gradeLevel,
            Long homeroomSectionId,
            String sortByRaw,
            String searchQuery,
            String welcomeHeading,
            String welcomeMessage,
            String portalUrl,
            String schoolPhone,
            String attendanceLine,
            String appBoxTitle,
            String appBoxMessage,
            boolean includeSchedule,
            boolean includeBusSummary,
            boolean includeLoginGuide,
            boolean includeAppBox) {
        PrintFilter filter = new PrintFilter(
                positiveOrNull(schoolId),
                positiveOrNull(schoolYearId),
                positiveOrNull(termId),
                clean(gradeLevel),
                positiveOrNull(homeroomSectionId),
                List.of(),
                parseSortOrder(sortByRaw),
                clean(searchQuery));
        List<PrintableStudentPacket> packets = packetService.assembleBulk(ds, actor, filter);
        YearTermLabels labels = resolveYearTermLabels(ds, filter.schoolYearId(), filter.termId());
        DistrictContactInfo contact = loadDistrictContactInfo(ds, tenant().displayName());
        DistrictHeader header = buildDistrictHeader(ds, filter.schoolId(), packets, contact);
        String localIdLabel = activeLocalIdLabel();
        List<FirstDayStudentCard> cards = packets.stream()
                .map(p -> toFirstDayCard(p, localIdLabel))
                .toList();

        String resolvedPortalUrl = fallbackIfBlank(portalUrl, defaultPortalUrl(request));
        String resolvedPhone = fallbackIfBlank(schoolPhone, contact.phone());
        String resolvedHeading = fallbackIfBlank(welcomeHeading, DEFAULT_WELCOME_HEADING);
        String resolvedMessage = welcomeMessage == null ? "" : welcomeMessage.strip();
        String resolvedAppTitle = fallbackIfBlank(appBoxTitle, DEFAULT_APP_BOX_TITLE);
        String resolvedAppMessage = fallbackIfBlank(appBoxMessage, DEFAULT_APP_BOX_MESSAGE);

        return new FirstDaySheetDocument(
                header,
                labels.schoolYearName(),
                labels.termLabel(),
                LocalDate.now(),
                resolvedHeading,
                resolvedMessage,
                resolvedPortalUrl,
                resolvedPhone,
                attendanceLine == null ? "" : attendanceLine.strip(),
                resolvedAppTitle,
                resolvedAppMessage,
                includeSchedule,
                includeBusSummary,
                includeLoginGuide,
                includeAppBox,
                cards);
    }

    private StudentSchedulePacketDocument buildSingleScheduleDocument(
            DataSource ds, PrintableStudentPacket packet, Long schoolYearId, Long termId) {
        YearTermLabels labels = resolveYearTermLabels(ds, positiveOrNull(schoolYearId), positiveOrNull(termId));
        DistrictHeader header = buildDistrictHeader(ds, packet.schoolId(), List.of(packet));
        String localIdLabel = activeLocalIdLabel();
        return new StudentSchedulePacketDocument(
                header,
                labels.schoolYearName(),
                labels.termLabel(),
                LocalDate.now(),
                LayoutMode.ONE_PER_PAGE,
                false,
                true,
                List.of(toScheduleCard(packet, localIdLabel)));
    }

    private FirstDaySheetDocument buildSingleFirstDayDocument(
            DataSource ds,
            HttpServletRequest request,
            PrintableStudentPacket packet,
            Long schoolYearId,
            Long termId) {
        YearTermLabels labels = resolveYearTermLabels(ds, positiveOrNull(schoolYearId), positiveOrNull(termId));
        DistrictContactInfo contact = loadDistrictContactInfo(ds, tenant().displayName());
        DistrictHeader header = buildDistrictHeader(ds, packet.schoolId(), List.of(packet), contact);
        String localIdLabel = activeLocalIdLabel();
        return new FirstDaySheetDocument(
                header,
                labels.schoolYearName(),
                labels.termLabel(),
                LocalDate.now(),
                DEFAULT_WELCOME_HEADING,
                DEFAULT_WELCOME_MESSAGE,
                defaultPortalUrl(request),
                contact.phone(),
                "",
                DEFAULT_APP_BOX_TITLE,
                DEFAULT_APP_BOX_MESSAGE,
                true,
                true,
                true,
                true,
                List.of(toFirstDayCard(packet, localIdLabel)));
    }

    private static StudentScheduleCard toScheduleCard(PrintableStudentPacket packet, String localIdLabel) {
        return new StudentScheduleCard(
                packet.studentId(),
                packet.displayName(),
                localIdLabel,
                packet.localId(),
                packet.gradeLevel(),
                packet.schoolName(),
                packet.homeroomLabel(),
                packet.counselorName(),
                packet.amBusSummary(),
                packet.pmBusSummary(),
                toScheduleRows(packet.schedule()));
    }

    private static FirstDayStudentCard toFirstDayCard(PrintableStudentPacket packet, String localIdLabel) {
        return new FirstDayStudentCard(
                packet.studentId(),
                packet.displayName(),
                localIdLabel,
                packet.localId(),
                packet.gradeLevel(),
                packet.schoolName(),
                packet.homeroomLabel(),
                packet.counselorName(),
                packet.amBusSummary(),
                packet.pmBusSummary(),
                packet.portalEmail(),
                packet.portalProvisioned(),
                toScheduleRows(packet.schedule()));
    }

    private static List<ScheduleRow> toScheduleRows(List<ScheduleEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return List.of();
        }
        List<ScheduleRow> rows = new ArrayList<>(entries.size());
        for (ScheduleEntry entry : entries) {
            rows.add(new ScheduleRow(
                    entry.periodLabel(),
                    entry.timeRange(),
                    entry.courseCode(),
                    entry.courseTitle(),
                    entry.sectionNumber(),
                    entry.teacherName(),
                    entry.room(),
                    entry.daysLabel()));
        }
        return List.copyOf(rows);
    }

    // ---- Security, Scope & Lookup Helpers --------------------------------------------------------------

    private TenantDescriptor tenant() {
        return TenantContext.requireCurrent();
    }

    private DataSource ds() {
        return pools.primaryFor(tenant());
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static long requireActor(HttpServletRequest request) {
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    private void requireStaffStudentScope(DataSource ds, long actor) {
        ScopeFilter scope = studentScope.viewFilter(ds, actor);
        if (scope.isNone()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Student print access requires a staff role.");
        }
    }

    private PrintableStudentPacket requireSingleStudentPacket(
            DataSource ds, long actor, long studentId, Long schoolYearId, Long termId) {
        requireStaffStudentScope(ds, actor);
        if (studentId <= 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Student not found.");
        }
        Integer exists = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Integer.class)
                .single();
        if (exists == null || exists == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Student not found.");
        }
        if (!studentScope.canView(ds, actor, studentId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Student is outside your school scope.");
        }
        return packetService.assembleSingle(ds, actor, studentId, positiveOrNull(schoolYearId), positiveOrNull(termId))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Student not found."));
    }

    private boolean canViewReportCardPackets(DataSource ds, long actor) {
        if (reachService == null) {
            return false;
        }
        try {
            HomeReach reach = reachService.reachOf(ds, actor);
            return reach.hasPermission("report_cards.bulk_print") || reach.hasPermission("report_cards.desk");
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private DistrictHeader buildDistrictHeader(
            DataSource ds, Long requestedSchoolId, List<PrintableStudentPacket> packets) {
        return buildDistrictHeader(ds, requestedSchoolId, packets, loadDistrictContactInfo(ds, tenant().displayName()));
    }

    private DistrictHeader buildDistrictHeader(
            DataSource ds,
            Long requestedSchoolId,
            List<PrintableStudentPacket> packets,
            DistrictContactInfo contact) {
        Long singleSchoolId = requestedSchoolId;
        String resolvedSchoolName = "";
        if (singleSchoolId == null && !packets.isEmpty()) {
            long firstSchoolId = packets.get(0).schoolId();
            boolean allSame = true;
            for (PrintableStudentPacket p : packets) {
                if (p.schoolId() != firstSchoolId) {
                    allSame = false;
                    break;
                }
            }
            if (allSame && firstSchoolId > 0) {
                singleSchoolId = firstSchoolId;
                resolvedSchoolName = nz(packets.get(0).schoolName());
            }
        }
        String buildingCode = "";
        if (singleSchoolId != null && singleSchoolId > 0) {
            try {
                record SchoolInfo(String name, String stateCode) {}
                SchoolInfo info = JdbcClient.create(ds)
                        .sql("SELECT name, state_school_code FROM dbo.schools WHERE id = ?")
                        .param(singleSchoolId)
                        .query((rs, n) -> new SchoolInfo(nz(rs.getString("name")), nz(rs.getString("state_school_code"))))
                        .optional()
                        .orElse(null);
                if (info != null) {
                    if (!info.name().isBlank()) {
                        resolvedSchoolName = info.name();
                    }
                    buildingCode = info.stateCode();
                }
            } catch (DataAccessException ignored) {
                // Fall back to already resolved school name.
            }
        }
        return new DistrictHeader(
                contact.districtName(),
                contact.stateDistrictCode(),
                resolvedSchoolName,
                buildingCode,
                contact.addressLine(),
                contact.phone());
    }

    private record DistrictContactInfo(
            String districtName, String stateDistrictCode, String addressLine, String phone) {}

    private DistrictContactInfo loadDistrictContactInfo(DataSource ds, String fallbackName) {
        String safeFallback = (fallbackName == null || fallbackName.isBlank()) ? "School District" : fallbackName.strip();
        try {
            return JdbcClient.create(ds)
                    .sql("""
                            SELECT TOP (1)
                                   name, short_name, state_district_code,
                                   street_line_1, city, state_code, postal_code, phone
                            FROM dbo.districts
                            ORDER BY id ASC
                            """)
                    .query((rs, n) -> {
                        String name = nz(rs.getString("name"));
                        String shortName = nz(rs.getString("short_name"));
                        String effectiveName = !name.isBlank() ? name : (!shortName.isBlank() ? shortName : safeFallback);
                        String address = formatAddress(
                                rs.getString("street_line_1"),
                                rs.getString("city"),
                                rs.getString("state_code"),
                                rs.getString("postal_code"));
                        return new DistrictContactInfo(
                                effectiveName,
                                nz(rs.getString("state_district_code")),
                                address,
                                nz(rs.getString("phone")));
                    })
                    .optional()
                    .orElse(new DistrictContactInfo(safeFallback, "", "", ""));
        } catch (DataAccessException ignored) {
            return new DistrictContactInfo(safeFallback, "", "", "");
        }
    }

    private record YearTermLabels(String schoolYearName, String termLabel) {}

    private YearTermLabels resolveYearTermLabels(DataSource ds, Long schoolYearId, Long termId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        String yearName = "";
        try {
            if (schoolYearId != null && schoolYearId > 0) {
                yearName = jdbc.sql("SELECT name FROM dbo.school_years WHERE id = ?")
                        .param(schoolYearId)
                        .query(String.class)
                        .optional()
                        .orElse("");
            } else {
                yearName = jdbc.sql("SELECT TOP (1) name FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC, id DESC")
                        .query(String.class)
                        .optional()
                        .orElse("");
            }
        } catch (DataAccessException ignored) {
            yearName = "";
        }

        String termName = "";
        if (termId != null && termId > 0) {
            try {
                termName = jdbc.sql("SELECT name FROM dbo.terms WHERE id = ?")
                        .param(termId)
                        .query(String.class)
                        .optional()
                        .orElse("");
            } catch (DataAccessException ignored) {
                termName = "";
            }
        }
        return new YearTermLabels(nz(yearName), nz(termName));
    }

    private static ResponseEntity<byte[]> pdfAttachment(String filename, byte[] pdfBytes) {
        ContentDisposition disposition = ContentDisposition.attachment().filename(filename).build();
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .body(pdfBytes);
    }

    private static String activeLocalIdLabel() {
        DistrictTerminology terms = UiShellContext.terminology();
        return (terms != null && terms.localIdLabel() != null && !terms.localIdLabel().isBlank())
                ? terms.localIdLabel()
                : "Local ID";
    }

    static String defaultPortalUrl(HttpServletRequest request) {
        if (request == null) {
            return "/sign-in";
        }
        String scheme = firstHeaderValue(request.getHeader("X-Forwarded-Proto"));
        if (scheme == null) {
            scheme = request.getScheme();
        }
        scheme = (scheme == null || scheme.isBlank()) ? "https" : scheme.trim().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            scheme = "https";
        }

        String forwardedHost = firstHeaderValue(request.getHeader("X-Forwarded-Host"));
        String authority;
        if (forwardedHost != null && !forwardedHost.isBlank()) {
            authority = forwardedHost.trim();
        } else {
            String host = request.getServerName();
            if (host == null || host.isBlank()) {
                return "/sign-in";
            }
            int port = request.getServerPort();
            boolean defaultPort = ("http".equals(scheme) && port == 80)
                    || ("https".equals(scheme) && port == 443)
                    || port <= 0;
            authority = defaultPort ? host.trim() : host.trim() + ":" + port;
        }
        return scheme + "://" + authority + "/sign-in";
    }

    private static String firstHeaderValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        int comma = raw.indexOf(',');
        String first = (comma >= 0 ? raw.substring(0, comma) : raw).trim();
        return first.isEmpty() ? null : first;
    }

    private static String buildCurrentPath(boolean firstDayTab, PrintFilter filter) {
        List<String> params = new ArrayList<>();
        if (firstDayTab) {
            params.add("tab=first-day");
        }
        if (filter.schoolId() != null) {
            params.add("schoolId=" + filter.schoolId());
        }
        if (filter.schoolYearId() != null) {
            params.add("schoolYearId=" + filter.schoolYearId());
        }
        if (filter.termId() != null) {
            params.add("termId=" + filter.termId());
        }
        if (filter.gradeLevel() != null && !filter.gradeLevel().isBlank()) {
            params.add("gradeLevel=" + encodeParam(filter.gradeLevel()));
        }
        if (filter.homeroomSectionId() != null) {
            params.add("homeroomSectionId=" + filter.homeroomSectionId());
        }
        if (filter.sortBy() != null && filter.sortBy() != SortOrder.HOMEROOM) {
            params.add("sortBy=" + filter.sortBy().name());
        }
        if (filter.searchQuery() != null && !filter.searchQuery().isBlank()) {
            params.add("q=" + encodeParam(filter.searchQuery()));
        }
        return params.isEmpty() ? "/printing" : "/printing?" + String.join("&", params);
    }

    private static String encodeParam(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static SortOrder parseSortOrder(String raw) {
        if (raw == null || raw.isBlank()) {
            return SortOrder.HOMEROOM;
        }
        String clean = raw.trim().toUpperCase(Locale.ROOT);
        return switch (clean) {
            case "GRADE" -> SortOrder.GRADE;
            case "LAST_NAME", "LASTNAME" -> SortOrder.LAST_NAME;
            default -> SortOrder.HOMEROOM;
        };
    }

    private static LayoutMode parseLayoutMode(String raw) {
        if (raw != null && "TWO_UP".equalsIgnoreCase(raw.trim())) {
            return LayoutMode.TWO_UP;
        }
        return LayoutMode.ONE_PER_PAGE;
    }

    private static boolean ticked(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String v = raw.trim().toLowerCase(Locale.ROOT);
        return "true".equals(v) || "on".equals(v) || "yes".equals(v) || "1".equals(v);
    }

    private static Long positiveOrNull(Long value) {
        return (value != null && value > 0) ? value : null;
    }

    private static String clean(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String nz(String raw) {
        return raw == null ? "" : raw.strip();
    }

    private static String fallbackIfBlank(String raw, String fallback) {
        String cleaned = clean(raw);
        return cleaned != null ? cleaned : nz(fallback);
    }

    private static String formatAddress(String street, String city, String state, String postal) {
        List<String> parts = new ArrayList<>();
        String s = clean(street);
        if (s != null) {
            parts.add(s);
        }
        StringBuilder cityStateZip = new StringBuilder();
        String c = clean(city);
        String st = clean(state);
        String p = clean(postal);
        if (c != null) {
            cityStateZip.append(c);
        }
        if (st != null) {
            if (!cityStateZip.isEmpty()) {
                cityStateZip.append(", ");
            }
            cityStateZip.append(st);
        }
        if (p != null) {
            if (!cityStateZip.isEmpty()) {
                cityStateZip.append(' ');
            }
            cityStateZip.append(p);
        }
        if (!cityStateZip.isEmpty()) {
            parts.add(cityStateZip.toString());
        }
        return String.join(", ", parts);
    }

    private static String safeFilenamePart(String localId, long studentId) {
        String source = clean(localId);
        if (source == null) {
            return Long.toString(studentId);
        }
        String sanitized = source.replaceAll("[^A-Za-z0-9_-]", "");
        if (sanitized.isEmpty()) {
            return Long.toString(studentId);
        }
        return sanitized.length() > 32 ? sanitized.substring(0, 32) : sanitized;
    }
}
