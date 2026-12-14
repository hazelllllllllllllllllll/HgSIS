package org.hydrogen.domain.fees;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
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
import org.hydrogen.domain.fees.FeePhase2Models.BalanceReminderPreview;
import org.hydrogen.domain.fees.FeePhase2Models.ReminderBatchResult;
import org.hydrogen.domain.fees.FeePhase2Models.ReminderFilter;
import org.hydrogen.domain.fees.FeePhase2Models.ReminderRecipientStatus;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.outreach.OutreachDestinationNormalizer;
import org.hydrogen.domain.outreach.OutreachSettings;
import org.hydrogen.domain.portals.PortalAccessService;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Generates and queues multilingual ({@code en}, {@code es}, {@code ar} RTL, {@code bn}) student fee
 * balance reminders into {@code dbo.outreach_broadcasts} and {@code dbo.outreach_deliveries}.
 *
 * <p>Compliance &amp; anti-stigma boundaries:
 * <ul>
 *   <li>Authorized solely by {@code fees.send_reminders} within the actor's school reach.</li>
 *   <li>Strict FERPA Age-18 gate: guardians of students aged 18+ in district time without an active
 *       {@code dbo.student_ferpa_waivers} row are recorded as {@code status = N'suppressed_ferpa_age_18'}.</li>
 *   <li>Honors {@code no_contact} / custody restrictions, malformed {@code flags_json},
 *       {@code receive_notifications = 0}, {@code educational_rights = 0}, carrier {@code dbo.sms_opt_outs}
 *       ({@code STOP}), {@code guardians.sms_opted_out_at}, and district quiet hours
 *       ({@code 21:00}-{@code 07:00 America/Detroit}).</li>
 *   <li>Anti-stigma message copy states ONLY school name, student first name, total open balance,
 *       and Portal URL ({@code /portal/fees}) — zero item specifics and zero waiver/FRPL wording.</li>
 * </ul>
 */
public class FeeNoticeService {

    public static final String STATUS_SUPPRESSED_FERPA_AGE_18 = "suppressed_ferpa_age_18";
    public static final List<String> SUPPORTED_LANGUAGES = List.of("en", "es", "ar", "bn");

    private static final DateTimeFormatter QUIET_LABEL_FMT = DateTimeFormatter.ofPattern("h:mm a");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final FeeAccessService access;
    private final OutreachSettings outreachSettings;

    public FeeNoticeService(FeeAccessService access, OutreachSettings outreachSettings) {
        this.access = Objects.requireNonNull(access, "access");
        this.outreachSettings = Objects.requireNonNull(outreachSettings, "outreachSettings");
    }

    public FeeNoticeService(FeeAccessService access) {
        this(access, OutreachSettings.defaults());
    }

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

    /**
     * Renders the deterministic anti-stigma balance reminder in {@code en}, {@code es}, {@code ar}, or {@code bn}.
     * Contains ONLY school name, student first name, total balance due, and {@code /portal/fees}.
     */
    public static String renderReminderMessage(
            String languageCode, String schoolName, String studentFirstName, BigDecimal openBalance) {
        String lang = normalizeLanguageCode(languageCode);
        String school = (schoolName == null || schoolName.isBlank()) ? "School" : schoolName.trim();
        String first = (studentFirstName == null || studentFirstName.isBlank()) ? "your student" : studentFirstName.trim();
        String amount = FeeModels.formatUsd(openBalance);

        String body = switch (lang) {
            case "es" -> school + ": Hay un saldo pendiente de cuotas escolares de " + amount + " para " + first
                    + ". Consulte los detalles de la cuenta o pague en linea en el Portal Familiar en /portal/fees.";
            case "ar" -> school
                    + ": \u064a\u0648\u062c\u062f \u0631\u0635\u064a\u062f \u0631\u0633\u0648\u0645 \u0645\u062f\u0631\u0633\u064a\u0629 \u0645\u0633\u062a\u062d\u0642 \u0628\u0642\u064a\u0645\u0629 "
                    + amount + " \u0644\u0644\u0637\u0627\u0644\u0628/\u0627\u0644\u0637\u0627\u0644\u0628\u0629 " + first
                    + ". \u064a\u0631\u062c\u0649 \u0645\u0631\u0627\u062c\u0639\u0629 \u062a\u0641\u0627\u0635\u064a\u0644 \u0627\u0644\u062d\u0633\u0627\u0628 \u0623\u0648 \u0627\u0644\u062f\u0641\u0639 \u0639\u0628\u0631 \u0627\u0644\u0625\u0646\u062a\u0631\u0646\u062a \u0641\u064a \u0628\u0648\u0627\u0628\u0629 \u0627\u0644\u0623\u0633\u0631\u0629 \u0639\u0644\u0649 /portal/fees.";
            case "bn" -> school + ": " + first
                    + "-\u098f\u09b0 \u099c\u09a8\u09cd\u09af " + amount
                    + " \u09b8\u09cd\u0995\u09c1\u09b2 \u09ab\u09bf \u09ac\u0995\u09c7\u09df\u09be \u09b0\u09df\u09c7\u099b\u09c7\u0964 \u0985\u09cd\u09af\u09be\u0995\u09be\u0989\u09a8\u09cd\u099f\u09c7\u09b0 \u09ac\u09bf\u09ac\u09b0\u09a3 \u09a6\u09c7\u0996\u09a4\u09c7 \u09ac\u09be \u0985\u09a8\u09b2\u09be\u0987\u09a8\u09c7 \u09aa\u09b0\u09bf\u09b6\u09cb\u09a7 \u0995\u09b0\u09a4\u09c7 \u09ab\u09cd\u09af\u09be\u09ae\u09bf\u09b2\u09bf \u09aa\u09cb\u09b0\u09cd\u099f\u09be\u09b2 /portal/fees \u09a6\u09c7\u0996\u09c1\u09a8\u0964";
            default -> school + ": A student fee balance of " + amount + " is currently open for " + first
                    + ". View account details or pay online in Family Portal at /portal/fees.";
        };
        FeeLedgerService.rejectFrplLanguage(body);
        return body;
    }

    // ---- 1. Dry-Run Preview ----------------------------------------------------------------------------

    public BalanceReminderPreview previewReminders(
            DataSource ds, long actorUserId, String schoolFallbackName, ReminderFilter filter) {
        Objects.requireNonNull(ds, "ds");
        ReminderFilter f = filter == null ? new ReminderFilter(null, new BigDecimal("0.01"), 0, "both", false) : filter;
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canSendReminders()) {
            throw new SecurityException("Not authorized to preview or send student fee balance reminders.");
        }
        if (f.schoolId() != null && !desk.allowsSchool(f.schoolId())) {
            throw new SecurityException("Not authorized for school " + f.schoolId());
        }

        Instant now = outreachSettings.nowInstant();
        LocalDate today = outreachSettings.today();
        boolean quietHours = outreachSettings.isQuietHours(now);
        String nextAllowedLabel = quietHours
                ? QUIET_LABEL_FMT.format(outreachSettings.nextAllowedInstant(now).atZone(outreachSettings.zone()))
                : "";

        JdbcClient jdbc = JdbcClient.create(ds);
        List<StudentBalanceCandidate> candidates = loadBalanceCandidates(ds, jdbc, actorUserId, f, today);

        boolean allowEmail = "both".equals(f.channelMode()) || "email".equals(f.channelMode());
        boolean allowSms = "both".equals(f.channelMode()) || "sms".equals(f.channelMode());

        List<ReminderRecipientStatus> recipients = new ArrayList<>();
        Set<String> languagesPresent = new LinkedHashSet<>();
        int eligible = 0;
        int suppressedNoContactOrOptOut = 0;
        int suppressedFerpa = 0;

        for (StudentBalanceCandidate stu : candidates) {
            boolean adultStudent = PortalAccessService.isAdultStudent(stu.birthDate(), today);
            List<GuardianRow> guardians = loadActiveGuardians(jdbc, stu.studentId());

            boolean adultEmailAdded = false;
            for (GuardianRow g : guardians) {
                String lang = normalizeLanguageCode(g.preferredLanguage());
                languagesPresent.add(lang);
                String body = renderReminderMessage(lang, stu.schoolName(), stu.firstName(), stu.openBalance());

                Optional<String> phoneOpt = OutreachDestinationNormalizer.normalizePhone(g.preferredPhone());
                Optional<String> emailOpt = OutreachDestinationNormalizer.normalizeEmail(g.email());

                // 1. FERPA Age-18 Gate
                if (adultStudent && !hasActiveFerpaWaiver(jdbc, stu.studentId(), g.guardianId(), today)) {
                    String ch = (allowSms && phoneOpt.isPresent()) ? OutreachChannel.SMS.dbValue() : OutreachChannel.EMAIL.dbValue();
                    String dest = phoneOpt.orElseGet(() -> emailOpt.orElse("ferpa-age-18-redacted"));
                    recipients.add(new ReminderRecipientStatus(
                            stu.studentId(), stu.sisId(), stu.displayName(), stu.firstName(), stu.gradeLevel(),
                            stu.schoolId(), stu.schoolName(), stu.openBalance(), g.guardianId(), "guardian",
                            lang, ch, dest, STATUS_SUPPRESSED_FERPA_AGE_18, "ferpa_age_18_consent_required", body));
                    suppressedFerpa++;
                    continue;
                }

                // 2. Custody / no_contact / notifications-off / educational_rights = 0 gate
                if (OutreachComplianceGuard.hasMalformedFlags(g.flagsJson())
                        || OutreachComplianceGuard.hasCustodyRestriction(g.flagsJson())
                        || !OutreachComplianceGuard.receivesNotifications(g.flagsJson())
                        || Boolean.FALSE.equals(g.educationalRights())) {
                    String ch = (allowSms && phoneOpt.isPresent()) ? OutreachChannel.SMS.dbValue() : OutreachChannel.EMAIL.dbValue();
                    String dest = phoneOpt.orElseGet(() -> emailOpt.orElse("contact-restricted"));
                    recipients.add(new ReminderRecipientStatus(
                            stu.studentId(), stu.sisId(), stu.displayName(), stu.firstName(), stu.gradeLevel(),
                            stu.schoolId(), stu.schoolName(), stu.openBalance(), g.guardianId(), "guardian",
                            lang, ch, dest, "suppressed_no_contact", OutreachComplianceGuard.CODE_CUSTODY_RESTRICTED, body));
                    suppressedNoContactOrOptOut++;
                    continue;
                }

                boolean producedAnyChannel = false;

                // 3. SMS channel evaluation (honoring carrier STOP / sms_opt_outs / sms_opted_out_at / quiet hours)
                if (allowSms && phoneOpt.isPresent()) {
                    producedAnyChannel = true;
                    String phone = phoneOpt.get();
                    boolean smsBlocked = g.smsOptedOutAt() != null
                            || isPhoneInSmsOptOutRegistry(jdbc, phone)
                            || OutreachComplianceGuard.hasLinkChannelOptOut(g.flagsJson(), OutreachChannel.SMS);
                    if (smsBlocked) {
                        recipients.add(new ReminderRecipientStatus(
                                stu.studentId(), stu.sisId(), stu.displayName(), stu.firstName(), stu.gradeLevel(),
                                stu.schoolId(), stu.schoolName(), stu.openBalance(), g.guardianId(), "guardian",
                                lang, OutreachChannel.SMS.dbValue(), phone,
                                OutreachComplianceGuard.STATUS_SUPPRESSED_OPT_OUT,
                                OutreachComplianceGuard.CODE_SUPPRESSED_OPT_OUT, body));
                        suppressedNoContactOrOptOut++;
                    } else if (quietHours) {
                        recipients.add(new ReminderRecipientStatus(
                                stu.studentId(), stu.sisId(), stu.displayName(), stu.firstName(), stu.gradeLevel(),
                                stu.schoolId(), stu.schoolName(), stu.openBalance(), g.guardianId(), "guardian",
                                lang, OutreachChannel.SMS.dbValue(), phone,
                                OutreachComplianceGuard.STATUS_SUPPRESSED_QUIET_HOURS,
                                OutreachComplianceGuard.CODE_QUIET_HOURS, body));
                    } else {
                        recipients.add(new ReminderRecipientStatus(
                                stu.studentId(), stu.sisId(), stu.displayName(), stu.firstName(), stu.gradeLevel(),
                                stu.schoolId(), stu.schoolName(), stu.openBalance(), g.guardianId(), "guardian",
                                lang, OutreachChannel.SMS.dbValue(), phone, "will_send", null, body));
                        eligible++;
                    }
                }

                // 4. Email channel evaluation
                if (allowEmail && emailOpt.isPresent()) {
                    producedAnyChannel = true;
                    String email = emailOpt.get();
                    boolean emailBlocked = OutreachComplianceGuard.hasLinkChannelOptOut(
                            g.flagsJson(), OutreachChannel.EMAIL);
                    if (emailBlocked) {
                        recipients.add(new ReminderRecipientStatus(
                                stu.studentId(), stu.sisId(), stu.displayName(), stu.firstName(), stu.gradeLevel(),
                                stu.schoolId(), stu.schoolName(), stu.openBalance(), g.guardianId(), "guardian",
                                lang, OutreachChannel.EMAIL.dbValue(), email,
                                OutreachComplianceGuard.STATUS_SUPPRESSED_OPT_OUT,
                                OutreachComplianceGuard.CODE_SUPPRESSED_OPT_OUT, body));
                        suppressedNoContactOrOptOut++;
                    } else {
                        recipients.add(new ReminderRecipientStatus(
                                stu.studentId(), stu.sisId(), stu.displayName(), stu.firstName(), stu.gradeLevel(),
                                stu.schoolId(), stu.schoolName(), stu.openBalance(), g.guardianId(), "guardian",
                                lang, OutreachChannel.EMAIL.dbValue(), email, "will_send", null, body));
                        eligible++;
                    }
                }

                if (!producedAnyChannel) {
                    recipients.add(new ReminderRecipientStatus(
                            stu.studentId(), stu.sisId(), stu.displayName(), stu.firstName(), stu.gradeLevel(),
                            stu.schoolId(), stu.schoolName(), stu.openBalance(), g.guardianId(), "guardian",
                            lang, allowEmail ? OutreachChannel.EMAIL.dbValue() : OutreachChannel.SMS.dbValue(),
                            "", "skipped_no_destination", "no_destination", body));
                }
            }

            // 5. Optional direct email to 18+ adult student when enabled
            if (adultStudent && f.includeAdultStudentEmail() && allowEmail && !adultEmailAdded) {
                Optional<String> studentEmail = findAdultStudentEmail(jdbc, stu.studentId())
                        .flatMap(OutreachDestinationNormalizer::normalizeEmail);
                if (studentEmail.isPresent()) {
                    languagesPresent.add("en");
                    String body = renderReminderMessage("en", stu.schoolName(), stu.firstName(), stu.openBalance());
                    recipients.add(new ReminderRecipientStatus(
                            stu.studentId(), stu.sisId(), stu.displayName(), stu.firstName(), stu.gradeLevel(),
                            stu.schoolId(), stu.schoolName(), stu.openBalance(), null, "adult_student",
                            "en", OutreachChannel.EMAIL.dbValue(), studentEmail.get(), "will_send", null, body));
                    eligible++;
                    adultEmailAdded = true;
                }
            }
        }

        String sampleSchool = candidates.isEmpty()
                ? (schoolFallbackName == null || schoolFallbackName.isBlank() ? "Alder Ridge High" : schoolFallbackName)
                : candidates.getFirst().schoolName();
        String sampleFirst = candidates.isEmpty() ? "Maya" : candidates.getFirst().firstName();
        BigDecimal sampleBal = candidates.isEmpty() ? new BigDecimal("125.00") : candidates.getFirst().openBalance();

        Map<String, String> samples = new LinkedHashMap<>();
        for (String lang : SUPPORTED_LANGUAGES) {
            samples.put(lang, renderReminderMessage(lang, sampleSchool, sampleFirst, sampleBal));
        }

        return new BalanceReminderPreview(
                quietHours,
                nextAllowedLabel,
                eligible,
                suppressedNoContactOrOptOut,
                suppressedFerpa,
                Math.max(languagesPresent.size(), 0),
                samples,
                recipients);
    }

    // ---- 2. Queue Multilingual Balance Reminders into Outreach Tables ----------------------------------

    public ReminderBatchResult queueReminders(
            DataSource ds, long actorUserId, String schoolFallbackName, ReminderFilter filter) {
        Objects.requireNonNull(ds, "ds");
        ReminderFilter f = filter == null ? new ReminderFilter(null, new BigDecimal("0.01"), 0, "both", false) : filter;
        BalanceReminderPreview preview = previewReminders(ds, actorUserId, schoolFallbackName, f);

        int queued = 0;
        int ferpaSuppressed = 0;
        int optOutSuppressed = 0;
        int quietSuppressed = 0;
        int skippedNoDest = 0;

        List<ReminderRecipientStatus> toPersist = new ArrayList<>();
        Set<String> usedChannels = new LinkedHashSet<>();

        for (ReminderRecipientStatus r : preview.recipients()) {
            if ("skipped_no_destination".equals(r.status())) {
                skippedNoDest++;
                continue;
            }
            usedChannels.add(r.channel());
            String dbStatus = switch (r.status()) {
                case "will_send" -> {
                    queued++;
                    yield OutreachComplianceGuard.STATUS_QUEUED;
                }
                case STATUS_SUPPRESSED_FERPA_AGE_18 -> {
                    ferpaSuppressed++;
                    yield STATUS_SUPPRESSED_FERPA_AGE_18;
                }
                case "suppressed_no_contact", OutreachComplianceGuard.STATUS_SUPPRESSED_OPT_OUT -> {
                    optOutSuppressed++;
                    yield OutreachComplianceGuard.STATUS_SUPPRESSED_OPT_OUT;
                }
                case OutreachComplianceGuard.STATUS_SUPPRESSED_QUIET_HOURS -> {
                    quietSuppressed++;
                    yield OutreachComplianceGuard.STATUS_SUPPRESSED_QUIET_HOURS;
                }
                default -> {
                    skippedNoDest++;
                    yield null;
                }
            };
            if (dbStatus != null) {
                toPersist.add(new ReminderRecipientStatus(
                        r.studentId(), r.sisId(), r.studentDisplayName(), r.studentFirstName(),
                        r.gradeLevel(), r.schoolId(), r.schoolName(), r.openBalance(),
                        r.guardianId(), r.recipientKind(), r.languageCode(), r.channel(),
                        r.destination(), dbStatus, r.reasonCode(), r.renderedBody()));
            }
        }

        if (usedChannels.isEmpty()) {
            usedChannels.add(OutreachChannel.EMAIL.dbValue());
        }
        String channelsJson = JSON.writeValueAsString(List.copyOf(usedChannels));
        Map<String, Object> audience = new LinkedHashMap<>();
        audience.put("source", "fees_balance_reminder");
        audience.put("minBalance", f.minBalance().toPlainString());
        audience.put("minDaysOverdue", f.minDaysOverdue());
        audience.put("channelMode", f.channelMode());
        if (f.schoolId() != null) {
            audience.put("schoolId", f.schoolId());
        }
        String audienceJson = JSON.writeValueAsString(audience);
        String broadcastTitle = "Student fee balance reminder (" + outreachSettings.today() + ")";
        String defaultBody = preview.samplePreviewsByLanguage().getOrDefault("en", "");
        String broadcastStatus = queued > 0 ? "scheduled" : "completed";
        LocalDateTime scheduledUtc = preview.quietHoursActive()
                ? LocalDateTime.ofInstant(outreachSettings.nextAllowedInstant(outreachSettings.nowInstant()), ZoneOffset.UTC)
                : LocalDateTime.ofInstant(outreachSettings.nowInstant(), ZoneOffset.UTC);

        long broadcastId;
        try {
            broadcastId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    long bId;
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.outreach_broadcasts (
                                school_id, title, body_text, channels_json, priority,
                                audience_filter_json, status, scheduled_for, created_by_user_id
                            )
                            VALUES (?, ?, ?, ?, N'routine', ?, ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)) {
                        if (f.schoolId() == null) ps.setNull(1, Types.BIGINT);
                        else ps.setLong(1, f.schoolId());
                        ps.setString(2, broadcastTitle);
                        ps.setString(3, defaultBody);
                        ps.setString(4, channelsJson);
                        ps.setString(5, audienceJson);
                        ps.setString(6, broadcastStatus);
                        ps.setObject(7, scheduledUtc);
                        ps.setLong(8, actorUserId);
                        bId = readInsertedId(ps);
                    }

                    for (ReminderRecipientStatus item : toPersist) {
                        try (PreparedStatement ps = conn.prepareStatement("""
                                INSERT INTO dbo.outreach_deliveries (
                                    broadcast_id, student_id, guardian_id, channel,
                                    destination_e164_or_email, status, error_code,
                                    language_code, rendered_body_text
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """)) {
                            ps.setLong(1, bId);
                            ps.setLong(2, item.studentId());
                            if (item.guardianId() == null) ps.setNull(3, Types.BIGINT);
                            else ps.setLong(3, item.guardianId());
                            ps.setString(4, item.channel());
                            ps.setString(5, item.destination());
                            ps.setString(6, item.status());
                            if (item.reasonCode() == null) ps.setNull(7, Types.NVARCHAR);
                            else ps.setString(7, item.reasonCode());
                            ps.setString(8, item.languageCode());
                            ps.setString(9, item.renderedBody());
                            ps.executeUpdate();
                        }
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
            throw new IllegalStateException("Failed to queue multilingual fee balance reminders", e);
        }

        return new ReminderBatchResult(
                broadcastId, queued, ferpaSuppressed, optOutSuppressed, quietSuppressed, skippedNoDest, toPersist);
    }

    // ---- Internal Queries ------------------------------------------------------------------------------

    private record StudentBalanceCandidate(
            long studentId,
            String sisId,
            String firstName,
            String lastName,
            String preferredFirstName,
            LocalDate birthDate,
            String gradeLevel,
            long schoolId,
            String schoolName,
            BigDecimal openBalance) {

        String displayName() {
            String f = (preferredFirstName != null && !preferredFirstName.isBlank())
                    ? preferredFirstName.trim() : (firstName == null ? "" : firstName.trim());
            String l = lastName == null ? "" : lastName.trim();
            return (l + ", " + f).trim();
        }
    }

    private record GuardianRow(
            long guardianId,
            String email,
            String phoneMobile,
            String phoneHome,
            String phoneWork,
            String preferredPhoneKind,
            String preferredLanguage,
            Instant smsOptedOutAt,
            Boolean educationalRights,
            String flagsJson) {

        String preferredPhone() {
            String candidate = switch (preferredPhoneKind == null ? "mobile" : preferredPhoneKind) {
                case "home" -> phoneHome;
                case "work" -> phoneWork;
                default -> phoneMobile;
            };
            if (candidate != null && !candidate.isBlank()) return candidate;
            for (String p : new String[] {phoneMobile, phoneHome, phoneWork}) {
                if (p != null && !p.isBlank()) return p;
            }
            return null;
        }
    }

    private List<StudentBalanceCandidate> loadBalanceCandidates(
            DataSource ds, JdbcClient jdbc, long actorUserId, ReminderFilter filter, LocalDate today) {
        var scope = access.studentViewFilter(ds, actorUserId);
        if (scope.isNone()) {
            return List.of();
        }
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT s.id, s.sis_id, s.first_name, s.last_name, s.preferred_first_name,
                       s.birth_date, s.grade_level, s.school_id, sc.name AS school_name,
                       a.current_balance
                FROM dbo.fee_student_accounts AS a
                JOIN dbo.students AS s ON s.id = a.student_id
                JOIN dbo.schools AS sc ON sc.id = s.school_id
                WHERE s.status = N'active'
                  AND a.current_balance >= ?
                """);
        params.add(filter.minBalance());

        if (filter.schoolId() != null) {
            sql.append(" AND s.school_id = ? ");
            params.add(filter.schoolId());
        }
        if (filter.minDaysOverdue() > 0) {
            LocalDate cutoff = today.minusDays(filter.minDaysOverdue());
            sql.append("""
                     AND EXISTS (
                         SELECT 1 FROM dbo.fee_student_obligations AS ob
                         WHERE ob.student_id = s.id
                           AND ob.remaining_balance > 0.00
                           AND ob.status IN (N'open', N'partially_paid')
                           AND ob.due_on IS NOT NULL
                           AND ob.due_on <= ?
                     )
                    """);
            params.add(Date.valueOf(cutoff));
        }
        sql.append(" AND ").append(scope.sql());
        params.addAll(scope.params());
        sql.append(" ORDER BY a.current_balance DESC, s.last_name, s.first_name");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    Date dob = rs.getDate("birth_date");
                    return new StudentBalanceCandidate(
                            rs.getLong("id"), rs.getString("sis_id"), rs.getString("first_name"),
                            rs.getString("last_name"), rs.getString("preferred_first_name"),
                            dob != null ? dob.toLocalDate() : null,
                            rs.getString("grade_level"), rs.getLong("school_id"),
                            rs.getString("school_name"), FeeModels.money(rs.getBigDecimal("current_balance")));
                })
                .list();
    }

    private static List<GuardianRow> loadActiveGuardians(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT sg.guardian_id, g.email, g.phone_mobile, g.phone_home, g.phone_work,
                               g.preferred_phone_kind, g.preferred_language, g.sms_opted_out_at,
                               sg.educational_rights, sg.flags_json
                        FROM dbo.student_guardians AS sg
                        JOIN dbo.guardians AS g ON g.id = sg.guardian_id
                        WHERE sg.student_id = ?
                          AND sg.ended_at IS NULL
                        ORDER BY ISNULL(sg.emergency_priority, 99), sg.id
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    LocalDateTime optOut = rs.getObject("sms_opted_out_at", LocalDateTime.class);
                    boolean edRightsVal = rs.getBoolean("educational_rights");
                    Boolean edRights = rs.wasNull() ? null : edRightsVal;
                    return new GuardianRow(
                            rs.getLong("guardian_id"), rs.getString("email"),
                            rs.getString("phone_mobile"), rs.getString("phone_home"),
                            rs.getString("phone_work"), rs.getString("preferred_phone_kind"),
                            rs.getString("preferred_language"),
                            optOut != null ? optOut.toInstant(ZoneOffset.UTC) : null,
                            edRights, rs.getString("flags_json"));
                })
                .list();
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

    private static Optional<String> findAdultStudentEmail(JdbcClient jdbc, long studentId) {
        record JsonFields(String customJson, String stateJson) {}
        Optional<JsonFields> fieldsOpt = jdbc.sql("""
                        SELECT custom_fields_json, state_fields_json
                        FROM dbo.students WHERE id = ?
                        """)
                .param(studentId)
                .query((rs, n) -> new JsonFields(rs.getString("custom_fields_json"), rs.getString("state_fields_json")))
                .optional();
        if (fieldsOpt.isEmpty()) return Optional.empty();
        Long userId = extractPortalUserId(fieldsOpt.get().customJson());
        if (userId == null) userId = extractPortalUserId(fieldsOpt.get().stateJson());
        if (userId == null) return Optional.empty();
        return jdbc.sql("SELECT email FROM dbo.users WHERE id = ? AND status = N'active'")
                .param(userId)
                .query(String.class)
                .optional();
    }

    private static Long extractPortalUserId(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) return null;
        try {
            JsonNode node = JSON.readTree(rawJson);
            JsonNode idNode = node.get("portalUserId");
            if (idNode != null && idNode.canConvertToLong()) {
                long v = idNode.asLong();
                return v > 0 ? v : null;
            }
        } catch (RuntimeException ignored) {
            // ignore malformed JSON
        }
        return null;
    }

    private static long readInsertedId(PreparedStatement ps) throws SQLException {
        boolean hasResult = ps.execute();
        while (true) {
            if (hasResult) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs.next()) return rs.getLong(1);
                }
            } else if (ps.getUpdateCount() == -1) {
                throw new SQLException("INSERT did not return SCOPE_IDENTITY()");
            }
            hasResult = ps.getMoreResults();
        }
    }
}
