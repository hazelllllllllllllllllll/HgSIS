package org.hydrogen.web.cafeteria;

import static org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.formatUsd;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.cafeteria.CafeteriaAccessService;
import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess;
import org.hydrogen.domain.cafeteria.CafeteriaAccountAndShiftService;
import org.hydrogen.domain.cafeteria.CafeteriaAccountAndShiftService.CafeteriaWebhookResult;
import org.hydrogen.domain.cafeteria.CafeteriaClaimPdfService;
import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.*;
import org.hydrogen.domain.cafeteria.CafeteriaPosService;
import org.hydrogen.domain.cafeteria.CafeteriaPosService.AllergyConfirmationRequiredException;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Web controller for Cafeteria POS &amp; Child Nutrition Phase 2:
 * serving-line Kiosk POS ({@code .frame--focus}), offline IndexedDB batch sync,
 * Classroom Lunch Counts &amp; Kitchen Prep Dashboard, Meal Accounts &amp; Blind Shift Closeout,
 * Sync Conflict resolution, USDA Monthly Claims &amp; zero-egress PDF, and CSP-safe Parent Portal Prepayment.
 *
 * <p>Every handler carries {@link AuditsStudentAccess} or {@link NonStudentEndpoint}, emits
 * {@code Cache-Control: private, no-store} and {@code Vary: Cookie}, enforces strict zero-overt-identification
 * on POS and account responses, and fails closed ({@code 404} in {@code eligibility_only} mode,
 * {@code 403} when unauthorized or module disabled).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class CafeteriaPosController {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ZoneId DEFAULT_ZONE = PortalAccessService.DISTRICT_ZONE;

    private final TenantPoolManager pools;
    private final CafeteriaAccessService access;
    private final CafeteriaPosService posService;
    private final CafeteriaAccountAndShiftService accountShiftService;
    private final CafeteriaClaimPdfService claimPdfService;
    private final SchoolDirectory schools;

    public CafeteriaPosController(
            TenantPoolManager pools,
            CafeteriaAccessService access,
            CafeteriaPosService posService,
            CafeteriaAccountAndShiftService accountShiftService,
            CafeteriaClaimPdfService claimPdfService,
            SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.access = Objects.requireNonNull(access, "access");
        this.posService = Objects.requireNonNull(posService, "posService");
        this.accountShiftService = Objects.requireNonNull(accountShiftService, "accountShiftService");
        this.claimPdfService = Objects.requireNonNull(claimPdfService, "claimPdfService");
        this.schools = Objects.requireNonNull(schools, "schools");
    }

    // ---- 1. Serving-Line Kiosk POS (/cafeteria/pos, .frame--focus) -------------------------------------

    @GetMapping("/cafeteria/pos")
    @AuditsStudentAccess(action = "viewed_cafeteria_pos")
    public String posRegister(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "mealPeriod", defaultValue = "lunch") String mealPeriod,
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam(name = "homeroomId", required = false) Long homeroomId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = requirePosModule(ds, actor);
        if (!desk.canOperatePos()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to operate the serving-line POS.");
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        long activeSchoolId = resolveSchoolId(schoolId, visibleSchools, desk);
        String activeSchoolName = schoolNameFor(visibleSchools, activeSchoolId, tenant.displayName());

        OpenShiftView openShift = activeSchoolId > 0
                ? accountShiftService.findOpenShiftForCashier(ds, actor, activeSchoolId).orElse(null)
                : null;

        List<PosStudentCard> matches = List.of();
        PosStudentCard activeStudent = null;
        if (activeSchoolId > 0) {
            if (studentId != null && studentId > 0) {
                activeStudent = posService.loadStudentCard(ds, actor, activeSchoolId, studentId).orElse(null);
            } else if (query != null && !query.isBlank()) {
                matches = posService.lookupStudents(ds, actor, activeSchoolId, query, 10);
                if (!matches.isEmpty()) {
                    activeStudent = matches.getFirst();
                }
            }
        }

        List<PosMenuItem> menuItems = activeSchoolId > 0
                ? posService.listMenuItemsForStudent(
                        ds, actor, activeSchoolId, activeStudent == null ? null : activeStudent.studentId(), mealPeriod)
                : List.of();
        List<HomeroomOption> homerooms = activeSchoolId > 0
                ? posService.listHomerooms(ds, actor, activeSchoolId)
                : List.of();
        List<PosStudentCard> homeroomRoster = (activeSchoolId > 0 && homeroomId != null && homeroomId > 0)
                ? posService.loadHomeroomRoster(ds, actor, activeSchoolId, homeroomId)
                : List.of();

        populateCommonModel(model, tenant, activeSchoolName, desk, request);
        model.addAttribute("visibleSchools", visibleSchools);
        model.addAttribute("activeSchoolId", activeSchoolId);
        model.addAttribute("mealPeriod", mealPeriod);
        model.addAttribute("openShift", openShift);
        model.addAttribute("searchQuery", query == null ? "" : query);
        model.addAttribute("matches", matches);
        model.addAttribute("activeStudent", activeStudent);
        model.addAttribute("menuItems", menuItems);
        model.addAttribute("homerooms", homerooms);
        model.addAttribute("selectedHomeroomId", homeroomId);
        model.addAttribute("homeroomRoster", homeroomRoster);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "cafeteria/pos";
    }

    @GetMapping(value = "/cafeteria/pos/lookup", produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "looked_up_cafeteria_pos_student")
    public ResponseEntity<Map<String, Object>> posLookup(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "q", defaultValue = "") String query,
            @RequestParam(name = "mealPeriod", defaultValue = "lunch") String mealPeriod,
            @RequestParam(name = "homeroomId", required = false) Long homeroomId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        DeskAccess desk = requirePosModule(ds, actor);
        if (!desk.canOperatePos()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to operate the serving-line POS.");
        }
        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        long activeSchoolId = resolveSchoolId(schoolId, visibleSchools, desk);

        List<PosStudentCard> students;
        try {
            if (homeroomId != null && homeroomId > 0) {
                students = posService.loadHomeroomRoster(ds, actor, activeSchoolId, homeroomId);
            } else {
                students = posService.lookupStudents(ds, actor, activeSchoolId, query, 15);
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        Long firstStudentId = students.isEmpty() ? null : students.getFirst().studentId();
        List<PosMenuItem> menuItems = posService.listMenuItemsForStudent(
                ds, actor, activeSchoolId, firstStudentId, mealPeriod);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("schoolId", activeSchoolId);
        body.put("mealPeriod", mealPeriod);
        body.put("students", students);
        body.put("menuItems", menuItems);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .body(body);
    }

    @GetMapping(value = "/cafeteria/pos/session-ping", produces = MediaType.APPLICATION_JSON_VALUE)
    @NonStudentEndpoint(reason = "Offline POS session liveness check and CSRF token refresh; zero student records.")
    public ResponseEntity<Map<String, Object>> posSessionPing(
            HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        requireActor(request);
        TemplateSecurity.Csrf csrf = TemplateSecurity.csrf();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("csrfToken", csrf == null ? "" : csrf.token());
        body.put("serverTime", Instant.now().toString());
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .body(body);
    }

    @PostMapping(value = "/cafeteria/pos/sale", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "posted_cafeteria_pos_sale")
    public ResponseEntity<Map<String, Object>> postSaleJson(
            @RequestBody String rawBody,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        DeskAccess desk = requirePosModule(ds, actor);
        if (!desk.canOperatePos()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to post POS sales.");
        }
        try {
            SalePayloadDto dto = JSON.readValue(rawBody, SalePayloadDto.class);
            PosSaleRequest saleReq = toSaleRequest(dto);
            PosSaleReceipt receipt = posService.postSale(ds, actor, saleReq);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", true);
            body.put("receipt", receipt);
            return ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .body(body);
        } catch (AllergyConfirmationRequiredException e) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", false);
            body.put("allergyConfirmationRequired", true);
            body.put("error", e.getMessage());
            body.put("flags", e.flags());
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .body(body);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", false);
            body.put("error", e.getMessage());
            return ResponseEntity.badRequest()
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .body(body);
        }
    }

    @PostMapping("/cafeteria/pos/sale")
    @AuditsStudentAccess(action = "posted_cafeteria_pos_sale")
    public String postSaleForm(
            @RequestParam(name = "clientTxnUuid", required = false) String clientTxnUuid,
            @RequestParam("schoolId") long schoolId,
            @RequestParam("shiftId") long shiftId,
            @RequestParam("studentId") long studentId,
            @RequestParam(name = "mealPeriod", defaultValue = "lunch") String mealPeriod,
            @RequestParam(name = "tenderType", defaultValue = "account") String tenderType,
            @RequestParam(name = "cashTenderedDollars", defaultValue = "0.00") String cashTenderedDollars,
            @RequestParam(name = "allergyConfirmed", defaultValue = "false") boolean allergyConfirmed,
            @RequestParam("menuItemId") List<Long> menuItemIds,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        DeskAccess desk = requirePosModule(ds, actor);
        if (!desk.canOperatePos()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to post POS sales.");
        }

        List<PosSaleLineInput> lines = new ArrayList<>();
        if (menuItemIds != null) {
            for (Long id : menuItemIds) {
                if (id != null && id > 0) {
                    lines.add(new PosSaleLineInput(id, 1));
                }
            }
        }
        try {
            int cashCents = parseDollarsToCents(cashTenderedDollars);
            PosSaleReceipt receipt = posService.postSale(ds, actor, new PosSaleRequest(
                    clientTxnUuid, schoolId, shiftId, studentId, mealPeriod, tenderType,
                    cashCents, allergyConfirmed, false, null, lines));
            redirect.addAttribute("schoolId", schoolId);
            redirect.addAttribute("mealPeriod", mealPeriod);
            redirect.addAttribute("notice", "Sale recorded: " + formatUsd(receipt.totalCents())
                    + " · New balance " + formatUsd(receipt.balanceAfterCents()));
        } catch (AllergyConfirmationRequiredException e) {
            redirect.addAttribute("schoolId", schoolId);
            redirect.addAttribute("mealPeriod", mealPeriod);
            redirect.addAttribute("studentId", studentId);
            redirect.addAttribute("error", e.getMessage());
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("schoolId", schoolId);
            redirect.addAttribute("mealPeriod", mealPeriod);
            redirect.addAttribute("studentId", studentId);
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/cafeteria/pos";
    }

    @PostMapping(value = "/cafeteria/pos/sync", produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "synced_cafeteria_pos_offline_batch")
    public ResponseEntity<PosBatchSyncResult> syncOfflineBatch(
            @RequestBody String rawBody,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        DeskAccess desk = requirePosModule(ds, actor);
        if (!desk.canOperatePos()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to sync offline POS sales.");
        }
        try {
            String trimmed = rawBody == null ? "" : rawBody.trim();
            List<SalePayloadDto> dtos;
            if (trimmed.startsWith("[")) {
                dtos = JSON.readValue(trimmed, new TypeReference<List<SalePayloadDto>>() {});
            } else {
                SyncBatchDto wrapper = JSON.readValue(trimmed, SyncBatchDto.class);
                dtos = wrapper == null || wrapper.sales() == null ? List.of() : wrapper.sales();
            }
            List<PosSaleRequest> batch = new ArrayList<>(dtos.size());
            for (SalePayloadDto dto : dtos) {
                batch.add(toSaleRequest(dto));
            }
            PosBatchSyncResult result = posService.syncOfflineBatch(ds, actor, batch);
            return ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .body(result);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
    }

    // ---- 2. Classroom Lunch Counts & Kitchen Prep Dashboard --------------------------------------------

    @GetMapping("/cafeteria/classroom-counts")
    @AuditsStudentAccess(action = "viewed_cafeteria_classroom_counts")
    public String classroomCounts(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "sectionId", required = false) Long sectionId,
            @RequestParam(name = "date", required = false) String dateRaw,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        if (!access.isModuleEnabled(ds)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cafeteria module is disabled.");
        }
        if (!access.isPosEnabled(ds)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Classroom lunch counts are disabled in eligibility-only mode.");
        }
        DeskAccess desk = access.deskAccessFor(ds, actor);
        LocalDate serviceDate = parseDateOrToday(dateRaw);
        List<SchoolOption> allSchools = schools.active(ds);
        List<SchoolOption> visible = desk.canViewDesk() || desk.canManageMenus() || desk.canOperatePos()
                ? visibleSchools(ds, desk)
                : allSchools;
        long activeSchoolId = resolveSchoolId(schoolId, visible, desk);
        if (activeSchoolId <= 0 && !allSchools.isEmpty()) {
            activeSchoolId = allSchools.getFirst().id();
        }

        KitchenPrepSummary prep;
        List<ClassroomStudentOption> roster = List.of();
        Long activeSectionId = sectionId;
        try {
            prep = accountShiftService.loadKitchenPrepSummary(ds, actor, activeSchoolId, serviceDate);
            if (activeSectionId == null && !prep.rooms().isEmpty()) {
                activeSectionId = prep.rooms().getFirst().sectionId();
            }
            if (activeSectionId != null && activeSectionId > 0) {
                roster = accountShiftService.loadClassroomRoster(ds, actor, activeSchoolId, activeSectionId, serviceDate);
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }

        populateCommonModel(model, tenant, prep.schoolName(), desk, request);
        model.addAttribute("visibleSchools", visible);
        model.addAttribute("activeSchoolId", activeSchoolId);
        model.addAttribute("serviceDate", serviceDate);
        model.addAttribute("prep", prep);
        model.addAttribute("activeSectionId", activeSectionId);
        model.addAttribute("roster", roster);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "cafeteria/classroom_counts";
    }

    @PostMapping("/cafeteria/classroom-counts")
    @AuditsStudentAccess(action = "submitted_cafeteria_classroom_counts")
    public String submitClassroomCounts(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("sectionId") long sectionId,
            @RequestParam(name = "date", required = false) String dateRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        if (!access.isModuleEnabled(ds)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cafeteria module is disabled.");
        }
        if (!access.isPosEnabled(ds)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Classroom lunch counts are disabled.");
        }
        LocalDate serviceDate = parseDateOrToday(dateRaw);
        List<ClassroomCountEntry> entries = new ArrayList<>();
        Map<String, String[]> paramMap = request.getParameterMap();
        for (var entry : paramMap.entrySet()) {
            String key = entry.getKey();
            if (!key.startsWith("choice_")) {
                continue;
            }
            String val = entry.getValue().length > 0 ? entry.getValue()[0] : "";
            if (val == null || val.isBlank()) {
                continue;
            }
            long studentId = Long.parseLong(key.substring("choice_".length()));
            if ("home".equalsIgnoreCase(val) || "brought_from_home".equalsIgnoreCase(val)) {
                entries.add(new ClassroomCountEntry(studentId, "brought_from_home", null));
            } else if (val.startsWith("cycle:")) {
                long cycleId = Long.parseLong(val.substring("cycle:".length()));
                entries.add(new ClassroomCountEntry(studentId, "menu_option", cycleId));
            } else {
                long cycleId = Long.parseLong(val);
                entries.add(new ClassroomCountEntry(studentId, "menu_option", cycleId));
            }
        }
        try {
            int saved = accountShiftService.submitClassroomLunchCounts(
                    ds, actor, schoolId, sectionId, serviceDate, entries);
            redirect.addAttribute("schoolId", schoolId);
            redirect.addAttribute("sectionId", sectionId);
            redirect.addAttribute("date", serviceDate.toString());
            redirect.addAttribute("notice", "Saved " + saved + " classroom lunch choice(s).");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("schoolId", schoolId);
            redirect.addAttribute("sectionId", sectionId);
            redirect.addAttribute("date", serviceDate.toString());
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/cafeteria/classroom-counts";
    }

    // ---- 3. Meal Accounts, Deposits & Sync Conflicts ---------------------------------------------------

    @GetMapping("/cafeteria/accounts")
    @AuditsStudentAccess(action = "viewed_cafeteria_accounts")
    public String accounts(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "q", defaultValue = "") String query,
            @RequestParam(name = "balance", defaultValue = "") String balanceFilter,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = requirePosModule(ds, actor);
        if (!desk.canViewAccounts() && !desk.canOperatePos() && !desk.canVoidAdjust()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to view meal accounts.");
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        List<MealAccountRow> accountRows;
        List<SyncConflictRow> conflicts;
        try {
            accountRows = accountShiftService.listAccounts(ds, actor, schoolId, query, balanceFilter);
            conflicts = posService.listSyncConflicts(ds, actor, schoolId, true);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        long negCount = accountRows.stream().filter(MealAccountRow::negativeBalance).count();
        long lowCount = accountRows.stream().filter(MealAccountRow::lowBalance).count();
        long totalBalanceCents = accountRows.stream().mapToLong(MealAccountRow::balanceCents).sum();

        String schoolHeader = (schoolId != null && schoolId > 0)
                ? schoolNameFor(visibleSchools, schoolId, tenant.displayName())
                : (desk.districtWide() || visibleSchools.size() != 1 ? "All schools" : visibleSchools.getFirst().name());

        populateCommonModel(model, tenant, schoolHeader, desk, request);
        model.addAttribute("visibleSchools", visibleSchools);
        model.addAttribute("selectedSchoolId", schoolId);
        model.addAttribute("searchQuery", query);
        model.addAttribute("balanceFilter", balanceFilter);
        model.addAttribute("accounts", accountRows);
        model.addAttribute("conflicts", conflicts);
        model.addAttribute("negativeCount", negCount);
        model.addAttribute("lowCount", lowCount);
        model.addAttribute("totalBalanceFormatted", formatUsd(totalBalanceCents));
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "cafeteria/accounts";
    }

    @PostMapping("/cafeteria/accounts/{studentId}/deposit")
    @AuditsStudentAccess(action = "deposited_cafeteria_account")
    public String depositToAccount(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "method", defaultValue = "cash") String method,
            @RequestParam("amountDollars") String amountDollars,
            @RequestParam(name = "shiftId", required = false) Long shiftId,
            @RequestParam(name = "externalRef", required = false) String externalRef,
            @RequestParam(name = "memo", required = false) String memo,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        requirePosModule(ds, actor);
        try {
            int cents = parseDollarsToCents(amountDollars);
            LedgerEntryRow row = accountShiftService.recordDeposit(
                    ds, actor, studentId, method, cents, shiftId, externalRef, memo);
            redirect.addAttribute("notice", "Deposit recorded: " + formatUsd(row.amountCents())
                    + " · New balance " + formatUsd(row.balanceAfterCents()));
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/cafeteria/accounts";
    }

    @PostMapping("/cafeteria/conflicts/{conflictId}/resolve")
    @AuditsStudentAccess(action = "resolved_cafeteria_sync_conflict")
    public String resolveConflict(
            @PathVariable("conflictId") long conflictId,
            @RequestParam("action") String resolutionAction,
            @RequestParam(name = "resolutionNote", required = false) String resolutionNote,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        requirePosModule(ds, actor);
        try {
            SyncConflictRow resolved = posService.resolveSyncConflict(
                    ds, actor, conflictId, resolutionAction, resolutionNote);
            redirect.addAttribute("notice", "Offline sync conflict #" + resolved.conflictId()
                    + " resolved (" + resolved.status() + ").");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/cafeteria/accounts";
    }

    // ---- 4. Cashier Shifts & Blind Closeout ------------------------------------------------------------

    @GetMapping("/cafeteria/shifts")
    @NonStudentEndpoint(reason = "Cashier shift blind closeout desk; displays aggregate drawer totals only, zero student PII.")
    public String shifts(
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
        DeskAccess desk = requirePosModule(ds, actor);
        if (!desk.canOperatePos() && !desk.canViewAccounts() && !desk.canVoidAdjust()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to view cashier shifts.");
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        List<OpenShiftView> shiftRows;
        try {
            shiftRows = accountShiftService.listShifts(ds, actor, schoolId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }
        long openCount = shiftRows.stream().filter(s -> "open".equals(s.status())).count();
        long varianceCount = shiftRows.stream().filter(OpenShiftView::varianceFlagged).count();
        long activeSchoolId = resolveSchoolId(schoolId, visibleSchools, desk);
        String schoolHeader = (schoolId != null && schoolId > 0)
                ? schoolNameFor(visibleSchools, schoolId, tenant.displayName())
                : (desk.districtWide() || visibleSchools.size() != 1 ? "All schools" : visibleSchools.getFirst().name());

        populateCommonModel(model, tenant, schoolHeader, desk, request);
        model.addAttribute("visibleSchools", visibleSchools);
        model.addAttribute("activeSchoolId", activeSchoolId);
        model.addAttribute("shifts", shiftRows);
        model.addAttribute("openCount", openCount);
        model.addAttribute("varianceCount", varianceCount);
        model.addAttribute("actorUserId", actor);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "cafeteria/shifts";
    }

    @PostMapping("/cafeteria/shifts/open")
    @NonStudentEndpoint(reason = "Opens a serving-line POS cashier shift; zero student records.")
    public String openShift(
            @RequestParam("schoolId") long schoolId,
            @RequestParam(name = "terminalLabel", defaultValue = "Line 1") String terminalLabel,
            @RequestParam(name = "mealPeriod", defaultValue = "lunch") String mealPeriod,
            @RequestParam(name = "openingFloatDollars", defaultValue = "50.00") String openingFloatDollars,
            @RequestParam(name = "returnTo", defaultValue = "shifts") String returnTo,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        requirePosModule(ds, actor);
        try {
            int floatCents = parseDollarsToCents(openingFloatDollars);
            OpenShiftView shift = accountShiftService.openShift(
                    ds, actor, schoolId, terminalLabel, mealPeriod, floatCents);
            redirect.addAttribute("schoolId", schoolId);
            redirect.addAttribute("notice", "Opened shift #" + shift.shiftId() + " (" + shift.terminalLabel() + ").");
            if ("pos".equalsIgnoreCase(returnTo)) {
                return "redirect:/cafeteria/pos";
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/cafeteria/shifts";
    }

    @PostMapping("/cafeteria/shifts/{shiftId}/close")
    @NonStudentEndpoint(reason = "Submits blind physical cash and check counts to close a shift; zero student records.")
    public String closeShift(
            @PathVariable("shiftId") long shiftId,
            @RequestParam("countedCashDollars") String countedCashDollars,
            @RequestParam(name = "countedCheckDollars", defaultValue = "0.00") String countedCheckDollars,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        requirePosModule(ds, actor);
        try {
            int cashCents = parseDollarsToCents(countedCashDollars);
            int checkCents = parseDollarsToCents(countedCheckDollars);
            BlindCloseoutResult res = accountShiftService.closeShiftBlind(
                    ds, actor, shiftId, cashCents, checkCents, notes);
            String msg = "Shift #" + res.shiftId() + " closed blindly · Expected cash "
                    + formatUsd(res.expectedCashCents()) + " · Variance " + formatUsd(res.varianceCents());
            redirect.addAttribute("notice", msg);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/cafeteria/shifts";
    }

    @PostMapping("/cafeteria/shifts/{shiftId}/verify")
    @NonStudentEndpoint(reason = "Dual-control supervisor verification of a submitted shift; zero student records.")
    public String verifyShift(
            @PathVariable("shiftId") long shiftId,
            @RequestParam(name = "notes", required = false) String notes,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        requirePosModule(ds, actor);
        try {
            accountShiftService.verifyShift(ds, actor, shiftId, notes);
            redirect.addAttribute("notice", "Shift #" + shiftId + " verified under dual control.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException | IllegalStateException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/cafeteria/shifts";
    }

    // ---- 5. USDA Monthly Claims, V007 Edit Checks & Zero-Egress PDF ------------------------------------

    @GetMapping("/cafeteria/claims")
    @NonStudentEndpoint(reason = "Aggregate building USDA monthly meal claims and V007 attendance edit checks; zero student PII.")
    public String claims(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "year", required = false) Integer claimYear,
            @RequestParam(name = "month", required = false) Integer claimMonth,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = requirePosModule(ds, actor);
        if (!desk.canClaimsAndGl()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to view monthly USDA claims.");
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        long activeSchoolId = resolveSchoolId(schoolId, visibleSchools, desk);
        YearMonth ym = YearMonth.now(DEFAULT_ZONE);
        int yr = claimYear != null ? claimYear : ym.getYear();
        int mo = (claimMonth != null && claimMonth >= 1 && claimMonth <= 12) ? claimMonth : ym.getMonthValue();

        MonthlyClaimReport report;
        try {
            report = claimPdfService.buildMonthlyClaim(ds, actor, activeSchoolId, yr, mo);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        populateCommonModel(model, tenant, report.schoolName(), desk, request);
        model.addAttribute("visibleSchools", visibleSchools);
        model.addAttribute("activeSchoolId", activeSchoolId);
        model.addAttribute("claimYear", yr);
        model.addAttribute("claimMonth", mo);
        model.addAttribute("report", report);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "cafeteria/claims";
    }

    @PostMapping("/cafeteria/claims/certify")
    @NonStudentEndpoint(reason = "Certifies aggregate building monthly USDA meal claim; zero student PII.")
    public String certifyClaim(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("year") int claimYear,
            @RequestParam("month") int claimMonth,
            @RequestParam(name = "editCheckExplanation", required = false) String editCheckExplanation,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = currentDataSource();
        long actor = requireActor(request);
        DeskAccess desk = requirePosModule(ds, actor);
        if (!desk.canClaimsAndGl()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to certify monthly USDA claims.");
        }
        try {
            MonthlyClaimReport certified = claimPdfService.certifyMonthlyClaim(
                    ds, actor, schoolId, claimYear, claimMonth, editCheckExplanation);
            redirect.addAttribute("schoolId", schoolId);
            redirect.addAttribute("year", claimYear);
            redirect.addAttribute("month", claimMonth);
            redirect.addAttribute("notice", "Monthly USDA claim certified · Retain until " + certified.retainUntilDate());
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("schoolId", schoolId);
            redirect.addAttribute("year", claimYear);
            redirect.addAttribute("month", claimMonth);
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/cafeteria/claims";
    }

    @GetMapping("/cafeteria/claims.pdf")
    @NonStudentEndpoint(reason = "Zero-egress aggregate USDA Monthly Claim summary PDF; zero student PII.")
    public ResponseEntity<byte[]> claimsPdf(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "year", required = false) Integer claimYear,
            @RequestParam(name = "month", required = false) Integer claimMonth,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = requirePosModule(ds, actor);
        if (!desk.canClaimsAndGl()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to export monthly USDA claims.");
        }

        List<SchoolOption> visibleSchools = visibleSchools(ds, desk);
        long activeSchoolId = resolveSchoolId(schoolId, visibleSchools, desk);
        YearMonth ym = YearMonth.now(DEFAULT_ZONE);
        int yr = claimYear != null ? claimYear : ym.getYear();
        int mo = (claimMonth != null && claimMonth >= 1 && claimMonth <= 12) ? claimMonth : ym.getMonthValue();

        byte[] pdf;
        try {
            pdf = claimPdfService.renderMonthlyClaimPdf(
                    ds, actor, tenant.displayName(), activeSchoolId, yr, mo);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        }

        String filename = String.format("usda-monthly-claim-school-%d-%04d-%02d.pdf", activeSchoolId, yr, mo);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.inline().filename(filename, StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.APPLICATION_PDF)
                .body(pdf);
    }

    // ---- 6. Parent Portal Online Prepayment (CSP-Safe 303 See Other) -----------------------------------

    @PostMapping("/cafeteria/portal/prepay")
    @AuditsStudentAccess(action = "initiated_cafeteria_portal_prepay")
    public ResponseEntity<?> portalPrepay(
            @RequestParam("studentId") long studentId,
            @RequestParam("amountDollars") String amountDollars,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        if (!access.isModuleEnabled(ds)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cafeteria module is disabled.");
        }
        if (!access.isPosEnabled(ds)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Online meal prepayment is disabled.");
        }

        PortalPrepayOutcome outcome;
        try {
            int cents = parseDollarsToCents(amountDollars);
            outcome = accountShiftService.initiatePortalPrepay(
                    ds, tenant.slug(), actor, studentId, cents, originOf(request));
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }

        String accept = request.getHeader(HttpHeaders.ACCEPT);
        if (accept != null && accept.contains(MediaType.APPLICATION_JSON_VALUE)) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("checkoutUrl", outcome.redirectUrl());
            body.put("intentUuid", outcome.intentUuid());
            body.put("receiptReference", outcome.receiptReference());
            body.put("simulatedReceipt", outcome.simulatedReceipt());
            body.put("totalChargedDollars", outcome.totalChargedDollars());
            return ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .body(body);
        }

        return ResponseEntity.status(HttpStatus.SEE_OTHER)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .location(URI.create(outcome.redirectUrl()))
                .build();
    }

    // ---- 7. Stateless Signed Inbound Payment Webhook (/api/webhooks/cafeteria/{providerKey}) -----------

    @PostMapping(value = "/api/webhooks/cafeteria/{providerKey}", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    @NonStudentEndpoint(reason = "Stateless HMAC-verified cafeteria online payment gateway webhook settlement callback")
    public ResponseEntity<Map<String, Object>> receiveCafeteriaWebhook(
            @PathVariable("providerKey") String providerKey,
            @RequestHeader Map<String, String> headers,
            @RequestBody(required = false) byte[] rawBody,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        try {
            CafeteriaWebhookResult res = accountShiftService.handleCafeteriaWebhook(
                    ds, tenant.slug(), providerKey, headers, rawBody);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("accepted", res.accepted());
            body.put("duplicateIgnored", res.duplicateIgnored());
            body.put("providerKey", res.providerKey());
            body.put("providerEventId", res.providerEventId());
            body.put("eventType", res.eventType());
            body.put("intentUuid", res.intentUuid());
            body.put("intentId", res.intentId());
            body.put("creditedCents", res.creditedCents());
            body.put("message", res.message());
            return ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body);
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("accepted", false, "error", "unauthorized", "message", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("accepted", false, "error", "bad_request", "message", e.getMessage()));
        }
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private record SaleItemDto(long menuItemId, Integer quantity) {}

    private record SalePayloadDto(
            String clientTxnUuid,
            long schoolId,
            long shiftId,
            long studentId,
            String mealPeriod,
            String tenderType,
            Integer cashTenderedCents,
            Boolean allergyConfirmed,
            Boolean offlineCaptured,
            String offlineCapturedAt,
            List<SaleItemDto> items) {}

    private record SyncBatchDto(List<SalePayloadDto> sales) {}

    private static PosSaleRequest toSaleRequest(SalePayloadDto dto) {
        if (dto == null) {
            throw new IllegalArgumentException("Expected a JSON sale payload.");
        }
        Instant offlineAt = (dto.offlineCapturedAt() != null && !dto.offlineCapturedAt().isBlank())
                ? Instant.parse(dto.offlineCapturedAt().trim())
                : null;
        List<PosSaleLineInput> items = new ArrayList<>();
        if (dto.items() != null) {
            for (SaleItemDto item : dto.items()) {
                if (item != null) {
                    items.add(new PosSaleLineInput(
                            item.menuItemId(),
                            item.quantity() == null ? 1 : item.quantity()));
                }
            }
        }
        return new PosSaleRequest(
                dto.clientTxnUuid(),
                dto.schoolId(),
                dto.shiftId(),
                dto.studentId(),
                dto.mealPeriod() == null ? "lunch" : dto.mealPeriod(),
                dto.tenderType() == null ? "account" : dto.tenderType(),
                dto.cashTenderedCents() == null ? 0 : dto.cashTenderedCents(),
                Boolean.TRUE.equals(dto.allergyConfirmed()),
                Boolean.TRUE.equals(dto.offlineCaptured()),
                offlineAt,
                items);
    }

    private DeskAccess requirePosModule(DataSource ds, long actor) {
        DeskAccess desk = access.deskAccessFor(ds, actor);
        if (!desk.moduleEnabled()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cafeteria module is disabled.");
        }
        if (!desk.posEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Serving-line POS is disabled in eligibility-only mode.");
        }
        return desk;
    }

    private List<SchoolOption> visibleSchools(DataSource ds, DeskAccess desk) {
        return schools.active(ds).stream()
                .filter(s -> desk.allowsSchool(s.id()))
                .toList();
    }

    private static long resolveSchoolId(Long requested, List<SchoolOption> visible, DeskAccess desk) {
        if (requested != null && requested > 0) {
            if (!desk.allowsSchool(requested) && !visible.stream().anyMatch(s -> s.id() == requested)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "School is outside your reach.");
            }
            return requested;
        }
        return visible.isEmpty() ? 0L : visible.getFirst().id();
    }

    private static String schoolNameFor(List<SchoolOption> visible, long schoolId, String fallback) {
        return visible.stream()
                .filter(s -> s.id() == schoolId)
                .map(SchoolOption::name)
                .findFirst()
                .orElse(fallback);
    }

    private void populateCommonModel(
            Model model, TenantDescriptor tenant, String schoolName, DeskAccess desk, HttpServletRequest request) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolName);
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", request.getRequestURI() == null ? "/cafeteria/pos" : request.getRequestURI());
        model.addAttribute("deskAccess", desk);
    }

    private DataSource currentDataSource() {
        return pools.primaryFor(TenantContext.requireCurrent());
    }

    private static long requireActor(HttpServletRequest request) {
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Long id && id > 0) {
            return id;
        }
        var current = TemplateSecurity.currentUser();
        if (current != null && current.userId() > 0) {
            return current.userId();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign-in required.");
    }

    private static String originOf(HttpServletRequest request) {
        String proto = Optional.ofNullable(request.getHeader("X-Forwarded-Proto"))
                .filter(s -> !s.isBlank())
                .orElse(request.getScheme());
        String host = Optional.ofNullable(request.getHeader("X-Forwarded-Host"))
                .filter(s -> !s.isBlank())
                .orElse(request.getServerName()
                        + ((request.getServerPort() == 80 || request.getServerPort() == 443)
                                ? ""
                                : ":" + request.getServerPort()));
        return proto + "://" + host;
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static int parseDollarsToCents(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        try {
            BigDecimal bd = new BigDecimal(raw.trim().replace("$", "").replace(",", ""));
            if (bd.signum() < 0) {
                throw new IllegalArgumentException("Amount must not be negative.");
            }
            return bd.movePointRight(2).setScale(0, RoundingMode.HALF_UP).intValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw new IllegalArgumentException("Enter a valid dollar amount.");
        }
    }

    private static LocalDate parseDateOrToday(String raw) {
        if (raw == null || raw.isBlank()) {
            return LocalDate.now(DEFAULT_ZONE);
        }
        return LocalDate.parse(raw.trim());
    }
}
