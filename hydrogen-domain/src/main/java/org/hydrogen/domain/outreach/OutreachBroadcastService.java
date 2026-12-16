package org.hydrogen.domain.outreach;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.domain.ferpa.FerpaComplianceModels.StudentEligibility;
import org.hydrogen.domain.ferpa.FerpaComplianceService;
import org.hydrogen.domain.outreach.OutreachAccessService.SchoolScope;
import org.hydrogen.domain.outreach.OutreachComplianceGuard.ComplianceDecision;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Composes, previews, persists, and queries family outreach broadcasts ({@code dbo.outreach_broadcasts} and
 * {@code dbo.outreach_deliveries}).
 *
 * <p>All audience resolution enforces both {@link OutreachAccessService} school permissions and
 * {@link org.hydrogen.domain.roles.StudentScopeService} reach filters so school-scoped staff can never target
 * or read broadcasts belonging to another school. All writes execute under
 * {@link org.hydrogen.db.audit.ActorContextConnection} for {@code dbo.record_changes} auditing.
 */
public class OutreachBroadcastService {

    record ResolvedAudience(
            Long effectiveSchoolId,
            Set<Long> studentIds,
            Set<Long> reachableGuardianIds,
            int excludedRestrictedGuardians,
            List<PlannedDelivery> deliveries) {}

    record PlannedDelivery(
            Long studentId,
            Long guardianId,
            OutreachChannel channel,
            String destination,
            String status,
            String errorCode) {}

    private record GuardianCandidateRow(
            long linkId,
            long studentId,
            long guardianId,
            String email,
            String phoneMobile,
            String phoneHome,
            String phoneWork,
            String preferredPhoneKind,
            Boolean educationalRights,
            String flagsJson,
            boolean ended) {}

    private final OutreachAccessService accessService;
    private final OutreachComplianceGuard complianceGuard;
    private final FerpaComplianceService ferpaService;

    public OutreachBroadcastService(
            OutreachAccessService accessService,
            OutreachComplianceGuard complianceGuard) {
        this(accessService, complianceGuard, new FerpaComplianceService());
    }

    public OutreachBroadcastService(
            OutreachAccessService accessService,
            OutreachComplianceGuard complianceGuard,
            FerpaComplianceService ferpaService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.complianceGuard = Objects.requireNonNull(complianceGuard, "complianceGuard");
        this.ferpaService = Objects.requireNonNull(ferpaService, "ferpaService");
    }

    public OutreachSettings settings() {
        return complianceGuard.settings();
    }

    /** Previews recipient and suppression counts for a proposed broadcast without persisting rows. */
    public BroadcastPreview preview(DataSource ds, long actorUserId, BroadcastComposeRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");

        Long targetSchoolId = resolveTargetSchoolAndVerifyScope(ds, actorUserId, request);
        List<OutreachChannel> channels = effectiveChannels(request);
        ResolvedAudience resolved = resolveAudience(ds, actorUserId, targetSchoolId, request, channels);

        Map<OutreachChannel, Integer> queuedByChannel = new EnumMap<>(OutreachChannel.class);
        Map<OutreachChannel, Integer> suppressedByChannel = new EnumMap<>(OutreachChannel.class);
        for (OutreachChannel ch : OutreachChannel.values()) {
            queuedByChannel.put(ch, 0);
            suppressedByChannel.put(ch, 0);
        }
        int totalQueued = 0;
        int totalOptOut = 0;
        int totalCarrierStop = 0;
        int totalQuiet = 0;

        for (PlannedDelivery d : resolved.deliveries()) {
            if (OutreachComplianceGuard.STATUS_QUEUED.equals(d.status())) {
                totalQueued++;
                queuedByChannel.merge(d.channel(), 1, Integer::sum);
            } else {
                suppressedByChannel.merge(d.channel(), 1, Integer::sum);
                if (OutreachComplianceGuard.STATUS_SUPPRESSED_OPT_OUT.equals(d.status())) {
                    totalOptOut++;
                    if (OutreachComplianceGuard.CODE_SUPPRESSED_CARRIER_STOP.equals(d.errorCode())) {
                        totalCarrierStop++;
                    }
                } else if (OutreachComplianceGuard.STATUS_SUPPRESSED_QUIET_HOURS.equals(d.status())) {
                    totalQuiet++;
                }
            }
        }

        return new BroadcastPreview(
                resolved.effectiveSchoolId(),
                request.gradeLevel(),
                request.sectionId(),
                request.priority(),
                resolved.studentIds().size(),
                resolved.reachableGuardianIds().size(),
                resolved.excludedRestrictedGuardians(),
                totalQueued,
                totalOptOut,
                totalCarrierStop,
                totalQuiet,
                queuedByChannel,
                suppressedByChannel);
    }

    /**
     * Validates, resolves recipients, enforces TCPA/STOP/quiet-hours/custody compliance, and persists
     * {@code dbo.outreach_broadcasts} + {@code dbo.outreach_deliveries} under {@code ActorContextConnection}.
     */
    public ServiceResult<OutreachBroadcast> createAndEnqueue(
            DataSource ds, long actorUserId, BroadcastComposeRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");

        Long targetSchoolId = resolveTargetSchoolAndVerifyScope(ds, actorUserId, request);
        List<Problem> problems = validateComposeRequest(ds, targetSchoolId, request);
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }

        List<OutreachChannel> channels = effectiveChannels(request);
        ResolvedAudience resolved = resolveAudience(ds, actorUserId, targetSchoolId, request, channels);

        Instant now = settings().nowInstant();
        boolean futureScheduled = request.scheduledFor() != null && request.scheduledFor().isAfter(now);
        boolean hasQueued = resolved.deliveries().stream()
                .anyMatch(d -> OutreachComplianceGuard.STATUS_QUEUED.equals(d.status()));
        String initialStatus = futureScheduled
                ? "scheduled"
                : (hasQueued ? "sending" : "completed");
        Instant sentAt = "completed".equals(initialStatus) ? now : null;

        Map<String, Object> audienceJson = new LinkedHashMap<>();
        audienceJson.put("origin", "broadcast");
        audienceJson.put("schoolId", resolved.effectiveSchoolId());
        if (request.gradeLevel() != null) {
            audienceJson.put("gradeLevel", request.gradeLevel());
        }
        if (request.sectionId() != null) {
            audienceJson.put("sectionId", request.sectionId());
        }
        audienceJson.put("matchedStudentCount", resolved.studentIds().size());
        audienceJson.put("excludedRestrictedGuardians", resolved.excludedRestrictedGuardians());

        String channelsJson = OutreachDb.writeJson(channels.stream().map(OutreachChannel::dbValue).toList());
        String filterJson = OutreachDb.writeObject(audienceJson);

        long broadcastId = OutreachDb.audited(ds, actorUserId, () -> {
            JdbcClient jdbc = JdbcClient.create(ds);
            long id = OutreachDb.insertId(jdbc, """
                    INSERT INTO dbo.outreach_broadcasts
                        (school_id, title, body_text, channels_json, priority, audience_filter_json,
                         status, scheduled_for, sent_at, created_by_user_id, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSUTCDATETIME())
                    """,
                    OutreachDb.bigint(resolved.effectiveSchoolId()),
                    request.title(),
                    request.bodyText(),
                    channelsJson,
                    request.priority().dbValue(),
                    filterJson,
                    initialStatus,
                    OutreachDb.timestamp(request.scheduledFor()),
                    OutreachDb.timestamp(sentAt),
                    actorUserId);

            for (PlannedDelivery delivery : resolved.deliveries()) {
                jdbc.sql("""
                        INSERT INTO dbo.outreach_deliveries
                            (broadcast_id, student_id, guardian_id, channel, destination_e164_or_email,
                             status, attempt_count, error_code, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, 0, ?, SYSUTCDATETIME())
                        """)
                        .params(
                                id,
                                OutreachDb.bigint(delivery.studentId()),
                                OutreachDb.bigint(delivery.guardianId()),
                                delivery.channel().dbValue(),
                                delivery.destination(),
                                delivery.status(),
                                OutreachDb.text(delivery.errorCode()))
                        .update();
            }
            return id;
        });

        return ServiceResult.ok(findBroadcast(ds, actorUserId, broadcastId).orElseThrow());
    }

    /** Lists broadcasts visible within the actor's outreach school scope. */
    public List<OutreachBroadcast> listBroadcasts(
            DataSource ds, long actorUserId, Long schoolIdFilter, int limit) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope scope = accessService.requireUseScope(ds, actorUserId);
        if (schoolIdFilter != null && !scope.allowsSchool(schoolIdFilter)) {
            throw new OutreachAccessDeniedException("You are not authorized to view outreach for school " + schoolIdFilter);
        }

        int capped = Math.max(1, Math.min(limit, 200));
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder(broadcastSelectSql(capped));
        sql.append(" WHERE 1 = 1");
        if (schoolIdFilter != null) {
            sql.append(" AND b.school_id = ?");
            params.add(schoolIdFilter);
        } else if (!scope.allowsDistrictWide()) {
            String placeholders = String.join(", ", scope.schoolIds().stream().map(id -> "?").toList());
            sql.append(" AND b.school_id IN (").append(placeholders).append(")");
            params.addAll(scope.schoolIds());
        }
        sql.append(" ORDER BY b.created_at DESC, b.id DESC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query(OutreachBroadcastService::mapBroadcast)
                .list();
    }

    /** Loads one broadcast if it exists and falls within the actor's outreach school scope. */
    public Optional<OutreachBroadcast> findBroadcast(DataSource ds, long actorUserId, long broadcastId) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope scope = accessService.requireUseScope(ds, actorUserId);

        Optional<OutreachBroadcast> found = JdbcClient.create(ds)
                .sql(broadcastSelectSql(1) + " WHERE b.id = ?")
                .param(broadcastId)
                .query(OutreachBroadcastService::mapBroadcast)
                .optional();
        if (found.isEmpty()) {
            return Optional.empty();
        }
        OutreachBroadcast broadcast = found.get();
        if (!scope.allowsTarget(broadcast.schoolId())) {
            throw new OutreachAccessDeniedException(
                    "You are not authorized to view outreach broadcast " + broadcastId + ".");
        }
        return Optional.of(broadcast);
    }

    /** Lists per-recipient delivery and suppression audit rows for a broadcast. */
    public List<OutreachDelivery> listDeliveries(DataSource ds, long actorUserId, long broadcastId) {
        findBroadcast(ds, actorUserId, broadcastId)
                .orElseThrow(() -> new IllegalArgumentException("Broadcast " + broadcastId + " was not found."));
        return JdbcClient.create(ds)
                .sql("""
                        SELECT d.id, d.broadcast_id, d.student_id,
                               s.first_name AS student_first, s.last_name AS student_last,
                               d.guardian_id,
                               g.first_name AS guardian_first, g.last_name AS guardian_last,
                               d.channel, d.destination_e164_or_email, d.status,
                               d.provider_message_id, d.attempt_count, d.error_code,
                               d.sent_at, d.updated_at
                        FROM dbo.outreach_deliveries d
                        LEFT JOIN dbo.students s ON s.id = d.student_id
                        LEFT JOIN dbo.guardians g ON g.id = d.guardian_id
                        WHERE d.broadcast_id = ?
                        ORDER BY d.id ASC
                        """)
                .param(broadcastId)
                .query((rs, n) -> {
                    long studentIdVal = rs.getLong("student_id");
                    Long studentId = rs.wasNull() ? null : studentIdVal;
                    long guardianIdVal = rs.getLong("guardian_id");
                    Long guardianId = rs.wasNull() ? null : guardianIdVal;
                    Timestamp sentTs = rs.getTimestamp("sent_at");
                    Timestamp updatedTs = rs.getTimestamp("updated_at");
                    return new OutreachDelivery(
                            rs.getLong("id"),
                            rs.getLong("broadcast_id"),
                            studentId,
                            studentId == null ? null : formatPersonName(rs.getString("student_first"), rs.getString("student_last")),
                            guardianId,
                            guardianId == null ? null : formatPersonName(rs.getString("guardian_first"), rs.getString("guardian_last")),
                            OutreachChannel.fromString(rs.getString("channel")),
                            rs.getString("destination_e164_or_email"),
                            rs.getString("status"),
                            rs.getString("provider_message_id"),
                            rs.getInt("attempt_count"),
                            rs.getString("error_code"),
                            sentTs == null ? null : sentTs.toInstant(),
                            updatedTs == null ? Instant.EPOCH : updatedTs.toInstant());
                })
                .list();
    }

    /** Distinct active grade levels across enrollments in the actor's accessible school(s). */
    public List<String> listAvailableGradeLevels(DataSource ds, long actorUserId, Long schoolId) {
        SchoolScope scope = accessService.requireUseScope(ds, actorUserId);
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT DISTINCT e.grade_level
                FROM dbo.enrollments e
                WHERE e.end_date IS NULL
                  AND e.grade_level IS NOT NULL
                  AND LTRIM(RTRIM(e.grade_level)) <> N''
                """);
        if (schoolId != null) {
            if (!scope.allowsSchool(schoolId)) {
                throw new OutreachAccessDeniedException("Not authorized for school " + schoolId);
            }
            sql.append(" AND e.school_id = ?");
            params.add(schoolId);
        } else if (!scope.allowsDistrictWide()) {
            String placeholders = String.join(", ", scope.schoolIds().stream().map(id -> "?").toList());
            sql.append(" AND e.school_id IN (").append(placeholders).append(")");
            params.addAll(scope.schoolIds());
        }
        sql.append(" ORDER BY e.grade_level");
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query(String.class).list();
    }

    /** Active sections in the actor's accessible school(s) for audience filtering. */
    public List<OutreachSectionOption> listAvailableSections(DataSource ds, long actorUserId, Long schoolId) {
        SchoolScope scope = accessService.requireUseScope(ds, actorUserId);
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (200) sec.id, sec.school_id, sch.name AS school_name,
                       c.course_code, c.title AS course_title, sec.section_number
                FROM dbo.sections sec
                JOIN dbo.schools sch ON sch.id = sec.school_id
                JOIN dbo.courses c ON c.id = sec.course_id
                WHERE sec.active = 1
                  AND sch.active = 1
                """);
        if (schoolId != null) {
            if (!scope.allowsSchool(schoolId)) {
                throw new OutreachAccessDeniedException("Not authorized for school " + schoolId);
            }
            sql.append(" AND sec.school_id = ?");
            params.add(schoolId);
        } else if (!scope.allowsDistrictWide()) {
            String placeholders = String.join(", ", scope.schoolIds().stream().map(id -> "?").toList());
            sql.append(" AND sec.school_id IN (").append(placeholders).append(")");
            params.addAll(scope.schoolIds());
        }
        sql.append(" ORDER BY sch.name, c.course_code, sec.section_number");
        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> new OutreachSectionOption(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getString("course_code"),
                        rs.getString("course_title"),
                        rs.getString("section_number")))
                .list();
    }

    private Long resolveTargetSchoolAndVerifyScope(DataSource ds, long actorUserId, BroadcastComposeRequest request) {
        Long effectiveSchoolId = request.schoolId();
        if (request.sectionId() != null) {
            Optional<Long> sectionSchool = JdbcClient.create(ds)
                    .sql("SELECT school_id FROM dbo.sections WHERE id = ? AND active = 1")
                    .param(request.sectionId())
                    .query(Long.class)
                    .optional();
            if (sectionSchool.isPresent()) {
                long secSchoolId = sectionSchool.get();
                accessService.requireTargetSchoolAccess(ds, actorUserId, secSchoolId);
                if (effectiveSchoolId == null) {
                    effectiveSchoolId = secSchoolId;
                }
            }
        }
        accessService.requireTargetSchoolAccess(ds, actorUserId, effectiveSchoolId);
        if (request.priority().isEmergency()) {
            // Emergency alerts reach voice and email even past an opt-out, so a bare outreach.use clerk
            // may not send them: they need outreach.manage or outreach.district for this target.
            SchoolScope manage = accessService.requireManageScope(ds, actorUserId);
            if (!manage.allowsTarget(effectiveSchoolId)) {
                throw new OutreachAccessDeniedException(
                        "Emergency broadcasts need the outreach manage or district-wide outreach permission "
                                + "for this audience.");
            }
        }
        return effectiveSchoolId;
    }

    private List<Problem> validateComposeRequest(
            DataSource ds, Long effectiveSchoolId, BroadcastComposeRequest request) {
        List<Problem> problems = new ArrayList<>();
        if (request.title() == null || request.title().isEmpty()) {
            problems.add(Problem.of("title", "Enter a broadcast title."));
        } else if (request.title().length() > 200) {
            problems.add(Problem.of("title", "The title can be at most 200 characters."));
        }
        if (request.bodyText() == null || request.bodyText().isEmpty()) {
            problems.add(Problem.of("bodyText", "Enter the message body."));
        }
        if (effectiveChannels(request).isEmpty()) {
            problems.add(Problem.of("channels", "Select at least one outreach channel."));
        }
        if (effectiveSchoolId != null) {
            Integer schoolExists = JdbcClient.create(ds)
                    .sql("SELECT COUNT(*) FROM dbo.schools WHERE id = ? AND active = 1")
                    .param(effectiveSchoolId)
                    .query(Integer.class)
                    .single();
            if (schoolExists == null || schoolExists == 0) {
                problems.add(Problem.of("schoolId", "Choose an active school."));
            }
        }
        if (request.sectionId() != null) {
            Optional<Long> secSchool = JdbcClient.create(ds)
                    .sql("SELECT school_id FROM dbo.sections WHERE id = ? AND active = 1")
                    .param(request.sectionId())
                    .query(Long.class)
                    .optional();
            if (secSchool.isEmpty()) {
                problems.add(Problem.of("sectionId", "Choose an active section."));
            } else if (request.schoolId() != null && !request.schoolId().equals(secSchool.get())) {
                problems.add(Problem.of("sectionId", "That section belongs to another school."));
            }
        }
        return problems;
    }

    private static List<OutreachChannel> effectiveChannels(BroadcastComposeRequest request) {
        Set<OutreachChannel> distinct = new LinkedHashSet<>(request.channels());
        return List.copyOf(distinct);
    }

    private ResolvedAudience resolveAudience(
            DataSource ds,
            long actorUserId,
            Long effectiveSchoolId,
            BroadcastComposeRequest request,
            List<OutreachChannel> channels) {
        JdbcClient jdbc = JdbcClient.create(ds);
        ScopeFilter scopeFilter = accessService.studentScope().viewFilter(ds, actorUserId);
        if (scopeFilter.isNone()) {
            return new ResolvedAudience(effectiveSchoolId, Set.of(), Set.of(), 0, List.of());
        }

        LocalDate today = settings().today();
        List<Object> params = new ArrayList<>();
        StringBuilder studentSql = new StringBuilder("""
                SELECT DISTINCT s.id
                FROM dbo.students s
                JOIN dbo.enrollments e ON e.student_id = s.id
                JOIN dbo.schools sch ON sch.id = e.school_id
                WHERE s.status = N'active'
                  AND e.end_date IS NULL
                  AND (e.is_primary = 1 OR e.enrollment_role <> N'center_program')
                  AND sch.active = 1
                """);
        if (effectiveSchoolId != null) {
            studentSql.append(" AND e.school_id = ?");
            params.add(effectiveSchoolId);
        }
        if (request.gradeLevel() != null) {
            studentSql.append(" AND COALESCE(e.grade_level, s.grade_level) = ?");
            params.add(request.gradeLevel());
        }
        if (request.sectionId() != null) {
            studentSql.append("""
                     AND EXISTS (
                         SELECT 1
                         FROM dbo.student_schedules ss
                         WHERE ss.student_id = s.id
                           AND ss.section_id = ?
                           AND ss.status = N'active'
                           AND ss.start_date <= ?
                           AND (ss.end_date IS NULL OR ss.end_date >= ?)
                     )
                    """);
            params.add(request.sectionId());
            params.add(OutreachDb.date(today));
            params.add(OutreachDb.date(today));
        }
        if (!scopeFilter.isUnrestricted()) {
            studentSql.append(" AND ").append(scopeFilter.sql());
            params.addAll(scopeFilter.params());
        }
        studentSql.append(" ORDER BY s.id");

        List<Long> matchedStudentList = jdbc.sql(studentSql.toString()).params(params).query(Long.class).list();
        Set<Long> matchedStudents = new LinkedHashSet<>(matchedStudentList);
        if (matchedStudents.isEmpty()) {
            return new ResolvedAudience(effectiveSchoolId, Set.of(), Set.of(), 0, List.of());
        }

        List<GuardianCandidateRow> candidateRows = loadGuardianCandidates(jdbc, matchedStudents);
        // FERPA Age-18 / postsecondary gate (34 CFR 99.3, 99.5(a)(1)): non-emergency broadcasts must not
        // send educational records to guardians of eligible students without an active FERPA waiver.
        // Emergency broadcasts remain permitted under 34 CFR 99.36.
        Map<Long, StudentEligibility> eligibilityByStudent = request.priority().isEmergency()
                ? Map.of()
                : ferpaService.loadStudentEligibilityBatch(ds, matchedStudents);
        Set<String> activeWaivers = request.priority().isEmergency()
                ? Set.of()
                : ferpaService.loadActiveWaiverPairs(ds, matchedStudents, today);

        Set<String> activeOptOutKeys = complianceGuard.optOutService().loadActiveOptOutKeys(ds);
        Instant evaluationTime = request.scheduledFor() != null ? request.scheduledFor() : settings().nowInstant();

        Set<Long> reachableGuardianIds = new LinkedHashSet<>();
        Set<Long> restrictedGuardianIds = new LinkedHashSet<>();
        List<GuardianCandidateRow> eligibleRows = new ArrayList<>();

        for (GuardianCandidateRow row : candidateRows) {
            if (row.ended()) {
                continue;
            }
            if (!complianceGuard.isGuardianLinkContactable(
                    false, row.flagsJson(), row.educationalRights(), request.priority())) {
                restrictedGuardianIds.add(row.guardianId());
                continue;
            }
            if (!request.priority().isEmergency()) {
                StudentEligibility elig = eligibilityByStudent.get(row.studentId());
                if (elig != null
                        && FerpaComplianceService.isEligibleStudent(elig.birthDate(), elig.postsecondaryEligible(), today)
                        && !activeWaivers.contains(FerpaComplianceService.waiverKey(row.studentId(), row.guardianId()))) {
                    restrictedGuardianIds.add(row.guardianId());
                    continue;
                }
            }
            eligibleRows.add(row);
            reachableGuardianIds.add(row.guardianId());
        }
        // Only count guardians who were completely excluded across all matched students in the audience.
        restrictedGuardianIds.removeAll(reachableGuardianIds);

        Set<String> seenChannelDest = new LinkedHashSet<>();
        List<PlannedDelivery> deliveries = new ArrayList<>();

        for (GuardianCandidateRow row : eligibleRows) {
            for (OutreachChannel channel : channels) {
                List<String> candidateDestinations = destinationsFor(row, channel, request.priority());
                boolean linkOptOut = OutreachComplianceGuard.hasLinkChannelOptOut(row.flagsJson(), channel);
                for (String rawDest : candidateDestinations) {
                    ComplianceDecision decision = complianceGuard.evaluateWithSnapshot(
                            activeOptOutKeys, channel, rawDest, request.priority(), linkOptOut, evaluationTime);
                    if (decision.normalizedDestination() == null) {
                        continue;
                    }
                    String dedupKey = channel.dbValue() + "|" + decision.normalizedDestination();
                    if (!seenChannelDest.add(dedupKey)) {
                        continue;
                    }
                    deliveries.add(new PlannedDelivery(
                            row.studentId(),
                            row.guardianId(),
                            channel,
                            decision.normalizedDestination(),
                            decision.dbStatus(),
                            decision.errorCode()));
                }
            }
        }

        return new ResolvedAudience(
                effectiveSchoolId,
                matchedStudents,
                reachableGuardianIds,
                restrictedGuardianIds.size(),
                deliveries);
    }

    static List<String> destinationsFor(
            GuardianCandidateRow row, OutreachChannel channel, OutreachPriority priority) {
        if (channel == OutreachChannel.EMAIL) {
            return OutreachDestinationNormalizer.normalizeEmail(row.email()).map(List::of).orElse(List.of());
        }
        if (channel == OutreachChannel.SMS) {
            // Texts go to the mobile number only: a home or work landline cannot receive them.
            return OutreachDestinationNormalizer.normalizePhone(row.phoneMobile()).map(List::of).orElse(List.of());
        }
        // Voice channel: emergency dials all distinct normalized numbers on file; routine/attendance dials preferred.
        List<String> ordered = preferredPhonesOrdered(row);
        if (priority.isEmergency()) {
            return ordered;
        }
        return ordered.isEmpty() ? List.of() : List.of(ordered.get(0));
    }

    private static List<String> preferredPhonesOrdered(GuardianCandidateRow row) {
        String first = switch (row.preferredPhoneKind() == null ? "mobile" : row.preferredPhoneKind()) {
            case "home" -> row.phoneHome();
            case "work" -> row.phoneWork();
            default -> row.phoneMobile();
        };
        Set<String> normalized = new LinkedHashSet<>();
        for (String candidate : new String[] {first, row.phoneMobile(), row.phoneHome(), row.phoneWork()}) {
            OutreachDestinationNormalizer.normalizePhone(candidate).ifPresent(normalized::add);
        }
        return List.copyOf(normalized);
    }

    private static List<GuardianCandidateRow> loadGuardianCandidates(JdbcClient jdbc, Set<Long> studentIds) {
        List<GuardianCandidateRow> all = new ArrayList<>();
        List<Long> idList = new ArrayList<>(studentIds);
        // Chunk IN (...) well below SQL Server's 2100-parameter limit.
        for (int start = 0; start < idList.size(); start += 500) {
            List<Long> chunk = idList.subList(start, Math.min(start + 500, idList.size()));
            String placeholders = String.join(", ", chunk.stream().map(id -> "?").toList());
            List<GuardianCandidateRow> rows = jdbc.sql("""
                    SELECT sg.id AS link_id, sg.student_id, sg.guardian_id,
                           g.email, g.phone_mobile, g.phone_home, g.phone_work, g.preferred_phone_kind,
                           sg.educational_rights, sg.flags_json, sg.ended_at
                    FROM dbo.student_guardians sg
                    JOIN dbo.guardians g ON g.id = sg.guardian_id
                    WHERE sg.student_id IN (""" + placeholders + """
                    )
                    ORDER BY CASE WHEN sg.emergency_priority IS NULL THEN 1 ELSE 0 END,
                             sg.emergency_priority, sg.id
                    """)
                    .params(chunk)
                    .query((rs, n) -> {
                        boolean rightsKnown = rs.getObject("educational_rights") != null;
                        boolean rights = rs.getBoolean("educational_rights");
                        return new GuardianCandidateRow(
                                rs.getLong("link_id"),
                                rs.getLong("student_id"),
                                rs.getLong("guardian_id"),
                                rs.getString("email"),
                                rs.getString("phone_mobile"),
                                rs.getString("phone_home"),
                                rs.getString("phone_work"),
                                rs.getString("preferred_phone_kind"),
                                rightsKnown ? rights : null,
                                rs.getString("flags_json"),
                                rs.getTimestamp("ended_at") != null);
                    })
                    .list();
            all.addAll(rows);
        }
        return all;
    }

    static String broadcastSelectSql(int topLimit) {
        return "SELECT TOP (" + topLimit + ") " + """
                b.id, b.school_id, sch.name AS school_name, b.title, b.body_text,
                b.channels_json, b.priority, b.audience_filter_json, b.status,
                b.scheduled_for, b.sent_at, b.created_by_user_id, u.display_name AS created_by_name,
                b.created_at,
                ISNULL(stats.total_count, 0) AS total_count,
                ISNULL(stats.queued_count, 0) AS queued_count,
                ISNULL(stats.sent_count, 0) AS sent_count,
                ISNULL(stats.opt_out_count, 0) AS opt_out_count,
                ISNULL(stats.carrier_stop_count, 0) AS carrier_stop_count,
                ISNULL(stats.quiet_hours_count, 0) AS quiet_hours_count,
                ISNULL(stats.failed_count, 0) AS failed_count
                FROM dbo.outreach_broadcasts b
                LEFT JOIN dbo.schools sch ON sch.id = b.school_id
                LEFT JOIN dbo.users u ON u.id = b.created_by_user_id
                OUTER APPLY (
                    SELECT COUNT(*) AS total_count,
                           SUM(CASE WHEN d.status = N'queued' THEN 1 ELSE 0 END) AS queued_count,
                           SUM(CASE WHEN d.status IN (N'sent', N'delivered', N'answered', N'voicemail') THEN 1 ELSE 0 END) AS sent_count,
                           SUM(CASE WHEN d.status = N'suppressed_opt_out' THEN 1 ELSE 0 END) AS opt_out_count,
                           SUM(CASE WHEN d.status = N'suppressed_opt_out' AND d.error_code = N'suppressed_carrier_stop' THEN 1 ELSE 0 END) AS carrier_stop_count,
                           SUM(CASE WHEN d.status = N'suppressed_quiet_hours' THEN 1 ELSE 0 END) AS quiet_hours_count,
                           SUM(CASE WHEN d.status = N'failed' THEN 1 ELSE 0 END) AS failed_count
                    FROM dbo.outreach_deliveries d
                    WHERE d.broadcast_id = b.id
                ) stats
                """;
    }

    static OutreachBroadcast mapBroadcast(ResultSet rs, int rowNum) throws SQLException {
        long schoolVal = rs.getLong("school_id");
        Long schoolId = rs.wasNull() ? null : schoolVal;
        long createdByVal = rs.getLong("created_by_user_id");
        Long createdBy = rs.wasNull() ? null : createdByVal;
        Timestamp schedTs = rs.getTimestamp("scheduled_for");
        Timestamp sentTs = rs.getTimestamp("sent_at");
        Timestamp createdTs = rs.getTimestamp("created_at");
        String channelsJson = rs.getString("channels_json");
        List<OutreachChannel> channels = OutreachDb.parseStringList(channelsJson).stream()
                .map(OutreachChannel::fromString)
                .toList();
        String filterJson = rs.getString("audience_filter_json");
        String schoolName = rs.getString("school_name");
        return new OutreachBroadcast(
                rs.getLong("id"),
                schoolId,
                schoolName == null ? "District-wide" : schoolName,
                rs.getString("title"),
                rs.getString("body_text"),
                channels,
                OutreachPriority.fromString(rs.getString("priority")),
                summarizeAudience(schoolName, filterJson),
                filterJson,
                rs.getString("status"),
                schedTs == null ? null : schedTs.toInstant(),
                sentTs == null ? null : sentTs.toInstant(),
                createdBy,
                rs.getString("created_by_name"),
                createdTs == null ? Instant.EPOCH : createdTs.toInstant(),
                rs.getInt("total_count"),
                rs.getInt("queued_count"),
                rs.getInt("sent_count"),
                rs.getInt("opt_out_count"),
                rs.getInt("carrier_stop_count"),
                rs.getInt("quiet_hours_count"),
                rs.getInt("failed_count"));
    }

    private static String summarizeAudience(String schoolName, String filterJson) {
        String base = schoolName == null ? "All district schools" : schoolName;
        Map<String, Object> filter = OutreachDb.parseObject(filterJson);
        if ("attendance_callout".equals(filter.get("origin"))) {
            Object date = filter.get("attendanceDate");
            return base + " · Unexcused absence callout" + (date == null ? "" : " (" + date + ")");
        }
        List<String> parts = new ArrayList<>();
        parts.add(base);
        if (filter.get("gradeLevel") != null) {
            parts.add("Grade " + filter.get("gradeLevel"));
        }
        if (filter.get("sectionId") != null) {
            parts.add("Section #" + filter.get("sectionId"));
        }
        return String.join(" · ", parts);
    }

    static String formatPersonName(String first, String last) {
        boolean noFirst = first == null || first.isBlank();
        boolean noLast = last == null || last.isBlank();
        if (noLast) {
            return noFirst ? "Unnamed" : first.trim();
        }
        return noFirst ? last.trim() : last.trim() + ", " + first.trim();
    }
}
