package org.hydrogen.web.transportation;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.domain.transportation.TransportSftpSyncService;
import org.hydrogen.domain.transportation.TransportationAccessService;
import org.hydrogen.domain.transportation.TransportationConfidentialService;
import org.hydrogen.domain.transportation.TransportationModels;
import org.hydrogen.domain.transportation.TransportationModels.*;
import org.hydrogen.domain.transportation.TransportationService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Web controller for Transportation &amp; Daily Dismissal Phase 1 ({@code /transportation/**} and
 * {@code /students/{id}/transportation/**}).
 *
 * <p>Enforces FERPA access logging ({@link AuditsStudentAccess}), {@code Cache-Control: private, no-store},
 * {@code Vary: Cookie}, zero student names in {@code <title>}, server-rendered Privacy Blur, route-only
 * {@code bus_driver} isolation, and 3-tier McKinney-Vento confidentiality.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "transportation")
public class TransportationController {

    private static final long MAX_IMPORT_BYTES = 4 * 1024 * 1024;

    private final TenantPoolManager pools;
    private final TransportationAccessService access;
    private final TransportationService transport;
    private final TransportationConfidentialService confidential;
    private final StudentService students;
    private final SchoolDirectory schools;
    private final TransportSftpSyncService sftpService;

    public TransportationController(
            TenantPoolManager pools,
            TransportationAccessService access,
            TransportationService transport,
            TransportationConfidentialService confidential,
            StudentService students,
            SchoolDirectory schools) {
        this(pools, access, transport, confidential, students, schools, null);
    }

    @Autowired
    public TransportationController(
            TenantPoolManager pools,
            TransportationAccessService access,
            TransportationService transport,
            TransportationConfidentialService confidential,
            StudentService students,
            SchoolDirectory schools,
            ObjectProvider<TransportSftpSyncService> sftpServiceProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.access = Objects.requireNonNull(access, "access");
        this.transport = Objects.requireNonNull(transport, "transport");
        this.confidential = Objects.requireNonNull(confidential, "confidential");
        this.students = Objects.requireNonNull(students, "students");
        this.schools = Objects.requireNonNull(schools, "schools");
        this.sftpService = sftpServiceProvider != null ? sftpServiceProvider.getIfAvailable() : null;
    }

    // ---- Operations Desk (/transportation) -------------------------------------------------------------

    @GetMapping("/transportation")
    @AuditsStudentAccess(action = "viewed_transportation_desk")
    public String desk(
            @RequestParam(name = "tab", required = false, defaultValue = "routes") String tab,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "legType", required = false) String legType,
            @RequestParam(name = "vehicleCategory", required = false) String vehicleCategory,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        TransportationAccessService.DeskAccess deskAccess = access.deskAccessFor(ds, actor);
        if (deskAccess.moduleEnabled() && !deskAccess.canViewDesk() && deskAccess.canDismissalDesk()) {
            return "redirect:/dismissal";
        }
        DeskDashboardView dashboard;
        try {
            dashboard = transport.loadDeskDashboard(ds, actor, tenant.slug(), schoolId, legType, vehicleCategory);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, deskAccess);
        String activeTab = normalizeTab(tab);
        List<ContractorSftpConfigView> contractorProfiles = List.of();
        if ("sync".equals(activeTab) && dashboard.canSync() && sftpService != null) {
            contractorProfiles = sftpService.listContractorProfiles(ds, actor);
        }
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolHeaderName(visibleSchools, schoolId, deskAccess.districtWide()));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("dashboard", dashboard);
        model.addAttribute("contractorProfiles", contractorProfiles);
        model.addAttribute("schools", visibleSchools);
        model.addAttribute("activeTab", activeTab);
        model.addAttribute("selectedSchoolId", schoolId);
        model.addAttribute("selectedLegType", legType == null ? "" : legType);
        model.addAttribute("selectedVehicleCategory", vehicleCategory == null ? "" : vehicleCategory);
        model.addAttribute("canDismissalDesk", deskAccess.canDismissalDesk());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "transportation/index";
    }

    @PostMapping("/transportation/routes")
    @AuditsStudentAccess(action = "created_transportation_route")
    public String createRoute(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam("routeCode") String routeCode,
            @RequestParam("routeName") String routeName,
            @RequestParam(name = "busNumber", required = false) String busNumber,
            @RequestParam("legType") String legType,
            @RequestParam(name = "vehicleCategory", defaultValue = "regular_vocational") String vehicleCategory,
            @RequestParam(name = "capacity", required = false) Integer capacity,
            @RequestParam(name = "driverUserId", required = false) Long driverUserId,
            @RequestParam(name = "driverDisplayName", required = false) String driverDisplayName,
            @RequestParam(name = "contractorName", required = false) String contractorName,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            transport.createRoute(ds, actor, new CreateRouteRequest(
                    schoolId, routeCode, routeName, busNumber, legType, vehicleCategory,
                    capacity, driverUserId, driverDisplayName, contractorName));
            redirect.addAttribute("notice", "Route " + routeCode.trim() + " created.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/transportation?tab=routes";
    }

    @PostMapping("/transportation/stops")
    @AuditsStudentAccess(action = "created_transportation_stop")
    public String createStop(
            @RequestParam("routeId") long routeId,
            @RequestParam(name = "stopCode", required = false) String stopCode,
            @RequestParam("stopSequence") int stopSequence,
            @RequestParam("description") String description,
            @RequestParam(name = "streetAddress", required = false) String streetAddress,
            @RequestParam(name = "scheduledTime", required = false) String scheduledTimeRaw,
            @RequestParam(name = "curbToCurb", defaultValue = "false") boolean curbToCurb,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            transport.createStop(ds, actor, new CreateStopRequest(
                    routeId, stopCode, stopSequence, description, streetAddress,
                    parseOptionalTime(scheduledTimeRaw), curbToCurb));
            redirect.addAttribute("notice", "Stop added to route.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/transportation?tab=routes";
    }

    @GetMapping("/transportation/routes/{id}/roster.pdf")
    @AuditsStudentAccess(action = "downloaded_driver_roster_pdf")
    public ResponseEntity<byte[]> driverRosterPdf(
            @PathVariable("id") long routeId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        byte[] pdf;
        try {
            pdf = transport.renderDriverRosterPdf(ds, actor, tenant.displayName(), routeId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.inline()
                                .filename("route-" + routeId + "-safety-roster.pdf", StandardCharsets.UTF_8)
                                .build().toString())
                .contentType(MediaType.APPLICATION_PDF)
                .body(pdf);
    }

    @PostMapping("/transportation/routes/{id}/delay-alert")
    @AuditsStudentAccess(action = "sent_transportation_delay_alert")
    public String sendDelayAlert(
            @PathVariable("id") long routeId,
            @RequestParam(name = "presetCode", defaultValue = "delay") String presetCode,
            @RequestParam(name = "delayMinutes", required = false) Integer delayMinutes,
            @RequestParam(name = "alternateRoute", required = false) String alternateRoute,
            @RequestParam(name = "customNote", required = false) String customNote,
            @RequestParam(name = "emergency", defaultValue = "false") boolean emergency,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            DelayAlertResult res = transport.sendRouteDelayAlert(ds, actor, tenant.displayName(),
                    new DelayAlertRequest(routeId, presetCode, delayMinutes, alternateRoute, customNote, emergency));
            redirect.addAttribute("notice",
                    "Bus alert queued for route " + res.routeCode() + ": "
                            + res.queuedCount() + " delivery(s) queued, "
                            + res.excludedTodayCount() + " rider(s) excluded today.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/transportation?tab=routes";
    }

    // ---- Vendor Sync Export & Import (/transportation/sync/**) -----------------------------------------

    @GetMapping("/transportation/sync/export")
    @AuditsStudentAccess(action = "exported_vendor_transport_feed")
    public ResponseEntity<byte[]> exportSyncFeed(
            @RequestParam(name = "profile", defaultValue = "traversa-v1") String profileKey,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        VendorExportResult export;
        try {
            export = transport.exportVendorFeed(ds, actor, profileKey, schoolId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(export.fileName(), StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.parseMediaType(export.mediaType()))
                .body(export.content());
    }

    @PostMapping("/transportation/sync/import")
    @AuditsStudentAccess(action = "imported_vendor_transport_feed")
    public String importSyncFeed(
            @RequestParam(name = "profile", defaultValue = "traversa-v1") String profileKey,
            @RequestParam(name = "commit", defaultValue = "false") boolean commit,
            @RequestParam("file") MultipartFile file,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        if (file == null || file.isEmpty()) {
            redirect.addAttribute("error", "Choose a routing vendor CSV file to import.");
            return "redirect:/transportation?tab=sync";
        }
        if (file.getSize() > MAX_IMPORT_BYTES) {
            redirect.addAttribute("error", "Vendor CSV import file exceeds the 4 MB limit.");
            return "redirect:/transportation?tab=sync";
        }
        try {
            VendorImportResult res = transport.importVendorFeed(
                    ds, actor, profileKey, file.getOriginalFilename(), file.getBytes(), commit);
            redirect.addAttribute("notice",
                    "Sync batch #" + res.batchId() + " (" + res.status() + "): "
                            + res.insertedCount() + " new, " + res.updatedCount() + " updated, "
                            + res.skippedLockedCount() + " locked/skipped, " + res.unmatchedCount() + " unmatched.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IOException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/transportation?tab=sync";
    }

    @PostMapping("/transportation/sync/profiles/{profileId}/sftp")
    @AuditsStudentAccess(action = "transportation_contractor_sync")
    public RedirectView saveContractorSftp(
            @PathVariable("profileId") long profileId,
            @RequestParam(name = "contractorBrand", required = false) String contractorBrand,
            @RequestParam(name = "sftpEnabled", defaultValue = "false") boolean sftpEnabled,
            @RequestParam(name = "scheduleCron", required = false) String scheduleCron,
            @RequestParam(name = "autoCommitScheduledImport", defaultValue = "false") boolean autoCommitScheduledImport,
            @RequestParam(name = "host", required = false) String host,
            @RequestParam(name = "port", required = false) String portRaw,
            @RequestParam(name = "username", required = false) String username,
            @RequestParam(name = "password", required = false) String password,
            @RequestParam(name = "privateKeyPem", required = false) String privateKeyPem,
            @RequestParam(name = "outboundPath", required = false) String outboundPath,
            @RequestParam(name = "inboundPath", required = false) String inboundPath,
            @RequestParam(name = "hostKeyFingerprint", required = false) String hostKeyFingerprint,
            @RequestParam(name = "webhookSecret", required = false) String webhookSecret,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireSyncAccess(ds, actor);
        if (sftpService == null) {
            return seeOther("/transportation", "sync", null, "Contractor SFTP sync service is not configured.");
        }
        try {
            int port = parsePortOrDefault(portRaw, 22);
            ContractorSftpConfigView saved = sftpService.saveContractorSftpConfig(
                    ds, actor, profileId,
                    new SaveContractorSftpRequest(
                            contractorBrand, sftpEnabled, scheduleCron, autoCommitScheduledImport,
                            host, port, username, password, privateKeyPem,
                            outboundPath, inboundPath, hostKeyFingerprint, webhookSecret));
            return seeOther("/transportation", "sync",
                    "Contractor SFTP settings saved for " + saved.displayName() + ".", null);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return seeOther("/transportation", "sync", null, e.getMessage());
        }
    }

    @PostMapping("/transportation/sync/profiles/{profileId}/test")
    @AuditsStudentAccess(action = "transportation_contractor_sync")
    public RedirectView testContractorSftp(
            @PathVariable("profileId") long profileId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireSyncAccess(ds, actor);
        if (sftpService == null) {
            return seeOther("/transportation", "sync", null, "Contractor SFTP sync service is not configured.");
        }
        try {
            SftpSyncRunResult res = sftpService.testSftpConnection(ds, actor, profileId);
            String msg = (res.summaryMessage() != null && !res.summaryMessage().isBlank())
                    ? res.summaryMessage()
                    : "SFTP connection check completed (" + res.status() + ").";
            return isFailureStatus(res.status())
                    ? seeOther("/transportation", "sync", null, msg)
                    : seeOther("/transportation", "sync", msg, null);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return seeOther("/transportation", "sync", null, e.getMessage());
        }
    }

    @PostMapping("/transportation/sync/profiles/{profileId}/run")
    @AuditsStudentAccess(action = "transportation_contractor_sync")
    public RedirectView runContractorSftp(
            @PathVariable("profileId") long profileId,
            @RequestParam(name = "dryRun", defaultValue = "true") boolean dryRun,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireSyncAccess(ds, actor);
        if (sftpService == null) {
            return seeOther("/transportation", "sync", null, "Contractor SFTP sync service is not configured.");
        }
        try {
            SftpSyncRunResult res = sftpService.runSftpSyncNow(ds, actor, profileId, dryRun);
            String msg = (res.summaryMessage() != null && !res.summaryMessage().isBlank())
                    ? res.summaryMessage()
                    : ((dryRun ? "Dry-run SFTP sync " : "Live SFTP sync ") + res.status() + ": "
                            + res.exportedRows() + " exported, " + res.importedRows() + " imported.");
            return isFailureStatus(res.status())
                    ? seeOther("/transportation", "sync", null, msg)
                    : seeOther("/transportation", "sync", msg, null);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return seeOther("/transportation", "sync", null, e.getMessage());
        }
    }

    // ---- Michigan Compliance (/transportation/compliance/se4159) ---------------------------------------

    @PostMapping("/transportation/compliance/se4159")
    @AuditsStudentAccess(action = "recorded_transportation_se4159")
    public String recordSe4159Log(
            @RequestParam("routeId") long routeId,
            @RequestParam("logDate") String logDateRaw,
            @RequestParam(name = "startOdometer", required = false) String startOdoRaw,
            @RequestParam(name = "endOdometer", required = false) String endOdoRaw,
            @RequestParam("morningRiderCount") int morningRiderCount,
            @RequestParam(name = "specializedRiderCount", defaultValue = "0") int specializedRiderCount,
            @RequestParam(name = "earlyChildhoodRiderCount", defaultValue = "0") int earlyChildhoodRiderCount,
            @RequestParam(name = "nonpublicRiderCount", defaultValue = "0") int nonpublicRiderCount,
            @RequestParam(name = "socRiderCount", defaultValue = "0") int socRiderCount,
            @RequestParam(name = "driverSignatureName", required = false) String driverSignatureName,
            @RequestParam(name = "certify", defaultValue = "false") boolean certify,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            transport.recordCountWeekLog(ds, actor, new RecordCountWeekRequest(
                    routeId,
                    parseRequiredDate(logDateRaw, "Count Week log date"),
                    parseOptionalDecimal(startOdoRaw, "Start odometer"),
                    parseOptionalDecimal(endOdoRaw, "End odometer"),
                    morningRiderCount, specializedRiderCount, earlyChildhoodRiderCount,
                    nonpublicRiderCount, socRiderCount, driverSignatureName, certify));
            redirect.addAttribute("notice", certify
                    ? "SE-4159 Count Week log certified and locked for 3-year retention."
                    : "SE-4159 Count Week draft log saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/transportation?tab=compliance";
    }

    // ---- Student Transportation Tab (/students/{id}/transportation) ------------------------------------

    @GetMapping("/students/{id}/transportation")
    @AuditsStudentAccess(action = "viewed_student_transportation")
    public String studentTab(
            @PathVariable("id") long studentId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        StudentTransportationView view;
        try {
            view = transport.getStudentView(ds, actor, tenant.slug(), studentId)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Student not found"));
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        Student student = students.find(ds, studentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Student not found"));
        AlternateAddressView alternateAddress = transport.loadAlternateAddress(ds, studentId);
        RidershipScanRecord latestScan = null;
        if (sftpService != null) {
            Map<Long, RidershipScanRecord> scans = sftpService.latestScansTodayByStudent(ds, List.of(studentId));
            latestScan = scans != null ? scans.get(studentId) : null;
        }

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("student", student);
        model.addAttribute("view", view);
        model.addAttribute("alternateAddress", alternateAddress);
        model.addAttribute("latestScan", latestScan);
        model.addAttribute("schools", schools.active(ds));
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "transportation/student_tab";
    }

    @PostMapping("/students/{id}/transportation/alternate-address")
    @AuditsStudentAccess(action = "edited_student_transportation")
    public RedirectView saveAlternateAddress(
            @PathVariable("id") long studentId,
            @RequestParam(name = "altAmAddressLine1", required = false) String altAmAddressLine1,
            @RequestParam(name = "altAmCity", required = false) String altAmCity,
            @RequestParam(name = "altAmPostalCode", required = false) String altAmPostalCode,
            @RequestParam(name = "altAmDays", required = false) List<Integer> altAmDays,
            @RequestParam(name = "altAmDaysMask", required = false) Integer altAmDaysMaskParam,
            @RequestParam(name = "altPmAddressLine1", required = false) String altPmAddressLine1,
            @RequestParam(name = "altPmCity", required = false) String altPmCity,
            @RequestParam(name = "altPmPostalCode", required = false) String altPmPostalCode,
            @RequestParam(name = "altPmDays", required = false) List<Integer> altPmDays,
            @RequestParam(name = "altPmDaysMask", required = false) Integer altPmDaysMaskParam,
            @RequestParam(name = "altCaregiverName", required = false) String altCaregiverName,
            @RequestParam(name = "altCaregiverPhone", required = false) String altCaregiverPhone,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        TransportationAccessService.StudentAccess studentAccess = access.studentAccessFor(ds, actor, studentId);
        if (!studentAccess.moduleEnabled() || !studentAccess.canEditAssignments()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to edit student alternate addresses.");
        }
        try {
            int amMask = resolveDaysMask(altAmDays, altAmDaysMaskParam);
            int pmMask = resolveDaysMask(altPmDays, altPmDaysMaskParam);
            transport.saveAlternateAddress(ds, actor, studentId, new UpdateAlternateAddressRequest(
                    altAmAddressLine1, altAmCity, altAmPostalCode, amMask,
                    altPmAddressLine1, altPmCity, altPmPostalCode, pmMask,
                    altCaregiverName, altCaregiverPhone));
            return seeOther("/students/" + studentId + "/transportation", null,
                    "Alternate daycare and split-custody address saved.", null);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return seeOther("/students/" + studentId + "/transportation", null, null, e.getMessage());
        }
    }

    @PostMapping("/students/{id}/transportation/profile")
    @AuditsStudentAccess(action = "edited_student_transportation")
    public String saveStudentProfile(
            @PathVariable("id") long studentId,
            @RequestParam(name = "eligibilityStatus", defaultValue = "eligible") String eligibilityStatus,
            @RequestParam(name = "defaultAmMode", defaultValue = "bus") String defaultAmMode,
            @RequestParam(name = "defaultPmMode", defaultValue = "bus") String defaultPmMode,
            @RequestParam(name = "carlineTagCode", required = false) String carlineTagCode,
            @RequestParam(name = "handToHandRequired", defaultValue = "false") boolean handToHandRequired,
            @RequestParam(name = "accommodationFlags", required = false) String accommodationFlagsRaw,
            @RequestParam(name = "manualLock", defaultValue = "false") boolean manualLock,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            List<String> flags = accommodationFlagsRaw == null || accommodationFlagsRaw.isBlank()
                    ? List.of()
                    : Arrays.stream(accommodationFlagsRaw.split("[,\\s]+"))
                            .map(String::trim).filter(s -> !s.isEmpty()).toList();
            transport.upsertStudentProfile(ds, actor, new UpsertProfileRequest(
                    studentId, eligibilityStatus, defaultAmMode, defaultPmMode,
                    carlineTagCode, handToHandRequired, flags, manualLock, notes));
            redirect.addAttribute("notice", "Transportation profile saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/students/" + studentId + "/transportation";
    }

    @PostMapping("/students/{id}/transportation/assignments")
    @AuditsStudentAccess(action = "edited_student_transportation")
    public String addStudentAssignment(
            @PathVariable("id") long studentId,
            @RequestParam("legType") String legType,
            @RequestParam("routeId") long routeId,
            @RequestParam(name = "stopId", required = false) Long stopId,
            @RequestParam(name = "daysMask", defaultValue = "31") String daysMaskRaw,
            @RequestParam(name = "effectiveFrom", required = false) String effectiveFromRaw,
            @RequestParam(name = "effectiveTo", required = false) String effectiveToRaw,
            @RequestParam(name = "manualLock", defaultValue = "false") boolean manualLock,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            int mask = TransportationModels.parseDaysMask(daysMaskRaw);
            LocalDate from = parseOptionalDate(effectiveFromRaw, "Effective from date");
            LocalDate to = parseOptionalDate(effectiveToRaw, "Effective to date");
            transport.assignStudentToRoute(ds, actor, new CreateAssignmentRequest(
                    studentId, legType, routeId, stopId, mask,
                    from != null ? from : LocalDate.now(), to, "manual", manualLock));
            redirect.addAttribute("notice", "Student route assignment saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/students/" + studentId + "/transportation";
    }

    @PostMapping("/students/{id}/transportation/confidential")
    @AuditsStudentAccess(action = "edited_confidential_transport_arrangement")
    public String addConfidentialArrangement(
            @PathVariable("id") long studentId,
            @RequestParam("programType") String programType,
            @RequestParam(name = "schoolOfOriginId", defaultValue = "0") long schoolOfOriginId,
            @RequestParam(name = "originDistrictCode", required = false) String originDistrictCode,
            @RequestParam("arrangementType") String arrangementType,
            @RequestParam(name = "monthlyCostEstimate", required = false) String monthlyCostRaw,
            @RequestParam(name = "costSharePct", required = false) String costShareRaw,
            @RequestParam(name = "effectiveFrom", required = false) String effectiveFromRaw,
            @RequestParam(name = "effectiveTo", required = false) String effectiveToRaw,
            @RequestParam(name = "notes", required = false) String notesPlaintext,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            LocalDate from = parseOptionalDate(effectiveFromRaw, "Effective from date");
            LocalDate to = parseOptionalDate(effectiveToRaw, "Effective to date");
            confidential.createArrangement(ds, tenant.slug(), actor, new CreateConfidentialArrangementRequest(
                    studentId, programType, schoolOfOriginId, originDistrictCode, arrangementType,
                    parseOptionalDecimal(monthlyCostRaw, "Monthly cost estimate"),
                    parseOptionalDecimal(costShareRaw, "Cost share percent"),
                    from != null ? from : LocalDate.now(), to, notesPlaintext));
            redirect.addAttribute("notice", "Encrypted confidential transportation arrangement saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/students/" + studentId + "/transportation";
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private List<SchoolOption> visibleSchools(DataSource ds, TransportationAccessService.DeskAccess desk) {
        return schools.active(ds).stream()
                .filter(sc -> desk.allowsSchool(sc.id()))
                .toList();
    }

    private static String schoolHeaderName(List<SchoolOption> visible, Long selectedSchoolId, boolean districtWide) {
        if (selectedSchoolId != null && selectedSchoolId > 0) {
            return visible.stream()
                    .filter(s -> s.id() == selectedSchoolId)
                    .map(SchoolOption::name)
                    .findFirst()
                    .orElse("Selected school");
        }
        return districtWide ? "All schools" : (visible.size() == 1 ? visible.getFirst().name() : "Assigned schools");
    }

    private static String normalizeTab(String raw) {
        if (raw == null || raw.isBlank()) return "routes";
        return switch (raw.trim().toLowerCase()) {
            case "changes", "sync", "compliance" -> raw.trim().toLowerCase();
            default -> "routes";
        };
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static long requireActor(HttpServletRequest request) {
        var user = TemplateSecurity.currentUser();
        if (user != null) {
            return user.userId();
        }
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in required");
    }

    private static String requestPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String qs = request.getQueryString();
        return (qs == null || qs.isBlank()) ? uri : uri + "?" + qs;
    }

    private static LocalDate parseRequiredDate(String raw, String label) {
        LocalDate d = parseOptionalDate(raw, label);
        if (d == null) throw new IllegalArgumentException(label + " is required.");
        return d;
    }

    private static LocalDate parseOptionalDate(String raw, String label) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(label + " must be YYYY-MM-DD.");
        }
    }

    private static LocalTime parseOptionalTime(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return LocalTime.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Scheduled time must be HH:MM.");
        }
    }

    private void requireSyncAccess(DataSource ds, long actor) {
        TransportationAccessService.DeskAccess deskAccess = access.deskAccessFor(ds, actor);
        if (!deskAccess.moduleEnabled() || !deskAccess.canSync()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to manage contractor transportation sync.");
        }
    }

    private static int parsePortOrDefault(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            int port = Integer.parseInt(raw.trim());
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("SFTP port must be between 1 and 65535.");
            }
            return port;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("SFTP port must be a valid integer between 1 and 65535.");
        }
    }

    private static int resolveDaysMask(List<Integer> dayBits, Integer explicitMask) {
        if (dayBits != null && !dayBits.isEmpty()) {
            int mask = 0;
            for (Integer bit : dayBits) {
                if (bit != null) {
                    mask |= (bit & TransportationModels.DAYS_ALL);
                }
            }
            return mask;
        }
        if (explicitMask != null) {
            if (explicitMask < 0 || explicitMask > TransportationModels.DAYS_ALL) {
                throw new IllegalArgumentException("Days mask must be between 0 and 31.");
            }
            return explicitMask;
        }
        return 0;
    }

    private static boolean isFailureStatus(String status) {
        if (status == null) {
            return false;
        }
        String lower = status.trim().toLowerCase(Locale.ROOT);
        return "failed".equals(lower) || "error".equals(lower);
    }

    private static RedirectView seeOther(String path, String tab, String notice, String error) {
        StringBuilder url = new StringBuilder(path);
        String sep = path.contains("?") ? "&" : "?";
        if (tab != null && !tab.isBlank()) {
            url.append(sep).append("tab=").append(URLEncoder.encode(tab, StandardCharsets.UTF_8));
            sep = "&";
        }
        if (notice != null && !notice.isBlank()) {
            url.append(sep).append("notice=").append(URLEncoder.encode(notice, StandardCharsets.UTF_8));
            sep = "&";
        }
        if (error != null && !error.isBlank()) {
            url.append(sep).append("error=").append(URLEncoder.encode(error, StandardCharsets.UTF_8));
        }
        RedirectView view = new RedirectView(url.toString(), true, false, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return view;
    }

    private static BigDecimal parseOptionalDecimal(String raw, String label) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(label + " must be a valid decimal number.");
        }
    }
}
