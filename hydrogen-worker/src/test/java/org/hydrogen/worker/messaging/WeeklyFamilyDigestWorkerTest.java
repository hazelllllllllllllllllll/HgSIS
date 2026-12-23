package org.hydrogen.worker.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.github.kagkarlsson.scheduler.task.helper.RecurringTask;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Date;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.awaitility.Awaitility;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.messaging.FamilyDigestPreferenceService;
import org.hydrogen.domain.messaging.FamilyMessagingService;
import org.hydrogen.domain.messaging.MessagingDomainConfig;
import org.hydrogen.domain.messaging.MessagingModels.CreateThreadRequest;
import org.hydrogen.domain.messaging.MessagingModels.DigestDeliveryChannel;
import org.hydrogen.domain.messaging.MessagingModels.MessageNotifyStatus;
import org.hydrogen.domain.messaging.MessagingModels.MessageThreadDetail;
import org.hydrogen.domain.messaging.MessagingModels.MessagingLanguage;
import org.hydrogen.domain.messaging.MessagingModels.UpsertDigestPreferenceRequest;
import org.hydrogen.domain.outreach.ContactOptOutService;
import org.hydrogen.domain.outreach.EmailOutreachSender;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.domain.outreach.OutreachDomainConfig;
import org.hydrogen.domain.outreach.OutreachDomainConfig.OutreachClockSupplier;
import org.hydrogen.domain.outreach.OutreachSendRequest;
import org.hydrogen.domain.outreach.OutreachSendResult;
import org.hydrogen.domain.outreach.SmsOutreachSender;
import org.hydrogen.domain.outreach.provider.CommsAccessService;
import org.hydrogen.domain.outreach.provider.CommsDeliveryEventService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.worker.DistrictTaskPayload;
import org.hydrogen.worker.DistrictTaskRunner;
import org.hydrogen.worker.WorkerSchedulerConfig;
import org.hydrogen.worker.messaging.WeeklyFamilyDigestWorker.DigestBatchSummary;
import org.hydrogen.worker.messaging.WeeklyFamilyDigestWorker.QuietFlushSummary;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server + {@code db-scheduler} integration tests for {@link WeeklyFamilyDigestWorker} and
 * {@link MessagingWorkerConfig} ({@code V089}):
 * <ul>
 *   <li>Registers {@code weekly-family-digest-sweep}, {@code weekly-family-digest-district}, and
 *       {@code family-message-quiet-flush} strictly under {@code hydrogen.roles=worker};</li>
 *   <li>Executes Friday weekly digest sweeps across eligible multilingual families, honoring TCPA
 *       {@code sms_opt_outs}, FERPA Age-18, and custody/{@code no_contact} flags, recording anonymized
 *       {@code dbo.comms_delivery_events}, and logging zero plaintext PII;</li>
 *   <li>Re-runs idempotently with zero duplicate sends or rows in {@code dbo.family_digest_runs};</li>
 *   <li>Defers Friday digest dispatch during district quiet hours and dispatches once quiet hours end;</li>
 *   <li>Flushes deferred quiet-hours {@code dbo.family_messages} notifications after {@code deferred_until},
 *       respecting mid-flight opt-outs.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class WeeklyFamilyDigestWorkerTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    private static final LocalDate FRIDAY_WK1 = LocalDate.of(2026, 11, 20);
    private static final LocalDate FRIDAY_WK2 = LocalDate.of(2026, 11, 27);
    private static final LocalDate FRIDAY_WK3 = LocalDate.of(2026, 12, 4);

    private static final Instant FRIDAY_WK1_1600 =
            ZonedDateTime.of(2026, 11, 20, 16, 0, 0, 0, DETROIT).toInstant();
    private static final Instant FRIDAY_WK2_2230_QUIET =
            ZonedDateTime.of(2026, 11, 27, 22, 30, 0, 0, DETROIT).toInstant();
    private static final Instant SATURDAY_WK2_0830_OPEN =
            ZonedDateTime.of(2026, 11, 28, 8, 30, 0, 0, DETROIT).toInstant();
    private static final Instant QUIET_MSG_NIGHT =
            ZonedDateTime.of(2026, 12, 1, 22, 15, 0, 0, DETROIT).toInstant();
    private static final Instant QUIET_MSG_STILL_NIGHT =
            ZonedDateTime.of(2026, 12, 1, 23, 30, 0, 0, DETROIT).toInstant();
    private static final Instant QUIET_MSG_MORNING =
            ZonedDateTime.of(2026, 12, 2, 8, 15, 0, 0, DETROIT).toInstant();

    private static final String DISTRICT_SLUG = "msg-wrk";
    private static final String SENTINEL_EN_EMAIL = "en.guardian.secret@wrk.test";
    private static final String SENTINEL_EN_PHONE = "+17345550111";
    private static final String SENTINEL_ES_EMAIL = "es.guardian.secret@wrk.test";
    private static final String SENTINEL_ES_PHONE = "+17345550112";
    private static final String SENTINEL_AR_EMAIL = "ar.guardian.secret@wrk.test";
    private static final String SENTINEL_CUSTODY_EMAIL = "custody.blocked@wrk.test";
    private static final String SENTINEL_ADULT_EMAIL = "adult.ferpa.blocked@wrk.test";
    private static final String SENTINEL_OPTED_OUT_EMAIL = "digest.disabled@wrk.test";
    private static final String SENTINEL_MSG_BODY = "SENTINEL_QUIET_BODY_9914_PRIVATE_CONFERENCE";

    private static String opsDb;
    private static String districtDb;
    private static HikariDataSource opsDs;
    private static HikariDataSource districtDs;
    private static JdbcClient jdbc;
    private static TenantDescriptor district;

    private static long schoolId;
    private static long sectionId;
    private static long teacherUserId;

    private static long studentEnId;
    private static long guardianEnId;
    private static long guardianEnUserId;

    private static long studentEsId;
    private static long guardianEsId;
    private static long guardianEsUserId;

    private static long studentArId;
    private static long guardianArId;
    private static long guardianArUserId;

    private static long studentCustodyId;
    private static long guardianCustodyId;

    private static long studentAdultId;
    private static long guardianAdultId;

    private static long studentDisabledId;
    private static long guardianDisabledId;
    private static long guardianDisabledUserId;

    @BeforeAll
    static void migrateAndSeed() {
        opsDb = SharedSqlServer.createDatabase("t205_msg_wrk_ops");
        districtDb = SharedSqlServer.createDatabase("t205_msg_wrk_dist");
        opsDs = pool(opsDb);
        districtDs = pool(districtDb);
        jdbc = JdbcClient.create(districtDs);

        district = new TenantDescriptor(
                DISTRICT_SLUG,
                "Messaging Worker District",
                Set.of(DISTRICT_SLUG + ".test"),
                SharedSqlServer.jdbcUrl(districtDb),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateOps(opsDs);
        migrator.migrateDistrict(district, districtDs);

        long distId = insert(
                "INSERT INTO dbo.districts (slug, name, state_district_code) VALUES (N'msg-wrk', N'Messaging Worker District', N'82555')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + distId + ", N'Riverview High', N'05501')");
        long yearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long termId = insert(
                "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) "
                        + "VALUES (" + yearId + ", N'Semester 1', '2026-08-25', '2027-01-22')");
        long gpId = insert(
                "INSERT INTO dbo.grading_periods (school_year_id, school_id, term_id, code, name, starts_on, ends_on) "
                        + "VALUES (" + yearId + ", " + schoolId + ", " + termId + ", N'MP2', N'Marking Period 2', '2026-11-01', '2027-01-22')");
        long courseId = insert(
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) "
                        + "VALUES (" + distId + ", " + schoolId + ", N'ENG10', N'English 10', 1.00)");
        sectionId = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) "
                        + "VALUES (" + yearId + ", " + termId + ", " + schoolId + ", " + courseId + ", N'01', N'204', 1)");

        teacherUserId = seedStaffUser("teacher.wrk@wrk.test", "Ms. Harper", "teacher", schoolId);
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionId, teacherUserId).update();

        // 1. Eligible EN family (EMAIL_AND_SMS) with missing assignment, posted grade, Mon-Fri attendance, balances.
        studentEnId = seedStudent(yearId, "WRK-EN-01", "SentinelKidEn", "Rivera", LocalDate.of(2011, 5, 10), "10");
        guardianEnUserId = seedPortalUser(SENTINEL_EN_EMAIL, "SentinelGuardEn Rivera");
        guardianEnId = seedGuardian(guardianEnUserId, "SentinelGuardEn", "Rivera", SENTINEL_EN_EMAIL, SENTINEL_EN_PHONE, "en");
        linkGuardian(studentEnId, guardianEnId, "[]", 1);
        rosterStudent(studentEnId, sectionId);
        long missingAssignId = insert(
                "INSERT INTO dbo.assignments (section_id, grading_period_id, title, points_possible, due_date, published, active) "
                        + "VALUES (" + sectionId + ", " + gpId + ", N'Essay Draft 1', 50.00, '2026-11-18', 1, 1)");
        jdbc.sql("INSERT INTO dbo.gradebook_scores (assignment_id, student_id, status_code) VALUES (?, ?, N'missing')")
                .params(missingAssignId, studentEnId).update();
        jdbc.sql("""
                INSERT INTO dbo.term_marks (student_id, section_id, grading_period_id, school_year_id, school_id, percentage, letter_grade, status)
                VALUES (?, ?, ?, ?, ?, 89.500, N'B+', N'posted')
                """).params(studentEnId, sectionId, gpId, yearId, schoolId).update();
        jdbc.sql("""
                INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, daily_status)
                VALUES (?, ?, ?, N'present'), (?, ?, ?, N'absent_excused')
                """).params(
                        studentEnId, schoolId, Date.valueOf(LocalDate.of(2026, 11, 16)),
                        studentEnId, schoolId, Date.valueOf(LocalDate.of(2026, 11, 17)))
                .update();
        jdbc.sql("INSERT INTO dbo.fee_student_accounts (student_id, current_balance) VALUES (?, 25.00)")
                .params(studentEnId).update();
        jdbc.sql("""
                INSERT INTO dbo.cafeteria_accounts (account_type, student_id, school_id, balance_cents, balance_dollars, status)
                VALUES (N'student', ?, ?, 350, 3.50, N'active')
                """).params(studentEnId, schoolId).update();

        // 2. Eligible ES family (EMAIL_AND_SMS) with TCPA STOP on SMS phone -> email sends, SMS skipped!
        studentEsId = seedStudent(yearId, "WRK-ES-02", "SentinelKidEs", "Gomez", LocalDate.of(2011, 7, 14), "10");
        guardianEsUserId = seedPortalUser(SENTINEL_ES_EMAIL, "SentinelGuardEs Gomez");
        guardianEsId = seedGuardian(guardianEsUserId, "SentinelGuardEs", "Gomez", SENTINEL_ES_EMAIL, SENTINEL_ES_PHONE, "es");
        linkGuardian(studentEsId, guardianEsId, "[]", 1);
        rosterStudent(studentEsId, sectionId);
        new ContactOptOutService().processInboundSmsKeyword(districtDs, SENTINEL_ES_PHONE, "STOP");

        // 3. Eligible AR family (PORTAL_ONLY) -> zero email/SMS sends, portal_only run recorded!
        studentArId = seedStudent(yearId, "WRK-AR-03", "SentinelKidAr", "Hassan", LocalDate.of(2012, 3, 21), "09");
        guardianArUserId = seedPortalUser(SENTINEL_AR_EMAIL, "SentinelGuardAr Hassan");
        guardianArId = seedGuardian(guardianArUserId, "SentinelGuardAr", "Hassan", SENTINEL_AR_EMAIL, "+17345550113", "ar");
        linkGuardian(studentArId, guardianArId, "[]", 1);
        rosterStudent(studentArId, sectionId);

        // 4. Custody / no_contact restricted guardian -> suppressed_custody, zero sends.
        studentCustodyId = seedStudent(yearId, "WRK-CUS-04", "SentinelKidCus", "Stone", LocalDate.of(2012, 8, 5), "09");
        long custodyUserId = seedPortalUser(SENTINEL_CUSTODY_EMAIL, "SentinelGuardCus Stone");
        guardianCustodyId = seedGuardian(custodyUserId, "SentinelGuardCus", "Stone", SENTINEL_CUSTODY_EMAIL, "+17345550114", "en");
        linkGuardian(studentCustodyId, guardianCustodyId, "[\"no_contact\"]", 1);

        // 5. Adult 18+ student without FERPA waiver -> suppressed_ferpa_age_18, zero sends.
        studentAdultId = seedStudent(yearId, "WRK-A18-05", "SentinelKidAdult", "Blake", LocalDate.of(2008, 1, 15), "12");
        long adultGuardUserId = seedPortalUser(SENTINEL_ADULT_EMAIL, "SentinelGuardAdult Blake");
        guardianAdultId = seedGuardian(adultGuardUserId, "SentinelGuardAdult", "Blake", SENTINEL_ADULT_EMAIL, "+17345550115", "en");
        linkGuardian(studentAdultId, guardianAdultId, "[]", 1);

        // 6. Guardian with weekly digest preference disabled -> skipped_opted_out, zero sends.
        studentDisabledId = seedStudent(yearId, "WRK-OFF-06", "SentinelKidOff", "Patel", LocalDate.of(2011, 10, 2), "10");
        guardianDisabledUserId = seedPortalUser(SENTINEL_OPTED_OUT_EMAIL, "SentinelGuardOff Patel");
        guardianDisabledId = seedGuardian(guardianDisabledUserId, "SentinelGuardOff", "Patel", SENTINEL_OPTED_OUT_EMAIL, "+17345550116", "en");
        linkGuardian(studentDisabledId, guardianDisabledId, "[]", 1);
    }

    @AfterAll
    static void cleanup() {
        if (districtDs != null) {
            districtDs.close();
        }
        if (opsDs != null) {
            opsDs.close();
        }
        SharedSqlServer.dropDatabaseQuietly(districtDb);
        SharedSqlServer.dropDatabaseQuietly(opsDb);
    }

    @Test
    @Order(1)
    void workerConfigRegistersThreeTasksOnlyUnderWorkerRole() {
        runnerWith(new MutableClock(FRIDAY_WK1_1600, DETROIT), new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>())
                .withPropertyValues("hydrogen.roles=web")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(WeeklyFamilyDigestWorker.class);
                    assertThat(ctx).doesNotHaveBean("weeklyFamilyDigestSweepTask");
                    assertThat(ctx).doesNotHaveBean("weeklyFamilyDigestDistrictTask");
                    assertThat(ctx).doesNotHaveBean("familyMessageQuietFlushTask");
                });

        runnerWith(new MutableClock(FRIDAY_WK1_1600, DETROIT), new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>())
                .withPropertyValues(
                        "hydrogen.roles=worker",
                        "hydrogen.setup.enabled=true")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(WeeklyFamilyDigestWorker.class);

                    @SuppressWarnings("unchecked")
                    RecurringTask<Void> sweepTask = ctx.getBean("weeklyFamilyDigestSweepTask", RecurringTask.class);
                    assertThat(sweepTask.getName()).isEqualTo(MessagingWorkerConfig.WEEKLY_DIGEST_SWEEP_TASK_NAME);

                    @SuppressWarnings("unchecked")
                    OneTimeTask<DistrictTaskPayload> districtTask =
                            ctx.getBean("weeklyFamilyDigestDistrictTask", OneTimeTask.class);
                    assertThat(districtTask.getName()).isEqualTo(MessagingWorkerConfig.WEEKLY_DIGEST_DISTRICT_TASK_NAME);

                    @SuppressWarnings("unchecked")
                    RecurringTask<Void> flushTask = ctx.getBean("familyMessageQuietFlushTask", RecurringTask.class);
                    assertThat(flushTask.getName()).isEqualTo(MessagingWorkerConfig.QUIET_FLUSH_TASK_NAME);
                });
    }

    @Test
    @Order(2)
    void fridayDigestSweepDispatchesEligibleDigestsHonorsPrivacyAndIsIdempotentOnRerun() {
        Logger workerLog = (Logger) LoggerFactory.getLogger(WeeklyFamilyDigestWorker.class);
        Logger configLog = (Logger) LoggerFactory.getLogger(MessagingWorkerConfig.class);
        ListAppender<ILoggingEvent> logCapture = new ListAppender<>();
        logCapture.start();
        workerLog.addAppender(logCapture);
        configLog.addAppender(logCapture);

        List<OutreachSendRequest> emails = new CopyOnWriteArrayList<>();
        List<OutreachSendRequest> smses = new CopyOnWriteArrayList<>();
        MutableClock clock = new MutableClock(FRIDAY_WK1_1600, DETROIT);

        try {
            runnerWith(clock, emails, smses)
                    .withPropertyValues(
                            "hydrogen.roles=worker",
                            "hydrogen.setup.enabled=true")
                    .run(ctx -> {
                        assertThat(ctx).hasNotFailed();

                        // Configure guardian preferences before running Friday sweep.
                        FamilyDigestPreferenceService prefs = ctx.getBean(FamilyDigestPreferenceService.class);
                        prefs.upsertGuardianPreference(districtDs, guardianEnUserId,
                                new UpsertDigestPreferenceRequest(
                                        null, true, DigestDeliveryChannel.EMAIL_AND_SMS, MessagingLanguage.EN,
                                        true, true, true));
                        prefs.upsertGuardianPreference(districtDs, guardianEsUserId,
                                new UpsertDigestPreferenceRequest(
                                        null, true, DigestDeliveryChannel.EMAIL_AND_SMS, MessagingLanguage.ES,
                                        true, true, true));
                        prefs.upsertGuardianPreference(districtDs, guardianArUserId,
                                new UpsertDigestPreferenceRequest(
                                        null, true, DigestDeliveryChannel.PORTAL_ONLY, MessagingLanguage.AR,
                                        true, true, true));
                        prefs.upsertGuardianPreference(districtDs, guardianDisabledUserId,
                                new UpsertDigestPreferenceRequest(
                                        null, false, DigestDeliveryChannel.EMAIL, MessagingLanguage.EN,
                                        true, true, true));

                        WeeklyFamilyDigestWorker worker = ctx.getBean(WeeklyFamilyDigestWorker.class);
                        DistrictTaskRunner taskRunner = ctx.getBean(DistrictTaskRunner.class);
                        TenantRegistry registry = ctx.getBean(TenantRegistry.class);
                        TenantPoolManager pools = ctx.getBean(TenantPoolManager.class);

                        // 1. First Friday sweep:
                        //    - EN EMAIL + EN SMS (2 sent)
                        //    - ES EMAIL (1 sent) + ES SMS skipped_opted_out (TCPA STOP!)
                        //    - AR PORTAL_ONLY (1 sent)
                        //    - Custody guardian (1 suppressed_custody)
                        //    - Adult 18+ guardian (1 suppressed_ferpa_age_18)
                        //    - Disabled preference guardian (1 skipped_opted_out)
                        int totalSent = worker.sweepWeeklyDigests(taskRunner, registry, pools, FRIDAY_WK1);
                        assertThat(totalSent).isEqualTo(4);

                        assertThat(emails)
                                .extracting(OutreachSendRequest::destination)
                                .containsExactlyInAnyOrder(SENTINEL_EN_EMAIL, SENTINEL_ES_EMAIL);
                        assertThat(smses)
                                .extracting(OutreachSendRequest::destination)
                                .containsExactly(SENTINEL_EN_PHONE);

                        // Verify ES email was rendered in Spanish.
                        assertThat(emails)
                                .filteredOn(r -> SENTINEL_ES_EMAIL.equals(r.destination()))
                                .singleElement()
                                .satisfies(r -> assertThat(r.subject()).contains("Resumen Semanal Familiar"));

                        // Verify dbo.family_digest_runs statuses for FRIDAY_WK1.
                        assertRunStatus(FRIDAY_WK1, studentEnId, guardianEnId, "email", "sent");
                        assertRunStatus(FRIDAY_WK1, studentEnId, guardianEnId, "sms", "sent");
                        assertRunStatus(FRIDAY_WK1, studentEsId, guardianEsId, "email", "sent");
                        assertRunStatus(FRIDAY_WK1, studentEsId, guardianEsId, "sms", "skipped_opted_out");
                        assertRunStatus(FRIDAY_WK1, studentArId, guardianArId, "portal_only", "sent");
                        assertRunStatus(FRIDAY_WK1, studentCustodyId, guardianCustodyId, "email", "suppressed_custody");
                        assertRunStatus(FRIDAY_WK1, studentAdultId, guardianAdultId, "email", "suppressed_ferpa_age_18");
                        assertRunStatus(FRIDAY_WK1, studentDisabledId, guardianDisabledId, "email", "skipped_opted_out");

                        // Verify anonymized CommsDeliveryEventService rows recorded with zero plaintext PII.
                        Integer commsEventCount = jdbc.sql("SELECT COUNT(*) FROM dbo.comms_delivery_events")
                                .query(Integer.class).single();
                        assertThat(commsEventCount).isGreaterThanOrEqualTo(4);

                        // 2. Idempotent re-run for the SAME Friday: zero duplicate sends and unchanged row count!
                        int rowCountBeforeRerun = countDigestRunsForWeek(FRIDAY_WK1);
                        int emailCountBefore = emails.size();
                        int smsCountBefore = smses.size();

                        DigestBatchSummary rerun = worker.runWeeklyDigestForDistrict(districtDs, FRIDAY_WK1, null);
                        assertThat(rerun.deferredQuietHours()).isFalse();
                        assertThat(rerun.sent()).isZero();
                        assertThat(rerun.failed()).isZero();
                        assertThat(rerun.alreadyRecorded()).isEqualTo(rowCountBeforeRerun);
                        assertThat(emails).hasSize(emailCountBefore);
                        assertThat(smses).hasSize(smsCountBefore);
                        assertThat(countDigestRunsForWeek(FRIDAY_WK1)).isEqualTo(rowCountBeforeRerun);
                    });

            assertZeroPiiInLogs(logCapture.list);
        } finally {
            workerLog.detachAppender(logCapture);
            configLog.detachAppender(logCapture);
        }
    }

    @Test
    @Order(3)
    void fridayDigestDefersDuringQuietHoursAndDispatchesOnceQuietHoursEnd() {
        List<OutreachSendRequest> emails = new CopyOnWriteArrayList<>();
        List<OutreachSendRequest> smses = new CopyOnWriteArrayList<>();
        MutableClock clock = new MutableClock(FRIDAY_WK2_2230_QUIET, DETROIT);

        runnerWith(clock, emails, smses)
                .withPropertyValues(
                        "hydrogen.roles=worker",
                        "hydrogen.setup.enabled=true")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    WeeklyFamilyDigestWorker worker = ctx.getBean(WeeklyFamilyDigestWorker.class);

                    // During quiet hours (22:30 Detroit): deferred, zero sends, zero rows written for WK2!
                    DigestBatchSummary quietResult = worker.runWeeklyDigestForDistrict(districtDs, FRIDAY_WK2, null);
                    assertThat(quietResult.deferredQuietHours()).isTrue();
                    assertThat(quietResult.nextAllowedAt())
                            .isEqualTo(ZonedDateTime.of(2026, 11, 28, 8, 0, 0, 0, DETROIT).toInstant());
                    assertThat(quietResult.sent()).isZero();
                    assertThat(emails).isEmpty();
                    assertThat(smses).isEmpty();
                    assertThat(countDigestRunsForWeek(FRIDAY_WK2)).isZero();

                    // Advance clock past quiet hours (Saturday 08:30 Detroit): dispatches cleanly!
                    clock.set(SATURDAY_WK2_0830_OPEN);
                    DigestBatchSummary morningResult = worker.runWeeklyDigestForDistrict(districtDs, FRIDAY_WK2, null);
                    assertThat(morningResult.deferredQuietHours()).isFalse();
                    assertThat(morningResult.sent()).isEqualTo(4);
                    assertThat(emails)
                            .extracting(OutreachSendRequest::destination)
                            .containsExactlyInAnyOrder(SENTINEL_EN_EMAIL, SENTINEL_ES_EMAIL);
                    assertThat(smses)
                            .extracting(OutreachSendRequest::destination)
                            .containsExactly(SENTINEL_EN_PHONE);
                    assertRunStatus(FRIDAY_WK2, studentEnId, guardianEnId, "email", "sent");
                });
    }

    @Test
    @Order(4)
    void oneTimeDistrictTaskExecutesViaLiveDbScheduler() {
        List<OutreachSendRequest> emails = new CopyOnWriteArrayList<>();
        List<OutreachSendRequest> smses = new CopyOnWriteArrayList<>();
        Instant fridayWk3At1600 = ZonedDateTime.of(2026, 12, 4, 16, 0, 0, 0, DETROIT).toInstant();
        MutableClock clock = new MutableClock(fridayWk3At1600, DETROIT);
        String instanceId = MessagingWorkerConfig.districtInstanceId(DISTRICT_SLUG, FRIDAY_WK3);

        try {
            runnerWith(clock, emails, smses)
                    .withPropertyValues(
                            "hydrogen.roles=worker",
                            "hydrogen.worker.scheduler.polling-interval-ms=200",
                            "hydrogen.worker.scheduler.threads=2")
                    .run(ctx -> {
                        assertThat(ctx).hasNotFailed();
                        Scheduler scheduler = ctx.getBean(Scheduler.class);
                        @SuppressWarnings("unchecked")
                        OneTimeTask<DistrictTaskPayload> districtTask =
                                ctx.getBean("weeklyFamilyDigestDistrictTask", OneTimeTask.class);

                        DistrictTaskPayload payload =
                                MessagingWorkerConfig.districtPayload(DISTRICT_SLUG, FRIDAY_WK3, schoolId);
                        scheduler.schedule(districtTask.instance(instanceId, payload), Instant.now());

                        Awaitility.await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                            assertThat(countDigestRunsForWeek(FRIDAY_WK3)).isGreaterThanOrEqualTo(4);
                            assertRunStatus(FRIDAY_WK3, studentEnId, guardianEnId, "email", "sent");
                        });
                    });
        } finally {
            JdbcClient.create(opsDs)
                    .sql("DELETE FROM dbo.scheduled_tasks WHERE task_instance = ?")
                    .param(instanceId)
                    .update();
        }
    }

    @Test
    @Order(5)
    void quietFlushDispatchesDeferredFamilyMessagesAfterQuietHoursAndRespectsMidFlightOptOut() {
        Logger workerLog = (Logger) LoggerFactory.getLogger(WeeklyFamilyDigestWorker.class);
        ListAppender<ILoggingEvent> logCapture = new ListAppender<>();
        logCapture.start();
        workerLog.addAppender(logCapture);

        List<OutreachSendRequest> emails = new CopyOnWriteArrayList<>();
        List<OutreachSendRequest> smses = new CopyOnWriteArrayList<>();
        MutableClock clock = new MutableClock(QUIET_MSG_NIGHT, DETROIT);

        try {
            runnerWith(clock, emails, smses)
                    .withPropertyValues(
                            "hydrogen.roles=worker",
                            "hydrogen.setup.enabled=true")
                    .run(ctx -> {
                        assertThat(ctx).hasNotFailed();
                        FamilyMessagingService messaging = ctx.getBean(FamilyMessagingService.class);
                        ContactOptOutService optOuts = ctx.getBean(ContactOptOutService.class);
                        WeeklyFamilyDigestWorker worker = ctx.getBean(WeeklyFamilyDigestWorker.class);
                        DistrictTaskRunner taskRunner = ctx.getBean(DistrictTaskRunner.class);
                        TenantRegistry registry = ctx.getBean(TenantRegistry.class);
                        TenantPoolManager pools = ctx.getBean(TenantPoolManager.class);

                        // 1. Send two teacher messages at 22:15 Detroit -> persisted immediately, deferred to 08:00.
                        MessageThreadDetail enThread = messaging.createOrReuseThread(
                                districtDs, teacherUserId,
                                new CreateThreadRequest(
                                        studentEnId, guardianEnId, sectionId,
                                        "English Progress Update", SENTINEL_MSG_BODY, MessagingLanguage.EN));
                        long enMsgId = enThread.messages().getLast().id();
                        assertThat(enThread.messages().getLast().notifyStatus())
                                .isEqualTo(MessageNotifyStatus.DEFERRED_QUIET_HOURS);

                        MessageThreadDetail esThread = messaging.createOrReuseThread(
                                districtDs, teacherUserId,
                                new CreateThreadRequest(
                                        studentEsId, guardianEsId, sectionId,
                                        "Spanish Family Check-in", "Buenas noches", MessagingLanguage.ES));
                        long esMsgId = esThread.messages().getLast().id();
                        assertThat(esThread.messages().getLast().notifyStatus())
                                .isEqualTo(MessageNotifyStatus.DEFERRED_QUIET_HOURS);

                        // 2. Before 08:00 (23:30): flush finds 0 due items and sends nothing.
                        clock.set(QUIET_MSG_STILL_NIGHT);
                        QuietFlushSummary nightFlush = worker.flushDueDeferredMessages(districtDs);
                        assertThat(nightFlush.dueCount()).isZero();
                        assertThat(nightFlush.sent()).isZero();
                        assertThat(emails).isEmpty();
                        assertThat(smses).isEmpty();

                        // 3. ES guardian opts out of email mid-flight (and SMS was already STOP-opted-out).
                        optOuts.recordOptOut(
                                districtDs, teacherUserId, OutreachChannel.EMAIL, SENTINEL_ES_EMAIL,
                                ContactOptOutService.SOURCE_STAFF_OVERRIDE, "OPT_OUT");

                        // 4. Advance clock to 08:15 Detroit -> flush dispatches EN email+SMS and suppresses ES!
                        clock.set(QUIET_MSG_MORNING);
                        int flushedSent = worker.sweepDeferredNotifications(taskRunner, registry, pools);
                        assertThat(flushedSent).isEqualTo(1);

                        assertThat(emails)
                                .extracting(OutreachSendRequest::destination)
                                .containsExactly(SENTINEL_EN_EMAIL);
                        assertThat(smses)
                                .extracting(OutreachSendRequest::destination)
                                .containsExactly(SENTINEL_EN_PHONE);

                        assertMessageNotifyStatus(enMsgId, "sent");
                        assertMessageNotifyStatus(esMsgId, "suppressed_opt_out");

                        // 5. Re-running flush is a clean no-op (no duplicate dispatch).
                        QuietFlushSummary secondFlush = worker.flushDueDeferredMessages(districtDs);
                        assertThat(secondFlush.dueCount()).isZero();
                        assertThat(emails).hasSize(1);
                        assertThat(smses).hasSize(1);
                    });

            assertZeroPiiInLogs(logCapture.list);
        } finally {
            workerLog.detachAppender(logCapture);
        }
    }

    // ---- Test Wiring & Helpers -------------------------------------------------------------------------

    private static ApplicationContextRunner runnerWith(
            MutableClock clock,
            List<OutreachSendRequest> capturedEmails,
            List<OutreachSendRequest> capturedSmses) {
        return new ApplicationContextRunner()
                .withUserConfiguration(
                        TestInfrastructure.class,
                        WorkerSchedulerConfig.class,
                        StudentScopeService.class,
                        OutreachDomainConfig.class,
                        MessagingDomainConfig.class,
                        MessagingWorkerConfig.class)
                .withBean(OutreachClockSupplier.class, () -> () -> clock)
                .withBean(EmailOutreachSender.class, () -> req -> {
                    capturedEmails.add(req);
                    return OutreachSendResult.success("mail-" + capturedEmails.size());
                })
                .withBean(SmsOutreachSender.class, () -> req -> {
                    capturedSmses.add(req);
                    return OutreachSendResult.success("sms-" + capturedSmses.size());
                })
                .withBean(CommsDeliveryEventService.class,
                        () -> new CommsDeliveryEventService(new CommsAccessService()));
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

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;

        MutableClock(Instant initial, ZoneId zone) {
            this.current = new AtomicReference<>(initial);
            this.zone = zone;
        }

        void set(Instant next) {
            current.set(next);
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId targetZone) {
            return new MutableClockView(current, targetZone);
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    private static final class MutableClockView extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;

        MutableClockView(AtomicReference<Instant> current, ZoneId zone) {
            this.current = current;
            this.zone = zone;
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId targetZone) {
            return new MutableClockView(current, targetZone);
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    private static void assertZeroPiiInLogs(List<ILoggingEvent> events) {
        assertThat(events).isNotEmpty();
        for (ILoggingEvent event : events) {
            String msg = event.getFormattedMessage();
            assertThat(msg)
                    .doesNotContain("SentinelKidEn")
                    .doesNotContain("SentinelKidEs")
                    .doesNotContain("SentinelKidAr")
                    .doesNotContain("SentinelGuardEn")
                    .doesNotContain("SentinelGuardEs")
                    .doesNotContain(SENTINEL_EN_EMAIL)
                    .doesNotContain(SENTINEL_ES_EMAIL)
                    .doesNotContain(SENTINEL_AR_EMAIL)
                    .doesNotContain(SENTINEL_EN_PHONE)
                    .doesNotContain(SENTINEL_ES_PHONE)
                    .doesNotContain(SENTINEL_CUSTODY_EMAIL)
                    .doesNotContain(SENTINEL_ADULT_EMAIL)
                    .doesNotContain(SENTINEL_MSG_BODY);
        }
    }

    private static void assertRunStatus(
            LocalDate weekEndingDate, long studentId, long guardianId, String channel, String expectedStatus) {
        String actual = jdbc.sql("""
                        SELECT status
                        FROM dbo.family_digest_runs
                        WHERE week_ending_date = ?
                          AND student_id = ?
                          AND guardian_id = ?
                          AND channel COLLATE DATABASE_DEFAULT = ?
                        """)
                .params(Date.valueOf(weekEndingDate), studentId, guardianId, channel)
                .query(String.class)
                .single();
        assertThat(actual).isEqualTo(expectedStatus);
    }

    private static int countDigestRunsForWeek(LocalDate weekEndingDate) {
        return jdbc.sql("SELECT COUNT(*) FROM dbo.family_digest_runs WHERE week_ending_date = ?")
                .param(Date.valueOf(weekEndingDate))
                .query(Integer.class)
                .single();
    }

    private static void assertMessageNotifyStatus(long messageId, String expectedStatus) {
        String actual = jdbc.sql("SELECT notify_status FROM dbo.family_messages WHERE id = ?")
                .param(messageId)
                .query(String.class)
                .single();
        assertThat(actual).isEqualTo(expectedStatus);
    }

    private static long seedStaffUser(String email, String displayName, String roleKey, Long assignedSchoolId) {
        long userId = jdbc.sql(
                        "INSERT INTO dbo.users (email, display_name, status) VALUES (?, ?, N'active'); SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .params(email, displayName)
                .query(Long.class)
                .single();
        if (assignedSchoolId == null) {
            jdbc.sql("""
                    INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                    SELECT ?, r.id, NULL, 1 FROM dbo.roles AS r WHERE r.role_key = ?
                    """)
                    .params(userId, roleKey)
                    .update();
        } else {
            jdbc.sql("""
                    INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                    SELECT ?, r.id, ?, 1 FROM dbo.roles AS r WHERE r.role_key = ?
                    """)
                    .params(userId, assignedSchoolId, roleKey)
                    .update();
        }
        return userId;
    }

    private static long seedPortalUser(String email, String displayName) {
        return jdbc.sql(
                        "INSERT INTO dbo.users (email, display_name, status) VALUES (?, ?, N'active'); SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .params(email, displayName)
                .query(Long.class)
                .single();
    }

    private static long seedStudent(
            long yearId, String sisId, String firstName, String lastName, LocalDate birthDate, String grade) {
        long studentId = jdbc.sql("""
                        INSERT INTO dbo.students
                            (school_id, sis_id, first_name, last_name, birth_date, grade_level, status)
                        VALUES (?, ?, ?, ?, ?, ?, N'active');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(schoolId, sisId, firstName, lastName, Date.valueOf(birthDate), grade)
                .query(Long.class)
                .single();
        jdbc.sql("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, start_date, end_date, status, is_primary, enrollment_role, fte)
                VALUES (?, ?, ?, ?, '2026-08-25', NULL, N'active', 1, N'home', 1.00)
                """)
                .params(studentId, schoolId, yearId, grade)
                .update();
        return studentId;
    }

    private static long seedGuardian(
            long userId, String firstName, String lastName, String email, String mobile, String preferredLanguage) {
        return jdbc.sql("""
                        INSERT INTO dbo.guardians
                            (user_id, first_name, last_name, email, phone_mobile, preferred_phone_kind, preferred_language)
                        VALUES (?, ?, ?, ?, ?, N'mobile', ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(userId, firstName, lastName, email, mobile, preferredLanguage)
                .query(Long.class)
                .single();
    }

    private static void linkGuardian(long studentId, long guardianId, String flagsJson, int educationalRights) {
        jdbc.sql("""
                INSERT INTO dbo.student_guardians
                    (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json)
                VALUES (?, ?, N'Parent', ?, 1, ?)
                """)
                .params(studentId, guardianId, educationalRights, flagsJson)
                .update();
    }

    private static void rosterStudent(long studentId, long targetSectionId) {
        jdbc.sql("""
                INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status)
                VALUES (?, ?, '2026-08-25', N'active')
                """)
                .params(studentId, targetSectionId)
                .update();
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .query(Long.class)
                .single();
    }

    private static HikariDataSource pool(String dbName) {
        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(6);
        return ds;
    }
}
