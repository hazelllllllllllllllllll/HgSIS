package org.hydrogen.domain.ferpa;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.AmendmentRequestRow;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.CreateAmendmentRequest;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.CreateInspectionRequest;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.CreatePpraActivityRequest;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.DataRetentionPolicyRow;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.InspectionRequestRow;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.PpraActivityRow;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.RecordPpraConsentRequest;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.RecordStatementRequest;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.RegisterVendorDpaRequest;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.StatementOfDisagreementRow;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.StudentLegalHoldRow;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.StudentPpraConsentRow;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.StudentRecordRetentionRow;
import org.hydrogen.domain.ferpa.FerpaRightsAndRetentionModels.VendorDpaRow;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Domain service for FERPA parental/eligible-student rights, PPRA protected surveys, DTMB GS02 60-year
 * student record retention &amp; legal holds, and Vendor DPA / School Official verification ({@code V072}):
 * <ul>
 *   <li>45-day FERPA inspection request SLA &amp; destruction holds ({@code 34 CFR § 99.10});</li>
 *   <li>FERPA amendment decisions, hearing outcomes &amp; Statements of Disagreement ({@code 34 CFR §§ 99.20–99.22});</li>
 *   <li>PPRA 8-category survey opt-in / opt-out consent gating ({@code 20 U.S.C. § 1232h});</li>
 *   <li>DTMB GS02 {@code 2.1400A} 60-year CA-60 retention scheduling &amp; litigation/audit legal holds;</li>
 *   <li>Active signed Vendor DPA verification ({@code 34 CFR § 99.31(a)(1)(i)(B)}).</li>
 * </ul>
 */
@Service
public class FerpaRightsAndRetentionService {

    private static final int SQL_INVALID_OBJECT_NAME = 208;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    public FerpaRightsAndRetentionService() {}

    // ---- 1. FERPA 45-Day Inspection Requests & Destruction Holds (34 CFR § 99.10) ----------------------

    /**
     * Creates a FERPA record inspection request, automatically enforcing the statutory 45-calendar-day SLA
     * ({@code due_on = requestedOn.plusDays(45)}) and activating {@code destruction_hold_active = 1} so
     * requested education records cannot be purged while inspection is outstanding.
     */
    public InspectionRequestRow createInspectionRequest(
            DataSource ds, Long actorUserId, CreateInspectionRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        if (request.studentId() <= 0) {
            throw new IllegalArgumentException("studentId must be positive.");
        }
        String requesterName = requireTrimmed(request.requesterName(), "Requester name", 200);
        String relationship = requireTrimmed(request.requesterRelationship(), "Requester relationship", 64);
        LocalDate requestedOn = Objects.requireNonNull(request.requestedOn(), "requestedOn");
        String recordScope = requireTrimmed(request.recordScope(), "Record scope", 500);
        LocalDate dueOn = requestedOn.plusDays(FerpaRightsAndRetentionModels.INSPECTION_SLA_DAYS);

        long id = inOptionalActorContext(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.ferpa_inspection_requests
                        (student_id, requester_name, requester_relationship, requested_on, due_on,
                         record_scope, status, destruction_hold_active, created_by_user_id)
                    VALUES (?, ?, ?, ?, ?, ?, N'open', 1, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, request.studentId());
                ps.setString(2, requesterName);
                ps.setString(3, relationship);
                ps.setDate(4, Date.valueOf(requestedOn));
                ps.setDate(5, Date.valueOf(dueOn));
                ps.setString(6, recordScope);
                setNullableLong(ps, 7, validUserId(actorUserId));
                ps.executeUpdate();
                return readGeneratedId(ps, "dbo.ferpa_inspection_requests");
            }
        });

        return loadInspectionRequest(ds, id);
    }

    /**
     * Marks an open FERPA inspection request fulfilled and releases its inspection destruction hold.
     */
    public InspectionRequestRow fulfillInspectionRequest(
            DataSource ds, Long actorUserId, long requestId, LocalDate fulfilledOn, String notes) {
        Objects.requireNonNull(ds, "ds");
        if (requestId <= 0) {
            throw new IllegalArgumentException("requestId must be positive.");
        }
        LocalDate date = Objects.requireNonNull(fulfilledOn, "fulfilledOn");
        String cleanNotes = optionalTrimmed(notes, "Fulfillment notes", 1000);

        int updated = inOptionalActorContext(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.ferpa_inspection_requests
                    SET status = N'fulfilled',
                        destruction_hold_active = 0,
                        fulfilled_on = ?,
                        fulfillment_notes = ?,
                        handled_by_user_id = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                      AND status COLLATE DATABASE_DEFAULT = N'open'
                    """)) {
                ps.setDate(1, Date.valueOf(date));
                setNullableString(ps, 2, cleanNotes);
                setNullableLong(ps, 3, validUserId(actorUserId));
                ps.setLong(4, requestId);
                return ps.executeUpdate();
            }
        });
        if (updated == 0) {
            throw new IllegalStateException("Open FERPA inspection request not found: " + requestId);
        }
        return loadInspectionRequest(ds, requestId);
    }

    /**
     * Marks an open FERPA inspection request withdrawn and releases its inspection destruction hold.
     */
    public InspectionRequestRow withdrawInspectionRequest(
            DataSource ds, Long actorUserId, long requestId, String notes) {
        Objects.requireNonNull(ds, "ds");
        if (requestId <= 0) {
            throw new IllegalArgumentException("requestId must be positive.");
        }
        String cleanNotes = optionalTrimmed(notes, "Withdrawal notes", 1000);

        int updated = inOptionalActorContext(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.ferpa_inspection_requests
                    SET status = N'withdrawn',
                        destruction_hold_active = 0,
                        fulfillment_notes = ?,
                        handled_by_user_id = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                      AND status COLLATE DATABASE_DEFAULT = N'open'
                    """)) {
                setNullableString(ps, 1, cleanNotes);
                setNullableLong(ps, 2, validUserId(actorUserId));
                ps.setLong(3, requestId);
                return ps.executeUpdate();
            }
        });
        if (updated == 0) {
            throw new IllegalStateException("Open FERPA inspection request not found: " + requestId);
        }
        return loadInspectionRequest(ds, requestId);
    }

    public List<InspectionRequestRow> listInspectionRequests(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (studentId <= 0) {
            return List.of();
        }
        try {
            return JdbcClient.create(ds)
                    .sql("""
                            SELECT id, student_id, requester_name, requester_relationship, requested_on, due_on,
                                   record_scope, status, destruction_hold_active, fulfilled_on, fulfillment_notes,
                                   handled_by_user_id, created_at
                            FROM dbo.ferpa_inspection_requests
                            WHERE student_id = ?
                            ORDER BY requested_on DESC, id DESC
                            """)
                    .param(studentId)
                    .query(FerpaRightsAndRetentionService::mapInspectionRow)
                    .list();
        } catch (DataAccessException ex) {
            if (isMissingObject(ex)) {
                return List.of();
            }
            throw ex;
        }
    }

    /**
     * Returns {@code true} if the student has ANY active FERPA inspection destruction hold
     * ({@code 34 CFR § 99.10(e)}) OR any active litigation/audit legal hold in {@code dbo.student_legal_holds}.
     */
    public boolean hasActiveDestructionOrLegalHold(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (studentId <= 0) {
            return false;
        }
        try {
            Integer count = JdbcClient.create(ds)
                    .sql("""
                            SELECT
                                (SELECT COUNT(*) FROM dbo.ferpa_inspection_requests
                                 WHERE student_id = ?
                                   AND status COLLATE DATABASE_DEFAULT = N'open'
                                   AND destruction_hold_active = 1)
                              + (SELECT COUNT(*) FROM dbo.student_legal_holds
                                 WHERE student_id = ?
                                   AND hold_active = 1)
                            """)
                    .params(studentId, studentId)
                    .query(Integer.class)
                    .single();
            return count != null && count > 0;
        } catch (DataAccessException ex) {
            if (isMissingObject(ex)) {
                return false;
            }
            throw ex;
        }
    }

    // ---- 2. FERPA Amendments & Statements of Disagreement (34 CFR §§ 99.20–99.22) ----------------------

    public AmendmentRequestRow createAmendmentRequest(
            DataSource ds, Long actorUserId, CreateAmendmentRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        if (request.studentId() <= 0) {
            throw new IllegalArgumentException("studentId must be positive.");
        }
        String requesterName = requireTrimmed(request.requesterName(), "Requester name", 200);
        String relationship = requireTrimmed(request.requesterRelationship(), "Requester relationship", 64);
        String category = requireTrimmed(request.contestedRecordCategory(), "Contested record category", 120);
        String detail = requireTrimmed(request.contestedDetail(), "Contested detail", 2000);
        String requestedChange = requireTrimmed(request.requestedChange(), "Requested change", 2000);
        LocalDate requestedOn = Objects.requireNonNull(request.requestedOn(), "requestedOn");

        long id = inOptionalActorContext(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.ferpa_amendment_requests
                        (student_id, requester_name, requester_relationship, contested_record_category,
                         contested_detail, requested_change, requested_on, status, created_by_user_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, N'pending', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, request.studentId());
                ps.setString(2, requesterName);
                ps.setString(3, relationship);
                ps.setString(4, category);
                ps.setString(5, detail);
                ps.setString(6, requestedChange);
                ps.setDate(7, Date.valueOf(requestedOn));
                setNullableLong(ps, 8, validUserId(actorUserId));
                ps.executeUpdate();
                return readGeneratedId(ps, "dbo.ferpa_amendment_requests");
            }
        });
        return loadAmendmentRequest(ds, id);
    }

    public AmendmentRequestRow decideAmendmentRequest(
            DataSource ds, Long actorUserId, long requestId, boolean approved, LocalDate decisionOn, String rationale) {
        Objects.requireNonNull(ds, "ds");
        if (requestId <= 0) {
            throw new IllegalArgumentException("requestId must be positive.");
        }
        LocalDate date = Objects.requireNonNull(decisionOn, "decisionOn");
        String cleanRationale = requireTrimmed(rationale, "Decision rationale", 2000);
        String nextStatus = approved
                ? FerpaRightsAndRetentionModels.AMENDMENT_APPROVED
                : FerpaRightsAndRetentionModels.AMENDMENT_DENIED;

        int updated = inOptionalActorContext(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.ferpa_amendment_requests
                    SET status = ?,
                        decision_on = ?,
                        decision_rationale = ?,
                        decided_by_user_id = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                      AND status COLLATE DATABASE_DEFAULT = N'pending'
                    """)) {
                ps.setString(1, nextStatus);
                ps.setDate(2, Date.valueOf(date));
                ps.setString(3, cleanRationale);
                setNullableLong(ps, 4, validUserId(actorUserId));
                ps.setLong(5, requestId);
                return ps.executeUpdate();
            }
        });
        if (updated == 0) {
            throw new IllegalStateException("Pending FERPA amendment request not found: " + requestId);
        }
        return loadAmendmentRequest(ds, requestId);
    }

    public AmendmentRequestRow recordAmendmentHearingOutcome(
            DataSource ds,
            Long actorUserId,
            long requestId,
            LocalDate hearingRequestedOn,
            String hearingOutcome,
            LocalDate hearingDecidedOn,
            String hearingSummary) {
        Objects.requireNonNull(ds, "ds");
        if (requestId <= 0) {
            throw new IllegalArgumentException("requestId must be positive.");
        }
        LocalDate reqDate = Objects.requireNonNull(hearingRequestedOn, "hearingRequestedOn");
        LocalDate decidedDate = Objects.requireNonNull(hearingDecidedOn, "hearingDecidedOn");
        String normOutcome = requireTrimmed(hearingOutcome, "Hearing outcome", 32).toLowerCase(Locale.ROOT);
        if (!FerpaRightsAndRetentionModels.HEARING_OUTCOMES.contains(normOutcome)) {
            throw new IllegalArgumentException("Unsupported FERPA hearing outcome: " + normOutcome);
        }
        String cleanSummary = requireTrimmed(hearingSummary, "Hearing summary", 2000);
        String nextStatus = "upheld".equals(normOutcome)
                ? FerpaRightsAndRetentionModels.AMENDMENT_HEARING_UPHELD
                : FerpaRightsAndRetentionModels.AMENDMENT_HEARING_OVERTURNED;

        int updated = inOptionalActorContext(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.ferpa_amendment_requests
                    SET status = ?,
                        hearing_requested_on = ?,
                        hearing_outcome = ?,
                        hearing_decided_on = ?,
                        hearing_summary = ?,
                        decided_by_user_id = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                      AND status COLLATE DATABASE_DEFAULT IN (N'denied', N'hearing_requested')
                    """)) {
                ps.setString(1, nextStatus);
                ps.setDate(2, Date.valueOf(reqDate));
                ps.setString(3, normOutcome);
                ps.setDate(4, Date.valueOf(decidedDate));
                ps.setString(5, cleanSummary);
                setNullableLong(ps, 6, validUserId(actorUserId));
                ps.setLong(7, requestId);
                return ps.executeUpdate();
            }
        });
        if (updated == 0) {
            throw new IllegalStateException("Denied or hearing-requested FERPA amendment not found: " + requestId);
        }
        return loadAmendmentRequest(ds, requestId);
    }

    /**
     * Records a parent or eligible student's Statement of Disagreement ({@code 34 CFR § 99.21(c)}),
     * which must remain attached to and disclosed with the contested education record.
     */
    public StatementOfDisagreementRow recordStatementOfDisagreement(
            DataSource ds, Long actorUserId, RecordStatementRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        if (request.studentId() <= 0) {
            throw new IllegalArgumentException("studentId must be positive.");
        }
        String category = requireTrimmed(request.recordCategory(), "Record category", 120);
        String statementText = requireTrimmed(request.statementText(), "Statement text", 4000);
        String authoredBy = requireTrimmed(request.authoredByName(), "Authored by name", 200);
        LocalDate submittedOn = Objects.requireNonNull(request.submittedOn(), "submittedOn");

        long id = inOptionalActorContext(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.ferpa_statements_of_disagreement
                        (student_id, amendment_request_id, record_category, statement_text,
                         authored_by_name, submitted_on, active, recorded_by_user_id)
                    VALUES (?, ?, ?, ?, ?, ?, 1, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, request.studentId());
                setNullableLong(ps, 2, request.amendmentRequestId());
                ps.setString(3, category);
                ps.setString(4, statementText);
                ps.setString(5, authoredBy);
                ps.setDate(6, Date.valueOf(submittedOn));
                setNullableLong(ps, 7, validUserId(actorUserId));
                ps.executeUpdate();
                return readGeneratedId(ps, "dbo.ferpa_statements_of_disagreement");
            }
        });

        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, student_id, amendment_request_id, record_category, statement_text,
                               authored_by_name, submitted_on, active, recorded_by_user_id, created_at
                        FROM dbo.ferpa_statements_of_disagreement
                        WHERE id = ?
                        """)
                .param(id)
                .query(FerpaRightsAndRetentionService::mapStatementRow)
                .single();
    }

    /** Lists all active Statements of Disagreement for {@code studentId} (newest first). */
    public List<StatementOfDisagreementRow> listActiveStatementsOfDisagreement(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (studentId <= 0) {
            return List.of();
        }
        try {
            return JdbcClient.create(ds)
                    .sql("""
                            SELECT id, student_id, amendment_request_id, record_category, statement_text,
                                   authored_by_name, submitted_on, active, recorded_by_user_id, created_at
                            FROM dbo.ferpa_statements_of_disagreement
                            WHERE student_id = ?
                              AND active = 1
                            ORDER BY submitted_on DESC, id DESC
                            """)
                    .param(studentId)
                    .query(FerpaRightsAndRetentionService::mapStatementRow)
                    .list();
        } catch (DataAccessException ex) {
            if (isMissingObject(ex)) {
                return List.of();
            }
            throw ex;
        }
    }

    /** Formats active Statements of Disagreement as plain text lines for CA-60 / official record packets. */
    public List<String> listActiveStatementTexts(DataSource ds, long studentId) {
        List<StatementOfDisagreementRow> rows = listActiveStatementsOfDisagreement(ds, studentId);
        List<String> out = new ArrayList<>(rows.size());
        for (StatementOfDisagreementRow row : rows) {
            out.add("[" + row.recordCategory() + " - " + row.submittedOn() + " by " + row.authoredByName() + "] "
                    + row.statementText());
        }
        return List.copyOf(out);
    }

    // ---- 3. PPRA Protected Surveys & Consent (20 U.S.C. § 1232h) ---------------------------------------

    public PpraActivityRow createPpraActivity(
            DataSource ds, Long actorUserId, CreatePpraActivityRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        if (request.schoolYearId() <= 0) {
            throw new IllegalArgumentException("schoolYearId must be positive.");
        }
        String activityCode = requireTrimmed(request.activityCode(), "Activity code", 64);
        String title = requireTrimmed(request.title(), "Title", 200);
        String description = optionalTrimmed(request.description(), "Description", 1000);
        String category = requireTrimmed(request.protectedCategory(), "Protected category", 64)
                .toLowerCase(Locale.ROOT);
        if (!FerpaRightsAndRetentionModels.PPRA_PROTECTED_CATEGORIES.containsKey(category)) {
            throw new IllegalArgumentException("Unsupported PPRA protected category: " + category);
        }
        String consentMode = requireTrimmed(request.consentMode(), "Consent mode", 24)
                .toLowerCase(Locale.ROOT);
        if (!FerpaRightsAndRetentionModels.PPRA_CONSENT_MODES.contains(consentMode)) {
            throw new IllegalArgumentException("Unsupported PPRA consent mode: " + consentMode);
        }
        if (request.federallyFunded() && !FerpaRightsAndRetentionModels.PPRA_MODE_OPT_IN_REQUIRED.equals(consentMode)) {
            throw new IllegalArgumentException(
                    "Federally funded PPRA protected surveys require opt_in_required written parental consent (20 U.S.C. 1232h(b)).");
        }

        long id = inOptionalActorContext(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.ppra_activities
                        (school_year_id, school_id, activity_code, title, description,
                         protected_category, federally_funded, consent_mode, scheduled_on, active, created_by_user_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, request.schoolYearId());
                setNullableLong(ps, 2, request.schoolId());
                ps.setString(3, activityCode);
                ps.setString(4, title);
                setNullableString(ps, 5, description);
                ps.setString(6, category);
                ps.setBoolean(7, request.federallyFunded());
                ps.setString(8, consentMode);
                if (request.scheduledOn() == null) {
                    ps.setNull(9, Types.DATE);
                } else {
                    ps.setDate(9, Date.valueOf(request.scheduledOn()));
                }
                setNullableLong(ps, 10, validUserId(actorUserId));
                ps.executeUpdate();
                return readGeneratedId(ps, "dbo.ppra_activities");
            }
        });

        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, school_year_id, school_id, activity_code, title, description,
                               protected_category, federally_funded, consent_mode, scheduled_on, active, created_at
                        FROM dbo.ppra_activities
                        WHERE id = ?
                        """)
                .param(id)
                .query(FerpaRightsAndRetentionService::mapPpraActivityRow)
                .single();
    }

    /** Records or updates a parent/eligible-student PPRA opt-in or opt-out decision for an activity. */
    public StudentPpraConsentRow recordPpraConsent(
            DataSource ds, Long actorUserId, RecordPpraConsentRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        if (request.activityId() <= 0 || request.studentId() <= 0) {
            throw new IllegalArgumentException("activityId and studentId must be positive.");
        }
        String decision = requireTrimmed(request.decision(), "Decision", 24).toLowerCase(Locale.ROOT);
        if (!FerpaRightsAndRetentionModels.PPRA_DECISIONS.contains(decision)) {
            throw new IllegalArgumentException("Unsupported PPRA consent decision: " + decision);
        }
        String signedBy = requireTrimmed(request.signedByName(), "Signed by name", 200);
        LocalDate signedOn = Objects.requireNonNull(request.signedOn(), "signedOn");
        String sourceChannel = request.sourceChannel() == null || request.sourceChannel().isBlank()
                ? "staff"
                : request.sourceChannel().trim().toLowerCase(Locale.ROOT);
        if (!FerpaRightsAndRetentionModels.PPRA_SOURCE_CHANNELS.contains(sourceChannel)) {
            throw new IllegalArgumentException("Unsupported PPRA source channel: " + sourceChannel);
        }

        inOptionalActorContext(ds, actorUserId, conn -> {
            int updated;
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.student_ppra_consents
                    SET decision = ?,
                        signed_by_name = ?,
                        signed_on = ?,
                        source_channel = ?,
                        recorded_by_user_id = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE activity_id = ? AND student_id = ?
                    """)) {
                upd.setString(1, decision);
                upd.setString(2, signedBy);
                upd.setDate(3, Date.valueOf(signedOn));
                upd.setString(4, sourceChannel);
                setNullableLong(upd, 5, validUserId(actorUserId));
                upd.setLong(6, request.activityId());
                upd.setLong(7, request.studentId());
                updated = upd.executeUpdate();
            }
            if (updated == 0) {
                try (PreparedStatement ins = conn.prepareStatement("""
                        INSERT INTO dbo.student_ppra_consents
                            (activity_id, student_id, decision, signed_by_name, signed_on, source_channel, recorded_by_user_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """)) {
                    ins.setLong(1, request.activityId());
                    ins.setLong(2, request.studentId());
                    ins.setString(3, decision);
                    ins.setString(4, signedBy);
                    ins.setDate(5, Date.valueOf(signedOn));
                    ins.setString(6, sourceChannel);
                    setNullableLong(ins, 7, validUserId(actorUserId));
                    ins.executeUpdate();
                }
            }
            return null;
        });

        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, activity_id, student_id, decision, signed_by_name, signed_on,
                               source_channel, recorded_by_user_id, created_at
                        FROM dbo.student_ppra_consents
                        WHERE activity_id = ? AND student_id = ?
                        """)
                .params(request.activityId(), request.studentId())
                .query(FerpaRightsAndRetentionService::mapPpraConsentRow)
                .single();
    }

    /**
     * Evaluates whether {@code studentId} is permitted to participate in PPRA activity {@code activityId}.
     * <ul>
     *   <li>Unknown or inactive activity: {@code false} (fail closed);</li>
     *   <li>{@code opt_in_required}: {@code true} ONLY when an explicit {@code opted_in} consent exists;</li>
     *   <li>{@code opt_out_allowed}: {@code true} unless an explicit {@code opted_out} record exists.</li>
     * </ul>
     */
    public boolean isStudentPermittedForPpraActivity(DataSource ds, long activityId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (activityId <= 0 || studentId <= 0) {
            return false;
        }
        Optional<String> modeOpt = JdbcClient.create(ds)
                .sql("""
                        SELECT consent_mode
                        FROM dbo.ppra_activities
                        WHERE id = ? AND active = 1
                        """)
                .param(activityId)
                .query(String.class)
                .optional();
        if (modeOpt.isEmpty()) {
            return false;
        }
        String mode = modeOpt.get().trim().toLowerCase(Locale.ROOT);
        Optional<String> decisionOpt = JdbcClient.create(ds)
                .sql("""
                        SELECT decision
                        FROM dbo.student_ppra_consents
                        WHERE activity_id = ? AND student_id = ?
                        """)
                .params(activityId, studentId)
                .query(String.class)
                .optional();
        String decision = decisionOpt.map(s -> s.trim().toLowerCase(Locale.ROOT)).orElse(null);

        if (FerpaRightsAndRetentionModels.PPRA_MODE_OPT_IN_REQUIRED.equals(mode)) {
            return FerpaRightsAndRetentionModels.PPRA_DECISION_OPTED_IN.equals(decision);
        }
        if (FerpaRightsAndRetentionModels.PPRA_MODE_OPT_OUT_ALLOWED.equals(mode)) {
            return !FerpaRightsAndRetentionModels.PPRA_DECISION_OPTED_OUT.equals(decision);
        }
        return false;
    }

    // ---- 4. DTMB GS02 60-Year Data Retention & Legal Holds ---------------------------------------------

    /** Computes the statutory Michigan DTMB GS02 2.1400A 60-year CA-60 retention date. */
    public static LocalDate computeCa60RetentionUntil(LocalDate lastAttendanceDate) {
        Objects.requireNonNull(lastAttendanceDate, "lastAttendanceDate");
        return lastAttendanceDate.plusYears(FerpaRightsAndRetentionModels.GS02_CA60_RETENTION_YEARS);
    }

    /** Upserts the student's DTMB GS02 60-year CA-60 retention schedule entry. */
    public StudentRecordRetentionRow scheduleCa60Retention(
            DataSource ds, Long actorUserId, long studentId, LocalDate lastAttendanceDate) {
        Objects.requireNonNull(ds, "ds");
        if (studentId <= 0) {
            throw new IllegalArgumentException("studentId must be positive.");
        }
        LocalDate lastAtt = Objects.requireNonNull(lastAttendanceDate, "lastAttendanceDate");
        LocalDate retainUntil = computeCa60RetentionUntil(lastAtt);

        inOptionalActorContext(ds, actorUserId, conn -> {
            int updated;
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.student_record_retentions
                    SET last_attendance_on = ?,
                        retain_until_on = ?,
                        schedule_citation = N'DTMB GS02 2.1400A',
                        updated_by_user_id = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE student_id = ?
                      AND record_class_key COLLATE DATABASE_DEFAULT = N'ca60_cumulative_record'
                    """)) {
                upd.setDate(1, Date.valueOf(lastAtt));
                upd.setDate(2, Date.valueOf(retainUntil));
                setNullableLong(upd, 3, validUserId(actorUserId));
                upd.setLong(4, studentId);
                updated = upd.executeUpdate();
            }
            if (updated == 0) {
                try (PreparedStatement ins = conn.prepareStatement("""
                        INSERT INTO dbo.student_record_retentions
                            (student_id, record_class_key, last_attendance_on, retain_until_on,
                             schedule_citation, updated_by_user_id)
                        VALUES (?, N'ca60_cumulative_record', ?, ?, N'DTMB GS02 2.1400A', ?)
                        """)) {
                    ins.setLong(1, studentId);
                    ins.setDate(2, Date.valueOf(lastAtt));
                    ins.setDate(3, Date.valueOf(retainUntil));
                    setNullableLong(ins, 4, validUserId(actorUserId));
                    ins.executeUpdate();
                }
            }
            return null;
        });

        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, student_id, record_class_key, last_attendance_on, retain_until_on,
                               schedule_citation, updated_at
                        FROM dbo.student_record_retentions
                        WHERE student_id = ?
                          AND record_class_key COLLATE DATABASE_DEFAULT = N'ca60_cumulative_record'
                        """)
                .param(studentId)
                .query(FerpaRightsAndRetentionService::mapRetentionRow)
                .single();
    }

    public List<DataRetentionPolicyRow> listRetentionPolicies(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, record_class_key, display_name, schedule_citation,
                               retention_years, retention_days, purge_eligible, active
                        FROM dbo.data_retention_policies
                        ORDER BY record_class_key ASC
                        """)
                .query((rs, n) -> {
                    int yrs = rs.getInt("retention_years");
                    Integer yrsObj = rs.wasNull() ? null : yrs;
                    int days = rs.getInt("retention_days");
                    Integer daysObj = rs.wasNull() ? null : days;
                    return new DataRetentionPolicyRow(
                            rs.getLong("id"),
                            trimToEmpty(rs.getString("record_class_key")),
                            trimToEmpty(rs.getString("display_name")),
                            trimToEmpty(rs.getString("schedule_citation")),
                            yrsObj,
                            daysObj,
                            rs.getBoolean("purge_eligible"),
                            rs.getBoolean("active"));
                })
                .list();
    }

    public StudentLegalHoldRow placeLegalHold(
            DataSource ds,
            Long actorUserId,
            long studentId,
            String holdReason,
            String matterReference,
            LocalDate placedOn) {
        Objects.requireNonNull(ds, "ds");
        if (studentId <= 0) {
            throw new IllegalArgumentException("studentId must be positive.");
        }
        String reason = requireTrimmed(holdReason, "Hold reason", 500);
        String matter = optionalTrimmed(matterReference, "Matter reference", 160);
        LocalDate date = Objects.requireNonNull(placedOn, "placedOn");

        long id = inOptionalActorContext(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_legal_holds
                        (student_id, hold_reason, matter_reference, hold_active, placed_on, placed_by_user_id)
                    VALUES (?, ?, ?, 1, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentId);
                ps.setString(2, reason);
                setNullableString(ps, 3, matter);
                ps.setDate(4, Date.valueOf(date));
                setNullableLong(ps, 5, validUserId(actorUserId));
                ps.executeUpdate();
                return readGeneratedId(ps, "dbo.student_legal_holds");
            }
        });

        return loadLegalHold(ds, id);
    }

    public StudentLegalHoldRow releaseLegalHold(
            DataSource ds, Long actorUserId, long holdId, LocalDate releasedOn, String releaseNotes) {
        Objects.requireNonNull(ds, "ds");
        if (holdId <= 0) {
            throw new IllegalArgumentException("holdId must be positive.");
        }
        LocalDate date = Objects.requireNonNull(releasedOn, "releasedOn");
        String notes = optionalTrimmed(releaseNotes, "Release notes", 500);

        int updated = inOptionalActorContext(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.student_legal_holds
                    SET hold_active = 0,
                        released_on = ?,
                        released_by_user_id = ?,
                        release_notes = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ? AND hold_active = 1
                    """)) {
                ps.setDate(1, Date.valueOf(date));
                setNullableLong(ps, 2, validUserId(actorUserId));
                setNullableString(ps, 3, notes);
                ps.setLong(4, holdId);
                return ps.executeUpdate();
            }
        });
        if (updated == 0) {
            throw new IllegalStateException("Active legal hold not found: " + holdId);
        }
        return loadLegalHold(ds, holdId);
    }

    // ---- 5. Vendor DPA / School Official Registry (34 CFR § 99.31(a)(1)(i)(B)) -------------------------

    public VendorDpaRow registerVendorDpa(
            DataSource ds, Long actorUserId, RegisterVendorDpaRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        String vendorKey = requireTrimmed(request.vendorKey(), "Vendor key", 80).toLowerCase(Locale.ROOT);
        String vendorName = requireTrimmed(request.vendorName(), "Vendor name", 200);
        LocalDate signedOn = Objects.requireNonNull(request.dpaSignedOn(), "dpaSignedOn");
        LocalDate expiresOn = Objects.requireNonNull(request.expiresOn(), "expiresOn");
        if (expiresOn.isBefore(signedOn)) {
            throw new IllegalArgumentException("DPA expiresOn must not precede dpaSignedOn.");
        }
        String contractRef = optionalTrimmed(request.contractReference(), "Contract reference", 160);
        List<String> cleanCats = new ArrayList<>();
        for (String cat : request.dataCategories()) {
            if (cat != null && !cat.isBlank()) {
                cleanCats.add(cat.trim());
            }
        }
        String categoriesJson = cleanCats.isEmpty() ? null : JSON.writeValueAsString(cleanCats);

        long id = inOptionalActorContext(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.vendor_data_agreements
                        (vendor_key, vendor_name, dpa_signed_on, expires_on, school_official_exception,
                         data_categories_json, contract_reference, active, recorded_by_user_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 1, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, vendorKey);
                ps.setString(2, vendorName);
                ps.setDate(3, Date.valueOf(signedOn));
                ps.setDate(4, Date.valueOf(expiresOn));
                ps.setBoolean(5, request.schoolOfficialException());
                setNullableString(ps, 6, categoriesJson);
                setNullableString(ps, 7, contractRef);
                setNullableLong(ps, 8, validUserId(actorUserId));
                ps.executeUpdate();
                return readGeneratedId(ps, "dbo.vendor_data_agreements");
            }
        });

        return loadVendorDpa(ds, id);
    }

    public VendorDpaRow deactivateVendorDpa(DataSource ds, Long actorUserId, long dpaId) {
        Objects.requireNonNull(ds, "ds");
        if (dpaId <= 0) {
            throw new IllegalArgumentException("dpaId must be positive.");
        }
        int updated = inOptionalActorContext(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.vendor_data_agreements
                    SET active = 0, updated_at = SYSUTCDATETIME()
                    WHERE id = ? AND active = 1
                    """)) {
                ps.setLong(1, dpaId);
                return ps.executeUpdate();
            }
        });
        if (updated == 0) {
            throw new IllegalStateException("Active vendor DPA not found: " + dpaId);
        }
        return loadVendorDpa(ds, dpaId);
    }

    /**
     * Verifies whether an active, signed, non-expired vendor DPA exists for {@code vendorKey} on {@code today}.
     */
    public boolean hasActiveSignedDpa(DataSource ds, String vendorKey, LocalDate today) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(today, "today");
        if (vendorKey == null || vendorKey.isBlank()) {
            return false;
        }
        String key = vendorKey.trim().toLowerCase(Locale.ROOT);
        try {
            Integer count = JdbcClient.create(ds)
                    .sql("""
                            SELECT COUNT(*)
                            FROM dbo.vendor_data_agreements
                            WHERE vendor_key COLLATE DATABASE_DEFAULT = ?
                              AND active = 1
                              AND dpa_signed_on <= ?
                              AND expires_on >= ?
                            """)
                    .params(key, Date.valueOf(today), Date.valueOf(today))
                    .query(Integer.class)
                    .single();
            return count != null && count > 0;
        } catch (DataAccessException ex) {
            if (isMissingObject(ex)) {
                return false;
            }
            throw ex;
        }
    }

    public List<VendorDpaRow> listActiveVendorDpas(DataSource ds, LocalDate asOfDate) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(asOfDate, "asOfDate");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, vendor_key, vendor_name, dpa_signed_on, expires_on, school_official_exception,
                               data_categories_json, contract_reference, active, recorded_by_user_id, created_at
                        FROM dbo.vendor_data_agreements
                        WHERE active = 1
                          AND dpa_signed_on <= ?
                          AND expires_on >= ?
                        ORDER BY vendor_name ASC, id DESC
                        """)
                .params(Date.valueOf(asOfDate), Date.valueOf(asOfDate))
                .query(FerpaRightsAndRetentionService::mapVendorDpaRow)
                .list();
    }

    // ---- Row Loaders & Mappers -------------------------------------------------------------------------

    private InspectionRequestRow loadInspectionRequest(DataSource ds, long id) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, student_id, requester_name, requester_relationship, requested_on, due_on,
                               record_scope, status, destruction_hold_active, fulfilled_on, fulfillment_notes,
                               handled_by_user_id, created_at
                        FROM dbo.ferpa_inspection_requests
                        WHERE id = ?
                        """)
                .param(id)
                .query(FerpaRightsAndRetentionService::mapInspectionRow)
                .single();
    }

    private AmendmentRequestRow loadAmendmentRequest(DataSource ds, long id) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, student_id, requester_name, requester_relationship, contested_record_category,
                               contested_detail, requested_change, requested_on, status, decision_on,
                               decision_rationale, hearing_requested_on, hearing_outcome, hearing_decided_on,
                               hearing_summary, decided_by_user_id, created_at
                        FROM dbo.ferpa_amendment_requests
                        WHERE id = ?
                        """)
                .param(id)
                .query(FerpaRightsAndRetentionService::mapAmendmentRow)
                .single();
    }

    private StudentLegalHoldRow loadLegalHold(DataSource ds, long id) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, student_id, hold_reason, matter_reference, hold_active, placed_on,
                               placed_by_user_id, released_on, released_by_user_id, release_notes, created_at
                        FROM dbo.student_legal_holds
                        WHERE id = ?
                        """)
                .param(id)
                .query(FerpaRightsAndRetentionService::mapLegalHoldRow)
                .single();
    }

    private VendorDpaRow loadVendorDpa(DataSource ds, long id) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, vendor_key, vendor_name, dpa_signed_on, expires_on, school_official_exception,
                               data_categories_json, contract_reference, active, recorded_by_user_id, created_at
                        FROM dbo.vendor_data_agreements
                        WHERE id = ?
                        """)
                .param(id)
                .query(FerpaRightsAndRetentionService::mapVendorDpaRow)
                .single();
    }

    private static InspectionRequestRow mapInspectionRow(ResultSet rs, int rowNum) throws SQLException {
        return new InspectionRequestRow(
                rs.getLong("id"),
                rs.getLong("student_id"),
                trimToEmpty(rs.getString("requester_name")),
                trimToEmpty(rs.getString("requester_relationship")),
                readDate(rs, "requested_on"),
                readDate(rs, "due_on"),
                trimToEmpty(rs.getString("record_scope")),
                trimToEmpty(rs.getString("status")),
                rs.getBoolean("destruction_hold_active"),
                readDate(rs, "fulfilled_on"),
                rs.getString("fulfillment_notes"),
                nullableLong(rs, "handled_by_user_id"),
                readUtcInstant(rs, "created_at"));
    }

    private static AmendmentRequestRow mapAmendmentRow(ResultSet rs, int rowNum) throws SQLException {
        return new AmendmentRequestRow(
                rs.getLong("id"),
                rs.getLong("student_id"),
                trimToEmpty(rs.getString("requester_name")),
                trimToEmpty(rs.getString("requester_relationship")),
                trimToEmpty(rs.getString("contested_record_category")),
                trimToEmpty(rs.getString("contested_detail")),
                trimToEmpty(rs.getString("requested_change")),
                readDate(rs, "requested_on"),
                trimToEmpty(rs.getString("status")),
                readDate(rs, "decision_on"),
                rs.getString("decision_rationale"),
                readDate(rs, "hearing_requested_on"),
                rs.getString("hearing_outcome"),
                readDate(rs, "hearing_decided_on"),
                rs.getString("hearing_summary"),
                nullableLong(rs, "decided_by_user_id"),
                readUtcInstant(rs, "created_at"));
    }

    private static StatementOfDisagreementRow mapStatementRow(ResultSet rs, int rowNum) throws SQLException {
        return new StatementOfDisagreementRow(
                rs.getLong("id"),
                rs.getLong("student_id"),
                nullableLong(rs, "amendment_request_id"),
                trimToEmpty(rs.getString("record_category")),
                trimToEmpty(rs.getString("statement_text")),
                trimToEmpty(rs.getString("authored_by_name")),
                readDate(rs, "submitted_on"),
                rs.getBoolean("active"),
                nullableLong(rs, "recorded_by_user_id"),
                readUtcInstant(rs, "created_at"));
    }

    private static PpraActivityRow mapPpraActivityRow(ResultSet rs, int rowNum) throws SQLException {
        return new PpraActivityRow(
                rs.getLong("id"),
                rs.getLong("school_year_id"),
                nullableLong(rs, "school_id"),
                trimToEmpty(rs.getString("activity_code")),
                trimToEmpty(rs.getString("title")),
                rs.getString("description"),
                trimToEmpty(rs.getString("protected_category")),
                rs.getBoolean("federally_funded"),
                trimToEmpty(rs.getString("consent_mode")),
                readDate(rs, "scheduled_on"),
                rs.getBoolean("active"),
                readUtcInstant(rs, "created_at"));
    }

    private static StudentPpraConsentRow mapPpraConsentRow(ResultSet rs, int rowNum) throws SQLException {
        return new StudentPpraConsentRow(
                rs.getLong("id"),
                rs.getLong("activity_id"),
                rs.getLong("student_id"),
                trimToEmpty(rs.getString("decision")),
                trimToEmpty(rs.getString("signed_by_name")),
                readDate(rs, "signed_on"),
                trimToEmpty(rs.getString("source_channel")),
                nullableLong(rs, "recorded_by_user_id"),
                readUtcInstant(rs, "created_at"));
    }

    private static StudentRecordRetentionRow mapRetentionRow(ResultSet rs, int rowNum) throws SQLException {
        return new StudentRecordRetentionRow(
                rs.getLong("id"),
                rs.getLong("student_id"),
                trimToEmpty(rs.getString("record_class_key")),
                readDate(rs, "last_attendance_on"),
                readDate(rs, "retain_until_on"),
                trimToEmpty(rs.getString("schedule_citation")),
                readUtcInstant(rs, "updated_at"));
    }

    private static StudentLegalHoldRow mapLegalHoldRow(ResultSet rs, int rowNum) throws SQLException {
        return new StudentLegalHoldRow(
                rs.getLong("id"),
                rs.getLong("student_id"),
                trimToEmpty(rs.getString("hold_reason")),
                rs.getString("matter_reference"),
                rs.getBoolean("hold_active"),
                readDate(rs, "placed_on"),
                nullableLong(rs, "placed_by_user_id"),
                readDate(rs, "released_on"),
                nullableLong(rs, "released_by_user_id"),
                rs.getString("release_notes"),
                readUtcInstant(rs, "created_at"));
    }

    private static VendorDpaRow mapVendorDpaRow(ResultSet rs, int rowNum) throws SQLException {
        return new VendorDpaRow(
                rs.getLong("id"),
                trimToEmpty(rs.getString("vendor_key")),
                trimToEmpty(rs.getString("vendor_name")),
                readDate(rs, "dpa_signed_on"),
                readDate(rs, "expires_on"),
                rs.getBoolean("school_official_exception"),
                parseStringList(rs.getString("data_categories_json")),
                rs.getString("contract_reference"),
                rs.getBoolean("active"),
                nullableLong(rs, "recorded_by_user_id"),
                readUtcInstant(rs, "created_at"));
    }

    // ---- Shared JDBC Helpers ---------------------------------------------------------------------------

    @FunctionalInterface
    private interface SqlWork<T> {
        T run(Connection conn) throws SQLException;
    }

    private static <T> T inOptionalActorContext(DataSource ds, Long actorUserId, SqlWork<T> work) {
        try {
            if (actorUserId != null && actorUserId > 0) {
                return new ActorContextConnection(ds).callAs(actorUserId, work::run);
            }
            try (Connection conn = ds.getConnection()) {
                return work.run(conn);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("FERPA rights/retention database operation failed", ex);
        }
    }

    private static long readGeneratedId(PreparedStatement ps, String tableName) throws SQLException {
        try (ResultSet keys = ps.getGeneratedKeys()) {
            if (!keys.next()) {
                throw new SQLException("Failed to read generated id from " + tableName);
            }
            return keys.getLong(1);
        }
    }

    private static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> list = JSON.readValue(json.trim(), STRING_LIST_TYPE);
            return list == null ? List.of() : List.copyOf(list);
        } catch (RuntimeException ex) {
            return List.of(json);
        }
    }

    private static Long validUserId(Long actorUserId) {
        return (actorUserId != null && actorUserId > 0) ? actorUserId : null;
    }

    private static String requireTrimmed(String raw, String field, int max) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(field + " is required.");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > max) {
            throw new IllegalArgumentException(field + " must be at most " + max + " characters.");
        }
        return trimmed;
    }

    private static String optionalTrimmed(String raw, String field, int max) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > max) {
            throw new IllegalArgumentException(field + " must be at most " + max + " characters.");
        }
        return trimmed;
    }

    private static String trimToEmpty(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long val = rs.getLong(col);
        return rs.wasNull() ? null : val;
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.BIGINT);
        } else {
            ps.setLong(index, value);
        }
    }

    private static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private static LocalDate readDate(ResultSet rs, String col) throws SQLException {
        Date d = rs.getDate(col);
        return d == null ? null : d.toLocalDate();
    }

    private static Instant readUtcInstant(ResultSet rs, String col) throws SQLException {
        LocalDateTime ldt = rs.getObject(col, LocalDateTime.class);
        if (ldt != null) {
            return ldt.toInstant(ZoneOffset.UTC);
        }
        Timestamp ts = rs.getTimestamp(col);
        return ts == null ? Instant.EPOCH : ts.toInstant();
    }

    private static boolean isMissingObject(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx && sqlEx.getErrorCode() == SQL_INVALID_OBJECT_NAME) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }
}
