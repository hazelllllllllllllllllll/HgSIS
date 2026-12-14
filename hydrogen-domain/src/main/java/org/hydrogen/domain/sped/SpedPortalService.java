package org.hydrogen.domain.sped;

import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.hydrogen.domain.portals.PortalAccessService.ViewerRole;
import org.hydrogen.domain.sped.SpedComplianceDocumentService.StudentRightsContext;
import org.hydrogen.domain.sped.SpecialProgramsModels.ConsentSignature;
import org.hydrogen.domain.sped.SpecialProgramsModels.PortalPlanSummary;
import org.hydrogen.domain.sped.SpecialProgramsModels.PortalSpecialProgramsSummary;
import org.hydrogen.domain.sped.SpecialProgramsModels.PriorWrittenNotice;
import org.hydrogen.domain.sped.SpecialProgramsModels.ProceduralSafeguardsLog;
import org.hydrogen.domain.sped.SpecialProgramsModels.PwnPrintView;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedDistrictSettings;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedMeeting;
import org.hydrogen.domain.sped.SpecialProgramsModels.SubmitPortalConsentCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.PublishedProgressReportSummary;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Family &amp; Adult-Student Portal read/consent service for {@code /portal/students/{studentId}/special-programs}.
 *
 * <p>Enforces {@link PortalAccessService} custody, {@code no_contact}, and FERPA Age-18 Transfer of Rights
 * gates before reading or signing. Strictly excludes all Tier-3 clinical notes, sealed MET evaluation
 * reports, Tier-3B stability cases, and internal Medicaid claim lines.
 */
public class SpedPortalService {

    private final PortalAccessService portalAccessService;
    private final SpedComplianceDocumentService complianceDocumentService;
    private final SpedDistrictSettingsService settingsService;
    private final SpedGoalProgressService goalProgressService;

    public SpedPortalService(
            PortalAccessService portalAccessService,
            SpedComplianceDocumentService complianceDocumentService,
            SpedDistrictSettingsService settingsService) {
        this(portalAccessService, complianceDocumentService, settingsService, null);
    }

    public SpedPortalService(
            PortalAccessService portalAccessService,
            SpedComplianceDocumentService complianceDocumentService,
            SpedDistrictSettingsService settingsService,
            SpedGoalProgressService goalProgressService) {
        this.portalAccessService = portalAccessService != null ? portalAccessService : new PortalAccessService();
        this.complianceDocumentService = Objects.requireNonNull(
                complianceDocumentService, "complianceDocumentService");
        this.settingsService = Objects.requireNonNull(settingsService, "settingsService");
        this.goalProgressService = goalProgressService != null
                ? goalProgressService
                : new SpedGoalProgressService(new SpedAccessService(), new PdfDocumentRenderer(), null);
    }

    /**
     * Loads the portal-safe Special Programs summary for {@code studentId}: active IEP/504 plan summary,
     * finalized portal-delivered PWNs, upcoming meetings, Procedural Safeguards logs, and consent history.
     *
     * @throws SpedAccessDeniedException if {@code actorUserId} fails {@link PortalAccessService} custody,
     *     {@code no_contact}, or FERPA Age-18 viewing checks
     */
    public PortalSpecialProgramsSummary loadSpecialProgramsSummary(
            DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        AccessDecision decision = portalAccessService.authorizeStudentAccess(ds, actorUserId, studentId);
        if (!decision.allowed()) {
            throw new SpedAccessDeniedException(
                    "Portal access denied for student " + studentId + " (" + decision.status() + ")");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        if (decision.viewerRole() == ViewerRole.GUARDIAN && decision.guardianId() != null) {
            if (!complianceDocumentService.guardianHasLegalSigningRights(jdbc, studentId, decision.guardianId())) {
                // Guardian may still be blocked explicitly if no_contact is set; PortalAccessService already
                // blocks no_contact, and we double-check fail-closed here.
                String rawFlags = jdbc.sql("""
                                SELECT TOP (1) flags_json
                                FROM dbo.student_guardians
                                WHERE student_id = ? AND guardian_id = ? AND ended_at IS NULL
                                ORDER BY id DESC
                                """)
                        .params(studentId, decision.guardianId())
                        .query(String.class)
                        .optional()
                        .orElse(null);
                if (SpedComplianceDocumentService.containsNoContactFlag(rawFlags)) {
                    throw new SpedAccessDeniedException("Portal access denied due to no_contact restriction");
                }
            }
        }

        StudentRightsContext rights = complianceDocumentService.loadStudentRightsContext(jdbc, studentId, null);
        boolean age18Transferred = rights.adultStudent() && !rights.courtGuardianshipOnFile();
        SpedDistrictSettings settings = settingsService.getSettings(ds);

        boolean viewerCanSign = false;
        if (settings.allowPortalEsignature()) {
            if (age18Transferred) {
                viewerCanSign = decision.viewerRole() == ViewerRole.STUDENT;
            } else if (decision.viewerRole() == ViewerRole.GUARDIAN && decision.guardianId() != null) {
                viewerCanSign = complianceDocumentService.guardianHasLegalSigningRights(
                        jdbc, studentId, decision.guardianId());
            }
        }

        List<PortalPlanSummary> activePlans = jdbc.sql("""
                        SELECT sp.id, sp.plan_type, sp.status, sp.effective_on,
                               sp.annual_review_due_on, sp.reeval_due_on,
                               cm.display_name AS case_manager_name,
                               sp.parent_consent_status, sp.parent_consented_at,
                               (SELECT COUNT(*) FROM dbo.plan_accommodations pa
                                WHERE pa.support_plan_id = sp.id AND pa.active = 1) AS accomm_count,
                               (SELECT COUNT(*) FROM dbo.plan_goals pg
                                WHERE pg.support_plan_id = sp.id AND pg.active = 1) AS goal_count
                        FROM dbo.support_plans sp
                        LEFT JOIN dbo.users cm ON cm.id = sp.case_manager_user_id
                        WHERE sp.student_id = ?
                          AND sp.status = N'active'
                          AND sp.plan_type IN (N'iep', N'plan_504')
                        ORDER BY CASE WHEN sp.plan_type = N'iep' THEN 0 ELSE 1 END, sp.id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    LocalDateTime consentedLdt = rs.getObject("parent_consented_at", LocalDateTime.class);
                    Instant consentedAt = consentedLdt == null ? null : consentedLdt.toInstant(ZoneOffset.UTC);
                    return new PortalPlanSummary(
                            rs.getLong("id"),
                            rs.getString("plan_type"),
                            rs.getString("status"),
                            localDate(rs.getDate("effective_on")),
                            localDate(rs.getDate("annual_review_due_on")),
                            localDate(rs.getDate("reeval_due_on")),
                            rs.getString("case_manager_name"),
                            rs.getString("parent_consent_status"),
                            consentedAt,
                            rs.getInt("accomm_count"),
                            rs.getInt("goal_count"));
                })
                .list();

        List<PriorWrittenNotice> finalizedPwns = complianceDocumentService.listPortalPwnsInternal(jdbc, studentId);
        List<SpedMeeting> upcomingMeetings = complianceDocumentService.listPortalMeetingsInternal(jdbc, studentId);
        List<ProceduralSafeguardsLog> safeguards =
                complianceDocumentService.listProceduralSafeguardsInternal(jdbc, studentId);
        List<ConsentSignature> signatures =
                complianceDocumentService.listConsentSignaturesInternal(jdbc, studentId);

        return new PortalSpecialProgramsSummary(
                studentId,
                rights.fullName(),
                rights.adultStudent(),
                age18Transferred,
                rights.courtGuardianshipOnFile(),
                viewerCanSign,
                settings.allowPortalEsignature(),
                activePlans,
                finalizedPwns,
                upcomingMeetings,
                safeguards,
                signatures);
    }

    /** Loads a finalized, portal-delivered Prior Written Notice print view for an authorized portal viewer. */
    public PwnPrintView getPortalPwnPrintView(
            DataSource ds, String districtName, long actorUserId, long studentId, long pwnId) {
        Objects.requireNonNull(ds, "ds");
        AccessDecision decision = portalAccessService.authorizeStudentAccess(ds, actorUserId, studentId);
        if (!decision.allowed()) {
            throw new SpedAccessDeniedException(
                    "Portal access denied for student " + studentId + " (" + decision.status() + ")");
        }
        return complianceDocumentService.buildPwnPrintViewForPortal(ds, districtName, studentId, pwnId);
    }

    /**
     * Submits an electronic consent signature from the family/student portal, enforcing custody,
     * {@code no_contact}, and IDEA/FERPA Age-18 Transfer of Rights.
     */
    public ConsentSignature submitConsentSignature(
            DataSource ds, long actorUserId, SubmitPortalConsentCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        return complianceDocumentService.submitPortalConsentSignature(ds, actorUserId, cmd);
    }

    /**
     * Lists published, portal-visible periodic IEP/504 Goal Progress Reports for {@code studentId},
     * enforcing {@link PortalAccessService} custody, {@code no_contact}, and FERPA Age-18 viewing checks.
     */
    public List<PublishedProgressReportSummary> listPublishedProgressReports(
            DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        authorizePortalViewer(ds, jdbc, actorUserId, studentId);
        return goalProgressService.listPublishedReportsForStudentInternal(jdbc, studentId);
    }

    /**
     * Renders a published IEP/504 Goal Progress Report PDF for an authorized portal viewer (default {@code en})
     * and records {@code guardian_viewed_at} on first view.
     */
    public byte[] downloadPublishedProgressReportPdf(
            DataSource ds, String districtName, long actorUserId, long studentId, long reportId) {
        return downloadPublishedProgressReportPdf(ds, districtName, actorUserId, studentId, reportId, "en");
    }

    /**
     * Renders a published IEP/504 Goal Progress Report PDF ({@code en} or {@code es}) for an authorized
     * portal viewer and records {@code guardian_viewed_at} on first view.
     */
    public byte[] downloadPublishedProgressReportPdf(
            DataSource ds,
            String districtName,
            long actorUserId,
            long studentId,
            long reportId,
            String languageCode) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        authorizePortalViewer(ds, jdbc, actorUserId, studentId);
        return goalProgressService.renderPublishedReportPdfForPortal(
                ds, districtName, actorUserId, studentId, reportId, true, languageCode);
    }

    private AccessDecision authorizePortalViewer(
            DataSource ds, JdbcClient jdbc, long actorUserId, long studentId) {
        AccessDecision decision = portalAccessService.authorizeStudentAccess(ds, actorUserId, studentId);
        if (!decision.allowed()) {
            throw new SpedAccessDeniedException(
                    "Portal access denied for student " + studentId + " (" + decision.status() + ")");
        }
        if (decision.viewerRole() == ViewerRole.GUARDIAN && decision.guardianId() != null) {
            String rawFlags = jdbc.sql("""
                            SELECT TOP (1) flags_json
                            FROM dbo.student_guardians
                            WHERE student_id = ? AND guardian_id = ? AND ended_at IS NULL
                            ORDER BY id DESC
                            """)
                    .params(studentId, decision.guardianId())
                    .query(String.class)
                    .optional()
                    .orElse(null);
            if (SpedComplianceDocumentService.containsNoContactFlag(rawFlags)) {
                throw new SpedAccessDeniedException("Portal access denied due to no_contact restriction");
            }
        }
        return decision;
    }

    private static LocalDate localDate(Date d) {
        return d == null ? null : d.toLocalDate();
    }
}
