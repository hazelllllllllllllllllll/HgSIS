package org.hydrogen.web.pbis;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.pbis.PbisAccessService;
import org.hydrogen.domain.pbis.PbisEquityService;
import org.hydrogen.domain.pbis.PbisModels;
import org.hydrogen.domain.pbis.PbisModels.AwardPointsRequest;
import org.hydrogen.domain.pbis.PbisModels.BatchAwardRequest;
import org.hydrogen.domain.pbis.PbisModels.BatchAwardResult;
import org.hydrogen.domain.pbis.PbisModels.ExpectationRow;
import org.hydrogen.domain.pbis.PbisModels.PointLedgerEntry;
import org.hydrogen.domain.pbis.PbisModels.RedeemStoreItemRequest;
import org.hydrogen.domain.pbis.PbisModels.RedemptionResult;
import org.hydrogen.domain.pbis.PbisModels.RosterStudentTile;
import org.hydrogen.domain.pbis.PbisModels.SaveExpectationRequest;
import org.hydrogen.domain.pbis.PbisModels.SaveStoreItemRequest;
import org.hydrogen.domain.pbis.PbisModels.SchoolAccess;
import org.hydrogen.domain.pbis.PbisModels.SchoolEquityReport;
import org.hydrogen.domain.pbis.PbisModels.SchoolPbisSummary;
import org.hydrogen.domain.pbis.PbisModels.StoreItemRow;
import org.hydrogen.domain.pbis.PbisModels.StudentBalanceSummary;
import org.hydrogen.domain.pbis.PbisService;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Web controller for PBIS Positive Behavior overview, 1-tap teacher point awards, school store
 * inventory and atomic redemptions, subgroup equity analytics, and school expectations setup
 * ({@code /pbis}, {@code /pbis/tap}, {@code /pbis/award}, {@code /pbis/store},
 * {@code /pbis/store/items}, {@code /pbis/store/redeem}, {@code /pbis/equity},
 * {@code /pbis/settings}, {@code /pbis/settings/expectations}).
 *
 * <p>Security &amp; FERPA invariants:
 * <ul>
 *   <li>Every route carries {@link AuditsStudentAccess}, enforces {@code Cache-Control: private, no-store}
 *       with {@code Vary: Cookie}, requires an authenticated actor ({@code 401}), and enforces school-scoped
 *       {@code pbis.award} or {@code pbis.manage} permissions ({@code 403}).</li>
 *   <li>All POST handlers rely on Spring Security CSRF tokens and validate school scope.</li>
 *   <li>Page titles never contain student names; displayed student names and IDs carry {@code data-pii-blur}.</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "pbis")
public class PbisController {

    private static final DateTimeFormatter TIMESTAMP_FMT = DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.US);

    /** Selectable classroom section option scoped to a school. */
    public record SectionChoice(long id, String label, String room) {}

    /** Selectable school year option for PBIS equity analytics. */
    public record SchoolYearChoice(long id, String name, boolean current) {}

    /** Allowed non-teal badge color choices offered in the expectations UI. */
    public static final List<String[]> UI_BADGE_COLORS = List.of(
            new String[] {"blue", "Blue"},
            new String[] {"indigo", "Indigo"},
            new String[] {"emerald", "Emerald Green"},
            new String[] {"amber", "Amber"},
            new String[] {"rose", "Rose"},
            new String[] {"violet", "Violet"},
            new String[] {"slate", "Slate"});

    /** Human-readable store item category choices matching {@link PbisModels#STORE_CATEGORIES}. */
    public static final List<String[]> UI_STORE_CATEGORIES = List.of(
            new String[] {"privilege", "Privilege"},
            new String[] {"school_supply", "School Supply"},
            new String[] {"snack", "Snack"},
            new String[] {"event", "Event Pass"},
            new String[] {"merchandise", "Merchandise"},
            new String[] {"recognition", "Recognition"},
            new String[] {"other", "Other"});

    /** Human-readable campus location choices matching {@link PbisModels#LOCATION_CODES}. */
    public static final List<String[]> UI_LOCATIONS = List.of(
            new String[] {"classroom", "Classroom"},
            new String[] {"hallway", "Hallway"},
            new String[] {"cafeteria", "Cafeteria"},
            new String[] {"bus", "Bus"},
            new String[] {"playground", "Playground"},
            new String[] {"gym", "Gym"},
            new String[] {"library", "Library"},
            new String[] {"assembly", "Assembly"},
            new String[] {"other", "Other"});

    private final TenantPoolManager pools;
    private final PbisAccessService accessService;
    private final PbisService pbisService;
    private final PbisEquityService equityService;
    private final SchoolDirectory schoolDirectory;

    @Autowired
    public PbisController(
            TenantPoolManager pools,
            PbisAccessService accessService,
            PbisService pbisService,
            PbisEquityService equityService,
            ObjectProvider<SchoolDirectory> schoolDirectoryProvider) {
        this(
                pools,
                accessService,
                pbisService,
                equityService,
                schoolDirectoryProvider != null
                        ? schoolDirectoryProvider.getIfAvailable(SchoolDirectory::new)
                        : new SchoolDirectory());
    }

    public PbisController(
            TenantPoolManager pools,
            PbisAccessService accessService,
            PbisService pbisService,
            PbisEquityService equityService,
            SchoolDirectory schoolDirectory) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.pbisService = Objects.requireNonNull(pbisService, "pbisService");
        this.equityService = Objects.requireNonNull(equityService, "equityService");
        this.schoolDirectory = Objects.requireNonNull(schoolDirectory, "schoolDirectory");
    }

    @ExceptionHandler(SecurityException.class)
    public void handleSecurityException(SecurityException ex) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
    }

    // ---- Overview Dashboard (/pbis) ------------------------------------------------------------------------

    @GetMapping("/pbis")
    @AuditsStudentAccess(action = "pbis.overview.view")
    public String overview(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        SchoolAccess access = requireAwardAccess(ds, actor, resolvedSchoolId);

        long schoolYearId = pbisService.resolveCurrentSchoolYearId(ds);
        String schoolYearName = loadSchoolYearName(ds, schoolYearId);

        SchoolPbisSummary summary;
        List<ExpectationRow> expectations;
        List<PointLedgerEntry> recentLedger;
        try {
            summary = pbisService.getSchoolSummary(ds, actor, resolvedSchoolId, schoolYearId);
            expectations = pbisService.listExpectations(ds, actor, resolvedSchoolId, true);
            recentLedger = pbisService.listRecentSchoolLedger(ds, actor, resolvedSchoolId, schoolYearId, 20);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, accessibleIds);
        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, access, request);
        model.addAttribute("schoolYearName", schoolYearName);
        model.addAttribute("summary", summary);
        model.addAttribute("expectations", expectations);
        model.addAttribute("recentLedger", recentLedger);
        model.addAttribute("notice", clean(notice));
        model.addAttribute("error", clean(error));
        return "pbis/index";
    }

    // ---- 1-Tap Teacher Point Award (/pbis/tap & POST /pbis/award) ------------------------------------------

    @GetMapping("/pbis/tap")
    @AuditsStudentAccess(action = "pbis.tap.view")
    public String tap(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "sectionId", required = false) Long sectionId,
            @RequestParam(name = "q", required = false) String q,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        SchoolAccess access = requireAwardAccess(ds, actor, resolvedSchoolId);

        long schoolYearId = pbisService.resolveCurrentSchoolYearId(ds);
        String schoolYearName = loadSchoolYearName(ds, schoolYearId);
        String cleanQuery = clean(q);
        Long resolvedSectionId = (sectionId != null && sectionId > 0) ? sectionId : null;

        List<ExpectationRow> expectations;
        List<RosterStudentTile> students;
        List<SectionChoice> sections = loadSectionsForSchool(ds, actor, resolvedSchoolId);
        try {
            expectations = pbisService.listExpectations(ds, actor, resolvedSchoolId, true);
            if (resolvedSectionId != null) {
                students = pbisService.listSectionRosterForTap(
                        ds, actor, resolvedSchoolId, schoolYearId, resolvedSectionId);
            } else {
                students = pbisService.listSchoolStudentsForTap(
                        ds, actor, resolvedSchoolId, schoolYearId, cleanQuery, 120);
            }
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, accessibleIds);
        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, access, request);
        model.addAttribute("schoolYearName", schoolYearName);
        model.addAttribute("expectations", expectations);
        model.addAttribute("students", students);
        model.addAttribute("sections", sections);
        model.addAttribute("selectedSectionId", resolvedSectionId);
        model.addAttribute("searchQuery", cleanQuery != null ? cleanQuery : "");
        model.addAttribute("notice", clean(notice));
        model.addAttribute("error", clean(error));
        return "pbis/tap";
    }

    @PostMapping("/pbis/award")
    @AuditsStudentAccess(action = "pbis.points.award")
    public String award(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "sectionId", required = false) Long sectionId,
            @RequestParam(name = "q", required = false) String q,
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam(name = "singleStudentId", required = false) Long singleStudentId,
            @RequestParam(name = "studentIds", required = false) List<Long> studentIds,
            @RequestParam(name = "awardWholeSection", defaultValue = "false") boolean awardWholeSection,
            @RequestParam(name = "expectationId", required = false) Long expectationId,
            @RequestParam(name = "points", required = false) Integer points,
            @RequestParam(name = "locationCode", required = false) String locationCode,
            @RequestParam(name = "note", required = false) String note,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        requireAwardAccess(ds, actor, resolvedSchoolId);

        redirect.addAttribute("schoolId", resolvedSchoolId);
        if (sectionId != null && sectionId > 0) {
            redirect.addAttribute("sectionId", sectionId);
        }
        String cleanQuery = clean(q);
        if (cleanQuery != null) {
            redirect.addAttribute("q", cleanQuery);
        }

        long schoolYearId = pbisService.resolveCurrentSchoolYearId(ds);
        Long resolvedExpectationId = (expectationId != null && expectationId > 0) ? expectationId : null;
        Integer resolvedPoints = (points != null && points > 0) ? points : null;
        String cleanLocation = clean(locationCode);
        String cleanNote = clean(note);

        try {
            if (singleStudentId != null && singleStudentId > 0) {
                PointLedgerEntry entry = pbisService.awardPoints(
                        ds,
                        actor,
                        new AwardPointsRequest(
                                resolvedSchoolId,
                                schoolYearId,
                                singleStudentId,
                                resolvedExpectationId,
                                resolvedPoints,
                                cleanLocation,
                                cleanNote));
                redirect.addAttribute(
                        "notice",
                        "Awarded +" + entry.pointsDelta()
                                + (entry.pointsDelta() == 1 ? " PBIS point." : " PBIS points."));
            } else if (awardWholeSection && sectionId != null && sectionId > 0) {
                BatchAwardResult result = pbisService.awardSectionRoster(
                        ds,
                        actor,
                        resolvedSchoolId,
                        schoolYearId,
                        sectionId,
                        resolvedExpectationId,
                        resolvedPoints,
                        cleanLocation,
                        cleanNote);
                redirect.addAttribute(
                        "notice",
                        "Awarded " + result.totalPointsAwarded() + " total points across "
                                + result.awardedCount()
                                + (result.awardedCount() == 1 ? " student." : " students."));
            } else {
                Set<Long> targets = new LinkedHashSet<>();
                if (studentId != null && studentId > 0) {
                    targets.add(studentId);
                }
                if (studentIds != null) {
                    for (Long sid : studentIds) {
                        if (sid != null && sid > 0) {
                            targets.add(sid);
                        }
                    }
                }
                if (targets.isEmpty()) {
                    redirect.addAttribute("error", "Select at least one student to award points.");
                } else if (targets.size() == 1) {
                    long onlyStudentId = targets.iterator().next();
                    PointLedgerEntry entry = pbisService.awardPoints(
                            ds,
                            actor,
                            new AwardPointsRequest(
                                    resolvedSchoolId,
                                    schoolYearId,
                                    onlyStudentId,
                                    resolvedExpectationId,
                                    resolvedPoints,
                                    cleanLocation,
                                    cleanNote));
                    redirect.addAttribute(
                            "notice",
                            "Awarded +" + entry.pointsDelta()
                                    + (entry.pointsDelta() == 1 ? " PBIS point." : " PBIS points."));
                } else {
                    BatchAwardResult result = pbisService.awardBatchPoints(
                            ds,
                            actor,
                            new BatchAwardRequest(
                                    resolvedSchoolId,
                                    schoolYearId,
                                    new ArrayList<>(targets),
                                    resolvedExpectationId,
                                    resolvedPoints,
                                    cleanLocation,
                                    cleanNote));
                    redirect.addAttribute(
                            "notice",
                            "Awarded " + result.totalPointsAwarded() + " total points across "
                                    + result.awardedCount() + " students.");
                }
            }
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/pbis/tap";
    }

    // ---- School Store Inventory & Atomic Redemptions (/pbis/store) -----------------------------------------

    @GetMapping("/pbis/store")
    @AuditsStudentAccess(action = "pbis.store.view")
    public String store(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam(name = "q", required = false) String q,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        SchoolAccess access = requireAwardAccess(ds, actor, resolvedSchoolId);

        long schoolYearId = pbisService.resolveCurrentSchoolYearId(ds);
        String schoolYearName = loadSchoolYearName(ds, schoolYearId);
        String cleanQuery = clean(q);
        Long selectedStudentId = (studentId != null && studentId > 0) ? studentId : null;

        List<StoreItemRow> items;
        List<RosterStudentTile> students;
        StudentBalanceSummary selectedBalance = null;
        List<PointLedgerEntry> recentRedemptions;
        try {
            items = pbisService.listStoreItems(ds, actor, resolvedSchoolId, !access.canManage());
            students = pbisService.listSchoolStudentsForTap(
                    ds, actor, resolvedSchoolId, schoolYearId, cleanQuery, 200);
            if (selectedStudentId != null) {
                selectedBalance = pbisService.getStudentBalanceSummary(
                        ds, actor, resolvedSchoolId, schoolYearId, selectedStudentId);
            }
            recentRedemptions = pbisService.listRecentSchoolLedger(
                            ds, actor, resolvedSchoolId, schoolYearId, 30)
                    .stream()
                    .filter(e -> PbisModels.ENTRY_TYPE_SPEND.equals(e.entryType()))
                    .limit(15)
                    .toList();
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, accessibleIds);
        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, access, request);
        model.addAttribute("schoolYearName", schoolYearName);
        model.addAttribute("items", items);
        model.addAttribute("students", students);
        model.addAttribute("selectedStudentId", selectedStudentId);
        model.addAttribute("selectedBalance", selectedBalance);
        model.addAttribute("recentRedemptions", recentRedemptions);
        model.addAttribute("searchQuery", cleanQuery != null ? cleanQuery : "");
        model.addAttribute("notice", clean(notice));
        model.addAttribute("error", clean(error));
        return "pbis/store";
    }

    @PostMapping("/pbis/store/items")
    @AuditsStudentAccess(action = "pbis.store.manage")
    public String saveStoreItem(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "itemId", required = false) Long itemId,
            @RequestParam(name = "toggleActive", required = false) Boolean toggleActive,
            @RequestParam(name = "title", required = false) String title,
            @RequestParam(name = "category", required = false) String category,
            @RequestParam(name = "description", required = false) String description,
            @RequestParam(name = "pointCost", required = false) Integer pointCost,
            @RequestParam(name = "stockQty", required = false) String stockQtyRaw,
            @RequestParam(name = "active", defaultValue = "true") boolean active,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        requireManageAccess(ds, actor, resolvedSchoolId);

        redirect.addAttribute("schoolId", resolvedSchoolId);
        try {
            if (itemId != null && itemId > 0 && toggleActive != null) {
                StoreItemRow updated = pbisService.setStoreItemActive(ds, actor, itemId, toggleActive);
                redirect.addAttribute(
                        "notice",
                        updated.active() ? "Store item activated." : "Store item deactivated.");
            } else {
                Integer parsedStock = parseOptionalNonNegativeInt(stockQtyRaw, "Stock quantity");
                int resolvedCost = pointCost != null ? pointCost : 0;
                SaveStoreItemRequest saveReq = new SaveStoreItemRequest(
                        resolvedSchoolId,
                        title,
                        category,
                        description,
                        resolvedCost,
                        parsedStock,
                        active);
                if (itemId != null && itemId > 0) {
                    pbisService.updateStoreItem(ds, actor, itemId, saveReq);
                    redirect.addAttribute("notice", "Updated store item.");
                } else {
                    pbisService.createStoreItem(ds, actor, saveReq);
                    redirect.addAttribute("notice", "Added store item to inventory.");
                }
            }
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/pbis/store";
    }

    @PostMapping("/pbis/store/redeem")
    @AuditsStudentAccess(action = "pbis.store.redeem")
    public String redeemStoreItem(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam(name = "storeItemId", required = false) Long storeItemId,
            @RequestParam(name = "note", required = false) String note,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> accessibleIds = requireAccessibleSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(accessibleIds, schoolId);
        requireAwardAccess(ds, actor, resolvedSchoolId);

        redirect.addAttribute("schoolId", resolvedSchoolId);
        if (studentId != null && studentId > 0) {
            redirect.addAttribute("studentId", studentId);
        }

        if (studentId == null || studentId <= 0) {
            redirect.addAttribute("error", "Choose a student before redeeming a store reward.");
            return "redirect:/pbis/store";
        }
        if (storeItemId == null || storeItemId <= 0) {
            redirect.addAttribute("error", "Choose a valid store item to redeem.");
            return "redirect:/pbis/store";
        }

        long schoolYearId = pbisService.resolveCurrentSchoolYearId(ds);
        try {
            RedemptionResult result = pbisService.redeemStoreItem(
                    ds,
                    actor,
                    new RedeemStoreItemRequest(
                            resolvedSchoolId,
                            schoolYearId,
                            studentId,
                            storeItemId,
                            clean(note)));
            StringBuilder msg = new StringBuilder("Reward redeemed. Remaining balance: ")
                    .append(result.remainingBalance())
                    .append(" pts.");
            if (result.remainingStockQty() != null) {
                msg.append(" Stock left: ").append(result.remainingStockQty()).append(".");
            }
            redirect.addAttribute("notice", msg.toString());
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/pbis/store";
    }

    // ---- Subgroup PBIS vs Discipline Equity Ratios (/pbis/equity) ------------------------------------------

    @GetMapping("/pbis/equity")
    @AuditsStudentAccess(action = "pbis.equity.view")
    public String equity(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> manageableIds = requireManageableSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(manageableIds, schoolId);
        SchoolAccess access = requireManageAccess(ds, actor, resolvedSchoolId);

        List<SchoolYearChoice> schoolYears = loadSchoolYears(ds);
        long resolvedYearId = (schoolYearId != null && schoolYearId > 0)
                ? schoolYearId
                : pbisService.resolveCurrentSchoolYearId(ds);

        SchoolEquityReport report;
        try {
            report = equityService.computeSchoolEquityReport(ds, actor, resolvedSchoolId, resolvedYearId);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, manageableIds);
        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, access, request);
        model.addAttribute("report", report);
        model.addAttribute("schoolYears", schoolYears);
        model.addAttribute("selectedSchoolYearId", resolvedYearId);
        model.addAttribute("notice", clean(notice));
        model.addAttribute("error", clean(error));
        return "pbis/equity";
    }

    // ---- School Expectations Settings (/pbis/settings & POST /pbis/settings/expectations) ------------------

    @GetMapping("/pbis/settings")
    @AuditsStudentAccess(action = "pbis.settings.view")
    public String settings(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> manageableIds = requireManageableSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(manageableIds, schoolId);
        SchoolAccess access = requireManageAccess(ds, actor, resolvedSchoolId);

        List<ExpectationRow> expectations;
        try {
            expectations = pbisService.listExpectations(ds, actor, resolvedSchoolId, false);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, manageableIds);
        populateShellAttributes(model, tenant, visibleSchools, resolvedSchoolId, access, request);
        model.addAttribute("expectations", expectations);
        model.addAttribute("notice", clean(notice));
        model.addAttribute("error", clean(error));
        return "pbis/settings";
    }

    @PostMapping("/pbis/settings/expectations")
    @AuditsStudentAccess(action = "pbis.settings.manage")
    public String saveExpectation(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "expectationId", required = false) Long expectationId,
            @RequestParam(name = "toggleActive", required = false) Boolean toggleActive,
            @RequestParam(name = "code", required = false) String code,
            @RequestParam(name = "label", required = false) String label,
            @RequestParam(name = "description", required = false) String description,
            @RequestParam(name = "defaultPoints", defaultValue = "1") int defaultPoints,
            @RequestParam(name = "badgeColor", defaultValue = "blue") String badgeColor,
            @RequestParam(name = "sortOrder", defaultValue = "10") int sortOrder,
            @RequestParam(name = "active", defaultValue = "true") boolean active,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        List<Long> manageableIds = requireManageableSchools(ds, actor);
        long resolvedSchoolId = resolveSchoolId(manageableIds, schoolId);
        requireManageAccess(ds, actor, resolvedSchoolId);

        redirect.addAttribute("schoolId", resolvedSchoolId);
        try {
            if (expectationId != null && expectationId > 0 && toggleActive != null) {
                ExpectationRow updated = pbisService.setExpectationActive(ds, actor, expectationId, toggleActive);
                redirect.addAttribute(
                        "notice",
                        updated.active() ? "Expectation activated." : "Expectation deactivated.");
            } else {
                String safeColor = sanitizeUiBadgeColor(badgeColor);
                SaveExpectationRequest req = new SaveExpectationRequest(
                        resolvedSchoolId,
                        code,
                        label,
                        description,
                        defaultPoints,
                        safeColor,
                        sortOrder,
                        active);
                if (expectationId != null && expectationId > 0) {
                    pbisService.updateExpectation(ds, actor, expectationId, req);
                    redirect.addAttribute("notice", "Updated PBIS expectation.");
                } else {
                    pbisService.createExpectation(ds, actor, req);
                    redirect.addAttribute("notice", "Saved PBIS expectation.");
                }
            }
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/pbis/settings";
    }

    // ---- Shared Helpers for PBIS Controllers & Templates ---------------------------------------------------

    private List<Long> requireAccessibleSchools(DataSource ds, long actor) {
        List<Long> ids = accessService.accessibleSchoolIds(ds, actor);
        if (ids.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to access PBIS.");
        }
        return ids;
    }

    private List<Long> requireManageableSchools(DataSource ds, long actor) {
        List<Long> ids = accessService.manageableSchoolIds(ds, actor);
        if (ids.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to manage PBIS settings or equity.");
        }
        return ids;
    }

    static long resolveSchoolId(List<Long> accessibleIds, Long requested) {
        if (requested != null) {
            if (requested <= 0 || !accessibleIds.contains(requested)) {
                throw new ResponseStatusException(
                        HttpStatus.FORBIDDEN, "Not authorized to access PBIS for this school.");
            }
            return requested;
        }
        return accessibleIds.getFirst();
    }

    private SchoolAccess requireAwardAccess(DataSource ds, long actor, long schoolId) {
        SchoolAccess access = accessService.accessForSchool(ds, actor, schoolId);
        if (!access.canAward()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to award PBIS points for this school.");
        }
        return access;
    }

    private SchoolAccess requireManageAccess(DataSource ds, long actor, long schoolId) {
        SchoolAccess access = accessService.accessForSchool(ds, actor, schoolId);
        if (!access.canManage()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Not authorized to manage PBIS for this school.");
        }
        return access;
    }

    private List<SchoolOption> visibleSchools(DataSource ds, List<Long> accessibleIds) {
        Set<Long> allowed = Set.copyOf(accessibleIds);
        return schoolDirectory.active(ds).stream()
                .filter(s -> allowed.contains(s.id()))
                .toList();
    }

    private void populateShellAttributes(
            Model model,
            TenantDescriptor tenant,
            List<SchoolOption> visibleSchools,
            long resolvedSchoolId,
            SchoolAccess access,
            HttpServletRequest request) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolNameFor(visibleSchools, resolvedSchoolId));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("schools", visibleSchools);
        model.addAttribute("selectedSchoolId", resolvedSchoolId);
        model.addAttribute("access", access);
    }

    static String schoolNameFor(List<SchoolOption> schools, long schoolId) {
        for (SchoolOption option : schools) {
            if (option.id() == schoolId) {
                return option.name();
            }
        }
        return "School";
    }

    static List<SectionChoice> loadSectionsForSchool(DataSource ds, long actorUserId, long schoolId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT sec.id,
                               COALESCE(c.course_code, N'SEC') AS course_code,
                               COALESCE(c.title, N'') AS course_title,
                               COALESCE(sec.section_number, N'') AS section_number,
                               COALESCE(sec.room, N'') AS room,
                               CASE WHEN EXISTS (
                                   SELECT 1 FROM dbo.section_teachers AS st
                                   WHERE st.section_id = sec.id
                                     AND st.user_id = ?
                                     AND st.active = 1
                               ) THEN 0 ELSE 1 END AS teacher_priority
                        FROM dbo.sections AS sec
                        JOIN dbo.courses AS c ON c.id = sec.course_id
                        WHERE sec.active = 1
                          AND sec.school_id = ?
                        ORDER BY teacher_priority ASC, c.course_code ASC, sec.section_number ASC, sec.id ASC
                        """)
                .params(actorUserId, schoolId)
                .query((rs, n) -> {
                    String code = rs.getString("course_code");
                    String num = rs.getString("section_number");
                    String title = rs.getString("course_title");
                    String room = rs.getString("room");
                    StringBuilder label = new StringBuilder(code);
                    if (num != null && !num.isBlank()) {
                        label.append(" §").append(num);
                    }
                    if (title != null && !title.isBlank()) {
                        label.append(" · ").append(title);
                    }
                    if (room != null && !room.isBlank()) {
                        label.append(" (Rm ").append(room).append(")");
                    }
                    return new SectionChoice(rs.getLong("id"), label.toString(), room == null ? "" : room);
                })
                .list();
    }

    static String loadSchoolYearName(DataSource ds, long schoolYearId) {
        return JdbcClient.create(ds)
                .sql("SELECT name FROM dbo.school_years WHERE id = ?")
                .param(schoolYearId)
                .query(String.class)
                .optional()
                .orElse("Current Year");
    }

    private static List<SchoolYearChoice> loadSchoolYears(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT id, name, is_current FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC, id DESC")
                .query((rs, n) -> new SchoolYearChoice(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getBoolean("is_current")))
                .list();
    }

    static long requireActor(HttpServletRequest request) {
        var auth = TemplateSecurity.currentUser();
        if (auth != null && auth.userId() > 0) {
            return auth.userId();
        }
        if (request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    static String requestPath(HttpServletRequest request) {
        String q = request.getQueryString();
        return q == null || q.isEmpty() ? request.getRequestURI() : request.getRequestURI() + "?" + q;
    }

    static String clean(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static Integer parseOptionalNonNegativeInt(String raw, String label) {
        String c = clean(raw);
        if (c == null) {
            return null;
        }
        try {
            int val = Integer.parseInt(c);
            if (val < 0) {
                throw new IllegalArgumentException(label + " cannot be negative.");
            }
            return val;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(label + " must be a whole number.");
        }
    }

    private static String sanitizeUiBadgeColor(String raw) {
        String c = clean(raw);
        if (c == null) {
            return "blue";
        }
        String lower = c.toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "blue", "indigo", "emerald", "amber", "rose", "slate", "violet" -> lower;
            default -> "blue";
        };
    }

    // ---- Template Formatting Helpers (Static, CSP-Safe) ----------------------------------------------------

    /** Maps a persisted badge color to a non-teal Orbit CSS modifier token. */
    public static String badgeCssModifier(String badgeColor) {
        if (badgeColor == null) {
            return "default";
        }
        return switch (badgeColor.trim().toLowerCase(Locale.ROOT)) {
            case "blue" -> "blue";
            case "indigo" -> "indigo";
            case "emerald" -> "emerald";
            case "amber" -> "amber";
            case "rose" -> "rose";
            case "violet" -> "violet";
            case "slate" -> "slate";
            default -> "default";
        };
    }

    public static String storeCategoryLabel(String category) {
        if (category == null) {
            return "Other";
        }
        return switch (category.trim().toLowerCase(Locale.ROOT)) {
            case "privilege" -> "Privilege";
            case "school_supply" -> "School Supply";
            case "snack" -> "Snack";
            case "event" -> "Event Pass";
            case "merchandise" -> "Merchandise";
            case "recognition" -> "Recognition";
            default -> "Other";
        };
    }

    public static String locationLabel(String locationCode) {
        if (locationCode == null || locationCode.isBlank()) {
            return "—";
        }
        return switch (locationCode.trim().toLowerCase(Locale.ROOT)) {
            case "classroom" -> "Classroom";
            case "hallway" -> "Hallway";
            case "cafeteria" -> "Cafeteria";
            case "bus" -> "Bus";
            case "playground" -> "Playground";
            case "gym" -> "Gym";
            case "library" -> "Library";
            case "assembly" -> "Assembly";
            default -> "Other";
        };
    }

    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return TIMESTAMP_FMT.format(instant.atZone(SchedulingClock.districtZone()));
    }

    /** Formats a {@code DECIMAL(7,4)} rate (e.g. {@code 0.6250}) as a percentage string ({@code 62.5%}). */
    public static String formatRatePct(BigDecimal rate) {
        if (rate == null) {
            return "0.0%";
        }
        return rate.multiply(BigDecimal.valueOf(100))
                .setScale(1, RoundingMode.HALF_UP)
                .toPlainString() + "%";
    }

    /** Formats an exact {@code DECIMAL(7,4)} risk/award ratio (e.g. {@code 1.2500x}) or {@code —} when undefined. */
    public static String formatRatio(BigDecimal ratio) {
        if (ratio == null) {
            return "—";
        }
        return ratio.setScale(4, RoundingMode.HALF_UP).toPlainString() + "x";
    }

    /** Rounds a percentage (0..100) to the nearest 5% bucket for CSP-safe meter classes. */
    public static int pctBucket(BigDecimal pct) {
        if (pct == null || pct.compareTo(BigDecimal.ZERO) <= 0) {
            return 0;
        }
        int rounded = pct.setScale(0, RoundingMode.HALF_UP).intValue();
        int clamped = Math.max(0, Math.min(100, rounded));
        return ((clamped + 2) / 5) * 5;
    }
}
