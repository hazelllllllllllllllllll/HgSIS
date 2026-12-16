package org.hydrogen.web.transcripts;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.db.lock.AppLockService.LockNotAcquiredException;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.domain.grading.transcript.AmendEntryCommand;
import org.hydrogen.domain.grading.transcript.GradingPeriodPostingRow;
import org.hydrogen.domain.grading.transcript.PostingResult;
import org.hydrogen.domain.grading.transcript.TermMarkPostingRow;
import org.hydrogen.domain.grading.transcript.TranscriptAccessDeniedException;
import org.hydrogen.domain.grading.transcript.TranscriptAccessService;
import org.hydrogen.domain.grading.transcript.TranscriptAmendmentService;
import org.hydrogen.domain.grading.transcript.TranscriptNotFoundException;
import org.hydrogen.domain.grading.transcript.TranscriptPdfService;
import org.hydrogen.domain.grading.transcript.TranscriptPostingService;
import org.hydrogen.domain.grading.transcript.TranscriptRenderException;
import org.hydrogen.domain.grading.transcript.TranscriptSummary;
import org.hydrogen.domain.grading.transcript.TranscriptSummaryService;
import org.hydrogen.domain.grading.transcript.TranscriptValidationException;
import org.hydrogen.domain.roles.SchoolRef;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.students.StudentFrame;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;

/**
 * Student Transcript, Append-Only Amendment, Official/Unofficial Transcript PDF, Term Report Card PDF,
 * and Registrar Term-Mark Posting / Controlled Unlock web endpoints.
 *
 * <p>Every student-data endpoint enforces strict home-school scope ({@link TranscriptAccessService}),
 * carries {@link AuditsStudentAccess}, and emits {@code Cache-Control: private, no-store} + {@code Vary: Cookie}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "viewed_student_transcript")
public class StudentTranscriptsController {

    private static final String BUSY_MESSAGE =
            "Another change to this student's transcript is in progress. Try again in a moment.";

    private final TranscriptWeb web;
    private final StudentService students;
    private final TranscriptAccessService access;
    private final TranscriptSummaryService summaryService;
    private final TranscriptAmendmentService amendmentService;
    private final TranscriptPostingService postingService;
    private final TranscriptPdfService pdfService;

    public StudentTranscriptsController(
            TranscriptWeb web,
            StudentService students,
            TranscriptAccessService access,
            TranscriptSummaryService summaryService,
            TranscriptAmendmentService amendmentService,
            TranscriptPostingService postingService,
            TranscriptPdfService pdfService) {
        this.web = web;
        this.students = students;
        this.access = access;
        this.summaryService = summaryService;
        this.amendmentService = amendmentService;
        this.postingService = postingService;
        this.pdfService = pdfService;
    }

    // ---- Student Transcript Tab ---------------------------------------------------------------------

    @GetMapping("/students/{studentId}/transcript")
    @AuditsStudentAccess(action = "viewed_student_transcript")
    public ModelAndView showStudentTranscript(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "q", defaultValue = "") String q,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = TranscriptWeb.actor(request);
        DataSource ds = web.ds();
        if (!access.canViewStudentTranscript(ds, actor, studentId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        Student student = students.find(ds, studentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));

        String notice = TranscriptWeb.takeNotice(request, TranscriptWeb.NoticePage.STUDENT);
        return web.page("transcripts/student_tab", buildStudentModel(ds, actor, student, q, request, notice, null, null));
    }

    // ---- Append-Only Amendment POST -----------------------------------------------------------------

    @PostMapping("/students/{studentId}/transcript/entries/{entryId}/amend")
    @AuditsStudentAccess(action = "amended_transcript_entry")
    public ModelAndView amendEntry(
            @PathVariable("studentId") long studentId,
            @PathVariable("entryId") long entryId,
            @RequestParam(name = "q", defaultValue = "") String q,
            @RequestParam(name = "letterGrade", required = false) String letterGrade,
            @RequestParam(name = "percentage", required = false) String percentage,
            @RequestParam(name = "creditsAttempted", required = false) String creditsAttempted,
            @RequestParam(name = "creditsEarned", required = false) String creditsEarned,
            @RequestParam(name = "courseLevel", required = false) String courseLevel,
            @RequestParam(name = "subjectArea", required = false) String subjectArea,
            @RequestParam(name = "reason", required = false) String reason,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = TranscriptWeb.actor(request);
        DataSource ds = web.ds();
        if (!access.canAmendStudentTranscript(ds, actor, studentId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        Student student = students.find(ds, studentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));

        try {
            BigDecimal parsedPct = TranscriptWeb.parseDecimalOrNull(percentage);
            BigDecimal parsedAttempted = TranscriptWeb.parseDecimalOrNull(creditsAttempted);
            BigDecimal parsedEarned = TranscriptWeb.parseDecimalOrNull(creditsEarned);
            AmendEntryCommand cmd = new AmendEntryCommand(
                    TranscriptWeb.clean(letterGrade),
                    parsedPct,
                    parsedAttempted,
                    parsedEarned,
                    TranscriptWeb.clean(courseLevel),
                    TranscriptWeb.clean(subjectArea),
                    null,
                    null,
                    null,
                    null,
                    null,
                    reason);
            TranscriptAmendmentService.AmendmentOutcome outcome =
                    amendmentService.amendEntry(ds, actor, studentId, entryId, cmd);
            TranscriptWeb.flashNotice(
                    request,
                    TranscriptWeb.NoticePage.STUDENT,
                    "Amended " + outcome.courseCode() + " (" + outcome.previousLetterGrade()
                            + " -> " + outcome.newLetterGrade() + ").");
            return web.redirect("/students/" + studentId + "/transcript" + StudentFrame.encodeQSuffix(q));
        } catch (TranscriptNotFoundException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        } catch (TranscriptAccessDeniedException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage());
        } catch (LockNotAcquiredException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, BUSY_MESSAGE);
        } catch (TranscriptValidationException | IllegalArgumentException e) {
            return web.refused(
                    "transcripts/student_tab",
                    buildStudentModel(ds, actor, student, q, request, null, e.getMessage(), entryId));
        }
    }

    // ---- Official / Unofficial Transcript PDF -------------------------------------------------------

    @GetMapping("/students/{studentId}/transcript/pdf")
    @AuditsStudentAccess(action = "downloaded_transcript_pdf")
    public ResponseEntity<byte[]> transcriptPdf(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "official", required = false) Boolean officialParam,
            @RequestParam(name = "unofficial", required = false) String unofficialParam,
            HttpServletRequest request) {
        long actor = TranscriptWeb.actor(request);
        DataSource ds = web.ds();
        if (!access.canViewStudentTranscript(ds, actor, studentId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        boolean canOfficial = access.canDownloadOfficialTranscript(ds, actor, studentId);
        boolean unofficialRequested = "1".equals(unofficialParam) || "true".equalsIgnoreCase(unofficialParam);

        boolean official;
        if (officialParam != null) {
            if (officialParam && !canOfficial) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Official transcript requires edit permission.");
            }
            official = officialParam;
        } else {
            official = canOfficial && !unofficialRequested;
        }

        Student student = students.find(ds, studentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));

        String registrarName = resolveActorDisplayName(ds, actor);
        try {
            byte[] pdfBytes = pdfService.renderTranscriptPdf(
                    ds, studentId, official, registrarName, LocalDate.now(TranscriptPdfService.DISTRICT_ZONE));
            String filename = "transcript-" + TranscriptWeb.safeFilenamePart(student.sisId(), studentId) + ".pdf";
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_PDF)
                    .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + filename + "\"")
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .body(pdfBytes);
        } catch (TranscriptNotFoundException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        } catch (TranscriptRenderException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
        }
    }

    // ---- Term Report Card PDF -----------------------------------------------------------------------

    @GetMapping("/students/{studentId}/report-card/pdf")
    @AuditsStudentAccess(action = "downloaded_report_card_pdf")
    public ResponseEntity<byte[]> reportCardPdf(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "gradingPeriodId", required = false) Long gradingPeriodId,
            HttpServletRequest request) {
        long actor = TranscriptWeb.actor(request);
        DataSource ds = web.ds();
        if (!access.canViewStudentTranscript(ds, actor, studentId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        Student student = students.find(ds, studentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));

        try {
            byte[] pdfBytes = pdfService.renderReportCardPdf(
                    ds, studentId, gradingPeriodId, LocalDate.now(TranscriptPdfService.DISTRICT_ZONE));
            String filename = "report-card-" + TranscriptWeb.safeFilenamePart(student.sisId(), studentId) + ".pdf";
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_PDF)
                    .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + filename + "\"")
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .body(pdfBytes);
        } catch (TranscriptNotFoundException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        } catch (TranscriptRenderException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
        }
    }

    // ---- Registrar Term-Marks Posting & Controlled Unlock -------------------------------------------

    @GetMapping("/transcripts/posting")
    @AuditsStudentAccess(action = "viewed_transcript_posting")
    public ModelAndView postingDesk(
            @RequestParam(name = "schoolId", required = false) String schoolIdParam,
            @RequestParam(name = "gradingPeriodId", required = false) String gradingPeriodIdParam,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = TranscriptWeb.actor(request);
        DataSource ds = web.ds();
        if (!access.canViewPostingDesk(ds, actor)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        Long requestedSchool = TranscriptWeb.parseLongOrNull(schoolIdParam);
        if (requestedSchool != null && !access.postingViewScope(ds, actor).covers(requestedSchool)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        Long gradingPeriodId = TranscriptWeb.parseLongOrNull(gradingPeriodIdParam);
        String notice = TranscriptWeb.takeNotice(request, TranscriptWeb.NoticePage.POSTING);

        return web.page(
                "transcripts/posting",
                buildPostingModel(ds, actor, requestedSchool, gradingPeriodId, request, notice, null));
    }

    @PostMapping("/transcripts/posting")
    @AuditsStudentAccess(action = "posted_or_unlocked_term_marks")
    public ModelAndView submitPostingAction(
            @RequestParam(name = "action", defaultValue = "post") String action,
            @RequestParam(name = "schoolId", required = false) String schoolIdParam,
            @RequestParam(name = "gradingPeriodId", required = false) String gradingPeriodIdParam,
            @RequestParam(name = "termMarkId", required = false) String termMarkIdParam,
            @RequestParam(name = "reason", required = false) String reason,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = TranscriptWeb.actor(request);
        DataSource ds = web.ds();

        // Authorize before parsing, looking anything up or validating the reason, so a caller with no
        // posting rights always gets 403 and never a 404 or 422 that would reveal what exists.
        if (!access.postingWriteScope(ds, actor).hasAny()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        Long schoolId = TranscriptWeb.parseLongOrNull(schoolIdParam);
        if (schoolId != null && !access.canPostOrUnlockAtSchool(ds, actor, schoolId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        Long gradingPeriodId = TranscriptWeb.parseLongOrNull(gradingPeriodIdParam);
        Long termMarkId = TranscriptWeb.parseLongOrNull(termMarkIdParam);
        String normalizedAction = action == null ? "post" : action.trim().toLowerCase(Locale.ROOT);

        try {
            if ("unlock".equals(normalizedAction) && termMarkId != null) {
                var result = postingService.unlockTermMark(ds, actor, termMarkId, reason);
                TranscriptWeb.flashNotice(
                        request,
                        TranscriptWeb.NoticePage.POSTING,
                        "Unlocked term mark #" + result.termMarkId() + " back to draft.");
                return web.redirect(postingRedirectPath(result.schoolId(), result.gradingPeriodId()));
            }
            if ("unlock_period".equals(normalizedAction)) {
                if (schoolId == null || gradingPeriodId == null) {
                    throw new TranscriptValidationException("School and grading period are required to unlock.");
                }
                int unlockedCount = postingService.unlockGradingPeriod(ds, actor, schoolId, gradingPeriodId, reason);
                TranscriptWeb.flashNotice(
                        request,
                        TranscriptWeb.NoticePage.POSTING,
                        "Unlocked grading period (" + unlockedCount + " posted term mark(s) returned to draft).");
                return web.redirect(postingRedirectPath(schoolId, gradingPeriodId));
            }
            if ("post".equals(normalizedAction)) {
                if (schoolId == null || gradingPeriodId == null) {
                    throw new TranscriptValidationException("School and grading period are required to post term marks.");
                }
                PostingResult posted = postingService.postTermMarks(ds, actor, schoolId, gradingPeriodId);
                TranscriptWeb.flashNotice(
                        request,
                        TranscriptWeb.NoticePage.POSTING,
                        "Posted " + posted.totalWritten() + " transcript entry(ies) ("
                                + posted.postedCount() + " new, " + posted.updatedCount() + " updated, "
                                + posted.skippedAmendedCount() + " amended preserved).");
                return web.redirect(postingRedirectPath(schoolId, gradingPeriodId));
            }
            throw new TranscriptValidationException("Unsupported posting action: " + action);
        } catch (TranscriptAccessDeniedException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage());
        } catch (TranscriptNotFoundException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        } catch (LockNotAcquiredException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, BUSY_MESSAGE);
        } catch (TranscriptValidationException e) {
            return web.refused(
                    "transcripts/posting",
                    buildPostingModel(ds, actor, schoolId, gradingPeriodId, request, null, e.getMessage()));
        }
    }

    // ---- Model builders -----------------------------------------------------------------------------

    private Map<String, Object> buildStudentModel(
            DataSource ds,
            long actor,
            Student student,
            String q,
            HttpServletRequest request,
            String notice,
            String error,
            Long failedAmendEntryId) {
        TranscriptSummary summary = summaryService.summarize(ds, student.id());
        boolean canAmend = access.canAmendStudentTranscript(ds, actor, student.id());
        boolean canDownloadOfficial = access.canDownloadOfficialTranscript(ds, actor, student.id());
        boolean canViewPosting = access.canViewPostingDesk(ds, actor);
        String qSuffix = StudentFrame.encodeQSuffix(q);

        Map<String, Object> model = TranscriptWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/students/" + student.id() + "/transcript" + qSuffix);
        model.put("student", student);
        model.put("summary", summary);
        model.put("canAmend", canAmend);
        model.put("canDownloadOfficial", canDownloadOfficial);
        model.put("canViewPosting", canViewPosting);
        model.put("q", q == null ? "" : q.trim());
        model.put("qSuffix", qSuffix);
        model.put("neighbors", StudentFrame.resolveNeighbors(student.id(), q));
        model.put("notice", notice);
        model.put("error", error);
        model.put("failedAmendEntryId", failedAmendEntryId);
        return model;
    }

    private Map<String, Object> buildPostingModel(
            DataSource ds,
            long actor,
            Long requestedSchoolId,
            Long gradingPeriodId,
            HttpServletRequest request,
            String notice,
            String error) {
        List<SchoolRef> schools = postingService.listAccessibleSchools(ds, actor);
        Long selectedSchoolId = requestedSchoolId;
        if (selectedSchoolId == null && !schools.isEmpty()) {
            selectedSchoolId = schools.getFirst().id();
        }
        SchoolRef selectedSchool = null;
        if (selectedSchoolId != null) {
            long target = selectedSchoolId;
            selectedSchool = schools.stream().filter(s -> s.id() == target).findFirst().orElse(null);
        }

        List<GradingPeriodPostingRow> periods = postingService.listGradingPeriods(ds, actor, selectedSchoolId);
        List<TermMarkPostingRow> termMarks = selectedSchoolId != null
                ? postingService.listTermMarks(ds, actor, selectedSchoolId, gradingPeriodId)
                : List.of();
        boolean canWriteSelectedSchool = selectedSchoolId != null
                && access.canPostOrUnlockAtSchool(ds, actor, selectedSchoolId);

        String currentPath = "/transcripts/posting"
                + (selectedSchoolId != null ? "?schoolId=" + selectedSchoolId : "");

        Map<String, Object> model = TranscriptWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("schoolName", selectedSchool != null ? selectedSchool.name() : "District");
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", currentPath);
        model.put("schools", schools);
        model.put("selectedSchoolId", selectedSchoolId);
        model.put("selectedGradingPeriodId", gradingPeriodId);
        model.put("periods", periods);
        model.put("termMarks", termMarks);
        model.put("canWriteSelectedSchool", canWriteSelectedSchool);
        model.put("notice", notice);
        model.put("error", error);
        return model;
    }

    private static String postingRedirectPath(Long schoolId, Long gradingPeriodId) {
        StringBuilder sb = new StringBuilder("/transcripts/posting");
        if (schoolId != null) {
            sb.append("?schoolId=").append(schoolId);
            if (gradingPeriodId != null) {
                sb.append("&gradingPeriodId=").append(gradingPeriodId);
            }
        }
        return sb.toString();
    }

    private static String resolveActorDisplayName(DataSource ds, long actorUserId) {
        AuthUser current = TemplateSecurity.currentUser();
        if (current != null && current.displayName() != null && !current.displayName().isBlank()) {
            return current.displayName();
        }
        return JdbcClient.create(ds)
                .sql("SELECT display_name FROM dbo.users WHERE id = ?")
                .param(actorUserId)
                .query(String.class)
                .optional()
                .orElse("School Registrar");
    }
}
