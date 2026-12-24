package org.hydrogen.web.kiosk;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.assets.AssetKioskService;
import org.hydrogen.domain.assets.AssetModels.BorrowerLookupResult;
import org.hydrogen.domain.assets.AssetModels.CheckoutRequest;
import org.hydrogen.domain.assets.AssetModels.CollectionReturnRequest;
import org.hydrogen.domain.assets.AssetModels.KioskActionResult;
import org.hydrogen.domain.assets.AssetModels.KioskSessionTally;
import org.hydrogen.domain.assets.AssetModels.RecentScanRow;
import org.hydrogen.domain.cafeteria.CafeteriaAccountAndShiftService;
import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.OpenShiftView;
import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.PosMenuItem;
import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.PosSaleLineInput;
import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.PosSaleReceipt;
import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.PosSaleRequest;
import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.PosStudentCard;
import org.hydrogen.domain.cafeteria.CafeteriaPosService;
import org.hydrogen.domain.hallpass.HallPassModels.ActivePassView;
import org.hydrogen.domain.hallpass.HallPassModels.CampusFreezeState;
import org.hydrogen.domain.hallpass.HallPassModels.DestinationOccupancyRow;
import org.hydrogen.domain.hallpass.HallPassModels.IssuePassResult;
import org.hydrogen.domain.hallpass.HallPassService;
import org.hydrogen.domain.kiosk.KioskMode;
import org.hydrogen.domain.kiosk.KioskStationModels.PairedDeviceResult;
import org.hydrogen.domain.kiosk.KioskStationModels.ResolvedStation;
import org.hydrogen.domain.kiosk.KioskStationService;
import org.hydrogen.domain.transportation.DailyDismissalModels.LiveDismissalBoardView;
import org.hydrogen.domain.transportation.DailyDismissalService;
import org.hydrogen.domain.visitors.VisitorModels.CheckInRequest;
import org.hydrogen.domain.visitors.VisitorModels.CheckInResult;
import org.hydrogen.domain.visitors.VisitorModels.VisitorRow;
import org.hydrogen.domain.visitors.VisitorService;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.hallpass.HallPassController;
import org.hydrogen.web.security.ClientAddress;
import org.hydrogen.web.security.SignInRateLimiter;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Dedicated zero-staff-login appliance endpoints for paired Kiosk Stations ({@code /kiosk/**}).
 *
 * <p>Every request is authenticated exclusively via the {@code HttpOnly} {@code HYDROGEN_KIOSK_DEVICE} cookie
 * scoped strictly to one school and one {@link KioskMode}. A paired device has zero access to any other SIS route.
 */
@Controller
@ConditionalOnDataWorkspaceRole
@RequestMapping("/kiosk")
public class KioskStationController {

    public static final String DEVICE_COOKIE_NAME = "HYDROGEN_KIOSK_DEVICE";
    private static final Duration DEVICE_COOKIE_MAX_AGE = Duration.ofDays(365);
    private static final SignInRateLimiter.Limit PAIR_RATE_LIMIT =
            new SignInRateLimiter.Limit(12, Duration.ofMinutes(5));

    private final TenantPoolManager pools;
    private final KioskStationService kioskService;
    private final VisitorService visitorService;
    private final HallPassService hallPassService;
    private final DailyDismissalService dismissalService;
    private final CafeteriaPosService cafeteriaPosService;
    private final CafeteriaAccountAndShiftService cafeteriaShiftService;
    private final AssetKioskService assetKioskService;
    private final TrustedProxyMatcher trustedProxies;
    private final boolean secureCookie;
    private final SignInRateLimiter rateLimiter = new SignInRateLimiter(Clock.systemUTC());

    @Autowired
    public KioskStationController(
            TenantPoolManager pools,
            KioskStationService kioskService,
            ObjectProvider<VisitorService> visitorService,
            ObjectProvider<HallPassService> hallPassService,
            ObjectProvider<DailyDismissalService> dismissalService,
            ObjectProvider<CafeteriaPosService> cafeteriaPosService,
            ObjectProvider<CafeteriaAccountAndShiftService> cafeteriaShiftService,
            ObjectProvider<AssetKioskService> assetKioskService,
            ObjectProvider<TrustedProxyMatcher> trustedProxies,
            @Value("${hydrogen.auth.session.secure-cookie:true}") boolean secureCookie) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.kioskService = Objects.requireNonNull(kioskService, "kioskService");
        this.visitorService = visitorService.getIfAvailable();
        this.hallPassService = hallPassService.getIfAvailable();
        this.dismissalService = dismissalService.getIfAvailable();
        this.cafeteriaPosService = cafeteriaPosService.getIfAvailable();
        this.cafeteriaShiftService = cafeteriaShiftService.getIfAvailable();
        this.assetKioskService = assetKioskService.getIfAvailable();
        this.trustedProxies = trustedProxies.getIfAvailable(
                () -> new TrustedProxyMatcher(List.of("127.0.0.1/32", "::1/128")));
        this.secureCookie = secureCookie;
    }

    // ---- 1. Entry, Pairing & Unpairing -------------------------------------------------------------------------

    @GetMapping
    @NonStudentEndpoint(reason = "Dedicated kiosk station pairing screen; shows no student data")
    public String entry(
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        Optional<ResolvedStation> stationOpt = resolveStation(request);
        if (stationOpt.isPresent()) {
            ResolvedStation station = stationOpt.get();
            if (station.isLocked()) {
                model.addAttribute("station", station);
                model.addAttribute("notice", notice);
                model.addAttribute("error", error);
                return "kiosk/locked";
            }
            return "redirect:" + station.mode().kioskPath();
        }
        TenantDescriptor tenant = TenantContext.requireCurrent();
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "kiosk/pair";
    }

    @PostMapping("/pair")
    @NonStudentEndpoint(reason = "Exchanges a one-time admin pairing code for a device-scoped kiosk cookie")
    public String pair(
            @RequestParam(name = "pairingCode", defaultValue = "") String pairingCode,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        String clientIp = ClientAddress.of(request, trustedProxies);
        if (!rateLimiter.tryAcquire("kiosk-pair", clientIp, PAIR_RATE_LIMIT)) {
            redirect.addAttribute("error", "Too many pairing attempts. Wait a few minutes and try again.");
            return "redirect:/kiosk";
        }
        DataSource ds = currentDataSource();
        Optional<PairedDeviceResult> paired = kioskService.pairDevice(ds, pairingCode, clientIp);
        if (paired.isEmpty()) {
            redirect.addAttribute("error",
                    "We couldn't pair this station because that code didn't match or expired. Ask an admin for a fresh pairing code.");
            return "redirect:/kiosk";
        }
        PairedDeviceResult result = paired.get();
        writeDeviceCookie(response, request, result.rawDeviceToken());
        redirect.addAttribute("notice", "Station paired: " + result.station().stationName());
        return "redirect:" + result.station().mode().kioskPath();
    }

    @PostMapping("/unpair")
    @NonStudentEndpoint(reason = "Unpairs a kiosk device after verifying optional station exit PIN")
    public String unpair(
            @RequestParam(name = "exitPin", required = false) String exitPin,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        String rawToken = readDeviceCookie(request);
        if (rawToken == null || rawToken.isBlank()) {
            clearDeviceCookie(response, request);
            return "redirect:/kiosk";
        }
        DataSource ds = currentDataSource();
        boolean unpaired = kioskService.unpairDevice(ds, rawToken, exitPin);
        if (!unpaired) {
            Optional<ResolvedStation> stationOpt = kioskService.resolveByDeviceToken(ds, rawToken, null);
            if (stationOpt.isPresent()) {
                redirect.addAttribute("error", "We couldn't unpair this station because the exit PIN didn't match.");
                return "redirect:" + (stationOpt.get().isLocked() ? "/kiosk" : stationOpt.get().mode().kioskPath());
            }
        }
        clearDeviceCookie(response, request);
        redirect.addAttribute("notice", "This device has been unpaired. Enter a new pairing code to reconnect.");
        return "redirect:/kiosk";
    }

    // ---- 2. Mode 1: Visitor Check-In Kiosk (/kiosk/visitors) ---------------------------------------------------

    @GetMapping("/visitors")
    @AuditsStudentAccess(action = "viewed_kiosk_visitors")
    public String visitorsKiosk(
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            @RequestParam(name = "badgeCode", required = false) String badgeCode,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        Optional<ResolvedStation> stationOpt = resolveActiveForMode(request, KioskMode.VISITORS, model);
        if (stationOpt.isEmpty()) {
            return unavailableView(model);
        }
        ResolvedStation station = stationOpt.get();
        List<VisitorRow> activeVisitors = List.of();
        if (visitorService != null) {
            try {
                activeVisitors = visitorService.activeRoster(currentDataSource(), station.createdByUserId())
                        .stream()
                        .filter(v -> v.schoolId() == station.schoolId())
                        .toList();
            } catch (RuntimeException ex) {
                error = "We couldn't load the active visitor list right now.";
            }
        }
        model.addAttribute("station", station);
        model.addAttribute("activeVisitors", activeVisitors);
        model.addAttribute("badgeCode", badgeCode);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "kiosk/visitors";
    }

    @PostMapping("/visitors/check-in")
    @AuditsStudentAccess(action = "kiosk_visitor_check_in")
    public String visitorCheckIn(
            @RequestParam("firstName") String firstName,
            @RequestParam("lastName") String lastName,
            @RequestParam(name = "visitorType", defaultValue = "guest") String visitorType,
            @RequestParam(name = "organization", required = false) String organization,
            @RequestParam(name = "destination", defaultValue = "Main Office") String destination,
            @RequestParam(name = "hostStaffName", required = false) String hostStaffName,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        Optional<ResolvedStation> stationOpt = resolveActiveForMode(request, KioskMode.VISITORS, null);
        if (stationOpt.isEmpty() || visitorService == null) {
            return "redirect:/kiosk";
        }
        ResolvedStation station = stationOpt.get();
        try {
            CheckInResult result = visitorService.checkInVisitor(
                    currentDataSource(),
                    station.createdByUserId(),
                    new CheckInRequest(
                            station.schoolId(),
                            visitorType,
                            firstName,
                            lastName,
                            organization,
                            destination,
                            hostStaffName,
                            null,
                            "Checked in via Kiosk Station: " + station.stationName()));
            if (result.flagged()) {
                redirect.addAttribute("notice",
                        "Please check in with the front office desk to complete your badge.");
            } else {
                redirect.addAttribute("badgeCode", result.badgeCode());
                redirect.addAttribute("notice", "You're signed in. Badge code: " + result.badgeCode());
            }
        } catch (IllegalArgumentException | IllegalStateException | SecurityException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/kiosk/visitors";
    }

    @PostMapping("/visitors/{id}/check-out")
    @AuditsStudentAccess(action = "kiosk_visitor_check_out")
    public String visitorCheckOut(
            @PathVariable("id") long entryId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        Optional<ResolvedStation> stationOpt = resolveActiveForMode(request, KioskMode.VISITORS, null);
        if (stationOpt.isEmpty() || visitorService == null) {
            return "redirect:/kiosk";
        }
        ResolvedStation station = stationOpt.get();
        try {
            Optional<VisitorRow> row = visitorService.findVisitor(currentDataSource(), station.createdByUserId(), entryId);
            if (row.isPresent() && row.get().schoolId() == station.schoolId()) {
                visitorService.checkOutVisitor(currentDataSource(), station.createdByUserId(), entryId);
                redirect.addAttribute("notice", "Signed out " + row.get().firstName() + " " + row.get().lastName() + ". Thank you for visiting.");
            }
        } catch (RuntimeException ex) {
            redirect.addAttribute("error", "We couldn't complete sign-out right now.");
        }
        return "redirect:/kiosk/visitors";
    }

    // ---- 3. Mode 2: Hall Pass Kiosk (/kiosk/hall-pass) ---------------------------------------------------------

    @GetMapping("/hall-pass")
    @AuditsStudentAccess(action = "viewed_kiosk_hall_pass")
    public String hallPassKiosk(
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        Optional<ResolvedStation> stationOpt = resolveActiveForMode(request, KioskMode.HALL_PASS, model);
        if (stationOpt.isEmpty()) {
            return unavailableView(model);
        }
        ResolvedStation station = stationOpt.get();
        DataSource ds = currentDataSource();
        List<ActivePassView> activePasses = List.of();
        List<DestinationOccupancyRow> destinations = List.of();
        List<HallPassController.StudentChoice> students = List.of();
        CampusFreezeState freezeState = null;

        if (hallPassService != null) {
            try {
                activePasses = hallPassService.listActivePassesForSchool(ds, station.createdByUserId(), station.schoolId());
                destinations = hallPassService.listDestinationsWithOccupancy(ds, station.schoolId())
                        .stream().filter(DestinationOccupancyRow::active).toList();
                freezeState = hallPassService.getFreezeState(ds, station.schoolId());
                students = HallPassController.loadActiveStudentsForSchool(ds, station.schoolId());
            } catch (RuntimeException ex) {
                error = "We couldn't load the hall pass station right now.";
            }
        }
        model.addAttribute("station", station);
        model.addAttribute("activePasses", activePasses);
        model.addAttribute("destinations", destinations);
        model.addAttribute("students", students);
        model.addAttribute("freezeState", freezeState);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "kiosk/hall_pass";
    }

    @PostMapping("/hall-pass/issue")
    @AuditsStudentAccess(action = "kiosk_hall_pass_issued")
    public String hallPassIssue(
            @RequestParam("studentId") long studentId,
            @RequestParam("destinationId") long destinationId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        Optional<ResolvedStation> stationOpt = resolveActiveForMode(request, KioskMode.HALL_PASS, null);
        if (stationOpt.isEmpty() || hallPassService == null) {
            return "redirect:/kiosk";
        }
        ResolvedStation station = stationOpt.get();
        try {
            IssuePassResult result = hallPassService.issuePass(
                    currentDataSource(),
                    station.createdByUserId(),
                    station.schoolId(),
                    studentId,
                    null,
                    station.roomLabel(),
                    destinationId,
                    "kiosk");
            if (result.issued()) {
                redirect.addAttribute("notice", "Hall pass started. Tap Sign Back In when returning.");
            } else {
                redirect.addAttribute("error", "That destination isn't available right now. Check with your teacher.");
            }
        } catch (IllegalArgumentException | IllegalStateException | SecurityException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/kiosk/hall-pass";
    }

    @PostMapping("/hall-pass/{passId}/return")
    @AuditsStudentAccess(action = "kiosk_hall_pass_returned")
    public String hallPassReturn(
            @PathVariable("passId") long passId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        Optional<ResolvedStation> stationOpt = resolveActiveForMode(request, KioskMode.HALL_PASS, null);
        if (stationOpt.isEmpty() || hallPassService == null) {
            return "redirect:/kiosk";
        }
        ResolvedStation station = stationOpt.get();
        try {
            hallPassService.markReturned(currentDataSource(), station.createdByUserId(), passId);
            redirect.addAttribute("notice", "Welcome back — hall pass signed in.");
        } catch (RuntimeException ex) {
            redirect.addAttribute("error", "We couldn't close that hall pass right now.");
        }
        return "redirect:/kiosk/hall-pass";
    }

    // ---- 4. Mode 3: Daily Dismissal Board (/kiosk/dismissal) ---------------------------------------------------

    @GetMapping("/dismissal")
    @AuditsStudentAccess(action = "viewed_kiosk_dismissal_board")
    public String dismissalKiosk(
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        Optional<ResolvedStation> stationOpt = resolveActiveForMode(request, KioskMode.DISMISSAL, model);
        if (stationOpt.isEmpty()) {
            return unavailableView(model);
        }
        ResolvedStation station = stationOpt.get();
        LiveDismissalBoardView board = null;
        if (dismissalService != null) {
            try {
                board = dismissalService.loadLiveBoard(
                        currentDataSource(),
                        station.createdByUserId(),
                        station.schoolId(),
                        dismissalService.today(),
                        null,
                        null,
                        false,
                        null,
                        null,
                        false);
            } catch (RuntimeException ex) {
                error = "We couldn't load today's dismissal board right now.";
            }
        }
        model.addAttribute("station", station);
        model.addAttribute("board", board);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "kiosk/dismissal";
    }

    @PostMapping("/dismissal/release")
    @AuditsStudentAccess(action = "kiosk_dismissal_release")
    public String dismissalRelease(
            @RequestParam("studentId") long studentId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        Optional<ResolvedStation> stationOpt = resolveActiveForMode(request, KioskMode.DISMISSAL, null);
        if (stationOpt.isEmpty() || dismissalService == null) {
            return "redirect:/kiosk";
        }
        ResolvedStation station = stationOpt.get();
        try {
            dismissalService.releaseCarRider(
                    currentDataSource(),
                    station.createdByUserId(),
                    station.schoolId(),
                    studentId,
                    dismissalService.today(),
                    null,
                    null);
            redirect.addAttribute("notice", "Student marked released.");
        } catch (RuntimeException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/kiosk/dismissal";
    }

    // ---- 5. Mode 4: Substitute Day-Pass Sign-In (/kiosk/sub-pass) ----------------------------------------------

    @GetMapping("/sub-pass")
    @NonStudentEndpoint(reason = "Dedicated substitute day-pass kiosk entry screen; shows no student data")
    public String subPassKiosk(
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        Optional<ResolvedStation> stationOpt = resolveActiveForMode(request, KioskMode.SUB_PASS, model);
        if (stationOpt.isEmpty()) {
            return unavailableView(model);
        }
        model.addAttribute("station", stationOpt.get());
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "kiosk/sub_pass";
    }

    // ---- 6. Mode 5: Cafeteria POS Kiosk (/kiosk/pos) -----------------------------------------------------------

    @GetMapping("/pos")
    @AuditsStudentAccess(action = "viewed_kiosk_cafeteria_pos")
    public String posKiosk(
            @RequestParam(name = "q", defaultValue = "") String query,
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam(name = "mealPeriod", defaultValue = "lunch") String mealPeriod,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        Optional<ResolvedStation> stationOpt = resolveActiveForMode(request, KioskMode.CAFETERIA_POS, model);
        if (stationOpt.isEmpty()) {
            return unavailableView(model);
        }
        ResolvedStation station = stationOpt.get();
        DataSource ds = currentDataSource();
        OpenShiftView openShift = null;
        PosStudentCard activeStudent = null;
        List<PosStudentCard> matches = List.of();
        List<PosMenuItem> menuItems = List.of();

        if (cafeteriaPosService != null && cafeteriaShiftService != null) {
            try {
                openShift = cafeteriaShiftService
                        .findOpenShiftForCashier(ds, station.createdByUserId(), station.schoolId())
                        .orElse(null);
                if (studentId != null && studentId > 0) {
                    activeStudent = cafeteriaPosService
                            .loadStudentCard(ds, station.createdByUserId(), station.schoolId(), studentId)
                            .orElse(null);
                }
                if (query != null && !query.isBlank()) {
                    matches = cafeteriaPosService.lookupStudents(
                            ds, station.createdByUserId(), station.schoolId(), query.trim(), 12);
                    if (activeStudent == null && matches.size() == 1) {
                        activeStudent = matches.getFirst();
                    }
                }
                if (activeStudent != null) {
                    menuItems = cafeteriaPosService.listMenuItemsForStudent(
                            ds, station.createdByUserId(), station.schoolId(), activeStudent.studentId(), mealPeriod);
                }
            } catch (RuntimeException ex) {
                error = "We couldn't load the cafeteria register right now.";
            }
        }
        model.addAttribute("station", station);
        model.addAttribute("openShift", openShift);
        model.addAttribute("query", query == null ? "" : query);
        model.addAttribute("mealPeriod", mealPeriod);
        model.addAttribute("activeStudent", activeStudent);
        model.addAttribute("matches", matches);
        model.addAttribute("menuItems", menuItems);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "kiosk/pos";
    }

    @PostMapping("/pos/open-shift")
    @AuditsStudentAccess(action = "kiosk_cafeteria_pos_shift_opened")
    public String posOpenShift(
            @RequestParam(name = "mealPeriod", defaultValue = "lunch") String mealPeriod,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        Optional<ResolvedStation> stationOpt = resolveActiveForMode(request, KioskMode.CAFETERIA_POS, null);
        if (stationOpt.isEmpty() || cafeteriaShiftService == null) {
            return "redirect:/kiosk";
        }
        ResolvedStation station = stationOpt.get();
        try {
            cafeteriaShiftService.openShift(
                    currentDataSource(),
                    station.createdByUserId(),
                    station.schoolId(),
                    station.stationName(),
                    mealPeriod,
                    0);
            redirect.addAttribute("mealPeriod", mealPeriod);
            redirect.addAttribute("notice", "Register shift opened for " + mealPeriod + ".");
        } catch (RuntimeException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/kiosk/pos";
    }

    @PostMapping("/pos/sale")
    @AuditsStudentAccess(action = "kiosk_cafeteria_pos_sale")
    public String posSale(
            @RequestParam("shiftId") long shiftId,
            @RequestParam("studentId") long studentId,
            @RequestParam("menuItemId") long menuItemId,
            @RequestParam(name = "mealPeriod", defaultValue = "lunch") String mealPeriod,
            @RequestParam(name = "allergyConfirmed", defaultValue = "false") boolean allergyConfirmed,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        Optional<ResolvedStation> stationOpt = resolveActiveForMode(request, KioskMode.CAFETERIA_POS, null);
        if (stationOpt.isEmpty() || cafeteriaPosService == null) {
            return "redirect:/kiosk";
        }
        ResolvedStation station = stationOpt.get();
        try {
            PosSaleReceipt receipt = cafeteriaPosService.postSale(
                    currentDataSource(),
                    station.createdByUserId(),
                    new PosSaleRequest(
                            UUID.randomUUID().toString(),
                            station.schoolId(),
                            shiftId,
                            studentId,
                            mealPeriod,
                            "account",
                            0,
                            allergyConfirmed,
                            false,
                            null,
                            List.of(new PosSaleLineInput(menuItemId, 1))));
            redirect.addAttribute("mealPeriod", mealPeriod);
            redirect.addAttribute("notice", "Sale recorded ($"
                    + String.format(java.util.Locale.US, "%.2f", receipt.totalCents() / 100.0) + ").");
        } catch (RuntimeException ex) {
            redirect.addAttribute("studentId", studentId);
            redirect.addAttribute("mealPeriod", mealPeriod);
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/kiosk/pos";
    }

    // ---- 7. Mode 6: Device Barcode Scan Kiosk (/kiosk/assets-scan) ---------------------------------------------

    @GetMapping("/assets-scan")
    @AuditsStudentAccess(action = "viewed_kiosk_assets_scan")
    public String assetsScanKiosk(
            @RequestParam(name = "borrowerQuery", defaultValue = "") String borrowerQuery,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        Optional<ResolvedStation> stationOpt = resolveActiveForMode(request, KioskMode.ASSETS_SCAN, model);
        if (stationOpt.isEmpty()) {
            return unavailableView(model);
        }
        ResolvedStation station = stationOpt.get();
        DataSource ds = currentDataSource();
        KioskSessionTally tally = null;
        List<RecentScanRow> recentScans = List.of();
        List<BorrowerLookupResult> borrowers = List.of();

        if (assetKioskService != null) {
            try {
                tally = assetKioskService.loadTodayTally(ds, station.createdByUserId(), station.schoolId());
                recentScans = assetKioskService.listRecentScans(ds, station.createdByUserId(), station.schoolId(), 15);
                if (borrowerQuery != null && !borrowerQuery.isBlank()) {
                    borrowers = assetKioskService.lookupBorrower(ds, station.createdByUserId(), borrowerQuery.trim());
                }
            } catch (RuntimeException ex) {
                error = "We couldn't load the barcode scan station right now.";
            }
        }
        model.addAttribute("station", station);
        model.addAttribute("tally", tally);
        model.addAttribute("recentScans", recentScans);
        model.addAttribute("borrowerQuery", borrowerQuery == null ? "" : borrowerQuery);
        model.addAttribute("borrowers", borrowers);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "kiosk/assets_scan";
    }

    @PostMapping("/assets-scan/checkout")
    @AuditsStudentAccess(action = "kiosk_asset_checkout")
    public String assetCheckout(
            @RequestParam("studentId") long studentId,
            @RequestParam("assetBarcode") String assetBarcode,
            @RequestParam(name = "chargerIssued", defaultValue = "true") boolean chargerIssued,
            @RequestParam(name = "caseIssued", defaultValue = "false") boolean caseIssued,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        Optional<ResolvedStation> stationOpt = resolveActiveForMode(request, KioskMode.ASSETS_SCAN, null);
        if (stationOpt.isEmpty() || assetKioskService == null) {
            return "redirect:/kiosk";
        }
        ResolvedStation station = stationOpt.get();
        try {
            KioskActionResult res = assetKioskService.checkout(
                    currentDataSource(),
                    station.createdByUserId(),
                    new CheckoutRequest(
                            studentId,
                            assetBarcode,
                            "primary_1to1",
                            chargerIssued,
                            caseIssued,
                            LocalDate.now().plusMonths(9),
                            null,
                            false,
                            null));
            if (res.ok()) {
                redirect.addAttribute("notice", res.headline() + (res.detail() != null ? " · " + res.detail() : ""));
            } else {
                redirect.addAttribute("error", res.headline() + (res.detail() != null ? " · " + res.detail() : ""));
            }
        } catch (RuntimeException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/kiosk/assets-scan";
    }

    @PostMapping("/assets-scan/collect")
    @AuditsStudentAccess(action = "kiosk_asset_collect")
    public String assetCollect(
            @RequestParam("assetBarcode") String assetBarcode,
            @RequestParam(name = "conditionHotkey", defaultValue = "1") int conditionHotkey,
            @RequestParam(name = "chargerReturned", defaultValue = "true") boolean chargerReturned,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        Optional<ResolvedStation> stationOpt = resolveActiveForMode(request, KioskMode.ASSETS_SCAN, null);
        if (stationOpt.isEmpty() || assetKioskService == null) {
            return "redirect:/kiosk";
        }
        ResolvedStation station = stationOpt.get();
        try {
            KioskActionResult res = assetKioskService.collectReturn(
                    currentDataSource(),
                    station.createdByUserId(),
                    new CollectionReturnRequest(
                            assetBarcode,
                            conditionHotkey,
                            chargerReturned,
                            false,
                            "Collected via Kiosk Station: " + station.stationName()));
            if (res.ok()) {
                redirect.addAttribute("notice", res.headline() + (res.detail() != null ? " · " + res.detail() : ""));
            } else {
                redirect.addAttribute("error", res.headline() + (res.detail() != null ? " · " + res.detail() : ""));
            }
        } catch (RuntimeException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/kiosk/assets-scan";
    }

    // ---- Internal Helpers --------------------------------------------------------------------------------------

    private Optional<ResolvedStation> resolveStation(HttpServletRequest request) {
        String rawToken = readDeviceCookie(request);
        if (rawToken == null || rawToken.isBlank()) {
            return Optional.empty();
        }
        String clientIp = ClientAddress.of(request, trustedProxies);
        return kioskService.resolveByDeviceToken(currentDataSource(), rawToken, clientIp);
    }

    private Optional<ResolvedStation> resolveActiveForMode(
            HttpServletRequest request,
            KioskMode expectedMode,
            Model model) {
        Optional<ResolvedStation> stationOpt = resolveStation(request);
        if (stationOpt.isEmpty()) {
            return Optional.empty();
        }
        ResolvedStation station = stationOpt.get();
        if (station.isLocked()) {
            if (model != null) {
                model.addAttribute("station", station);
                model.addAttribute("_kioskView", "kiosk/locked");
            }
            return Optional.empty();
        }
        if (station.mode() != expectedMode) {
            if (model != null) {
                model.addAttribute("_kioskView", "redirect:" + station.mode().kioskPath());
            }
            return Optional.empty();
        }
        return Optional.of(station);
    }

    private static String unavailableView(Model model) {
        Object override = model.getAttribute("_kioskView");
        if (override instanceof String s && !s.isBlank()) {
            return s;
        }
        return "redirect:/kiosk";
    }

    private DataSource currentDataSource() {
        return pools.primaryFor(TenantContext.requireCurrent());
    }

    private static String readDeviceCookie(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (DEVICE_COOKIE_NAME.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }

    private void writeDeviceCookie(HttpServletResponse response, HttpServletRequest request, String rawToken) {
        ResponseCookie cookie = ResponseCookie.from(DEVICE_COOKIE_NAME, rawToken)
                .httpOnly(true)
                .secure(secureCookie && request.isSecure())
                .sameSite("Lax")
                .path("/kiosk")
                .maxAge(DEVICE_COOKIE_MAX_AGE)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    private void clearDeviceCookie(HttpServletResponse response, HttpServletRequest request) {
        ResponseCookie cookie = ResponseCookie.from(DEVICE_COOKIE_NAME, "")
                .httpOnly(true)
                .secure(secureCookie && request.isSecure())
                .sameSite("Lax")
                .path("/kiosk")
                .maxAge(0)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.addHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }
}
