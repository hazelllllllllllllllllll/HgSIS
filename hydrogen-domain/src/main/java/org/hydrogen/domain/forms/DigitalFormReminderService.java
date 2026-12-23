package org.hydrogen.domain.forms;

import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.ferpa.FerpaComplianceModels.StudentEligibility;
import org.hydrogen.domain.ferpa.FerpaComplianceService;
import org.hydrogen.domain.forms.DigitalFormModels.AssignmentTrackerView;
import org.hydrogen.domain.forms.DigitalFormModels.CompletionRosterRow;
import org.hydrogen.domain.forms.DigitalFormModels.FormAssignment;
import org.hydrogen.domain.forms.DigitalFormModels.FormTemplate;
import org.hydrogen.domain.forms.DigitalFormModels.FormsWorkspaceAccess;
import org.hydrogen.domain.forms.DigitalFormModels.LocalizedFormCopy;
import org.hydrogen.domain.forms.DigitalFormModels.ReminderQueueRequest;
import org.hydrogen.domain.forms.DigitalFormModels.ReminderQueueResult;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.outreach.OutreachComplianceGuard.ComplianceDecision;
import org.hydrogen.domain.outreach.OutreachDestinationNormalizer;
import org.hydrogen.domain.outreach.OutreachPriority;
import org.hydrogen.domain.portals.GuardianPortalFlags;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Queues 1-click unsigned-family reminders for Digital Forms via {@link OutreachComplianceGuard} into
 * {@code dbo.outreach_broadcasts} and {@code dbo.outreach_deliveries} ({@code V090}).
 *
 * <p>Strictly enforces:
 * <ul>
 *   <li>{@code forms.remind} RBAC permission scoped to the assignment's school;</li>
 *   <li>FERPA Age-18 / postsecondary suppression (guardians of adult/eligible students without an active
 *       {@code dbo.student_ferpa_waivers} record are excluded);</li>
 *   <li>Custody, {@code no_contact}, and {@code receive_notifications = 0} exclusions;</li>
 *   <li>TCPA / carrier {@code STOP} opt-out and district quiet-hours compliance via
 *       {@link OutreachComplianceGuard};</li>
 *   <li>Multilingual ({@code en}/{@code es}/{@code ar}/{@code bn}) reminder copy derived from each
 *       guardian's {@code preferred_language} and the template's {@code labels_json}.</li>
 * </ul>
 */
public class DigitalFormReminderService {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final DigitalFormAccessService access;
    private final DigitalFormAssignmentService assignmentService;
    private final DigitalFormTemplateService templateService;
    private final OutreachComplianceGuard complianceGuard;
    private final FerpaComplianceService ferpaService;

    public DigitalFormReminderService(
            DigitalFormAccessService access,
            DigitalFormAssignmentService assignmentService,
            DigitalFormTemplateService templateService,
            OutreachComplianceGuard complianceGuard,
            FerpaComplianceService ferpaService) {
        this.access = Objects.requireNonNull(access, "access");
        this.assignmentService = Objects.requireNonNull(assignmentService, "assignmentService");
        this.templateService = Objects.requireNonNull(templateService, "templateService");
        this.complianceGuard = Objects.requireNonNull(complianceGuard, "complianceGuard");
        this.ferpaService = ferpaService != null ? ferpaService : new FerpaComplianceService();
    }

    public ReminderQueueResult queueUnsignedReminders(
            DataSource ds, long actorUserId, ReminderQueueRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");

        FormAssignment assignment = assignmentService.loadAssignmentUnchecked(ds, request.assignmentId())
                .orElseThrow(() -> new IllegalArgumentException(
                        "Form assignment not found: " + request.assignmentId()));
        if (!assignment.isPublished()) {
            throw new IllegalStateException("Reminders can only be queued for published form assignments.");
        }

        FormsWorkspaceAccess workspace = access.requireRemind(ds, actorUserId, assignment.targetSchoolId());

        FormTemplate template = templateService.loadTemplateUnchecked(ds, assignment.templateId())
                .orElseThrow(() -> new IllegalStateException("Form template missing: " + assignment.templateId()));

        List<OutreachChannel> channels = resolveChannels(request.channels());
        AssignmentTrackerView tracker = assignmentService.loadTrackerForReminder(ds, actorUserId, workspace, assignment);

        Set<Long> unsignedStudentIds = new LinkedHashSet<>();
        for (CompletionRosterRow row : tracker.rows()) {
            if (!row.isSigned()) {
                unsignedStudentIds.add(row.studentId());
            }
        }
        if (unsignedStudentIds.isEmpty()) {
            return new ReminderQueueResult(assignment.id(), null, 0, 0, 0, 0, 0, 0, List.of());
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        LocalDate today = complianceGuard.settings().today();
        Instant now = complianceGuard.settings().nowInstant().truncatedTo(ChronoUnit.MILLIS);

        Map<Long, StudentEligibility> eligibilityByStudent =
                ferpaService.loadStudentEligibilityBatch(ds, unsignedStudentIds);
        Set<String> activeWaivers =
                ferpaService.loadActiveWaiverPairs(ds, unsignedStudentIds, today);
        Set<String> activeOptOutKeys = complianceGuard.optOutService().loadActiveOptOutKeys(ds);

        List<GuardianRow> candidates = loadGuardianCandidates(jdbc, unsignedStudentIds);

        Set<Long> adultSuppressedStudents = new LinkedHashSet<>();
        Set<Long> reachableGuardianIds = new LinkedHashSet<>();
        Set<Long> restrictedGuardianIds = new LinkedHashSet<>();
        Set<String> languagesUsed = new LinkedHashSet<>();
        List<PlannedDelivery> planned = new ArrayList<>();
        Set<String> seenChannelDest = new LinkedHashSet<>();

        int queuedCount = 0;
        int suppressedOptOutCount = 0;
        int suppressedQuietCount = 0;

        for (GuardianRow row : candidates) {
            if (row.ended()) {
                continue;
            }
            if (!complianceGuard.isGuardianLinkContactable(
                    false, row.flagsJson(), row.educationalRights(), OutreachPriority.ROUTINE)
                    || GuardianPortalFlags.hasCustodyOrReleaseBlock(row.flagsJson())) {
                restrictedGuardianIds.add(row.guardianId());
                continue;
            }

            StudentEligibility elig = eligibilityByStudent.get(row.studentId());
            if (elig != null
                    && FerpaComplianceService.isEligibleStudent(elig.birthDate(), elig.postsecondaryEligible(), today)
                    && !activeWaivers.contains(FerpaComplianceService.waiverKey(row.studentId(), row.guardianId()))) {
                adultSuppressedStudents.add(row.studentId());
                continue;
            }

            reachableGuardianIds.add(row.guardianId());
            String lang = DigitalFormModels.normalizeLanguage(row.preferredLanguage());
            languagesUsed.add(lang);

            for (OutreachChannel channel : channels) {
                List<String> rawDestinations = destinationsFor(row, channel);
                boolean linkOptOut = OutreachComplianceGuard.hasLinkChannelOptOut(row.flagsJson(), channel);
                for (String rawDest : rawDestinations) {
                    ComplianceDecision decision = complianceGuard.evaluateWithSnapshot(
                            activeOptOutKeys, channel, rawDest, OutreachPriority.ROUTINE, linkOptOut, now);
                    if (decision.normalizedDestination() == null) {
                        continue;
                    }
                    String dedupKey = channel.dbValue() + "|" + decision.normalizedDestination();
                    if (!seenChannelDest.add(dedupKey)) {
                        continue;
                    }
                    planned.add(new PlannedDelivery(
                            row.studentId(),
                            row.guardianId(),
                            channel,
                            decision.normalizedDestination(),
                            decision.dbStatus(),
                            decision.errorCode()));
                    if (OutreachComplianceGuard.STATUS_QUEUED.equals(decision.dbStatus())) {
                        queuedCount++;
                    } else if (OutreachComplianceGuard.STATUS_SUPPRESSED_OPT_OUT.equals(decision.dbStatus())) {
                        suppressedOptOutCount++;
                    } else if (OutreachComplianceGuard.STATUS_SUPPRESSED_QUIET_HOURS.equals(decision.dbStatus())) {
                        suppressedQuietCount++;
                    }
                }
            }
        }

        // Only count guardians who were completely excluded across all matched unsigned students.
        restrictedGuardianIds.removeAll(reachableGuardianIds);

        if (languagesUsed.isEmpty()) {
            languagesUsed.add("en");
        }

        String title = truncate("Form Reminder: " + assignment.title(), 200);
        String bodyText = composeMultilingualBody(assignment, template, languagesUsed, request.customMessage());
        String channelsJson = JSON.writeValueAsString(channels.stream().map(OutreachChannel::dbValue).toList());

        Map<String, Object> filterMeta = new LinkedHashMap<>();
        filterMeta.put("origin", "digital_form_reminder");
        filterMeta.put("assignmentId", assignment.id());
        filterMeta.put("templateKey", template.templateKey());
        filterMeta.put("unsignedStudentCount", unsignedStudentIds.size());
        filterMeta.put("adultSuppressedStudentCount", adultSuppressedStudents.size());
        filterMeta.put("excludedRestrictedGuardians", restrictedGuardianIds.size());
        filterMeta.put("languages", List.copyOf(languagesUsed));
        String audienceFilterJson = JSON.writeValueAsString(filterMeta);

        String initialStatus = queuedCount > 0 ? "sending" : "completed";
        Instant sentAt = queuedCount > 0 ? null : now;

        long broadcastId = runAudited(ds, actorUserId, () -> {
            JdbcClient txJdbc = JdbcClient.create(ds);
            long bId = txJdbc.sql("""
                    SET NOCOUNT ON;
                    INSERT INTO dbo.outreach_broadcasts (
                        school_id, title, body_text, channels_json, priority, audience_filter_json,
                        status, scheduled_for, sent_at, created_by_user_id, updated_at
                    ) VALUES (?, ?, ?, ?, N'routine', ?, ?, NULL, ?, ?, SYSUTCDATETIME());
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)
                    .params(
                            nullableBigInt(assignment.targetSchoolId()),
                            title,
                            bodyText,
                            channelsJson,
                            audienceFilterJson,
                            initialStatus,
                            nullableUtcTimestamp(sentAt),
                            actorUserId)
                    .query(Long.class)
                    .single();

            for (PlannedDelivery d : planned) {
                txJdbc.sql("""
                        INSERT INTO dbo.outreach_deliveries (
                            broadcast_id, student_id, guardian_id, channel, destination_e164_or_email,
                            status, attempt_count, error_code, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?, 0, ?, SYSUTCDATETIME())
                        """)
                        .params(
                                bId,
                                d.studentId(),
                                d.guardianId(),
                                d.channel().dbValue(),
                                d.destination(),
                                d.status(),
                                nullableText(d.errorCode()))
                        .update();
            }
            return bId;
        });

        return new ReminderQueueResult(
                assignment.id(),
                broadcastId,
                unsignedStudentIds.size(),
                adultSuppressedStudents.size(),
                restrictedGuardianIds.size(),
                queuedCount,
                suppressedOptOutCount,
                suppressedQuietCount,
                List.copyOf(languagesUsed));
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private record GuardianRow(
            long studentId,
            long guardianId,
            String email,
            String phoneMobile,
            String phoneHome,
            String phoneWork,
            String preferredPhoneKind,
            String preferredLanguage,
            Boolean educationalRights,
            String flagsJson,
            boolean ended) {}

    private record PlannedDelivery(
            long studentId,
            long guardianId,
            OutreachChannel channel,
            String destination,
            String status,
            String errorCode) {}

    private static List<OutreachChannel> resolveChannels(List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            return List.of(OutreachChannel.EMAIL, OutreachChannel.SMS);
        }
        Set<OutreachChannel> resolved = new LinkedHashSet<>();
        for (String raw : requested) {
            if (raw != null && !raw.isBlank()) {
                resolved.add(OutreachChannel.fromString(raw.trim()));
            }
        }
        return resolved.isEmpty() ? List.of(OutreachChannel.EMAIL, OutreachChannel.SMS) : List.copyOf(resolved);
    }

    private static List<GuardianRow> loadGuardianCandidates(JdbcClient jdbc, Set<Long> studentIds) {
        List<GuardianRow> all = new ArrayList<>();
        List<Long> idList = new ArrayList<>(studentIds);
        for (int start = 0; start < idList.size(); start += 500) {
            List<Long> chunk = idList.subList(start, Math.min(start + 500, idList.size()));
            String placeholders = String.join(", ", java.util.Collections.nCopies(chunk.size(), "?"));
            List<GuardianRow> rows = jdbc.sql("""
                            SELECT sg.student_id, sg.guardian_id,
                                   g.email, g.phone_mobile, g.phone_home, g.phone_work,
                                   g.preferred_phone_kind, g.preferred_language,
                                   sg.educational_rights, sg.flags_json, sg.ended_at
                            FROM dbo.student_guardians AS sg
                            JOIN dbo.guardians AS g ON g.id = sg.guardian_id
                            WHERE sg.student_id IN (""" + placeholders + """
                            )
                            ORDER BY CASE WHEN sg.emergency_priority IS NULL THEN 1 ELSE 0 END,
                                     sg.emergency_priority, sg.id
                            """)
                    .params(chunk)
                    .query((rs, n) -> {
                        boolean rightsKnown = rs.getObject("educational_rights") != null;
                        boolean rightsVal = rs.getBoolean("educational_rights");
                        Timestamp endedAt = rs.getTimestamp("ended_at");
                        return new GuardianRow(
                                rs.getLong("student_id"),
                                rs.getLong("guardian_id"),
                                rs.getString("email"),
                                rs.getString("phone_mobile"),
                                rs.getString("phone_home"),
                                rs.getString("phone_work"),
                                rs.getString("preferred_phone_kind"),
                                rs.getString("preferred_language"),
                                rightsKnown ? rightsVal : null,
                                rs.getString("flags_json"),
                                endedAt != null);
                    })
                    .list();
            all.addAll(rows);
        }
        return all;
    }

    private static List<String> destinationsFor(GuardianRow row, OutreachChannel channel) {
        if (channel == OutreachChannel.EMAIL) {
            return OutreachDestinationNormalizer.normalizeEmail(row.email()).map(List::of).orElse(List.of());
        }
        if (channel == OutreachChannel.SMS) {
            return OutreachDestinationNormalizer.normalizePhone(row.phoneMobile()).map(List::of).orElse(List.of());
        }
        String first = switch (row.preferredPhoneKind() == null ? "mobile" : row.preferredPhoneKind()) {
            case "home" -> row.phoneHome();
            case "work" -> row.phoneWork();
            default -> row.phoneMobile();
        };
        for (String candidate : new String[] {first, row.phoneMobile(), row.phoneHome(), row.phoneWork()}) {
            var norm = OutreachDestinationNormalizer.normalizePhone(candidate);
            if (norm.isPresent()) {
                return List.of(norm.get());
            }
        }
        return List.of();
    }

    private static String composeMultilingualBody(
            FormAssignment assignment,
            FormTemplate template,
            Set<String> languagesUsed,
            String customMessage) {
        String dueSuffix = assignment.dueOn() != null ? (" (" + assignment.dueOn() + ")") : "";
        String custom = customMessage == null ? "" : customMessage.trim();
        StringBuilder sb = new StringBuilder();
        for (String lang : languagesUsed) {
            if (!sb.isEmpty()) {
                sb.append("\n---\n");
            }
            LocalizedFormCopy copy = template.localizedCopy(lang);
            String locTitle = (copy.title() != null && !copy.title().isBlank()) ? copy.title() : assignment.title();
            switch (lang) {
                case "es" -> sb.append("Recordatorio: Por favor firme el formulario \"")
                        .append(locTitle).append("\"").append(dueSuffix)
                        .append(" en el Portal Familiar.");
                case "ar" -> sb.append("تذكير: يرجى توقيع النموذج \"")
                        .append(locTitle).append("\"").append(dueSuffix)
                        .append(" عبر بوابة الأسرة.");
                case "bn" -> sb.append("অনুস্মারক: অনুগ্রহ করে ফ্যামিলি পোর্টালে \"")
                        .append(locTitle).append("\"").append(dueSuffix)
                        .append(" ফর্মটি স্বাক্ষর করুন।");
                default -> sb.append("Reminder: Please sign \"")
                        .append(locTitle).append("\"").append(dueSuffix)
                        .append(" in the Family Portal.");
            }
            if (!custom.isEmpty()) {
                sb.append(" ").append(custom);
            }
        }
        return sb.toString();
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    private static Object nullableBigInt(Long value) {
        return value == null ? new SqlParameterValue(Types.BIGINT, null) : value;
    }

    private static Object nullableText(String value) {
        return value == null ? new SqlParameterValue(Types.NVARCHAR, null) : value;
    }

    private static Object nullableUtcTimestamp(Instant instant) {
        return instant == null
                ? new SqlParameterValue(Types.TIMESTAMP, null)
                : Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }

    private static <T> T runAudited(DataSource ds, long actorUserId, java.util.function.Supplier<T> work) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return new TransactionTemplate(new DataSourceTransactionManager(ds))
                    .execute(status -> runAudited(ds, actorUserId, work));
        }
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.get());
        } catch (SQLException e) {
            throw new IllegalStateException("Audited digital form reminder write failed.", e);
        }
    }
}
