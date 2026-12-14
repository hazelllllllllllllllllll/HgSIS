package org.hydrogen.web.sped;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedDistrictSettings;
import org.hydrogen.domain.sped.SpecialProgramsModels.UpdateSpedDistrictSettingsCommand;
import org.hydrogen.domain.sped.SpedAccessDeniedException;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.domain.sped.SpedDistrictSettingsService;
import org.hydrogen.domain.sped.SpedNotFoundException;
import org.hydrogen.domain.sped.SpedValidationException;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;

/** Web controller for singleton Special Programs district compliance settings ({@code /sped/settings}). */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "managed_sped_settings")
public class SpedSettingsController {

    private final SpedWeb web;
    private final SpedAccessService accessService;
    private final SpedDistrictSettingsService settingsService;

    public SpedSettingsController(
            SpedWeb web,
            SpedAccessService accessService,
            SpedDistrictSettingsService settingsService) {
        this.web = Objects.requireNonNull(web, "web");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.settingsService = Objects.requireNonNull(settingsService, "settingsService");
    }

    @ExceptionHandler(SpedAccessDeniedException.class)
    public ResponseEntity<Void> handleDenied(SpedAccessDeniedException ex, HttpServletResponse response) {
        web.noStore(response);
        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }

    @ExceptionHandler(SpedNotFoundException.class)
    public ResponseEntity<Void> handleNotFound(SpedNotFoundException ex, HttpServletResponse response) {
        web.noStore(response);
        return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
    }

    @ExceptionHandler(SpedValidationException.class)
    public ResponseEntity<Void> handleValidation(SpedValidationException ex, HttpServletResponse response) {
        web.noStore(response);
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).build();
    }

    @GetMapping("/sped/settings")
    @AuditsStudentAccess(action = "managed_sped_settings")
    public ModelAndView showSettings(HttpServletRequest request, HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        SpedDistrictSettings settings = settingsService.getSettingsForAdmin(web.ds(), actor);

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/sped/settings");
        model.put("settings", settings);
        model.put("disabilityCategories", settingsService.compliancePack().disabilityCategories());
        model.put("lreSettings", settingsService.compliancePack().lreSettings());
        SpedWeb.putPivotFlags(model, web.pivotFlags(accessService, actor));
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.SETTINGS));
        return web.page("sped/settings", model);
    }

    @PostMapping("/sped/settings")
    @AuditsStudentAccess(action = "managed_sped_settings")
    public ModelAndView saveSettings(
            @RequestParam(name = "referralResponseSchoolDays", defaultValue = "10") String referralResponseSchoolDays,
            @RequestParam(name = "evalConsentSchoolDays", defaultValue = "30") String evalConsentSchoolDays,
            @RequestParam(name = "evalFederalCalendarDays", defaultValue = "60") String evalFederalCalendarDays,
            @RequestParam(name = "annualReviewWarnDays", defaultValue = "30") String annualReviewWarnDays,
            @RequestParam(name = "annualReviewEarlyWarnDays", defaultValue = "60") String annualReviewEarlyWarnDays,
            @RequestParam(name = "triennialWarnDays", defaultValue = "90") String triennialWarnDays,
            @RequestParam(name = "mdrApproachingRemovalDays", defaultValue = "7.00") String mdrApproachingRemovalDays,
            @RequestParam(name = "mdrTriggerRemovalDays", defaultValue = "10.00") String mdrTriggerRemovalDays,
            @RequestParam(name = "transitionMinAge", defaultValue = "16") String transitionMinAge,
            @RequestParam(name = "allowPortalEsignature", required = false) String allowPortalEsignature,
            @RequestParam(name = "medicaidSbsEnabled", required = false) String medicaidSbsEnabled,
            @RequestParam(name = "districtMedicaidNpi", required = false) String districtMedicaidNpi,
            @RequestParam(name = "districtIsdCode", required = false) String districtIsdCode,
            @RequestParam(name = "elProgramEnabled", required = false) String elProgramEnabled,
            @RequestParam(name = "stabilityLiaisonEnabled", required = false) String stabilityLiaisonEnabled,
            @RequestParam(name = "giftedTitleIEnabled", required = false) String giftedTitleIEnabled,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);

        BigDecimal approaching = SpedWeb.parseBigDecimalOrNull(mdrApproachingRemovalDays);
        BigDecimal trigger = SpedWeb.parseBigDecimalOrNull(mdrTriggerRemovalDays);
        if (approaching == null || trigger == null) {
            throw new SpedValidationException("MDR removal day thresholds must be valid decimal numbers");
        }

        settingsService.updateSettings(
                web.ds(),
                actor,
                new UpdateSpedDistrictSettingsCommand(
                        SpedWeb.parseIntOrDefault(referralResponseSchoolDays, 10),
                        SpedWeb.parseIntOrDefault(evalConsentSchoolDays, 30),
                        SpedWeb.parseIntOrDefault(evalFederalCalendarDays, 60),
                        SpedWeb.parseIntOrDefault(annualReviewWarnDays, 30),
                        SpedWeb.parseIntOrDefault(annualReviewEarlyWarnDays, 60),
                        SpedWeb.parseIntOrDefault(triennialWarnDays, 90),
                        approaching,
                        trigger,
                        SpedWeb.parseIntOrDefault(transitionMinAge, 16),
                        SpedWeb.ticked(allowPortalEsignature),
                        SpedWeb.ticked(medicaidSbsEnabled),
                        SpedWeb.clean(districtMedicaidNpi),
                        SpedWeb.clean(districtIsdCode),
                        SpedWeb.ticked(elProgramEnabled),
                        SpedWeb.ticked(stabilityLiaisonEnabled),
                        SpedWeb.ticked(giftedTitleIEnabled)));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.SETTINGS, "Special Programs district settings saved.");
        return web.redirect("/sped/settings");
    }
}
