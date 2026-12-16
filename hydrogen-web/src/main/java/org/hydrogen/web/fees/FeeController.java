package org.hydrogen.web.fees;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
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
import org.hydrogen.domain.fees.FeeAccessService;
import org.hydrogen.domain.fees.FeeAccessService.DeskAccess;
import org.hydrogen.domain.fees.FeeAccessService.StudentFeeAccess;
import org.hydrogen.domain.fees.FeeCashierService;
import org.hydrogen.domain.fees.FeeGlExportService;
import org.hydrogen.domain.fees.FeeLedgerService;
import org.hydrogen.domain.fees.FeeModels;
import org.hydrogen.domain.fees.FeeModels.*;
import org.hydrogen.domain.fees.FeePdfService;
import org.hydrogen.domain.fees.FeeWaiverCipherService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.students.StudentFrame;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Web controller for Fees, Fines, Athletics &amp; Student Accounts Phase 1 ({@code /fees/**} and
 * {@code /students/{id}/fees/**}).
 *
 * <p>Enforces FERPA student access logging ({@link AuditsStudentAccess} on every student-touching handler,
 * {@link NonStudentEndpoint} on catalog/drawer/GL/settings routes), {@code Cache-Control: private, no-store},
 * {@code Vary: Cookie}, zero student names in {@code <title>}, true blind cash-drawer closeout (zero
 * expected totals in HTML before submission), stigma-free 4-column athletic clearance rosters, and
 * Tier-3 confidentiality on waivers.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class FeeController {

    private final TenantPoolManager pools;
    private final FeeAccessService access;
    private final FeeLedgerService ledger;
    private final FeeCashierService cashier;
    private final FeeWaiverCipherService waiverCipher;
    private final FeeGlExportService glExport;
    private final FeePdfService pdfService;
    private final StudentService students;
    private final SchoolDirectory schools;

    public FeeController(
            TenantPoolManager pools,
            FeeAccessService access,
            FeeLedgerService ledger,
            FeeCashierService cashier,
            FeeWaiverCipherService waiverCipher,
            FeeGlExportService glExport,
            FeePdfService pdfService,
            StudentService students,
            SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.access = Objects.requireNonNull(access, "access");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.cashier = Objects.requireNonNull(cashier, "cashier");
        this.waiverCipher = Objects.requireNonNull(waiverCipher, "waiverCipher");
        this.glExport = Objects.requireNonNull(glExport, "glExport");
        this.pdfService = Objects.requireNonNull(pdfService, "pdfService");
        this.students = Objects.requireNonNull(students, "students");
        this.schools = Objects.requireNonNull(schools, "schools");
    }

    // ---- Role-Smart Landing (/fees) --------------------------------------------------------------------

    @GetMapping("/fees")
    @NonStudentEndpoint("Role-smart redirect to default Fees workspace tab")
    public String landing(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        DeskAccess desk = access.deskAccessFor(ds, actor);
        if (!desk.canAccessAnyFeesRoute()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized for Fees.");
        }
        return "redirect:/fees/" + desk.defaultPivot();
    }

    // ---- Front Desk Cashier (/fees/desk) ---------------------------------------------------------------

    @GetMapping("/fees/desk")
    @AuditsStudentAccess(action = "viewed_student_fees")
    public String desk(
            @RequestParam(name = "student", required = false) Long studentId,
            @RequestParam(name = "q", required = false) String query,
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
        DeskAccess desk = requireDesk(ds, actor, d -> d.canCollectDesk() || d.canViewAccounts());

        Optional<BlindOpenDrawer> activeDrawer = cashier.findActiveOpenDrawer(ds, actor, schoolId);
        List<StudentAccountSummary> searchResults = List.of();
        if (query != null && !query.isBlank() && desk.canViewAccounts()) {
            searchResults = ledger.listStudentAccounts(ds, actor, schoolId, query, false);
        }
        HouseholdCheckoutContext checkout = null;
        if (studentId != null && studentId > 0) {
            try {
                checkout = cashier.loadHouseholdCheckout(ds, actor, studentId);
            } catch (SecurityException e) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
            } catch (IllegalArgumentException e) {
                error = e.getMessage();
            }
        } else if (searchResults.size() == 1) {
            checkout = cashier.loadHouseholdCheckout(ds, actor, searchResults.getFirst().studentId());
        }

        List<ReceiptSummary> recentReceipts = cashier.listRecentReceipts(
                ds, actor, activeDrawer.map(BlindOpenDrawer::id).orElse(null), schoolId, 12);
        List<CatalogItem> activeCatalog = desk.canAssessCharges()
                ? ledger.listCatalogItems(ds, actor, schoolId, true) : List.of();
        DistrictSettings settings = ledger.loadSettings(ds);

        populateCommonModel(model, request, tenant, ds, desk, schoolId, "desk", notice, error);
        model.addAttribute("activeDrawer", activeDrawer.orElse(null));
        model.addAttribute("searchQuery", query == null ? "" : query);
        model.addAttribute("searchResults", searchResults);
        model.addAttribute("checkout", checkout);
        model.addAttribute("recentReceipts", recentReceipts);
        model.addAttribute("activeCatalog", activeCatalog);
        model.addAttribute("defaultOpeningFloat", settings.defaultOpeningFloat());
        return "fees/desk";
    }

    @PostMapping("/fees/desk/collect")
    @AuditsStudentAccess(action = "collected_fee_payment")
    public String collectPayment(
            @RequestParam("drawerId") long drawerId,
            @RequestParam("primaryStudentId") long primaryStudentId,
            @RequestParam(name = "ob", required = false) List<Long> selectedObligationIds,
            @RequestParam("paymentMethod") String paymentMethod,
            @RequestParam(name = "cashTendered", required = false) String cashTenderedRaw,
            @RequestParam(name = "checkNumber", required = false) String checkNumber,
            @RequestParam(name = "terminalAuthRef", required = false) String terminalAuthRef,
            @RequestParam(name = "splitMethod1", required = false) String splitMethod1,
            @RequestParam(name = "splitAmount1", required = false) String splitAmount1Raw,
            @RequestParam(name = "splitMethod2", required = false) String splitMethod2,
            @RequestParam(name = "splitAmount2", required = false) String splitAmount2Raw,
            @RequestParam("payerName") String payerName,
            @RequestParam(name = "receiptNote", required = false) String receiptNote,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            if (selectedObligationIds == null || selectedObligationIds.isEmpty()) {
                throw new IllegalArgumentException("Select at least one obligation to pay.");
            }
            List<ObligationPaymentLine> allocs = new ArrayList<>();
            BigDecimal total = FeeModels.ZERO;
            for (Long obId : selectedObligationIds) {
                String rawAmt = request.getParameter("amt-" + obId);
                BigDecimal amt = parseRequiredDecimal(rawAmt, "Amount to pay");
                allocs.add(new ObligationPaymentLine(obId, amt));
                total = FeeModels.money(total.add(amt));
            }
            List<TenderEntry> tenders = new ArrayList<>();
            if ("split".equalsIgnoreCase(paymentMethod)) {
                BigDecimal amt1 = parseRequiredDecimal(splitAmount1Raw, "First split amount");
                BigDecimal amt2 = parseRequiredDecimal(splitAmount2Raw, "Second split amount");
                tenders.add(buildSingleTender(splitMethod1, amt1, cashTenderedRaw, checkNumber, terminalAuthRef));
                tenders.add(buildSingleTender(splitMethod2, amt2, null, checkNumber, terminalAuthRef));
            } else {
                tenders.add(buildSingleTender(paymentMethod, total, cashTenderedRaw, checkNumber, terminalAuthRef));
            }
            ReceiptDetail receipt = cashier.collectPayment(ds, actor, new CollectPaymentRequest(
                    drawerId, payerName, null, receiptNote, allocs, tenders));
            redirect.addAttribute("notice", "Collected " + FeeModels.formatUsd(receipt.header().totalAmount())
                    + " · Receipt " + receipt.header().receiptNumber() + ".");
            return "redirect:/fees/receipts/" + receipt.header().id();
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("student", primaryStudentId);
            redirect.addAttribute("error", e.getMessage());
            return "redirect:/fees/desk";
        }
    }

    @PostMapping("/fees/desk/quick-assess")
    @AuditsStudentAccess(action = "assessed_student_fee")
    public String quickAssess(
            @RequestParam("studentId") long studentId,
            @RequestParam("feeCatalogId") long feeCatalogId,
            @RequestParam(name = "overrideAmount", required = false) String overrideAmountRaw,
            @RequestParam(name = "descriptionOverride", required = false) String descriptionOverride,
            @RequestParam(name = "assetTag", required = false) String assetTag,
            @RequestParam(name = "itemReference", required = false) String itemReference,
            @RequestParam(name = "dueOn", required = false) String dueOnRaw,
            @RequestParam(name = "returnTo", defaultValue = "desk") String returnTo,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            AssessChargeResult res = ledger.assessCharge(ds, actor, new AssessChargeRequest(
                    studentId, feeCatalogId, parseOptionalDecimal(overrideAmountRaw, "Amount"),
                    descriptionOverride, parseOptionalDate(dueOnRaw, "Due date"),
                    null, null, assetTag, itemReference, null, false));
            redirect.addAttribute("notice", "Assessed " + FeeModels.formatUsd(res.assessedAmount())
                    + " (open balance " + FeeModels.formatUsd(res.remainingBalance()) + ").");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        if ("student".equals(returnTo)) {
            return "redirect:/students/" + studentId + "/fees";
        }
        redirect.addAttribute("student", studentId);
        return "redirect:/fees/desk";
    }

    // ---- Receipts, Void, NSF Check Reversal & Receipt PDF ----------------------------------------------

    @GetMapping("/fees/receipts/{id}")
    @AuditsStudentAccess(action = "viewed_student_fees")
    public String receiptDetail(
            @PathVariable("id") long receiptId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = requireDesk(ds, actor, d -> d.canCollectDesk() || d.canViewAccounts());
        ReceiptDetail receipt;
        try {
            receipt = cashier.loadReceiptDetail(ds, actor, receiptId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        populateCommonModel(model, request, tenant, ds, desk, receipt.header().schoolId(), "desk", notice, error);
        model.addAttribute("receipt", receipt);
        model.addAttribute("nsfFeeAmount", ledger.loadSettings(ds).nsfFeeAmount());
        return "fees/receipt_detail";
    }

    @PostMapping("/fees/receipts/{id}/void")
    @AuditsStudentAccess(action = "posted_fee_adjustment")
    public String voidReceipt(
            @PathVariable("id") long receiptId,
            @RequestParam(name = "reason", required = false) String reason,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            NsfReversalResult res = cashier.reverseReceipt(ds, actor, receiptId, false, false, false, reason);
            redirect.addAttribute("notice", "Receipt voided and " + FeeModels.formatUsd(res.reversedTotal()) + " restored to open obligations.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/fees/receipts/" + receiptId;
    }

    @PostMapping("/fees/receipts/{id}/nsf")
    @AuditsStudentAccess(action = "posted_fee_adjustment")
    public String markCheckNsf(
            @PathVariable("id") long receiptId,
            @RequestParam(name = "assessNsfFee", defaultValue = "false") boolean assessNsfFee,
            @RequestParam(name = "blockFutureChecks", defaultValue = "false") boolean blockFutureChecks,
            @RequestParam(name = "note", required = false) String note,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            NsfReversalResult res = cashier.reverseReceipt(ds, actor, receiptId, true, assessNsfFee, blockFutureChecks, note);
            redirect.addAttribute("notice", "Check marked NSF · " + FeeModels.formatUsd(res.reversedTotal())
                    + " reversed across " + res.reversedTransactionCount() + " student account(s).");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/fees/receipts/" + receiptId;
    }

    @GetMapping("/fees/receipts/{id}/pdf")
    @AuditsStudentAccess(action = "downloaded_fee_receipt_pdf")
    public ResponseEntity<byte[]> receiptPdf(
            @PathVariable("id") long receiptId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        byte[] pdf;
        try {
            pdf = pdfService.renderReceiptPdf(ds, actor, tenant.displayName(), receiptId, true);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        return pdfResponse(pdf, "fee-receipt-" + receiptId + ".pdf");
    }

    // ---- Student Accounts & Student Fees Pivot Tab -----------------------------------------------------

    @GetMapping("/fees/accounts")
    @AuditsStudentAccess(action = "viewed_student_fees")
    public String accounts(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "openOnly", defaultValue = "false") boolean openOnly,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = requireDesk(ds, actor, DeskAccess::canViewAccounts);

        List<StudentAccountSummary> accounts = ledger.listStudentAccounts(ds, actor, schoolId, query, openOnly);
        BigDecimal totalOpen = accounts.stream()
                .map(StudentAccountSummary::currentBalance)
                .filter(b -> b.signum() > 0)
                .reduce(FeeModels.ZERO, BigDecimal::add);
        long withBalanceCount = accounts.stream().filter(a -> a.currentBalance().signum() > 0).count();

        populateCommonModel(model, request, tenant, ds, desk, schoolId, "accounts", notice, error);
        model.addAttribute("accounts", accounts);
        model.addAttribute("totalOpen", FeeModels.money(totalOpen));
        model.addAttribute("withBalanceCount", withBalanceCount);
        model.addAttribute("query", query == null ? "" : query);
        model.addAttribute("openOnly", openOnly);
        return "fees/accounts";
    }

    @GetMapping("/students/{id}/fees")
    @AuditsStudentAccess(action = "viewed_student_fees")
    public String studentFeesTab(
            @PathVariable("id") long studentId,
            @RequestParam(name = "q", defaultValue = "") String q,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        StudentFeeAccess stuAccess = access.studentAccessFor(ds, actor, studentId);
        if (!stuAccess.canOpenStudentFeesTab()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to view student fees.");
        }
        Student student = students.find(ds, studentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Student not found."));
        StudentAccountSummary summary = ledger.loadStudentAccountSummary(ds, actor, studentId);
        List<StudentObligation> obligations = ledger.listStudentObligations(ds, actor, studentId, false);
        List<LedgerTransaction> ledgerTxns = ledger.listStudentLedger(ds, actor, studentId);
        List<HouseholdMemberBalance> household = ledger.listHouseholdSiblings(ds, actor, studentId);
        List<CatalogItem> activeCatalog = stuAccess.canAssessCharges()
                ? ledger.listCatalogItems(ds, actor, student.schoolId(), true) : List.of();

        String qSuffix = StudentFrame.encodeQSuffix(q);
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", student.schoolName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("student", student);
        model.addAttribute("stuAccess", stuAccess);
        model.addAttribute("summary", summary);
        model.addAttribute("obligations", obligations);
        model.addAttribute("ledgerTxns", ledgerTxns);
        model.addAttribute("household", household);
        model.addAttribute("activeCatalog", activeCatalog);
        model.addAttribute("q", q == null ? "" : q.trim());
        model.addAttribute("qSuffix", qSuffix);
        model.addAttribute("neighbors", StudentFrame.resolveNeighbors(studentId, q));
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "fees/student_tab";
    }

    @PostMapping("/students/{id}/fees/obligations/{obId}/item-returned")
    @AuditsStudentAccess(action = "posted_fee_adjustment")
    public String markItemReturned(
            @PathVariable("id") long studentId,
            @PathVariable("obId") long obligationId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            ledger.markLibraryItemReturned(ds, actor, obligationId);
            redirect.addAttribute("notice", "Item returned and fine reversed.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/students/" + studentId + "/fees";
    }

    @PostMapping("/students/{id}/fees/adjust")
    @AuditsStudentAccess(action = "posted_fee_adjustment")
    public String postStudentAdjustment(
            @PathVariable("id") long studentId,
            @RequestParam(name = "obligationId", required = false) Long obligationId,
            @RequestParam("txnType") String txnType,
            @RequestParam(name = "subtypeCode", required = false) String subtypeCode,
            @RequestParam("amount") String amountRaw,
            @RequestParam("memo") String memo,
            @RequestParam(name = "targetSiblingStudentId", required = false) Long targetSiblingStudentId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            ledger.postAdjustment(ds, actor, new PostAdjustmentRequest(
                    studentId, obligationId, txnType, subtypeCode,
                    parseRequiredDecimal(amountRaw, "Adjustment amount"), memo, targetSiblingStudentId));
            redirect.addAttribute("notice", "Ledger adjustment posted.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/students/" + studentId + "/fees";
    }

    @GetMapping("/students/{id}/fees/statement.pdf")
    @AuditsStudentAccess(action = "downloaded_fee_statement_pdf")
    public ResponseEntity<byte[]> statementPdf(
            @PathVariable("id") long studentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        byte[] pdf;
        try {
            pdf = pdfService.renderStatementPdf(ds, actor, tenant.displayName(), studentId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        return pdfResponse(pdf, "student-" + studentId + "-fee-statement.pdf");
    }

    // ---- Cash Drawers, True Blind Closeout & Dual-Control Verification ---------------------------------

    @GetMapping("/fees/drawers")
    @NonStudentEndpoint("Cash drawer list and opening controls (no student PII)")
    public String drawers(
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
        DeskAccess desk = requireDesk(ds, actor, DeskAccess::canOpenDrawersTab);

        List<DrawerCloseoutDetail> list = cashier.listDrawers(ds, actor, schoolId);
        DistrictSettings settings = ledger.loadSettings(ds);

        populateCommonModel(model, request, tenant, ds, desk, schoolId, "drawers", notice, error);
        model.addAttribute("drawers", list);
        model.addAttribute("actorUserId", actor);
        model.addAttribute("defaultOpeningFloat", settings.defaultOpeningFloat());
        return "fees/drawers";
    }

    @PostMapping("/fees/drawers/open")
    @NonStudentEndpoint("Open a front desk cash drawer (no student PII)")
    public String openDrawer(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("terminalLabel") String terminalLabel,
            @RequestParam(name = "openingFloat", required = false) String openingFloatRaw,
            @RequestParam(name = "returnTo", defaultValue = "desk") String returnTo,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            BlindOpenDrawer drw = cashier.openDrawer(ds, actor, new OpenDrawerRequest(
                    schoolId, terminalLabel, parseOptionalDecimal(openingFloatRaw, "Opening float")));
            redirect.addAttribute("notice", "Opened drawer " + drw.terminalLabel() + ".");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "drawers".equals(returnTo) ? "redirect:/fees/drawers" : "redirect:/fees/desk";
    }

    /**
     * True blind count screen: passes ONLY {@link BlindOpenDrawer}, which has ZERO expected-total fields.
     */
    @GetMapping("/fees/drawers/{id}/close")
    @NonStudentEndpoint("Blind cash drawer closeout count entry (no student PII)")
    public String closeDrawerForm(
            @PathVariable("id") long drawerId,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = requireDesk(ds, actor, DeskAccess::canCloseDrawer);
        BlindOpenDrawer openDrawer;
        try {
            openDrawer = cashier.loadBlindOpenDrawer(ds, actor, drawerId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            return "redirect:/fees/drawers/" + drawerId + "/verify";
        }
        populateCommonModel(model, request, tenant, ds, desk, openDrawer.schoolId(), "drawers", null, error);
        model.addAttribute("openDrawer", openDrawer);
        return "fees/drawer_close";
    }

    @PostMapping("/fees/drawers/{id}/close")
    @NonStudentEndpoint("Submit blind cash drawer count (no student PII)")
    public String submitBlindCount(
            @PathVariable("id") long drawerId,
            @RequestParam(name = "c100", defaultValue = "0") int c100,
            @RequestParam(name = "c50", defaultValue = "0") int c50,
            @RequestParam(name = "c20", defaultValue = "0") int c20,
            @RequestParam(name = "c10", defaultValue = "0") int c10,
            @RequestParam(name = "c5", defaultValue = "0") int c5,
            @RequestParam(name = "c1", defaultValue = "0") int c1,
            @RequestParam(name = "c025", defaultValue = "0") int c025,
            @RequestParam(name = "c010", defaultValue = "0") int c010,
            @RequestParam(name = "c005", defaultValue = "0") int c005,
            @RequestParam(name = "c001", defaultValue = "0") int c001,
            @RequestParam(name = "countedCheckQty", defaultValue = "0") int countedCheckQty,
            @RequestParam(name = "countedCheck", defaultValue = "0.00") String countedCheckRaw,
            @RequestParam(name = "countedCardTerminal", defaultValue = "0.00") String countedCardRaw,
            @RequestParam(name = "varianceExplanation", required = false) String varianceExplanation,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            cashier.submitBlindCloseout(ds, actor, drawerId, new BlindCountSubmission(
                    c100, c50, c20, c10, c5, c1, c025, c010, c005, c001,
                    countedCheckQty,
                    parseRequiredDecimal(countedCheckRaw, "Check total"),
                    parseRequiredDecimal(countedCardRaw, "Terminal batch total"),
                    varianceExplanation));
            redirect.addAttribute("notice", "Blind drawer count submitted.");
            return "redirect:/fees/drawers/" + drawerId + "/verify";
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
            return "redirect:/fees/drawers/" + drawerId + "/close";
        }
    }

    @GetMapping("/fees/drawers/{id}/verify")
    @NonStudentEndpoint("Submitted cash drawer reconciliation and dual-control verification (no student PII)")
    public String verifyDrawerView(
            @PathVariable("id") long drawerId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = requireDesk(ds, actor, d -> d.canOpenDrawersTab() || d.canExportGl());
        DrawerCloseoutDetail drawer;
        try {
            drawer = cashier.loadDrawerDetail(ds, actor, drawerId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        if ("open".equals(drawer.status())) {
            return "redirect:/fees/drawers/" + drawerId + "/close";
        }
        populateCommonModel(model, request, tenant, ds, desk, drawer.schoolId(), "drawers", notice, error);
        model.addAttribute("drawer", drawer);
        model.addAttribute("canDualControlVerify", desk.canVerifyDrawers() && actor != drawer.cashierUserId()
                && ("submitted".equals(drawer.status()) || "submitted_variance".equals(drawer.status())));
        model.addAttribute("today", LocalDate.now());
        return "fees/drawer_verify";
    }

    @PostMapping("/fees/drawers/{id}/variance-note")
    @NonStudentEndpoint("Save cash drawer variance explanation (no student PII)")
    public String saveVarianceNote(
            @PathVariable("id") long drawerId,
            @RequestParam("varianceExplanation") String explanation,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            cashier.saveVarianceExplanation(ds, actor, drawerId, explanation);
            redirect.addAttribute("notice", "Variance explanation saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/fees/drawers/" + drawerId + "/verify";
    }

    @PostMapping("/fees/drawers/{id}/verify")
    @NonStudentEndpoint("Dual-control cash drawer supervisor verification (no student PII)")
    public String verifyDrawerSubmit(
            @PathVariable("id") long drawerId,
            @RequestParam("bankDepositBagRef") String bankDepositBagRef,
            @RequestParam(name = "depositedOn", required = false) String depositedOnRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            cashier.verifyDrawer(ds, actor, drawerId, new VerifyDrawerRequest(
                    bankDepositBagRef, parseOptionalDate(depositedOnRaw, "Deposited on")));
            redirect.addAttribute("notice", "Cash drawer verified and locked.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/fees/drawers/" + drawerId + "/verify";
    }

    @GetMapping("/fees/drawers/{id}/deposit-slip.pdf")
    @NonStudentEndpoint("Download cash drawer closeout and bank deposit slip PDF (no student PII)")
    public ResponseEntity<byte[]> depositSlipPdf(
            @PathVariable("id") long drawerId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        byte[] pdf;
        try {
            pdf = pdfService.renderDepositSlipPdf(ds, actor, tenant.displayName(), drawerId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
        return pdfResponse(pdf, "drawer-" + drawerId + "-deposit-slip.pdf");
    }

    // ---- Athletics & Stigma-Free 4-Column Clearance Roster ---------------------------------------------

    @GetMapping("/fees/athletics")
    @NonStudentEndpoint("Athletic seasons, programs, and family cap overview (counts only, no student PII)")
    public String athletics(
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
        DeskAccess desk = requireDesk(ds, actor, DeskAccess::canOpenAthleticsTab);

        List<AthleticSeason> seasons = ledger.listAthleticSeasons(ds, actor);
        List<AthleticProgram> programs = ledger.listAthleticPrograms(ds, actor, schoolId);
        List<CatalogItem> athleticCatalog = desk.canManageAthletics()
                ? ledger.listCatalogItems(ds, actor, schoolId, true).stream()
                        .filter(c -> "athletics".equals(c.feeCategory())).toList()
                : List.of();
        DistrictSettings settings = ledger.loadSettings(ds);

        populateCommonModel(model, request, tenant, ds, desk, schoolId, "athletics", notice, error);
        model.addAttribute("seasons", seasons);
        model.addAttribute("programs", programs);
        model.addAttribute("athleticCatalog", athleticCatalog);
        model.addAttribute("settings", settings);
        return "fees/athletics";
    }

    @PostMapping("/fees/athletics/seasons")
    @NonStudentEndpoint("Create athletic season (no student PII)")
    public String createSeason(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam("seasonCode") String seasonCode,
            @RequestParam("displayName") String displayName,
            @RequestParam("startsOn") String startsOnRaw,
            @RequestParam("endsOn") String endsOnRaw,
            @RequestParam(name = "withdrawalRefundCutoffOn", required = false) String cutoffRaw,
            @RequestParam(name = "householdSeasonCapOverride", required = false) String capRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            ledger.createAthleticSeason(ds, actor, new CreateAthleticSeasonRequest(
                    schoolId, seasonCode, displayName,
                    parseRequiredDate(startsOnRaw, "Season start date"),
                    parseRequiredDate(endsOnRaw, "Season end date"),
                    parseOptionalDate(cutoffRaw, "Withdrawal refund cutoff"),
                    parseOptionalDecimal(capRaw, "Household season cap override")));
            redirect.addAttribute("notice", "Athletic season saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/fees/athletics";
    }

    @PostMapping("/fees/athletics/programs")
    @NonStudentEndpoint("Create athletic sport program (no student PII)")
    public String createProgram(
            @RequestParam("seasonId") long seasonId,
            @RequestParam("schoolId") long schoolId,
            @RequestParam("sportName") String sportName,
            @RequestParam("levelCode") String levelCode,
            @RequestParam("feeCatalogId") long feeCatalogId,
            @RequestParam(name = "requiresClearance", defaultValue = "true") boolean requiresClearance,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            ledger.createAthleticProgram(ds, actor, new CreateAthleticProgramRequest(
                    seasonId, schoolId, sportName, levelCode, feeCatalogId, null, requiresClearance));
            redirect.addAttribute("notice", "Athletic program created.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/fees/athletics";
    }

    /** Stigma-free 4-column Athletic Clearance Roster (Cleared / Pending ONLY, zero dollars). */
    @GetMapping("/fees/athletics/programs/{id}")
    @AuditsStudentAccess(action = "viewed_athletic_clearance")
    public String athleticClearanceRoster(
            @PathVariable("id") long programId,
            @RequestParam(name = "clearance", defaultValue = "all") String clearance,
            @RequestParam(name = "rosterStatus", defaultValue = "all") String rosterStatus,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = requireDesk(ds, actor, DeskAccess::canOpenAthleticsTab);

        AthleticProgramClearanceView view;
        try {
            view = ledger.loadAthleticClearanceRoster(ds, actor, programId, clearance, rosterStatus);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        populateCommonModel(model, request, tenant, ds, desk, view.schoolId(), "athletics", notice, error);
        model.addAttribute("view", view);
        model.addAttribute("clearanceFilter", clearance);
        model.addAttribute("rosterStatusFilter", rosterStatus);
        return "fees/athletics_clearance";
    }

    @GetMapping("/fees/athletics/programs/{id}/manage")
    @AuditsStudentAccess(action = "viewed_athletic_clearance")
    public String athleticManageRoster(
            @PathVariable("id") long programId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = requireDesk(ds, actor, DeskAccess::canManageAthletics);

        AthleticProgramClearanceView view = ledger.loadAthleticClearanceRoster(ds, actor, programId, "all", "all");
        populateCommonModel(model, request, tenant, ds, desk, view.schoolId(), "athletics", notice, error);
        model.addAttribute("view", view);
        return "fees/athletics_manage";
    }

    @PostMapping("/fees/athletics/programs/{id}/enroll")
    @AuditsStudentAccess(action = "assessed_student_fee")
    public String enrollAthlete(
            @PathVariable("id") long programId,
            @RequestParam("studentId") long studentId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            EnrollAthleteResult res = ledger.enrollAthlete(ds, actor, programId, studentId);
            redirect.addAttribute("notice", res.clearedImmediately()
                    ? "Student added to roster and cleared."
                    : "Student added to roster.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/fees/athletics/programs/" + programId + "/manage";
    }

    @PostMapping("/fees/athletics/programs/{id}/remove")
    @AuditsStudentAccess(action = "posted_fee_adjustment")
    public String removeAthlete(
            @PathVariable("id") long programId,
            @RequestParam("enrollmentId") long enrollmentId,
            @RequestParam(name = "status", defaultValue = "withdrawn") String status,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            ledger.removeAthleteFromRoster(ds, actor, enrollmentId, status);
            redirect.addAttribute("notice", "Roster status updated to " + status + ".");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/fees/athletics/programs/" + programId + "/manage";
    }

    // ---- Fee Catalog & Batch Course Assessment ---------------------------------------------------------

    @GetMapping("/fees/catalog")
    @NonStudentEndpoint("District and building fee catalog definitions (no student PII)")
    public String catalog(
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
        DeskAccess desk = requireDesk(ds, actor, d -> d.canManageCatalog() || d.canAssessCharges());

        List<CatalogItem> items = ledger.listCatalogItems(ds, actor, schoolId, false);
        populateCommonModel(model, request, tenant, ds, desk, schoolId, "catalog", notice, error);
        model.addAttribute("items", items);
        return "fees/catalog";
    }

    @PostMapping("/fees/catalog")
    @NonStudentEndpoint("Create Michigan fee catalog item (no student PII)")
    public String createCatalogItem(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam("itemCode") String itemCode,
            @RequestParam("title") String title,
            @RequestParam("feeCategory") String feeCategory,
            @RequestParam("defaultAmount") String defaultAmountRaw,
            @RequestParam(name = "courseId", required = false) Long courseId,
            @RequestParam(name = "dropGraceDays", required = false) Integer dropGraceDays,
            @RequestParam(name = "waiverEligible", defaultValue = "false") boolean waiverEligible,
            @RequestParam(name = "waiverTierAPct", defaultValue = "100.00") String tierAPctRaw,
            @RequestParam(name = "waiverTierBPct", defaultValue = "50.00") String tierBPctRaw,
            @RequestParam("fundCode") String fundCode,
            @RequestParam(name = "functionCode", required = false) String functionCode,
            @RequestParam(name = "objectCode", required = false) String objectCode,
            @RequestParam(name = "glRevenueAccount", required = false) String glRevenueAccount,
            @RequestParam(name = "michiganFeeBasisNote", required = false) String basisNote,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            ledger.createCatalogItem(ds, actor, new SaveCatalogItemRequest(
                    schoolId, itemCode, title, feeCategory,
                    parseRequiredDecimal(defaultAmountRaw, "Default amount"),
                    courseId, dropGraceDays, waiverEligible,
                    parseRequiredDecimal(tierAPctRaw, "Tier A percent"),
                    parseRequiredDecimal(tierBPctRaw, "Tier B percent"),
                    fundCode, functionCode, objectCode, "000", "0000", glRevenueAccount, basisNote));
            redirect.addAttribute("notice", "Catalog item " + itemCode.trim() + " created.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/fees/catalog";
    }

    @PostMapping("/fees/catalog/{id}/batch-assess")
    @AuditsStudentAccess(action = "assessed_student_fee")
    public String batchAssessCourse(
            @PathVariable("id") long catalogId,
            @RequestParam(name = "dueOn", required = false) String dueOnRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            BatchAssessCourseResult res = ledger.batchAssessCourse(
                    ds, actor, catalogId, parseOptionalDate(dueOnRaw, "Due date"));
            // Aggregate count ONLY — never names which students received automatic adjustments.
            redirect.addAttribute("notice", res.assessedCount() + " student(s) assessed ("
                    + res.skippedExistingCount() + " already assessed, "
                    + res.automaticAdjustmentsApplied() + " automatic adjustment(s) applied).");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/fees/catalog";
    }

    // ---- Tier-3 Confidential Waivers (/fees/waivers, Teal #007278 ONLY here) ---------------------------

    @GetMapping("/fees/waivers")
    @AuditsStudentAccess(action = "viewed_confidential_fee_waiver")
    public String waivers(
            @RequestParam(name = "section", defaultValue = "requests") String section,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "status", defaultValue = "pending") String status,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = requireDesk(ds, actor, DeskAccess::canOpenWaiversTab);

        String activeSection = "entitlements".equalsIgnoreCase(section) ? "entitlements" : "requests";
        if ("entitlements".equals(activeSection) && !desk.canManageConfidentialEntitlements()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized for Tier-3 confidential entitlements.");
        }
        if ("requests".equals(activeSection) && !desk.canReviewWaivers() && desk.canManageConfidentialEntitlements()) {
            activeSection = "entitlements";
        }

        List<ConfidentialWaiverRequest> requests = "requests".equals(activeSection)
                ? waiverCipher.listWaiverRequests(ds, tenant.slug(), actor, schoolId, status, true)
                : List.of();
        List<ConfidentialWaiverEntitlement> entitlements = "entitlements".equals(activeSection)
                ? waiverCipher.listDecryptedEntitlements(ds, tenant.slug(), actor, schoolId)
                : List.of();

        populateCommonModel(model, request, tenant, ds, desk, schoolId, "waivers", notice, error);
        model.addAttribute("activeSection", activeSection);
        model.addAttribute("statusFilter", status);
        model.addAttribute("requests", requests);
        model.addAttribute("entitlements", entitlements);
        model.addAttribute("today", LocalDate.now());
        return "fees/waivers";
    }

    @PostMapping("/fees/waivers/requests")
    @AuditsStudentAccess(action = "reviewed_fee_waiver")
    public String createWaiverRequest(
            @RequestParam("studentId") long studentId,
            @RequestParam("evidencePlaintext") String evidencePlaintext,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            waiverCipher.submitWaiverRequest(ds, tenant.slug(), actor, new CreateWaiverRequest(
                    studentId, "front_desk", List.of(), evidencePlaintext));
            redirect.addAttribute("notice", "Confidential waiver request saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/fees/waivers?section=requests";
    }

    @PostMapping("/fees/waivers/requests/{id}/review")
    @AuditsStudentAccess(action = "reviewed_fee_waiver")
    public String reviewWaiverRequest(
            @PathVariable("id") long requestId,
            @RequestParam("decision") String decision,
            @RequestParam(name = "approvedPct", required = false) String approvedPctRaw,
            @RequestParam(name = "guardianResponseNote", required = false) String guardianNote,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            ledger.reviewWaiverRequest(ds, tenant.slug(), actor, requestId, new ReviewWaiverRequest(
                    decision, parseOptionalDecimal(approvedPctRaw, "Approved percent"), guardianNote));
            redirect.addAttribute("notice", "Waiver request decision recorded.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/fees/waivers?section=requests";
    }

    @PostMapping("/fees/waivers/entitlements")
    @AuditsStudentAccess(action = "viewed_confidential_fee_waiver")
    public String grantEntitlement(
            @RequestParam("studentId") long studentId,
            @RequestParam("waiverTier") String waiverTier,
            @RequestParam("basisCategory") String basisCategory,
            @RequestParam(name = "effectiveFrom", required = false) String effectiveFromRaw,
            @RequestParam(name = "effectiveTo", required = false) String effectiveToRaw,
            @RequestParam(name = "notesPlaintext", required = false) String notesPlaintext,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            waiverCipher.grantEntitlement(ds, tenant.slug(), actor, new CreateWaiverEntitlementRequest(
                    studentId, waiverTier, basisCategory,
                    parseOptionalDate(effectiveFromRaw, "Effective from"),
                    parseOptionalDate(effectiveToRaw, "Effective to"),
                    notesPlaintext));
            redirect.addAttribute("notice", "Confidential automatic waiver entitlement saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/fees/waivers?section=entitlements";
    }

    @PostMapping("/fees/waivers/entitlements/{id}/deactivate")
    @AuditsStudentAccess(action = "viewed_confidential_fee_waiver")
    public String deactivateEntitlement(
            @PathVariable("id") long entitlementId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            waiverCipher.deactivateEntitlement(ds, actor, entitlementId);
            redirect.addAttribute("notice", "Entitlement deactivated.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/fees/waivers?section=entitlements";
    }

    // ---- MPSAM GL Export & Reports (/fees/gl) ----------------------------------------------------------

    @GetMapping("/fees/gl")
    @NonStudentEndpoint("PII-free MPSAM Fund 11 and Fund 29 General Ledger summary and batch history")
    public String glReports(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "periodStart", required = false) String periodStartRaw,
            @RequestParam(name = "periodEnd", required = false) String periodEndRaw,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = requireDesk(ds, actor, DeskAccess::canExportGl);

        LocalDate start = parseOptionalDate(periodStartRaw, "Period start");
        LocalDate end = parseOptionalDate(periodEndRaw, "Period end");
        if (start == null) start = LocalDate.now().withDayOfMonth(1);
        if (end == null) end = LocalDate.now();

        List<GlSummaryRow> rows = glExport.loadGlSummary(ds, actor, schoolId, start, end);
        List<GlExportBatchSummary> batches = glExport.listExportBatches(ds, actor, schoolId);

        BigDecimal fund11Total = rows.stream().filter(r -> "11".equals(r.fundCode()))
                .map(GlSummaryRow::totalDebits).reduce(FeeModels.ZERO, BigDecimal::add);
        BigDecimal fund29Total = rows.stream().filter(r -> "29".equals(r.fundCode()))
                .map(GlSummaryRow::totalDebits).reduce(FeeModels.ZERO, BigDecimal::add);
        int unexportedLines = rows.stream().filter(r -> !r.exported()).mapToInt(GlSummaryRow::lineCount).sum();

        populateCommonModel(model, request, tenant, ds, desk, schoolId, "gl", notice, error);
        model.addAttribute("summaryRows", rows);
        model.addAttribute("batches", batches);
        model.addAttribute("periodStart", start);
        model.addAttribute("periodEnd", end);
        model.addAttribute("fund11Total", FeeModels.money(fund11Total));
        model.addAttribute("fund29Total", FeeModels.money(fund29Total));
        model.addAttribute("unexportedLines", unexportedLines);
        return "fees/gl";
    }

    @PostMapping("/fees/gl/export")
    @NonStudentEndpoint("Generate watermarked PII-free MPSAM General Ledger CSV batch")
    public ResponseEntity<byte[]> exportGlCsv(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam("periodStart") String periodStartRaw,
            @RequestParam("periodEnd") String periodEndRaw,
            @RequestParam(name = "exportFormat", defaultValue = "mpsam-standard-v1") String exportFormat,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        GlExportResult result;
        try {
            result = glExport.exportUnexportedBatch(ds, actor, schoolId,
                    parseRequiredDate(periodStartRaw, "Period start"),
                    parseRequiredDate(periodEndRaw, "Period end"),
                    exportFormat);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(result.filename(), StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.parseMediaType("text/csv; charset=utf-8"))
                .body(result.csvBytes());
    }

    // ---- District Fees Settings (/fees/settings) -------------------------------------------------------

    @GetMapping("/fees/settings")
    @NonStudentEndpoint("District Fees and MPSAM accounting settings (no student PII)")
    public String settingsView(
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = requireDesk(ds, actor, DeskAccess::canOpenSettingsTab);

        populateCommonModel(model, request, tenant, ds, desk, null, "settings", notice, error);
        model.addAttribute("settings", ledger.loadSettings(ds));
        return "fees/settings";
    }

    @PostMapping("/fees/settings")
    @NonStudentEndpoint("Update district Fees and MPSAM accounting settings (no student PII)")
    public String updateSettings(
            @RequestParam("glAccountingBasis") String glAccountingBasis,
            @RequestParam("defaultCashGlFund11") String cash11,
            @RequestParam("defaultCashGlFund29") String cash29,
            @RequestParam(name = "defaultArGlFund11", required = false) String ar11,
            @RequestParam(name = "defaultArGlFund29", required = false) String ar29,
            @RequestParam(name = "defaultGatewayFeeGl", required = false) String gwFeeGl,
            @RequestParam("drawerVarianceTolerance") String tolRaw,
            @RequestParam("defaultOpeningFloat") String floatRaw,
            @RequestParam("nsfFeeAmount") String nsfRaw,
            @RequestParam("highBalanceThreshold") String highBalRaw,
            @RequestParam("overdueDaysThreshold") int overdueDays,
            @RequestParam(name = "allowPortalPartialPayments", defaultValue = "false") boolean allowPartial,
            @RequestParam("neutralWaiverLabel") String neutralLabel,
            @RequestParam(name = "studentAthleticAnnualCap", required = false) String stuCapRaw,
            @RequestParam(name = "householdAthleticSeasonCap", required = false) String hhSeasonCapRaw,
            @RequestParam(name = "householdAthleticAnnualCap", required = false) String hhAnnualCapRaw,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            ledger.updateSettings(ds, actor, new UpdateDistrictSettingsRequest(
                    glAccountingBasis, cash11, cash29, ar11, ar29, gwFeeGl,
                    parseRequiredDecimal(tolRaw, "Drawer variance tolerance"),
                    parseRequiredDecimal(floatRaw, "Default opening float"),
                    parseRequiredDecimal(nsfRaw, "Returned check fee"),
                    parseRequiredDecimal(highBalRaw, "High balance threshold"),
                    overdueDays, allowPartial, neutralLabel,
                    parseOptionalDecimal(stuCapRaw, "Student athletic annual cap"),
                    parseOptionalDecimal(hhSeasonCapRaw, "Household athletic season cap"),
                    parseOptionalDecimal(hhAnnualCapRaw, "Household athletic annual cap")));
            redirect.addAttribute("notice", "Fees district settings saved.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/fees/settings";
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private DeskAccess requireDesk(DataSource ds, long actor, java.util.function.Predicate<DeskAccess> check) {
        DeskAccess desk = access.deskAccessFor(ds, actor);
        if (!desk.moduleEnabled() || !check.test(desk)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized for this Fees screen.");
        }
        return desk;
    }

    private void populateCommonModel(
            Model model, HttpServletRequest request, TenantDescriptor tenant, DataSource ds,
            DeskAccess desk, Long selectedSchoolId, String activePivot, String notice, String error) {
        List<SchoolOption> visible = schools.active(ds).stream()
                .filter(sc -> desk.allowsSchool(sc.id()))
                .toList();
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolHeaderName(visible, selectedSchoolId, desk.districtWide()));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("desk", desk);
        model.addAttribute("schools", visible);
        model.addAttribute("selectedSchoolId", selectedSchoolId);
        model.addAttribute("activePivot", activePivot);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
    }

    private static TenderEntry buildSingleTender(
            String type, BigDecimal amount, String cashTenderedRaw, String checkNo, String authRef) {
        String cleanType = type == null ? "cash" : type.trim().toLowerCase();
        BigDecimal cashTendered = null;
        if ("cash".equals(cleanType)) {
            cashTendered = (cashTenderedRaw == null || cashTenderedRaw.isBlank())
                    ? amount : parseRequiredDecimal(cashTenderedRaw, "Cash tendered");
        }
        return new TenderEntry(cleanType, amount, cashTendered, null, checkNo, authRef);
    }

    private static ResponseEntity<byte[]> pdfResponse(byte[] pdf, String filename) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.inline().filename(filename, StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.APPLICATION_PDF)
                .body(pdf);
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

    private static BigDecimal parseRequiredDecimal(String raw, String label) {
        BigDecimal d = parseOptionalDecimal(raw, label);
        if (d == null) throw new IllegalArgumentException(label + " is required.");
        return d;
    }

    private static BigDecimal parseOptionalDecimal(String raw, String label) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(label + " must be a valid decimal amount.");
        }
    }
}
