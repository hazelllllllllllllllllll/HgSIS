package org.hydrogen.web.kiosk;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.kiosk.KioskMode;
import org.hydrogen.domain.kiosk.KioskStationModels.KioskStationView;
import org.hydrogen.domain.kiosk.KioskStationModels.PairingCodeIssued;
import org.hydrogen.domain.kiosk.KioskStationService;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * District &amp; building administrator management UI for dedicated device-paired kiosk stations
 * ({@code /district/kiosks}), hosted inside the unified District Settings + Admin sidebar.
 */
@Controller
@ConditionalOnDataWorkspaceRole
@RequestMapping("/district/kiosks")
public class DistrictKioskAdminController {

    private final TenantPoolManager pools;
    private final KioskStationService kioskService;
    private final HomeReachService reachService;
    private final SchoolDirectory schools;

    public DistrictKioskAdminController(
            TenantPoolManager pools,
            KioskStationService kioskService,
            HomeReachService reachService,
            SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.kioskService = Objects.requireNonNull(kioskService, "kioskService");
        this.reachService = Objects.requireNonNull(reachService, "reachService");
        this.schools = Objects.requireNonNull(schools, "schools");
    }

    @GetMapping
    @NonStudentEndpoint(reason = "District kiosk station registration and pairing code management; no student data")
    public String index(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actorId = requireManageActor(ds);

        List<SchoolOption> allSchools = schools.active(ds);
        List<KioskStationView> stations = kioskService.listStations(ds, schoolId);
        long pairedCount = stations.stream().filter(KioskStationView::isPaired).count();
        long lockedCount = stations.stream().filter(KioskStationView::isLocked).count();

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/district/kiosks");
        model.addAttribute("schools", allSchools);
        model.addAttribute("selectedSchoolId", schoolId);
        model.addAttribute("modes", KioskMode.values());
        model.addAttribute("stations", stations);
        model.addAttribute("pairedCount", pairedCount);
        model.addAttribute("lockedCount", lockedCount);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "district/kiosks";
    }

    @PostMapping
    @NonStudentEndpoint(reason = "Creates a dedicated kiosk station and issues a one-time pairing code")
    public String create(
            @RequestParam("schoolId") long schoolId,
            @RequestParam("stationName") String stationName,
            @RequestParam("kioskMode") String kioskModeKey,
            @RequestParam(name = "roomLabel", required = false) String roomLabel,
            @RequestParam(name = "exitPin", required = false) String exitPin,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actorId = requireManageActor(ds);

        KioskMode mode = KioskMode.fromKey(kioskModeKey).orElse(null);
        if (mode == null) {
            redirect.addAttribute("error", "Choose a valid kiosk mode.");
            return "redirect:/district/kiosks";
        }
        try {
            PairingCodeIssued issued = kioskService.createStation(
                    ds, actorId, schoolId, stationName, mode, roomLabel, exitPin);
            redirect.addFlashAttribute("issuedCode", issued.formattedPairingCode());
            redirect.addFlashAttribute("issuedStationName", issued.station().stationName());
            redirect.addFlashAttribute("issuedModeLabel", issued.station().mode().label());
            redirect.addAttribute("notice", "Created station \"" + issued.station().stationName()
                    + "\". Enter the pairing code on the kiosk device at /kiosk within 15 minutes.");
        } catch (IllegalArgumentException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/district/kiosks";
    }

    @PostMapping("/{id}/reissue")
    @NonStudentEndpoint(reason = "Issues a fresh one-time pairing code for an existing kiosk station")
    public String reissue(
            @PathVariable("id") long stationId,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actorId = requireManageActor(ds);
        try {
            PairingCodeIssued issued = kioskService.reissuePairingCode(ds, stationId, actorId);
            redirect.addFlashAttribute("issuedCode", issued.formattedPairingCode());
            redirect.addFlashAttribute("issuedStationName", issued.station().stationName());
            redirect.addFlashAttribute("issuedModeLabel", issued.station().mode().label());
            redirect.addAttribute("notice", "Issued a fresh 15-minute pairing code for \""
                    + issued.station().stationName() + "\". Any previous device session was disconnected.");
        } catch (IllegalArgumentException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/district/kiosks";
    }

    @PostMapping("/{id}/lock")
    @NonStudentEndpoint(reason = "Remotely pauses a paired kiosk station")
    public String lock(
            @PathVariable("id") long stationId,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        requireManageActor(ds);
        kioskService.setLocked(ds, stationId, true);
        redirect.addAttribute("notice", "Kiosk station paused. Student data is now hidden on that device.");
        return "redirect:/district/kiosks";
    }

    @PostMapping("/{id}/unlock")
    @NonStudentEndpoint(reason = "Resumes a paused kiosk station")
    public String unlock(
            @PathVariable("id") long stationId,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        requireManageActor(ds);
        kioskService.setLocked(ds, stationId, false);
        redirect.addAttribute("notice", "Kiosk station resumed.");
        return "redirect:/district/kiosks";
    }

    @PostMapping("/{id}/revoke")
    @NonStudentEndpoint(reason = "Permanently disconnects and revokes a kiosk station")
    public String revoke(
            @PathVariable("id") long stationId,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actorId = requireManageActor(ds);
        kioskService.revokeStation(ds, stationId, actorId);
        redirect.addAttribute("notice", "Kiosk station revoked and disconnected immediately.");
        return "redirect:/district/kiosks";
    }

    private long requireManageActor(DataSource ds) {
        AuthUser user = TemplateSecurity.currentUser();
        if (user == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to manage kiosk stations.");
        }
        HomeReach reach = reachService.reachOf(ds, user.userId());
        if (!reach.hasPermission("district.kiosks_manage") && !reach.hasPermission("district.settings")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "We can't open Kiosk stations for your account. Ask a district admin for access.");
        }
        return user.userId();
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.addHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }
}
