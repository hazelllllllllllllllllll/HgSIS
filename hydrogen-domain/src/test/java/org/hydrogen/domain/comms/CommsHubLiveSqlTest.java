package org.hydrogen.domain.comms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.comms.CommsModels.CommsGroupDetail;
import org.hydrogen.domain.comms.CommsModels.CommsGroupView;
import org.hydrogen.domain.comms.CommsModels.CommsPostDetail;
import org.hydrogen.domain.comms.CommsModels.CreateGroupCommand;
import org.hydrogen.domain.comms.CommsModels.IssuedMagicToken;
import org.hydrogen.domain.comms.CommsModels.MagicLinkRespondView;
import org.hydrogen.domain.comms.CommsModels.NudgeResult;
import org.hydrogen.domain.comms.CommsModels.PostItemDraft;
import org.hydrogen.domain.comms.CommsModels.PostItemView;
import org.hydrogen.domain.comms.CommsModels.PublishPostCommand;
import org.hydrogen.domain.comms.CommsModels.PublishPostResult;
import org.hydrogen.domain.comms.CommsModels.ReachabilitySummary;
import org.hydrogen.domain.comms.CommsModels.SmartDigestBatchResult;
import org.hydrogen.domain.messaging.FamilyDigestPreferenceService;
import org.hydrogen.domain.messaging.FamilyMessagingService;
import org.hydrogen.domain.messaging.MessagingAccessService;
import org.hydrogen.domain.messaging.MessagingModels.CreateThreadRequest;
import org.hydrogen.domain.messaging.MessagingModels.MessageThreadDetail;
import org.hydrogen.domain.messaging.MessagingModels.MessagingLanguage;
import org.hydrogen.domain.outreach.ContactOptOutService;
import org.hydrogen.domain.outreach.OutreachAccessService;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.outreach.OutreachSettings;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.rostering.ParentSquareExportService;
import org.hydrogen.domain.rostering.RosteringModels.ExportBundleResult;
import org.hydrogen.domain.signage.TvSignageService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server end-to-end integration tests for the Unified Communications Hub ({@code V104}):
 * <ul>
 *   <li>V104 migration &amp; dual-seeded {@code comms.*} permissions;</li>
 *   <li>Custom communication groups, moderator assignment, and grade-level student bulk addition;</li>
 *   <li>Post publishing with fail-closed custody/{@code no_contact} guardian exclusion, unique SHA-256
 *       magic-link tokens, and 1-click Hallway TV Signage emergency takeover;</li>
 *   <li>Zero-login magic-link resolution ({@code read_at}), RSVP, poll vote, and atomic capacity-enforced
 *       volunteer slot claims rejecting overbooking;</li>
 *   <li>1-click Nudge Non-Responders and 12-hour nudge cooldown enforcement;</li>
 *   <li>Smart 6 PM Daily Digest idempotent batching and {@code THROW 52104} append-only immutability on
 *       {@code dbo.comms_daily_digest_runs};</li>
 *   <li>Contact Hygiene Reachability Radar reachable vs. unreachable student reporting;</li>
 *   <li>{@link ParentSquareExportService} 6-CSV crossover ZIP excluding {@code no_contact} guardians and
 *       logging {@code parentsquare_csv} to {@code dbo.rostering_export_runs};</li>
 *   <li>{@link FamilyMessagingService#postInboundSmsGuardianReply} routing verified guardian SMS replies
 *       (including {@code user_id IS NULL} guardians) into open teacher-family threads.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CommsHubLiveSqlTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    private static final Instant FIXED_DAYTIME = Instant.parse("2026-12-27T17:00:00Z");

    private static String dbName;
    private static DataSource ds;
    private static JdbcClient db;

    private static CommsGroupService groupService;
    private static CommsPostService postService;
    private static CommsResponseService responseService;
    private static CommsSmartDigestService digestService;
    private static CommsReachabilityService reachabilityService;
    private static TvSignageService tvSignageService;
    private static ParentSquareExportService parentSquareExportService;
    private static FamilyMessagingService messagingService;

    private static long districtId;
    private static long schoolId;
    private static long schoolYearId;
    private static long sectionId;

    private static long adminId;
    private static long coachId;
    private static long teacherId;

    private static long studentA;
    private static long studentB;
    private static long studentSmsOnly;
    private static long studentUnreachable;
    private static long studentCustodyOnly;

    private static long guardianA;
    private static long guardianB;
    private static long guardianNoContact;
    private static long guardianNoAccount;

    private static long soccerGroupId;
    private static long rsvpPostId;
    private static IssuedMagicToken rsvpTokenA;
    private static IssuedMagicToken rsvpTokenB;

    @BeforeAll
    static void setup() {
        dbName = SharedSqlServer.createDatabase("comms_hub_live");
        TenantDescriptor tenant = new TenantDescriptor(
                "comms-hub-test",
                "Maple Valley Public Schools",
                Set.of("comms-hub-test.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        db = JdbcClient.create(ds);

        StudentScopeService studentScope = new StudentScopeService();
        OutreachAccessService outreachAccess = new OutreachAccessService(studentScope);
        Clock fixedClock = Clock.fixed(FIXED_DAYTIME, DETROIT);
        OutreachSettings outreachSettings = new OutreachSettings(
                fixedClock, DETROIT, OutreachSettings.DEFAULT_QUIET_START, OutreachSettings.DEFAULT_QUIET_END);
        OutreachComplianceGuard complianceGuard = new OutreachComplianceGuard(
                new ContactOptOutService(outreachAccess), outreachSettings);

        tvSignageService = new TvSignageService(fixedClock);
        groupService = new CommsGroupService(outreachAccess);
        postService = new CommsPostService(outreachAccess, groupService, tvSignageService);
        responseService = new CommsResponseService(postService);
        digestService = new CommsSmartDigestService();
        reachabilityService = new CommsReachabilityService(outreachAccess);
        parentSquareExportService = new ParentSquareExportService();

        MessagingAccessService msgAccess = new MessagingAccessService(
                studentScope, complianceGuard, new PortalAccessService());
        FamilyDigestPreferenceService digestPrefs = new FamilyDigestPreferenceService(msgAccess);
        messagingService = new FamilyMessagingService(msgAccess, digestPrefs, complianceGuard);

        districtId = insert(
                "INSERT INTO dbo.districts (slug, name, state_district_code) VALUES (N'comms-hub-test', N'Maple Valley Public Schools', N'82910')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Maple Valley High School', N'09104')");
        schoolYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-2027', '2026-08-25', '2027-06-12', 1)");
        long termId = insert(
                "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) "
                        + "VALUES (" + schoolYearId + ", N'Semester 1', '2026-08-25', '2027-01-22')");

        adminId = seedStaffUser("admin@comms-hub.test", "Jordan Admin", "district_admin", null);
        coachId = seedStaffUser("coach@comms-hub.test", "Alex Coach", "teacher", schoolId);
        teacherId = seedStaffUser("teacher@comms-hub.test", "Ms. Rivera", "teacher", schoolId);

        long courseId = insert(
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                        + districtId + ", " + schoolId + ", N'SCI101', N'Biology I', 1.00)");
        sectionId = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) VALUES ("
                        + schoolYearId + ", " + termId + ", " + schoolId + ", " + courseId + ", N'01', N'204', 1)");
        db.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionId, teacherId)
                .update();

        // Grade 10 students (for group bulk-add & post audience tests)
        studentA = seedStudent("CH-1001", "Ava", "Torres", LocalDate.of(2011, 5, 14), "10");
        studentB = seedStudent("CH-1002", "Liam", "Brooks", LocalDate.of(2011, 8, 22), "10");

        // Grade 11 student with SMS-only guardian having user_id = NULL (zero-account reply-by-SMS test)
        studentSmsOnly = seedStudent("CH-1003", "Jordan", "Kim", LocalDate.of(2010, 11, 3), "11");
        db.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentSmsOnly, sectionId)
                .update();

        // Grade 09 unreachable students (1 with no guardian, 1 with only a no_contact guardian)
        studentUnreachable = seedStudent("CH-1004", "Nora", "Diaz", LocalDate.of(2012, 3, 19), "09");
        studentCustodyOnly = seedStudent("CH-1005", "Owen", "Park", LocalDate.of(2012, 7, 9), "09");

        long guardianAUser = seedPortalUser("elena.torres@family.test", "Elena Torres");
        long guardianBUser = seedPortalUser("marcus.brooks@family.test", "Marcus Brooks");
        long guardianNoContactUser = seedPortalUser("restricted.parent@family.test", "Restricted Guardian");

        guardianA = seedGuardian(guardianAUser, "Elena", "Torres", "elena.torres@family.test", "+17345550101", "en");
        guardianB = seedGuardian(guardianBUser, "Marcus", "Brooks", "marcus.brooks@family.test", "+17345550102", "en");
        guardianNoContact = seedGuardian(
                guardianNoContactUser, "Restricted", "Guardian", "restricted.parent@family.test", "+17345550103", "en");
        guardianNoAccount = seedGuardian(
                null, "Grace", "Kim", null, "+17345550912", "en");

        linkGuardian(studentA, guardianA, "[]", 1);
        linkGuardian(studentA, guardianNoContact, "[\"no_contact\"]", 1);
        linkGuardian(studentB, guardianB, "[]", 1);
        linkGuardian(studentSmsOnly, guardianNoAccount, "[]", 1);
        linkGuardian(studentCustodyOnly, guardianNoContact, "[\"no_contact\"]", 1);
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    @Order(1)
    void v104MigrationAppliesCleanlyAndDualSeedsCommsPermissions() {
        List<String> seededPerms = db.sql("""
                        SELECT permission_key
                        FROM dbo.permissions
                        WHERE permission_key IN (
                            N'comms.post', N'comms.hub_manage', N'comms.groups_manage', N'comms.urgent_override'
                        )
                        ORDER BY sort_order ASC
                        """)
                .query(String.class)
                .list();
        assertThat(seededPerms).containsExactly(
                CommsModels.PERM_COMMS_POST,
                CommsModels.PERM_COMMS_MANAGE,
                CommsModels.PERM_COMMS_GROUPS_MANAGE,
                CommsModels.PERM_COMMS_URGENT_OVERRIDE);

        List<String> districtAdminComms = db.sql("""
                        SELECT rp.permission_key
                        FROM dbo.role_permissions rp
                        JOIN dbo.roles r ON r.id = rp.role_id
                        WHERE r.role_key = N'district_admin'
                          AND rp.permission_key IN (
                              N'comms.post', N'comms.hub_manage', N'comms.groups_manage', N'comms.urgent_override'
                          )
                        """)
                .query(String.class)
                .list();
        assertThat(districtAdminComms).containsExactlyInAnyOrder(
                CommsModels.PERM_COMMS_POST,
                CommsModels.PERM_COMMS_MANAGE,
                CommsModels.PERM_COMMS_GROUPS_MANAGE,
                CommsModels.PERM_COMMS_URGENT_OVERRIDE);

        List<String> teacherComms = db.sql("""
                        SELECT rp.permission_key
                        FROM dbo.role_permissions rp
                        JOIN dbo.roles r ON r.id = rp.role_id
                        WHERE r.role_key = N'teacher'
                          AND rp.permission_key LIKE N'comms.%'
                        """)
                .query(String.class)
                .list();
        assertThat(teacherComms)
                .contains(CommsModels.PERM_COMMS_POST)
                .doesNotContain(CommsModels.PERM_COMMS_URGENT_OVERRIDE);
    }

    @Test
    @Order(2)
    void customGroupCreationModeratorAssignmentAndGradeLevelBulkAddition() {
        CommsGroupView created = groupService.createGroup(
                ds,
                adminId,
                new CreateGroupCommand(schoolId, "Varsity Soccer", "athletics", "Match & practice alerts", true));
        soccerGroupId = created.id();

        assertThat(created.slug()).isEqualTo("varsity-soccer");
        assertThat(created.groupType()).isEqualTo("athletics");
        assertThat(created.schoolId()).isEqualTo(schoolId);
        assertThat(created.moderatorCount()).isEqualTo(1);

        groupService.addMember(ds, adminId, soccerGroupId, "staff", coachId, "moderator");
        assertThat(groupService.isGroupModerator(ds, soccerGroupId, coachId)).isTrue();
        assertThat(groupService.canPostToGroup(ds, coachId, soccerGroupId)).isTrue();

        int added = groupService.addStudentsByGrade(ds, adminId, soccerGroupId, schoolId, "10");
        assertThat(added).isEqualTo(2);

        CommsGroupDetail detail = groupService.getGroupDetail(ds, coachId, soccerGroupId).orElseThrow();
        assertThat(detail.group().moderatorCount()).isEqualTo(2);
        assertThat(detail.group().memberCount()).isEqualTo(4);
        assertThat(detail.members())
                .filteredOn(m -> "student".equals(m.memberKind()))
                .extracting(m -> m.studentId())
                .containsExactlyInAnyOrder(studentA, studentB);
    }

    @Test
    @Order(3)
    void postPublishExcludesNoContactGuardianIssuesUniqueSha256TokensAndTriggersTvTakeover() {
        PublishPostResult result = postService.publishPost(
                ds,
                adminId,
                new PublishPostCommand(
                        schoolId,
                        "urgent",
                        "Weather Delay — Soccer Practice Indoors",
                        "Lightning detected near North Field. Varsity Soccer players report to Main Gym.",
                        "group",
                        null,
                        null,
                        soccerGroupId,
                        "urgent_override",
                        Set.of("portal", "email", "sms"),
                        true,
                        true,
                        null,
                        null,
                        null,
                        null,
                        List.of()));

        assertThat(result.recipientCount()).isEqualTo(2);
        assertThat(result.excludedRestrictedGuardians()).isEqualTo(1);
        assertThat(result.tvAlertId()).isNotNull();
        assertThat(tvSignageService.getActiveEmergency(ds, schoolId))
                .isPresent()
                .get()
                .satisfies(ov -> {
                    assertThat(ov.id()).isEqualTo(result.tvAlertId());
                    assertThat(ov.active()).isTrue();
                });

        assertThat(result.issuedTokens()).hasSize(2);
        assertThat(result.issuedTokens())
                .extracting(IssuedMagicToken::guardianId)
                .containsExactlyInAnyOrder(guardianA, guardianB)
                .doesNotContain(guardianNoContact);
        assertThat(result.issuedTokens())
                .extracting(IssuedMagicToken::rawToken)
                .doesNotHaveDuplicates();

        for (IssuedMagicToken tok : result.issuedTokens()) {
            String storedHash = db.sql("SELECT magic_token_hash FROM dbo.comms_post_recipients WHERE id = ?")
                    .param(tok.recipientId())
                    .query(String.class)
                    .single();
            assertThat(storedHash)
                    .hasSize(64)
                    .isEqualTo(CommsPostService.sha256Hex(tok.rawToken()))
                    .isNotEqualTo(tok.rawToken());
        }

        // Clear TV emergency override after verifying takeover succeeded
        tvSignageService.clearEmergency(ds, adminId, result.tvAlertId());
    }

    @Test
    @Order(4)
    void magicLinkMarksReadAcceptsRsvpPollAndAtomicVolunteerSlotAndRejectsOverbooking() {
        // 1. RSVP post
        PublishPostResult rsvpRes = postService.publishPost(
                ds,
                adminId,
                new PublishPostCommand(
                        schoolId,
                        "rsvp",
                        "Fall Soccer Banquet RSVP",
                        "Please let us know if your family can attend the end-of-season banquet.",
                        "group",
                        null,
                        null,
                        soccerGroupId,
                        "instant",
                        Set.of("portal", "email"),
                        false,
                        false,
                        null,
                        FIXED_DAYTIME.plusSeconds(7 * 86400L),
                        "Main Gymnasium",
                        FIXED_DAYTIME.plusSeconds(5 * 86400L),
                        List.of()));
        rsvpPostId = rsvpRes.postId();
        rsvpTokenA = findToken(rsvpRes.issuedTokens(), guardianA);
        rsvpTokenB = findToken(rsvpRes.issuedTokens(), guardianB);

        MagicLinkRespondView resolvedRsvp = responseService.resolveMagicToken(ds, rsvpTokenA.rawToken()).orElseThrow();
        assertThat(resolvedRsvp.expired()).isFalse();
        assertThat(resolvedRsvp.postId()).isEqualTo(rsvpPostId);

        Object readAt = db.sql("SELECT read_at FROM dbo.comms_post_recipients WHERE id = ?")
                .param(rsvpTokenA.recipientId())
                .query(Object.class)
                .single();
        assertThat(readAt).isNotNull();

        responseService.submitRsvp(ds, rsvpTokenA.recipientId(), "attending", "Bringing folding chairs", "magic_link");
        CommsPostDetail rsvpDetail = postService.getPostDetail(ds, adminId, rsvpPostId).orElseThrow();
        assertThat(rsvpDetail.summary().rsvpAttendingCount()).isEqualTo(1);
        assertThat(rsvpDetail.summary().responseCount()).isEqualTo(1);

        // 2. Poll post
        PublishPostResult pollRes = postService.publishPost(
                ds,
                adminId,
                new PublishPostCommand(
                        schoolId,
                        "poll",
                        "Preferred Team Dinner Night",
                        "Vote for the evening that works best for your family.",
                        "group",
                        null,
                        null,
                        soccerGroupId,
                        "instant",
                        Set.of("portal", "email"),
                        false,
                        false,
                        null,
                        null,
                        null,
                        null,
                        List.of(
                                new PostItemDraft("poll_option", "Wednesday Evening", null, 500),
                                new PostItemDraft("poll_option", "Thursday Evening", null, 500))));
        List<PostItemView> pollItems = postService.loadItemsForPost(ds, pollRes.postId());
        assertThat(pollItems).hasSize(2);
        IssuedMagicToken pollTokenA = findToken(pollRes.issuedTokens(), guardianA);
        assertThat(responseService.resolveMagicToken(ds, pollTokenA.rawToken())).isPresent();
        responseService.submitPollVote(ds, pollTokenA.recipientId(), pollItems.getFirst().id(), "magic_link");
        assertThat(postService.loadItemsForPost(ds, pollRes.postId()).getFirst().quantityClaimed()).isEqualTo(1);

        // 3. Volunteer sign-up post with 1-slot capacity: first claim succeeds, second claim rejected!
        PublishPostResult signupRes = postService.publishPost(
                ds,
                adminId,
                new PublishPostCommand(
                        schoolId,
                        "signup",
                        "Home Game Concession Lead",
                        "We need one family lead to open the concession stand at 5:30 PM.",
                        "group",
                        null,
                        null,
                        soccerGroupId,
                        "instant",
                        Set.of("portal", "email"),
                        false,
                        false,
                        null,
                        null,
                        null,
                        null,
                        List.of(new PostItemDraft("volunteer_slot", "Concession Stand Lead", "5:30–7:30 PM", 1))));
        PostItemView slot = postService.loadItemsForPost(ds, signupRes.postId()).getFirst();
        IssuedMagicToken signupTokenA = findToken(signupRes.issuedTokens(), guardianA);
        IssuedMagicToken signupTokenB = findToken(signupRes.issuedTokens(), guardianB);

        responseService.claimSignupItem(ds, signupTokenA.recipientId(), slot.id(), 1, "I can open!", "magic_link");
        PostItemView afterFirstClaim = postService.loadItemsForPost(ds, signupRes.postId()).getFirst();
        assertThat(afterFirstClaim.quantityClaimed()).isEqualTo(1);
        assertThat(afterFirstClaim.isFull()).isTrue();
        assertThat(afterFirstClaim.remaining()).isZero();

        assertThatThrownBy(() -> responseService.claimSignupItem(
                ds, signupTokenB.recipientId(), slot.id(), 1, "Overbook attempt", "magic_link"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("full");

        assertThat(postService.loadItemsForPost(ds, signupRes.postId()).getFirst().quantityClaimed()).isEqualTo(1);
    }

    @Test
    @Order(5)
    void nudgeNonRespondersNudgesOnlyUnrespondedAndEnforcesTwelveHourCooldown() {
        NudgeResult first = postService.nudgeNonResponders(ds, adminId, rsvpPostId);
        assertThat(first.nudgedCount()).isEqualTo(1);
        assertThat(first.alreadyRespondedCount()).isEqualTo(1);
        assertThat(first.skippedCooldownCount()).isZero();

        java.sql.Timestamp nudgedA = db.sql("SELECT nudged_at FROM dbo.comms_post_recipients WHERE id = ?")
                .param(rsvpTokenA.recipientId())
                .query(java.sql.Timestamp.class)
                .optional()
                .orElse(null);
        java.sql.Timestamp nudgedB = db.sql("SELECT nudged_at FROM dbo.comms_post_recipients WHERE id = ?")
                .param(rsvpTokenB.recipientId())
                .query(java.sql.Timestamp.class)
                .optional()
                .orElse(null);
        assertThat(nudgedA).isNull();
        assertThat(nudgedB).isNotNull();

        NudgeResult second = postService.nudgeNonResponders(ds, adminId, rsvpPostId);
        assertThat(second.nudgedCount()).isZero();
        assertThat(second.skippedCooldownCount()).isEqualTo(1);
        assertThat(second.alreadyRespondedCount()).isEqualTo(1);
    }

    @Test
    @Order(6)
    void smartDailyDigestBundlesIdempotentlyAndDigestRunsTableRejectsUpdateAndDelete() {
        postService.publishPost(
                ds,
                adminId,
                new PublishPostCommand(
                        schoolId, "announcement", "Weekly Athletic Update #1",
                        "Uniform turn-in begins next Monday.", "group", null, null, soccerGroupId,
                        "smart_digest", Set.of("portal", "email"), false, false, null, null, null, null, List.of()));
        postService.publishPost(
                ds,
                adminId,
                new PublishPostCommand(
                        schoolId, "announcement", "Weekly Athletic Update #2",
                        "Team photos are ready in the front foyer.", "group", null, null, soccerGroupId,
                        "smart_digest", Set.of("portal", "email"), false, false, null, null, null, null, List.of()));

        assertThat(digestService.countPendingDigestRecipients(ds)).isEqualTo(4);

        LocalDate digestDate = LocalDate.of(2026, 12, 27);
        SmartDigestBatchResult firstRun = digestService.runDailyDigestBatch(ds, digestDate);
        assertThat(firstRun.guardiansNotified()).isEqualTo(2);
        assertThat(firstRun.postsBundled()).isEqualTo(4);
        assertThat(firstRun.guardiansSkippedAlreadySent()).isZero();
        assertThat(digestService.countPendingDigestRecipients(ds)).isZero();

        // Publish a third routine post the same day -> second digest run on the same date must skip already-sent guardians
        postService.publishPost(
                ds,
                adminId,
                new PublishPostCommand(
                        schoolId, "announcement", "Late Afternoon Reminder",
                        "Don't forget water bottles for tomorrow.", "group", null, null, soccerGroupId,
                        "smart_digest", Set.of("portal", "email"), false, false, null, null, null, null, List.of()));

        SmartDigestBatchResult secondRun = digestService.runDailyDigestBatch(ds, digestDate);
        assertThat(secondRun.guardiansNotified()).isZero();
        assertThat(secondRun.guardiansSkippedAlreadySent()).isEqualTo(2);

        // Append-only trigger THROW 52104 blocks UPDATE and DELETE on dbo.comms_daily_digest_runs
        assertThatThrownBy(() -> db.sql("UPDATE dbo.comms_daily_digest_runs SET post_count = 99").update())
                .satisfies(ex -> assertThat(findSqlErrorCode(ex)).isEqualTo(52104));
        assertThatThrownBy(() -> db.sql("DELETE FROM dbo.comms_daily_digest_runs").update())
                .satisfies(ex -> assertThat(findSqlErrorCode(ex)).isEqualTo(52104));
    }

    @Test
    @Order(7)
    void contactHygieneReachabilityRadarAccuratelyReportsReachableVsUnreachableStudents() {
        ReachabilitySummary summary = reachabilityService.loadReachabilitySummary(ds, adminId, schoolId);

        assertThat(summary.totalActiveStudents()).isEqualTo(5);
        assertThat(summary.reachableStudents()).isEqualTo(3);
        assertThat(summary.unreachableStudents()).isEqualTo(2);
        assertThat(summary.emailReachableStudents()).isEqualTo(2);
        assertThat(summary.smsReachableStudents()).isEqualTo(3);
        assertThat(summary.issues())
                .extracting(i -> i.studentId())
                .containsExactlyInAnyOrder(studentUnreachable, studentCustodyOnly);
        assertThat(summary.issues())
                .allSatisfy(i -> assertThat(i.issueCode()).isEqualTo("no_guardian"));
    }

    @Test
    @Order(8)
    void parentSquareExportGeneratesSixCsvZipExcludingNoContactAndLogsExportRun() throws IOException {
        ExportBundleResult bundle = parentSquareExportService.exportParentSquareZip(
                ds, adminId, "manual", Set.of(schoolId));

        assertThat(bundle.exportFormat()).isEqualTo(ParentSquareExportService.EXPORT_FORMAT);
        assertThat(bundle.runId()).isPositive();
        assertThat(bundle.zipBytes()).isNotEmpty();

        Map<String, String> files = unzipUtf8(bundle.zipBytes());
        assertThat(files.keySet()).containsExactlyInAnyOrder(
                "schools.csv", "staff.csv", "students.csv", "guardians.csv", "sections.csv", "enrollments.csv");

        String guardiansCsv = files.get("guardians.csv");
        assertThat(guardiansCsv)
                .contains("elena.torres@family.test")
                .contains("marcus.brooks@family.test")
                .doesNotContain("restricted.parent@family.test")
                .doesNotContain("Restricted");

        String loggedFormat = db.sql("SELECT export_format FROM dbo.rostering_export_runs WHERE id = ?")
                .param(bundle.runId())
                .query(String.class)
                .single();
        String loggedStatus = db.sql("SELECT status FROM dbo.rostering_export_runs WHERE id = ?")
                .param(bundle.runId())
                .query(String.class)
                .single();
        assertThat(loggedFormat).isEqualTo("parentsquare_csv");
        assertThat(loggedStatus).isEqualTo("succeeded");
    }

    @Test
    @Order(9)
    void inboundSmsGuardianReplyRoutesIntoOpenThreadEvenWhenGuardianHasNoUserAccount() {
        MessageThreadDetail thread = messagingService.createOrReuseThread(
                ds,
                teacherId,
                new CreateThreadRequest(
                        studentSmsOnly,
                        guardianNoAccount,
                        sectionId,
                        "Biology Lab Reminder",
                        "Hi Grace! Please remind Jordan to bring lab goggles tomorrow.",
                        MessagingLanguage.EN));

        Optional<Long> replyMsgId = messagingService.postInboundSmsGuardianReply(
                ds, "(734) 555-0912", "Thanks Ms. Rivera, Jordan packed them!");
        assertThat(replyMsgId).isPresent();

        Map<String, Object> row = db.sql("""
                        SELECT thread_id, sender_role, sender_user_id, original_body
                        FROM dbo.family_messages
                        WHERE id = ?
                        """)
                .param(replyMsgId.get())
                .query()
                .singleRow();
        assertThat(((Number) row.get("thread_id")).longValue()).isEqualTo(thread.thread().id());
        assertThat(row.get("sender_role")).isEqualTo("guardian");
        assertThat(row.get("sender_user_id")).isNull();
        assertThat(row.get("original_body")).isEqualTo("Thanks Ms. Rivera, Jordan packed them!");

        // Unrecognized phone number fails closed without creating a message
        assertThat(messagingService.postInboundSmsGuardianReply(ds, "+17345559999", "Unknown sender"))
                .isEmpty();
    }

    // ---- Test Helpers ----------------------------------------------------------------------------------

    private static IssuedMagicToken findToken(List<IssuedMagicToken> tokens, long guardianId) {
        return tokens.stream()
                .filter(t -> t.guardianId() == guardianId)
                .findFirst()
                .orElseThrow(() -> new AssertionError("No issued magic token for guardianId=" + guardianId));
    }

    private static int findSqlErrorCode(Throwable ex) {
        for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
            if (cur instanceof SQLException sqlEx && sqlEx.getErrorCode() != 0) {
                return sqlEx.getErrorCode();
            }
        }
        return -1;
    }

    private static Map<String, String> unzipUtf8(byte[] zipBytes) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                out.put(entry.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
                zis.closeEntry();
            }
        }
        return out;
    }

    private static long seedStaffUser(String email, String displayName, String roleKey, Long scopedSchoolId) {
        long userId = db.sql(
                        "INSERT INTO dbo.users (email, display_name, status) VALUES (?, ?, N'active'); "
                                + "SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .params(email, displayName)
                .query(Long.class)
                .single();
        if (scopedSchoolId == null) {
            db.sql("""
                            INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                            SELECT ?, r.id, NULL, 1 FROM dbo.roles r WHERE r.role_key = ?
                            """)
                    .params(userId, roleKey)
                    .update();
        } else {
            db.sql("""
                            INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                            SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?
                            """)
                    .params(userId, scopedSchoolId, roleKey)
                    .update();
            db.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)")
                    .params(userId, scopedSchoolId)
                    .update();
        }
        return userId;
    }

    private static long seedPortalUser(String email, String displayName) {
        return db.sql(
                        "INSERT INTO dbo.users (email, display_name, status) VALUES (?, ?, N'active'); "
                                + "SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .params(email, displayName)
                .query(Long.class)
                .single();
    }

    private static long seedStudent(
            String sisId, String firstName, String lastName, LocalDate birthDate, String gradeLevel) {
        long studentId = db.sql("""
                        INSERT INTO dbo.students
                            (school_id, sis_id, first_name, last_name, birth_date, grade_level, status)
                        VALUES (?, ?, ?, ?, ?, ?, N'active');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(schoolId, sisId, firstName, lastName, Date.valueOf(birthDate), gradeLevel)
                .query(Long.class)
                .single();
        db.sql("""
                        INSERT INTO dbo.enrollments
                            (student_id, school_id, school_year_id, grade_level, start_date, end_date,
                             status, is_primary, enrollment_role, fte)
                        VALUES (?, ?, ?, ?, '2026-08-25', NULL, N'active', 1, N'home', 1.00)
                        """)
                .params(studentId, schoolId, schoolYearId, gradeLevel)
                .update();
        return studentId;
    }

    private static long seedGuardian(
            Long userId,
            String firstName,
            String lastName,
            String email,
            String phoneMobile,
            String preferredLanguage) {
        return db.sql("""
                        INSERT INTO dbo.guardians
                            (user_id, first_name, last_name, email, phone_mobile, preferred_phone_kind, preferred_language)
                        VALUES (?, ?, ?, ?, ?, N'mobile', ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(
                        new SqlParameterValue(Types.BIGINT, userId),
                        firstName,
                        lastName,
                        new SqlParameterValue(Types.NVARCHAR, email),
                        new SqlParameterValue(Types.NVARCHAR, phoneMobile),
                        preferredLanguage)
                .query(Long.class)
                .single();
    }

    private static void linkGuardian(long studentId, long guardianId, String flagsJson, int educationalRights) {
        db.sql("""
                        INSERT INTO dbo.student_guardians
                            (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json)
                        VALUES (?, ?, N'Parent', ?, 1, ?)
                        """)
                .params(studentId, guardianId, educationalRights, flagsJson)
                .update();
    }

    private static long insert(String sql) {
        return db.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .query(Long.class)
                .single();
    }
}
