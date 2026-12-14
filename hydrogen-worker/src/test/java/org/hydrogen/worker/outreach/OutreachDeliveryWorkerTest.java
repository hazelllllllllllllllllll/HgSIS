package org.hydrogen.worker.outreach;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.outreach.BroadcastComposeRequest;
import org.hydrogen.domain.outreach.ContactOptOutService;
import org.hydrogen.domain.outreach.OutreachAccessService;
import org.hydrogen.domain.outreach.OutreachBroadcast;
import org.hydrogen.domain.outreach.OutreachBroadcastService;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.outreach.OutreachDelivery;
import org.hydrogen.domain.outreach.OutreachDomainConfig;
import org.hydrogen.domain.outreach.OutreachPriority;
import org.hydrogen.domain.outreach.OutreachSendRequest;
import org.hydrogen.domain.outreach.OutreachSendResult;
import org.hydrogen.domain.outreach.OutreachSettings;
import org.hydrogen.domain.outreach.VoiceCallProvider;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.spi.OutreachProvider;
import org.hydrogen.spi.OutreachProvider.DeliveryStatus;
import org.hydrogen.spi.OutreachProvider.OutreachMessage;
import org.hydrogen.spi.OutreachProvider.OutreachReceipt;
import org.hydrogen.worker.DistrictTaskPayload;
import org.hydrogen.worker.DistrictTaskRunner;
import org.hydrogen.worker.WorkerSchedulerConfig;
import org.hydrogen.worker.outreach.OutreachDeliveryWorker.DispatchBatchSummary;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Real SQL Server integration tests for {@link OutreachDeliveryWorker} and {@link OutreachWorkerConfig}:
 * proves physical decoupling from {@code hydrogen-voice-twilio}, {@link java.util.ServiceLoader} SPI discovery,
 * clean degradation when no {@link VoiceCallProvider} JAR is present, bounded retries, and mid-flight
 * compliance suppression.
 */
class OutreachDeliveryWorkerTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    private static final Instant DAYTIME =
            ZonedDateTime.of(2026, 9, 15, 11, 0, 0, 0, DETROIT).toInstant();
    private static final Instant QUIET_NIGHT =
            ZonedDateTime.of(2026, 9, 15, 23, 0, 0, 0, DETROIT).toInstant();

    public static final class ServiceLoadedVoiceStub implements VoiceCallProvider {
        static final List<OutreachSendRequest> CALLS = new CopyOnWriteArrayList<>();

        @Override
        public String providerId() {
            return "service-loaded-voice-stub";
        }

        @Override
        public OutreachSendResult placeCall(OutreachSendRequest request) {
            CALLS.add(request);
            return OutreachSendResult.success("sl-voice-" + request.deliveryId());
        }
    }

    public static final class ServiceLoadedSpiProviderStub implements OutreachProvider {
        @Override
        public String providerId() {
            return "spi-outreach-stub";
        }

        @Override
        public Set<Channel> channels() {
            return Set.of(Channel.VOICE, Channel.SMS, Channel.EMAIL);
        }

        @Override
        public OutreachReceipt send(OutreachMessage message) {
            return new OutreachReceipt("spi-" + message.channel().name().toLowerCase(), DeliveryStatus.SENT);
        }
    }

    private static String opsDb;
    private static String districtDb;
    private static HikariDataSource opsDs;
    private static HikariDataSource districtDs;
    private static TenantDescriptor district;

    private static long districtRowId;
    private static long schoolYearId;
    private static long schoolId;
    private static long adminUserId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        opsDb = SharedSqlServer.createDatabase("m5_outreach_wrk_ops");
        districtDb = SharedSqlServer.createDatabase("m5_outreach_wrk_dist");
        opsDs = pool(opsDb);
        districtDs = pool(districtDb);
        district = new TenantDescriptor(
                "outreach-wrk", "Outreach Worker District", Set.of("outreach-wrk.test"),
                SharedSqlServer.jdbcUrl(districtDb), null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateOps(opsDs);
        migrator.migrateDistrict(district, districtDs);

        long distId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'outreach-wrk', N'Outreach Worker District')");
        districtRowId = distId;
        long yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        schoolYearId = yearId;
        schoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Plymouth High')");
        adminUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'admin@wrk.test', N'Worker Admin')");
        execute("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                + "SELECT " + adminUserId + ", id, NULL FROM dbo.roles WHERE role_key = N'district_admin'");

        long studentId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'PLY-101', N'Aria', N'WorkerStudent', N'09', N'active')");
        execute("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status) "
                + "VALUES (" + studentId + ", " + schoolId + ", " + yearId + ", N'09', 1, N'home', 1.00, '2026-08-25', N'active')");
        long guardianId = insert("""
                INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_phone_kind)
                VALUES (N'Jordan', N'WorkerParent', N'jordan.worker@example.org', N'+17345550177', N'mobile')
                """);
        execute("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with) "
                + "VALUES (" + studentId + ", " + guardianId + ", N'Parent', 1, 1)");
    }

    @AfterAll
    static void cleanup() {
        if (districtDs != null) {
            districtDs.close();
        }
        if (opsDs != null) {
            opsDs.close();
        }
        SharedSqlServer.dropDatabaseQuietly(opsDb);
        SharedSqlServer.dropDatabaseQuietly(districtDb);
    }

    @Test
    void workerModuleHasZeroClasspathDependencyOnTwilioAndDegradesCleanlyWhenVoiceProviderIsAbsent() {
        assertThatThrownBy(() -> Class.forName("org.hydrogen.voice.twilio.OutreachDispatcher"))
                .isInstanceOf(ClassNotFoundException.class);

        OutreachComplianceGuard guard = guardAt(DAYTIME);
        OutreachBroadcastService broadcasts = broadcastService(guard);

        OutreachBroadcast created = broadcasts.createAndEnqueue(
                districtDs,
                adminUserId,
                new BroadcastComposeRequest(
                        schoolId, null, null, OutreachPriority.ROUTINE,
                        List.of(OutreachChannel.EMAIL, OutreachChannel.SMS, OutreachChannel.VOICE),
                        "Missing Voice JAR Test", "Email and SMS succeed while Voice degrades cleanly.", null))
                .value();

        // Empty parent-null classloader has zero META-INF/services entries for VoiceCallProvider.
        ClassLoader emptyServiceLoader = new URLClassLoader(new URL[0], null);
        OutreachDeliveryWorker worker = new OutreachDeliveryWorker(
                guard,
                req -> OutreachSendResult.success("mail-" + req.deliveryId()),
                req -> OutreachSendResult.success("sms-" + req.deliveryId()),
                null,
                List.of(),
                emptyServiceLoader,
                3,
                50);

        assertThat(worker.isVoiceProviderAvailable()).isFalse();
        DispatchBatchSummary summary = worker.dispatchPending(districtDs);
        assertThat(summary.sent()).isEqualTo(2);
        assertThat(summary.failed()).isEqualTo(1);
        assertThat(summary.broadcastsCompleted()).isGreaterThanOrEqualTo(1);

        List<OutreachDelivery> deliveries = broadcasts.listDeliveries(districtDs, adminUserId, created.id());
        assertThat(deliveries)
                .filteredOn(d -> d.channel() == OutreachChannel.VOICE)
                .singleElement()
                .satisfies(d -> {
                    assertThat(d.status()).isEqualTo("failed");
                    assertThat(d.errorCode()).isEqualTo(OutreachDeliveryWorker.ERROR_VOICE_PROVIDER_UNAVAILABLE);
                    assertThat(d.attemptCount()).isEqualTo(1);
                });
        assertThat(deliveries)
                .filteredOn(d -> d.channel() != OutreachChannel.VOICE)
                .extracting(OutreachDelivery::status)
                .containsOnly("sent");
        assertThat(broadcasts.findBroadcast(districtDs, adminUserId, created.id()).orElseThrow().status())
                .isEqualTo("completed");
    }

    @Test
    void discoversVoiceCallProviderAndOutreachProviderStrictlyViaServiceLoader(@TempDir Path tempDir)
            throws Exception {
        ServiceLoadedVoiceStub.CALLS.clear();
        Path servicesDir = tempDir.resolve("META-INF/services");
        Files.createDirectories(servicesDir);
        Files.writeString(
                servicesDir.resolve(VoiceCallProvider.class.getName()),
                ServiceLoadedVoiceStub.class.getName() + "\n",
                StandardCharsets.UTF_8);

        try (URLClassLoader loader = new URLClassLoader(
                new URL[] {tempDir.toUri().toURL()},
                OutreachDeliveryWorkerTest.class.getClassLoader())) {
            OutreachComplianceGuard guard = guardAt(DAYTIME);
            OutreachBroadcastService broadcasts = broadcastService(guard);

            OutreachBroadcast created = broadcasts.createAndEnqueue(
                    districtDs,
                    adminUserId,
                    new BroadcastComposeRequest(
                            schoolId, null, null, OutreachPriority.ROUTINE,
                            List.of(OutreachChannel.VOICE),
                            "ServiceLoader Voice Call", "Testing ServiceLoader voice SPI.", null))
                    .value();

            OutreachDeliveryWorker worker = OutreachDeliveryWorker.withServiceLoaderOnly(guard, loader, 3);
            assertThat(worker.isVoiceProviderAvailable()).isTrue();

            DispatchBatchSummary summary = worker.dispatchPending(districtDs);
            assertThat(summary.sent()).isEqualTo(1);
            assertThat(ServiceLoadedVoiceStub.CALLS).hasSize(1);

            OutreachDelivery voiceDelivery = broadcasts.listDeliveries(districtDs, adminUserId, created.id()).get(0);
            assertThat(voiceDelivery.status()).isEqualTo("sent");
            assertThat(voiceDelivery.providerMessageId()).startsWith("sl-voice-");
            assertThat(voiceDelivery.sentAt()).isNotNull();
        }

        // Also verify ServiceLoader discovery of org.hydrogen.spi.OutreachProvider!
        Path spiDir = tempDir.resolve("spi-root/META-INF/services");
        Files.createDirectories(spiDir);
        Files.writeString(
                spiDir.resolve(OutreachProvider.class.getName()),
                ServiceLoadedSpiProviderStub.class.getName() + "\n",
                StandardCharsets.UTF_8);
        try (URLClassLoader spiLoader = new URLClassLoader(
                new URL[] {tempDir.resolve("spi-root").toUri().toURL()},
                OutreachDeliveryWorkerTest.class.getClassLoader())) {
            OutreachComplianceGuard guard = guardAt(DAYTIME);
            OutreachBroadcastService broadcasts = broadcastService(guard);
            OutreachBroadcast created = broadcasts.createAndEnqueue(
                    districtDs,
                    adminUserId,
                    new BroadcastComposeRequest(
                            schoolId, null, null, OutreachPriority.ROUTINE,
                            List.of(OutreachChannel.SMS, OutreachChannel.VOICE),
                            "SPI OutreachProvider Test", "Testing hydrogen-spi OutreachProvider.", null))
                    .value();

            OutreachDeliveryWorker worker = OutreachDeliveryWorker.withServiceLoaderOnly(guard, spiLoader, 3);
            DispatchBatchSummary summary = worker.dispatchPending(districtDs);
            assertThat(summary.sent()).isEqualTo(2);
            assertThat(broadcasts.listDeliveries(districtDs, adminUserId, created.id()))
                    .extracting(OutreachDelivery::providerMessageId)
                    .containsExactlyInAnyOrder("spi-sms", "spi-voice");
        }
    }

    @Test
    void enforcesBoundedRetriesAndMidFlightEmergencySmsStopAndQuietHours() {
        OutreachComplianceGuard guard = guardAt(DAYTIME);
        OutreachBroadcastService broadcasts = broadcastService(guard);

        // 1) Bounded retries (maxAttempts = 3): fails retryably twice, then transitions to 'failed' on 3rd attempt.
        OutreachBroadcast retryBroadcast = broadcasts.createAndEnqueue(
                districtDs,
                adminUserId,
                new BroadcastComposeRequest(
                        schoolId, null, null, OutreachPriority.ROUTINE,
                        List.of(OutreachChannel.SMS),
                        "Bounded Retry Test", "Testing 3-attempt cap.", null))
                .value();

        AtomicInteger attempts = new AtomicInteger();
        OutreachDeliveryWorker failingWorker = new OutreachDeliveryWorker(
                guard,
                null,
                req -> {
                    attempts.incrementAndGet();
                    return OutreachSendResult.retryableFailure("gateway_timeout");
                },
                null,
                List.of(),
                null,
                3,
                50);

        assertThat(failingWorker.dispatchPending(districtDs).retried()).isEqualTo(1);
        assertThat(broadcasts.listDeliveries(districtDs, adminUserId, retryBroadcast.id()).get(0).status())
                .isEqualTo("queued");
        assertThat(failingWorker.dispatchPending(districtDs).retried()).isEqualTo(1);
        assertThat(failingWorker.dispatchPending(districtDs).failed()).isEqualTo(1);

        OutreachDelivery exhausted = broadcasts.listDeliveries(districtDs, adminUserId, retryBroadcast.id()).get(0);
        assertThat(attempts.get()).isEqualTo(3);
        assertThat(exhausted.attemptCount()).isEqualTo(3);
        assertThat(exhausted.status()).isEqualTo("failed");
        assertThat(exhausted.errorCode()).isEqualTo("gateway_timeout");

        // 2) Mid-flight STOP after an EMERGENCY broadcast was already queued:
        //    SMS must be suppressed with suppressed_carrier_stop (never calling SMS sender!), while Voice sends!
        OutreachBroadcast emergencyQueued = broadcasts.createAndEnqueue(
                districtDs,
                adminUserId,
                new BroadcastComposeRequest(
                        schoolId, null, null, OutreachPriority.EMERGENCY,
                        List.of(OutreachChannel.SMS, OutreachChannel.VOICE),
                        "Late STOP Emergency", "Testing mid-flight STOP.", null))
                .value();

        // Recipient texts STOP before worker drains queue!
        guard.optOutService().processInboundSmsKeyword(districtDs, "+17345550177", "STOP");
        AtomicInteger smsCalls = new AtomicInteger();
        OutreachDeliveryWorker emergencyWorker = new OutreachDeliveryWorker(
                guard,
                null,
                req -> {
                    smsCalls.incrementAndGet();
                    return OutreachSendResult.success("should-never-send");
                },
                req -> OutreachSendResult.success("voice-emergency-sent"),
                List.of(),
                null,
                3,
                50);

        DispatchBatchSummary emSummary = emergencyWorker.dispatchPending(districtDs);
        assertThat(smsCalls.get()).isZero();
        assertThat(emSummary.suppressed()).isEqualTo(1);
        assertThat(emSummary.sent()).isEqualTo(1);

        List<OutreachDelivery> emDeliveries = broadcasts.listDeliveries(districtDs, adminUserId, emergencyQueued.id());
        assertThat(emDeliveries)
                .filteredOn(d -> d.channel() == OutreachChannel.SMS)
                .singleElement()
                .satisfies(d -> {
                    assertThat(d.status()).isEqualTo("suppressed_opt_out");
                    assertThat(d.errorCode()).isEqualTo("suppressed_carrier_stop");
                });
        assertThat(emDeliveries)
                .filteredOn(d -> d.channel() == OutreachChannel.VOICE)
                .singleElement()
                .satisfies(d -> assertThat(d.status()).isEqualTo("sent"));

        // Re-subscribe SMS for clean state and test mid-flight quiet-hours suppression on non-emergency voice.
        guard.optOutService().processInboundSmsKeyword(districtDs, "+17345550177", "START");

        OutreachBroadcast queuedBeforeNight = broadcasts.createAndEnqueue(
                districtDs,
                adminUserId,
                new BroadcastComposeRequest(
                        schoolId, null, null, OutreachPriority.ROUTINE,
                        List.of(OutreachChannel.VOICE),
                        "Late Queue Drain", "Queued at 20:59, drained at 23:00.", null))
                .value();

        AtomicInteger nightVoiceCalls = new AtomicInteger();
        OutreachDeliveryWorker nightWorker = new OutreachDeliveryWorker(
                guardAt(QUIET_NIGHT),
                null,
                null,
                req -> {
                    nightVoiceCalls.incrementAndGet();
                    return OutreachSendResult.success("should-not-ring-at-night");
                },
                List.of(),
                null,
                3,
                50);
        assertThat(nightWorker.dispatchPending(districtDs).suppressed()).isEqualTo(1);
        assertThat(nightVoiceCalls.get()).isZero();
        assertThat(broadcasts.listDeliveries(districtDs, adminUserId, queuedBeforeNight.id()).get(0).status())
                .isEqualTo("suppressed_quiet_hours");
    }

    @Test
    void workerConfigRegistersTasksOnlyUnderWorkerRoleAndDispatchesBoundDistrict() {
        new ApplicationContextRunner()
                .withUserConfiguration(
                        TestWorkerWiring.class,
                        WorkerSchedulerConfig.class,
                        OutreachDomainConfig.class,
                        StudentScopeService.class,
                        OutreachWorkerConfig.class)
                .withPropertyValues("hydrogen.roles=web")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(OutreachDeliveryWorker.class));

        new ApplicationContextRunner()
                .withUserConfiguration(
                        TestWorkerWiring.class,
                        WorkerSchedulerConfig.class,
                        OutreachDomainConfig.class,
                        StudentScopeService.class,
                        OutreachWorkerConfig.class)
                .withPropertyValues(
                        "hydrogen.roles=worker",
                        "hydrogen.setup.enabled=true") // keeps live background polling thread off during unit context check
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(OutreachDeliveryWorker.class);
                    assertThat(ctx).hasBean("outreachDeliveryDispatchTask");
                    assertThat(ctx).hasBean("outreachDeliverySweepTask");

                    DistrictTaskRunner runner = ctx.getBean(DistrictTaskRunner.class);
                    OutreachDeliveryWorker worker = ctx.getBean(OutreachDeliveryWorker.class);
                    runner.runUnchecked(
                            new DistrictTaskPayload(district.slug(), "{}"),
                            p -> worker.dispatchPending(districtDs));
                });
    }

    // ---- M5-4 audit hardening: C1 lock + status guard, C2 QUEUED receipts, I7 per-row resilience ----------

    @Test
    void overlappingDispatchersNeverSendTheSameDeliveryTwice() throws Exception {
        OutreachComplianceGuard guard = guardAt(DAYTIME);
        long school = newSchool("Overlap Middle");
        for (int i = 1; i <= 3; i++) {
            newFamily(school, "OVL-" + i, "+1734555030" + i, "[]");
        }
        OutreachBroadcast created = enqueueSms(guard, school, "Overlap Test");

        ConcurrentLinkedQueue<Long> sentDeliveryIds = new ConcurrentLinkedQueue<>();
        List<String> firstRowSeenWhileSecondSends = new CopyOnWriteArrayList<>();
        CountDownLatch firstSendStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        OutreachDeliveryWorker worker = new OutreachDeliveryWorker(
                guard,
                null,
                req -> {
                    if (sentDeliveryIds.size() == 1) {
                        // Each row commits on its own: the first is already 'sent' to any other connection
                        // while this one is still being sent, not held back by the dispatcher's lock.
                        firstRowSeenWhileSecondSends.add(statusOf(sentDeliveryIds.peek()));
                    }
                    sentDeliveryIds.add(req.deliveryId());
                    firstSendStarted.countDown();
                    try {
                        release.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return OutreachSendResult.success("sms-" + req.deliveryId());
                },
                null,
                List.of(),
                null,
                3,
                50);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<DispatchBatchSummary> first = pool.submit(() -> worker.dispatchPending(districtDs));
            assertThat(firstSendStarted.await(30, TimeUnit.SECONDS)).isTrue();

            // A second sweep or one-time task arriving mid-batch must do nothing at all.
            assertThat(worker.dispatchPending(districtDs)).isEqualTo(DispatchBatchSummary.NOT_RUN);
            assertThat(sentDeliveryIds).hasSize(1);

            release.countDown();
            assertThat(first.get(60, TimeUnit.SECONDS).sent()).isEqualTo(3);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        assertThat(sentDeliveryIds).hasSize(3).doesNotHaveDuplicates();
        assertThat(firstRowSeenWhileSecondSends).containsExactly("sent");
        assertThat(worker.dispatchPending(districtDs).processed()).isZero();
        assertThat(sentDeliveryIds).hasSize(3);
        assertThat(broadcastService(guard).listDeliveries(districtDs, adminUserId, created.id()))
                .extracting(OutreachDelivery::status)
                .containsOnly("sent");
    }

    @Test
    void aDeliveryAnotherWriterAlreadyMovedIsNeverOverwrittenBackToSent() throws Exception {
        OutreachComplianceGuard guard = guardAt(DAYTIME);
        long school = newSchool("Guarded Middle");
        newFamily(school, "GRD-1", "+17345550311", "[]");
        OutreachBroadcast created = enqueueSms(guard, school, "Status Guard Test");

        OutreachDeliveryWorker worker = new OutreachDeliveryWorker(
                guard,
                null,
                req -> {
                    try {
                        // Someone else (for example a late STOP handler) settles the row mid-send.
                        execute("UPDATE dbo.outreach_deliveries SET status = N'suppressed_opt_out', "
                                + "error_code = N'raced_elsewhere' WHERE id = " + req.deliveryId());
                    } catch (SQLException e) {
                        throw new IllegalStateException(e);
                    }
                    return OutreachSendResult.success("sms-" + req.deliveryId());
                },
                null,
                List.of(),
                null,
                3,
                50);

        DispatchBatchSummary summary = worker.dispatchPending(districtDs);
        assertThat(summary.processed()).isEqualTo(1);
        assertThat(summary.sent()).isZero();
        OutreachDelivery row = broadcastService(guard).listDeliveries(districtDs, adminUserId, created.id()).get(0);
        assertThat(row.status()).isEqualTo("suppressed_opt_out");
        assertThat(row.errorCode()).isEqualTo("raced_elsewhere");
        assertThat(row.providerMessageId()).isNull();
    }

    @Test
    void aQueuedSpiReceiptIsAcceptedAndNeverRetriedAndAFailedReceiptIsFinal() {
        OutreachComplianceGuard guard = guardAt(DAYTIME);
        OutreachBroadcastService broadcasts = broadcastService(guard);

        long queuedSchool = newSchool("Queued Receipt Middle");
        newFamily(queuedSchool, "QRC-1", "+17345550321", "[]");
        OutreachBroadcast queuedBroadcast = enqueueSms(guard, queuedSchool, "Queued Receipt Test");
        AtomicInteger queuedCalls = new AtomicInteger();
        OutreachDeliveryWorker queuedWorker = spiWorker(guard, message -> {
            queuedCalls.incrementAndGet();
            return new OutreachReceipt("async-accepted-1", DeliveryStatus.QUEUED);
        });
        assertThat(queuedWorker.dispatchPending(districtDs).sent()).isEqualTo(1);
        assertThat(queuedWorker.dispatchPending(districtDs).processed()).isZero();
        assertThat(queuedCalls.get()).as("an accepted receipt is never sent twice").isEqualTo(1);
        OutreachDelivery accepted = broadcasts.listDeliveries(districtDs, adminUserId, queuedBroadcast.id()).get(0);
        assertThat(accepted.status()).isEqualTo("sent");
        assertThat(accepted.providerMessageId()).isEqualTo("async-accepted-1");
        assertThat(accepted.attemptCount()).isEqualTo(1);

        long failedSchool = newSchool("Failed Receipt Middle");
        newFamily(failedSchool, "FRC-1", "+17345550322", "[]");
        OutreachBroadcast failedBroadcast = enqueueSms(guard, failedSchool, "Failed Receipt Test");
        AtomicInteger failedCalls = new AtomicInteger();
        OutreachDeliveryWorker failedWorker = spiWorker(guard, message -> {
            failedCalls.incrementAndGet();
            return new OutreachReceipt(null, DeliveryStatus.FAILED);
        });
        assertThat(failedWorker.dispatchPending(districtDs).failed()).isEqualTo(1);
        assertThat(failedWorker.dispatchPending(districtDs).processed()).isZero();
        assertThat(failedCalls.get()).as("a failed receipt is final, not retried").isEqualTo(1);
        OutreachDelivery failed = broadcasts.listDeliveries(districtDs, adminUserId, failedBroadcast.id()).get(0);
        assertThat(failed.status()).isEqualTo("failed");
        assertThat(failed.errorCode()).isEqualTo("provider_reported_failure");
        assertThat(failed.attemptCount()).isEqualTo(1);
    }

    @Test
    void malformedLinkFlagsFailClosedAndNeverWedgeTheRestOfTheBatch() throws Exception {
        OutreachComplianceGuard guard = guardAt(DAYTIME);
        long school = newSchool("Malformed Middle");
        long[] bad = newFamily(school, "MAL-1", "+17345550331", "[]");
        newFamily(school, "MAL-2", "+17345550332", "[]");
        OutreachBroadcast created = enqueueSms(guard, school, "Malformed Flags Test");

        // Flags that are valid JSON but not an array of strings, written after the broadcast was queued.
        execute("UPDATE dbo.student_guardians SET flags_json = N'[{\"x\":1}]' WHERE id = " + bad[2]);

        List<String> texted = new CopyOnWriteArrayList<>();
        OutreachDeliveryWorker worker = smsWorker(guard, req -> {
            texted.add(req.destination());
            return OutreachSendResult.success("sms-" + req.deliveryId());
        });
        DispatchBatchSummary summary = worker.dispatchPending(districtDs);
        assertThat(summary.processed()).isEqualTo(2);
        assertThat(summary.sent()).isEqualTo(1);
        assertThat(summary.suppressed()).isEqualTo(1);
        assertThat(texted).containsExactly("+17345550332");

        List<OutreachDelivery> rows = broadcastService(guard).listDeliveries(districtDs, adminUserId, created.id());
        assertThat(rows).filteredOn(d -> "+17345550331".equals(d.destination())).singleElement().satisfies(d -> {
            assertThat(d.status()).isEqualTo("suppressed_opt_out");
            assertThat(d.errorCode()).isEqualTo(OutreachComplianceGuard.CODE_LINK_FLAGS_MALFORMED);
        });
    }

    @Test
    void aMissingGuardianLinkAndAnInactiveStudentAreSuppressedNotSent() throws Exception {
        OutreachComplianceGuard guard = guardAt(DAYTIME);
        long school = newSchool("Stale Link Middle");
        long[] unlinked = newFamily(school, "STL-1", "+17345550341", "[]");
        long[] withdrawn = newFamily(school, "STL-2", "+17345550342", "[]");
        newFamily(school, "STL-3", "+17345550343", "[]");
        OutreachBroadcast created = enqueueSms(guard, school, "Stale Link Test");

        execute("DELETE FROM dbo.student_guardians WHERE id = " + unlinked[2]);
        execute("UPDATE dbo.students SET status = N'withdrawn' WHERE id = " + withdrawn[0]);

        List<String> texted = new CopyOnWriteArrayList<>();
        DispatchBatchSummary summary = smsWorker(guard, req -> {
            texted.add(req.destination());
            return OutreachSendResult.success("sms-" + req.deliveryId());
        }).dispatchPending(districtDs);
        assertThat(summary.sent()).isEqualTo(1);
        assertThat(summary.suppressed()).isEqualTo(2);
        assertThat(texted).containsExactly("+17345550343");

        List<OutreachDelivery> rows = broadcastService(guard).listDeliveries(districtDs, adminUserId, created.id());
        assertThat(rows).filteredOn(d -> "+17345550341".equals(d.destination()))
                .extracting(OutreachDelivery::errorCode)
                .containsExactly(OutreachComplianceGuard.CODE_GUARDIAN_LINK_MISSING);
        assertThat(rows).filteredOn(d -> "+17345550342".equals(d.destination()))
                .extracting(OutreachDelivery::errorCode)
                .containsExactly(OutreachComplianceGuard.CODE_STUDENT_INACTIVE);
    }

    @Test
    void aRowThatThrowsIsQuarantinedAndTheRestOfTheBatchStillSends() {
        OutreachSettings settings = new OutreachSettings(
                Clock.fixed(DAYTIME, DETROIT), DETROIT, LocalTime.of(21, 0), LocalTime.of(7, 0));
        OutreachComplianceGuard throwingGuard = new OutreachComplianceGuard(new ContactOptOutService(), settings) {
            @Override
            public ComplianceDecision evaluate(
                    javax.sql.DataSource ds,
                    OutreachChannel channel,
                    String rawDestination,
                    OutreachPriority priority,
                    boolean linkChannelOptOut) {
                if ("+17345550351".equals(rawDestination)) {
                    throw new IllegalStateException("poison row");
                }
                return super.evaluate(ds, channel, rawDestination, priority, linkChannelOptOut);
            }
        };
        long school = newSchool("Poison Middle");
        newFamily(school, "PSN-1", "+17345550351", "[]");
        newFamily(school, "PSN-2", "+17345550352", "[]");
        OutreachBroadcast created = enqueueSms(throwingGuard, school, "Poison Row Test");

        List<String> texted = new CopyOnWriteArrayList<>();
        DispatchBatchSummary summary = smsWorker(throwingGuard, req -> {
            texted.add(req.destination());
            return OutreachSendResult.success("sms-" + req.deliveryId());
        }).dispatchPending(districtDs);
        assertThat(summary.sent()).isEqualTo(1);
        assertThat(summary.failed()).isEqualTo(1);
        assertThat(texted).containsExactly("+17345550352");

        List<OutreachDelivery> rows =
                broadcastService(throwingGuard).listDeliveries(districtDs, adminUserId, created.id());
        assertThat(rows).filteredOn(d -> "+17345550351".equals(d.destination()))
                .singleElement()
                .satisfies(d -> {
                    assertThat(d.status()).isEqualTo("failed");
                    assertThat(d.errorCode()).isEqualTo(OutreachDeliveryWorker.ERROR_DISPATCH_EXCEPTION);
                });
        assertThat(broadcastService(throwingGuard).findBroadcast(districtDs, adminUserId, created.id())
                .orElseThrow().status()).isEqualTo("completed");
    }

    private static String statusOf(long deliveryId) {
        try (Connection c = districtDs.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT status FROM dbo.outreach_deliveries WHERE id = ?")) {
            ps.setQueryTimeout(10);
            ps.setLong(1, deliveryId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : "absent";
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static OutreachBroadcast enqueueSms(OutreachComplianceGuard guard, long school, String title) {
        return broadcastService(guard).createAndEnqueue(
                        districtDs,
                        adminUserId,
                        new BroadcastComposeRequest(
                                school, null, null, OutreachPriority.ROUTINE,
                                List.of(OutreachChannel.SMS), title, "Hardening test message.", null))
                .value();
    }

    private static OutreachDeliveryWorker smsWorker(
            OutreachComplianceGuard guard, java.util.function.Function<OutreachSendRequest, OutreachSendResult> sms) {
        return new OutreachDeliveryWorker(guard, null, sms::apply, null, List.of(), null, 3, 50);
    }

    private static OutreachDeliveryWorker spiWorker(
            OutreachComplianceGuard guard, java.util.function.Function<OutreachMessage, OutreachReceipt> send) {
        OutreachProvider provider = new OutreachProvider() {
            @Override
            public String providerId() {
                return "hardening-spi";
            }

            @Override
            public Set<Channel> channels() {
                return Set.of(Channel.SMS);
            }

            @Override
            public OutreachReceipt send(OutreachMessage message) {
                return send.apply(message);
            }
        };
        return new OutreachDeliveryWorker(guard, null, null, null, List.of(provider), null, 3, 50);
    }

    /** A school of its own, so a test's audience never includes another test's families. */
    private static long newSchool(String name) {
        try {
            return insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtRowId + ", N'" + name + "')");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Returns {studentId, guardianId, studentGuardianId}. */
    private static long[] newFamily(long school, String sisId, String mobile, String flagsJson) {
        try {
            long student = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                    + "VALUES (" + school + ", N'" + sisId + "', N'Kid" + sisId + "', N'Family', N'07', N'active')");
            execute("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, "
                    + "enrollment_role, fte, start_date, status) VALUES (" + student + ", " + school + ", "
                    + schoolYearId + ", N'07', 1, N'home', 1.00, '2026-08-25', N'active')");
            long guardian = insert("INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_phone_kind) "
                    + "VALUES (N'Parent', N'" + sisId + "', N'" + sisId.toLowerCase() + "@example.org', N'" + mobile
                    + "', N'mobile')");
            long link = insert("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, "
                    + "educational_rights, lives_with, flags_json) VALUES (" + student + ", " + guardian
                    + ", N'Parent', 1, 1, N'" + flagsJson + "')");
            return new long[] {student, guardian, link};
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class TestWorkerWiring {
        @Bean
        OpsDataSourceProvider opsDataSourceProvider() {
            return OpsDataSourceProvider.multi(opsDs);
        }

        @Bean(destroyMethod = "close")
        TenantPoolManager tenantPoolManager() {
            return new TenantPoolManager(8, 2);
        }

        @Bean
        TenantRegistry tenantRegistry() {
            return new TenantRegistry() {
                @Override
                public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                    return district.hostnames().contains(normalizedHost) ? Optional.of(district) : Optional.empty();
                }

                @Override
                public Optional<TenantDescriptor> findBySlug(String slug) {
                    return district.slug().equals(slug) ? Optional.of(district) : Optional.empty();
                }

                @Override
                public List<TenantDescriptor> listActive() {
                    return List.of(district);
                }
            };
        }
    }

    private static OutreachComplianceGuard guardAt(Instant fixedInstant) {
        OutreachSettings settings = new OutreachSettings(
                Clock.fixed(fixedInstant, DETROIT),
                DETROIT,
                LocalTime.of(21, 0),
                LocalTime.of(7, 0));
        return new OutreachComplianceGuard(new ContactOptOutService(), settings);
    }

    private static OutreachBroadcastService broadcastService(OutreachComplianceGuard guard) {
        return new OutreachBroadcastService(new OutreachAccessService(new StudentScopeService()), guard);
    }

    private static HikariDataSource pool(String db) {
        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(db));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);
        return ds;
    }

    private static void execute(String sql) throws SQLException {
        try (Connection c = districtDs.getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static long insert(String sql) throws SQLException {
        try (Connection c = districtDs.getConnection();
                PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }
}
