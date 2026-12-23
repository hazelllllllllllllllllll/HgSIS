package org.hydrogen.domain.lottery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.lottery.LotteryCryptoEngine.DrawReplayResult;
import org.hydrogen.domain.lottery.LotteryModels.ChainVerificationResult;
import org.hydrogen.domain.lottery.LotteryModels.CommitSeedResult;
import org.hydrogen.domain.lottery.LotteryModels.CreateCycleRequest;
import org.hydrogen.domain.lottery.LotteryModels.DrawExecutionResult;
import org.hydrogen.domain.lottery.LotteryModels.LotteryApplicationRow;
import org.hydrogen.domain.lottery.LotteryModels.LotteryCycleDetail;
import org.hydrogen.domain.lottery.LotteryModels.LotteryCycleSummary;
import org.hydrogen.domain.lottery.LotteryModels.LotteryWaitlistOfferRow;
import org.hydrogen.domain.lottery.LotteryModels.OfferResponseResult;
import org.hydrogen.domain.lottery.LotteryModels.PreEnrollmentHandoffResult;
import org.hydrogen.domain.lottery.LotteryModels.PublicLotteryStatus;
import org.hydrogen.domain.lottery.LotteryModels.SubmitApplicationRequest;
import org.hydrogen.domain.lottery.LotteryModels.VerificationTranscript;
import org.hydrogen.domain.lottery.LotteryModels.WaitlistExpirySweepResult;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server integration proof for the Charter &amp; School-of-Choice Cryptographic Lottery Engine
 * ({@code V095}, T3-02):
 * <ul>
 *   <li>{@code V095} migration invariants: 5 tables, {@code sort_order 3220/3230} dual-seeded permissions
 *       ({@code lottery.manage}, {@code lottery.audit}), {@code sis_query} DENY (SQL error {@code 229}) on all 5
 *       tables, zero {@code FLOAT}/{@code REAL} columns, zero RLS policies, and {@code ON DELETE NO ACTION};</li>
 *   <li>Append-only tamper detection on {@code dbo.lottery_draw_audit_log} ({@code UPDATE} and {@code DELETE}
 *       throw SQL error {@code 52095});</li>
 *   <li>Two-step cryptographic commit-reveal draw ({@code commitDrawSeed} -&gt; wrong seed rejected fail-closed -&gt;
 *       {@code executeDeterministicDraw} -&gt; independent {@link LotteryCryptoEngine#replayDraw} 100% match -&gt;
 *       valid SHA-256 hash chain and zero-PII {@link VerificationTranscript});</li>
 *   <li>Statutory priority-tier ordering (verified {@code sibling} &lt; {@code staff_child} &lt;
 *       {@code boundary_resident} &lt; {@code general}; unverified priority falls back to {@code general});</li>
 *   <li>Offer decline and {@code expireAndPromoteWaitlist} automatic promotion up to {@code seat_capacity};</li>
 *   <li>Offer acceptance &amp; idempotent {@code handoffToPreEnrollment} linking {@code dbo.pre_enrollment_packets};</li>
 *   <li>Strictly anonymized {@code lookupPublicStatus} returning zero student or guardian PII.</li>
 * </ul>
 */
class LotteryEngineSqlServerTest {

    private static final List<String> V095_TABLES = List.of(
            "lottery_cycles",
            "lottery_applications",
            "lottery_waitlist_offers",
            "lottery_draw_audit_log",
            "lottery_priority_proofs");

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static LotteryService lotteryService;
    private static LotteryWaitlistService waitlistService;

    private static long schoolA;
    private static long schoolB;
    private static long schoolYearId;
    private static long registrarA;
    private static long auditorUser;
    private static long teacherA;
    private static long schoolAdminB;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("t302_lottery");
        tenant = new TenantDescriptor(
                "lottery-a", "Lottery Charter District", Set.of("lottery-a.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);
        jdbc = JdbcClient.create(ds);

        AppLockService locks = new AppLockService();
        Clock clock = Clock.systemUTC();
        lotteryService = new LotteryService(locks, clock);
        waitlistService = new LotteryWaitlistService(lotteryService, locks, clock);

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'lottery-a', N'Lottery Charter District')");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Northstar Charter Academy', N'012345')");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Riverbend STEM Charter', N'067890')");
        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-24', '2027-06-11', 1)");

        registrarA = userWithRole("registrar.a@lottery.test", "Registrar A", "registrar", schoolA);
        auditorUser = userWithRole("auditor@lottery.test", "District Auditor", "pupil_accountant", null);
        teacherA = userWithRole("teacher.a@lottery.test", "Teacher A", "teacher", schoolA);
        schoolAdminB = userWithRole("admin.b@lottery.test", "Admin B", "school_admin", schoolB);
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void v095MigrationInvariantsTablesPermissionsTypesFksRlsAndSisQueryDeny() {
        // 1. All 5 base tables exist in dbo.
        List<String> existingTables = jdbc.sql("""
                        SELECT t.name
                        FROM sys.tables AS t
                        JOIN sys.schemas AS s ON s.schema_id = t.schema_id
                        WHERE s.name = N'dbo'
                          AND t.name IN (
                              N'lottery_cycles',
                              N'lottery_applications',
                              N'lottery_waitlist_offers',
                              N'lottery_draw_audit_log',
                              N'lottery_priority_proofs'
                          )
                        """)
                .query(String.class)
                .list();
        assertThat(existingTables).containsExactlyInAnyOrderElementsOf(V095_TABLES);

        // 2. Dual-seeded permissions at sort_order 3220 / 3230 in dbo.permissions and dbo.role_permissions.
        record PermRow(String key, int sortOrder, boolean sensitive, String defaultRoles) {}
        List<PermRow> perms = jdbc.sql("""
                        SELECT permission_key, sort_order, sensitive, default_role_keys
                        FROM dbo.permissions
                        WHERE permission_key IN (N'lottery.manage', N'lottery.audit')
                        ORDER BY sort_order ASC
                        """)
                .query((rs, n) -> new PermRow(
                        rs.getString("permission_key"),
                        rs.getInt("sort_order"),
                        rs.getBoolean("sensitive"),
                        rs.getString("default_role_keys")))
                .list();
        assertThat(perms).hasSize(2);
        assertThat(perms.get(0)).isEqualTo(new PermRow(
                "lottery.manage", 3220, true, "district_admin,school_admin,registrar"));
        assertThat(perms.get(1)).isEqualTo(new PermRow(
                "lottery.audit", 3230, false, "district_admin,school_admin,registrar,pupil_accountant,data_admin"));

        List<String> manageRoles = jdbc.sql("""
                        SELECT r.role_key
                        FROM dbo.role_permissions AS rp
                        JOIN dbo.roles AS r ON r.id = rp.role_id
                        WHERE rp.permission_key = N'lottery.manage'
                        """)
                .query(String.class)
                .list();
        assertThat(manageRoles).contains("district_admin", "school_admin", "registrar");

        List<String> auditRoles = jdbc.sql("""
                        SELECT r.role_key
                        FROM dbo.role_permissions AS rp
                        JOIN dbo.roles AS r ON r.id = rp.role_id
                        WHERE rp.permission_key = N'lottery.audit'
                        """)
                .query(String.class)
                .list();
        assertThat(auditRoles).contains("district_admin", "school_admin", "registrar", "pupil_accountant", "data_admin");

        // 3. Zero FLOAT/REAL columns across all 5 tables.
        Integer approxNumericCount = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM sys.columns AS c
                        JOIN sys.tables AS t ON t.object_id = c.object_id
                        JOIN sys.types AS ty ON ty.user_type_id = c.user_type_id
                        WHERE t.name IN (
                            N'lottery_cycles', N'lottery_applications', N'lottery_waitlist_offers',
                            N'lottery_draw_audit_log', N'lottery_priority_proofs'
                        )
                          AND ty.name IN (N'float', N'real')
                        """)
                .query(Integer.class)
                .single();
        assertThat(approxNumericCount).isZero();

        // 4. Zero DB-level RLS policies.
        Integer rlsCount = jdbc.sql("SELECT COUNT(*) FROM sys.security_policies")
                .query(Integer.class)
                .single();
        assertThat(rlsCount).isZero();

        // 5. ON DELETE NO ACTION (delete_referential_action = 0) on every FK of all 5 tables.
        Integer nonNoActionFkCount = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM sys.foreign_keys AS fk
                        JOIN sys.tables AS t ON t.object_id = fk.parent_object_id
                        WHERE t.name IN (
                            N'lottery_cycles', N'lottery_applications', N'lottery_waitlist_offers',
                            N'lottery_draw_audit_log', N'lottery_priority_proofs'
                        )
                          AND fk.delete_referential_action <> 0
                        """)
                .query(Integer.class)
                .single();
        assertThat(nonNoActionFkCount).isZero();

        // 6. Explicit sis_query DENY (SQL error 229) on all 5 tables.
        SisQueryRunner runner = new SisQueryRunner();
        for (String table : V095_TABLES) {
            assertThatThrownBy(() -> runner.queryAsUser(
                    tenant, registrarA, "SELECT * FROM dbo." + table, Duration.ofSeconds(5)))
                    .hasCauseInstanceOf(SQLException.class)
                    .satisfies(e -> assertThat(((SQLException) e.getCause()).getErrorCode()).isEqualTo(229));
        }
    }

    @Test
    void auditLogImmutabilityTriggerBlocksUpdateAndDeleteWithError52095() throws Exception {
        Instant now = Instant.now();
        LotteryCycleSummary cycle = lotteryService.createCycle(ds, registrarA, new CreateCycleRequest(
                schoolA, schoolYearId, "IMMUT-2026-K", "Kindergarten Immutability Check", "KG",
                2, now.minusSeconds(60), now.plusSeconds(3600), 48));

        Long auditRowId = jdbc.sql("""
                        SELECT TOP (1) id
                        FROM dbo.lottery_draw_audit_log
                        WHERE cycle_id = ?
                        ORDER BY sequence_num ASC
                        """)
                .param(cycle.id())
                .query(Long.class)
                .single();

        try (Connection conn = ds.getConnection()) {
            try (PreparedStatement upd = conn.prepareStatement(
                    "UPDATE dbo.lottery_draw_audit_log SET event_type = N'TAMPERED' WHERE id = ?")) {
                upd.setLong(1, auditRowId);
                SQLException caught = null;
                try {
                    upd.executeUpdate();
                } catch (SQLException ex) {
                    caught = ex;
                }
                assertThat((Throwable) caught).isNotNull();
                assertThat(caught.getErrorCode()).isEqualTo(52095);
            }

            try (PreparedStatement del = conn.prepareStatement(
                    "DELETE FROM dbo.lottery_draw_audit_log WHERE id = ?")) {
                del.setLong(1, auditRowId);
                SQLException caught = null;
                try {
                    del.executeUpdate();
                } catch (SQLException ex) {
                    caught = ex;
                }
                assertThat((Throwable) caught).isNotNull();
                assertThat(caught.getErrorCode()).isEqualTo(52095);
            }
        }
    }

    @Test
    void endToEndCommitRevealDrawPriorityOrderingWaitlistPromotionPreEnrollmentHandoffAndPublicLookup() {
        Instant now = Instant.now();
        LotteryCycleSummary created = lotteryService.createCycle(ds, registrarA, new CreateCycleRequest(
                schoolA, schoolYearId, "CHOICE-2026-06", "Grade 6 Choice Lottery", "06",
                2, now.minusSeconds(300), now.plusSeconds(3600), 24));
        assertThat(created.status()).isEqualTo(LotteryModels.CYCLE_DRAFT);

        // RBAC checks: teacher and school B admin cannot open school A's cycle; auditor can read but not mutate.
        assertThatThrownBy(() -> lotteryService.openCycle(ds, teacherA, created.id()))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> lotteryService.openCycle(ds, schoolAdminB, created.id()))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> lotteryService.openCycle(ds, auditorUser, created.id()))
                .isInstanceOf(SecurityException.class);
        assertThat(lotteryService.getCycleDetail(ds, auditorUser, created.id())).isPresent();

        LotteryCycleSummary opened = lotteryService.openCycle(ds, registrarA, created.id());
        assertThat(opened.status()).isEqualTo(LotteryModels.CYCLE_OPEN);

        // Submit 5 applicants across all priority tiers, including one UNVERIFIED sibling who must fall back to general.
        LotteryApplicationRow appSiblingVerified = lotteryService.submitApplication(ds, registrarA,
                new SubmitApplicationRequest(created.id(), "Elena", "Reyes", LocalDate.of(2014, 3, 11),
                        "Carlos Reyes", "carlos.reyes@example.test", "614-555-0101", LotteryModels.TIER_SIBLING));
        LotteryApplicationRow appStaffVerified = lotteryService.submitApplication(ds, registrarA,
                new SubmitApplicationRequest(created.id(), "Marcus", "Vance", LocalDate.of(2014, 7, 19),
                        "Dana Vance", "dana.vance@example.test", "614-555-0102", LotteryModels.TIER_STAFF_CHILD));
        LotteryApplicationRow appBoundaryVerified = lotteryService.submitApplication(ds, registrarA,
                new SubmitApplicationRequest(created.id(), "Priya", "Nair", LocalDate.of(2014, 1, 25),
                        "Rohan Nair", "rohan.nair@example.test", "614-555-0103", LotteryModels.TIER_BOUNDARY_RESIDENT));
        LotteryApplicationRow appSiblingUnverified = lotteryService.submitApplication(ds, registrarA,
                new SubmitApplicationRequest(created.id(), "Owen", "Brooks", LocalDate.of(2014, 9, 5),
                        "Claire Brooks", "claire.brooks@example.test", "614-555-0104", LotteryModels.TIER_SIBLING));
        LotteryApplicationRow appGeneral = lotteryService.submitApplication(ds, registrarA,
                new SubmitApplicationRequest(created.id(), "Tessa", "Kim", LocalDate.of(2014, 11, 2),
                        "Hannah Kim", "hannah.kim@example.test", "614-555-0105", LotteryModels.TIER_GENERAL));

        // Verify priority proofs for tiers 1, 2, 3 — leave appSiblingUnverified UNVERIFIED.
        LotteryApplicationRow verifiedSibling = lotteryService.verifyPriorityProof(
                ds, registrarA, appSiblingVerified.id(), true, "Active sibling confirmed in SIS.");
        LotteryApplicationRow verifiedStaff = lotteryService.verifyPriorityProof(
                ds, registrarA, appStaffVerified.id(), true, "Staff employment confirmed.");
        LotteryApplicationRow verifiedBoundary = lotteryService.verifyPriorityProof(
                ds, registrarA, appBoundaryVerified.id(), true, "Attendance boundary confirmed.");

        assertThat(verifiedSibling.effectivePriorityTier()).isEqualTo(LotteryModels.TIER_SIBLING);
        assertThat(verifiedStaff.effectivePriorityTier()).isEqualTo(LotteryModels.TIER_STAFF_CHILD);
        assertThat(verifiedBoundary.effectivePriorityTier()).isEqualTo(LotteryModels.TIER_BOUNDARY_RESIDENT);
        assertThat(appSiblingUnverified.effectivePriorityTier()).isEqualTo(LotteryModels.TIER_GENERAL);

        // Step 1: Commit seed before draw.
        CommitSeedResult commitment = lotteryService.commitDrawSeed(ds, registrarA, created.id());
        assertThat(commitment.seedCommitmentSha256()).matches("^[0-9a-f]{64}$");
        assertThat(commitment.secretSeedHex()).matches("^[0-9a-f]{64}$");
        assertThat(LotteryCryptoEngine.verifyCommitment(commitment.secretSeedHex(), commitment.seedCommitmentSha256()))
                .isTrue();

        // Fail-closed: wrong seed must be rejected with zero state mutation.
        String wrongSeed = "f".repeat(64);
        if (wrongSeed.equals(commitment.secretSeedHex())) {
            wrongSeed = "a".repeat(64);
        }
        String invalidSeed = wrongSeed;
        assertThatThrownBy(() -> lotteryService.executeDeterministicDraw(ds, registrarA, created.id(), invalidSeed))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not match committed");

        // Step 2: Execute deterministic draw with the escrowed secret seed.
        DrawExecutionResult draw = lotteryService.executeDeterministicDraw(
                ds, registrarA, created.id(), commitment.secretSeedHex());
        assertThat(draw.totalRanked()).isEqualTo(5);
        assertThat(draw.initialOffersIssued()).isEqualTo(2);
        assertThat(draw.waitlistedCount()).isEqualTo(3);

        // Verify statutory priority-tier ordering:
        // Rank 1 = verified sibling, Rank 2 = verified staff_child, Rank 3 = verified boundary_resident,
        // Ranks 4 & 5 = unverified sibling (fell back to general) + general applicant.
        assertThat(draw.rankings().get(0).applicationId()).isEqualTo(appSiblingVerified.id());
        assertThat(draw.rankings().get(0).lotteryRank()).isEqualTo(1);
        assertThat(draw.rankings().get(1).applicationId()).isEqualTo(appStaffVerified.id());
        assertThat(draw.rankings().get(1).lotteryRank()).isEqualTo(2);
        assertThat(draw.rankings().get(2).applicationId()).isEqualTo(appBoundaryVerified.id());
        assertThat(draw.rankings().get(2).lotteryRank()).isEqualTo(3);
        assertThat(draw.rankings().subList(3, 5))
                .extracting(LotteryModels.RankedEntry::applicationId)
                .containsExactlyInAnyOrder(appSiblingUnverified.id(), appGeneral.id());

        // Independent replay from revealed seed must match stored hashes and ranks 100%.
        LotteryCycleDetail afterDraw = lotteryService.getCycleDetail(ds, auditorUser, created.id()).orElseThrow();
        DrawReplayResult replay = LotteryCryptoEngine.replayDraw(
                created.id(),
                afterDraw.cycle().seedCommitmentSha256(),
                afterDraw.cycle().revealedSeedHex(),
                afterDraw.applications());
        assertThat(replay.isValid()).isTrue();
        assertThat(replay.commitmentValid()).isTrue();
        assertThat(replay.allHashesMatch()).isTrue();
        assertThat(replay.allRanksMatch()).isTrue();
        assertThat(replay.entries()).hasSize(5);

        ChainVerificationResult chainAfterDraw = lotteryService.verifyAuditChain(ds, created.id());
        assertThat(chainAfterDraw.valid()).isTrue();
        assertThat(chainAfterDraw.entryCount()).isGreaterThanOrEqualTo(11);
        assertThat(chainAfterDraw.failureReason()).isNull();

        // Verification transcript must verify cleanly and contain ZERO PII.
        VerificationTranscript transcript = lotteryService.exportVerificationTranscript(ds, auditorUser, created.id());
        assertThat(transcript.commitmentMatchesRevealedSeed()).isTrue();
        assertThat(transcript.drawReplayValid()).isTrue();
        assertThat(transcript.chainVerification().valid()).isTrue();
        String transcriptStr = transcript.toString();
        for (String pii : List.of("Elena", "Reyes", "Carlos", "Marcus", "Vance", "Priya", "Nair", "carlos.reyes@example.test")) {
            assertThat(transcriptStr).doesNotContain(pii);
        }

        // Public zero-PII status lookup for offered (#1) and waitlisted (#1 on waitlist = rank 3).
        Optional<PublicLotteryStatus> offeredPublic = lotteryService.lookupPublicStatus(
                ds, created.cycleCode(), appSiblingVerified.publicLookupCode());
        assertThat(offeredPublic).isPresent();
        assertThat(offeredPublic.get().status()).isEqualTo(LotteryModels.APP_OFFERED);
        assertThat(offeredPublic.get().statusLabel()).isEqualTo("Offered");
        assertThat(offeredPublic.get().offerExpiresAt()).isNotNull();
        assertThat(offeredPublic.get().toString()).doesNotContain("Elena").doesNotContain("Reyes").doesNotContain("Carlos");

        Optional<PublicLotteryStatus> waitlistedPublic = lotteryService.lookupPublicStatus(
                ds, String.valueOf(created.id()), appBoundaryVerified.publicLookupCode());
        assertThat(waitlistedPublic).isPresent();
        assertThat(waitlistedPublic.get().status()).isEqualTo(LotteryModels.APP_WAITLISTED);
        assertThat(waitlistedPublic.get().waitlistPosition()).isEqualTo(1);
        assertThat(waitlistedPublic.get().statusLabel()).isEqualTo("Waitlist #1");
        assertThat(waitlistedPublic.get().toString()).doesNotContain("Priya").doesNotContain("Nair");

        // Decline rank 2's offer -> automatically promotes rank 3 (boundary_resident) to offered!
        LotteryWaitlistOfferRow rank1Offer = afterDraw.offers().stream()
                .filter(o -> o.applicationId() == appSiblingVerified.id())
                .findFirst().orElseThrow();
        LotteryWaitlistOfferRow rank2Offer = afterDraw.offers().stream()
                .filter(o -> o.applicationId() == appStaffVerified.id())
                .findFirst().orElseThrow();

        OfferResponseResult declined = waitlistService.respondToOffer(ds, registrarA, rank2Offer.id(), false);
        assertThat(declined.responseStatus()).isEqualTo(LotteryModels.OFFER_DECLINED);
        assertThat(declined.promotedOfferId()).isNotNull();
        assertThat(declined.promotedApplicationId()).isEqualTo(appBoundaryVerified.id());

        // Accept rank 1's offer -> creates real dbo.pre_enrollment_packets row + checklist + primary guardian!
        OfferResponseResult accepted = waitlistService.respondToOffer(ds, registrarA, rank1Offer.id(), true);
        assertThat(accepted.responseStatus()).isEqualTo(LotteryModels.OFFER_ACCEPTED);
        assertThat(accepted.preEnrollmentPacketId()).isNotNull();

        Integer packetExists = jdbc.sql("SELECT COUNT(*) FROM dbo.pre_enrollment_packets WHERE id = ? AND student_first_name = N'Elena' AND student_last_name = N'Reyes'")
                .param(accepted.preEnrollmentPacketId())
                .query(Integer.class)
                .single();
        assertThat(packetExists).isEqualTo(1);

        Integer checklistCount = jdbc.sql("SELECT COUNT(*) FROM dbo.pre_enrollment_checklist_items WHERE packet_id = ?")
                .param(accepted.preEnrollmentPacketId())
                .query(Integer.class)
                .single();
        assertThat(checklistCount).isGreaterThanOrEqualTo(6);

        // Idempotent handoffToPreEnrollment returns the same linked Pre-Enrollment packet.
        PreEnrollmentHandoffResult idempotentHandoff = waitlistService.handoffToPreEnrollment(
                ds, registrarA, appSiblingVerified.id());
        assertThat(idempotentHandoff.preEnrollmentPacketId()).isEqualTo(accepted.preEnrollmentPacketId());
        assertThat(idempotentHandoff.packetNumber()).startsWith("LOT-");

        // Expire the promoted rank 3 offer by sweeping at a future timestamp past expires_at -> promotes rank 4!
        Instant futureAfterExpiry = Instant.now().plus(Duration.ofHours(48));
        WaitlistExpirySweepResult sweep = waitlistService.expireAndPromoteWaitlist(ds, futureAfterExpiry);
        assertThat(sweep.expiredOffersCount()).isEqualTo(1);
        assertThat(sweep.expiredOfferIds()).containsExactly(declined.promotedOfferId());
        assertThat(sweep.promotedOffersCount()).isEqualTo(1);

        long expectedRank4AppId = draw.rankings().get(3).applicationId();
        LotteryCycleDetail finalDetail = lotteryService.getCycleDetail(ds, registrarA, created.id()).orElseThrow();
        assertThat(finalDetail.cycle().seatsFilled()).isLessThanOrEqualTo(created.seatCapacity());
        assertThat(finalDetail.applications())
                .filteredOn(a -> a.id() == expectedRank4AppId)
                .singleElement()
                .extracting(LotteryApplicationRow::status)
                .isEqualTo(LotteryModels.APP_OFFERED);
        assertThat(finalDetail.applications())
                .filteredOn(a -> a.id() == appBoundaryVerified.id())
                .singleElement()
                .extracting(LotteryApplicationRow::status)
                .isEqualTo(LotteryModels.APP_EXPIRED);

        // Hash chain remains 100% valid across every lifecycle event.
        assertThat(lotteryService.verifyAuditChain(ds, created.id()).valid()).isTrue();
    }

    private static long userWithRole(String email, String displayName, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, r.id, ?, 1 FROM dbo.roles AS r WHERE r.role_key = ?
                """).params(uid, schoolId, roleKey).update();
        if (schoolId != null) {
            jdbc.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)")
                    .params(uid, schoolId).update();
        }
        return uid;
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }
}
