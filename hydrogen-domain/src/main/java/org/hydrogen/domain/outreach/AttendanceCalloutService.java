package org.hydrogen.domain.outreach;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.domain.ferpa.FerpaComplianceModels.StudentEligibility;
import org.hydrogen.domain.ferpa.FerpaComplianceService;
import org.hydrogen.domain.outreach.OutreachAccessService.SchoolScope;
import org.hydrogen.domain.outreach.OutreachBroadcastService.PlannedDelivery;
import org.hydrogen.domain.outreach.OutreachComplianceGuard.ComplianceDecision;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Generates unexcused daily attendance callouts from {@code dbo.daily_attendances}:
 * <ul>
 *   <li>Finds active students with {@code daily_status = 'absent_unexcused'} at {@code home_school_id} on the
 *       requested date (excluding students covered by an approved {@code dbo.absence_excuses} record and
 *       skipping non-instructional calendar days).</li>
 *   <li>Enforces {@link OutreachAccessService} school permissions and {@link org.hydrogen.domain.roles.StudentScopeService}.</li>
 *   <li>Excludes custody-restricted and notification-disabled guardians completely.</li>
 *   <li>Deduplicates per household / guardian contact destination so absent siblings never trigger duplicate
 *       calls or texts to the same phone or email.</li>
 *   <li>Records the callout run and recipient deliveries under {@link org.hydrogen.db.audit.ActorContextConnection}.</li>
 * </ul>
 */
public class AttendanceCalloutService {

    private record AbsentGuardianRow(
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

    /** How long a second request waits for the first to finish writing its run before it gives up. */
    private static final int RUN_LOCK_TIMEOUT_SECONDS = 10;

    private final AppLockService locks = new AppLockService();
    private final OutreachAccessService accessService;
    private final OutreachComplianceGuard complianceGuard;
    private final FerpaComplianceService ferpaService;

    public AttendanceCalloutService(
            OutreachAccessService accessService,
            OutreachComplianceGuard complianceGuard) {
        this(accessService, complianceGuard, new FerpaComplianceService());
    }

    public AttendanceCalloutService(
            OutreachAccessService accessService,
            OutreachComplianceGuard complianceGuard,
            FerpaComplianceService ferpaService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.complianceGuard = Objects.requireNonNull(complianceGuard, "complianceGuard");
        this.ferpaService = Objects.requireNonNull(ferpaService, "ferpaService");
    }

    /** Triggers an unexcused attendance callout run for {@code (schoolId, attendanceDate)}. */
    public ServiceResult<AttendanceCalloutRun> triggerCallout(
            DataSource ds, long actorUserId, AttendanceCalloutRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");

        accessService.requireTargetSchoolAccess(ds, actorUserId, request.schoolId());

        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<String> schoolNameOpt = jdbc.sql("SELECT name FROM dbo.schools WHERE id = ? AND active = 1")
                .param(request.schoolId())
                .query(String.class)
                .optional();
        if (schoolNameOpt.isEmpty()) {
            return ServiceResult.failed(List.of(Problem.of("schoolId", "Choose an active school.")));
        }
        String schoolName = schoolNameOpt.get();

        List<OutreachChannel> channels = List.copyOf(new LinkedHashSet<>(request.channels()));
        if (channels.isEmpty()) {
            return ServiceResult.failed(List.of(Problem.of("channels", "Select at least one channel.")));
        }

        Set<Long> absentStudents = findUnexcusedAbsentStudents(ds, actorUserId, request.schoolId(), request.attendanceDate());
        Set<Long> householdKeys = resolveDistinctHouseholds(jdbc, absentStudents);

        List<AbsentGuardianRow> rawLinks = absentStudents.isEmpty()
                ? List.of()
                : loadGuardianLinks(jdbc, absentStudents);

        LocalDate today = complianceGuard.settings().today();
        Map<Long, StudentEligibility> eligibilityByStudent = absentStudents.isEmpty()
                ? Map.of()
                : ferpaService.loadStudentEligibilityBatch(ds, absentStudents);
        Set<String> activeWaivers = absentStudents.isEmpty()
                ? Set.of()
                : ferpaService.loadActiveWaiverPairs(ds, absentStudents, today);

        Set<Long> reachableGuardians = new LinkedHashSet<>();
        Set<Long> restrictedGuardians = new LinkedHashSet<>();
        List<AbsentGuardianRow> eligibleLinks = new ArrayList<>();

        for (AbsentGuardianRow link : rawLinks) {
            if (link.ended()) {
                continue;
            }
            if (!complianceGuard.isGuardianLinkContactable(
                    false, link.flagsJson(), link.educationalRights(), OutreachPriority.ATTENDANCE)) {
                restrictedGuardians.add(link.guardianId());
                continue;
            }
            StudentEligibility elig = eligibilityByStudent.get(link.studentId());
            if (elig != null
                    && FerpaComplianceService.isEligibleStudent(elig.birthDate(), elig.postsecondaryEligible(), today)
                    && !activeWaivers.contains(FerpaComplianceService.waiverKey(link.studentId(), link.guardianId()))) {
                restrictedGuardians.add(link.guardianId());
                continue;
            }
            eligibleLinks.add(link);
            reachableGuardians.add(link.guardianId());
        }
        restrictedGuardians.removeAll(reachableGuardians);
        int excludedRestrictedCount = restrictedGuardians.size();

        Set<String> activeOptOuts = complianceGuard.optOutService().loadActiveOptOutKeys(ds);
        Instant now = complianceGuard.settings().nowInstant();
        Set<String> seenChannelDestination = new LinkedHashSet<>();
        List<PlannedDelivery> deliveries = new ArrayList<>();

        for (AbsentGuardianRow link : eligibleLinks) {
            for (OutreachChannel channel : channels) {
                Optional<String> candidate = primaryDestination(link, channel);
                if (candidate.isEmpty()) {
                    continue;
                }
                boolean linkOptOut = OutreachComplianceGuard.hasLinkChannelOptOut(link.flagsJson(), channel);
                ComplianceDecision decision = complianceGuard.evaluateWithSnapshot(
                        activeOptOuts, channel, candidate.get(), OutreachPriority.ATTENDANCE, linkOptOut, now);
                if (decision.normalizedDestination() == null) {
                    continue;
                }
                // Deduplicate per household/guardian phone or email across all absent siblings.
                String dedupKey = channel.dbValue() + "|" + decision.normalizedDestination();
                if (!seenChannelDestination.add(dedupKey)) {
                    continue;
                }
                deliveries.add(new PlannedDelivery(
                        link.studentId(),
                        link.guardianId(),
                        channel,
                        decision.normalizedDestination(),
                        decision.dbStatus(),
                        decision.errorCode()));
            }
        }

        int effectiveHouseholdCount = householdKeys.isEmpty() ? reachableGuardians.size() : householdKeys.size();
        boolean hasQueued = deliveries.stream()
                .anyMatch(d -> OutreachComplianceGuard.STATUS_QUEUED.equals(d.status()));
        String initialStatus = hasQueued ? "sending" : "completed";
        Instant sentAt = "completed".equals(initialStatus) ? now : null;

        String title = "Attendance Callout · " + schoolName + " · " + request.attendanceDate();
        String bodyText = request.customBodyText() != null
                ? request.customBodyText()
                : "Attendance alert from " + schoolName + ": one or more students in your household were marked "
                        + "with an unverified absence on " + request.attendanceDate()
                        + ". Please contact the attendance desk to verify.";

        Map<String, Object> runMetadata = new LinkedHashMap<>();
        runMetadata.put("origin", "attendance_callout");
        runMetadata.put("schoolId", request.schoolId());
        runMetadata.put("attendanceDate", request.attendanceDate().toString());
        if (request.ruleId() != null) {
            runMetadata.put("ruleId", request.ruleId());
        }
        runMetadata.put("unexcusedStudentCount", absentStudents.size());
        runMetadata.put("householdCount", effectiveHouseholdCount);
        runMetadata.put("excludedRestrictedCount", excludedRestrictedCount);

        String channelsJson = OutreachDb.writeJson(channels.stream().map(OutreachChannel::dbValue).toList());
        String metadataJson = OutreachDb.writeObject(runMetadata);

        // One run per school and date: the check and the insert happen under one application lock, so two
        // clicks, or a click and a scheduled rule, cannot both call the same households.
        String lockKey = "outreach:callout:" + request.schoolId() + ":" + request.attendanceDate();
        try {
            return locks.withTransactionLock(ds, lockKey, RUN_LOCK_TIMEOUT_SECONDS, lockJdbc -> {
                Optional<Long> existing = findBlockingRun(lockJdbc, request.schoolId(), request.attendanceDate());
                if (existing.isPresent()) {
                    return ServiceResult.<AttendanceCalloutRun>failed("attendanceDate",
                            "An attendance callout for " + schoolName + " on " + request.attendanceDate()
                                    + " is already queued or has already run (run #" + existing.get() + ").");
                }
                long broadcastId = OutreachDb.audited(ds, actorUserId, () -> {
                    JdbcClient txJdbc = JdbcClient.create(ds);
                    long id = OutreachDb.insertId(txJdbc, """
                            INSERT INTO dbo.outreach_broadcasts
                                (school_id, title, body_text, channels_json, priority, audience_filter_json,
                                 status, sent_at, created_by_user_id, updated_at)
                            VALUES (?, ?, ?, ?, N'attendance', ?, ?, ?, ?, SYSUTCDATETIME())
                            """,
                            request.schoolId(),
                            title,
                            bodyText,
                            channelsJson,
                            metadataJson,
                            initialStatus,
                            OutreachDb.timestamp(sentAt),
                            actorUserId > 0 ? actorUserId : OutreachDb.bigint(null));

                    for (PlannedDelivery delivery : deliveries) {
                        txJdbc.sql("""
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
                return ServiceResult.ok(findRunByBroadcastId(ds, actorUserId, broadcastId).orElseThrow());
            });
        } catch (AppLockService.LockNotAcquiredException busy) {
            return ServiceResult.failed("attendanceDate",
                    "Another attendance callout for this school and date is being created. Try again in a moment.");
        }
    }

    /**
     * The run that already covers {@code (schoolId, attendanceDate)}, if any: one still scheduled or sending, or
     * a completed one with at least one delivery that was, or is waiting to be, made to a family
     * ({@code queued}, {@code sent}, {@code delivered}, {@code answered}, {@code voicemail}). A run that only
     * ever failed, was suppressed (a quiet-hours or opt-out run calls nobody), or had nobody to call, does not
     * block a later one.
     */
    private static Optional<Long> findBlockingRun(JdbcClient jdbc, long schoolId, LocalDate attendanceDate) {
        return jdbc.sql("""
                SELECT TOP (1) b.id
                FROM dbo.outreach_broadcasts b
                WHERE b.priority = N'attendance'
                  AND b.school_id = ?
                  AND JSON_VALUE(b.audience_filter_json, '$.attendanceDate') = ?
                  AND (b.status IN (N'scheduled', N'sending')
                       OR (b.status = N'completed'
                           AND EXISTS (SELECT 1 FROM dbo.outreach_deliveries d
                                       WHERE d.broadcast_id = b.id
                                         AND d.status IN (N'queued', N'sent', N'delivered', N'answered', N'voicemail'))))
                ORDER BY b.id
                """)
                .params(schoolId, attendanceDate.toString())
                .query(Long.class)
                .optional();
    }

    /** Lists recent attendance callout runs within the actor's outreach school scope. */
    public List<AttendanceCalloutRun> listCalloutRuns(
            DataSource ds, long actorUserId, Long schoolIdFilter, int limit) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope scope = accessService.requireUseScope(ds, actorUserId);
        if (schoolIdFilter != null && !scope.allowsSchool(schoolIdFilter)) {
            throw new OutreachAccessDeniedException("Not authorized to view callouts for school " + schoolIdFilter);
        }
        int capped = Math.max(1, Math.min(limit, 100));
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder(OutreachBroadcastService.broadcastSelectSql(capped));
        sql.append(" WHERE b.priority = N'attendance'");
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
                .list()
                .stream()
                .map(AttendanceCalloutService::toCalloutRun)
                .toList();
    }

    /** Creates or updates a school's automated {@code dbo.attendance_callout_rules} row. */
    public ServiceResult<AttendanceCalloutRule> saveRule(
            DataSource ds,
            long actorUserId,
            Long schoolId,
            String name,
            LocalTime triggerTimeLocal,
            List<String> targetCodes,
            List<OutreachChannel> channels,
            boolean active) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope manage = accessService.manageScope(ds, actorUserId);
        if (!manage.allowsTarget(schoolId)) {
            throw new OutreachAccessDeniedException("You do not have permission to manage callout rules for this school.");
        }
        String cleanName = OutreachDb.clean(name);
        if (cleanName == null || cleanName.length() > 120) {
            return ServiceResult.failed("name", "Enter a rule name up to 120 characters.");
        }
        if (triggerTimeLocal == null) {
            return ServiceResult.failed("triggerTimeLocal", "Enter a local trigger time.");
        }
        List<OutreachChannel> cleanChannels = channels == null ? List.of() : List.copyOf(new LinkedHashSet<>(channels));
        if (cleanChannels.isEmpty()) {
            return ServiceResult.failed("channels", "Select at least one channel.");
        }
        List<String> codes = targetCodes == null || targetCodes.isEmpty() ? List.of("A") : List.copyOf(targetCodes);

        long ruleId = OutreachDb.audited(ds, actorUserId, () -> {
            JdbcClient jdbc = JdbcClient.create(ds);
            return OutreachDb.insertId(jdbc, """
                    INSERT INTO dbo.attendance_callout_rules
                        (school_id, name, trigger_time_local, target_codes_json, channels_json,
                         active, updated_by_user_id, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, SYSUTCDATETIME())
                    """,
                    OutreachDb.bigint(schoolId),
                    cleanName,
                    OutreachDb.time(triggerTimeLocal),
                    OutreachDb.writeJson(codes),
                    OutreachDb.writeJson(cleanChannels.stream().map(OutreachChannel::dbValue).toList()),
                    active,
                    actorUserId);
        });

        AttendanceCalloutRule saved = JdbcClient.create(ds)
                .sql("""
                        SELECT id, school_id, name, trigger_time_local, target_codes_json, channels_json, active, updated_at
                        FROM dbo.attendance_callout_rules
                        WHERE id = ?
                        """)
                .param(ruleId)
                .query(AttendanceCalloutService::mapRule)
                .single();
        return ServiceResult.ok(saved);
    }

    /** Lists attendance callout rules visible within the actor's outreach scope. */
    public List<AttendanceCalloutRule> listRules(DataSource ds, long actorUserId, Long schoolIdFilter) {
        SchoolScope scope = accessService.requireUseScope(ds, actorUserId);
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT id, school_id, name, trigger_time_local, target_codes_json, channels_json, active, updated_at
                FROM dbo.attendance_callout_rules
                WHERE 1 = 1
                """);
        if (schoolIdFilter != null) {
            if (!scope.allowsSchool(schoolIdFilter)) {
                throw new OutreachAccessDeniedException("Not authorized for school " + schoolIdFilter);
            }
            sql.append(" AND (school_id = ? OR school_id IS NULL)");
            params.add(schoolIdFilter);
        } else if (!scope.allowsDistrictWide()) {
            String placeholders = String.join(", ", scope.schoolIds().stream().map(id -> "?").toList());
            sql.append(" AND school_id IN (").append(placeholders).append(")");
            params.addAll(scope.schoolIds());
        }
        sql.append(" ORDER BY active DESC, trigger_time_local ASC, id ASC");
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query(AttendanceCalloutService::mapRule).list();
    }

    private Optional<AttendanceCalloutRun> findRunByBroadcastId(DataSource ds, long actorUserId, long broadcastId) {
        SchoolScope scope = accessService.requireUseScope(ds, actorUserId);
        Optional<OutreachBroadcast> found = JdbcClient.create(ds)
                .sql(OutreachBroadcastService.broadcastSelectSql(1) + " WHERE b.id = ? AND b.priority = N'attendance'")
                .param(broadcastId)
                .query(OutreachBroadcastService::mapBroadcast)
                .optional();
        if (found.isEmpty()) {
            return Optional.empty();
        }
        if (!scope.allowsTarget(found.get().schoolId())) {
            throw new OutreachAccessDeniedException("Not authorized to view callout run " + broadcastId);
        }
        return found.map(AttendanceCalloutService::toCalloutRun);
    }

    private Set<Long> findUnexcusedAbsentStudents(
            DataSource ds, long actorUserId, long schoolId, LocalDate attendanceDate) {
        JdbcClient jdbc = JdbcClient.create(ds);

        // Skip non-instructional days if explicitly configured on the school or district calendar.
        Integer nonInstructional = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.calendar_days cd
                WHERE cd.calendar_date = ?
                  AND (cd.school_id = ? OR cd.school_id IS NULL)
                  AND cd.day_type IN (N'no_school', N'staff_only')
                """)
                .params(OutreachDb.date(attendanceDate), schoolId)
                .query(Integer.class)
                .single();
        if (nonInstructional != null && nonInstructional > 0) {
            return Set.of();
        }

        ScopeFilter scopeFilter = accessService.studentScope().viewFilter(ds, actorUserId);
        if (scopeFilter.isNone()) {
            return Set.of();
        }

        List<Object> params = new ArrayList<>();
        params.add(schoolId);
        params.add(OutreachDb.date(attendanceDate));
        params.add(OutreachDb.date(attendanceDate));
        params.add(OutreachDb.date(attendanceDate));

        StringBuilder sql = new StringBuilder("""
                SELECT DISTINCT s.id
                FROM dbo.daily_attendances da
                JOIN dbo.students s ON s.id = da.student_id
                WHERE da.home_school_id = ?
                  AND da.attendance_date = ?
                  AND da.daily_status = N'absent_unexcused'
                  AND s.status = N'active'
                  AND NOT EXISTS (
                      SELECT 1
                      FROM dbo.absence_excuses ae
                      WHERE ae.student_id = s.id
                        AND ae.start_date <= ?
                        AND ae.end_date >= ?
                        AND ae.status = N'approved'
                  )
                """);
        if (!scopeFilter.isUnrestricted()) {
            sql.append(" AND ").append(scopeFilter.sql());
            params.addAll(scopeFilter.params());
        }
        sql.append(" ORDER BY s.id");

        return new LinkedHashSet<>(jdbc.sql(sql.toString()).params(params).query(Long.class).list());
    }

    private static Set<Long> resolveDistinctHouseholds(JdbcClient jdbc, Set<Long> studentIds) {
        if (studentIds.isEmpty()) {
            return Set.of();
        }
        Set<Long> households = new LinkedHashSet<>();
        List<Long> idList = new ArrayList<>(studentIds);
        for (int start = 0; start < idList.size(); start += 500) {
            List<Long> chunk = idList.subList(start, Math.min(start + 500, idList.size()));
            String placeholders = String.join(", ", chunk.stream().map(id -> "?").toList());
            households.addAll(jdbc.sql(
                    "SELECT DISTINCT household_id FROM dbo.household_members WHERE student_id IN (" + placeholders + ")")
                    .params(chunk)
                    .query(Long.class)
                    .list());
        }
        return households;
    }

    private static List<AbsentGuardianRow> loadGuardianLinks(JdbcClient jdbc, Set<Long> studentIds) {
        List<AbsentGuardianRow> all = new ArrayList<>();
        List<Long> idList = new ArrayList<>(studentIds);
        for (int start = 0; start < idList.size(); start += 500) {
            List<Long> chunk = idList.subList(start, Math.min(start + 500, idList.size()));
            String placeholders = String.join(", ", chunk.stream().map(id -> "?").toList());
            List<AbsentGuardianRow> rows = jdbc.sql("""
                    SELECT sg.student_id, sg.guardian_id,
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
                        return new AbsentGuardianRow(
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

    private static Optional<String> primaryDestination(AbsentGuardianRow row, OutreachChannel channel) {
        if (channel == OutreachChannel.EMAIL) {
            return OutreachDestinationNormalizer.normalizeEmail(row.email());
        }
        if (channel == OutreachChannel.SMS) {
            // Texts go to the mobile number only: a home or work landline cannot receive them.
            return OutreachDestinationNormalizer.normalizePhone(row.phoneMobile());
        }
        String preferred = switch (row.preferredPhoneKind() == null ? "mobile" : row.preferredPhoneKind()) {
            case "home" -> row.phoneHome();
            case "work" -> row.phoneWork();
            default -> row.phoneMobile();
        };
        for (String candidate : new String[] {preferred, row.phoneMobile(), row.phoneHome(), row.phoneWork()}) {
            Optional<String> norm = OutreachDestinationNormalizer.normalizePhone(candidate);
            if (norm.isPresent()) {
                return norm;
            }
        }
        return Optional.empty();
    }

    private static AttendanceCalloutRun toCalloutRun(OutreachBroadcast b) {
        Map<String, Object> meta = OutreachDb.parseObject(b.audienceFilterJson());
        LocalDate date = b.createdAt().atZone(OutreachSettings.DEFAULT_ZONE).toLocalDate();
        if (meta.get("attendanceDate") instanceof String rawDate && !rawDate.isBlank()) {
            try {
                date = LocalDate.parse(rawDate.trim());
            } catch (RuntimeException ignored) {
                // Keep createdAt fallback
            }
        }
        int absentStudents = intFromMap(meta, "unexcusedStudentCount");
        int households = intFromMap(meta, "householdCount");
        int excludedRestricted = intFromMap(meta, "excludedRestrictedCount");
        return new AttendanceCalloutRun(
                b.id(),
                b.schoolId() == null ? 0L : b.schoolId(),
                b.schoolName(),
                date,
                b.channels(),
                b.status(),
                absentStudents,
                households,
                excludedRestricted,
                b.queuedCount(),
                b.sentCount(),
                b.suppressedOptOutCount(),
                b.suppressedQuietHoursCount(),
                b.failedCount(),
                b.createdByUserId(),
                b.createdByName(),
                b.createdAt());
    }

    private static int intFromMap(Map<String, Object> map, String key) {
        Object val = map.get(key);
        if (val instanceof Number n) {
            return n.intValue();
        }
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    private static AttendanceCalloutRule mapRule(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        long schoolVal = rs.getLong("school_id");
        Long schoolId = rs.wasNull() ? null : schoolVal;
        java.sql.Time triggerSql = rs.getTime("trigger_time_local");
        LocalTime trigger = triggerSql == null ? LocalTime.of(9, 30) : triggerSql.toLocalTime();
        List<String> codes = OutreachDb.parseStringList(rs.getString("target_codes_json"));
        List<OutreachChannel> channels = OutreachDb.parseStringList(rs.getString("channels_json")).stream()
                .map(OutreachChannel::fromString)
                .toList();
        Timestamp updatedTs = rs.getTimestamp("updated_at");
        return new AttendanceCalloutRule(
                rs.getLong("id"),
                schoolId,
                rs.getString("name"),
                trigger,
                codes,
                channels,
                rs.getBoolean("active"),
                updatedTs == null ? Instant.EPOCH : updatedTs.toInstant());
    }
}
