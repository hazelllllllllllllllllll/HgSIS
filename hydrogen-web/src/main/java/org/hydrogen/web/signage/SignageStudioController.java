package org.hydrogen.web.signage;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.signage.CentralTvPairingService;
import org.hydrogen.domain.signage.TvSignageModels.ClaimedTvResult;
import org.hydrogen.domain.signage.TvSignageModels.EmergencyOverrideView;
import org.hydrogen.domain.signage.TvSignageModels.IssuedMdmToken;
import org.hydrogen.domain.signage.TvSignageModels.LiveSignageWidgetsData;
import org.hydrogen.domain.signage.TvSignageModels.MdmEnrollmentTokenView;
import org.hydrogen.domain.signage.TvSignageModels.PairedTvScreenView;
import org.hydrogen.domain.signage.TvSignageModels.SaveBrandingCommand;
import org.hydrogen.domain.signage.TvSignageModels.SaveSlideCommand;
import org.hydrogen.domain.signage.TvSignageModels.SchoolBrandingView;
import org.hydrogen.domain.signage.TvSignageModels.SignageDeckDetail;
import org.hydrogen.domain.signage.TvSignageModels.SignageDeckSummary;
import org.hydrogen.domain.signage.TvSignageModels.SignageSlideView;
import org.hydrogen.domain.signage.TvSignageService;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import tools.jackson.databind.json.JsonMapper;

/**
 * Web controller for the Hallway TV Signage Hub ({@code /signage}) and the 3-Pane Visual Slide Studio
 * ({@code /signage/decks/{deckId}}).
 *
 * <p>Requires {@code campus.signage_manage}, {@code district.kiosks_manage}, or {@code district.settings}.
 */
@Controller
@ConditionalOnDataWorkspaceRole
@RequestMapping("/signage")
public class SignageStudioController {

    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final TenantPoolManager pools;
    private final TvSignageService signageService;
    private final CentralTvPairingService centralPairingService;
    private final HomeReachService reachService;
    private final SchoolDirectory schools;

    public SignageStudioController(
            TenantPoolManager pools,
            TvSignageService signageService,
            CentralTvPairingService centralPairingService,
            HomeReachService reachService,
            SchoolDirectory schools) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.signageService = Objects.requireNonNull(signageService, "signageService");
        this.centralPairingService = Objects.requireNonNull(centralPairingService, "centralPairingService");
        this.reachService = Objects.requireNonNull(reachService, "reachService");
        this.schools = Objects.requireNonNull(schools, "schools");
    }

    // ---- 1. Signage Hub --------------------------------------------------------------------------------

    @GetMapping
    @NonStudentEndpoint(reason = "Hallway TV signage hub, deck directory, branding kit, emergency overrides, and MDM tokens")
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
        requireManageActor(ds);

        List<SchoolOption> allSchools = schools.active(ds);
        Long brandingSchoolId = resolveBrandingSchoolId(allSchools, schoolId);
        SchoolBrandingView branding = brandingSchoolId != null
                ? signageService.getSchoolBranding(ds, brandingSchoolId)
                : SchoolBrandingView.defaultsFor(0L, tenant.displayName());

        List<SignageDeckSummary> decks = signageService.listDecks(ds, null);
        List<PairedTvScreenView> pairedTvs = signageService.listPairedTvs(ds, null);
        List<EmergencyOverrideView> activeEmergencies = signageService.listActiveEmergencies(ds);
        List<MdmEnrollmentTokenView> mdmTokens = signageService.listMdmTokens(ds, null);

        long activeMdmCount = mdmTokens.stream().filter(MdmEnrollmentTokenView::active).count();

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/signage");
        model.addAttribute("schools", allSchools);
        model.addAttribute("brandingSchoolId", brandingSchoolId);
        model.addAttribute("branding", branding);
        model.addAttribute("decks", decks);
        model.addAttribute("pairedTvs", pairedTvs);
        model.addAttribute("activeEmergencies", activeEmergencies);
        model.addAttribute("mdmTokens", mdmTokens);
        model.addAttribute("activeMdmCount", activeMdmCount);
        model.addAttribute("centralPairingAvailable", centralPairingService.isAvailable());
        model.addAttribute("publicOrigin", resolvePublicOrigin(request));
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        model.addAttribute("claimedStationName", takeSessionFlash(request, "signage.claimedStationName"));
        model.addAttribute("claimedSchoolName", takeSessionFlash(request, "signage.claimedSchoolName"));
        model.addAttribute("issuedMdmToken", takeSessionFlash(request, "signage.issuedMdmToken"));
        model.addAttribute("issuedMdmLabel", takeSessionFlash(request, "signage.issuedMdmLabel"));
        model.addAttribute("issuedMdmSchool", takeSessionFlash(request, "signage.issuedMdmSchool"));
        return "signage/index";
    }

    @PostMapping("/tvs/claim")
    @NonStudentEndpoint(reason = "Claims a 6-character central TV pairing code and binds the TV screen to a school")
    public String claimTv(
            @RequestParam("pairingCode") String pairingCode,
            @RequestParam("schoolId") long schoolId,
            @RequestParam(name = "stationName", required = false) String stationName,
            @RequestParam(name = "roomLabel", required = false) String roomLabel,
            @RequestParam(name = "deckId", required = false) Long deckId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actorId = requireManageActor(ds);

        try {
            ClaimedTvResult claimed = centralPairingService.claimPairing(
                    ds,
                    tenant.slug(),
                    tenant.displayName(),
                    resolvePublicOrigin(request),
                    actorId,
                    schoolId,
                    normalizeOptionalId(deckId),
                    pairingCode,
                    stationName,
                    roomLabel);
            putSessionFlash(request, "signage.claimedStationName", claimed.stationName());
            putSessionFlash(request, "signage.claimedSchoolName", claimed.schoolName());
            redirect.addAttribute("notice", "Paired \"" + claimed.stationName() + "\" for "
                    + claimed.schoolName() + ". The TV screen will switch to playback automatically.");
        } catch (IllegalArgumentException | IllegalStateException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/signage";
    }

    @PostMapping("/decks")
    @NonStudentEndpoint(reason = "Creates a new hallway TV signage slide deck")
    public String createDeck(
            @RequestParam("name") String name,
            @RequestParam(name = "description", required = false) String description,
            @RequestParam(name = "zoneLabel", required = false) String zoneLabel,
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "defaultSlideSeconds", defaultValue = "15") int defaultSlideSeconds,
            @RequestParam(name = "seedStarterSlides", defaultValue = "false") boolean seedStarterSlides,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actorId = requireManageActor(ds);

        try {
            SignageDeckDetail created = signageService.createDeck(
                    ds,
                    actorId,
                    normalizeOptionalId(schoolId),
                    name,
                    description,
                    zoneLabel,
                    defaultSlideSeconds,
                    seedStarterSlides);
            redirect.addAttribute("notice", "Created slide deck \"" + created.deck().name() + "\".");
            return "redirect:/signage/decks/" + created.deck().id();
        } catch (IllegalArgumentException ex) {
            redirect.addAttribute("error", ex.getMessage());
            return "redirect:/signage";
        }
    }

    @PostMapping("/tvs/{stationId}/deck")
    @NonStudentEndpoint(reason = "Switches the assigned slide deck on a paired hallway TV display")
    public String switchTvDeck(
            @PathVariable("stationId") long stationId,
            @RequestParam(name = "deckId", required = false) Long deckId,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actorId = requireManageActor(ds);

        try {
            signageService.assignDeckToStation(ds, actorId, stationId, normalizeOptionalId(deckId));
            redirect.addAttribute("notice", "Updated slide deck assignment. The TV display will refresh on its next poll.");
        } catch (IllegalArgumentException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/signage";
    }

    @PostMapping("/branding")
    @NonStudentEndpoint(reason = "Saves per-school TV signage branding, ticker, corner HUD, and FERPA display settings")
    public String saveBranding(
            @RequestParam("schoolId") long schoolId,
            @RequestParam(name = "primaryColor", required = false) String primaryColor,
            @RequestParam(name = "accentColor", required = false) String accentColor,
            @RequestParam(name = "bgTheme", defaultValue = "dark") String bgTheme,
            @RequestParam(name = "logoText", required = false) String logoText,
            @RequestParam(name = "logoUrl", required = false) String logoUrl,
            @RequestParam(name = "tickerEnabled", defaultValue = "false") boolean tickerEnabled,
            @RequestParam(name = "tickerText", required = false) String tickerText,
            @RequestParam(name = "showClockCorner", defaultValue = "false") boolean showClockCorner,
            @RequestParam(name = "showPeriodCorner", defaultValue = "false") boolean showPeriodCorner,
            @RequestParam(name = "showHonorRollLastInitialOnly", defaultValue = "false") boolean showHonorRollLastInitialOnly,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actorId = requireManageActor(ds);

        try {
            SchoolBrandingView saved = signageService.saveSchoolBranding(
                    ds,
                    actorId,
                    new SaveBrandingCommand(
                            schoolId,
                            primaryColor,
                            accentColor,
                            bgTheme,
                            logoText,
                            logoUrl,
                            tickerEnabled,
                            tickerText,
                            showClockCorner,
                            showPeriodCorner,
                            showHonorRollLastInitialOnly));
            redirect.addAttribute("schoolId", saved.schoolId());
            redirect.addAttribute("notice", "Saved branding kit for " + saved.schoolName() + ".");
        } catch (IllegalArgumentException ex) {
            redirect.addAttribute("schoolId", schoolId);
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/signage";
    }

    @PostMapping("/emergency")
    @NonStudentEndpoint(reason = "Activates an immediate emergency takeover banner across school or district TVs")
    public String activateEmergency(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam("alertLevel") String alertLevel,
            @RequestParam("headline") String headline,
            @RequestParam("instructions") String instructions,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actorId = requireManageActor(ds);

        try {
            EmergencyOverrideView active = signageService.activateEmergency(
                    ds, actorId, normalizeOptionalId(schoolId), alertLevel, headline, instructions);
            redirect.addAttribute("notice", "Emergency TV takeover active ("
                    + active.alertLevel().toUpperCase(Locale.ROOT) + ") for " + active.schoolName() + ".");
        } catch (IllegalArgumentException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/signage";
    }

    @PostMapping("/emergency/{id}/clear")
    @NonStudentEndpoint(reason = "Clears an active emergency TV takeover alert")
    public String clearEmergency(
            @PathVariable("id") long overrideId,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actorId = requireManageActor(ds);

        try {
            signageService.clearEmergency(ds, actorId, overrideId);
            redirect.addAttribute("notice", "Emergency TV override cleared. Hallway screens will resume normal decks.");
        } catch (IllegalArgumentException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/signage";
    }

    @PostMapping("/mdm-tokens")
    @NonStudentEndpoint(reason = "Issues a zero-touch MDM fleet enrollment token for unattended TV provisioning")
    public String issueMdmToken(
            @RequestParam("schoolId") long schoolId,
            @RequestParam(name = "deckId", required = false) Long deckId,
            @RequestParam("label") String label,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actorId = requireManageActor(ds);

        try {
            IssuedMdmToken issued = signageService.createMdmToken(
                    ds, actorId, schoolId, normalizeOptionalId(deckId), label);
            putSessionFlash(request, "signage.issuedMdmToken", issued.rawEnrollmentToken());
            putSessionFlash(request, "signage.issuedMdmLabel", issued.view().label());
            putSessionFlash(request, "signage.issuedMdmSchool", issued.view().schoolName());
            redirect.addAttribute("notice", "Issued MDM enrollment token \"" + issued.view().label()
                    + "\". Copy it now; the raw value is shown once.");
        } catch (IllegalArgumentException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/signage";
    }

    @PostMapping("/mdm-tokens/{id}/revoke")
    @NonStudentEndpoint(reason = "Revokes an MDM building enrollment token")
    public String revokeMdmToken(
            @PathVariable("id") long tokenId,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actorId = requireManageActor(ds);

        try {
            signageService.revokeMdmToken(ds, actorId, tokenId);
            redirect.addAttribute("notice", "MDM enrollment token revoked. New fleet devices can no longer use it.");
        } catch (IllegalArgumentException ex) {
            redirect.addAttribute("error", ex.getMessage());
        }
        return "redirect:/signage";
    }

    // ---- 2. 3-Pane Visual Slide Studio -----------------------------------------------------------------

    @GetMapping("/decks/{deckId}")
    @NonStudentEndpoint(reason = "Visual 3-pane Slide Studio editor for configuring hallway TV slides and FERPA-safe live widget previews")
    public String deckStudio(
            @PathVariable("deckId") long deckId,
            @RequestParam(name = "slideId", required = false) Long slideId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        requireManageActor(ds);

        SignageDeckDetail detail = signageService.getDeckDetail(ds, deckId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Slide deck not found."));

        List<SchoolOption> allSchools = schools.active(ds);
        long previewSchoolId = detail.deck().schoolId() != null
                ? detail.deck().schoolId()
                : (allSchools.isEmpty() ? 0L : allSchools.get(0).id());

        LocalDate today = LocalDate.now(DISTRICT_ZONE);
        LocalTime nowLocal = LocalTime.now(DISTRICT_ZONE);
        SchoolBrandingView branding = previewSchoolId > 0
                ? signageService.getSchoolBranding(ds, previewSchoolId)
                : SchoolBrandingView.defaultsFor(0L, tenant.displayName());
        LiveSignageWidgetsData liveData = signageService.loadLiveWidgets(ds, previewSchoolId, today, nowLocal, branding);

        Long activeSlideId = resolveActiveSlideId(detail.slides(), slideId);

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/signage/decks/" + deckId);
        model.addAttribute("detail", detail);
        model.addAttribute("branding", branding);
        model.addAttribute("activeSlideId", activeSlideId);
        model.addAttribute("todayIso", today.toString());
        model.addAttribute("deckJson", JSON.writeValueAsString(detail.deck()));
        model.addAttribute("slidesJson", JSON.writeValueAsString(detail.slides()));
        model.addAttribute("brandingJson", JSON.writeValueAsString(branding));
        model.addAttribute("liveDataJson", JSON.writeValueAsString(liveData));
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        return "signage/deck_studio";
    }

    @PostMapping("/decks/{deckId}/slides")
    @NonStudentEndpoint(reason = "Creates a new slide in a signage deck from a starter template")
    public ResponseEntity<?> createSlide(
            @PathVariable("deckId") long deckId,
            @RequestParam(name = "title", required = false) String title,
            @RequestParam(name = "layoutTemplate", defaultValue = "canvas") String layoutTemplate,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actorId = requireManageActor(ds);
        requireDeckExists(ds, deckId);

        try {
            SignageSlideView created = signageService.createSlide(ds, actorId, deckId, title, layoutTemplate);
            List<SignageSlideView> slides = signageService.listSlidesForDeck(ds, deckId);
            if (wantsJson(request)) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("ok", true);
                body.put("slide", created);
                body.put("slides", slides);
                return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
            }
            return seeOther("/signage/decks/" + deckId + "?slideId=" + created.id()
                    + "&notice=" + encodeParam("Added slide \"" + created.title() + "\"."));
        } catch (IllegalArgumentException ex) {
            return errorResponse(request, "/signage/decks/" + deckId, ex.getMessage());
        }
    }

    @PostMapping("/decks/{deckId}/slides/{slideId}/save")
    @NonStudentEndpoint(reason = "Saves slide metadata and 12x8 canvas element layout JSON")
    public ResponseEntity<?> saveSlide(
            @PathVariable("deckId") long deckId,
            @PathVariable("slideId") long slideId,
            @RequestParam("title") String title,
            @RequestParam(name = "layoutTemplate", required = false) String layoutTemplate,
            @RequestParam(name = "backgroundColor", required = false) String backgroundColor,
            @RequestParam(name = "textTheme", required = false) String textTheme,
            @RequestParam(name = "durationSeconds", defaultValue = "15") int durationSeconds,
            @RequestParam(name = "enabled", defaultValue = "false") boolean enabled,
            @RequestParam(name = "publishStartOn", required = false) String publishStartOnRaw,
            @RequestParam(name = "publishEndOn", required = false) String publishEndOnRaw,
            @RequestParam(name = "elementsJson", defaultValue = "[]") String elementsJson,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actorId = requireManageActor(ds);
        requireSlideInDeck(ds, deckId, slideId);

        try {
            LocalDate startOn = parseOptionalDate(publishStartOnRaw, "Publish start date");
            LocalDate endOn = parseOptionalDate(publishEndOnRaw, "Publish end date");
            if (startOn != null && endOn != null && endOn.isBefore(startOn)) {
                throw new IllegalArgumentException("Publish end date cannot be earlier than start date.");
            }
            SignageSlideView saved = signageService.saveSlide(
                    ds,
                    actorId,
                    new SaveSlideCommand(
                            slideId,
                            title,
                            layoutTemplate,
                            backgroundColor,
                            textTheme,
                            durationSeconds,
                            enabled,
                            startOn,
                            endOn,
                            elementsJson));
            List<SignageSlideView> slides = signageService.listSlidesForDeck(ds, deckId);
            if (wantsJson(request)) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("ok", true);
                body.put("slide", saved);
                body.put("slides", slides);
                return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
            }
            return seeOther("/signage/decks/" + deckId + "?slideId=" + saved.id()
                    + "&notice=" + encodeParam("Saved slide \"" + saved.title() + "\"."));
        } catch (IllegalArgumentException ex) {
            return errorResponse(request, "/signage/decks/" + deckId + "?slideId=" + slideId, ex.getMessage());
        }
    }

    @PostMapping("/decks/{deckId}/slides/{slideId}/duplicate")
    @NonStudentEndpoint(reason = "Duplicates an existing slide inside a signage deck")
    public ResponseEntity<?> duplicateSlide(
            @PathVariable("deckId") long deckId,
            @PathVariable("slideId") long slideId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actorId = requireManageActor(ds);
        requireSlideInDeck(ds, deckId, slideId);

        try {
            SignageSlideView copied = signageService.duplicateSlide(ds, actorId, slideId);
            List<SignageSlideView> slides = signageService.listSlidesForDeck(ds, deckId);
            if (wantsJson(request)) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("ok", true);
                body.put("slide", copied);
                body.put("slides", slides);
                return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
            }
            return seeOther("/signage/decks/" + deckId + "?slideId=" + copied.id()
                    + "&notice=" + encodeParam("Duplicated slide \"" + copied.title() + "\"."));
        } catch (IllegalArgumentException ex) {
            return errorResponse(request, "/signage/decks/" + deckId + "?slideId=" + slideId, ex.getMessage());
        }
    }

    @PostMapping("/decks/{deckId}/slides/{slideId}/delete")
    @NonStudentEndpoint(reason = "Deletes a slide from a signage deck")
    public ResponseEntity<?> deleteSlide(
            @PathVariable("deckId") long deckId,
            @PathVariable("slideId") long slideId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actorId = requireManageActor(ds);
        requireSlideInDeck(ds, deckId, slideId);

        try {
            signageService.deleteSlide(ds, actorId, slideId);
            List<SignageSlideView> slides = signageService.listSlidesForDeck(ds, deckId);
            if (wantsJson(request)) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("ok", true);
                body.put("deletedSlideId", slideId);
                body.put("slides", slides);
                return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
            }
            String target = slides.isEmpty()
                    ? "/signage/decks/" + deckId + "?notice=" + encodeParam("Slide deleted.")
                    : "/signage/decks/" + deckId + "?slideId=" + slides.get(0).id() + "&notice=" + encodeParam("Slide deleted.");
            return seeOther(target);
        } catch (IllegalArgumentException ex) {
            return errorResponse(request, "/signage/decks/" + deckId, ex.getMessage());
        }
    }

    @PostMapping("/decks/{deckId}/reorder")
    @NonStudentEndpoint(reason = "Reorders slides within a signage deck")
    public ResponseEntity<?> reorderSlides(
            @PathVariable("deckId") long deckId,
            @RequestParam("slideIds") String slideIdsCsv,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actorId = requireManageActor(ds);
        requireDeckExists(ds, deckId);

        try {
            List<Long> orderedIds = parseIdCsv(slideIdsCsv);
            signageService.reorderSlides(ds, actorId, deckId, orderedIds);
            List<SignageSlideView> slides = signageService.listSlidesForDeck(ds, deckId);
            if (wantsJson(request)) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("ok", true);
                body.put("slides", slides);
                return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
            }
            return seeOther("/signage/decks/" + deckId + "?notice=" + encodeParam("Slide order updated."));
        } catch (IllegalArgumentException ex) {
            return errorResponse(request, "/signage/decks/" + deckId, ex.getMessage());
        }
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private long requireManageActor(DataSource ds) {
        AuthUser user = TemplateSecurity.currentUser();
        if (user == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to manage TV signage.");
        }
        HomeReach reach = reachService.reachOf(ds, user.userId());
        if (!reach.hasPermission("campus.signage_manage")
                && !reach.hasPermission("district.kiosks_manage")
                && !reach.hasPermission("district.settings")) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "We can't open TV Signage Studio for your account. Ask a school or district admin for access.");
        }
        return user.userId();
    }

    private void requireDeckExists(DataSource ds, long deckId) {
        if (signageService.getDeckDetail(ds, deckId).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Slide deck not found.");
        }
    }

    private SignageSlideView requireSlideInDeck(DataSource ds, long deckId, long slideId) {
        Optional<SignageSlideView> opt = signageService.findSlide(ds, slideId);
        if (opt.isEmpty() || opt.get().deckId() != deckId) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Slide not found in this deck.");
        }
        return opt.get();
    }

    private static Long resolveBrandingSchoolId(List<SchoolOption> allSchools, Long requested) {
        if (allSchools == null || allSchools.isEmpty()) {
            return null;
        }
        if (requested != null) {
            for (SchoolOption option : allSchools) {
                if (option.id() == requested) {
                    return requested;
                }
            }
        }
        return allSchools.get(0).id();
    }

    private static Long resolveActiveSlideId(List<SignageSlideView> slides, Long requested) {
        if (slides == null || slides.isEmpty()) {
            return null;
        }
        if (requested != null) {
            for (SignageSlideView slide : slides) {
                if (slide.id() == requested) {
                    return requested;
                }
            }
        }
        return slides.get(0).id();
    }

    private static Long normalizeOptionalId(Long value) {
        return value != null && value > 0 ? value : null;
    }

    private static List<Long> parseIdCsv(String csv) {
        List<Long> out = new ArrayList<>();
        if (csv == null || csv.isBlank()) {
            return out;
        }
        for (String token : csv.split(",")) {
            String trimmed = token.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            try {
                long parsed = Long.parseLong(trimmed);
                if (parsed > 0 && !out.contains(parsed)) {
                    out.add(parsed);
                }
            } catch (NumberFormatException ignored) {
                // Skip non-numeric entries
            }
        }
        return out;
    }

    private static LocalDate parseOptionalDate(String raw, String fieldLabel) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException(fieldLabel + " must use YYYY-MM-DD format.");
        }
    }

    private static boolean wantsJson(HttpServletRequest request) {
        String accept = request.getHeader(HttpHeaders.ACCEPT);
        return accept != null && accept.toLowerCase(Locale.ROOT).contains(MediaType.APPLICATION_JSON_VALUE);
    }

    private static ResponseEntity<?> errorResponse(HttpServletRequest request, String redirectBase, String message) {
        if (wantsJson(request)) {
            return ResponseEntity.badRequest()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("ok", false, "error", message == null ? "Invalid request." : message));
        }
        String sep = redirectBase.contains("?") ? "&" : "?";
        return seeOther(redirectBase + sep + "error=" + encodeParam(message == null ? "Invalid request." : message));
    }

    private static ResponseEntity<Void> seeOther(String location) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
                .header(HttpHeaders.LOCATION, location)
                .build();
    }

    private static String encodeParam(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String resolvePublicOrigin(HttpServletRequest request) {
        String scheme = request.getScheme();
        String host = request.getServerName();
        int port = request.getServerPort();
        boolean isDefault = ("https".equalsIgnoreCase(scheme) && port == 443)
                || ("http".equalsIgnoreCase(scheme) && port == 80)
                || port <= 0;
        return isDefault ? (scheme + "://" + host) : (scheme + "://" + host + ":" + port);
    }

    private static void putSessionFlash(HttpServletRequest request, String key, String value) {
        if (request == null || value == null || value.isBlank()) {
            return;
        }
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.setAttribute(key, value);
        }
    }

    private static String takeSessionFlash(HttpServletRequest request, String key) {
        if (request == null) {
            return null;
        }
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        Object val = session.getAttribute(key);
        if (val != null) {
            session.removeAttribute(key);
            return val.toString();
        }
        return null;
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.addHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }
}
