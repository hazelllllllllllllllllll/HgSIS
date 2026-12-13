package org.hydrogen.domain.reports;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.query.SisQueryResult;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.domain.roles.RoleService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Schedules and evaluates count-only email deliveries ({@code dbo.report_schedules}).
 *
 * <p><b>Zero-PII invariant:</b> Every block of a scheduled report MUST pass {@link CountOnlyQueryVerifier}
 * both when the schedule is created and again at dispatch time before {@link ReportEmailSender} is invoked.
 * Any query selecting student PII columns (such as {@code first_name}, {@code last_name}, {@code sis_id},
 * {@code state_student_id}, {@code email}, {@code birth_date}) or non-aggregate student rows is rejected with
 * {@link ReportException.Kind#PII_REJECTED}. Logs contain zero PII.
 */
@Component
public class ScheduledReportEmailService {

    private static final Logger log = LoggerFactory.getLogger(ScheduledReportEmailService.class);
    private static final Pattern ROLE_KEY = Pattern.compile("[a-z0-9_]{1,60}");
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(15);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    private final BlockReportService reports;
    private final RoleService roles;
    private final SisQueryRunner queryRunner;
    private final CountOnlyQueryVerifier countOnlyVerifier = new CountOnlyQueryVerifier();
    private final Clock clock;

    @Autowired
    public ScheduledReportEmailService(BlockReportService reports, RoleService roles) {
        this(reports, roles, new SisQueryRunner(), Clock.systemUTC());
    }

    public ScheduledReportEmailService(
            BlockReportService reports, RoleService roles, SisQueryRunner queryRunner, Clock clock) {
        this.reports = Objects.requireNonNull(reports, "reports");
        this.roles = Objects.requireNonNull(roles, "roles");
        this.queryRunner = Objects.requireNonNull(queryRunner, "queryRunner");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public record CreateScheduleRequest(String cronExpr, List<String> recipientRoles) {}

    public ReportSchedule createSchedule(
            DataSource ds, long actorUserId, long reportId, CreateScheduleRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");

        BlockReport report = reports.getReport(ds, actorUserId, reportId);
        if (report.ownerUserId() != actorUserId && !roles.accessOf(ds, actorUserId).isDistrictAdmin()) {
            throw new ReportException(
                    ReportException.Kind.FORBIDDEN,
                    "Only the report owner or a district administrator may schedule email delivery.");
        }

        // Strictly verify every block in the report is count-only (zero student PII columns!).
        verifyAllBlocksCountOnly(report);

        String normalizedCron = normalizeAndValidateCron(request.cronExpr());
        List<String> normalizedRoles = validateRecipientRoles(ds, request.recipientRoles());
        Instant now = clock.instant();
        Instant nextRun = computeNextRun(normalizedCron, now);
        String rolesJson = JSON.writeValueAsString(normalizedRoles);

        JdbcClient jdbc = JdbcClient.create(ds);
        long scheduleId = jdbc.sql("""
                        INSERT INTO dbo.report_schedules
                            (custom_report_id, cron_expr, recipient_roles_json, count_only_verified,
                             next_run_at, active, created_by_user_id)
                        VALUES (?, ?, ?, 1, ?, 1, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)""")
                .params(reportId, normalizedCron, rolesJson, Timestamp.from(nextRun), actorUserId)
                .query(Long.class)
                .single();

        return getSchedule(jdbc, scheduleId);
    }

    public List<ReportSchedule> listSchedulesForReport(DataSource ds, long userId, long reportId) {
        Objects.requireNonNull(ds, "ds");
        // Verify caller can view the parent report first.
        reports.getReport(ds, userId, reportId);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, custom_report_id, cron_expr, recipient_roles_json, count_only_verified,
                               last_run_at, next_run_at, active, created_by_user_id, created_at, updated_at
                        FROM dbo.report_schedules
                        WHERE custom_report_id = ?
                          AND active = 1
                        ORDER BY id ASC""")
                .param(reportId)
                .query(ScheduledReportEmailService::mapSchedule)
                .list();
    }

    /**
     * Evaluates all active schedules in {@code tenant} whose {@code next_run_at <= asOf} (or {@code next_run_at IS NULL}),
     * executes their count-only queries per recipient user via {@code sis_query}, and dispatches summaries through
     * {@code sender}. Logs zero PII.
     *
     * @return total count-only emails dispatched for this district
     */
    public int dispatchDueSchedules(
            TenantDescriptor tenant, DataSource ds, Instant asOf, ReportEmailSender sender) {
        Objects.requireNonNull(tenant, "tenant");
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(sender, "sender");

        JdbcClient jdbc = JdbcClient.create(ds);
        List<ReportSchedule> due = jdbc.sql("""
                        SELECT s.id, s.custom_report_id, s.cron_expr, s.recipient_roles_json, s.count_only_verified,
                               s.last_run_at, s.next_run_at, s.active, s.created_by_user_id, s.created_at, s.updated_at
                        FROM dbo.report_schedules s
                        JOIN dbo.custom_reports r ON r.id = s.custom_report_id
                        WHERE s.active = 1
                          AND s.count_only_verified = 1
                          AND r.active = 1
                          AND (s.next_run_at IS NULL OR s.next_run_at <= ?)
                        ORDER BY s.id ASC""")
                .param(Timestamp.from(asOf))
                .query(ScheduledReportEmailService::mapSchedule)
                .list();

        int sentCount = 0;
        for (ReportSchedule schedule : due) {
            sentCount += evaluateSingleSchedule(tenant, ds, jdbc, schedule, asOf, sender);
        }
        return sentCount;
    }

    private int evaluateSingleSchedule(
            TenantDescriptor tenant,
            DataSource ds,
            JdbcClient jdbc,
            ReportSchedule schedule,
            Instant asOf,
            ReportEmailSender sender) {
        BlockReport report = jdbc.sql("""
                        SELECT id, title, description, blocks_json, owner_user_id,
                               shared_with_district, active, created_at, updated_at
                        FROM dbo.custom_reports
                        WHERE id = ? AND active = 1""")
                .param(schedule.customReportId())
                .query(BlockReportService::mapReport)
                .optional()
                .orElse(null);
        if (report == null) {
            return 0;
        }

        // Re-verify count-only invariant at dispatch time (defense in depth against direct DB edits).
        try {
            verifyAllBlocksCountOnly(report);
        } catch (ReportException piiViolation) {
            log.error(
                    "Blocked scheduled report dispatch due to count-only policy failure: district={} scheduleId={} reportId={}",
                    tenant.slug(),
                    schedule.id(),
                    report.id());
            jdbc.sql("UPDATE dbo.report_schedules SET active = 0, updated_at = SYSUTCDATETIME() WHERE id = ?")
                    .param(schedule.id())
                    .update();
            return 0;
        }

        // Atomically claim this due execution so concurrent worker threads/nodes never send duplicate emails.
        Instant nextRun = computeNextRun(schedule.cronExpr(), asOf);
        int claimed = jdbc.sql("""
                        UPDATE dbo.report_schedules
                        SET last_run_at = ?,
                            next_run_at = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                          AND active = 1
                          AND count_only_verified = 1
                          AND (next_run_at IS NULL OR next_run_at <= ?)""")
                .params(Timestamp.from(asOf), Timestamp.from(nextRun), schedule.id(), Timestamp.from(asOf))
                .update();
        if (claimed == 0) {
            return 0;
        }

        List<Recipient> recipients = resolveRecipients(jdbc, schedule.recipientRoles());
        int sentForSchedule = 0;
        for (Recipient recipient : recipients) {
            List<CountOnlyReportEmail.BlockSummary> summaries = new ArrayList<>(report.blocks().size());
            boolean recipientBlocked = false;
            for (ReportBlock block : report.blocks()) {
                String verifiedSql = countOnlyVerifier.verifyCountOnlySql(block.sql());
                SisQueryResult qr = queryRunner.queryAsUser(tenant, recipient.userId(), verifiedSql, QUERY_TIMEOUT);
                try {
                    countOnlyVerifier.verifyRuntimeRows(qr);
                } catch (ReportException runtimeViolation) {
                    log.error(
                            "Aborted scheduled report email after runtime shape check: district={} scheduleId={} reportId={}",
                            tenant.slug(),
                            schedule.id(),
                            report.id());
                    recipientBlocked = true;
                    break;
                }
                BlockReportService.recordQueryLog(
                        ds,
                        recipient.userId(),
                        verifiedSql,
                        "succeeded",
                        qr.rows().size(),
                        (int) Math.min(Integer.MAX_VALUE, Math.max(0L, qr.elapsedMs())),
                        null);
                summaries.add(new CountOnlyReportEmail.BlockSummary(
                        block.id(), block.title(), qr.columns(), qr.rows()));
            }
            if (!recipientBlocked) {
                sender.send(new CountOnlyReportEmail(
                        tenant.slug(),
                        schedule.id(),
                        report.id(),
                        report.title(),
                        recipient.userId(),
                        recipient.email(),
                        summaries,
                        asOf));
                sentForSchedule++;
            }
        }

        log.info(
                "Evaluated count-only report schedule: district={} scheduleId={} reportId={} dispatchedCount={}",
                tenant.slug(),
                schedule.id(),
                report.id(),
                sentForSchedule);
        return sentForSchedule;
    }

    public void verifyAllBlocksCountOnly(BlockReport report) {
        Objects.requireNonNull(report, "report");
        for (ReportBlock block : report.blocks()) {
            countOnlyVerifier.verifyCountOnlySql(block.sql());
        }
    }

    private record Recipient(long userId, String email) {}

    private static List<Recipient> resolveRecipients(JdbcClient jdbc, List<String> roleKeys) {
        if (roleKeys.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("""
                        SELECT DISTINCT u.id, u.email
                        FROM dbo.users u
                        JOIN dbo.user_role_assignments ura ON ura.user_id = u.id
                        JOIN dbo.roles r ON r.id = ura.role_id
                        WHERE u.status = N'active'
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND r.role_key IN (:roleKeys)
                        ORDER BY u.id ASC""")
                .param("roleKeys", roleKeys)
                .query((rs, n) -> new Recipient(rs.getLong("id"), rs.getString("email")))
                .list();
    }

    private static List<String> validateRecipientRoles(DataSource ds, List<String> rawRoles) {
        if (rawRoles == null || rawRoles.isEmpty()) {
            throw new ReportException(
                    ReportException.Kind.INVALID, "Choose at least one recipient role for the scheduled email.");
        }
        Set<String> cleaned = new LinkedHashSet<>();
        for (String role : rawRoles) {
            if (role == null || role.isBlank()) {
                continue;
            }
            String key = role.trim().toLowerCase(Locale.ROOT);
            if (!ROLE_KEY.matcher(key).matches()) {
                throw new ReportException(
                        ReportException.Kind.INVALID, "Invalid recipient role key '" + role + "'.");
            }
            cleaned.add(key);
        }
        if (cleaned.isEmpty()) {
            throw new ReportException(
                    ReportException.Kind.INVALID, "Choose at least one recipient role for the scheduled email.");
        }
        List<String> roleList = List.copyOf(cleaned);
        int knownCount = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.roles WHERE role_key IN (:keys)")
                .param("keys", roleList)
                .query(Integer.class)
                .single();
        if (knownCount != roleList.size()) {
            throw new ReportException(
                    ReportException.Kind.INVALID, "One or more selected recipient roles do not exist in this district.");
        }
        return roleList;
    }

    static String normalizeAndValidateCron(String cronExpr) {
        if (cronExpr == null || cronExpr.isBlank()) {
            throw new ReportException(ReportException.Kind.INVALID, "Cron schedule expression is required.");
        }
        String trimmed = cronExpr.trim().replaceAll("\\s+", " ");
        if (trimmed.length() > 100) {
            throw new ReportException(
                    ReportException.Kind.INVALID, "Cron expression cannot exceed 100 characters.");
        }
        String springCron = toSpringSixFieldCron(trimmed);
        try {
            CronExpression.parse(springCron);
            return trimmed;
        } catch (IllegalArgumentException e) {
            throw new ReportException(
                    ReportException.Kind.INVALID, "Invalid cron schedule expression '" + trimmed + "'.", e);
        }
    }

    static Instant computeNextRun(String cronExpr, Instant after) {
        CronExpression parsed = CronExpression.parse(toSpringSixFieldCron(cronExpr));
        ZonedDateTime next = parsed.next(ZonedDateTime.ofInstant(after, ZoneOffset.UTC));
        return next == null ? after.plus(Duration.ofDays(1)) : next.toInstant();
    }

    private static String toSpringSixFieldCron(String cronExpr) {
        String[] parts = cronExpr.trim().split("\\s+");
        if (parts.length == 5) {
            return "0 " + cronExpr.trim();
        }
        return cronExpr.trim();
    }

    private static ReportSchedule getSchedule(JdbcClient jdbc, long scheduleId) {
        return jdbc.sql("""
                        SELECT id, custom_report_id, cron_expr, recipient_roles_json, count_only_verified,
                               last_run_at, next_run_at, active, created_by_user_id, created_at, updated_at
                        FROM dbo.report_schedules
                        WHERE id = ?""")
                .param(scheduleId)
                .query(ScheduledReportEmailService::mapSchedule)
                .single();
    }

    private static ReportSchedule mapSchedule(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        List<String> roles = JSON.readValue(rs.getString("recipient_roles_json"), STRING_LIST);
        long createdBy = rs.getLong("created_by_user_id");
        Long createdByObj = rs.wasNull() ? null : createdBy;
        return new ReportSchedule(
                rs.getLong("id"),
                rs.getLong("custom_report_id"),
                rs.getString("cron_expr"),
                roles,
                rs.getBoolean("count_only_verified"),
                toInstant(rs.getTimestamp("last_run_at")),
                toInstant(rs.getTimestamp("next_run_at")),
                rs.getBoolean("active"),
                createdByObj,
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
