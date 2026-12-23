package org.hydrogen.worker.reports;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.zaxxer.hikari.HikariDataSource;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.outreach.provider.CommsDeliveryEventService;
import org.hydrogen.domain.outreach.provider.CommsProviderConfigService;
import org.hydrogen.domain.outreach.provider.CommsProviderModels;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.SaveSmtpConfigCommand;
import org.hydrogen.domain.outreach.provider.SmtpCommsSender;
import org.hydrogen.domain.outreach.provider.SmtpWireClient;
import org.hydrogen.domain.reports.BlockReport;
import org.hydrogen.domain.reports.BlockReportService;
import org.hydrogen.domain.reports.CountOnlyReportEmail;
import org.hydrogen.domain.reports.ReportBlock;
import org.hydrogen.domain.reports.ReportEmailSender;
import org.hydrogen.domain.reports.ScheduledReportEmailService;
import org.hydrogen.domain.roles.RoleRepository;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.worker.DistrictTaskPayload;
import org.hydrogen.worker.WorkerSchedulerConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * End-to-end live SMTP integration test for {@link ScheduledReportEmailWorker} and
 * {@link ScheduledReportSmtpConfiguration} backed by {@link SharedSqlServer}, {@code db-scheduler},
 * and an in-process loopback SMTP server:
 * <ol>
 *   <li>Configured district ({@code dbo.comms_provider_configs} encrypted via {@code DistrictEnvelopeCipher})
 *       transmits a real RFC 5322 count-only summary with {@code Auto-Submitted: auto-generated} and
 *       {@code Precedence: bulk}, and records {@code channel='email_report'}, {@code status='sent'} in
 *       {@code dbo.comms_delivery_events}.</li>
 *   <li>Unconfigured district ({@code delivers() == false}) leaves due schedules unclaimed and opens
 *       zero SMTP sockets.</li>
 *   <li>Tampered PII report is blocked and deactivated before any SMTP connection is opened.</li>
 *   <li>Logback {@link ListAppender} proves zero recipient emails, student PII, or SMTP secrets are logged.</li>
 * </ol>
 */
class ScheduledReportSmtpIntegrationTest {

    private static final String TEST_COMMS_KEK = Base64.getEncoder().encodeToString(
            "t5b-worker-smtp-kek-32-bytes-001".getBytes(StandardCharsets.US_ASCII));
    private static final String SMTP_SECRET_PASSWORD = "SuperSecretSmtpRelayPassword!99";
    private static final String ADMIN_EMAIL_A = "confidential.admin.a@wa.test";
    private static final String ADMIN_EMAIL_B = "confidential.admin.b@wb.test";

    private static String opsDb;
    private static String districtADb;
    private static String districtBDb;

    private static HikariDataSource opsDs;
    private static HikariDataSource dsA;
    private static HikariDataSource dsB;
    private static TenantDescriptor tenantA;
    private static TenantDescriptor tenantB;
    private static long adminA;
    private static long adminB;

    @BeforeAll
    static void migrateAndSeed() {
        opsDb = SharedSqlServer.createDatabase("t5b_rep_smtp_ops");
        districtADb = SharedSqlServer.createDatabase("t5b_rep_smtp_a");
        districtBDb = SharedSqlServer.createDatabase("t5b_rep_smtp_b");

        opsDs = pool(opsDb);
        dsA = pool(districtADb);
        dsB = pool(districtBDb);

        tenantA = descriptor("district-smtp-a", "Oakridge Public Schools", districtADb);
        tenantB = descriptor("district-smtp-b", "Pinecrest Schools", districtBDb);

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateOps(opsDs);
        migrator.migrateDistrict(tenantA, dsA);
        migrator.migrateDistrict(tenantB, dsB);

        adminA = seedDistrict(dsA, "district-smtp-a", "Oakridge Public Schools", ADMIN_EMAIL_A, 12);
        adminB = seedDistrict(dsB, "district-smtp-b", "Pinecrest Schools", ADMIN_EMAIL_B, 14);
    }

    @AfterAll
    static void cleanup() {
        if (dsA != null) {
            dsA.close();
        }
        if (dsB != null) {
            dsB.close();
        }
        if (opsDs != null) {
            opsDs.close();
        }
        SharedSqlServer.dropDatabaseQuietly(opsDb);
        SharedSqlServer.dropDatabaseQuietly(districtADb);
        SharedSqlServer.dropDatabaseQuietly(districtBDb);
    }

    @Test
    void endToEndDbSchedulerToLoopbackSmtpEnforcesConfigUnclaimedAndPiiBlocking() throws Exception {
        Logger serviceLog = (Logger) LoggerFactory.getLogger(ScheduledReportEmailService.class);
        Logger workerLog = (Logger) LoggerFactory.getLogger(ScheduledReportEmailWorker.class);
        Logger senderLog = (Logger) LoggerFactory.getLogger(SmtpCommsSender.class);
        Logger wireLog = (Logger) LoggerFactory.getLogger(SmtpWireClient.class);

        ListAppender<ILoggingEvent> logCapture = new ListAppender<>();
        logCapture.start();
        serviceLog.addAppender(logCapture);
        workerLog.addAppender(logCapture);
        senderLog.addAppender(logCapture);
        wireLog.addAppender(logCapture);

        try (LoopbackSmtpServer smtp = new LoopbackSmtpServer()) {
            RoleService roles = new RoleService(new RoleRepository());
            BlockReportService reportService = new BlockReportService(roles);
            ScheduledReportEmailService scheduleService = new ScheduledReportEmailService(reportService, roles);

            // District A: valid count-only report schedule (due now).
            BlockReport validA = reportService.createReport(
                    dsA,
                    adminA,
                    new BlockReportService.CreateReportRequest(
                            "WA Enrollment Count",
                            null,
                            List.of(new ReportBlock("m1", ReportBlock.Kind.METRIC, "Students",
                                    "SELECT COUNT(*) AS student_count FROM reporting.students_v")),
                            true));
            var schedA = scheduleService.createSchedule(
                    dsA,
                    adminA,
                    validA.id(),
                    new ScheduledReportEmailService.CreateScheduleRequest("0 * * * *", List.of("district_admin")));
            JdbcClient.create(dsA)
                    .sql("UPDATE dbo.report_schedules SET next_run_at = ? WHERE id = ?")
                    .params(Timestamp.from(Instant.now().minusSeconds(60)), schedA.id())
                    .update();

            // District A: tampered PII report schedule (due now, must be blocked & deactivated before SMTP).
            BlockReport tampered = reportService.createReport(
                    dsA,
                    adminA,
                    new BlockReportService.CreateReportRequest(
                            "Tampered PII Report",
                            null,
                            List.of(new ReportBlock("m1", ReportBlock.Kind.METRIC, "Safe Initially",
                                    "SELECT COUNT(*) AS n FROM reporting.students_v")),
                            false));
            var tamperedSched = scheduleService.createSchedule(
                    dsA,
                    adminA,
                    tampered.id(),
                    new ScheduledReportEmailService.CreateScheduleRequest("0 * * * *", List.of("district_admin")));
            JdbcClient.create(dsA)
                    .sql("""
                            UPDATE dbo.custom_reports
                            SET blocks_json = N'[{"id":"m1","kind":"table","title":"Tampered","sql":"SELECT first_name FROM reporting.students_v"}]'
                            WHERE id = ?;
                            UPDATE dbo.report_schedules
                            SET next_run_at = ?
                            WHERE id = ?;""")
                    .params(tampered.id(), Timestamp.from(Instant.now().minusSeconds(60)), tamperedSched.id())
                    .update();

            // District B: valid count-only report schedule, but NO SMTP provider configured.
            BlockReport validB = reportService.createReport(
                    dsB,
                    adminB,
                    new BlockReportService.CreateReportRequest(
                            "WB Enrollment Count",
                            null,
                            List.of(new ReportBlock("m1", ReportBlock.Kind.METRIC, "Students",
                                    "SELECT COUNT(*) AS student_count FROM reporting.students_v")),
                            true));
            var schedB = scheduleService.createSchedule(
                    dsB,
                    adminB,
                    validB.id(),
                    new ScheduledReportEmailService.CreateScheduleRequest("0 * * * *", List.of("district_admin")));
            JdbcClient.create(dsB)
                    .sql("UPDATE dbo.report_schedules SET next_run_at = ? WHERE id = ?")
                    .params(Timestamp.from(Instant.now().minusSeconds(60)), schedB.id())
                    .update();

            new ApplicationContextRunner()
                    .withUserConfiguration(
                            WorkerSchedulerConfig.class,
                            RoleRepository.class,
                            RoleService.class,
                            BlockReportService.class,
                            ScheduledReportEmailService.class,
                            ScheduledReportSmtpConfiguration.class,
                            ScheduledReportEmailWorker.class,
                            TestInfrastructure.class)
                    .withPropertyValues(
                            "hydrogen.roles=worker",
                            "hydrogen.worker.scheduler.polling-interval-ms=200",
                            "hydrogen.worker.report-schedules.interval=PT10M",
                            "hydrogen.comms.smtp.allow-loopback-plaintext=true",
                            "hydrogen.comms.provider-secrets.kek=" + TEST_COMMS_KEK)
                    .run(ctx -> {
                        assertThat(ctx).hasNotFailed();
                        ScheduledReportEmailWorker worker = ctx.getBean(ScheduledReportEmailWorker.class);
                        assertThat(worker.activeSender()).isInstanceOf(SmtpCommsSender.class);

                        // Configure encrypted SMTP relay for District A ONLY (District B remains unconfigured).
                        CommsProviderConfigService cfgService = ctx.getBean(CommsProviderConfigService.class);
                        var saved = cfgService.saveSmtpConfig(
                                dsA,
                                tenantA.slug(),
                                adminA,
                                new SaveSmtpConfigCommand(
                                        true,
                                        "127.0.0.1",
                                        smtp.port(),
                                        "starttls",
                                        "report-mailer",
                                        "reports@wa.test",
                                        "Oakridge Public Schools",
                                        SMTP_SECRET_PASSWORD));
                        assertThat(saved.ok()).isTrue();

                        Scheduler scheduler = ctx.getBean(Scheduler.class);
                        @SuppressWarnings("unchecked")
                        OneTimeTask<DistrictTaskPayload> oneTime =
                                ctx.getBean("scheduledReportEmailOneTimeTask", OneTimeTask.class);

                        // 2. Unconfigured District B runs first: due schedule stays unclaimed and opens zero sockets.
                        String instanceB = ScheduledReportEmailWorker.instanceId(tenantB.slug(), "smtp-b");
                        scheduler.schedule(
                                oneTime.instance(instanceB, ScheduledReportEmailWorker.payload(tenantB.slug())),
                                Instant.now());

                        Awaitility.await()
                                .atMost(Duration.ofSeconds(15))
                                .until(() -> scheduledTaskCount(opsDs, instanceB) == 0);

                        assertThat(smtp.connectionCount()).isZero();
                        Timestamp lastRunB = JdbcClient.create(dsB)
                                .sql("SELECT last_run_at FROM dbo.report_schedules WHERE id = ?")
                                .param(schedB.id())
                                .query(Timestamp.class)
                                .optional()
                                .orElse(null);
                        assertThat(lastRunB).isNull();

                        // 1 & 3. Configured District A runs: valid report sent over SMTP, tampered PII report blocked.
                        String instanceA = ScheduledReportEmailWorker.instanceId(tenantA.slug(), "smtp-a");
                        scheduler.schedule(
                                oneTime.instance(instanceA, ScheduledReportEmailWorker.payload(tenantA.slug())),
                                Instant.now());

                        Awaitility.await()
                                .atMost(Duration.ofSeconds(15))
                                .until(() -> scheduledTaskCount(opsDs, instanceA) == 0 && smtp.captured().size() == 1);
                    });

            // Assert exactly one SMTP socket connection & RFC 5322 message (valid report only).
            assertThat(smtp.connectionCount()).isEqualTo(1);
            assertThat(smtp.captured()).hasSize(1);

            CapturedEmail sent = smtp.captured().getFirst();
            assertThat(sent.authLine()).startsWith("AUTH PLAIN ");
            assertThat(sent.mailFrom()).isEqualTo("MAIL FROM:<reports@wa.test>");
            assertThat(sent.rcptTo()).isEqualTo("RCPT TO:<" + ADMIN_EMAIL_A + ">");
            assertThat(sent.rawData())
                    .contains("Auto-Submitted: auto-generated")
                    .contains("Precedence: bulk")
                    .contains("Subject: Oakridge Public Schools - Scheduled report summary: WA Enrollment Count")
                    .contains("Oakridge Public Schools")
                    .contains("WA Enrollment Count")
                    .contains("12")
                    .doesNotContain("SecretFirstName")
                    .doesNotContain("DISTRICT-SMTP-A-1")
                    .doesNotContain("Tampered PII Report");

            // Assert anonymized delivery event recorded in dbo.comms_delivery_events (SHA-256 hash only).
            String expectedHash = CommsDeliveryEventService.sha256Hex(ADMIN_EMAIL_A);
            List<DeliveryEventRow> events = JdbcClient.create(dsA)
                    .sql("""
                            SELECT channel, provider_type, status, recipient_hash_sha256, error_summary
                            FROM dbo.comms_delivery_events
                            WHERE channel = N'email_report'
                            """)
                    .query((rs, n) -> new DeliveryEventRow(
                            rs.getString("channel"),
                            rs.getString("provider_type"),
                            rs.getString("status"),
                            rs.getString("recipient_hash_sha256"),
                            rs.getString("error_summary")))
                    .list();
            assertThat(events).hasSize(1);
            assertThat(events.getFirst().channel()).isEqualTo(CommsProviderModels.CHANNEL_EMAIL_REPORT);
            assertThat(events.getFirst().providerType()).isEqualTo(CommsProviderModels.EVENT_PROVIDER_SMTP);
            assertThat(events.getFirst().status()).isEqualTo(CommsProviderModels.STATUS_SENT);
            assertThat(events.getFirst().recipientHash()).isEqualTo(expectedHash);
            if (events.getFirst().errorSummary() != null) {
                assertThat(events.getFirst().errorSummary()).doesNotContain(ADMIN_EMAIL_A);
            }

            // Assert tampered PII report schedule was deactivated before opening any SMTP socket.
            Boolean tamperedActive = JdbcClient.create(dsA)
                    .sql("SELECT active FROM dbo.report_schedules WHERE id = ?")
                    .param(tamperedSched.id())
                    .query(Boolean.class)
                    .single();
            assertThat(tamperedActive).isFalse();

            // 4. Assert startup sender log & zero PII / secret leakage in Logback capture.
            assertThat(logCapture.list)
                    .anySatisfy(e -> assertThat(e.getFormattedMessage()).contains(SmtpCommsSender.class.getName()));
            for (ILoggingEvent event : logCapture.list) {
                String msg = event.getFormattedMessage();
                assertThat(msg)
                        .doesNotContain("confidential.admin")
                        .doesNotContain("@wa.test")
                        .doesNotContain("@wb.test")
                        .doesNotContain("SecretFirstName")
                        .doesNotContain("DISTRICT-SMTP-A-1")
                        .doesNotContain(SMTP_SECRET_PASSWORD);
            }
        } finally {
            serviceLog.detachAppender(logCapture);
            workerLog.detachAppender(logCapture);
            senderLog.detachAppender(logCapture);
            wireLog.detachAppender(logCapture);
        }
    }

    @Test
    void customReportEmailSenderBeanOverridesSmtpCommsSenderWithoutAmbiguity() {
        ReportEmailSender customSender = (CountOnlyReportEmail email) -> {};
        new ApplicationContextRunner()
                .withUserConfiguration(
                        WorkerSchedulerConfig.class,
                        RoleRepository.class,
                        RoleService.class,
                        BlockReportService.class,
                        ScheduledReportEmailService.class,
                        ScheduledReportSmtpConfiguration.class,
                        ScheduledReportEmailWorker.class,
                        TestInfrastructure.class)
                .withBean(ReportEmailSender.class, () -> customSender)
                .withPropertyValues(
                        "hydrogen.roles=worker",
                        "hydrogen.worker.scheduler.polling-interval-ms=60000",
                        "hydrogen.worker.report-schedules.interval=PT10M")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    ScheduledReportEmailWorker worker = ctx.getBean(ScheduledReportEmailWorker.class);
                    assertThat(worker.activeSender()).isSameAs(customSender);
                });
    }

    // ---- Helpers ----------------------------------------------------------------------------------------

    private record DeliveryEventRow(
            String channel,
            String providerType,
            String status,
            String recipientHash,
            String errorSummary) {}

    private record CapturedEmail(String authLine, String mailFrom, String rcptTo, String rawData) {}

    private static final class LoopbackSmtpServer implements AutoCloseable {
        private final ServerSocket server;
        private final AtomicInteger connections = new AtomicInteger();
        private final CopyOnWriteArrayList<CapturedEmail> captured = new CopyOnWriteArrayList<>();
        private final Thread acceptThread;
        private volatile boolean running = true;

        LoopbackSmtpServer() throws IOException {
            this.server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
            this.acceptThread = Thread.ofVirtual().start(() -> {
                while (running) {
                    try {
                        Socket socket = server.accept();
                        connections.incrementAndGet();
                        Thread.ofVirtual().start(() -> handle(socket));
                    } catch (IOException ignored) {
                        break;
                    }
                }
            });
        }

        int port() {
            return server.getLocalPort();
        }

        int connectionCount() {
            return connections.get();
        }

        List<CapturedEmail> captured() {
            return captured;
        }

        private void handle(Socket socket) {
            try (socket;
                    BufferedReader in = new BufferedReader(
                            new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                    BufferedWriter out = new BufferedWriter(
                            new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))) {
                sendLine(out, "220 loopback-smtp.test ESMTP");
                String authLine = null;
                String mailFrom = null;
                String rcptTo = null;
                String line;
                while ((line = in.readLine()) != null) {
                    if (line.startsWith("EHLO")) {
                        sendLine(out, "250-loopback-smtp.test");
                        sendLine(out, "250 AUTH PLAIN");
                    } else if (line.startsWith("AUTH PLAIN")) {
                        authLine = line;
                        sendLine(out, "235 2.7.0 Authentication successful");
                    } else if (line.startsWith("MAIL FROM:")) {
                        mailFrom = line;
                        sendLine(out, "250 2.1.0 OK");
                    } else if (line.startsWith("RCPT TO:")) {
                        rcptTo = line;
                        sendLine(out, "250 2.1.5 OK");
                    } else if ("DATA".equals(line)) {
                        sendLine(out, "354 End data with <CR><LF>.<CR><LF>");
                        StringBuilder data = new StringBuilder();
                        String bodyLine;
                        while ((bodyLine = in.readLine()) != null && !".".equals(bodyLine)) {
                            data.append(bodyLine).append('\n');
                        }
                        captured.add(new CapturedEmail(authLine, mailFrom, rcptTo, data.toString()));
                        sendLine(out, "250 2.0.0 Queued");
                    } else if ("QUIT".equals(line)) {
                        sendLine(out, "221 2.0.0 Bye");
                        break;
                    }
                }
            } catch (IOException ignored) {
                // Socket closed
            }
        }

        private static void sendLine(BufferedWriter out, String line) throws IOException {
            out.write(line);
            out.write("\r\n");
            out.flush();
        }

        @Override
        public void close() throws IOException {
            running = false;
            server.close();
            acceptThread.interrupt();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class TestInfrastructure {

        @Bean
        OpsDataSourceProvider opsDataSourceProvider() {
            return OpsDataSourceProvider.multi(opsDs);
        }

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            return new TenantPoolManager(8, 4);
        }

        @Bean
        TenantRegistry tenantRegistry() {
            List<TenantDescriptor> tenants = List.of(tenantA, tenantB);
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return tenants.stream().filter(t -> t.hostnames().contains(normalizedHost)).findFirst();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return tenants.stream().filter(t -> t.slug().equals(slug)).findFirst();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return tenants;
                }
            };
        }
    }

    private static int scheduledTaskCount(HikariDataSource ops, String instanceId) {
        return JdbcClient.create(ops)
                .sql("SELECT COUNT(*) FROM dbo.scheduled_tasks WHERE task_instance = ?")
                .param(instanceId)
                .query(Integer.class)
                .single();
    }

    private static long seedDistrict(
            HikariDataSource ds, String slug, String name, String adminEmail, int studentCount) {
        JdbcClient jdbc = JdbcClient.create(ds);
        long distId = jdbc.sql(
                        "INSERT INTO dbo.districts (slug, name) VALUES (?, ?); SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .params(slug, name)
                .query(Long.class)
                .single();
        long schoolId = jdbc.sql(
                        "INSERT INTO dbo.schools (district_id, name) VALUES (?, N'Main High'); SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .param(distId)
                .query(Long.class)
                .single();
        long yearId = jdbc.sql(
                        "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1); SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .query(Long.class)
                .single();
        long adminId = jdbc.sql(
                        "INSERT INTO dbo.users (email, display_name) VALUES (?, N'Admin'); SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .param(adminEmail)
                .query(Long.class)
                .single();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, NULL FROM dbo.roles WHERE role_key = N'district_admin'")
                .param(adminId)
                .update();

        for (int i = 1; i <= studentCount; i++) {
            long studentId = jdbc.sql("""
                            INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                            VALUES (?, ?, N'SecretFirstName', N'Student', N'10', N'active');
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT)""")
                    .params(schoolId, slug.toUpperCase() + "-" + i)
                    .query(Long.class)
                    .single();
            jdbc.sql("""
                            INSERT INTO dbo.enrollments
                                (student_id, school_id, school_year_id, start_date, is_primary, enrollment_role, fte)
                            VALUES (?, ?, ?, '2026-09-01', 1, N'home', 1.00)""")
                    .params(studentId, schoolId, yearId)
                    .update();
        }
        return adminId;
    }

    private static HikariDataSource pool(String dbName) {
        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);
        return ds;
    }

    private static TenantDescriptor descriptor(String slug, String displayName, String dbName) {
        return new TenantDescriptor(
                slug,
                displayName,
                Set.of(slug + ".test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }
}
