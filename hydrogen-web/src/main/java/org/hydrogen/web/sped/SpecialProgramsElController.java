package org.hydrogen.web.sped;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedDistrictSettings;
import org.hydrogen.domain.sped.SpecialProgramsMultiService;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.AdvanceFlepMonitoringCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.ElDashboardSummary;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.RecordWidaScoresCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.StudentElProfile;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.TitleIiiNoticeView;
import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.UpsertElProfileCommand;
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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;

/**
 * Web controller for Phase 3 English Learners (Home Language Survey, WIDA ACCESS exact {@link BigDecimal}
 * scores, 4-year FLEP monitoring progression, and multilingual Title III parent notification print sheets).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "managed_el_profile")
public class SpecialProgramsElController {

    private final SpedWeb web;
    private final SpedAccessService accessService;
    private final SpedDistrictSettingsService settingsService;
    private final SpecialProgramsMultiService multiService;

    public SpecialProgramsElController(
            SpedWeb web,
            SpedAccessService accessService,
            SpedDistrictSettingsService settingsService,
            SpecialProgramsMultiService multiService) {
        this.web = Objects.requireNonNull(web, "web");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.settingsService = Objects.requireNonNull(settingsService, "settingsService");
        this.multiService = Objects.requireNonNull(multiService, "multiService");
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

    @GetMapping("/special-programs/el")
    @AuditsStudentAccess(action = "managed_el_profile")
    public ModelAndView elIndex(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "status", required = false, defaultValue = "all") String status,
            @RequestParam(name = "studentId", required = false) Long studentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();

        if (!accessService.isModuleEnabled(ds)) {
            throw new SpedAccessDeniedException("Special Programs module is disabled for this district");
        }
        SpedWeb.PermissionSchoolScope scope = SpedWeb.resolvePermissionSchoolScope(
                ds, actor, List.of(SpecialProgramsMultiService.PERM_EL_MANAGE));
        if (!scope.hasAccess()) {
            throw new SpedAccessDeniedException(
                    "User " + actor + " lacks " + SpecialProgramsMultiService.PERM_EL_MANAGE + " permission");
        }

        SpedDistrictSettings settings = settingsService.getSettings(ds);
        boolean elEnabled = settings.elProgramEnabled();
        String cleanStatus = (status == null || status.isBlank()) ? "all" : status.trim().toLowerCase(Locale.ROOT);

        ElDashboardSummary summary;
        StudentElProfile selectedProfile = null;
        if (elEnabled) {
            summary = multiService.getElDashboard(ds, actor, schoolId, cleanStatus);
            if (studentId != null && studentId > 0) {
                selectedProfile = multiService.getElProfileForStudent(ds, actor, studentId).orElse(null);
            }
        } else {
            summary = new ElDashboardSummary(0, 0, 0, 0, 0, 0, 0, List.of());
        }

        LocalDate today = LocalDate.now();
        int currentWidaYear = today.getYear();
        int overdueAnnualReviewCount = 0;
        for (StudentElProfile p : summary.profiles()) {
            boolean missingCurrentWida = p.isActiveEl()
                    && (p.latestWidaYear() == null || p.latestWidaYear() < currentWidaYear);
            boolean flepPastEnd = p.isFlepMonitoring()
                    && p.flepMonitoringEndsOn() != null
                    && p.flepMonitoringEndsOn().isBefore(today);
            if (missingCurrentWida || flepPastEnd) {
                overdueAnnualReviewCount++;
            }
        }

        boolean selectedFlepOverdue = selectedProfile != null
                && selectedProfile.isFlepMonitoring()
                && selectedProfile.flepMonitoringEndsOn() != null
                && selectedProfile.flepMonitoringEndsOn().isBefore(today);

        List<SpedWeb.SchoolOption> schools = SpedWeb.listSchools(ds, scope);
        List<SpedWeb.StudentOption> students = elEnabled ? SpedWeb.listActiveStudents(ds, scope) : List.of();
        SpedWeb.StudentOption selectedStudent = null;
        if (studentId != null && studentId > 0) {
            for (SpedWeb.StudentOption opt : students) {
                if (opt.id() == studentId) {
                    selectedStudent = opt;
                    break;
                }
            }
        }

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/special-programs/el");
        model.put("elEnabled", elEnabled);
        model.put("summary", summary);
        model.put("overdueAnnualReviewCount", overdueAnnualReviewCount);
        model.put("currentWidaYear", currentWidaYear);
        model.put("selectedProfile", selectedProfile);
        model.put("selectedStudent", selectedStudent);
        model.put("selectedFlepOverdue", selectedFlepOverdue);
        model.put("schools", schools);
        model.put("showSchoolFilter", scope.districtWide() || schools.size() > 1);
        model.put("schoolIdFilter", schoolId);
        model.put("statusFilter", cleanStatus);
        model.put("students", students);
        model.put("today", today.toString());
        SpedWeb.putPivotFlags(model, web.pivotFlags(accessService, actor));
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.EL));
        return web.page("sped/el_index", model);
    }

    @PostMapping("/special-programs/el/intake")
    @AuditsStudentAccess(action = "managed_el_profile")
    public ModelAndView intakeElProfile(
            @RequestParam(name = "studentId") long studentId,
            @RequestParam(name = "schoolId", required = false) String schoolId,
            @RequestParam(name = "homeLanguageCode") String homeLanguageCode,
            @RequestParam(name = "primaryLanguageCode") String primaryLanguageCode,
            @RequestParam(name = "hlsCompletedOn", required = false) String hlsCompletedOn,
            @RequestParam(name = "elStatus", required = false, defaultValue = "active_el") String elStatus,
            @RequestParam(name = "entryDate", required = false) String entryDate,
            @RequestParam(name = "exitDate", required = false) String exitDate,
            @RequestParam(name = "flepMonitoringYear", required = false) String flepMonitoringYear,
            @RequestParam(name = "flepMonitoringEndsOn", required = false) String flepMonitoringEndsOn,
            @RequestParam(name = "latestWidaYear", required = false) String latestWidaYear,
            @RequestParam(name = "widaCompositeScore", required = false) String widaCompositeScore,
            @RequestParam(name = "widaListeningScore", required = false) String widaListeningScore,
            @RequestParam(name = "widaSpeakingScore", required = false) String widaSpeakingScore,
            @RequestParam(name = "widaReadingScore", required = false) String widaReadingScore,
            @RequestParam(name = "widaWritingScore", required = false) String widaWritingScore,
            @RequestParam(name = "titleIiiProgramCode", required = false) String titleIiiProgramCode,
            @RequestParam(name = "parentWaivedElServices", required = false) String parentWaivedElServices,
            @RequestParam(name = "lastTitleIiiNoticeOn", required = false) String lastTitleIiiNoticeOn,
            @RequestParam(name = "linkedElPlanId", required = false) String linkedElPlanId,
            HttpServletRequest request,
            HttpServletResponse response) {
        return upsertElProfile(
                studentId,
                schoolId,
                homeLanguageCode,
                primaryLanguageCode,
                hlsCompletedOn,
                elStatus,
                entryDate,
                exitDate,
                flepMonitoringYear,
                flepMonitoringEndsOn,
                latestWidaYear,
                widaCompositeScore,
                widaListeningScore,
                widaSpeakingScore,
                widaReadingScore,
                widaWritingScore,
                titleIiiProgramCode,
                parentWaivedElServices,
                lastTitleIiiNoticeOn,
                linkedElPlanId,
                request,
                response);
    }

    @PostMapping("/students/{studentId}/special-programs/el")
    @AuditsStudentAccess(action = "managed_el_profile")
    public ModelAndView upsertElProfile(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "schoolId", required = false) String schoolId,
            @RequestParam(name = "homeLanguageCode") String homeLanguageCode,
            @RequestParam(name = "primaryLanguageCode") String primaryLanguageCode,
            @RequestParam(name = "hlsCompletedOn", required = false) String hlsCompletedOn,
            @RequestParam(name = "elStatus", required = false, defaultValue = "active_el") String elStatus,
            @RequestParam(name = "entryDate", required = false) String entryDate,
            @RequestParam(name = "exitDate", required = false) String exitDate,
            @RequestParam(name = "flepMonitoringYear", required = false) String flepMonitoringYear,
            @RequestParam(name = "flepMonitoringEndsOn", required = false) String flepMonitoringEndsOn,
            @RequestParam(name = "latestWidaYear", required = false) String latestWidaYear,
            @RequestParam(name = "widaCompositeScore", required = false) String widaCompositeScore,
            @RequestParam(name = "widaListeningScore", required = false) String widaListeningScore,
            @RequestParam(name = "widaSpeakingScore", required = false) String widaSpeakingScore,
            @RequestParam(name = "widaReadingScore", required = false) String widaReadingScore,
            @RequestParam(name = "widaWritingScore", required = false) String widaWritingScore,
            @RequestParam(name = "titleIiiProgramCode", required = false) String titleIiiProgramCode,
            @RequestParam(name = "parentWaivedElServices", required = false) String parentWaivedElServices,
            @RequestParam(name = "lastTitleIiiNoticeOn", required = false) String lastTitleIiiNoticeOn,
            @RequestParam(name = "linkedElPlanId", required = false) String linkedElPlanId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();

        Integer parsedWidaYear = SpedWeb.parseIntegerOrNull(latestWidaYear);
        BigDecimal parsedComposite = SpedWeb.parseBigDecimalOrNull(widaCompositeScore);
        BigDecimal parsedListening = SpedWeb.parseBigDecimalOrNull(widaListeningScore);
        BigDecimal parsedSpeaking = SpedWeb.parseBigDecimalOrNull(widaSpeakingScore);
        BigDecimal parsedReading = SpedWeb.parseBigDecimalOrNull(widaReadingScore);
        BigDecimal parsedWriting = SpedWeb.parseBigDecimalOrNull(widaWritingScore);

        boolean widaOmitted = latestWidaYear == null
                && widaCompositeScore == null
                && widaListeningScore == null
                && widaSpeakingScore == null
                && widaReadingScore == null
                && widaWritingScore == null;
        if (widaOmitted && studentId > 0) {
            Optional<StudentElProfile> existing = multiService.getElProfileForStudent(ds, actor, studentId);
            if (existing.isPresent()) {
                StudentElProfile cur = existing.get();
                parsedWidaYear = cur.latestWidaYear();
                parsedComposite = cur.widaCompositeScore();
                parsedListening = cur.widaListeningScore();
                parsedSpeaking = cur.widaSpeakingScore();
                parsedReading = cur.widaReadingScore();
                parsedWriting = cur.widaWritingScore();
            }
        }

        multiService.upsertElProfile(
                ds,
                actor,
                new UpsertElProfileCommand(
                        studentId,
                        SpedWeb.parseLongOrNull(schoolId),
                        homeLanguageCode,
                        primaryLanguageCode,
                        SpedWeb.parseDateOrNull(hlsCompletedOn),
                        elStatus,
                        SpedWeb.parseDateOrNull(entryDate),
                        SpedWeb.parseDateOrNull(exitDate),
                        SpedWeb.parseIntegerOrNull(flepMonitoringYear),
                        SpedWeb.parseDateOrNull(flepMonitoringEndsOn),
                        parsedWidaYear,
                        parsedComposite,
                        parsedListening,
                        parsedSpeaking,
                        parsedReading,
                        parsedWriting,
                        SpedWeb.clean(titleIiiProgramCode),
                        SpedWeb.ticked(parentWaivedElServices),
                        SpedWeb.parseDateOrNull(lastTitleIiiNoticeOn),
                        SpedWeb.parseLongOrNull(linkedElPlanId)));

        SpedWeb.flashNotice(request, SpedWeb.NoticePage.EL, "English Learner profile saved.");
        return web.redirect("/special-programs/el?studentId=" + studentId);
    }

    @PostMapping("/students/{studentId}/special-programs/el/wida")
    @AuditsStudentAccess(action = "managed_el_profile")
    public ModelAndView recordWidaScores(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "widaYear") String widaYear,
            @RequestParam(name = "compositeScore") String compositeScore,
            @RequestParam(name = "listeningScore", required = false) String listeningScore,
            @RequestParam(name = "speakingScore", required = false) String speakingScore,
            @RequestParam(name = "readingScore", required = false) String readingScore,
            @RequestParam(name = "writingScore", required = false) String writingScore,
            @RequestParam(name = "titleIiiNoticeDate", required = false) String titleIiiNoticeDate,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);

        Integer parsedYear = SpedWeb.parseIntegerOrNull(widaYear);
        if (parsedYear == null) {
            throw new SpedValidationException("widaYear is required");
        }
        BigDecimal parsedComposite = SpedWeb.parseBigDecimalOrNull(compositeScore);
        if (parsedComposite == null) {
            throw new SpedValidationException("compositeScore is required");
        }

        multiService.recordWidaScores(
                web.ds(),
                actor,
                studentId,
                new RecordWidaScoresCommand(
                        parsedYear,
                        parsedComposite,
                        SpedWeb.parseBigDecimalOrNull(listeningScore),
                        SpedWeb.parseBigDecimalOrNull(speakingScore),
                        SpedWeb.parseBigDecimalOrNull(readingScore),
                        SpedWeb.parseBigDecimalOrNull(writingScore),
                        SpedWeb.parseDateOrNull(titleIiiNoticeDate)));

        SpedWeb.flashNotice(request, SpedWeb.NoticePage.EL, "WIDA ACCESS scores recorded.");
        return web.redirect("/special-programs/el?studentId=" + studentId);
    }

    @PostMapping("/students/{studentId}/special-programs/el/flep/advance")
    @AuditsStudentAccess(action = "managed_el_profile")
    public ModelAndView advanceFlep(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "exitDate", required = false) String exitDate,
            @RequestParam(name = "targetMonitoringYear", required = false) String targetMonitoringYear,
            @RequestParam(name = "monitoringEndsOn", required = false) String monitoringEndsOn,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        multiService.advanceFlepMonitoring(
                web.ds(),
                actor,
                studentId,
                new AdvanceFlepMonitoringCommand(
                        SpedWeb.parseDateOrNull(exitDate),
                        SpedWeb.parseIntegerOrNull(targetMonitoringYear),
                        SpedWeb.parseDateOrNull(monitoringEndsOn)));

        SpedWeb.flashNotice(request, SpedWeb.NoticePage.EL, "FLEP monitoring progression updated.");
        return web.redirect("/special-programs/el?studentId=" + studentId);
    }

    @PostMapping("/students/{studentId}/special-programs/el/title-iii-notice/delivered")
    @AuditsStudentAccess(action = "managed_el_profile")
    public ModelAndView recordTitleIiiDelivered(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "noticeDate", required = false) String noticeDate,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        multiService.recordTitleIiiNoticeDelivered(
                web.ds(), actor, studentId, SpedWeb.parseDateOrNull(noticeDate));

        SpedWeb.flashNotice(request, SpedWeb.NoticePage.EL, "Title III parent notice delivery recorded.");
        return web.redirect("/special-programs/el?studentId=" + studentId);
    }

    @GetMapping("/students/{studentId}/special-programs/el/title-iii-notice/print")
    @AuditsStudentAccess(action = "viewed_title_iii_notice")
    public ModelAndView printTitleIiiNotice(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "lang", required = false, defaultValue = "en") String lang,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        TitleIiiNoticeView view = multiService.buildTitleIiiNoticeView(
                web.ds(), web.tenant().displayName(), actor, studentId, lang);

        Map<String, Object> model = SpedWeb.model();
        model.put("view", view);
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("backHref", "/special-programs/el?studentId=" + studentId);
        return web.page("sped/title_iii_print", model);
    }
}
