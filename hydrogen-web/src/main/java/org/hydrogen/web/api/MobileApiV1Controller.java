package org.hydrogen.web.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.api.ApiV1QueryService;
import org.hydrogen.domain.api.ApiV1QueryService.Page;
import org.hydrogen.domain.api.MobileApiV1Models.AnnouncementDto;
import org.hydrogen.domain.api.MobileApiV1Models.AttendanceMarkInput;
import org.hydrogen.domain.api.MobileApiV1Models.AttendanceSubmissionResultDto;
import org.hydrogen.domain.api.MobileApiV1Models.BehaviorChipsCatalogDto;
import org.hydrogen.domain.api.MobileApiV1Models.BehaviorReferralInput;
import org.hydrogen.domain.api.MobileApiV1Models.BehaviorReferralResultDto;
import org.hydrogen.domain.api.MobileApiV1Models.FormSignInput;
import org.hydrogen.domain.api.MobileApiV1Models.MeDto;
import org.hydrogen.domain.api.MobileApiV1Models.MessageEntryDto;
import org.hydrogen.domain.api.MobileApiV1Models.MessageThreadDetailDto;
import org.hydrogen.domain.api.MobileApiV1Models.MessageThreadSummaryDto;
import org.hydrogen.domain.api.MobileApiV1Models.MobileApiForbiddenException;
import org.hydrogen.domain.api.MobileApiV1Models.MobileApiValidationException;
import org.hydrogen.domain.api.MobileApiV1Models.MobileSchoolDto;
import org.hydrogen.domain.api.MobileApiV1Models.MobileStudentFormDto;
import org.hydrogen.domain.api.MobileApiV1Models.ScheduleSectionDto;
import org.hydrogen.domain.api.MobileApiV1Models.SectionGradeSummaryDto;
import org.hydrogen.domain.api.MobileApiV1Models.SectionRosterDto;
import org.hydrogen.domain.api.MobileApiV1Models.StudentAssignmentItemDto;
import org.hydrogen.domain.api.MobileApiV1Models.StudentAttendanceDto;
import org.hydrogen.domain.api.MobileApiV1Models.StudentBehaviorOverviewDto;
import org.hydrogen.domain.api.MobileApiV1Models.StudentServicesOverviewDto;
import org.hydrogen.domain.api.MobileApiV1Models.TeacherSectionDto;
import org.hydrogen.domain.api.MobileApiV1Service;
import org.hydrogen.domain.api.OAuthPkceService;
import org.hydrogen.domain.api.OAuthPkceService.VerifiedAccessToken;
import org.hydrogen.domain.search.UnifiedSearchModels.StudentPhotoBinary;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Standalone SIS Mobile API v1 ({@code /api/v1/**}) endpoints authenticated strictly by OAuth2 PKCE
 * ({@code S256}) Bearer tokens for Student, Guardian, and Teacher mobile screens.
 *
 * <p>Every handler validates {@code token.districtSlug().equals(tenant.slug())}, enforces its required OAuth2
 * scope ({@code 403 insufficient_scope} with {@code WWW-Authenticate}), enforces FERPA student/section/participant
 * reach, sets {@code Cache-Control: private, no-store}, {@code Vary: Authorization},
 * {@code X-Content-Type-Options: nosniff}, and {@code X-FERPA-Redisclosure-Prohibited: true}, and records
 * FERPA access audit entries via {@link AuditsStudentAccess}.
 */
@RestController
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/api/v1")
public class MobileApiV1Controller {

    public static final String HEADER_FERPA_REDISCLOSURE_PROHIBITED = ApiV1Controller.HEADER_FERPA_REDISCLOSURE_PROHIBITED;
    private static final String HEADER_CONTENT_TYPE_OPTIONS = "X-Content-Type-Options";
    private static final String PHOTO_CSP = "default-src 'none'; sandbox";
    private static final Set<String> ALLOWED_PHOTO_TYPES = Set.of("image/jpeg", "image/png", "image/webp");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final HttpStatusCode HTTP_UNPROCESSABLE = HttpStatusCode.valueOf(422);

    private final TenantPoolManager pools;
    private final MobileApiV1Service mobileService;

    public MobileApiV1Controller(TenantPoolManager pools, MobileApiV1Service mobileService) {
        this.pools = pools;
        this.mobileService = mobileService;
    }

    @GetMapping(path = "/me", produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "api_v1_me")
    public ResponseEntity<Map<String, Object>> me(HttpServletRequest request, HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_ME_READ);
        if (auth.failure() != null) {
            return auth.failure();
        }
        Optional<MeDto> found = mobileService.loadMe(ds(tenant), tenant, auth.token().userId());
        if (found.isEmpty()) {
            return errorResponse(HttpStatus.UNAUTHORIZED,
                    "Bearer realm=\"hydrogen-api\", error=\"invalid_token\"",
                    "unauthorized",
                    "Authenticated user is inactive or unavailable.");
        }
        return ResponseEntity.ok(Map.of("data", found.get()));
    }

    @GetMapping(path = "/students/{id}/schedule", produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "api_v1_student_schedule")
    public ResponseEntity<Map<String, Object>> studentSchedule(
            @PathVariable("id") long studentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_SCHEDULE_READ);
        if (auth.failure() != null) {
            return auth.failure();
        }
        Optional<List<ScheduleSectionDto>> schedule =
                mobileService.loadStudentSchedule(ds(tenant), auth.token().userId(), studentId);
        if (schedule.isEmpty()) {
            return errorResponse(HttpStatus.NOT_FOUND, null, "not_found", "Student not found in authorized scope.");
        }
        return ResponseEntity.ok(Map.of("data", schedule.get()));
    }

    @GetMapping(path = "/students/{id}/grades", produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "api_v1_student_grades")
    public ResponseEntity<Map<String, Object>> studentGrades(
            @PathVariable("id") long studentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_GRADES_READ);
        if (auth.failure() != null) {
            return auth.failure();
        }
        try {
            Optional<List<SectionGradeSummaryDto>> grades =
                    mobileService.loadStudentGrades(ds(tenant), auth.token().userId(), studentId);
            if (grades.isEmpty()) {
                return errorResponse(HttpStatus.NOT_FOUND, null, "not_found", "Student not found in authorized scope.");
            }
            return ResponseEntity.ok(Map.of("data", grades.get()));
        } catch (MobileApiForbiddenException forbidden) {
            return errorResponse(HttpStatus.FORBIDDEN, null, forbidden.errorCode(), forbidden.getMessage());
        }
    }

    @GetMapping(path = "/students/{id}/attendance", produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "api_v1_student_attendance")
    public ResponseEntity<Map<String, Object>> studentAttendance(
            @PathVariable("id") long studentId,
            @RequestParam(name = "limit", required = false) Integer limit,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_ATTENDANCE_READ);
        if (auth.failure() != null) {
            return auth.failure();
        }
        try {
            int effectiveLimit = limit == null ? ApiV1QueryService.DEFAULT_LIMIT : limit;
            Optional<StudentAttendanceDto> attendance =
                    mobileService.loadStudentAttendance(ds(tenant), auth.token().userId(), studentId, effectiveLimit);
            if (attendance.isEmpty()) {
                return errorResponse(HttpStatus.NOT_FOUND, null, "not_found", "Student not found in authorized scope.");
            }
            return ResponseEntity.ok(Map.of("data", attendance.get()));
        } catch (MobileApiForbiddenException forbidden) {
            return errorResponse(HttpStatus.FORBIDDEN, null, forbidden.errorCode(), forbidden.getMessage());
        } catch (IllegalArgumentException badArg) {
            return errorResponse(HttpStatus.BAD_REQUEST, null, "invalid_request", badArg.getMessage());
        }
    }

    @GetMapping(path = "/students/{id}/photo")
    @AuditsStudentAccess(action = "api_v1_student_photo")
    public ResponseEntity<?> studentPhoto(
            @PathVariable("id") long studentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_STUDENTS_READ);
        if (auth.failure() != null) {
            return auth.failure();
        }
        Optional<StudentPhotoBinary> photoOpt =
                mobileService.loadStudentPhoto(ds(tenant), auth.token().userId(), studentId);
        if (photoOpt.isEmpty()) {
            return errorResponse(HttpStatus.NOT_FOUND, null, "not_found", "Student photo not found in authorized scope.");
        }
        StudentPhotoBinary photo = photoOpt.get();
        String rawType = photo.contentType() == null ? "" : photo.contentType().trim().toLowerCase(Locale.ROOT);
        MediaType mediaType = ALLOWED_PHOTO_TYPES.contains(rawType)
                ? MediaType.parseMediaType(rawType)
                : MediaType.APPLICATION_OCTET_STREAM;
        response.setHeader("Content-Security-Policy", PHOTO_CSP);
        return ResponseEntity.ok()
                .contentType(mediaType)
                .header("Content-Security-Policy", PHOTO_CSP)
                .body(photo.bytes());
    }

    @GetMapping(path = "/students/{id}/services", produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "api_v1_student_services")
    public ResponseEntity<Map<String, Object>> studentServices(
            @PathVariable("id") long studentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_STUDENT_SERVICES_READ);
        if (auth.failure() != null) {
            return auth.failure();
        }
        Optional<StudentServicesOverviewDto> overview =
                mobileService.loadStudentServicesOverview(ds(tenant), auth.token().userId(), studentId);
        if (overview.isEmpty()) {
            return errorResponse(HttpStatus.NOT_FOUND, null, "not_found", "Student not found in authorized scope.");
        }
        return ResponseEntity.ok(Map.of("data", overview.get()));
    }

    @PostMapping(
            path = "/sections/{id}/attendance",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "api_v1_section_attendance_submit")
    public ResponseEntity<Map<String, Object>> submitSectionAttendance(
            @PathVariable("id") long sectionId,
            @RequestBody(required = false) String rawBody,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_ATTENDANCE_WRITE);
        if (auth.failure() != null) {
            return auth.failure();
        }
        try {
            ParsedAttendancePayload payload = parseAttendancePayload(rawBody);
            AttendanceSubmissionResultDto result = mobileService.submitSectionAttendance(
                    ds(tenant),
                    auth.token().userId(),
                    sectionId,
                    payload.attendanceDate(),
                    payload.marks());
            return ResponseEntity.ok(Map.of("data", result));
        } catch (MobileApiForbiddenException forbidden) {
            return errorResponse(HttpStatus.FORBIDDEN, null, forbidden.errorCode(), forbidden.getMessage());
        } catch (JacksonException | DateTimeParseException | IllegalArgumentException badInput) {
            return errorResponse(HttpStatus.BAD_REQUEST, null, "invalid_request", badInput.getMessage());
        }
    }

    @GetMapping(path = "/messages", produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "api_v1_messages_list")
    public ResponseEntity<Map<String, Object>> listMessages(
            @RequestParam(name = "limit", required = false) Integer limit,
            @RequestParam(name = "afterId", required = false) Long afterId,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_MESSAGES_READ);
        if (auth.failure() != null) {
            return auth.failure();
        }
        try {
            int effectiveLimit = limit == null ? ApiV1QueryService.DEFAULT_LIMIT : limit;
            Page<MessageThreadSummaryDto> page =
                    mobileService.listMessageThreads(ds(tenant), auth.token().userId(), effectiveLimit, afterId);
            return ResponseEntity.ok(pageBody(page));
        } catch (IllegalArgumentException badPaging) {
            return errorResponse(HttpStatus.BAD_REQUEST, null, "invalid_request", badPaging.getMessage());
        }
    }

    @GetMapping(path = "/messages/{threadId}", produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "api_v1_message_thread_show")
    public ResponseEntity<Map<String, Object>> showMessageThread(
            @PathVariable("threadId") long threadId,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_MESSAGES_READ);
        if (auth.failure() != null) {
            return auth.failure();
        }
        Optional<MessageThreadDetailDto> thread =
                mobileService.loadMessageThread(ds(tenant), auth.token().userId(), threadId);
        if (thread.isEmpty()) {
            return errorResponse(HttpStatus.NOT_FOUND, null, "not_found", "Message thread not found in authorized scope.");
        }
        return ResponseEntity.ok(Map.of("data", thread.get()));
    }

    @PostMapping(
            path = "/messages/{threadId}",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "api_v1_message_reply")
    public ResponseEntity<Map<String, Object>> replyMessageThread(
            @PathVariable("threadId") long threadId,
            @RequestBody(required = false) String rawBody,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_MESSAGES_WRITE);
        if (auth.failure() != null) {
            return auth.failure();
        }
        try {
            String replyBody = parseReplyBody(rawBody);
            Optional<MessageEntryDto> posted =
                    mobileService.postMessageReply(ds(tenant), auth.token().userId(), threadId, replyBody);
            if (posted.isEmpty()) {
                return errorResponse(HttpStatus.NOT_FOUND, null, "not_found",
                        "Message thread not found in authorized scope.");
            }
            return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("data", posted.get()));
        } catch (JacksonException | IllegalArgumentException badInput) {
            return errorResponse(HttpStatus.BAD_REQUEST, null, "invalid_request", badInput.getMessage());
        }
    }

    @GetMapping(path = "/announcements", produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "api_v1_announcements_list")
    public ResponseEntity<Map<String, Object>> listAnnouncements(
            @RequestParam(name = "limit", required = false) Integer limit,
            @RequestParam(name = "afterId", required = false) Long afterId,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_ANNOUNCEMENTS_READ);
        if (auth.failure() != null) {
            return auth.failure();
        }
        try {
            int effectiveLimit = limit == null ? ApiV1QueryService.DEFAULT_LIMIT : limit;
            Page<AnnouncementDto> page =
                    mobileService.listAnnouncements(ds(tenant), auth.token().userId(), effectiveLimit, afterId);
            return ResponseEntity.ok(pageBody(page));
        } catch (IllegalArgumentException badPaging) {
            return errorResponse(HttpStatus.BAD_REQUEST, null, "invalid_request", badPaging.getMessage());
        }
    }

    @GetMapping(path = "/schools", produces = MediaType.APPLICATION_JSON_VALUE)
    @NonStudentEndpoint("Active district school directory and LMS mode metadata; zero student PII")
    public ResponseEntity<Map<String, Object>> listSchools(
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_ME_READ);
        if (auth.failure() != null) {
            return auth.failure();
        }
        Optional<List<MobileSchoolDto>> schools = mobileService.listSchools(ds(tenant), auth.token().userId());
        if (schools.isEmpty()) {
            return errorResponse(HttpStatus.UNAUTHORIZED,
                    "Bearer realm=\"hydrogen-api\", error=\"invalid_token\"",
                    "unauthorized",
                    "Authenticated user is inactive or unavailable.");
        }
        return ResponseEntity.ok(Map.of("data", schools.get()));
    }

    @GetMapping(path = "/students/{studentId}/assignments", produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "api_v1_student_assignments")
    public ResponseEntity<Map<String, Object>> studentAssignments(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "sectionId", required = false) Long sectionId,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_GRADES_READ);
        if (auth.failure() != null) {
            return auth.failure();
        }
        try {
            Optional<List<StudentAssignmentItemDto>> assignments =
                    mobileService.loadStudentAssignments(ds(tenant), auth.token().userId(), studentId, sectionId);
            if (assignments.isEmpty()) {
                return errorResponse(HttpStatus.NOT_FOUND, null, "not_found", "Student not found in authorized scope.");
            }
            return ResponseEntity.ok(Map.of("data", assignments.get()));
        } catch (MobileApiForbiddenException forbidden) {
            return errorResponse(HttpStatus.FORBIDDEN, null, forbidden.errorCode(), forbidden.getMessage());
        } catch (IllegalArgumentException badArg) {
            return errorResponse(HttpStatus.BAD_REQUEST, null, "invalid_request", badArg.getMessage());
        }
    }

    @GetMapping(path = "/students/{studentId}/behavior", produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "api_v1_student_behavior")
    public ResponseEntity<Map<String, Object>> studentBehavior(
            @PathVariable("studentId") long studentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_STUDENT_SERVICES_READ);
        if (auth.failure() != null) {
            return auth.failure();
        }
        Optional<StudentBehaviorOverviewDto> overview =
                mobileService.loadStudentBehavior(ds(tenant), auth.token().userId(), studentId);
        if (overview.isEmpty()) {
            return errorResponse(HttpStatus.NOT_FOUND, null, "not_found", "Student not found in authorized scope.");
        }
        return ResponseEntity.ok(Map.of("data", overview.get()));
    }

    @GetMapping(path = "/students/{studentId}/forms", produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "api_v1_student_forms_list")
    public ResponseEntity<Map<String, Object>> listStudentForms(
            @PathVariable("studentId") long studentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_STUDENT_SERVICES_READ);
        if (auth.failure() != null) {
            return auth.failure();
        }
        Optional<List<MobileStudentFormDto>> forms =
                mobileService.listStudentForms(ds(tenant), auth.token().userId(), studentId);
        if (forms.isEmpty()) {
            return errorResponse(HttpStatus.NOT_FOUND, null, "not_found", "Student not found in authorized scope.");
        }
        return ResponseEntity.ok(Map.of("data", forms.get()));
    }

    @PostMapping(
            path = "/students/{studentId}/forms/{formKey}/sign",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "api_v1_student_form_sign")
    public ResponseEntity<Map<String, Object>> signStudentForm(
            @PathVariable("studentId") long studentId,
            @PathVariable("formKey") String formKey,
            @RequestBody(required = false) String rawBody,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_MESSAGES_WRITE);
        if (auth.failure() != null) {
            return auth.failure();
        }
        try {
            FormSignInput payload = parseFormSignPayload(rawBody);
            Optional<MobileStudentFormDto> signed = mobileService.signStudentForm(
                    ds(tenant),
                    auth.token().userId(),
                    studentId,
                    formKey,
                    payload,
                    request.getRemoteAddr(),
                    request.getHeader(HttpHeaders.USER_AGENT));
            if (signed.isEmpty()) {
                return errorResponse(HttpStatus.NOT_FOUND, null, "not_found", "Form not found in authorized scope.");
            }
            return ResponseEntity.ok(Map.of("data", signed.get()));
        } catch (MobileApiForbiddenException forbidden) {
            return errorResponse(HttpStatus.FORBIDDEN, null, forbidden.errorCode(), forbidden.getMessage());
        } catch (MobileApiValidationException validation) {
            return errorResponse(HTTP_UNPROCESSABLE, null, validation.errorCode(), validation.getMessage());
        } catch (JacksonException | IllegalArgumentException badInput) {
            return errorResponse(HTTP_UNPROCESSABLE, null, "validation_failed", badInput.getMessage());
        }
    }

    @GetMapping(path = "/teacher/sections", produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "api_v1_teacher_sections")
    public ResponseEntity<Map<String, Object>> listTeacherSections(
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_SECTIONS_READ);
        if (auth.failure() != null) {
            return auth.failure();
        }
        try {
            List<TeacherSectionDto> sections =
                    mobileService.listTeacherSections(ds(tenant), auth.token().userId());
            return ResponseEntity.ok(Map.of("data", sections));
        } catch (MobileApiForbiddenException forbidden) {
            return errorResponse(HttpStatus.FORBIDDEN, null, forbidden.errorCode(), forbidden.getMessage());
        }
    }

    @GetMapping(path = "/sections/{sectionId}/roster", produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "api_v1_section_roster")
    public ResponseEntity<Map<String, Object>> sectionRoster(
            @PathVariable("sectionId") long sectionId,
            @RequestParam(name = "date", required = false) String rawDate,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_SECTIONS_READ);
        if (auth.failure() != null) {
            return auth.failure();
        }
        try {
            LocalDate attendanceDate = (rawDate == null || rawDate.isBlank())
                    ? null
                    : LocalDate.parse(rawDate.trim());
            SectionRosterDto roster =
                    mobileService.loadSectionRoster(ds(tenant), auth.token().userId(), sectionId, attendanceDate);
            return ResponseEntity.ok(Map.of("data", roster));
        } catch (MobileApiForbiddenException forbidden) {
            return errorResponse(HttpStatus.FORBIDDEN, null, forbidden.errorCode(), forbidden.getMessage());
        } catch (DateTimeParseException | IllegalArgumentException badInput) {
            return errorResponse(HttpStatus.BAD_REQUEST, null, "invalid_request", badInput.getMessage());
        }
    }

    @GetMapping(path = "/behavior/chips", produces = MediaType.APPLICATION_JSON_VALUE)
    @NonStudentEndpoint("Behavior quick-chip catalog and location taxonomy for staff referral intake; zero student PII")
    public ResponseEntity<Map<String, Object>> behaviorChips(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_SECTIONS_READ);
        if (auth.failure() != null) {
            return auth.failure();
        }
        try {
            BehaviorChipsCatalogDto catalog =
                    mobileService.loadBehaviorChipsCatalog(ds(tenant), auth.token().userId(), schoolId);
            return ResponseEntity.ok(Map.of("data", catalog));
        } catch (MobileApiForbiddenException forbidden) {
            return errorResponse(HttpStatus.FORBIDDEN, null, forbidden.errorCode(), forbidden.getMessage());
        } catch (IllegalArgumentException badArg) {
            return errorResponse(HttpStatus.BAD_REQUEST, null, "invalid_request", badArg.getMessage());
        }
    }

    @PostMapping(
            path = "/behavior/referrals",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @AuditsStudentAccess(action = "api_v1_behavior_referral_create")
    public ResponseEntity<Map<String, Object>> createBehaviorReferral(
            @RequestBody(required = false) String rawBody,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        EitherAuth auth = authorize(request, tenant, OAuthPkceService.SCOPE_MESSAGES_WRITE);
        if (auth.failure() != null) {
            return auth.failure();
        }
        try {
            BehaviorReferralInput input = parseBehaviorReferralPayload(rawBody);
            BehaviorReferralResultDto result =
                    mobileService.createBehaviorReferral(ds(tenant), auth.token().userId(), input);
            return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("data", result));
        } catch (MobileApiForbiddenException forbidden) {
            return errorResponse(HttpStatus.FORBIDDEN, null, forbidden.errorCode(), forbidden.getMessage());
        } catch (JacksonException | IllegalArgumentException badInput) {
            return errorResponse(HttpStatus.BAD_REQUEST, null, "invalid_request", badInput.getMessage());
        }
    }

    // ---- Payload parsing & HTTP response helpers --------------------------------------------------------

    private record ParsedAttendancePayload(LocalDate attendanceDate, List<AttendanceMarkInput> marks) {}

    private static ParsedAttendancePayload parseAttendancePayload(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            throw new IllegalArgumentException("JSON request body is required.");
        }
        JsonNode root = JSON.readTree(rawBody);
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Request body must be a JSON object.");
        }

        LocalDate attendanceDate = null;
        JsonNode dateNode = root.has("attendanceDate") ? root.get("attendanceDate") : root.get("date");
        if (dateNode != null && !dateNode.isNull()) {
            if (!dateNode.isString() || dateNode.asString().isBlank()) {
                throw new IllegalArgumentException("attendanceDate must be an ISO-8601 date string (YYYY-MM-DD).");
            }
            attendanceDate = LocalDate.parse(dateNode.asString().trim());
        }

        List<AttendanceMarkInput> marks = new ArrayList<>();
        JsonNode marksNode = root.get("marks");
        if (marksNode != null && !marksNode.isNull()) {
            if (!marksNode.isArray()) {
                throw new IllegalArgumentException("marks must be a JSON array.");
            }
            for (JsonNode entry : marksNode) {
                if (entry == null || !entry.isObject()) {
                    throw new IllegalArgumentException("Each entry in marks must be a JSON object.");
                }
                JsonNode studentIdNode = entry.get("studentId");
                if (studentIdNode == null || !studentIdNode.isIntegralNumber()) {
                    throw new IllegalArgumentException("Each mark requires an integer studentId.");
                }
                long studentId = studentIdNode.asLong();

                String code = null;
                JsonNode codeNode = entry.get("code");
                if (codeNode != null && !codeNode.isNull()) {
                    if (!codeNode.isString()) {
                        throw new IllegalArgumentException("mark.code must be a string.");
                    }
                    code = codeNode.asString();
                }

                Integer minutesPresent = null;
                JsonNode minutesNode = entry.get("minutesPresent");
                if (minutesNode != null && !minutesNode.isNull()) {
                    if (!minutesNode.isIntegralNumber()) {
                        throw new IllegalArgumentException("mark.minutesPresent must be an integer.");
                    }
                    minutesPresent = minutesNode.asInt();
                }

                String comment = null;
                JsonNode commentNode = entry.get("comment");
                if (commentNode != null && !commentNode.isNull()) {
                    if (!commentNode.isString()) {
                        throw new IllegalArgumentException("mark.comment must be a string.");
                    }
                    comment = commentNode.asString();
                }

                marks.add(new AttendanceMarkInput(studentId, code, minutesPresent, comment));
            }
        }
        return new ParsedAttendancePayload(attendanceDate, List.copyOf(marks));
    }

    private static String parseReplyBody(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            throw new IllegalArgumentException("JSON request body is required.");
        }
        JsonNode root = JSON.readTree(rawBody);
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Request body must be a JSON object.");
        }
        JsonNode bodyNode = root.get("body");
        if (bodyNode == null || bodyNode.isNull() || !bodyNode.isString()) {
            throw new IllegalArgumentException("body must be a non-empty string.");
        }
        return bodyNode.asString();
    }

    private static FormSignInput parseFormSignPayload(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            throw new IllegalArgumentException("JSON request body is required.");
        }
        JsonNode root = JSON.readTree(rawBody);
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Request body must be a JSON object.");
        }
        JsonNode nameNode = root.get("typedSignatureName");
        String typedName = (nameNode != null && !nameNode.isNull() && nameNode.isString())
                ? nameNode.asString()
                : "";

        Map<String, Object> responses = new LinkedHashMap<>();
        JsonNode responsesNode = root.get("responses");
        if (responsesNode != null && !responsesNode.isNull()) {
            if (!responsesNode.isObject()) {
                throw new IllegalArgumentException("responses must be a JSON object.");
            }
            Map<String, Object> converted = JSON.convertValue(responsesNode, MAP_TYPE);
            if (converted != null) {
                responses.putAll(converted);
            }
        }
        return new FormSignInput(typedName, responses);
    }

    private static BehaviorReferralInput parseBehaviorReferralPayload(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            throw new IllegalArgumentException("JSON request body is required.");
        }
        JsonNode root = JSON.readTree(rawBody);
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Request body must be a JSON object.");
        }
        JsonNode studentIdNode = root.get("studentId");
        if (studentIdNode == null || !studentIdNode.isIntegralNumber()) {
            throw new IllegalArgumentException("studentId must be an integer.");
        }
        long studentId = studentIdNode.asLong();

        String behaviorCode = readRequiredString(root, "behaviorCode");
        String severity = readRequiredString(root, "severity");
        String location = readRequiredString(root, "location");
        String summary = readRequiredString(root, "summary");

        List<String> alreadyTried = new ArrayList<>();
        JsonNode triedNode = root.get("alreadyTried");
        if (triedNode != null && !triedNode.isNull()) {
            if (!triedNode.isArray()) {
                throw new IllegalArgumentException("alreadyTried must be a JSON array of strings.");
            }
            for (JsonNode entry : triedNode) {
                if (entry == null || !entry.isString()) {
                    throw new IllegalArgumentException("Each entry in alreadyTried must be a string.");
                }
                alreadyTried.add(entry.asString());
            }
        }
        return new BehaviorReferralInput(studentId, behaviorCode, severity, location, summary, alreadyTried);
    }

    private static String readRequiredString(JsonNode root, String fieldName) {
        JsonNode node = root.get(fieldName);
        if (node == null || node.isNull() || !node.isString() || node.asString().isBlank()) {
            throw new IllegalArgumentException(fieldName + " must be a non-empty string.");
        }
        return node.asString();
    }

    private static Map<String, Object> pageBody(Page<?> page) {
        Map<String, Object> paging = new LinkedHashMap<>();
        paging.put("limit", page.limit());
        paging.put("nextAfterId", page.nextAfterId());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", page.data());
        body.put("page", paging);
        return body;
    }

    private record EitherAuth(VerifiedAccessToken token, ResponseEntity<Map<String, Object>> failure) {}

    private static EitherAuth authorize(
            HttpServletRequest request,
            TenantDescriptor tenant,
            String requiredScope) {
        Optional<VerifiedAccessToken> tokenOpt = ApiSecurityConfig.verifiedToken(request)
                .filter(tok -> tok.districtSlug().equals(tenant.slug()));
        if (tokenOpt.isEmpty()) {
            return new EitherAuth(null, errorResponse(
                    HttpStatus.UNAUTHORIZED,
                    "Bearer realm=\"hydrogen-api\", error=\"invalid_token\"",
                    "unauthorized",
                    "Valid Bearer access token required."));
        }
        VerifiedAccessToken token = tokenOpt.get();
        if (!token.hasScope(requiredScope)) {
            return new EitherAuth(null, errorResponse(
                    HttpStatus.FORBIDDEN,
                    "Bearer realm=\"hydrogen-api\", error=\"insufficient_scope\", scope=\"" + requiredScope + "\"",
                    "insufficient_scope",
                    "Token lacks required scope: " + requiredScope));
        }
        return new EitherAuth(token, null);
    }

    private static ResponseEntity<Map<String, Object>> errorResponse(
            HttpStatusCode status,
            String wwwAuthenticate,
            String code,
            String message) {
        Map<String, Object> errorObj = new LinkedHashMap<>();
        errorObj.put("code", code);
        errorObj.put("message", message);
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON);
        if (wwwAuthenticate != null) {
            builder.header(HttpHeaders.WWW_AUTHENTICATE, wwwAuthenticate);
        }
        return builder.body(Map.of("error", errorObj));
    }

    private DataSource ds(TenantDescriptor tenant) {
        return pools.primaryFor(tenant);
    }

    private static void applySecurityHeaders(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, HttpHeaders.AUTHORIZATION);
        response.setHeader(HEADER_CONTENT_TYPE_OPTIONS, "nosniff");
        response.setHeader(HEADER_FERPA_REDISCLOSURE_PROHIBITED, "true");
    }
}
