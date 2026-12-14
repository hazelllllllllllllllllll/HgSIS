package org.hydrogen.domain.health;

import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.TabularReportDocument;
import org.hydrogen.domain.health.HealthAccessService.StudentHealthAccess;
import org.hydrogen.domain.health.HealthModels.SafetyAlert;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.outreach.OutreachDestinationNormalizer;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.health.ImmunizationCompliancePack;
import org.hydrogen.spi.health.ImmunizationCompliancePack.CohortClassification;
import org.hydrogen.spi.health.ImmunizationCompliancePack.CohortInput;
import org.hydrogen.spi.health.ImmunizationCompliancePack.DoseRecord;
import org.hydrogen.spi.health.ImmunizationCompliancePack.LocalComplianceAssessment;
import org.hydrogen.spi.health.ImmunizationCompliancePack.ScreeningRecord;
import org.hydrogen.spi.health.ImmunizationCompliancePack.StudentImmunizationSnapshot;
import org.hydrogen.spi.health.ImmunizationCompliancePack.WaiverRecord;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Cross-module School Health notice, Emergency Action Plan PDF, multilingual outreach, and read-only Portal
 * compliance summary service ({@code V017}).
 *
 * <p>Privacy and legal boundaries enforced here:
 * <ul>
 *   <li>Emergency Action Plan PDFs require Tier-1 access, enforce {@code applies_to_host_schools = 1} for
 *       cross-campus host teachers, exclude custody-restricted guardian contacts, and NEVER query Tier-3
 *       {@code dbo.health_clinical_notes}.</li>
 *   <li>Multilingual MCIR / Kindergarten screening notices support {@code en}, {@code es}, {@code ar} (RTL),
 *       and {@code bn}. Zero-egress PDF rendering via {@link PdfDocumentRenderer} handles Latin scripts
 *       ({@code en}, {@code es}); {@code ar} and {@code bn} fail cleanly for PDF and render as full UTF-8
 *       HTML print / Outreach text.</li>
 *   <li>Outreach queuing requires Tier-2A access, enforces the FERPA Age-18 transfer-of-rights gate
 *       ({@code status = N'suppressed_ferpa_age_18'} when student is 18+ without an active
 *       {@code dbo.student_ferpa_waivers} row), honors {@code no_contact} / custody restrictions in
 *       {@code student_guardians.flags_json} and {@code guardians.sms_opted_out_at}
 *       ({@code status = N'suppressed_opt_out'}), and persists {@code language_code} and
 *       {@code rendered_body_text} on {@code dbo.outreach_deliveries}.</li>
 *   <li>Read-only Portal health compliance summaries expose ONLY MCIR status, missing vaccine groups,
 *       Kindergarten screening completion, and active waiver flag — zero Tier-2B clinic complaints and
 *       zero Tier-3 clinical notes.</li>
 * </ul>
 */
public class HealthNoticeService {

    public static final String STATUS_SUPPRESSED_FERPA_AGE_18 = "suppressed_ferpa_age_18";
    public static final String NOTICE_MCIR = "mcir";
    public static final String NOTICE_SCREENING = "screening";
    public static final String NOTICE_COMBINED = "combined";

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private static final Set<String> K_GRADES = Set.of("K", "KG", "DK", "Y5", "TK");

    private final HealthAccessService access;
    private final HealthPhase1Service healthPhase1;
    private final StateCompliancePack statePack;
    private final PdfDocumentRenderer pdfRenderer;
    private final Clock clock;
    private final ZoneId districtZone;

    public HealthNoticeService(
            HealthAccessService access,
            HealthPhase1Service healthPhase1,
            StateCompliancePack statePack,
            PdfDocumentRenderer pdfRenderer) {
        this(access, healthPhase1, statePack, pdfRenderer,
                Clock.system(PortalAccessService.DISTRICT_ZONE), PortalAccessService.DISTRICT_ZONE);
    }

    public HealthNoticeService(
            HealthAccessService access,
            HealthPhase1Service healthPhase1,
            StateCompliancePack statePack,
            PdfDocumentRenderer pdfRenderer,
            Clock clock,
            ZoneId districtZone) {
        this.access = Objects.requireNonNull(access, "access");
        this.healthPhase1 = Objects.requireNonNull(healthPhase1, "healthPhase1");
        this.statePack = Objects.requireNonNull(statePack, "statePack");
        this.pdfRenderer = Objects.requireNonNull(pdfRenderer, "pdfRenderer");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    // ---- Value objects ----------------------------------------------------------------------------------

    public record ComplianceNoticeDocument(
            long studentId,
            String sisId,
            String studentDisplayName,
            String gradeLevel,
            String schoolName,
            String districtName,
            String schoolYearName,
            String noticeType,
            String languageCode,
            boolean rtl,
            boolean pdfSupported,
            String heading,
            String salutation,
            String introParagraph,
            List<String> actionItems,
            String deadlineLine,
            String closingParagraph,
            String plainTextBody,
            String mcirStatus,
            LocalDate provisionalNextDueOn,
            List<String> missingVaccines,
            List<String> missingScreenings,
            LocalDate generatedOn) {

        public ComplianceNoticeDocument {
            actionItems = actionItems == null ? List.of() : List.copyOf(actionItems);
            missingVaccines = missingVaccines == null ? List.of() : List.copyOf(missingVaccines);
            missingScreenings = missingScreenings == null ? List.of() : List.copyOf(missingScreenings);
        }
    }

    public record DeliverySummary(
            long deliveryId,
            Long guardianId,
            String channel,
            String destination,
            String status,
            String errorCode,
            String languageCode) {}

    public record QueuedOutreachResult(
            long broadcastId,
            String languageCode,
            String noticeType,
            int queuedCount,
            int suppressedFerpaAge18Count,
            int suppressedOptOutCount,
            int skippedNoDestinationCount,
            List<DeliverySummary> deliveries) {

        public QueuedOutreachResult {
            deliveries = deliveries == null ? List.of() : List.copyOf(deliveries);
        }
    }

    public record PortalHealthComplianceSummary(
            boolean moduleEnabled,
            long studentId,
            String schoolYearName,
            String mcirStatus,
            String reportableCohort,
            LocalDate provisionalNextDueOn,
            List<String> missingVaccineGroups,
            boolean kindergartenScreeningRequired,
            boolean visionScreeningComplete,
            boolean hearingScreeningComplete,
            boolean dentalKohaComplete,
            List<String> missingScreenings,
            boolean hasActiveWaiver) {

        public PortalHealthComplianceSummary {
            missingVaccineGroups = missingVaccineGroups == null ? List.of() : List.copyOf(missingVaccineGroups);
            missingScreenings = missingScreenings == null ? List.of() : List.copyOf(missingScreenings);
        }

        public static PortalHealthComplianceSummary disabled(long studentId) {
            return new PortalHealthComplianceSummary(
                    false, studentId, "", "exempt_not_reportable", "none", null,
                    List.of(), false, false, false, false, List.of(), false);
        }
    }

    // ---- 1. Emergency Action Plan PDF (Tier-1 only, zero Tier-3 clinical notes) -------------------------

    /**
     * Renders a flat, zero-egress Emergency Action Plan PDF containing active Tier-1 life-safety alerts,
     * staff action steps, rescue medication locations, and non-restricted emergency contacts.
     *
     * <p>Honors {@code sa.hostSchoolOnly()} ({@code applies_to_host_schools = 1}) and NEVER queries or
     * includes Tier-3 clinical notes.
     */
    public byte[] renderActionPlanPdf(DataSource ds, long userId, String districtName, long studentId) {
        TabularReportDocument doc = buildActionPlanDocument(ds, userId, districtName, studentId);
        return pdfRenderer.renderTabularReport(doc);
    }

    /** Builds the underlying {@link TabularReportDocument} for the Emergency Action Plan PDF. */
    public TabularReportDocument buildActionPlanDocument(
            DataSource ds, long userId, String districtName, long studentId) {
        Objects.requireNonNull(ds, "ds");
        StudentHealthAccess sa = access.studentAccessFor(ds, userId, studentId);
        if (!sa.moduleEnabled() || !sa.canViewTier1()) {
            throw new SecurityException("Not authorized to view Emergency Action Plan for student " + studentId);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        StudentRow stu = loadStudent(jdbc, studentId)
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));
        DistrictHeader header = loadDistrictHeader(jdbc, districtName, stu.schoolId(), stu.schoolName());

        // Delegates Tier-1 alert loading to HealthPhase1Service so hostSchoolOnly filtering is identical.
        List<SafetyAlert> alerts = healthPhase1.listActiveAlertsForStudent(ds, userId, studentId);
        List<EmergencyContactLine> contacts = loadSafeEmergencyContacts(jdbc, studentId);

        List<List<String>> rows = new ArrayList<>();
        if (alerts.isEmpty()) {
            rows.add(List.of(
                    "Life-Safety Alerts",
                    "No active alerts",
                    "No active Tier-1 life-safety alerts are on file for this student.",
                    "-"));
        } else {
            for (SafetyAlert alert : alerts) {
                StringBuilder details = new StringBuilder(alert.actionSummary());
                if (alert.reviewDueOn() != null) {
                    details.append(" (Review due: ").append(alert.reviewDueOn()).append(')');
                }
                StringBuilder location = new StringBuilder();
                location.append(alert.rescueMedLocation() == null || alert.rescueMedLocation().isBlank()
                        ? "No rescue medication location recorded"
                        : alert.rescueMedLocation());
                location.append(" | ");
                location.append(alert.appliesToHostSchools() ? "Home & host campuses" : "Home campus only");

                rows.add(List.of(
                        "Alert - " + formatSeverity(alert.severity()),
                        alert.chipLabel() + " [" + formatCategory(alert.alertCategory()) + "]",
                        details.toString(),
                        location.toString()));
            }
        }

        if (contacts.isEmpty()) {
            rows.add(List.of(
                    "Emergency Contacts",
                    "None listed",
                    "Check main student record for current family contact details.",
                    "-"));
        } else {
            for (EmergencyContactLine c : contacts) {
                rows.add(List.of("Emergency Contact", c.nameAndRelation(), c.detail(), c.phone()));
            }
        }

        StringBuilder subtitle = new StringBuilder();
        subtitle.append("Student: ").append(stu.displayName())
                .append(" | SIS ID: ").append(stu.sisId() == null ? "-" : stu.sisId())
                .append(" | Grade: ").append(stu.gradeLevel() == null ? "-" : stu.gradeLevel());
        if (stu.birthDate() != null) {
            subtitle.append(" | DOB: ").append(stu.birthDate());
        }
        if (sa.hostSchoolOnly()) {
            subtitle.append(" | Scope: Host Campus Alerts Only");
        }

        return new TabularReportDocument(
                "Emergency Action Plan",
                subtitle.toString(),
                clock.instant(),
                header,
                List.of("Section", "Item", "Action Steps & Details", "Location / Contact"),
                rows);
    }

    // ---- 2. Multilingual MCIR / Screening Compliance Notices --------------------------------------------

    /**
     * Normalizes a raw language name or ISO tag to one of {@code en}, {@code es}, {@code ar}, or {@code bn},
     * falling back to {@code en}.
     */
    public static String normalizeLanguageCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "en";
        }
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        if (clean.equals("es") || clean.startsWith("es-") || clean.startsWith("es_")
                || clean.contains("spanish") || clean.contains("espa") || clean.contains("castellano")) {
            return "es";
        }
        if (clean.equals("ar") || clean.startsWith("ar-") || clean.startsWith("ar_")
                || clean.contains("arab") || clean.contains("\u0639\u0631\u0628")) {
            return "ar";
        }
        if (clean.equals("bn") || clean.startsWith("bn-") || clean.startsWith("bn_")
                || clean.startsWith("ben") || clean.contains("bengali")
                || clean.contains("bangla") || clean.contains("\u09AC\u09BE\u0982\u09B2\u09BE")) {
            return "bn";
        }
        return "en";
    }

    /** Normalizes a notice type parameter to {@code mcir}, {@code screening}, or {@code combined}. */
    public static String normalizeNoticeType(String raw) {
        if (raw == null || raw.isBlank()) {
            return NOTICE_MCIR;
        }
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        return switch (clean) {
            case "screening", "k_screening", "screenings", "koha" -> NOTICE_SCREENING;
            case "combined", "all", "both" -> NOTICE_COMBINED;
            default -> NOTICE_MCIR;
        };
    }

    /**
     * Builds a localized MCIR immunization and/or Kindergarten screening compliance notice for a student.
     * Defaults to the primary guardian's {@code preferred_language} normalized to {@code en}/{@code es}/{@code ar}/{@code bn}.
     */
    public ComplianceNoticeDocument buildComplianceNotice(
            DataSource ds,
            long userId,
            String districtName,
            long studentId,
            String noticeType,
            String requestedLang) {
        Objects.requireNonNull(ds, "ds");
        StudentHealthAccess sa = access.studentAccessFor(ds, userId, studentId);
        if (!sa.moduleEnabled() || !sa.canViewTier2A()) {
            throw new SecurityException("Not authorized to generate health compliance notices for student " + studentId);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        StudentRow stu = loadStudent(jdbc, studentId)
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));
        SchoolYearInfo year = currentSchoolYear(jdbc);
        String resolvedDistrict = resolveDistrictName(jdbc, districtName);
        ComplianceSnapshot snap = evaluateStudentCompliance(jdbc, stu, year, todayInDistrictZone());

        String lang = (requestedLang != null && !requestedLang.isBlank())
                ? normalizeLanguageCode(requestedLang)
                : normalizeLanguageCode(loadPrimaryGuardianLanguage(jdbc, studentId));

        return composeNotice(stu, resolvedDistrict, year.name(), normalizeNoticeType(noticeType), lang, snap,
                todayInDistrictZone());
    }

    /**
     * Renders a zero-egress Latin-script compliance letter PDF for {@code en} and {@code es}.
     *
     * <p>Option A: cleanly rejects {@code ar} and {@code bn} with {@link IllegalArgumentException} directing
     * callers to the UTF-8 print / Outreach view so {@link PdfDocumentRenderer}'s embedded font CMAP check
     * never fails unexpectedly.
     */
    public byte[] renderComplianceLetterPdf(
            DataSource ds,
            long userId,
            String districtName,
            long studentId,
            String noticeType,
            String requestedLang) {
        ComplianceNoticeDocument notice = buildComplianceNotice(
                ds, userId, districtName, studentId, noticeType, requestedLang);
        if (!notice.pdfSupported()) {
            throw new IllegalArgumentException(
                    "PDF compliance letters support English (en) and Spanish (es) only. "
                            + "Use the UTF-8 print view (/students/" + studentId
                            + "/health/compliance-notice?lang=" + notice.languageCode()
                            + ") for language '" + notice.languageCode() + "'.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        StudentRow stu = loadStudent(jdbc, studentId)
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));
        DistrictHeader header = loadDistrictHeader(jdbc, districtName, stu.schoolId(), stu.schoolName());

        boolean es = "es".equals(notice.languageCode());
        List<List<String>> rows = new ArrayList<>();
        rows.add(List.of(es ? "Saludo" : "Greeting", notice.salutation()));
        rows.add(List.of(es ? "Aviso" : "Notice", notice.introParagraph()));
        if (notice.actionItems().isEmpty()) {
            rows.add(List.of(
                    es ? "Estado" : "Status",
                    es ? "Los registros de salud requeridos estan completos en este momento."
                            : "Required health compliance records are currently complete."));
        } else {
            int idx = 1;
            for (String item : notice.actionItems()) {
                rows.add(List.of((es ? "Accion " : "Action ") + idx++, item));
            }
        }
        if (notice.deadlineLine() != null && !notice.deadlineLine().isBlank()) {
            rows.add(List.of(es ? "Fecha limite" : "Due Date", notice.deadlineLine()));
        }
        rows.add(List.of(es ? "Siguiente paso" : "Next Steps", notice.closingParagraph()));

        String subtitle = (es ? "Estudiante: " : "Student: ") + notice.studentDisplayName()
                + " | ID: " + (notice.sisId() == null ? "-" : notice.sisId())
                + " | " + (es ? "Grado: " : "Grade: ") + (notice.gradeLevel() == null ? "-" : notice.gradeLevel())
                + " | " + notice.schoolYearName();

        TabularReportDocument doc = new TabularReportDocument(
                notice.heading(),
                subtitle,
                clock.instant(),
                header,
                List.of(es ? "Seccion" : "Section", es ? "Detalle" : "Details"),
                rows);
        return pdfRenderer.renderTabularReport(doc);
    }

    /**
     * Queues a multilingual compliance outreach notice for a student's active guardians, enforcing Tier-2A
     * authorization, FERPA Age-18 transfer-of-rights suppression, custody/{@code no_contact} flags, and
     * guardian SMS opt-out timestamps.
     */
    public QueuedOutreachResult queueOutreachNotice(
            DataSource ds, long userId, long studentId, String noticeType, String requestedLang) {
        return queueOutreachNotice(ds, userId, null, studentId, noticeType, requestedLang);
    }

    /** Overload accepting an explicit district display name. */
    public QueuedOutreachResult queueOutreachNotice(
            DataSource ds,
            long userId,
            String districtName,
            long studentId,
            String noticeType,
            String requestedLang) {
        Objects.requireNonNull(ds, "ds");
        StudentHealthAccess sa = access.studentAccessFor(ds, userId, studentId);
        if (!sa.moduleEnabled() || !sa.canViewTier2A()) {
            throw new SecurityException("Not authorized to queue health compliance notices for student " + studentId);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        StudentRow stu = loadStudent(jdbc, studentId)
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));
        SchoolYearInfo year = currentSchoolYear(jdbc);
        LocalDate today = todayInDistrictZone();
        String resolvedDistrict = resolveDistrictName(jdbc, districtName);
        String normalizedType = normalizeNoticeType(noticeType);
        ComplianceSnapshot snap = evaluateStudentCompliance(jdbc, stu, year, today);
        boolean adultStudent = PortalAccessService.isAdultStudent(stu.birthDate(), today);

        List<GuardianOutreachRow> guardians = loadActiveGuardiansForOutreach(jdbc, studentId);
        String defaultLang = (requestedLang != null && !requestedLang.isBlank())
                ? normalizeLanguageCode(requestedLang)
                : normalizeLanguageCode(guardians.isEmpty() ? null : guardians.getFirst().preferredLanguage());
        ComplianceNoticeDocument defaultNotice = composeNotice(
                stu, resolvedDistrict, year.name(), normalizedType, defaultLang, snap, today);

        List<PlannedHealthDelivery> planned = new ArrayList<>();
        Set<String> usedChannels = new LinkedHashSet<>();
        int queuedCount = 0;
        int ferpaSuppressedCount = 0;
        int optOutSuppressedCount = 0;
        int skippedNoDestCount = 0;

        for (GuardianOutreachRow g : guardians) {
            String lang = (requestedLang != null && !requestedLang.isBlank())
                    ? normalizeLanguageCode(requestedLang)
                    : normalizeLanguageCode(g.preferredLanguage());
            ComplianceNoticeDocument localized = lang.equals(defaultLang)
                    ? defaultNotice
                    : composeNotice(stu, resolvedDistrict, year.name(), normalizedType, lang, snap, today);
            String renderedBody = localized.plainTextBody();

            Optional<String> phoneOpt = OutreachDestinationNormalizer.normalizePhone(g.preferredPhone());
            Optional<String> emailOpt = OutreachDestinationNormalizer.normalizeEmail(g.email());

            // 1. FERPA Age-18 Gate: adult student without active guardian waiver -> suppressed_ferpa_age_18.
            if (adultStudent && !hasActiveFerpaWaiver(jdbc, studentId, g.guardianId(), today)) {
                String ch = phoneOpt.isPresent() ? OutreachChannel.SMS.dbValue() : OutreachChannel.EMAIL.dbValue();
                String dest = phoneOpt.orElseGet(() -> emailOpt.orElse("ferpa-age-18-redacted"));
                usedChannels.add(ch);
                planned.add(new PlannedHealthDelivery(
                        g.guardianId(), ch, dest, STATUS_SUPPRESSED_FERPA_AGE_18,
                        "ferpa_age_18_consent_required", lang, renderedBody));
                ferpaSuppressedCount++;
                continue;
            }

            // 2. Custody / no_contact / notifications-off gate on student_guardians.flags_json.
            if (OutreachComplianceGuard.hasMalformedFlags(g.flagsJson())
                    || OutreachComplianceGuard.hasCustodyRestriction(g.flagsJson())
                    || !OutreachComplianceGuard.receivesNotifications(g.flagsJson())) {
                String ch = phoneOpt.isPresent() ? OutreachChannel.SMS.dbValue() : OutreachChannel.EMAIL.dbValue();
                String dest = phoneOpt.orElseGet(() -> emailOpt.orElse("contact-restricted"));
                usedChannels.add(ch);
                planned.add(new PlannedHealthDelivery(
                        g.guardianId(), ch, dest, OutreachComplianceGuard.STATUS_SUPPRESSED_OPT_OUT,
                        OutreachComplianceGuard.CODE_CUSTODY_RESTRICTED, lang, renderedBody));
                optOutSuppressedCount++;
                continue;
            }

            if (phoneOpt.isEmpty() && emailOpt.isEmpty()) {
                skippedNoDestCount++;
                continue;
            }

            // 3. Evaluate SMS channel (respecting guardians.sms_opted_out_at, dbo.sms_opt_outs, and link flags).
            if (phoneOpt.isPresent()) {
                String phone = phoneOpt.get();
                usedChannels.add(OutreachChannel.SMS.dbValue());
                boolean smsBlocked = g.smsOptedOutAt() != null
                        || isPhoneInSmsOptOutRegistry(jdbc, phone)
                        || OutreachComplianceGuard.hasLinkChannelOptOut(g.flagsJson(), OutreachChannel.SMS);
                if (smsBlocked) {
                    planned.add(new PlannedHealthDelivery(
                            g.guardianId(), OutreachChannel.SMS.dbValue(), phone,
                            OutreachComplianceGuard.STATUS_SUPPRESSED_OPT_OUT,
                            OutreachComplianceGuard.CODE_SUPPRESSED_OPT_OUT, lang, renderedBody));
                    optOutSuppressedCount++;
                } else {
                    planned.add(new PlannedHealthDelivery(
                            g.guardianId(), OutreachChannel.SMS.dbValue(), phone,
                            OutreachComplianceGuard.STATUS_QUEUED, null, lang, renderedBody));
                    queuedCount++;
                }
            }

            // 4. Evaluate Email channel (respecting link email opt-out flag).
            if (emailOpt.isPresent()) {
                String email = emailOpt.get();
                usedChannels.add(OutreachChannel.EMAIL.dbValue());
                boolean emailBlocked = OutreachComplianceGuard.hasLinkChannelOptOut(
                        g.flagsJson(), OutreachChannel.EMAIL);
                if (emailBlocked) {
                    planned.add(new PlannedHealthDelivery(
                            g.guardianId(), OutreachChannel.EMAIL.dbValue(), email,
                            OutreachComplianceGuard.STATUS_SUPPRESSED_OPT_OUT,
                            OutreachComplianceGuard.CODE_SUPPRESSED_OPT_OUT, lang, renderedBody));
                    optOutSuppressedCount++;
                } else {
                    planned.add(new PlannedHealthDelivery(
                            g.guardianId(), OutreachChannel.EMAIL.dbValue(), email,
                            OutreachComplianceGuard.STATUS_QUEUED, null, lang, renderedBody));
                    queuedCount++;
                }
            }
        }

        if (usedChannels.isEmpty()) {
            usedChannels.add(OutreachChannel.EMAIL.dbValue());
        }

        String channelsJson = JSON.writeValueAsString(List.copyOf(usedChannels));
        Map<String, Object> audienceFilter = new LinkedHashMap<>();
        audienceFilter.put("source", "health_compliance_notice");
        audienceFilter.put("studentId", studentId);
        audienceFilter.put("noticeType", normalizedType);
        audienceFilter.put("languageCode", defaultLang);
        String audienceFilterJson = JSON.writeValueAsString(audienceFilter);

        String broadcastTitle = truncate("Health Compliance Notice (" + normalizedType + ") - " + stu.displayName(), 200);
        String broadcastStatus = queuedCount > 0 ? "scheduled" : "completed";

        List<DeliverySummary> persisted = new ArrayList<>(planned.size());
        long broadcastId;
        try {
            broadcastId = new ActorContextConnection(ds).callAs(userId, conn -> {
                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    long bId;
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.outreach_broadcasts (
                                school_id, title, body_text, channels_json, priority,
                                audience_filter_json, status, created_by_user_id
                            )
                            VALUES (?, ?, ?, ?, N'routine', ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)) {
                        ps.setLong(1, stu.schoolId());
                        ps.setString(2, broadcastTitle);
                        ps.setString(3, defaultNotice.plainTextBody());
                        ps.setString(4, channelsJson);
                        ps.setString(5, audienceFilterJson);
                        ps.setString(6, broadcastStatus);
                        ps.setLong(7, userId);
                        bId = readInsertedId(ps);
                    }

                    for (PlannedHealthDelivery item : planned) {
                        long dId;
                        try (PreparedStatement ps = conn.prepareStatement("""
                                INSERT INTO dbo.outreach_deliveries (
                                    broadcast_id, student_id, guardian_id, channel,
                                    destination_e164_or_email, status, error_code,
                                    language_code, rendered_body_text
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?);
                                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                """)) {
                            ps.setLong(1, bId);
                            ps.setLong(2, studentId);
                            if (item.guardianId() == null) {
                                ps.setNull(3, Types.BIGINT);
                            } else {
                                ps.setLong(3, item.guardianId());
                            }
                            ps.setString(4, item.channel());
                            ps.setString(5, item.destination());
                            ps.setString(6, item.status());
                            if (item.errorCode() == null) {
                                ps.setNull(7, Types.NVARCHAR);
                            } else {
                                ps.setString(7, item.errorCode());
                            }
                            ps.setString(8, item.languageCode());
                            ps.setString(9, item.renderedBodyText());
                            dId = readInsertedId(ps);
                        }
                        persisted.add(new DeliverySummary(
                                dId, item.guardianId(), item.channel(), item.destination(),
                                item.status(), item.errorCode(), item.languageCode()));
                    }

                    conn.commit();
                    return bId;
                } catch (SQLException | RuntimeException ex) {
                    try {
                        conn.rollback();
                    } catch (SQLException suppressed) {
                        ex.addSuppressed(suppressed);
                    }
                    throw ex;
                } finally {
                    conn.setAutoCommit(prevAuto);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to queue health compliance outreach notice", e);
        }

        return new QueuedOutreachResult(
                broadcastId, defaultLang, normalizedType, queuedCount,
                ferpaSuppressedCount, optOutSuppressedCount, skippedNoDestCount, persisted);
    }

    // ---- 3. Read-Only Parent/Student Portal Health Compliance Summary -----------------------------------

    /**
     * Loads a strictly read-only health compliance summary for Parent and Student Portals.
     *
     * <p>Exposes ONLY Tier-2A compliance facts (MCIR status, missing vaccine groups, Kindergarten screening
     * completion flags, and active waiver flag). Never queries Tier-2B clinic visits, MAR records, or Tier-3
     * encrypted clinical notes.
     */
    public PortalHealthComplianceSummary loadPortalComplianceSummary(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds) || studentId <= 0) {
            return PortalHealthComplianceSummary.disabled(studentId);
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<StudentRow> stuOpt = loadStudent(jdbc, studentId);
        if (stuOpt.isEmpty()) {
            return PortalHealthComplianceSummary.disabled(studentId);
        }
        StudentRow stu = stuOpt.get();
        SchoolYearInfo year = currentSchoolYear(jdbc);
        LocalDate today = todayInDistrictZone();
        ComplianceSnapshot snap = evaluateStudentCompliance(jdbc, stu, year, today);

        String grade = stu.gradeLevel() == null ? "" : stu.gradeLevel().trim().toUpperCase(Locale.ROOT);
        boolean kRequired = K_GRADES.contains(grade);
        Set<String> completedScreenings = new LinkedHashSet<>();
        for (ScreeningRecord s : snap.screenings()) {
            if (s.screeningType() != null && s.result() != null
                    && !"pending".equalsIgnoreCase(s.result().trim())) {
                completedScreenings.add(s.screeningType().trim().toLowerCase(Locale.ROOT));
            }
        }

        return new PortalHealthComplianceSummary(
                true,
                studentId,
                year.name(),
                snap.assessment().effectiveStatus(),
                snap.cohort().dbValue(),
                snap.provisionalNextDueOn(),
                snap.assessment().missingVaccineGroups(),
                kRequired,
                completedScreenings.contains("vision"),
                completedScreenings.contains("hearing"),
                completedScreenings.contains("dental_koha"),
                snap.assessment().missingScreenings(),
                snap.hasActiveWaiver());
    }

    // ---- Internal localized notice builder --------------------------------------------------------------

    private static ComplianceNoticeDocument composeNotice(
            StudentRow stu,
            String districtName,
            String schoolYearName,
            String noticeType,
            String lang,
            ComplianceSnapshot snap,
            LocalDate today) {
        boolean rtl = "ar".equals(lang);
        boolean pdfSupported = "en".equals(lang) || "es".equals(lang);
        LocalComplianceAssessment eval = snap.assessment();

        boolean includeMcir = NOTICE_MCIR.equals(noticeType) || NOTICE_COMBINED.equals(noticeType);
        boolean includeScreening = NOTICE_SCREENING.equals(noticeType) || NOTICE_COMBINED.equals(noticeType);

        List<String> missingVaccines = includeMcir ? eval.missingVaccineGroups() : List.of();
        List<String> missingScreenings = includeScreening ? eval.missingScreenings() : List.of();
        LocalDate provDue = includeMcir ? snap.provisionalNextDueOn() : null;

        String heading;
        String salutation;
        String intro;
        List<String> items = new ArrayList<>();
        String deadline = "";
        String closing;

        switch (lang) {
            case "es" -> {
                heading = switch (noticeType) {
                    case NOTICE_SCREENING -> "Aviso de Examenes de Salud de Kindergarten";
                    case NOTICE_COMBINED -> "Aviso de Cumplimiento de Vacunas y Examenes de Salud";
                    default -> "Aviso de Cumplimiento de Vacunas Escolares (MCIR)";
                };
                salutation = "Estimada familia de " + stu.displayName() + ":";
                intro = "Segun los registros de salud escolar de " + stu.schoolName() + " para el ano escolar "
                        + schoolYearName + ", el estado actual de cumplimiento de " + stu.displayName()
                        + " es: " + localizedStatus("es", eval.effectiveStatus()) + ".";
                if (!missingVaccines.isEmpty()) {
                    items.add("Vacunas faltantes o pendientes de documentacion: " + String.join(", ", missingVaccines) + ".");
                }
                if (!missingScreenings.isEmpty()) {
                    items.add("Examenes de Kindergarten pendientes: "
                            + formatScreeningList("es", missingScreenings) + ".");
                }
                if (items.isEmpty()) {
                    items.add("No hay elementos de cumplimiento pendientes en este momento.");
                }
                if (provDue != null) {
                    deadline = "Fecha limite del periodo provisional: " + provDue + ".";
                } else if (!missingVaccines.isEmpty()) {
                    deadline = "Entregue el registro actualizado antes del 1 de noviembre (meta 90%) o del 1 de febrero (meta 95%).";
                }
                closing = "Por favor entregue un registro actualizado de vacunas, constancia de examen o exencion certificada "
                        + "por el departamento de salud local a la clinica escolar de " + stu.schoolName() + ".";
            }
            case "ar" -> {
                heading = switch (noticeType) {
                    case NOTICE_SCREENING -> "\u0625\u0634\u0639\u0627\u0631 \u0641\u062d\u0648\u0635\u0627\u062a \u0627\u0644\u0635\u062d\u0629 \u0644\u0631\u064a\u0627\u0636 \u0627\u0644\u0623\u0637\u0641\u0627\u0644";
                    case NOTICE_COMBINED -> "\u0625\u0634\u0639\u0627\u0631 \u0627\u0644\u0627\u0644\u062a\u0632\u0627\u0645 \u0628\u0627\u0644\u062a\u0637\u0639\u064a\u0645\u0627\u062a \u0648\u0627\u0644\u0641\u062d\u0648\u0635\u0627\u062a \u0627\u0644\u0635\u062d\u064a\u0629";
                    default -> "\u0625\u0634\u0639\u0627\u0631 \u0627\u0644\u0627\u0644\u062a\u0632\u0627\u0645 \u0628\u0627\u0644\u062a\u0637\u0639\u064a\u0645\u0627\u062a \u0627\u0644\u0645\u062f\u0631\u0633\u064a\u0629 (MCIR)";
                };
                salutation = "\u0623\u0633\u0631\u0629 \u0627\u0644\u0637\u0627\u0644\u0628/\u0627\u0644\u0637\u0627\u0644\u0628\u0629 " + stu.displayName() + " \u0627\u0644\u0643\u0631\u064a\u0645\u0629\u060c";
                intro = "\u0648\u0641\u0642\u0627\u064b \u0644\u0633\u062c\u0644\u0627\u062a \u0627\u0644\u0635\u062d\u0629 \u0627\u0644\u0645\u062f\u0631\u0633\u064a\u0629 \u0641\u064a " + stu.schoolName()
                        + " \u0644\u0644\u0639\u0627\u0645 \u0627\u0644\u062f\u0631\u0627\u0633\u064a " + schoolYearName
                        + "\u060c \u062d\u0627\u0644\u0629 \u0627\u0644\u0627\u0644\u062a\u0632\u0627\u0645 \u0627\u0644\u062d\u0627\u0644\u064a\u0629 \u0644\u0644\u0637\u0627\u0644\u0628/\u0627\u0644\u0637\u0627\u0644\u0628\u0629 \u0647\u064a: "
                        + localizedStatus("ar", eval.effectiveStatus()) + ".";
                if (!missingVaccines.isEmpty()) {
                    items.add("\u0627\u0644\u062a\u0637\u0639\u064a\u0645\u0627\u062a \u0627\u0644\u0645\u0637\u0644\u0648\u0628\u0629 \u0623\u0648 \u063a\u064a\u0631 \u0627\u0644\u0645\u0643\u062a\u0645\u0644\u0629: " + String.join(", ", missingVaccines));
                }
                if (!missingScreenings.isEmpty()) {
                    items.add("\u0641\u062d\u0648\u0635\u0627\u062a \u0631\u064a\u0627\u0636 \u0627\u0644\u0623\u0637\u0641\u0627\u0644 \u0627\u0644\u0645\u0637\u0644\u0648\u0628\u0629: " + formatScreeningList("ar", missingScreenings));
                }
                if (items.isEmpty()) {
                    items.add("\u0644\u0627 \u062a\u0648\u062c\u062f \u0645\u062a\u0637\u0644\u0628\u0627\u062a \u0635\u062d\u064a\u0629 \u0646\u0627\u0642\u0635\u0629 \u062d\u0627\u0644\u064a\u0627\u064b.");
                }
                if (provDue != null) {
                    deadline = "\u0627\u0644\u0645\u0648\u0639\u062f \u0627\u0644\u0646\u0647\u0627\u0626\u064a \u0644\u0644\u0641\u062a\u0631\u0629 \u0627\u0644\u0645\u0624\u0642\u062a\u0629: " + provDue;
                } else if (!missingVaccines.isEmpty()) {
                    deadline = "\u064a\u0631\u062c\u0649 \u062a\u0642\u062f\u064a\u0645 \u0627\u0644\u0633\u062c\u0644 \u0627\u0644\u0645\u062d\u062f\u062b \u0642\u0628\u0644 1 \u0646\u0648\u0641\u0645\u0628\u0631 \u0623\u0648 1 \u0641\u0628\u0631\u0627\u064a\u0631.";
                }
                closing = "\u064a\u0631\u062c\u0649 \u062a\u0633\u0644\u064a\u0645 \u0633\u062c\u0644 \u0627\u0644\u062a\u0637\u0639\u064a\u0645 \u0627\u0644\u0645\u062d\u062f\u062b \u0623\u0648 \u0625\u0639\u0641\u0627\u0621 \u0645\u0639\u062a\u0645\u062f \u0645\u0646 \u062f\u0627\u0626\u0631\u0629 \u0627\u0644\u0635\u062d\u0629 \u0627\u0644\u0645\u062d\u0644\u064a\u0629 \u0625\u0644\u0649 \u0639\u064a\u0627\u062f\u0629 \u0627\u0644\u0645\u062f\u0631\u0633\u0629 \u0641\u064a " + stu.schoolName() + ".";
            }
            case "bn" -> {
                heading = switch (noticeType) {
                    case NOTICE_SCREENING -> "\u0995\u09bf\u09a8\u09cd\u09a1\u09be\u09b0\u0997\u09be\u09b0\u09cd\u099f\u09c7\u09a8 \u09b8\u09cd\u09ac\u09be\u09b8\u09cd\u09a5\u09cd\u09af \u09aa\u09b0\u09c0\u0995\u09cd\u09b7\u09be\u09b0 \u09ac\u09bf\u099c\u09cd\u099e\u09aa\u09cd\u09a4\u09bf";
                    case NOTICE_COMBINED -> "\u099f\u09bf\u0995\u09be \u0993 \u09b8\u09cd\u09ac\u09be\u09b8\u09cd\u09a5\u09cd\u09af \u09aa\u09b0\u09c0\u0995\u09cd\u09b7\u09be \u09b8\u09ae\u09cd\u09ae\u09a4\u09bf \u09ac\u09bf\u099c\u09cd\u099e\u09aa\u09cd\u09a4\u09bf";
                    default -> "\u09b8\u09cd\u0995\u09c1\u09b2 \u099f\u09bf\u0995\u09be\u09a6\u09be\u09a8 \u09b8\u09ae\u09cd\u09ae\u09a4\u09bf \u09ac\u09bf\u099c\u09cd\u099e\u09aa\u09cd\u09a4\u09bf (MCIR)";
                };
                salutation = "\u09aa\u09cd\u09b0\u09bf\u09df " + stu.displayName() + "-\u098f\u09b0 \u0985\u09ad\u09bf\u09ad\u09be\u09ac\u0995,";
                intro = schoolYearName + " \u09b6\u09bf\u0995\u09cd\u09b7\u09be\u09ac\u09b0\u09cd\u09b7\u09c7\u09b0 \u099c\u09a8\u09cd\u09af " + stu.schoolName()
                        + "-\u098f\u09b0 \u09b8\u09cd\u0995\u09c1\u09b2 \u09b8\u09cd\u09ac\u09be\u09b8\u09cd\u09a5\u09cd\u09af \u09a8\u09a5\u09bf \u0985\u09a8\u09c1\u09af\u09be\u09df\u09c0, " + stu.displayName()
                        + "-\u098f\u09b0 \u09ac\u09b0\u09cd\u09a4\u09ae\u09be\u09a8 \u0985\u09ac\u09b8\u09cd\u09a5\u09be: "
                        + localizedStatus("bn", eval.effectiveStatus()) + "\u0964";
                if (!missingVaccines.isEmpty()) {
                    items.add("\u09ac\u09be\u0995\u09bf \u09a5\u09be\u0995\u09be \u099f\u09bf\u0995\u09be\u09b0 \u09a4\u09be\u09b2\u09bf\u0995\u09be: " + String.join(", ", missingVaccines));
                }
                if (!missingScreenings.isEmpty()) {
                    items.add("\u09ac\u09be\u0995\u09bf \u09a5\u09be\u0995\u09be \u0995\u09bf\u09a8\u09cd\u09a1\u09be\u09b0\u0997\u09be\u09b0\u09cd\u099f\u09c7\u09a8 \u09b8\u09cd\u09ac\u09be\u09b8\u09cd\u09a5\u09cd\u09af \u09aa\u09b0\u09c0\u0995\u09cd\u09b7\u09be: " + formatScreeningList("bn", missingScreenings));
                }
                if (items.isEmpty()) {
                    items.add("\u09ac\u09b0\u09cd\u09a4\u09ae\u09be\u09a8\u09c7 \u0995\u09cb\u09a8\u09cb \u09ac\u0995\u09c7\u09df\u09be \u09b8\u09cd\u09ac\u09be\u09b8\u09cd\u09a5\u09cd\u09af \u09a8\u09a5\u09bf \u09a8\u09c7\u0987\u0964");
                }
                if (provDue != null) {
                    deadline = "\u0985\u09b8\u09cd\u09a5\u09be\u09df\u09c0 \u09b8\u09ae\u09df\u09b8\u09c0\u09ae\u09be \u09b6\u09c7\u09b7 \u09b9\u0993\u09df\u09be\u09b0 \u09a4\u09be\u09b0\u09bf\u0996: " + provDue;
                } else if (!missingVaccines.isEmpty()) {
                    deadline = "\u0985\u09a8\u09c1\u0997\u09cd\u09b0\u09b9 \u0995\u09b0\u09c7 \u09e7 \u09a8\u09ad\u09c7\u09ae\u09cd\u09ac\u09b0 \u09ac\u09be \u09e7 \u09ab\u09c7\u09ac\u09cd\u09b0\u09c1\u09df\u09be\u09b0\u09bf\u09b0 \u09ae\u09a7\u09cd\u09af\u09c7 \u09b9\u09be\u09b2\u09a8\u09be\u0997\u09be\u09a6 \u09a8\u09a5\u09bf \u099c\u09ae\u09be \u09a6\u09bf\u09a8\u0964";
                }
                closing = "\u0985\u09a8\u09c1\u0997\u09cd\u09b0\u09b9 \u0995\u09b0\u09c7 \u09b9\u09be\u09b2\u09a8\u09be\u0997\u09be\u09a6 \u099f\u09bf\u0995\u09be \u09b0\u09c7\u0995\u09b0\u09cd\u09a1, \u09b8\u09cd\u09ac\u09be\u09b8\u09cd\u09a5\u09cd\u09af \u09aa\u09b0\u09c0\u0995\u09cd\u09b7\u09be\u09b0 \u09b8\u09a8\u09a6 \u0985\u09a5\u09ac\u09be \u09b8\u09cd\u09a5\u09be\u09a8\u09c0\u09df \u09b8\u09cd\u09ac\u09be\u09b8\u09cd\u09a5\u09cd\u09af \u09ac\u09bf\u09ad\u09be\u0997\u09c7\u09b0 \u0985\u09a8\u09c1\u09ae\u09cb\u09a6\u09bf\u09a4 \u099b\u09be\u09dc\u09aa\u09a4\u09cd\u09b0 "
                        + stu.schoolName() + "-\u098f\u09b0 \u09b8\u09cd\u0995\u09c1\u09b2 \u0995\u09cd\u09b2\u09bf\u09a8\u09bf\u0995\u09c7 \u099c\u09ae\u09be \u09a6\u09bf\u09a8\u0964";
            }
            default -> {
                heading = switch (noticeType) {
                    case NOTICE_SCREENING -> "Kindergarten Health Screening Notice";
                    case NOTICE_COMBINED -> "School Immunization & Health Screening Notice";
                    default -> "School Immunization Compliance Notice (MCIR)";
                };
                salutation = "Dear Family of " + stu.displayName() + ",";
                intro = "According to school health records at " + stu.schoolName() + " for the "
                        + schoolYearName + " school year, the current compliance status for "
                        + stu.displayName() + " is: " + localizedStatus("en", eval.effectiveStatus()) + ".";
                if (!missingVaccines.isEmpty()) {
                    items.add("Missing or unverified vaccine groups: " + String.join(", ", missingVaccines) + ".");
                }
                if (!missingScreenings.isEmpty()) {
                    items.add("Missing Kindergarten health screenings: "
                            + formatScreeningList("en", missingScreenings) + ".");
                }
                if (items.isEmpty()) {
                    items.add("No missing immunization or screening items are currently on file.");
                }
                if (provDue != null) {
                    deadline = "Provisional grace period due date: " + provDue + ".";
                } else if (!missingVaccines.isEmpty()) {
                    deadline = "Please submit updated documentation prior to the November 1 (90%) or February 1 (95%) reporting deadline.";
                }
                closing = "Please provide an updated immunization record, screening verification, or a certified Local Health "
                        + "Department waiver to the school health clinic at " + stu.schoolName() + ".";
            }
        }

        StringBuilder plain = new StringBuilder();
        plain.append(heading).append("\n")
                .append(districtName).append(" - ").append(stu.schoolName()).append("\n\n")
                .append(salutation).append("\n")
                .append(intro).append("\n");
        for (String item : items) {
            plain.append("- ").append(item).append("\n");
        }
        if (!deadline.isBlank()) {
            plain.append(deadline).append("\n");
        }
        plain.append("\n").append(closing);

        return new ComplianceNoticeDocument(
                stu.id(),
                stu.sisId(),
                stu.displayName(),
                stu.gradeLevel(),
                stu.schoolName(),
                districtName,
                schoolYearName,
                noticeType,
                lang,
                rtl,
                pdfSupported,
                heading,
                salutation,
                intro,
                items,
                deadline,
                closing,
                plain.toString(),
                eval.effectiveStatus(),
                provDue,
                missingVaccines,
                missingScreenings,
                today);
    }

    private static String localizedStatus(String lang, String status) {
        String s = status == null ? "incomplete" : status.trim().toLowerCase(Locale.ROOT);
        return switch (lang) {
            case "es" -> switch (s) {
                case "complete" -> "Completo";
                case "waiver" -> "Exencion certificada";
                case "provisional" -> "Provisional";
                case "exempt_not_reportable" -> "No reportable";
                default -> "Incompleto";
            };
            case "ar" -> switch (s) {
                case "complete" -> "\u0645\u0643\u062a\u0645\u0644";
                case "waiver" -> "\u0625\u0639\u0641\u0627\u0621 \u0645\u0639\u062a\u0645\u062f";
                case "provisional" -> "\u0645\u0624\u0642\u062a";
                case "exempt_not_reportable" -> "\u063a\u064a\u0631 \u0645\u0637\u0644\u0648\u0628 \u0644\u0644\u062a\u0642\u0631\u064a\u0631";
                default -> "\u063a\u064a\u0631 \u0645\u0643\u062a\u0645\u0644";
            };
            case "bn" -> switch (s) {
                case "complete" -> "\u09b8\u09ae\u09cd\u09aa\u09c2\u09b0\u09cd\u09a3";
                case "waiver" -> "\u0985\u09a8\u09c1\u09ae\u09cb\u09a6\u09bf\u09a4 \u099b\u09be\u09dc\u09aa\u09a4\u09cd\u09b0";
                case "provisional" -> "\u0985\u09b8\u09cd\u09a5\u09be\u09df\u09c0";
                case "exempt_not_reportable" -> "\u09aa\u09cd\u09b0\u09af\u09cb\u099c\u09cd\u09af \u09a8\u09df";
                default -> "\u0985\u09b8\u09ae\u09cd\u09aa\u09c2\u09b0\u09cd\u09a3";
            };
            default -> switch (s) {
                case "complete" -> "Complete";
                case "waiver" -> "Certified Waiver";
                case "provisional" -> "Provisional";
                case "exempt_not_reportable" -> "Not Reportable";
                default -> "Incomplete";
            };
        };
    }

    private static String formatScreeningList(String lang, List<String> codes) {
        List<String> labels = new ArrayList<>(codes.size());
        for (String code : codes) {
            String c = code == null ? "" : code.trim().toLowerCase(Locale.ROOT);
            labels.add(switch (lang) {
                case "es" -> switch (c) {
                    case "vision" -> "Vision";
                    case "hearing" -> "Audicion";
                    case "dental_koha" -> "Dental (KOHA)";
                    default -> c;
                };
                case "ar" -> switch (c) {
                    case "vision" -> "\u0641\u062d\u0635 \u0627\u0644\u0646\u0638\u0631";
                    case "hearing" -> "\u0641\u062d\u0635 \u0627\u0644\u0633\u0645\u0639";
                    case "dental_koha" -> "\u0641\u062d\u0635 \u0627\u0644\u0623\u0633\u0646\u0627\u0646 (KOHA)";
                    default -> c;
                };
                case "bn" -> switch (c) {
                    case "vision" -> "\u09a6\u09c3\u09b7\u09cd\u099f\u09bf \u09aa\u09b0\u09c0\u0995\u09cd\u09b7\u09be";
                    case "hearing" -> "\u09b6\u09cd\u09b0\u09ac\u09a3 \u09aa\u09b0\u09c0\u0995\u09cd\u09b7\u09be";
                    case "dental_koha" -> "\u09a6\u09a8\u09cd\u09a4 \u09aa\u09b0\u09c0\u0995\u09cd\u09b7\u09be (KOHA)";
                    default -> c;
                };
                default -> switch (c) {
                    case "vision" -> "Vision";
                    case "hearing" -> "Hearing";
                    case "dental_koha" -> "Dental (KOHA)";
                    default -> c;
                };
            });
        }
        return String.join(", ", labels);
    }

    // ---- Internal queries & compliance evaluation -------------------------------------------------------

    private record StudentRow(
            long id,
            String sisId,
            String firstName,
            String lastName,
            String preferredFirstName,
            LocalDate birthDate,
            String gradeLevel,
            long schoolId,
            String schoolName) {

        String displayName() {
            String first = (preferredFirstName != null && !preferredFirstName.isBlank())
                    ? preferredFirstName.trim()
                    : (firstName == null ? "" : firstName.trim());
            String last = lastName == null ? "" : lastName.trim();
            return (first + " " + last).trim();
        }
    }

    private record SchoolYearInfo(long id, String name, int startYear) {}

    private record EmergencyContactLine(String nameAndRelation, String detail, String phone) {}

    private record GuardianOutreachRow(
            long guardianId,
            String firstName,
            String lastName,
            String email,
            String phoneMobile,
            String phoneHome,
            String phoneWork,
            String preferredPhoneKind,
            String preferredLanguage,
            Instant smsOptedOutAt,
            String flagsJson) {

        String preferredPhone() {
            String candidate = switch (preferredPhoneKind == null ? "mobile" : preferredPhoneKind) {
                case "home" -> phoneHome;
                case "work" -> phoneWork;
                default -> phoneMobile;
            };
            if (candidate != null && !candidate.isBlank()) {
                return candidate;
            }
            for (String p : new String[] {phoneMobile, phoneHome, phoneWork}) {
                if (p != null && !p.isBlank()) {
                    return p;
                }
            }
            return null;
        }
    }

    private record PlannedHealthDelivery(
            Long guardianId,
            String channel,
            String destination,
            String status,
            String errorCode,
            String languageCode,
            String renderedBodyText) {}

    private record ComplianceSnapshot(
            CohortClassification cohort,
            LocalComplianceAssessment assessment,
            LocalDate provisionalNextDueOn,
            List<ScreeningRecord> screenings,
            boolean hasActiveWaiver) {}

    private ComplianceSnapshot evaluateStudentCompliance(
            JdbcClient jdbc, StudentRow stu, SchoolYearInfo year, LocalDate evalDate) {
        ImmunizationCompliancePack immPack = statePack.immunizationPack()
                .orElseThrow(() -> new IllegalStateException(
                        "Active state compliance pack does not define immunization rules."));

        LocalDate earliest = jdbc.sql("SELECT MIN(start_date) FROM dbo.enrollments WHERE student_id = ?")
                .param(stu.id())
                .query(LocalDate.class)
                .optional()
                .orElse(null);

        boolean priorDk = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.enrollments
                        WHERE student_id = ? AND school_year_id < ?
                          AND UPPER(ISNULL(grade_level, N'')) IN (N'DK', N'Y5', N'TK')
                        """)
                .params(stu.id(), year.id())
                .query(Integer.class)
                .single() > 0;

        String priorStatus = jdbc.sql("""
                        SELECT TOP (1) mcir_status FROM dbo.health_mcir_statuses
                        WHERE student_id = ? AND school_year_id < ?
                        ORDER BY school_year_id DESC
                        """)
                .params(stu.id(), year.id())
                .query(String.class)
                .optional()
                .orElse(null);

        record StoredMcir(String status, String source, LocalDate provDue) {}
        StoredMcir stored = jdbc.sql("""
                        SELECT mcir_status, status_source, provisional_next_due_on
                        FROM dbo.health_mcir_statuses
                        WHERE student_id = ? AND school_year_id = ?
                        """)
                .params(stu.id(), year.id())
                .query((rs, n) -> {
                    Date pd = rs.getDate("provisional_next_due_on");
                    return new StoredMcir(
                            rs.getString("mcir_status"),
                            rs.getString("status_source"),
                            pd != null ? pd.toLocalDate() : null);
                })
                .optional()
                .orElse(new StoredMcir(null, null, null));

        List<DoseRecord> doses = jdbc.sql("""
                        SELECT cvx_code, vaccine_group, administered_on, disease_history_verified
                        FROM dbo.health_immunization_doses
                        WHERE student_id = ? AND voided_at IS NULL
                        """)
                .param(stu.id())
                .query((rs, n) -> new DoseRecord(
                        rs.getString(1), rs.getString(2),
                        rs.getDate(3).toLocalDate(), rs.getBoolean(4)))
                .list();

        List<WaiverRecord> waivers = jdbc.sql("""
                        SELECT waiver_type, exempted_vaccine_groups_json, lhd_certified, lhd_jurisdiction_code,
                               lhd_certified_on, physician_name, is_permanent, effective_on, expires_on, cohort_milestone
                        FROM dbo.health_immunization_waivers
                        WHERE student_id = ? AND school_year_id = ? AND revoked_at IS NULL
                        """)
                .params(stu.id(), year.id())
                .query((rs, n) -> {
                    Date lhdDate = rs.getDate("lhd_certified_on");
                    Date exp = rs.getDate("expires_on");
                    List<String> groups = JSON.readValue(rs.getString("exempted_vaccine_groups_json"), STRING_LIST);
                    return new WaiverRecord(
                            rs.getString("waiver_type"), groups,
                            rs.getBoolean("lhd_certified"), rs.getString("lhd_jurisdiction_code"),
                            lhdDate != null ? lhdDate.toLocalDate() : null, rs.getString("physician_name"),
                            rs.getBoolean("is_permanent"), rs.getDate("effective_on").toLocalDate(),
                            exp != null ? exp.toLocalDate() : null, rs.getString("cohort_milestone"));
                })
                .list();

        List<ScreeningRecord> screenings = jdbc.sql("""
                        SELECT screening_type, screened_on, result, koha_treatment_class
                        FROM dbo.health_screenings
                        WHERE student_id = ? AND school_year_id = ?
                        """)
                .params(stu.id(), year.id())
                .query((rs, n) -> {
                    Date d = rs.getDate("screened_on");
                    return new ScreeningRecord(
                            rs.getString(1), d != null ? d.toLocalDate() : null,
                            rs.getString(3), rs.getString(4));
                })
                .list();

        CohortClassification cohort = immPack.classifyStudent(
                new CohortInput(stu.gradeLevel(), earliest, year.startYear(), priorDk, priorStatus));
        String auth = "mcir_import".equals(stored.source()) ? stored.status() : null;
        LocalComplianceAssessment assessment = immPack.evaluateLocally(new StudentImmunizationSnapshot(
                stu.gradeLevel(), cohort, evalDate, auth, stored.provDue(), doses, waivers, screenings));

        boolean activeWaiver = waivers.stream().anyMatch(w ->
                (w.effectiveOn() == null || !w.effectiveOn().isAfter(evalDate))
                        && (w.permanent() || w.expiresOn() == null || !w.expiresOn().isBefore(evalDate)));

        return new ComplianceSnapshot(cohort, assessment, stored.provDue(), screenings, activeWaiver);
    }

    private LocalDate todayInDistrictZone() {
        return LocalDate.now(clock.withZone(districtZone));
    }

    private static Optional<StudentRow> loadStudent(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT st.id, st.sis_id, st.first_name, st.last_name, st.preferred_first_name,
                               st.birth_date, st.grade_level, st.school_id, sc.name AS school_name
                        FROM dbo.students AS st
                        JOIN dbo.schools AS sc ON sc.id = st.school_id
                        WHERE st.id = ?
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    Date dob = rs.getDate("birth_date");
                    return new StudentRow(
                            rs.getLong("id"),
                            rs.getString("sis_id"),
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            rs.getString("preferred_first_name"),
                            dob == null ? null : dob.toLocalDate(),
                            rs.getString("grade_level"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"));
                })
                .optional();
    }

    private static List<EmergencyContactLine> loadSafeEmergencyContacts(JdbcClient jdbc, long studentId) {
        List<EmergencyContactLine> out = new ArrayList<>();
        // 1. Active, non-restricted guardians ordered by emergency_priority.
        jdbc.sql("""
                        SELECT g.first_name, g.last_name, sg.relationship, sg.emergency_priority, sg.flags_json,
                               g.phone_mobile, g.phone_home, g.phone_work, g.preferred_phone_kind
                        FROM dbo.student_guardians AS sg
                        JOIN dbo.guardians AS g ON g.id = sg.guardian_id
                        WHERE sg.student_id = ?
                          AND sg.ended_at IS NULL
                        ORDER BY ISNULL(sg.emergency_priority, 99), sg.id
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    String flagsJson = rs.getString("flags_json");
                    if (OutreachComplianceGuard.hasMalformedFlags(flagsJson)
                            || OutreachComplianceGuard.hasCustodyRestriction(flagsJson)) {
                        return null;
                    }
                    String name = formatPersonName(rs.getString("first_name"), rs.getString("last_name"));
                    String rel = rs.getString("relationship");
                    int prio = rs.getInt("emergency_priority");
                    boolean hasPrio = !rs.wasNull();
                    String phone = pickPhone(
                            rs.getString("preferred_phone_kind"),
                            rs.getString("phone_mobile"),
                            rs.getString("phone_home"),
                            rs.getString("phone_work"));
                    String label = rel != null && !rel.isBlank() ? name + " (" + rel + ")" : name;
                    String detail = hasPrio ? "Guardian - Emergency priority " + prio : "Guardian";
                    out.add(new EmergencyContactLine(label, detail, phone == null ? "No phone on file" : phone));
                    return null;
                })
                .list();

        // 2. Non-guardian emergency contacts ordered by priority.
        jdbc.sql("""
                        SELECT first_name, last_name, relationship, phone_primary, phone_alternate,
                               priority, can_pick_up
                        FROM dbo.emergency_contacts
                        WHERE student_id = ?
                        ORDER BY priority ASC, id ASC
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    String name = formatPersonName(rs.getString("first_name"), rs.getString("last_name"));
                    String rel = rs.getString("relationship");
                    String label = rel != null && !rel.isBlank() ? name + " (" + rel + ")" : name;
                    int prio = rs.getInt("priority");
                    boolean pickup = rs.getBoolean("can_pick_up");
                    String detail = "Priority " + prio + (pickup ? " - Authorized pickup" : "");
                    String p1 = rs.getString("phone_primary");
                    String p2 = rs.getString("phone_alternate");
                    String phone = (p2 != null && !p2.isBlank()) ? p1 + " / " + p2 : p1;
                    out.add(new EmergencyContactLine(label, detail, phone == null ? "No phone on file" : phone));
                    return null;
                })
                .list();

        return out;
    }

    private static List<GuardianOutreachRow> loadActiveGuardiansForOutreach(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT sg.guardian_id, g.first_name, g.last_name, g.email,
                               g.phone_mobile, g.phone_home, g.phone_work, g.preferred_phone_kind,
                               g.preferred_language, g.sms_opted_out_at, sg.flags_json
                        FROM dbo.student_guardians AS sg
                        JOIN dbo.guardians AS g ON g.id = sg.guardian_id
                        WHERE sg.student_id = ?
                          AND sg.ended_at IS NULL
                        ORDER BY ISNULL(sg.emergency_priority, 99), sg.id
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    Timestamp optOut = rs.getTimestamp("sms_opted_out_at");
                    return new GuardianOutreachRow(
                            rs.getLong("guardian_id"),
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            rs.getString("email"),
                            rs.getString("phone_mobile"),
                            rs.getString("phone_home"),
                            rs.getString("phone_work"),
                            rs.getString("preferred_phone_kind"),
                            rs.getString("preferred_language"),
                            optOut == null ? null : optOut.toInstant(),
                            rs.getString("flags_json"));
                })
                .list();
    }

    private static String loadPrimaryGuardianLanguage(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT TOP (1) g.preferred_language
                        FROM dbo.student_guardians AS sg
                        JOIN dbo.guardians AS g ON g.id = sg.guardian_id
                        WHERE sg.student_id = ?
                          AND sg.ended_at IS NULL
                        ORDER BY ISNULL(sg.emergency_priority, 99), sg.id
                        """)
                .param(studentId)
                .query((rs, n) -> rs.getString("preferred_language"))
                .optional()
                .orElse(null);
    }

    private static boolean hasActiveFerpaWaiver(JdbcClient jdbc, long studentId, long guardianId, LocalDate today) {
        Date sqlToday = Date.valueOf(today);
        Integer count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.student_ferpa_waivers
                        WHERE student_id = ?
                          AND guardian_id = ?
                          AND revoked_at IS NULL
                          AND effective_on <= ?
                          AND (expires_on IS NULL OR expires_on >= ?)
                        """)
                .params(studentId, guardianId, sqlToday, sqlToday)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private static boolean isPhoneInSmsOptOutRegistry(JdbcClient jdbc, String phoneE164) {
        Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo.sms_opt_outs WHERE phone_e164 = ? AND opted_out = 1")
                .param(phoneE164)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private static DistrictHeader loadDistrictHeader(
            JdbcClient jdbc, String districtName, long schoolId, String fallbackSchoolName) {
        String resolvedDistrict = resolveDistrictName(jdbc, districtName);
        record SchoolMeta(String name, String code) {}
        SchoolMeta school = jdbc.sql("SELECT name, state_school_code FROM dbo.schools WHERE id = ?")
                .param(schoolId)
                .query((rs, n) -> new SchoolMeta(rs.getString("name"), rs.getString("state_school_code")))
                .optional()
                .orElse(new SchoolMeta(fallbackSchoolName == null ? "" : fallbackSchoolName, ""));
        return new DistrictHeader(resolvedDistrict, "", school.name(), school.code());
    }

    private static String resolveDistrictName(JdbcClient jdbc, String districtName) {
        if (districtName != null && !districtName.isBlank()) {
            return districtName.trim();
        }
        return jdbc.sql("SELECT TOP (1) name FROM dbo.districts ORDER BY id ASC")
                .query(String.class)
                .optional()
                .orElse("Hydrogen District");
    }

    private static SchoolYearInfo currentSchoolYear(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT TOP (1) id, name, YEAR(starts_on) AS start_yr
                        FROM dbo.school_years
                        ORDER BY is_current DESC, ends_on DESC, id DESC
                        """)
                .query((rs, n) -> new SchoolYearInfo(
                        rs.getLong("id"), rs.getString("name"), rs.getInt("start_yr")))
                .optional()
                .orElseThrow(() -> new IllegalStateException("No school year configured."));
    }

    private static long readInsertedId(PreparedStatement ps) throws SQLException {
        boolean hasResult = ps.execute();
        while (true) {
            if (hasResult) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs.next()) {
                        return rs.getLong(1);
                    }
                }
            } else if (ps.getUpdateCount() == -1) {
                throw new SQLException("INSERT did not return SCOPE_IDENTITY()");
            }
            hasResult = ps.getMoreResults();
        }
    }

    private static String pickPhone(String preferredKind, String mobile, String home, String work) {
        String candidate = switch (preferredKind == null ? "mobile" : preferredKind) {
            case "home" -> home;
            case "work" -> work;
            default -> mobile;
        };
        if (candidate != null && !candidate.isBlank()) {
            return candidate.trim();
        }
        for (String p : new String[] {mobile, home, work}) {
            if (p != null && !p.isBlank()) {
                return p.trim();
            }
        }
        return null;
    }

    private static String formatPersonName(String first, String last) {
        String f = first == null ? "" : first.trim();
        String l = last == null ? "" : last.trim();
        String combined = (f + " " + l).trim();
        return combined.isEmpty() ? "Contact" : combined;
    }

    private static String formatSeverity(String sev) {
        return switch (sev == null ? "" : sev.trim().toLowerCase(Locale.ROOT)) {
            case "life_threatening" -> "Life-Threatening";
            case "high" -> "High";
            default -> "Standard";
        };
    }

    private static String formatCategory(String cat) {
        return switch (cat == null ? "" : cat.trim().toLowerCase(Locale.ROOT)) {
            case "severe_allergy" -> "Severe Allergy";
            case "asthma" -> "Asthma";
            case "diabetes" -> "Diabetes";
            case "seizure" -> "Seizure";
            case "cardiac" -> "Cardiac";
            case "bleeding_disorder" -> "Bleeding Disorder";
            case "mobility_safety" -> "Mobility Safety";
            default -> "Other Safety";
        };
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return "";
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }
}
