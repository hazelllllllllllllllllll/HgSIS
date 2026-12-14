package org.hydrogen.domain.reports;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.query.SisQueryResult;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.reporting.tsql.ValidationPolicy;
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

    /** The most rows one block puts in an email table. */
    public static final int MAX_EMAIL_ROWS = 50;
    /** The most blocks a scheduled report may have. */
    public static final int MAX_SCHEDULED_BLOCKS = 10;
    /** The most recipients one run of one schedule emails. */
    public static final int MAX_RECIPIENTS_PER_RUN = 100;
    /** No schedule may fire more often than this. */
    public static final Duration MIN_CRON_INTERVAL = Duration.ofHours(1);

    private static final Duration CRON_CHECK_HORIZON = Duration.ofDays(400);
    private static final int CRON_CHECK_MAX_FIRES = 20_000;

    private final BlockReportService reports;
    private final RoleService roles;
    private final ScopedReportingQuery queryRunner;
    private final CountOnlyQueryVerifier countOnlyVerifier = new CountOnlyQueryVerifier();
    private final Clock clock;

    @Autowired
    public ScheduledReportEmailService(BlockReportService reports, RoleService roles) {
        this(reports, roles, Clock.systemUTC());
    }

    public ScheduledReportEmailService(BlockReportService reports, RoleService roles, Clock clock) {
        this.reports = Objects.requireNonNull(reports, "reports");
        this.roles = Objects.requireNonNull(roles, "roles");
        this.queryRunner = new ScopedReportingQuery();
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

        String normalizedCron = normalizeAndValidateCron(request.cronExpr(), clock.instant());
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
     * Turns off one schedule of a report. Allowed to the report's owner, a district administrator, or the person
     * who created the schedule.
     *
     * @throws ReportException {@code NOT_FOUND} if the schedule does not exist, is already off, or belongs to
     *     another report
     */
    public void deactivateSchedule(DataSource ds, long actorUserId, long reportId, long scheduleId) {
        Objects.requireNonNull(ds, "ds");
        BlockReport report = reports.getReport(ds, actorUserId, reportId);
        JdbcClient jdbc = JdbcClient.create(ds);
        ReportSchedule schedule = jdbc.sql("""
                        SELECT id, custom_report_id, cron_expr, recipient_roles_json, count_only_verified,
                               last_run_at, next_run_at, active, created_by_user_id, created_at, updated_at
                        FROM dbo.report_schedules
                        WHERE id = ? AND custom_report_id = ? AND active = 1""")
                .params(scheduleId, report.id())
                .query(ScheduledReportEmailService::mapSchedule)
                .optional()
                .orElseThrow(() -> new ReportException(ReportException.Kind.NOT_FOUND, "Schedule not found."));
        boolean mayManage = report.ownerUserId() == actorUserId
                || (schedule.createdByUserId() != null && schedule.createdByUserId() == actorUserId)
                || roles.accessOf(ds, actorUserId).isDistrictAdmin();
        if (!mayManage) {
            throw new ReportException(
                    ReportException.Kind.FORBIDDEN,
                    "Only the report owner, the schedule's creator or a district administrator may turn it off.");
        }
        jdbc.sql("UPDATE dbo.report_schedules SET active = 0, updated_at = SYSUTCDATETIME() WHERE id = ?")
                .param(schedule.id())
                .update();
    }

    /**
     * Evaluates all active schedules in {@code tenant} whose {@code next_run_at <= asOf} (or {@code next_run_at IS NULL}),
     * executes their count-only queries per recipient user via {@code sis_query}, and dispatches summaries through
     * {@code sender}. Logs zero PII. One failing schedule or recipient never stops the others.
     *
     * <p>When {@code sender} does not really deliver ({@link ReportEmailSender#delivers()}), nothing is claimed or
     * advanced: the schedules stay due until a mail transport is configured.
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

        if (!due.isEmpty() && !sender.delivers()) {
            log.warn(
                    "No report email transport is configured; {} due report schedule(s) left due and unclaimed: district={}",
                    due.size(),
                    tenant.slug());
            return 0;
        }

        int sentCount = 0;
        for (ReportSchedule schedule : due) {
            try {
                sentCount += evaluateSingleSchedule(tenant, ds, jdbc, schedule, asOf, sender);
            } catch (RuntimeException e) {
                log.error(
                        "Scheduled report evaluation failed: district={} scheduleId={} reportId={} cause={}",
                        tenant.slug(),
                        schedule.id(),
                        schedule.customReportId(),
                        e.getClass().getSimpleName());
            }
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

        // The person who scheduled this must still be allowed to: a departed or demoted creator must not leave a
        // standing data feed behind. A schedule with no creator (a row edited by hand) is switched off too.
        if (!creatorStillEntitled(ds, jdbc, schedule.createdByUserId())) {
            log.warn(
                    "Deactivated scheduled report: its creator is gone or no longer holds {}: district={} scheduleId={} reportId={}",
                    BlockReportService.DATA_QUERY_PERMISSION,
                    tenant.slug(),
                    schedule.id(),
                    report.id());
            deactivate(jdbc, schedule.id());
            return 0;
        }

        // Re-verify count-only invariant at dispatch time (defense in depth against direct DB edits).
        List<CountOnlyQueryVerifier.Verified> verifiedBlocks;
        try {
            verifiedBlocks = verifyBlocks(report);
        } catch (ReportException piiViolation) {
            log.error(
                    "Blocked scheduled report dispatch due to count-only policy failure: district={} scheduleId={} reportId={}",
                    tenant.slug(),
                    schedule.id(),
                    report.id());
            deactivate(jdbc, schedule.id());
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

        List<Recipient> recipients = resolveRecipients(jdbc, schedule.recipientRoles(), tenant.slug(), schedule.id());
        int sentForSchedule = 0;
        for (Recipient recipient : recipients) {
            try {
                List<CountOnlyReportEmail.BlockSummary> summaries =
                        summarizeForRecipient(tenant, ds, schedule, report, verifiedBlocks, recipient);
                if (summaries == null) {
                    continue;
                }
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
            } catch (RuntimeException e) {
                // One recipient's failure (lost access, a refused query, a bounced send) never stops the rest.
                log.error(
                        "Scheduled report email failed for one recipient: district={} scheduleId={} reportId={} cause={}",
                        tenant.slug(),
                        schedule.id(),
                        report.id(),
                        e.getClass().getSimpleName());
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

    /** Runs every block as {@code recipient}, or returns {@code null} when the recipient's data failed a check. */
    private List<CountOnlyReportEmail.BlockSummary> summarizeForRecipient(
            TenantDescriptor tenant,
            DataSource ds,
            ReportSchedule schedule,
            BlockReport report,
            List<CountOnlyQueryVerifier.Verified> verifiedBlocks,
            Recipient recipient) {
        List<CountOnlyReportEmail.BlockSummary> summaries = new ArrayList<>(report.blocks().size());
        for (int i = 0; i < report.blocks().size(); i++) {
            ReportBlock block = report.blocks().get(i);
            CountOnlyQueryVerifier.Verified verified = verifiedBlocks.get(i);

            ScopedReportingQuery.Result qr = queryRunner.run(
                    tenant,
                    recipient.userId(),
                    false,
                    ValidationPolicy.DEFAULT,
                    verified.sql(),
                    QUERY_TIMEOUT,
                    MAX_EMAIL_ROWS);
            SisQueryResult asResult = new SisQueryResult(qr.columns(), qr.rows(), qr.elapsedMs());
            try {
                countOnlyVerifier.verifyRuntimeRows(asResult, verified.roles());
            } catch (ReportException runtimeViolation) {
                log.error(
                        "Aborted scheduled report email after runtime shape check: district={} scheduleId={} reportId={}",
                        tenant.slug(),
                        schedule.id(),
                        report.id());
                return null;
            }
            BlockReportService.recordQueryLog(
                    ds,
                    recipient.userId(),
                    verified.sql(),
                    "succeeded",
                    qr.rows().size(),
                    (int) Math.min(Integer.MAX_VALUE, Math.max(0L, qr.elapsedMs())),
                    qr.truncated() ? "ROW_CAP" : null);

            summaries.add(new CountOnlyReportEmail.BlockSummary(
                    block.id(),
                    block.title(),
                    qr.columns(),
                    suppressSmallCells(qr.columns(), qr.rows(), verified.roles()),
                    qr.truncated()));
        }
        return summaries;
    }

    /**
     * Small-cell suppression: in any row where a COUNT is at least 1 but under
     * {@link CountOnlyReportEmail#SMALL_CELL_THRESHOLD}, every count and measure is replaced by
     * {@link CountOnlyReportEmail#SUPPRESSED_CELL}; only the grouping labels remain. A percentage or average of
     * a group of three identifies as much as the count would.
     */
    static List<Map<String, Object>> suppressSmallCells(
            List<String> columns, List<Map<String, Object>> rows, List<CountOnlyQueryVerifier.Role> roles) {
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            boolean small = false;
            for (int i = 0; i < roles.size(); i++) {
                if (roles.get(i) == CountOnlyQueryVerifier.Role.COUNT && row.get(columns.get(i)) instanceof Number n) {
                    long count = n.longValue();
                    if (count > 0 && count < CountOnlyReportEmail.SMALL_CELL_THRESHOLD) {
                        small = true;
                    }
                }
            }
            if (!small) {
                out.add(row);
                continue;
            }
            Map<String, Object> masked = new LinkedHashMap<>();
            for (int i = 0; i < roles.size(); i++) {
                String column = columns.get(i);
                masked.put(
                        column,
                        roles.get(i) == CountOnlyQueryVerifier.Role.DIMENSION
                                ? row.get(column)
                                : CountOnlyReportEmail.SUPPRESSED_CELL);
            }
            out.add(masked);
        }
        return out;
    }

    private boolean creatorStillEntitled(DataSource ds, JdbcClient jdbc, Long creatorUserId) {
        if (creatorUserId == null) {
            return false;
        }
        int active = jdbc.sql("SELECT COUNT(*) FROM dbo.users WHERE id = ? AND status = N'active'")
                .param(creatorUserId)
                .query(Integer.class)
                .single();
        return active == 1 && reports.mayUseReports(ds, creatorUserId);
    }

    private static void deactivate(JdbcClient jdbc, long scheduleId) {
        jdbc.sql("UPDATE dbo.report_schedules SET active = 0, updated_at = SYSUTCDATETIME() WHERE id = ?")
                .param(scheduleId)
                .update();
    }

    public void verifyAllBlocksCountOnly(BlockReport report) {
        verifyBlocks(report);
    }

    private List<CountOnlyQueryVerifier.Verified> verifyBlocks(BlockReport report) {
        Objects.requireNonNull(report, "report");
        if (report.blocks().size() > MAX_SCHEDULED_BLOCKS) {
            throw new ReportException(
                    ReportException.Kind.INVALID,
                    "A scheduled report can have at most " + MAX_SCHEDULED_BLOCKS + " blocks.");
        }
        List<CountOnlyQueryVerifier.Verified> verified = new ArrayList<>(report.blocks().size());
        for (ReportBlock block : report.blocks()) {
            verified.add(countOnlyVerifier.analyze(block.sql()));
        }
        return verified;
    }

    record Recipient(long userId, String email) {}

    /**
     * Active people with an active role assignment, in one of the chosen roles, that holds {@code data.query}.
     * A family or student portal account holds no such role, so it can never be emailed, whatever the schedule says.
     */
    static List<Recipient> resolveRecipients(
            JdbcClient jdbc, List<String> roleKeys, String districtSlug, long scheduleId) {
        if (roleKeys.isEmpty()) {
            return List.of();
        }
        List<Recipient> found = jdbc.sql("""
                        SELECT DISTINCT TOP (%d) u.id, u.email
                        FROM dbo.users u
                        JOIN dbo.user_role_assignments ura ON ura.user_id = u.id
                        JOIN dbo.roles r ON r.id = ura.role_id
                        WHERE u.status = N'active'
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND r.role_key IN (:roleKeys)
                          AND EXISTS (SELECT 1 FROM dbo.role_permissions rp
                                      WHERE rp.role_id = r.id AND rp.permission_key = N'%s')
                        ORDER BY u.id ASC""".formatted(MAX_RECIPIENTS_PER_RUN + 1, BlockReportService.DATA_QUERY_PERMISSION))
                .param("roleKeys", roleKeys)
                .query((rs, n) -> new Recipient(rs.getLong("id"), rs.getString("email")))
                .list();
        if (found.size() > MAX_RECIPIENTS_PER_RUN) {
            log.warn(
                    "Scheduled report has more than {} eligible recipients; only the first {} are emailed: district={} scheduleId={}",
                    MAX_RECIPIENTS_PER_RUN,
                    MAX_RECIPIENTS_PER_RUN,
                    districtSlug,
                    scheduleId);
            return found.subList(0, MAX_RECIPIENTS_PER_RUN);
        }
        return found;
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

    static String normalizeAndValidateCron(String cronExpr, Instant reference) {
        if (cronExpr == null || cronExpr.isBlank()) {
            throw new ReportException(ReportException.Kind.INVALID, "Cron schedule expression is required.");
        }
        String trimmed = cronExpr.trim().replaceAll("\\s+", " ");
        if (trimmed.length() > 100) {
            throw new ReportException(
                    ReportException.Kind.INVALID, "Cron expression cannot exceed 100 characters.");
        }
        String springCron = toSpringSixFieldCron(trimmed);
        CronExpression parsed;
        try {
            parsed = CronExpression.parse(springCron);
        } catch (IllegalArgumentException e) {
            throw new ReportException(
                    ReportException.Kind.INVALID, "Invalid cron schedule expression '" + trimmed + "'.", e);
        }
        requireMinimumInterval(parsed, trimmed, reference);
        return trimmed;
    }

    /**
     * Walks the schedule's real firing times (not its fields: {@code 0 0/59 * * * *} fires a minute apart at every
     * hour boundary) and refuses it if any two consecutive fires are closer than {@link #MIN_CRON_INTERVAL}.
     */
    private static void requireMinimumInterval(CronExpression parsed, String cronExpr, Instant reference) {
        ZonedDateTime cursor = ZonedDateTime.ofInstant(reference, ZoneOffset.UTC);
        ZonedDateTime horizon = cursor.plus(CRON_CHECK_HORIZON);
        ZonedDateTime previous = parsed.next(cursor);
        if (previous == null) {
            throw new ReportException(
                    ReportException.Kind.INVALID, "Cron expression '" + cronExpr + "' never fires.");
        }
        for (int fires = 0; fires < CRON_CHECK_MAX_FIRES && previous.isBefore(horizon); fires++) {
            ZonedDateTime next = parsed.next(previous);
            if (next == null) {
                return;
            }
            if (Duration.between(previous, next).compareTo(MIN_CRON_INTERVAL) < 0) {
                throw new ReportException(
                        ReportException.Kind.INVALID,
                        "A report schedule can run at most once an hour; '" + cronExpr + "' fires more often.");
            }
            previous = next;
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
