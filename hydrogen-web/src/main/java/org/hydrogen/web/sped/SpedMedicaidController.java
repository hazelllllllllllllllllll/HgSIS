package org.hydrogen.web.sped;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedDistrictSettings;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.CreateMedicaidBatchCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.MedicaidClaimBatch;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.MedicaidConsentRecord;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.MedicaidEligibleSession;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.MedicaidExportPayload;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.UpsertMedicaidConsentCommand;
import org.hydrogen.domain.sped.SpedAccessDeniedException;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.domain.sped.SpedAccessService.ComplianceScope;
import org.hydrogen.domain.sped.SpedDistrictSettingsService;
import org.hydrogen.domain.sped.SpedMedicaidSbsService;
import org.hydrogen.domain.sped.SpedNotFoundException;
import org.hydrogen.domain.sped.SpedValidationException;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;

/**
 * Web controller for Phase 2 Michigan School-Based Services (SBS / Medicaid) parent consent ledger,
 * eligible session batch staging, immutable batch finalization, and local zero-egress 837P CSV/JSON export.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "sped_medicaid")
public class SpedMedicaidController {

    private final SpedWeb web;
    private final SpedAccessService accessService;
    private final SpedMedicaidSbsService medicaidService;
    private final SpedDistrictSettingsService settingsService;

    public SpedMedicaidController(
            SpedWeb web,
            SpedAccessService accessService,
            SpedMedicaidSbsService medicaidService,
            SpedDistrictSettingsService settingsService) {
        this.web = Objects.requireNonNull(web, "web");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.medicaidService = Objects.requireNonNull(medicaidService, "medicaidService");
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

    @GetMapping("/sped/medicaid")
    @AuditsStudentAccess(action = "viewed_medicaid_sbs_desk")
    public ModelAndView medicaidDesk(
            @RequestParam(name = "fromDate", required = false) String fromDate,
            @RequestParam(name = "toDate", required = false) String toDate,
            @RequestParam(name = "schoolYearId", required = false) Long schoolYearId,
            @RequestParam(name = "billableOnly", required = false) String billableOnly,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        accessService.requirePermission(ds, actor, SpedAccessService.PERM_MEDICAID_BILLING);

        SpedDistrictSettings settings = settingsService.getSettings(ds);
        LocalDate today = LocalDate.now();
        LocalDate parsedFrom = SpedWeb.parseDateOrNull(fromDate);
        LocalDate parsedTo = SpedWeb.parseDateOrNull(toDate);
        if (parsedFrom == null) {
            parsedFrom = today.minusDays(30);
        }
        if (parsedTo == null) {
            parsedTo = today;
        }
        if (parsedTo.isBefore(parsedFrom)) {
            throw new SpedValidationException("toDate must not precede fromDate");
        }

        boolean onlyBillable = SpedWeb.ticked(billableOnly);
        List<MedicaidEligibleSession> eligibleSessions = List.of();
        List<MedicaidClaimBatch> batches = List.of();
        List<MedicaidConsentRecord> consents = List.of();
        if (settings.medicaidSbsEnabled()) {
            eligibleSessions = medicaidService.listEligibleSessions(ds, actor, parsedFrom, parsedTo, onlyBillable);
            batches = medicaidService.listBatches(ds, actor, schoolYearId);
            ComplianceScope scope = accessService.resolveComplianceScope(
                    ds, actor, SpedAccessService.PERM_MEDICAID_BILLING);
            consents = loadScopedConsents(ds, scope);
        }

        int billableCount = (int) eligibleSessions.stream().filter(MedicaidEligibleSession::billable).count();
        int blockedCount = eligibleSessions.size() - billableCount;
        int activeConsentCount = (int) consents.stream().filter(MedicaidConsentRecord::isActiveConsent).count();
        int finalizedBatchCount = (int) batches.stream().filter(MedicaidClaimBatch::isFinalized).count();

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/sped/medicaid");
        model.put("settings", settings);
        model.put("medicaidEnabled", settings.medicaidSbsEnabled());
        model.put("fromDate", parsedFrom.toString());
        model.put("toDate", parsedTo.toString());
        model.put("billableOnly", onlyBillable);
        model.put("eligibleSessions", eligibleSessions);
        model.put("batches", batches);
        model.put("consents", consents);
        model.put("billableCount", billableCount);
        model.put("blockedCount", blockedCount);
        model.put("activeConsentCount", activeConsentCount);
        model.put("finalizedBatchCount", finalizedBatchCount);
        model.put("canCosign", accessService.canCosignServices(ds, actor));
        model.put("canManageSettings", accessService.canManageSettings(ds, actor));
        SpedWeb.putPivotFlags(model, web.pivotFlags(accessService, actor));
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.MEDICAID));
        return web.page("sped/medicaid", model);
    }

    @PostMapping("/students/{studentId}/sped/medicaid/consent")
    @AuditsStudentAccess(action = "updated_medicaid_consent")
    public ModelAndView upsertConsent(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "medicaidBeneficiaryId", required = false) String medicaidBeneficiaryId,
            @RequestParam(name = "consentStatus") String consentStatus,
            @RequestParam(name = "consentSignatureId", required = false) String consentSignatureId,
            @RequestParam(name = "consentedOn", required = false) String consentedOn,
            @RequestParam(name = "revokedOn", required = false) String revokedOn,
            @RequestParam(name = "lastAnnualNoticeOn", required = false) String lastAnnualNoticeOn,
            @RequestParam(name = "physicianReferralOn", required = false) String physicianReferralOn,
            @RequestParam(name = "physicianNpi", required = false) String physicianNpi,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();
        medicaidService.upsertMedicaidConsent(
                ds,
                actor,
                new UpsertMedicaidConsentCommand(
                        studentId,
                        SpedWeb.clean(medicaidBeneficiaryId),
                        consentStatus,
                        SpedWeb.parseLongOrNull(consentSignatureId),
                        SpedWeb.parseDateOrNull(consentedOn),
                        SpedWeb.parseDateOrNull(revokedOn),
                        SpedWeb.parseDateOrNull(lastAnnualNoticeOn),
                        SpedWeb.parseDateOrNull(physicianReferralOn),
                        SpedWeb.clean(physicianNpi)));
        if (accessService.canManageMedicaid(ds, actor)) {
            SpedWeb.flashNotice(request, SpedWeb.NoticePage.MEDICAID, "Medicaid billing consent updated.");
            return web.redirect("/sped/medicaid");
        }
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.STUDENT, "Medicaid billing consent updated.");
        return web.redirect("/students/" + studentId + "/sped");
    }

    @PostMapping("/sped/medicaid/batches")
    @AuditsStudentAccess(action = "created_medicaid_batch")
    public ModelAndView createDraftBatch(
            @RequestParam(name = "schoolYearId", required = false) String schoolYearId,
            @RequestParam(name = "batchCode", required = false) String batchCode,
            @RequestParam(name = "exportFormat", required = false, defaultValue = "csv_837p") String exportFormat,
            @RequestParam(name = "serviceFromDate") String serviceFromDate,
            @RequestParam(name = "serviceToDate") String serviceToDate,
            @RequestParam(name = "sessionIds", required = false) List<String> sessionIds,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);

        List<Long> parsedSessionIds = parseLongList(sessionIds);
        MedicaidClaimBatch created = medicaidService.createDraftBatch(
                web.ds(),
                actor,
                new CreateMedicaidBatchCommand(
                        SpedWeb.parseLongOrNull(schoolYearId),
                        SpedWeb.clean(batchCode),
                        exportFormat,
                        SpedWeb.parseDateOrNull(serviceFromDate),
                        SpedWeb.parseDateOrNull(serviceToDate),
                        parsedSessionIds));
        SpedWeb.flashNotice(
                request,
                SpedWeb.NoticePage.MEDICAID,
                "Draft claim batch " + created.batchCode() + " created (" + created.lineCount() + " line(s)).");
        return web.redirect("/sped/medicaid");
    }

    @PostMapping("/sped/medicaid/batches/{batchId}/finalize")
    @AuditsStudentAccess(action = "finalized_medicaid_batch")
    public ModelAndView finalizeBatch(
            @PathVariable("batchId") long batchId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        MedicaidClaimBatch finalized = medicaidService.finalizeBatch(web.ds(), actor, batchId);
        SpedWeb.flashNotice(
                request,
                SpedWeb.NoticePage.MEDICAID,
                "Claim batch " + finalized.batchCode() + " finalized and locked for local 837P export.");
        return web.redirect("/sped/medicaid");
    }

    @GetMapping("/sped/medicaid/batches/{batchId}/export")
    @AuditsStudentAccess(action = "exported_medicaid_batch")
    public ResponseEntity<byte[]> exportBatch(
            @PathVariable("batchId") long batchId,
            @RequestParam(name = "format", required = false) String format,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        MedicaidExportPayload payload = medicaidService.exportBatchPayload(
                web.ds(), actor, batchId, SpedWeb.clean(format));
        return SpedWeb.attachmentResponse(
                payload.fileName(), payload.contentType(), payload.bytes(), payload.sha256Hex());
    }

    // ---- Helpers -------------------------------------------------------------------------------------

    private static List<MedicaidConsentRecord> loadScopedConsents(DataSource ds, ComplianceScope scope) {
        if (!scope.hasAccess()) {
            return List.of();
        }
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT mc.id,
                       mc.student_id,
                       st.sis_id,
                       st.first_name,
                       st.last_name,
                       mc.medicaid_beneficiary_id,
                       mc.consent_status,
                       mc.consent_signature_id,
                       mc.consented_on,
                       mc.revoked_on,
                       mc.last_annual_notice_on,
                       mc.physician_referral_on,
                       mc.physician_npi,
                       mc.created_at,
                       mc.updated_at
                FROM dbo.sped_medicaid_consents mc
                JOIN dbo.students st ON st.id = mc.student_id
                WHERE 1 = 1
                """);
        if (!scope.districtWide()) {
            if (scope.schoolIds().isEmpty()) {
                return List.of();
            }
            sql.append(" AND st.school_id IN (");
            int idx = 0;
            for (Long sid : scope.schoolIds()) {
                if (idx++ > 0) {
                    sql.append(',');
                }
                sql.append('?');
                params.add(sid);
            }
            sql.append(')');
        }
        sql.append(" ORDER BY st.last_name ASC, st.first_name ASC, mc.id ASC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    long sigRaw = rs.getLong("consent_signature_id");
                    Long sigId = rs.wasNull() ? null : sigRaw;
                    return new MedicaidConsentRecord(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            rs.getString("medicaid_beneficiary_id"),
                            rs.getString("consent_status"),
                            sigId,
                            localDate(rs.getDate("consented_on")),
                            localDate(rs.getDate("revoked_on")),
                            localDate(rs.getDate("last_annual_notice_on")),
                            localDate(rs.getDate("physician_referral_on")),
                            rs.getString("physician_npi"),
                            utcInstant(rs.getObject("created_at", LocalDateTime.class)),
                            utcInstant(rs.getObject("updated_at", LocalDateTime.class)));
                })
                .list();
    }

    private static List<Long> parseLongList(List<String> rawValues) {
        if (rawValues == null || rawValues.isEmpty()) {
            return List.of();
        }
        List<Long> out = new ArrayList<>();
        for (String raw : rawValues) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            for (String token : raw.split(",")) {
                Long parsed = SpedWeb.parseLongOrNull(token);
                if (parsed != null) {
                    out.add(parsed);
                }
            }
        }
        return List.copyOf(out);
    }

    private static LocalDate localDate(Date d) {
        return d == null ? null : d.toLocalDate();
    }

    private static Instant utcInstant(LocalDateTime ldt) {
        return ldt == null ? null : ldt.toInstant(ZoneOffset.UTC);
    }
}
