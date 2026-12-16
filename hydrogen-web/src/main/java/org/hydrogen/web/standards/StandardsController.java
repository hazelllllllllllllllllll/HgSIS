package org.hydrogen.web.standards;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.classes.ClassWorkspaceService;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.standards.StandardsAccessService;
import org.hydrogen.domain.standards.StandardsCatalogService;
import org.hydrogen.domain.standards.StandardsGradebookService;
import org.hydrogen.domain.standards.StandardsModels.*;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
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

/**
 * Standards catalog and mapping ({@code /district/standards}, {@code standards.manage}) and the K-5 standards
 * gradebook ({@code /standards/sections/{sectionId}}). Every student-touching handler is
 * {@link AuditsStudentAccess}-annotated, every response is {@code Cache-Control: private, no-store} with
 * {@code Vary: Cookie}, and no page title ever carries a student name. When the {@code standards_grading} module is
 * off, both route families answer 404.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class StandardsController {

    private static final long MAX_CSV_BYTES = 2 * 1024 * 1024;

    private final TenantPoolManager pools;
    private final StandardsAccessService access;
    private final StandardsCatalogService catalog;
    private final StandardsGradebookService gradebook;
    private final SchoolDirectory schools;
    private final ClassWorkspaceService classWorkspace;

    public StandardsController(
            TenantPoolManager pools,
            StandardsAccessService access,
            StandardsCatalogService catalog,
            StandardsGradebookService gradebook,
            SchoolDirectory schools) {
        this(pools, access, catalog, gradebook, schools, null);
    }

    @Autowired
    public StandardsController(
            TenantPoolManager pools,
            StandardsAccessService access,
            StandardsCatalogService catalog,
            StandardsGradebookService gradebook,
            SchoolDirectory schools,
            ObjectProvider<ClassWorkspaceService> classWorkspaceProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.access = Objects.requireNonNull(access, "access");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.gradebook = Objects.requireNonNull(gradebook, "gradebook");
        this.schools = Objects.requireNonNull(schools, "schools");
        this.classWorkspace = classWorkspaceProvider != null ? classWorkspaceProvider.getIfAvailable() : null;
    }

    // ---- Catalog (district) ------------------------------------------------------------------------------

    @GetMapping("/district/standards")
    @NonStudentEndpoint("District standards catalog: frameworks, translations and course mappings; no student data.")
    public String catalogPage(
            @RequestParam(name = "frameworkId", required = false) Long frameworkId,
            @RequestParam(name = "domainId", required = false) Long domainId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireManage(ds, actor);
        Long yearId = catalog.currentSchoolYearId(ds);
        List<FrameworkRow> frameworks = catalog.listFrameworks(ds, actor, yearId);
        Long selectedFramework = frameworkId != null ? frameworkId : (frameworks.isEmpty() ? null : frameworks.getFirst().id());
        List<DomainRow> domains = selectedFramework == null ? List.of() : catalog.listDomains(ds, actor, selectedFramework);
        Long selectedDomain = domainId != null ? domainId : (domains.isEmpty() ? null : domains.getFirst().id());
        List<DomainRow> allDomains = new ArrayList<>();
        for (FrameworkRow f : frameworks) {
            allDomains.addAll(catalog.listDomains(ds, actor, f.id()));
        }
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", "All schools");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("schoolYearId", yearId == null ? 0L : yearId);
        model.addAttribute("frameworks", frameworks);
        model.addAttribute("selectedFrameworkId", selectedFramework);
        model.addAttribute("coverage", selectedFramework == null ? null : catalog.coverage(ds, actor, selectedFramework));
        model.addAttribute("domains", domains);
        model.addAttribute("selectedDomainId", selectedDomain);
        model.addAttribute("standards", selectedDomain == null ? List.of() : catalog.listStandards(ds, actor, selectedDomain));
        model.addAttribute("allDomains", allDomains);
        model.addAttribute("courses", catalog.listCourses(ds, actor));
        model.addAttribute("mappings", catalog.listMappings(ds, actor));
        model.addAttribute("packName", catalog.pack().displayName());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "standards/catalog";
    }

    @PostMapping("/district/standards/import-pack")
    @NonStudentEndpoint("Imports the state standards starter pack; no student data.")
    public String importPack(
            @RequestParam("schoolYearId") long schoolYearId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        requireManage(ds, actor);
        try {
            ImportSummary s = catalog.importPack(ds, actor, schoolYearId, null);
            redirect.addAttribute("notice", "Standards pack imported: " + s.frameworksCreated() + " framework(s) created, "
                    + s.frameworksSkipped() + " already present, " + s.domains() + " domain(s), " + s.standards()
                    + " standard(s), " + s.translations() + " translation(s).");
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/district/standards";
    }

    @PostMapping("/district/standards/import-csv")
    @NonStudentEndpoint("Validates and imports a district standards CSV; no student data.")
    public String importCsv(
            @RequestParam("file") MultipartFile file,
            @RequestParam("schoolYearId") long schoolYearId,
            @RequestParam(name = "mode", defaultValue = "preview") String mode,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) throws IOException {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        requireManage(ds, actor);
        if (file == null || file.isEmpty()) {
            redirect.addAttribute("error", "Choose a standards CSV file to upload.");
            return "redirect:/district/standards";
        }
        if (file.getSize() > MAX_CSV_BYTES) {
            redirect.addAttribute("error", "Standards CSV exceeds the 2 MB limit.");
            return "redirect:/district/standards";
        }
        String text = new String(file.getBytes(), StandardCharsets.UTF_8);
        CsvPreview preview = catalog.previewCsv(text);
        if (!preview.ok()) {
            redirect.addAttribute("error", "CSV not imported. " + preview.errors().size() + " problem(s): "
                    + String.join(" ", preview.errors().stream().limit(5).toList()));
            return "redirect:/district/standards";
        }
        if (!"commit".equals(mode)) {
            redirect.addAttribute("notice", "CSV is valid: " + preview.validRows() + " standard(s) ready. Choose Import to commit.");
            return "redirect:/district/standards";
        }
        try {
            ImportSummary s = catalog.importCsv(ds, actor, schoolYearId, null, text);
            redirect.addAttribute("notice", "CSV imported: " + s.standards() + " new standard(s), " + s.translations()
                    + " translation(s).");
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/district/standards";
    }

    @GetMapping("/district/standards/export.csv")
    @NonStudentEndpoint("Exports the standards catalog as CSV; no student data.")
    public ResponseEntity<byte[]> exportCsv(
            @RequestParam(name = "frameworkId", required = false) Long frameworkId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireManage(ds, actor);
        String csv = catalog.exportCsv(ds, actor, frameworkId, catalog.currentSchoolYearId(ds));
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename("standards-catalog.csv", StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }

    @PostMapping("/district/standards/translations")
    @NonStudentEndpoint("Saves es/ar/bn translations of domains and standards; no student data.")
    public String saveTranslations(
            @RequestParam("entityType") String entityType,
            @RequestParam("entityId") long entityId,
            @RequestParam(name = "es", required = false) String es,
            @RequestParam(name = "ar", required = false) String ar,
            @RequestParam(name = "bn", required = false) String bn,
            @RequestParam(name = "frameworkId", required = false) Long frameworkId,
            @RequestParam(name = "domainId", required = false) Long domainId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        requireManage(ds, actor);
        try {
            catalog.saveTranslation(ds, actor, entityType, entityId, "es", es);
            catalog.saveTranslation(ds, actor, entityType, entityId, "ar", ar);
            catalog.saveTranslation(ds, actor, entityType, entityId, "bn", bn);
            redirect.addAttribute("notice", "Translations saved.");
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        keepSelection(redirect, frameworkId, domainId);
        return "redirect:/district/standards";
    }

    @PostMapping("/district/standards/mappings")
    @NonStudentEndpoint("Maps a course to a standards domain; no student data.")
    public String addMapping(
            @RequestParam("courseId") long courseId,
            @RequestParam("domainId") long domainId,
            @RequestParam(name = "gradeLevel", required = false) String gradeLevel,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        requireManage(ds, actor);
        try {
            catalog.mapCourse(ds, actor, courseId, domainId, gradeLevel);
            redirect.addAttribute("notice", "Course mapped to domain.");
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/district/standards";
    }

    @PostMapping("/district/standards/mappings/{mappingId}/remove")
    @NonStudentEndpoint("Removes a course-to-domain mapping; no student data.")
    public String removeMapping(
            @PathVariable("mappingId") long mappingId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        requireManage(ds, actor);
        catalog.unmapCourse(ds, actor, mappingId);
        redirect.addAttribute("notice", "Mapping removed.");
        return "redirect:/district/standards";
    }

    // ---- Gradebook ---------------------------------------------------------------------------------------

    @GetMapping("/standards/sections/{sectionId}")
    @AuditsStudentAccess(action = "viewed_standards_gradebook")
    public String gradebookPage(
            @PathVariable("sectionId") long sectionId,
            @RequestParam(name = "periodId", required = false) Long periodId,
            @RequestParam(name = "domainId", required = false) Long domainId,
            @RequestParam(name = "grade", required = false) String grade,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        requireModule(ds);
        SectionGrid grid;
        try {
            grid = gradebook.loadSection(ds, actor, sectionId, periodId, domainId, grade);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        final SectionGrid loaded = grid;
        String schoolName = schools.active(ds).stream().filter(s -> s.id() == loaded.section().schoolId())
                .map(SchoolOption::name).findFirst().orElse("School");
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolName);
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("grid", grid);
        model.addAttribute("classHeader", classWorkspace != null
                ? classWorkspace.loadHeaderContext(ds, actor, sectionId).orElse(null)
                : null);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "standards/gradebook";
    }

    @PostMapping("/standards/sections/{sectionId}/marks")
    @AuditsStudentAccess(action = "edited_standards_marks")
    public String saveMarks(
            @PathVariable("sectionId") long sectionId,
            @RequestParam("periodId") long periodId,
            @RequestParam(name = "domainId", required = false) Long domainId,
            @RequestParam(name = "grade", required = false) String grade,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        requireModule(ds);
        List<MarkEntry> entries = new ArrayList<>();
        for (Map.Entry<String, String[]> p : request.getParameterMap().entrySet()) {
            String key = p.getKey();
            if (!key.startsWith("m_")) {
                continue;
            }
            String[] parts = key.substring(2).split("_");
            if (parts.length != 2) {
                continue;
            }
            try {
                long studentId = Long.parseLong(parts[0]);
                long standardId = Long.parseLong(parts[1]);
                String code = p.getValue().length == 0 ? "" : p.getValue()[0];
                boolean accommodated = request.getParameter("a_" + studentId + "_" + standardId) != null;
                entries.add(new MarkEntry(studentId, standardId, code, accommodated));
            } catch (NumberFormatException ignored) {
                // Ignore malformed field names; they cannot map to a cell.
            }
        }
        try {
            int n = gradebook.saveMarks(ds, actor, sectionId, periodId, entries);
            redirect.addAttribute("notice", "Saved " + n + " mark(s).");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return gridRedirect(redirect, sectionId, periodId, domainId, grade);
    }

    @PostMapping("/standards/sections/{sectionId}/fill-suggested")
    @AuditsStudentAccess(action = "edited_standards_marks")
    public String fillSuggested(
            @PathVariable("sectionId") long sectionId,
            @RequestParam("periodId") long periodId,
            @RequestParam(name = "domainId", required = false) Long domainId,
            @RequestParam(name = "grade", required = false) String grade,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        requireModule(ds);
        try {
            int n = gradebook.fillEmptyFromSuggested(ds, actor, sectionId, periodId, domainId, grade);
            redirect.addAttribute("notice", "Filled " + n + " empty cell(s) from evidence suggestions.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return gridRedirect(redirect, sectionId, periodId, domainId, grade);
    }

    @PostMapping("/standards/sections/{sectionId}/evidence")
    @AuditsStudentAccess(action = "edited_standards_marks")
    public String addEvidence(
            @PathVariable("sectionId") long sectionId,
            @RequestParam("periodId") long periodId,
            @RequestParam("title") String title,
            @RequestParam("evidenceDate") String evidenceDate,
            @RequestParam(name = "notes", required = false) String notes,
            @RequestParam(name = "published", required = false) String published,
            @RequestParam(name = "standardId", required = false) List<Long> standardIds,
            @RequestParam(name = "domainId", required = false) Long domainId,
            @RequestParam(name = "grade", required = false) String grade,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        requireModule(ds);
        List<EvidenceScoreEntry> scores = new ArrayList<>();
        for (Map.Entry<String, String[]> p : request.getParameterMap().entrySet()) {
            if (!p.getKey().startsWith("sc_") || p.getValue().length == 0 || p.getValue()[0].isBlank()) {
                continue;
            }
            String[] parts = p.getKey().substring(3).split("_");
            if (parts.length == 2) {
                try {
                    scores.add(new EvidenceScoreEntry(Long.parseLong(parts[0]), Long.parseLong(parts[1]), p.getValue()[0]));
                } catch (NumberFormatException ignored) {
                    // Not a score field.
                }
            }
        }
        try {
            LocalDate date = LocalDate.parse(evidenceDate.trim());
            gradebook.addEvidence(ds, actor, new EvidenceRequest(sectionId, periodId, title, date, notes, published != null,
                    standardIds == null ? List.of() : standardIds, scores));
            redirect.addAttribute("notice", "Evidence logged.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (DateTimeParseException e) {
            redirect.addAttribute("error", "Evidence date must be YYYY-MM-DD.");
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return gridRedirect(redirect, sectionId, periodId, domainId, grade);
    }

    @PostMapping("/standards/sections/{sectionId}/comments")
    @AuditsStudentAccess(action = "edited_standards_marks")
    public String saveComment(
            @PathVariable("sectionId") long sectionId,
            @RequestParam("periodId") long periodId,
            @RequestParam("studentId") long studentId,
            @RequestParam(name = "commentDomainId", required = false) Long commentDomainId,
            @RequestParam(name = "snippetId", required = false) List<Long> snippetIds,
            @RequestParam(name = "freeText", required = false) String freeText,
            @RequestParam(name = "domainId", required = false) Long domainId,
            @RequestParam(name = "grade", required = false) String grade,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        requireModule(ds);
        try {
            gradebook.saveComment(ds, actor, sectionId, periodId, studentId, commentDomainId, snippetIds, freeText);
            redirect.addAttribute("notice", "Comment saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return gridRedirect(redirect, sectionId, periodId, domainId, grade);
    }

    @PostMapping("/standards/sections/{sectionId}/post")
    @AuditsStudentAccess(action = "edited_standards_marks")
    public String postMarks(
            @PathVariable("sectionId") long sectionId,
            @RequestParam("periodId") long periodId,
            @RequestParam(name = "domainId", required = false) Long domainId,
            @RequestParam(name = "grade", required = false) String grade,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        requireModule(ds);
        try {
            PostResult r = gradebook.postMarks(ds, actor, sectionId, periodId);
            String warn = r.blankCells() > 0
                    ? " " + r.blankCells() + " mapped standard cell(s) are still blank; enter NA if not assessed this term."
                    : "";
            redirect.addAttribute("notice", "Posted " + r.posted() + " mark(s)." + warn);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return gridRedirect(redirect, sectionId, periodId, domainId, grade);
    }

    // ---- Helpers -----------------------------------------------------------------------------------------

    private void requireManage(DataSource ds, long actor) {
        if (!access.moduleEnabled(ds)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Standards grading is not enabled");
        }
        if (!access.canManage(ds, actor)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to manage standards");
        }
    }

    private void requireModule(DataSource ds) {
        if (!access.moduleEnabled(ds)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Standards grading is not enabled");
        }
    }

    private static String gridRedirect(RedirectAttributes redirect, long sectionId, long periodId, Long domainId, String grade) {
        Map<String, Object> q = new LinkedHashMap<>();
        q.put("periodId", periodId);
        if (domainId != null) {
            q.put("domainId", domainId);
        }
        if (grade != null && !grade.isBlank()) {
            q.put("grade", grade);
        }
        q.forEach(redirect::addAttribute);
        return "redirect:/standards/sections/" + sectionId;
    }

    private static void keepSelection(RedirectAttributes redirect, Long frameworkId, Long domainId) {
        if (frameworkId != null) {
            redirect.addAttribute("frameworkId", frameworkId);
        }
        if (domainId != null) {
            redirect.addAttribute("domainId", domainId);
        }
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
}
