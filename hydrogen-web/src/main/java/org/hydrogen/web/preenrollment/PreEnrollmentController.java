package org.hydrogen.web.preenrollment;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.documents.StudentDocumentLinkService;
import org.hydrogen.domain.documents.StudentDocumentModels;
import org.hydrogen.domain.documents.StudentDocumentModels.DocumentSummary;
import org.hydrogen.domain.documents.StudentDocumentModels.UploadDocumentRequest;
import org.hydrogen.domain.documents.StudentDocumentService;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.olr.OlrCustomFormService;
import org.hydrogen.domain.olr.OlrModels.PacketFormResponseView;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.preenrollment.PreEnrollmentAccessService;
import org.hydrogen.domain.preenrollment.PreEnrollmentAccessService.QueueAccess;
import org.hydrogen.domain.preenrollment.PreEnrollmentModels.*;
import org.hydrogen.domain.preenrollment.PreEnrollmentService;
import org.hydrogen.domain.preenrollment.PreEnrollmentTaxonomy;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

/**
 * Web controller for Pre-Enrollment &amp; Online Registration ({@code V015}).
 *
 * <p>All endpoints enforce {@code enrollment_codes.record} RBAC via {@link PreEnrollmentAccessService},
 * FERPA access logging via {@link AuditsStudentAccess}, {@code Cache-Control: private, no-store},
 * and zero student names in {@code <title>}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "accessed_pre_enrollment")
public class PreEnrollmentController {

    private final TenantPoolManager pools;
    private final PreEnrollmentAccessService access;
    private final PreEnrollmentService service;
    private final SchoolDirectory schools;
    private volatile StudentDocumentLinkService documentLinkService;
    private volatile StudentDocumentService documentService;
    private volatile PortalAccessService portalAccessService;
    private volatile OlrCustomFormService olrCustomFormService;

    public PreEnrollmentController(
            TenantPoolManager pools,
            PreEnrollmentAccessService access,
            PreEnrollmentService service,
            SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.access = Objects.requireNonNull(access, "access");
        this.service = Objects.requireNonNull(service, "service");
        this.schools = Objects.requireNonNull(schools, "schools");
    }

    @Autowired(required = false)
    public void setDocumentLinkService(StudentDocumentLinkService documentLinkService) {
        this.documentLinkService = documentLinkService;
    }

    @Autowired(required = false)
    public void setDocumentService(StudentDocumentService documentService) {
        this.documentService = documentService;
    }

    @Autowired(required = false)
    public void setPortalAccessService(PortalAccessService portalAccessService) {
        this.portalAccessService = portalAccessService;
    }

    @Autowired(required = false)
    public void setOlrCustomFormService(OlrCustomFormService olrCustomFormService) {
        this.olrCustomFormService = olrCustomFormService;
    }

    @GetMapping("/pre-enrollment")
    @AuditsStudentAccess(action = "viewed_pre_enrollment_queue")
    public String index(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest req,
            HttpServletResponse res,
            Model model) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        QueueAccess qa = requireQueueAccess(ds, userId);

        List<SchoolOption> allowedSchools = filterSchools(schools.active(ds), qa);
        List<PacketSummary> packets;
        try {
            packets = service.listPackets(ds, userId, schoolId, status);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        }
        PacketCounts counts = service.counts(ds, userId);

        populateShell(model, tenant, req, schoolScopeLabel(allowedSchools, qa));
        model.addAttribute("packets", packets);
        model.addAttribute("counts", counts);
        model.addAttribute("schools", allowedSchools);
        model.addAttribute("selectedSchoolId", schoolId);
        model.addAttribute("selectedStatus", status == null ? "" : status);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "preenrollment/index";
    }

    @GetMapping("/pre-enrollment/new")
    @AuditsStudentAccess(action = "opened_pre_enrollment_form")
    public String newForm(
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest req,
            HttpServletResponse res,
            Model model) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        QueueAccess qa = requireQueueAccess(ds, userId);

        List<SchoolOption> allowedSchools = filterSchools(schools.active(ds), qa);
        populateShell(model, tenant, req, schoolScopeLabel(allowedSchools, qa));
        model.addAttribute("schools", allowedSchools);
        model.addAttribute("defaultEntryDate", LocalDate.now().toString());
        model.addAttribute("error", error);
        return "preenrollment/new";
    }

    @PostMapping("/pre-enrollment")
    @AuditsStudentAccess(action = "created_pre_enrollment_packet")
    public String create(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("studentFirstName") String studentFirstName,
            @RequestParam(name = "studentMiddleName", required = false) String studentMiddleName,
            @RequestParam("studentLastName") String studentLastName,
            @RequestParam(name = "preferredFirstName", required = false) String preferredFirstName,
            @RequestParam("birthDate") String birthDate,
            @RequestParam(name = "gender", required = false) String gender,
            @RequestParam("gradeLevel") String gradeLevel,
            @RequestParam(name = "stateStudentId", required = false) String stateStudentId,
            @RequestParam(name = "homeLanguage", required = false) String homeLanguage,
            @RequestParam(name = "priorSchoolName", required = false) String priorSchoolName,
            @RequestParam(name = "streetLine1", required = false) String streetLine1,
            @RequestParam(name = "streetLine2", required = false) String streetLine2,
            @RequestParam(name = "city", required = false) String city,
            @RequestParam(name = "stateCode", required = false) String stateCode,
            @RequestParam(name = "postalCode", required = false) String postalCode,
            @RequestParam("requestedEntryDate") String requestedEntryDate,
            @RequestParam(name = "entryCode", required = false) String entryCode,
            @RequestParam(name = "submitImmediately", defaultValue = "false") boolean submitImmediately,
            @RequestParam(name = "guardianFirstName", required = false) String guardianFirstName,
            @RequestParam(name = "guardianLastName", required = false) String guardianLastName,
            @RequestParam(name = "guardianRelationship", required = false) String guardianRelationship,
            @RequestParam(name = "guardianEmail", required = false) String guardianEmail,
            @RequestParam(name = "guardianPhoneMobile", required = false) String guardianPhoneMobile,
            @RequestParam(name = "guardianPreferredLanguage", required = false) String guardianPreferredLanguage,
            @RequestParam(name = "guardianInterpreterNeeded", defaultValue = "false") boolean guardianInterpreterNeeded,
            HttpServletRequest req,
            HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        requireQueueAccess(ds, userId);

        try {
            LocalDate dob = LocalDate.parse(birthDate.trim());
            LocalDate entryDate = LocalDate.parse(requestedEntryDate.trim());
            GuardianDraft guardian = (guardianFirstName != null && !guardianFirstName.isBlank()
                    && guardianLastName != null && !guardianLastName.isBlank())
                    ? new GuardianDraft(
                            guardianFirstName, guardianLastName, guardianRelationship,
                            guardianEmail, guardianPhoneMobile, null, guardianPreferredLanguage,
                            guardianInterpreterNeeded, true, true, 1)
                    : null;

            long id = service.createPacket(ds, userId, new CreatePacketRequest(
                    schoolId, studentFirstName, studentMiddleName, studentLastName, preferredFirstName,
                    dob, gender, gradeLevel, stateStudentId, homeLanguage, priorSchoolName,
                    streetLine1, streetLine2, city, stateCode, postalCode, entryDate, entryCode,
                    submitImmediately, guardian));
            return "redirect:/pre-enrollment/" + id + "?notice=" + enc("Registration packet created.");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | java.time.format.DateTimeParseException ex) {
            return "redirect:/pre-enrollment/new?error=" + enc(ex.getMessage());
        }
    }

    @GetMapping("/pre-enrollment/{id}")
    @AuditsStudentAccess(action = "viewed_pre_enrollment_packet")
    public String show(
            @PathVariable("id") long id,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest req,
            HttpServletResponse res,
            Model model) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        requireQueueAccess(ds, userId);

        PacketDetail packet;
        try {
            packet = service.getPacket(ds, userId, id)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Packet not found"));
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        }

        List<DocumentSummary> packetDocuments = List.of();
        StudentDocumentLinkService docLinks = this.documentLinkService;
        if (docLinks != null) {
            try {
                packetDocuments = docLinks.listForPacket(ds, userId, packet.id());
            } catch (SecurityException ignored) {
                packetDocuments = List.of();
            }
        }

        List<PacketFormResponseView> packetCustomForms = List.of();
        OlrCustomFormService cfSvc = this.olrCustomFormService != null
                ? this.olrCustomFormService
                : new OlrCustomFormService();
        try {
            packetCustomForms = cfSvc.listPacketFormResponses(ds, packet.id());
        } catch (RuntimeException ignored) {
            packetCustomForms = List.of();
        }

        populateShell(model, tenant, req, packet.schoolName());
        model.addAttribute("packet", packet);
        model.addAttribute("packetDocuments", packetDocuments);
        model.addAttribute("packetCustomForms", packetCustomForms);
        model.addAttribute("canUploadDocuments", this.documentService != null && !packet.isFinalized());
        model.addAttribute("checklistStatuses", PreEnrollmentTaxonomy.CHECKLIST_STATUSES);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "preenrollment/show";
    }

    @PostMapping("/pre-enrollment/{id}/documents")
    @AuditsStudentAccess(action = "pre_enrollment_document_upload")
    public String uploadDocument(
            @PathVariable("id") long id,
            @RequestParam("categoryKey") String categoryKey,
            @RequestParam(name = "title", required = false) String title,
            @RequestParam(name = "documentDate", required = false) String documentDateRaw,
            @RequestParam(name = "checklistItemId", required = false) Long checklistItemId,
            @RequestParam("file") MultipartFile file,
            HttpServletRequest req,
            HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        requireQueueAccess(ds, userId);

        StudentDocumentService docSvc = this.documentService;
        if (docSvc == null) {
            return "redirect:/pre-enrollment/" + id + "?error=" + enc("Document upload service is not available.");
        }

        PacketDetail packet;
        try {
            packet = service.getPacket(ds, userId, id)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Packet not found"));
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        }
        if (packet.isFinalized()) {
            return "redirect:/pre-enrollment/" + id + "?error=" + enc("Cannot attach documents to a finalized packet.");
        }
        if (file == null || file.isEmpty()) {
            return "redirect:/pre-enrollment/" + id + "?error=" + enc("Choose a PDF, JPEG, PNG, or WebP document to upload.");
        }
        if (file.getSize() > StudentDocumentModels.MAX_DOCUMENT_BYTES) {
            return "redirect:/pre-enrollment/" + id + "?error=" + enc("Document exceeds the 10 MB size limit.");
        }

        try {
            LocalDate docDate = (documentDateRaw != null && !documentDateRaw.isBlank())
                    ? LocalDate.parse(documentDateRaw.trim())
                    : null;
            String originalName = file.getOriginalFilename() != null && !file.getOriginalFilename().isBlank()
                    ? file.getOriginalFilename()
                    : "document";
            String effectiveTitle = (title != null && !title.isBlank()) ? title.trim() : originalName;
            String linkKind = checklistItemId != null && checklistItemId > 0
                    ? StudentDocumentModels.LINK_PRE_ENROLLMENT_CHECKLIST
                    : null;
            Long linkId = linkKind != null ? checklistItemId : null;

            docSvc.uploadDocument(ds, tenant.slug(), userId, new UploadDocumentRequest(
                    null,
                    packet.id(),
                    packet.schoolId(),
                    categoryKey,
                    null,
                    effectiveTitle,
                    originalName,
                    file.getContentType(),
                    file.getBytes(),
                    docDate,
                    null,
                    linkKind,
                    linkId));
            return "redirect:/pre-enrollment/" + id + "?notice=" + enc("Document attached to registration packet.");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | java.time.format.DateTimeParseException | IOException ex) {
            return "redirect:/pre-enrollment/" + id + "?error=" + enc(ex.getMessage());
        }
    }

    @PostMapping("/pre-enrollment/{id}/checklist")
    @AuditsStudentAccess(action = "updated_pre_enrollment_checklist")
    public String updateChecklist(
            @PathVariable("id") long id,
            @RequestParam("itemKey") String itemKey,
            @RequestParam("status") String status,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest req,
            HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        try {
            service.updateChecklistItem(ds, userId, id, itemKey, status, notes);
            return "redirect:/pre-enrollment/" + id + "?notice="
                    + enc(PreEnrollmentTaxonomy.checklistLabel(itemKey) + " marked " + PreEnrollmentTaxonomy.checklistStatusLabel(status) + ".");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return "redirect:/pre-enrollment/" + id + "?error=" + enc(ex.getMessage());
        }
    }

    @PostMapping("/pre-enrollment/{id}/guardians")
    @AuditsStudentAccess(action = "added_pre_enrollment_guardian")
    public String addGuardian(
            @PathVariable("id") long id,
            @RequestParam("firstName") String firstName,
            @RequestParam("lastName") String lastName,
            @RequestParam(name = "relationship", defaultValue = "Parent/Guardian") String relationship,
            @RequestParam(name = "email", required = false) String email,
            @RequestParam(name = "phoneMobile", required = false) String phoneMobile,
            @RequestParam(name = "preferredLanguage", required = false) String preferredLanguage,
            @RequestParam(name = "interpreterNeeded", defaultValue = "false") boolean interpreterNeeded,
            @RequestParam(name = "educationalRights", defaultValue = "true") boolean educationalRights,
            @RequestParam(name = "livesWith", defaultValue = "true") boolean livesWith,
            @RequestParam(name = "emergencyPriority", defaultValue = "2") int emergencyPriority,
            HttpServletRequest req,
            HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        try {
            service.addGuardian(ds, userId, id, new GuardianDraft(
                    firstName, lastName, relationship, email, phoneMobile, null,
                    preferredLanguage, interpreterNeeded, educationalRights, livesWith, emergencyPriority));
            return "redirect:/pre-enrollment/" + id + "?notice=" + enc("Guardian added to registration packet.");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return "redirect:/pre-enrollment/" + id + "?error=" + enc(ex.getMessage());
        }
    }

    @PostMapping("/pre-enrollment/{id}/submit")
    @AuditsStudentAccess(action = "submitted_pre_enrollment_packet")
    public String submit(
            @PathVariable("id") long id, HttpServletRequest req, HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        try {
            service.submitPacket(ds, userId, id);
            return "redirect:/pre-enrollment/" + id + "?notice=" + enc("Packet submitted for registrar review.");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return "redirect:/pre-enrollment/" + id + "?error=" + enc(ex.getMessage());
        }
    }

    @PostMapping("/pre-enrollment/{id}/request-info")
    @AuditsStudentAccess(action = "requested_pre_enrollment_info")
    public String requestInfo(
            @PathVariable("id") long id,
            @RequestParam("reviewNotes") String reviewNotes,
            HttpServletRequest req,
            HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        try {
            service.requestInfo(ds, userId, id, reviewNotes);
            return "redirect:/pre-enrollment/" + id + "?notice=" + enc("Marked as waiting on family information.");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return "redirect:/pre-enrollment/" + id + "?error=" + enc(ex.getMessage());
        }
    }

    @PostMapping("/pre-enrollment/{id}/deny")
    @AuditsStudentAccess(action = "denied_pre_enrollment_packet")
    public String deny(
            @PathVariable("id") long id,
            @RequestParam("reviewNotes") String reviewNotes,
            HttpServletRequest req,
            HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        try {
            service.denyPacket(ds, userId, id, reviewNotes);
            return "redirect:/pre-enrollment/" + id + "?notice=" + enc("Registration packet denied.");
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return "redirect:/pre-enrollment/" + id + "?error=" + enc(ex.getMessage());
        }
    }

    @PostMapping("/pre-enrollment/{id}/approve")
    @AuditsStudentAccess(action = "approved_and_enrolled_pre_enrollment_packet")
    public String approveAndEnroll(
            @PathVariable("id") long id,
            @RequestParam(name = "confirmedNotDuplicate", defaultValue = "false") boolean confirmedNotDuplicate,
            @RequestParam(name = "reviewNotes", required = false) String reviewNotes,
            HttpServletRequest req,
            HttpServletResponse res) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        long userId = requireUserId(req);
        try {
            PromotionResult result = service.approveAndEnroll(ds, userId, id, confirmedNotDuplicate, reviewNotes);
            String formsNote = "";
            OlrCustomFormService cfSvc = this.olrCustomFormService != null
                    ? this.olrCustomFormService
                    : new OlrCustomFormService();
            try {
                int promotedForms = cfSvc.promotePacketFormsToStudent(ds, userId, id, result.studentId());
                if (promotedForms > 0) {
                    formsNote = " " + promotedForms + " custom form" + (promotedForms == 1 ? "" : "s")
                            + " saved to student record.";
                }
            } catch (RuntimeException ignored) {
                // Never block enrollment completion if custom form promotion encounters an error.
            }
            String noticeText;
            if (result.linkedExistingFamilyAccount()) {
                noticeText = "Student enrolled (SIS ID " + result.sisId()
                        + ") and linked directly to their existing Family Access account." + formsNote;
            } else {
                String inviteNote = "";
                PortalAccessService portalSvc = this.portalAccessService;
                if (portalSvc != null
                        && result.primaryUnlinkedGuardianId() != null
                        && result.primaryUnlinkedGuardianEmail() != null
                        && result.schoolId() > 0) {
                    try {
                        portalSvc.issueGuardianInvitation(
                                ds,
                                userId,
                                result.studentId(),
                                result.primaryUnlinkedGuardianId(),
                                result.schoolId(),
                                result.primaryUnlinkedGuardianEmail());
                        inviteNote = " Family Access activation invite prepared for "
                                + result.primaryUnlinkedGuardianEmail() + ".";
                    } catch (RuntimeException ignored) {
                        // Never block enrollment completion if invitation creation fails.
                    }
                }
                noticeText = "Student enrolled (SIS ID " + result.sisId() + ") with "
                        + result.guardiansCreated() + " guardian link(s)." + inviteNote + formsNote;
            }
            return "redirect:/pre-enrollment/" + id + "?notice=" + enc(noticeText);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return "redirect:/pre-enrollment/" + id + "?error=" + enc(ex.getMessage());
        }
    }

    // ---- helpers ----------------------------------------------------------------------------------------

    private TenantDescriptor requireTenant() {
        return TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district"));
    }

    private long requireUserId(HttpServletRequest req) {
        var auth = TemplateSecurity.currentUser();
        if (auth != null && auth.userId() > 0) {
            return auth.userId();
        }
        Object attr = req.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number uid && uid.longValue() > 0) {
            return uid.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign-in required");
    }

    private QueueAccess requireQueueAccess(DataSource ds, long userId) {
        QueueAccess qa = access.accessFor(ds, userId);
        if (!qa.canAccess()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to access Pre-Enrollment");
        }
        return qa;
    }

    private static List<SchoolOption> filterSchools(List<SchoolOption> all, QueueAccess qa) {
        if (qa.districtWide()) {
            return all;
        }
        return all.stream().filter(s -> qa.schoolIds().contains(s.id())).toList();
    }

    private static String schoolScopeLabel(List<SchoolOption> allowedSchools, QueueAccess qa) {
        if (qa.districtWide()) {
            return "All schools";
        }
        if (allowedSchools.size() == 1) {
            return allowedSchools.getFirst().name();
        }
        return allowedSchools.size() + " schools";
    }

    private static void populateShell(Model model, TenantDescriptor tenant, HttpServletRequest req, String schoolName) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolName);
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(req));
        String query = req.getQueryString();
        String path = req.getRequestURI() + (query == null || query.isBlank() ? "" : "?" + query);
        model.addAttribute("currentPath", path);
    }

    private static void noStore(HttpServletResponse res) {
        res.setHeader("Cache-Control", "private, no-store");
        res.setHeader("Vary", "Cookie");
    }

    private static String enc(String text) {
        return URLEncoder.encode(text == null ? "" : text, StandardCharsets.UTF_8);
    }
}
