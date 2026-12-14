package org.hydrogen.domain.sped;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.portals.GuardianPortalFlags;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.sped.SpecialProgramsModels.ConsentSignature;
import org.hydrogen.domain.sped.SpecialProgramsModels.DraftPwnCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.LogProceduralSafeguardsCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.MeetingAttendanceEntry;
import org.hydrogen.domain.sped.SpecialProgramsModels.PriorWrittenNotice;
import org.hydrogen.domain.sped.SpecialProgramsModels.ProceduralSafeguardsLog;
import org.hydrogen.domain.sped.SpecialProgramsModels.PwnPrintView;
import org.hydrogen.domain.sped.SpecialProgramsModels.RecordMeetingAttendanceCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.RecordWetInkConsentCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.ScheduleMeetingCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedMeeting;
import org.hydrogen.domain.sped.SpecialProgramsModels.SubmitPortalConsentCommand;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Domain service for Phase 1 IDEA/504 compliance documents:
 * <ul>
 *   <li>Compliance Meetings ({@code dbo.sped_meetings}) + required IDEA role attendance &amp; written excusals
 *       ({@code dbo.plan_team_members});</li>
 *   <li>7-Element Prior Written Notices ({@code dbo.sped_prior_written_notices}) with immutable finalization
 *       computing a canonical JSON snapshot and SHA-256 digest ({@code snapshot_sha256_hex}) plus multilingual
 *       ({@code en}/{@code es}/{@code ar} RTL/{@code bn}) print view models;</li>
 *   <li>Procedural Safeguards delivery ledger ({@code dbo.sped_procedural_safeguards_logs});</li>
 *   <li>Append-only Wet-Ink &amp; Parent/Adult-Student Portal Electronic Consent Signatures
 *       ({@code dbo.sped_consent_signatures}) enforcing custody/{@code no_contact} and IDEA/FERPA Age-18
 *       Transfer of Rights ({@code 34 CFR 300.520}).</li>
 * </ul>
 */
public class SpedComplianceDocumentService {

    private static final int LOCK_TIMEOUT_SECONDS = 10;
    private static final String PORTAL_USER_ID_JSON_KEY = "portalUserId";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    public static final Set<String> VALID_MEETING_TYPES = Set.of(
            "initial_iep", "annual_iep", "iep_amendment", "reeval_reed",
            "met_eligibility", "mdr", "section_504_initial", "section_504_review");
    public static final Set<String> VALID_IDEA_REQUIRED_ROLES = Set.of(
            "parent_guardian", "adult_student", "general_ed_teacher", "special_ed_teacher",
            "lea_representative", "evaluation_interpreter", "related_service_provider",
            "transition_agency", "counselor", "school_nurse", "other");
    public static final Set<String> VALID_ATTENDANCE_STATUSES =
            Set.of("invited", "attended", "excused_written", "absent");
    public static final Set<String> VALID_PWN_CATEGORIES = Set.of(
            "referral_refusal", "initial_evaluation", "reevaluation", "initial_iep_offer",
            "annual_iep_revision", "placement_change", "mdr_discipline", "exit_graduation", "section_504_notice");
    public static final Set<String> VALID_LANGUAGES = Set.of("en", "es", "ar", "bn");
    public static final Set<String> VALID_SAFEGUARDS_TRIGGERS = Set.of(
            "annual_notice", "initial_referral", "discipline_removal",
            "parent_request", "due_process_complaint", "transfer_of_rights");
    public static final Set<String> VALID_DELIVERY_METHODS =
            Set.of("portal", "in_person_meeting", "postal_mail", "email");
    public static final Set<String> VALID_CONSENT_PURPOSES = Set.of(
            "initial_evaluation", "reevaluation", "initial_iep_services", "annual_iep_ack",
            "section_504_plan", "team_member_excusal", "agency_transition_invite",
            "medicaid_sbs_billing", "safeguards_receipt");
    public static final Set<String> VALID_CONSENT_DECISIONS =
            Set.of("consented", "partial_consent", "declined", "acknowledged", "revoked");
    public static final Set<String> VALID_WET_INK_CHANNELS =
            Set.of("in_person_wet_ink_logged", "postal_wet_ink_logged");
    public static final Set<String> VALID_SIGNER_ROLES =
            Set.of("guardian", "adult_student", "surrogate_parent", "court_guardian");

    private final SpedAccessService accessService;
    private final SpedDistrictSettingsService settingsService;
    private final PortalAccessService portalAccessService;
    private final AppLockService appLockService;

    public SpedComplianceDocumentService(
            SpedAccessService accessService,
            SpedDistrictSettingsService settingsService,
            PortalAccessService portalAccessService,
            AppLockService appLockService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.settingsService = Objects.requireNonNull(settingsService, "settingsService");
        this.portalAccessService = portalAccessService != null ? portalAccessService : new PortalAccessService();
        this.appLockService = appLockService;
    }

    // ---- Meetings & Attendance / Written Excusals ------------------------------------------------------

    public SpedMeeting scheduleMeeting(DataSource ds, long actorUserId, ScheduleMeetingCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        String meetingType = normalizeEnum(cmd.meetingType(), VALID_MEETING_TYPES, "meeting_type");
        if (cmd.scheduledStartUtc() == null) {
            throw new SpedValidationException("scheduled_start_utc is required");
        }
        if (cmd.scheduledEndUtc() != null && cmd.scheduledEndUtc().isBefore(cmd.scheduledStartUtc())) {
            throw new SpedValidationException("scheduled_end_utc must not precede scheduled_start_utc");
        }
        String location = requireTrimmed(cmd.locationOrMode(), "location_or_mode", 200);
        String interpreterLang = cmd.interpreterLanguageCode() == null || cmd.interpreterLanguageCode().isBlank()
                ? null
                : cleanMax(cmd.interpreterLanguageCode(), 16);
        String minutesSummary = cleanMax(cmd.minutesSummary(), 2000);

        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = cmd.schoolId() != null && cmd.schoolId() > 0
                ? cmd.schoolId()
                : resolveStudentSchoolId(jdbc, cmd.studentId());
        accessService.requireStudentComplianceAccess(
                ds, actorUserId, cmd.studentId(), schoolId, SpedAccessService.PERM_COMPLIANCE_NOTICES);

        long facilitatorId = cmd.facilitatorUserId() != null && cmd.facilitatorUserId() > 0
                ? cmd.facilitatorUserId()
                : actorUserId;

        long meetingId = inAuditedTx(ds, actorUserId, null, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.sped_meetings (
                        student_id, school_id, support_plan_id, evaluation_id, mdr_review_id,
                        meeting_type, status, scheduled_start_utc, scheduled_end_utc,
                        location_or_mode, interpreter_language_code, facilitator_user_id, minutes_summary
                    )
                    VALUES (?, ?, ?, ?, ?, ?, N'scheduled', ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, cmd.studentId());
                ps.setLong(2, schoolId);
                setNullableLong(ps, 3, cmd.supportPlanId());
                setNullableLong(ps, 4, cmd.evaluationId());
                setNullableLong(ps, 5, cmd.mdrReviewId());
                ps.setString(6, meetingType);
                setUtcDateTime(ps, 7, cmd.scheduledStartUtc());
                setUtcDateTime(ps, 8, cmd.scheduledEndUtc());
                ps.setString(9, location);
                setNullableString(ps, 10, interpreterLang);
                ps.setLong(11, facilitatorId);
                setNullableString(ps, 12, minutesSummary);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into sped_meetings returned no key");
                    }
                    return keys.getLong(1);
                }
            }
        });

        return loadMeetingById(JdbcClient.create(ds), meetingId)
                .orElseThrow(() -> new SpedNotFoundException("Meeting " + meetingId + " not found"));
    }

    public List<SpedMeeting> listMeetingsForStudent(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        requireStudentDocumentViewAccess(ds, actorUserId, studentId);
        return JdbcClient.create(ds)
                .sql(MEETING_SELECT_SQL + " WHERE m.student_id = ? ORDER BY m.scheduled_start_utc DESC, m.id DESC")
                .param(studentId)
                .query((rs, n) -> mapMeeting(rs))
                .list();
    }

    public MeetingAttendanceEntry recordMeetingAttendance(
            DataSource ds, long actorUserId, long meetingId, RecordMeetingAttendanceCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SpedMeeting meeting = loadMeetingById(JdbcClient.create(ds), meetingId)
                .orElseThrow(() -> new SpedNotFoundException("Meeting " + meetingId + " not found"));
        accessService.requireStudentComplianceAccess(
                ds, actorUserId, meeting.studentId(), meeting.schoolId(), SpedAccessService.PERM_COMPLIANCE_NOTICES);

        if (cmd.userId() == null && (cmd.externalName() == null || cmd.externalName().isBlank())) {
            throw new SpedValidationException("Either userId or externalName is required for meeting attendance");
        }
        String roleLabel = requireTrimmed(cmd.roleLabel(), "role_label", 100);
        String ideaRole = cmd.ideaRequiredRole() == null || cmd.ideaRequiredRole().isBlank()
                ? null
                : normalizeEnum(cmd.ideaRequiredRole(), VALID_IDEA_REQUIRED_ROLES, "idea_required_role");
        String attStatus = cmd.attendanceStatus() == null || cmd.attendanceStatus().isBlank()
                ? "attended"
                : normalizeEnum(cmd.attendanceStatus(), VALID_ATTENDANCE_STATUSES, "attendance_status");
        String externalName = cleanMax(cmd.externalName(), 200);
        String excusalReason = cleanMax(cmd.excusalReason(), 500);

        if ("excused_written".equals(attStatus) && !cmd.excusalWrittenConsent()) {
            throw new SpedValidationException(
                    "Written parent/adult-student consent is required for an excused_written IDEA team member");
        }

        long planId = cmd.supportPlanId() > 0
                ? cmd.supportPlanId()
                : (meeting.supportPlanId() != null ? meeting.supportPlanId() : 0L);
        if (planId <= 0) {
            throw new SpedValidationException("supportPlanId is required to record plan_team_members attendance");
        }

        long entryId = inAuditedTx(ds, actorUserId, null, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.plan_team_members (
                        support_plan_id, meeting_id, user_id, external_name, role_label,
                        attended_on, idea_required_role, attendance_status,
                        excusal_written_consent, excusal_input_submitted, excusal_reason
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, planId);
                ps.setLong(2, meetingId);
                setNullableLong(ps, 3, cmd.userId());
                setNullableString(ps, 4, externalName);
                ps.setString(5, roleLabel);
                setNullableDate(ps, 6, cmd.attendedOn());
                setNullableString(ps, 7, ideaRole);
                ps.setString(8, attStatus);
                ps.setBoolean(9, cmd.excusalWrittenConsent());
                ps.setBoolean(10, cmd.excusalInputSubmitted());
                setNullableString(ps, 11, excusalReason);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into plan_team_members returned no key");
                    }
                    return keys.getLong(1);
                }
            }
        });

        return JdbcClient.create(ds)
                .sql("""
                        SELECT tm.id, tm.support_plan_id, tm.meeting_id, tm.user_id, tm.external_name,
                               COALESCE(u.display_name, tm.external_name) AS member_name,
                               tm.role_label, tm.idea_required_role, tm.attendance_status,
                               tm.attended_on, tm.excusal_written_consent,
                               tm.excusal_input_submitted, tm.excusal_reason
                        FROM dbo.plan_team_members tm
                        LEFT JOIN dbo.users u ON u.id = tm.user_id
                        WHERE tm.id = ?
                        """)
                .param(entryId)
                .query((rs, n) -> mapAttendance(rs))
                .single();
    }

    public List<MeetingAttendanceEntry> listMeetingAttendance(DataSource ds, long actorUserId, long meetingId) {
        Objects.requireNonNull(ds, "ds");
        SpedMeeting meeting = loadMeetingById(JdbcClient.create(ds), meetingId)
                .orElseThrow(() -> new SpedNotFoundException("Meeting " + meetingId + " not found"));
        requireStudentDocumentViewAccess(ds, actorUserId, meeting.studentId());
        return JdbcClient.create(ds)
                .sql("""
                        SELECT tm.id, tm.support_plan_id, tm.meeting_id, tm.user_id, tm.external_name,
                               COALESCE(u.display_name, tm.external_name) AS member_name,
                               tm.role_label, tm.idea_required_role, tm.attendance_status,
                               tm.attended_on, tm.excusal_written_consent,
                               tm.excusal_input_submitted, tm.excusal_reason
                        FROM dbo.plan_team_members tm
                        LEFT JOIN dbo.users u ON u.id = tm.user_id
                        WHERE tm.meeting_id = ?
                        ORDER BY tm.id ASC
                        """)
                .param(meetingId)
                .query((rs, n) -> mapAttendance(rs))
                .list();
    }

    // ---- 7-Element Prior Written Notice (PWN) ----------------------------------------------------------

    /** Creates a draft 7-element IDEA 34 CFR 300.503 Prior Written Notice. */
    public PriorWrittenNotice draftPwn(DataSource ds, long actorUserId, DraftPwnCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        String category = normalizeEnum(cmd.noticeActionCategory(), VALID_PWN_CATEGORIES, "notice_action_category");
        String lang = cmd.languageCode() == null || cmd.languageCode().isBlank()
                ? "en"
                : normalizeEnum(cmd.languageCode(), VALID_LANGUAGES, "language_code");
        String actionProposed = requireTrimmed(cmd.actionProposedOrRefused(), "action_proposed_or_refused", 2000);
        String explanationWhy = requireTrimmed(cmd.explanationWhy(), "explanation_why", 2000);
        String evaluationBasis = requireTrimmed(cmd.evaluationBasis(), "evaluation_basis", 2000);
        String otherOptions = requireTrimmed(cmd.otherOptionsConsidered(), "other_options_considered", 2000);
        String otherFactors = cleanMax(cmd.otherRelevantFactors(), 2000);
        String safeguards = requireTrimmed(cmd.safeguardsStatement(), "safeguards_statement", 1000);
        String contacts = requireTrimmed(cmd.parentAssistanceContacts(), "parent_assistance_contacts", 1000);

        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = cmd.schoolId() != null && cmd.schoolId() > 0
                ? cmd.schoolId()
                : resolveStudentSchoolId(jdbc, cmd.studentId());
        accessService.requireStudentComplianceAccess(
                ds, actorUserId, cmd.studentId(), schoolId, SpedAccessService.PERM_COMPLIANCE_NOTICES);

        long pwnId = inAuditedTx(ds, actorUserId, null, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.sped_prior_written_notices (
                        student_id, school_id, support_plan_id, referral_id, evaluation_id, mdr_review_id,
                        notice_action_category, status, language_code,
                        action_proposed_or_refused, explanation_why, evaluation_basis,
                        other_options_considered, other_relevant_factors, safeguards_statement,
                        parent_assistance_contacts, created_by_user_id
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, N'draft', ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, cmd.studentId());
                ps.setLong(2, schoolId);
                setNullableLong(ps, 3, cmd.supportPlanId());
                setNullableLong(ps, 4, cmd.referralId());
                setNullableLong(ps, 5, cmd.evaluationId());
                setNullableLong(ps, 6, cmd.mdrReviewId());
                ps.setString(7, category);
                ps.setString(8, lang);
                ps.setString(9, actionProposed);
                ps.setString(10, explanationWhy);
                ps.setString(11, evaluationBasis);
                ps.setString(12, otherOptions);
                setNullableString(ps, 13, otherFactors);
                ps.setString(14, safeguards);
                ps.setString(15, contacts);
                ps.setLong(16, actorUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into sped_prior_written_notices returned no key");
                    }
                    return keys.getLong(1);
                }
            }
        });

        return loadPwnById(JdbcClient.create(ds), pwnId)
                .orElseThrow(() -> new SpedNotFoundException("Prior Written Notice " + pwnId + " not found"));
    }

    /**
     * Immutably finalizes a draft 7-element Prior Written Notice under {@code sped:pwn:finalize:{pwnId}},
     * computing a canonical JSON snapshot and 64-character SHA-256 hex digest ({@code snapshot_sha256_hex}).
     * Once finalized, SQL Server trigger {@code dbo.trg_sped_pwn_immutable} rejects any edit or delete with
     * {@code THROW 51022}.
     */
    public PriorWrittenNotice finalizePwn(
            DataSource ds, long actorUserId, long pwnId, String deliveryMethod, boolean deliverToPortal) {
        Objects.requireNonNull(ds, "ds");
        String method = (deliveryMethod == null || deliveryMethod.isBlank())
                ? (deliverToPortal ? "portal" : "in_person_meeting")
                : normalizeEnum(deliveryMethod, VALID_DELIVERY_METHODS, "delivery_method");

        String lockKey = "sped:pwn:finalize:" + pwnId;
        inAuditedTx(ds, actorUserId, lockKey, conn -> {
            PriorWrittenNotice existing = loadPwnByIdOnConn(conn, pwnId)
                    .orElseThrow(() -> new SpedNotFoundException("Prior Written Notice " + pwnId + " not found"));
            accessService.requireStudentComplianceAccess(
                    ds, actorUserId, existing.studentId(), existing.schoolId(), SpedAccessService.PERM_COMPLIANCE_NOTICES);

            if (!"draft".equalsIgnoreCase(existing.status())) {
                throw new SpedValidationException(
                        "Prior Written Notice " + pwnId + " is already " + existing.status() + " and immutable");
            }

            Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("pwnId", existing.id());
            snapshot.put("studentId", existing.studentId());
            snapshot.put("schoolId", existing.schoolId());
            snapshot.put("noticeActionCategory", existing.noticeActionCategory());
            snapshot.put("languageCode", existing.languageCode());
            snapshot.put("actionProposedOrRefused", existing.actionProposedOrRefused());
            snapshot.put("explanationWhy", existing.explanationWhy());
            snapshot.put("evaluationBasis", existing.evaluationBasis());
            snapshot.put("otherOptionsConsidered", existing.otherOptionsConsidered());
            snapshot.put("otherRelevantFactors", existing.otherRelevantFactors());
            snapshot.put("safeguardsStatement", existing.safeguardsStatement());
            snapshot.put("parentAssistanceContacts", existing.parentAssistanceContacts());
            snapshot.put("finalizedByUserId", actorUserId);
            snapshot.put("finalizedAtUtc", now.toString());

            String canonicalJson = JSON.writeValueAsString(snapshot);
            String sha256Hex = sha256Hex(canonicalJson);
            Instant portalDelivered = deliverToPortal ? now : null;

            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.sped_prior_written_notices
                    SET status = N'finalized',
                        finalized_snapshot_json = ?,
                        snapshot_sha256_hex = ?,
                        finalized_by_user_id = ?,
                        finalized_at = ?,
                        delivered_to_portal_at = ?,
                        delivery_method = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setString(1, canonicalJson);
                ps.setString(2, sha256Hex);
                ps.setLong(3, actorUserId);
                setUtcDateTime(ps, 4, now);
                setUtcDateTime(ps, 5, portalDelivered);
                ps.setString(6, method);
                ps.setLong(7, pwnId);
                ps.executeUpdate();
            }
            return null;
        });

        return loadPwnById(JdbcClient.create(ds), pwnId)
                .orElseThrow(() -> new SpedNotFoundException("Prior Written Notice " + pwnId + " not found"));
    }

    public PriorWrittenNotice getPwn(DataSource ds, long actorUserId, long pwnId) {
        Objects.requireNonNull(ds, "ds");
        PriorWrittenNotice pwn = loadPwnById(JdbcClient.create(ds), pwnId)
                .orElseThrow(() -> new SpedNotFoundException("Prior Written Notice " + pwnId + " not found"));
        requireStudentDocumentViewAccess(ds, actorUserId, pwn.studentId());
        return pwn;
    }

    public List<PriorWrittenNotice> listPwnsForStudent(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        requireStudentDocumentViewAccess(ds, actorUserId, studentId);
        return JdbcClient.create(ds)
                .sql(PWN_SELECT_SQL + " WHERE p.student_id = ? ORDER BY p.created_at DESC, p.id DESC")
                .param(studentId)
                .query((rs, n) -> mapPwn(rs))
                .list();
    }

    /**
     * Builds the multilingual ({@code en}/{@code es}/{@code ar} RTL/{@code bn}) {@link PwnPrintView} model
     * for staff printing or PDF mapping in the web layer.
     */
    public PwnPrintView buildPwnPrintView(DataSource ds, String districtName, long actorUserId, long pwnId) {
        Objects.requireNonNull(ds, "ds");
        PriorWrittenNotice pwn = getPwn(ds, actorUserId, pwnId);
        return assemblePwnPrintView(JdbcClient.create(ds), districtName, pwn);
    }

    /** Builds a portal-authorized {@link PwnPrintView} strictly for finalized, portal-delivered notices. */
    PwnPrintView buildPwnPrintViewForPortal(DataSource ds, String districtName, long studentId, long pwnId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        PriorWrittenNotice pwn = loadPwnById(jdbc, pwnId)
                .filter(p -> p.studentId() == studentId && p.isFinalized() && p.deliveredToPortalAt() != null)
                .orElseThrow(() -> new SpedNotFoundException("Prior Written Notice " + pwnId + " not available"));
        return assemblePwnPrintView(jdbc, districtName, pwn);
    }

    // ---- Procedural Safeguards Delivery Log ------------------------------------------------------------

    public ProceduralSafeguardsLog logProceduralSafeguards(
            DataSource ds, long actorUserId, LogProceduralSafeguardsCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        String trigger = normalizeEnum(cmd.triggerEvent(), VALID_SAFEGUARDS_TRIGGERS, "trigger_event");
        String method = normalizeEnum(cmd.deliveryMethod(), VALID_DELIVERY_METHODS, "delivery_method");
        String lang = cmd.languageCode() == null || cmd.languageCode().isBlank()
                ? "en"
                : normalizeEnum(cmd.languageCode(), VALID_LANGUAGES, "language_code");
        LocalDate deliveredOn = cmd.deliveredOn() != null ? cmd.deliveredOn() : LocalDate.now();

        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = cmd.schoolId() != null && cmd.schoolId() > 0
                ? cmd.schoolId()
                : resolveStudentSchoolId(jdbc, cmd.studentId());
        accessService.requireStudentComplianceAccess(
                ds, actorUserId, cmd.studentId(), schoolId, SpedAccessService.PERM_COMPLIANCE_NOTICES);

        long logId = inAuditedTx(ds, actorUserId, null, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.sped_procedural_safeguards_logs (
                        student_id, school_id, trigger_event, delivery_method, language_code,
                        delivered_on, guardian_id, linked_pwn_id, recorded_by_user_id
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, cmd.studentId());
                ps.setLong(2, schoolId);
                ps.setString(3, trigger);
                ps.setString(4, method);
                ps.setString(5, lang);
                ps.setDate(6, Date.valueOf(deliveredOn));
                setNullableLong(ps, 7, cmd.guardianId());
                setNullableLong(ps, 8, cmd.linkedPwnId());
                ps.setLong(9, actorUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into sped_procedural_safeguards_logs returned no key");
                    }
                    return keys.getLong(1);
                }
            }
        });

        return JdbcClient.create(ds)
                .sql("""
                        SELECT l.id, l.student_id, l.school_id, l.trigger_event, l.delivery_method,
                               l.language_code, l.delivered_on, l.guardian_id, l.linked_pwn_id,
                               l.recorded_by_user_id, u.display_name AS recorded_by_name, l.created_at
                        FROM dbo.sped_procedural_safeguards_logs l
                        LEFT JOIN dbo.users u ON u.id = l.recorded_by_user_id
                        WHERE l.id = ?
                        """)
                .param(logId)
                .query((rs, n) -> mapSafeguards(rs))
                .single();
    }

    public List<ProceduralSafeguardsLog> listProceduralSafeguardsForStudent(
            DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        requireStudentDocumentViewAccess(ds, actorUserId, studentId);
        return listProceduralSafeguardsInternal(JdbcClient.create(ds), studentId);
    }

    List<ProceduralSafeguardsLog> listProceduralSafeguardsInternal(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT l.id, l.student_id, l.school_id, l.trigger_event, l.delivery_method,
                               l.language_code, l.delivered_on, l.guardian_id, l.linked_pwn_id,
                               l.recorded_by_user_id, u.display_name AS recorded_by_name, l.created_at
                        FROM dbo.sped_procedural_safeguards_logs l
                        LEFT JOIN dbo.users u ON u.id = l.recorded_by_user_id
                        WHERE l.student_id = ?
                        ORDER BY l.delivered_on DESC, l.id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> mapSafeguards(rs))
                .list();
    }

    // ---- Append-Only Wet-Ink & Portal Electronic Consent Signatures ------------------------------------

    /**
     * Records a staff-logged wet-ink consent signature into append-only {@code dbo.sped_consent_signatures},
     * enforcing Age-18 Transfer of Rights and guardian custody/{@code no_contact} restrictions.
     */
    public ConsentSignature recordWetInkConsent(
            DataSource ds, long actorUserId, RecordWetInkConsentCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        String purpose = normalizeEnum(cmd.consentPurpose(), VALID_CONSENT_PURPOSES, "consent_purpose");
        String decision = normalizeEnum(cmd.decision(), VALID_CONSENT_DECISIONS, "decision");
        String channel = (cmd.captureChannel() == null || cmd.captureChannel().isBlank())
                ? "in_person_wet_ink_logged"
                : normalizeEnum(cmd.captureChannel(), VALID_WET_INK_CHANNELS, "capture_channel");
        String signerRole = normalizeEnum(cmd.signerRole(), VALID_SIGNER_ROLES, "signer_role");
        String typedName = requireTrimmed(cmd.typedSignatureName(), "typed_signature_name", 200);
        String lang = cmd.languageCode() == null || cmd.languageCode().isBlank()
                ? "en"
                : normalizeEnum(cmd.languageCode(), VALID_LANGUAGES, "language_code");
        String docText = requireTrimmed(cmd.documentText(), "document_text", 20_000);

        JdbcClient jdbc = JdbcClient.create(ds);
        StudentRightsContext ctx = loadStudentRightsContext(jdbc, cmd.studentId(), cmd.supportPlanId());
        long schoolId = cmd.schoolId() != null && cmd.schoolId() > 0 ? cmd.schoolId() : ctx.schoolId();
        accessService.requireStudentComplianceAccess(
                ds, actorUserId, cmd.studentId(), schoolId, SpedAccessService.PERM_COMPLIANCE_NOTICES);

        boolean age18Transferred = ctx.adultStudent() && !ctx.courtGuardianshipOnFile();
        if (age18Transferred && "guardian".equals(signerRole)) {
            throw new SpedAccessDeniedException(
                    "IDEA/FERPA rights transferred to adult student at age 18; guardian cannot sign without court guardianship on file");
        }
        if (cmd.signerGuardianId() != null) {
            verifyGuardianLegalSigningRights(jdbc, cmd.studentId(), cmd.signerGuardianId());
        }

        String lockKey = "sped:consent:student:" + cmd.studentId() + ":" + purpose;
        return insertConsentSignature(
                ds,
                actorUserId,
                lockKey,
                cmd.studentId(),
                schoolId,
                purpose,
                cmd.supportPlanId(),
                cmd.evaluationId(),
                cmd.pwnId(),
                cmd.meetingId(),
                decision,
                channel,
                signerRole,
                null,
                cmd.signerGuardianId(),
                typedName,
                age18Transferred && "adult_student".equals(signerRole),
                lang,
                docText,
                null,
                null,
                actorUserId);
    }

    /**
     * Submits a Parent or Adult-Student Portal electronic consent signature into append-only
     * {@code dbo.sped_consent_signatures}, enforcing:
     * <ol>
     *   <li>{@code dbo.sped_district_settings.allow_portal_esignature = 1};</li>
     *   <li>Active user, active guardian link ({@code ended_at IS NULL}), {@code educational_rights != 0},
     *       and absence of {@code no_contact} in {@code flags_json};</li>
     *   <li>IDEA/FERPA Age-18 Transfer of Rights ({@code 34 CFR 300.520}): once age 18, ONLY the adult student
     *       may sign unless {@code dbo.plan_transition_plans.court_guardianship_on_file = 1};</li>
     *   <li>Canonical document and receipt SHA-256 hashes.</li>
     * </ol>
     */
    public ConsentSignature submitPortalConsentSignature(
            DataSource ds, long actorUserId, SubmitPortalConsentCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        if (!settingsService.getSettings(ds).allowPortalEsignature()) {
            throw new SpedValidationException("Portal electronic consent signatures are disabled by district policy");
        }

        String purpose = normalizeEnum(cmd.consentPurpose(), VALID_CONSENT_PURPOSES, "consent_purpose");
        String decision = normalizeEnum(cmd.decision(), VALID_CONSENT_DECISIONS, "decision");
        String typedName = requireTrimmed(cmd.typedSignatureName(), "typed_signature_name", 200);
        String lang = cmd.languageCode() == null || cmd.languageCode().isBlank()
                ? "en"
                : normalizeEnum(cmd.languageCode(), VALID_LANGUAGES, "language_code");
        String docText = requireTrimmed(cmd.documentText(), "document_text", 20_000);
        String clientIp = cleanMax(cmd.clientIp(), 45);
        String sessionHash = cleanMax(cmd.sessionIdHash(), 64);
        if (sessionHash != null && sessionHash.length() != 64) {
            sessionHash = sha256Hex(sessionHash);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        Integer activeUser = jdbc.sql("SELECT COUNT(*) FROM dbo.users WHERE id = ? AND status = N'active'")
                .param(actorUserId)
                .query(Integer.class)
                .single();
        if (activeUser == null || activeUser == 0) {
            throw new SpedAccessDeniedException("Signer account is inactive or not found");
        }

        StudentRightsContext ctx = loadStudentRightsContext(jdbc, cmd.studentId(), cmd.supportPlanId());
        boolean age18Transferred = ctx.adultStudent() && !ctx.courtGuardianshipOnFile();

        boolean isOwnStudentAccount = ctx.portalUserId() != null && ctx.portalUserId().longValue() == actorUserId;
        Optional<Long> guardianIdOpt = jdbc.sql("SELECT TOP (1) id FROM dbo.guardians WHERE user_id = ? ORDER BY id ASC")
                .param(actorUserId)
                .query(Long.class)
                .optional();

        String signerRole;
        Long signerGuardianId;
        boolean rightsTransferredFlag;

        if (age18Transferred) {
            // 34 CFR 300.520: Once age 18 without court guardianship, ONLY the adult student may execute IDEA consent.
            if (!isOwnStudentAccount) {
                throw new SpedAccessDeniedException(
                        "Educational decision-making rights transferred to the adult student at age 18; "
                                + "guardian cannot execute IDEA consent without court_guardianship_on_file = 1");
            }
            signerRole = "adult_student";
            signerGuardianId = null;
            rightsTransferredFlag = true;
        } else {
            if (isOwnStudentAccount && guardianIdOpt.isEmpty()) {
                throw new SpedAccessDeniedException(
                        "Minor students (or students under court guardianship) cannot independently sign IDEA consent");
            }
            if (guardianIdOpt.isEmpty()) {
                throw new SpedAccessDeniedException("Signed-in user is not an authorized guardian for this student");
            }
            long guardianId = guardianIdOpt.get();
            verifyGuardianLegalSigningRights(jdbc, cmd.studentId(), guardianId);
            signerRole = ctx.adultStudent() && ctx.courtGuardianshipOnFile() ? "court_guardian" : "guardian";
            signerGuardianId = guardianId;
            rightsTransferredFlag = false;
        }

        String lockKey = "sped:consent:student:" + cmd.studentId() + ":" + purpose;
        return insertConsentSignature(
                ds,
                actorUserId,
                lockKey,
                cmd.studentId(),
                ctx.schoolId(),
                purpose,
                cmd.supportPlanId(),
                cmd.evaluationId(),
                cmd.pwnId(),
                cmd.meetingId(),
                decision,
                "portal_esign",
                signerRole,
                actorUserId,
                signerGuardianId,
                typedName,
                rightsTransferredFlag,
                lang,
                docText,
                clientIp,
                sessionHash,
                actorUserId);
    }

    public List<ConsentSignature> listConsentSignaturesForStudent(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        requireStudentDocumentViewAccess(ds, actorUserId, studentId);
        return listConsentSignaturesInternal(JdbcClient.create(ds), studentId);
    }

    List<ConsentSignature> listConsentSignaturesInternal(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT id, student_id, school_id, consent_purpose, support_plan_id, evaluation_id,
                               pwn_id, meeting_id, decision, capture_channel, signer_role,
                               signer_user_id, signer_guardian_id, typed_signature_name,
                               age18_rights_transferred, language_code, document_sha256_hex,
                               receipt_sha256_hex, client_ip, session_id_hash, recorded_by_user_id, signed_at
                        FROM dbo.sped_consent_signatures
                        WHERE student_id = ?
                        ORDER BY signed_at DESC, id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> mapConsent(rs))
                .list();
    }

    // ---- Shared Rights / Custody Checks (also used by SpedPortalService) -------------------------------

    record StudentRightsContext(
            long studentId,
            long schoolId,
            String fullName,
            LocalDate birthDate,
            boolean adultStudent,
            boolean courtGuardianshipOnFile,
            Long portalUserId) {}

    StudentRightsContext loadStudentRightsContext(JdbcClient jdbc, long studentId, Long supportPlanId) {
        record StuRow(long id, long schoolId, String fullName, LocalDate birthDate, String customFieldsJson) {}
        StuRow stu = jdbc.sql("""
                        SELECT id, school_id, first_name + N' ' + last_name AS full_name,
                               birth_date, custom_fields_json
                        FROM dbo.students
                        WHERE id = ?
                        """)
                .param(studentId)
                .query((rs, n) -> new StuRow(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getString("full_name"),
                        localDate(rs.getDate("birth_date")),
                        rs.getString("custom_fields_json")))
                .optional()
                .orElseThrow(() -> new SpedNotFoundException("Student " + studentId + " not found"));

        LocalDate today = portalAccessService.todayInDistrictZone();
        boolean adult = PortalAccessService.isAdultStudent(stu.birthDate(), today);

        Integer guardianshipCount;
        if (supportPlanId != null && supportPlanId > 0) {
            guardianshipCount = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.plan_transition_plans
                            WHERE student_id = ? AND support_plan_id = ? AND court_guardianship_on_file = 1
                            """)
                    .params(studentId, supportPlanId)
                    .query(Integer.class)
                    .single();
        } else {
            guardianshipCount = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.plan_transition_plans ptp
                            JOIN dbo.support_plans sp ON sp.id = ptp.support_plan_id
                            WHERE ptp.student_id = ?
                              AND ptp.court_guardianship_on_file = 1
                              AND sp.status <> N'exited'
                            """)
                    .param(studentId)
                    .query(Integer.class)
                    .single();
        }
        boolean courtGuardianship = guardianshipCount != null && guardianshipCount > 0;
        Long portalUserId = extractPortalUserId(stu.customFieldsJson());
        return new StudentRightsContext(
                stu.id(), stu.schoolId(), stu.fullName(), stu.birthDate(), adult, courtGuardianship, portalUserId);
    }

    boolean guardianHasLegalSigningRights(JdbcClient jdbc, long studentId, long guardianId) {
        record Link(Boolean educationalRights, String flagsJson) {}
        Optional<Link> linkOpt = jdbc.sql("""
                        SELECT TOP (1) educational_rights, flags_json
                        FROM dbo.student_guardians
                        WHERE student_id = ?
                          AND guardian_id = ?
                          AND ended_at IS NULL
                        ORDER BY id DESC
                        """)
                .params(studentId, guardianId)
                .query((rs, n) -> {
                    boolean er = rs.getBoolean("educational_rights");
                    Boolean erObj = rs.wasNull() ? null : er;
                    return new Link(erObj, rs.getString("flags_json"));
                })
                .optional();
        if (linkOpt.isEmpty()) {
            return false;
        }
        Link link = linkOpt.get();
        if (Boolean.FALSE.equals(link.educationalRights())) {
            return false;
        }
        if (containsNoContactFlag(link.flagsJson())) {
            return false;
        }
        GuardianPortalFlags flags = GuardianPortalFlags.fromLink(link.educationalRights(), link.flagsJson());
        return flags.hasPortalAccess();
    }

    private void verifyGuardianLegalSigningRights(JdbcClient jdbc, long studentId, long guardianId) {
        if (!guardianHasLegalSigningRights(jdbc, studentId, guardianId)) {
            throw new SpedAccessDeniedException(
                    "Guardian " + guardianId + " lacks active educational signing rights or has a no_contact restriction for student "
                            + studentId);
        }
    }

    static boolean containsNoContactFlag(String flagsJson) {
        if (flagsJson == null || flagsJson.isBlank()) {
            return false;
        }
        return flagsJson.toLowerCase(Locale.ROOT).contains("no_contact");
    }

    private static Long extractPortalUserId(String customFieldsJson) {
        if (customFieldsJson == null || customFieldsJson.isBlank()) {
            return null;
        }
        try {
            Map<String, Object> fields = JSON.readValue(customFieldsJson, MAP_TYPE);
            Object val = fields.get(PORTAL_USER_ID_JSON_KEY);
            if (val instanceof Number num) {
                return num.longValue();
            }
            if (val instanceof String s && !s.isBlank()) {
                return Long.parseLong(s.trim());
            }
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private ConsentSignature insertConsentSignature(
            DataSource ds,
            long actorUserId,
            String lockKey,
            long studentId,
            long schoolId,
            String purpose,
            Long supportPlanId,
            Long evaluationId,
            Long pwnId,
            Long meetingId,
            String decision,
            String channel,
            String signerRole,
            Long signerUserId,
            Long signerGuardianId,
            String typedName,
            boolean age18RightsTransferred,
            String lang,
            String documentText,
            String clientIp,
            String sessionIdHash,
            Long recordedByUserId) {
        Instant signedAt = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        String docSha = sha256Hex(documentText);
        String receiptCanonical = studentId + "|" + purpose + "|" + decision + "|" + signerRole
                + "|" + typedName + "|" + docSha + "|" + signedAt;
        String receiptSha = sha256Hex(receiptCanonical);

        long id = inAuditedTx(ds, actorUserId, lockKey, conn -> {
            long insertedId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.sped_consent_signatures (
                        student_id, school_id, consent_purpose, support_plan_id, evaluation_id,
                        pwn_id, meeting_id, decision, capture_channel, signer_role,
                        signer_user_id, signer_guardian_id, typed_signature_name,
                        age18_rights_transferred, language_code, document_sha256_hex,
                        receipt_sha256_hex, client_ip, session_id_hash, recorded_by_user_id, signed_at
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentId);
                ps.setLong(2, schoolId);
                ps.setString(3, purpose);
                setNullableLong(ps, 4, supportPlanId);
                setNullableLong(ps, 5, evaluationId);
                setNullableLong(ps, 6, pwnId);
                setNullableLong(ps, 7, meetingId);
                ps.setString(8, decision);
                ps.setString(9, channel);
                ps.setString(10, signerRole);
                setNullableLong(ps, 11, signerUserId);
                setNullableLong(ps, 12, signerGuardianId);
                ps.setString(13, typedName);
                ps.setBoolean(14, age18RightsTransferred);
                ps.setString(15, lang);
                ps.setString(16, docSha);
                ps.setString(17, receiptSha);
                setNullableString(ps, 18, clientIp);
                setNullableString(ps, 19, sessionIdHash);
                setNullableLong(ps, 20, recordedByUserId);
                setUtcDateTime(ps, 21, signedAt);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into sped_consent_signatures returned no key");
                    }
                    insertedId = keys.getLong(1);
                }
            }

            if (supportPlanId != null
                    && ("initial_iep_services".equals(purpose)
                            || "annual_iep_ack".equals(purpose)
                            || "section_504_plan".equals(purpose))) {
                String planConsentStatus = switch (decision) {
                    case "consented", "acknowledged" -> "consented";
                    case "partial_consent" -> "partial_consent";
                    case "declined", "revoked" -> "declined";
                    default -> "pending";
                };
                try (PreparedStatement updPlan = conn.prepareStatement("""
                        UPDATE dbo.support_plans
                        SET parent_consent_status = ?,
                            parent_consented_at = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND student_id = ?
                        """)) {
                    updPlan.setString(1, planConsentStatus);
                    setUtcDateTime(updPlan, 2, signedAt);
                    updPlan.setLong(3, supportPlanId);
                    updPlan.setLong(4, studentId);
                    updPlan.executeUpdate();
                }
            }
            return insertedId;
        });

        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, student_id, school_id, consent_purpose, support_plan_id, evaluation_id,
                               pwn_id, meeting_id, decision, capture_channel, signer_role,
                               signer_user_id, signer_guardian_id, typed_signature_name,
                               age18_rights_transferred, language_code, document_sha256_hex,
                               receipt_sha256_hex, client_ip, session_id_hash, recorded_by_user_id, signed_at
                        FROM dbo.sped_consent_signatures
                        WHERE id = ?
                        """)
                .param(id)
                .query((rs, n) -> mapConsent(rs))
                .single();
    }

    // ---- Internal queries & mapping --------------------------------------------------------------------

    private void requireStudentDocumentViewAccess(DataSource ds, long actorUserId, long studentId) {
        SpedAccessDecision planDecision = accessService.evaluateStudentAccess(ds, actorUserId, studentId);
        if (planDecision.tier().canViewFullPlan()) {
            return;
        }
        long schoolId = resolveStudentSchoolId(JdbcClient.create(ds), studentId);
        accessService.requireStudentComplianceAccess(
                ds, actorUserId, studentId, schoolId, SpedAccessService.PERM_COMPLIANCE_NOTICES);
    }

    private PwnPrintView assemblePwnPrintView(JdbcClient jdbc, String districtName, PriorWrittenNotice pwn) {
        String resolvedDistrict = (districtName == null || districtName.isBlank())
                ? jdbc.sql("SELECT TOP (1) name FROM dbo.districts ORDER BY id ASC")
                        .query(String.class).optional().orElse("Hydrogen District")
                : districtName;
        record Header(String schoolName, String sisId, String fullName, String gradeLevel) {}
        Header header = jdbc.sql("""
                        SELECT sc.name AS school_name, st.sis_id,
                               st.first_name + N' ' + st.last_name AS full_name, st.grade_level
                        FROM dbo.students st
                        JOIN dbo.schools sc ON sc.id = ?
                        WHERE st.id = ?
                        """)
                .params(pwn.schoolId(), pwn.studentId())
                .query((rs, n) -> new Header(
                        rs.getString("school_name"),
                        rs.getString("sis_id"),
                        rs.getString("full_name"),
                        rs.getString("grade_level")))
                .optional()
                .orElse(new Header("", "", "", ""));

        return new PwnPrintView(
                pwn.id(),
                resolvedDistrict,
                header.schoolName(),
                pwn.studentId(),
                header.sisId(),
                header.fullName(),
                header.gradeLevel(),
                pwn.noticeActionCategory(),
                pwn.status(),
                pwn.languageCode(),
                "ar".equalsIgnoreCase(pwn.languageCode()),
                pwn.actionProposedOrRefused(),
                pwn.explanationWhy(),
                pwn.evaluationBasis(),
                pwn.otherOptionsConsidered(),
                pwn.otherRelevantFactors(),
                pwn.safeguardsStatement(),
                pwn.parentAssistanceContacts(),
                pwn.snapshotSha256Hex(),
                pwn.finalizedByName(),
                pwn.finalizedAt(),
                pwn.createdAt());
    }

    private <T> T inAuditedTx(
            DataSource ds,
            long actorUserId,
            String lockKey,
            ActorContextConnection.ConnectionCallback<T> work) {
        if (lockKey != null && appLockService != null) {
            return appLockService.withTransactionLock(ds, lockKey, LOCK_TIMEOUT_SECONDS, jdbc -> {
                try {
                    return new ActorContextConnection(ds).callAs(actorUserId, work);
                } catch (SQLException e) {
                    throw new IllegalStateException("Special Programs compliance document write failed", e);
                }
            });
        }
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        return tx.execute(status -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, work);
            } catch (SQLException e) {
                throw new IllegalStateException("Special Programs compliance document write failed", e);
            }
        });
    }

    private static final String MEETING_SELECT_SQL = """
            SELECT m.id, m.student_id, m.school_id, m.support_plan_id, m.evaluation_id, m.mdr_review_id,
                   m.meeting_type, m.status, m.scheduled_start_utc, m.scheduled_end_utc,
                   m.location_or_mode, m.interpreter_language_code, m.invitation_sent_at,
                   m.invitation_attempt_count, m.parent_participation_mode, m.held_on,
                   m.facilitator_user_id, u.display_name AS facilitator_name, m.minutes_summary,
                   m.created_at, m.updated_at
            FROM dbo.sped_meetings m
            LEFT JOIN dbo.users u ON u.id = m.facilitator_user_id
            """;

    private static final String PWN_SELECT_SQL = """
            SELECT p.id, p.student_id, p.school_id, p.support_plan_id, p.referral_id, p.evaluation_id,
                   p.mdr_review_id, p.notice_action_category, p.status, p.language_code,
                   p.action_proposed_or_refused, p.explanation_why, p.evaluation_basis,
                   p.other_options_considered, p.other_relevant_factors, p.safeguards_statement,
                   p.parent_assistance_contacts, p.finalized_snapshot_json, p.snapshot_sha256_hex,
                   p.finalized_by_user_id, u.display_name AS finalized_by_name, p.finalized_at,
                   p.delivered_to_portal_at, p.delivery_method, p.created_by_user_id,
                   p.created_at, p.updated_at
            FROM dbo.sped_prior_written_notices p
            LEFT JOIN dbo.users u ON u.id = p.finalized_by_user_id
            """;

    private Optional<SpedMeeting> loadMeetingById(JdbcClient jdbc, long id) {
        return jdbc.sql(MEETING_SELECT_SQL + " WHERE m.id = ?").param(id).query((rs, n) -> mapMeeting(rs)).optional();
    }

    private Optional<PriorWrittenNotice> loadPwnById(JdbcClient jdbc, long id) {
        return jdbc.sql(PWN_SELECT_SQL + " WHERE p.id = ?").param(id).query((rs, n) -> mapPwn(rs)).optional();
    }

    private Optional<PriorWrittenNotice> loadPwnByIdOnConn(java.sql.Connection conn, long id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(PWN_SELECT_SQL + " WHERE p.id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapPwn(rs)) : Optional.empty();
            }
        }
    }

    List<PriorWrittenNotice> listPortalPwnsInternal(JdbcClient jdbc, long studentId) {
        return jdbc.sql(PWN_SELECT_SQL
                        + " WHERE p.student_id = ? AND p.status = N'finalized' AND p.delivered_to_portal_at IS NOT NULL"
                        + " ORDER BY p.finalized_at DESC, p.id DESC")
                .param(studentId)
                .query((rs, n) -> mapPwn(rs))
                .list();
    }

    List<SpedMeeting> listPortalMeetingsInternal(JdbcClient jdbc, long studentId) {
        return jdbc.sql(MEETING_SELECT_SQL
                        + " WHERE m.student_id = ? AND m.status IN (N'scheduled', N'rescheduled')"
                        + " ORDER BY m.scheduled_start_utc ASC, m.id ASC")
                .param(studentId)
                .query((rs, n) -> mapMeeting(rs))
                .list();
    }

    private static SpedMeeting mapMeeting(ResultSet rs) throws SQLException {
        return new SpedMeeting(
                rs.getLong("id"),
                rs.getLong("student_id"),
                rs.getLong("school_id"),
                nullableLong(rs, "support_plan_id"),
                nullableLong(rs, "evaluation_id"),
                nullableLong(rs, "mdr_review_id"),
                rs.getString("meeting_type"),
                rs.getString("status"),
                utcInstant(rs, "scheduled_start_utc"),
                utcInstant(rs, "scheduled_end_utc"),
                rs.getString("location_or_mode"),
                rs.getString("interpreter_language_code"),
                utcInstant(rs, "invitation_sent_at"),
                rs.getInt("invitation_attempt_count"),
                rs.getString("parent_participation_mode"),
                localDate(rs.getDate("held_on")),
                rs.getLong("facilitator_user_id"),
                rs.getString("facilitator_name"),
                rs.getString("minutes_summary"),
                utcInstant(rs, "created_at"),
                utcInstant(rs, "updated_at"));
    }

    private static MeetingAttendanceEntry mapAttendance(ResultSet rs) throws SQLException {
        return new MeetingAttendanceEntry(
                rs.getLong("id"),
                rs.getLong("support_plan_id"),
                nullableLong(rs, "meeting_id"),
                nullableLong(rs, "user_id"),
                rs.getString("external_name"),
                rs.getString("member_name"),
                rs.getString("role_label"),
                rs.getString("idea_required_role"),
                rs.getString("attendance_status"),
                localDate(rs.getDate("attended_on")),
                rs.getBoolean("excusal_written_consent"),
                rs.getBoolean("excusal_input_submitted"),
                rs.getString("excusal_reason"));
    }

    private static PriorWrittenNotice mapPwn(ResultSet rs) throws SQLException {
        return new PriorWrittenNotice(
                rs.getLong("id"),
                rs.getLong("student_id"),
                rs.getLong("school_id"),
                nullableLong(rs, "support_plan_id"),
                nullableLong(rs, "referral_id"),
                nullableLong(rs, "evaluation_id"),
                nullableLong(rs, "mdr_review_id"),
                rs.getString("notice_action_category"),
                rs.getString("status"),
                rs.getString("language_code"),
                rs.getString("action_proposed_or_refused"),
                rs.getString("explanation_why"),
                rs.getString("evaluation_basis"),
                rs.getString("other_options_considered"),
                rs.getString("other_relevant_factors"),
                rs.getString("safeguards_statement"),
                rs.getString("parent_assistance_contacts"),
                rs.getString("finalized_snapshot_json"),
                rs.getString("snapshot_sha256_hex"),
                nullableLong(rs, "finalized_by_user_id"),
                rs.getString("finalized_by_name"),
                utcInstant(rs, "finalized_at"),
                utcInstant(rs, "delivered_to_portal_at"),
                rs.getString("delivery_method"),
                rs.getLong("created_by_user_id"),
                utcInstant(rs, "created_at"),
                utcInstant(rs, "updated_at"));
    }

    private static ProceduralSafeguardsLog mapSafeguards(ResultSet rs) throws SQLException {
        return new ProceduralSafeguardsLog(
                rs.getLong("id"),
                rs.getLong("student_id"),
                rs.getLong("school_id"),
                rs.getString("trigger_event"),
                rs.getString("delivery_method"),
                rs.getString("language_code"),
                localDate(rs.getDate("delivered_on")),
                nullableLong(rs, "guardian_id"),
                nullableLong(rs, "linked_pwn_id"),
                rs.getLong("recorded_by_user_id"),
                rs.getString("recorded_by_name"),
                utcInstant(rs, "created_at"));
    }

    private static ConsentSignature mapConsent(ResultSet rs) throws SQLException {
        return new ConsentSignature(
                rs.getLong("id"),
                rs.getLong("student_id"),
                rs.getLong("school_id"),
                rs.getString("consent_purpose"),
                nullableLong(rs, "support_plan_id"),
                nullableLong(rs, "evaluation_id"),
                nullableLong(rs, "pwn_id"),
                nullableLong(rs, "meeting_id"),
                rs.getString("decision"),
                rs.getString("capture_channel"),
                rs.getString("signer_role"),
                nullableLong(rs, "signer_user_id"),
                nullableLong(rs, "signer_guardian_id"),
                rs.getString("typed_signature_name"),
                rs.getBoolean("age18_rights_transferred"),
                rs.getString("language_code"),
                rs.getString("document_sha256_hex"),
                rs.getString("receipt_sha256_hex"),
                rs.getString("client_ip"),
                rs.getString("session_id_hash"),
                nullableLong(rs, "recorded_by_user_id"),
                utcInstant(rs, "signed_at"));
    }

    public static String sha256Hex(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static long resolveStudentSchoolId(JdbcClient jdbc, long studentId) {
        Optional<Long> openPrimary = jdbc.sql("""
                        SELECT TOP (1) e.school_id
                        FROM dbo.enrollments e
                        WHERE e.student_id = ? AND e.is_primary = 1 AND e.end_date IS NULL
                        ORDER BY e.start_date DESC, e.id DESC
                        """)
                .param(studentId)
                .query(Long.class)
                .optional();
        if (openPrimary.isPresent()) {
            return openPrimary.get();
        }
        return jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new SpedNotFoundException("Student " + studentId + " not found"));
    }

    private static String normalizeEnum(String raw, Set<String> allowed, String field) {
        if (raw == null || raw.isBlank()) {
            throw new SpedValidationException(field + " is required");
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(norm)) {
            throw new SpedValidationException("Invalid " + field + ": " + raw);
        }
        return norm;
    }

    private static String requireTrimmed(String raw, String field, int maxLen) {
        if (raw == null || raw.isBlank()) {
            throw new SpedValidationException(field + " is required");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLen) {
            throw new SpedValidationException(field + " must be at most " + maxLen + " characters");
        }
        return trimmed;
    }

    private static String cleanMax(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLen) {
            throw new SpedValidationException("Field exceeds maximum length of " + maxLen);
        }
        return trimmed;
    }

    private static LocalDate localDate(Date d) {
        return d == null ? null : d.toLocalDate();
    }

    private static Instant utcInstant(ResultSet rs, String col) throws SQLException {
        LocalDateTime ldt = rs.getObject(col, LocalDateTime.class);
        return ldt == null ? null : ldt.toInstant(ZoneOffset.UTC);
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long val = rs.getLong(col);
        return rs.wasNull() ? null : val;
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.BIGINT);
        } else {
            ps.setLong(idx, val);
        }
    }

    private static void setNullableDate(PreparedStatement ps, int idx, LocalDate val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.DATE);
        } else {
            ps.setDate(idx, Date.valueOf(val));
        }
    }

    private static void setNullableString(PreparedStatement ps, int idx, String val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, val);
        }
    }

    private static void setUtcDateTime(PreparedStatement ps, int idx, Instant instant) throws SQLException {
        if (instant == null) {
            ps.setNull(idx, Types.TIMESTAMP);
        } else {
            ps.setObject(idx, LocalDateTime.ofInstant(instant, ZoneOffset.UTC), Types.TIMESTAMP);
        }
    }
}
