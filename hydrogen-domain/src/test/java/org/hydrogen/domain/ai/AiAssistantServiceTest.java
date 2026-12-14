package org.hydrogen.domain.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.roles.RoleRepository;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.spi.AiProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Real SQL Server tests for {@link AiAssistantService}:
 * <ul>
 *   <li>Physical JAR Omission proof (zero {@code AiProvider} implementations on classpath and zero
 *       {@code org.hydrogen.ai.bedrock} imports across domain/web/worker);</li>
 *   <li>Fail-closed ZDR gate (both provider ZDR and {@code dbo.ai_district_settings});</li>
 *   <li>{@code SESSION_CONTEXT(N'sis_ai_mode') = 1} + {@code sis_user_id} via {@code sis_query} so
 *       {@code V013}'s {@code restricted.plan_details_v} returns 0 rows even for Special Ed directors
 *       and explicit clinical-notes grantees;</li>
 *   <li>{@code TsqlAllowlistValidator} rejection of raw {@code dbo.*} tables and non-SELECT statements;</li>
 *   <li>Strict per-user conversation isolation ({@code dbo.ai_conversations} / {@code dbo.ai_messages})
 *       and hourly rate-cap enforcement.</li>
 * </ul>
 */
class AiAssistantServiceTest {

    private static String db;
    private static DataSource ds;
    private static TenantDescriptor tenant;
    private static RoleService roles;

    private static long schoolA;
    private static long schoolB;
    private static long districtAdmin;
    private static long registrarA;
    private static long registrarB;
    private static long spedDirector;
    private static long explicitClinicalGrantee;
    private static long teacherNoDataPerm;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("m4_ai_domain");
        tenant = new TenantDescriptor(
                "district-ai",
                "District AI",
                Set.of("district-ai.test"),
                SharedSqlServer.jdbcUrl(db),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        new HydrogenMigrator().migrateDistrict(tenant, ds);
        roles = new RoleService(new RoleRepository());

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'district-ai', N'District AI')");
        long yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'North High')");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'South High')");

        districtAdmin = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'admin@ai.test', N'Admin')");
        registrarA = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'reg.a@ai.test', N'Registrar A')");
        registrarB = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'reg.b@ai.test', N'Registrar B')");
        spedDirector = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'sped@ai.test', N'SpEd Director')");
        explicitClinicalGrantee =
                insert("INSERT INTO dbo.users (email, display_name) VALUES (N'grantee@ai.test', N'Clinical Grantee')");
        teacherNoDataPerm =
                insert("INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@ai.test', N'Teacher')");

        assign(districtAdmin, "district_admin", null);
        assign(registrarA, "registrar", schoolA);
        assign(registrarB, "registrar", schoolB);
        assign(spedDirector, "sped_director", null);
        // Registrar holds data.query; also give explicitClinicalGrantee an explicit clinical_notes plan grant!
        assign(explicitClinicalGrantee, "registrar", schoolA);
        assign(teacherNoDataPerm, "teacher", schoolA);

        long studentA = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolA + ", N'AI-A1', N'Ada', N'Lovelace', N'11', N'active')");
        long studentB = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolB + ", N'AI-B1', N'Grace', N'Hopper', N'12', N'active')");

        execute("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, is_primary, enrollment_role, fte) VALUES "
                + "(" + studentA + ", " + schoolA + ", " + yearId + ", '2026-09-01', 1, N'home', 1.00), "
                + "(" + studentB + ", " + schoolB + ", " + yearId + ", '2026-09-01', 1, N'home', 1.00)");

        long supportPlan = insert("INSERT INTO dbo.support_plans "
                + "(student_id, school_id, plan_type, status, effective_on, primary_disability_code, lre_code) "
                + "VALUES (" + studentA + ", " + schoolA + ", N'iep', N'active', '2026-09-01', N'13', N'01')");
        execute("INSERT INTO dbo.plan_clinical_notes "
                + "(support_plan_id, student_id, note_type, title, body_ciphertext, kek_version, author_user_id) "
                + "VALUES (" + supportPlan + ", " + studentA + ", N'psych_eval', N'Confidential Eval', "
                + "N'aes256gcm:v1:secret-clinical-ciphertext', N'kek-v1', " + spedDirector + ")");
        execute("INSERT INTO dbo.plan_access_grants (support_plan_id, user_id, grant_level, granted_by_user_id) "
                + "VALUES (" + supportPlan + ", " + explicitClinicalGrantee + ", N'clinical_notes', " + spedDirector + ")");
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @BeforeEach
    void resetAiTables() throws SQLException {
        execute("""
                DELETE FROM dbo.ai_messages;
                DELETE FROM dbo.ai_conversations;
                DELETE FROM dbo.ai_usage_ledger;
                DELETE FROM dbo.query_log_entries WHERE source = N'ai';
                UPDATE dbo.ai_district_settings
                SET enabled = 0,
                    provider_id = NULL,
                    aws_region = NULL,
                    zdr_verified_at = NULL,
                    zdr_status = N'unverified',
                    daily_token_cap = NULL,
                    monthly_budget_cents = NULL,
                    per_user_hourly_cap = NULL,
                    haiku_why_enabled = 0
                WHERE id = 1;
                """);
    }

    @Test
    void physicalJarOmissionBootsCleanlyWithZeroBedrockClassesAndFailsClosedEverywhere() throws Exception {
        // 1. Prove Bedrock JAR is physically absent from hydrogen-domain's runtime classpath.
        assertThatThrownBy(() -> Class.forName("org.hydrogen.ai.bedrock.BedrockAiProvider"))
                .isInstanceOf(ClassNotFoundException.class);

        // 2. Prove zero main source files in domain, web, or worker mention org.hydrogen.ai.bedrock.
        Path repoRoot = Path.of("..").toRealPath();
        for (String module : List.of("hydrogen-domain", "hydrogen-web", "hydrogen-worker")) {
            Path mainJava = repoRoot.resolve(module).resolve("src/main/java");
            try (Stream<Path> files = Files.walk(mainJava)) {
                for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                    assertThat(Files.readString(file))
                            .as("Physical JAR boundary in " + file)
                            .doesNotContain("org.hydrogen.ai.bedrock");
                }
            }
        }

        // 3. ServiceLoader discovery with zero AiProvider JARs reports unavailable and fails closed.
        AiAssistantService omitted = AiAssistantService.fromClassLoader(
                AiAssistantServiceTest.class.getClassLoader(), roles);

        AiAvailability status = omitted.availability(ds);
        assertThat(status.available()).isFalse();
        assertThat(status.providerPresent()).isFalse();
        assertThat(status.detectedProviderId()).isNull();

        assertThatThrownBy(() -> omitted.updateDistrictSettings(
                        ds,
                        districtAdmin,
                        new AiAssistantService.UpdateAiSettingsRequest(
                                true, null, "us-east-1", null, null, null, false)))
                .isInstanceOf(AiException.class)
                .extracting(e -> ((AiException) e).kind())
                .isEqualTo(AiException.Kind.UNAVAILABLE);

        assertThatThrownBy(() -> omitted.submitUserPrompt(
                        tenant, ds, registrarA, null, "How many students?", null, true))
                .isInstanceOf(AiException.class)
                .extracting(e -> ((AiException) e).kind())
                .isEqualTo(AiException.Kind.UNAVAILABLE);

        assertThat(count("SELECT COUNT(*) FROM dbo.ai_conversations")).isZero();
    }

    @Test
    void zdrGateBlocksBothUnverifiedProviderAndUnverifiedDistrictWithoutCallingModel() throws SQLException {
        AtomicInteger unverifiedCalls = new AtomicInteger();
        AiProvider unverifiedProvider = new AiProvider() {
            @Override
            public String providerId() {
                return "stub-unverified";
            }

            @Override
            public ZdrStatus zdrStatus() {
                return ZdrStatus.NOT_VERIFIED;
            }

            @Override
            public AiResponse complete(AiRequest request) {
                unverifiedCalls.incrementAndGet();
                return new AiResponse("should never run", 1, 1);
            }
        };

        AiAssistantService withUnverifiedProvider = new AiAssistantService(
                () -> List.of(unverifiedProvider), roles, Duration.ofSeconds(10));

        // Even if district row has zdr_status = verified_none, an unverified provider cannot be enabled or called.
        execute("UPDATE dbo.ai_district_settings SET enabled = 1, zdr_status = N'verified_none' WHERE id = 1");
        assertThat(withUnverifiedProvider.availability(ds).available()).isFalse();
        assertThatThrownBy(() -> withUnverifiedProvider.submitUserPrompt(
                        tenant, ds, registrarA, null, "List enrollment counts", null, true))
                .isInstanceOf(AiException.class)
                .extracting(e -> ((AiException) e).kind())
                .isEqualTo(AiException.Kind.UNAVAILABLE);
        assertThat(unverifiedCalls.get()).isZero();
        assertThat(count("SELECT COUNT(*) FROM dbo.ai_usage_ledger WHERE status = N'blocked_zdr'")).isEqualTo(1);

        // Verified provider is ALSO blocked when district settings are disabled or zdr_status != verified_none.
        AtomicInteger verifiedCalls = new AtomicInteger();
        AiProvider verifiedProvider = stubVerifiedProvider((req) -> {
            verifiedCalls.incrementAndGet();
            return new AiProvider.AiResponse("Verified answer", 12, 8);
        });
        AiAssistantService withVerified = new AiAssistantService(
                () -> List.of(verifiedProvider), roles, Duration.ofSeconds(10));

        execute("UPDATE dbo.ai_district_settings SET enabled = 0, zdr_status = N'unverified' WHERE id = 1");
        assertThat(withVerified.availability(ds).available()).isFalse();
        assertThatThrownBy(() -> withVerified.submitUserPrompt(
                        tenant, ds, registrarA, null, "Any students?", null, true))
                .isInstanceOf(AiException.class)
                .extracting(e -> ((AiException) e).kind())
                .isEqualTo(AiException.Kind.UNAVAILABLE);
        assertThat(verifiedCalls.get()).isZero();

        // Once admin sets enabled = true AND zdr_status = verified_none, availability turns green and chat succeeds.
        withVerified.updateDistrictSettings(
                ds,
                districtAdmin,
                new AiAssistantService.UpdateAiSettingsRequest(
                        true, "stub-zdr", "us-east-1", 100_000L, 5_000, 10, false));
        assertThat(withVerified.availability(ds).available()).isTrue();

        AiConversation conv = withVerified.submitUserPrompt(
                tenant, ds, registrarA, null, "Any students?", null, true);
        assertThat(verifiedCalls.get()).isEqualTo(1);
        List<AiMessage> msgs = withVerified.listMessages(ds, registrarA, conv.id());
        assertThat(msgs).extracting(AiMessage::role).containsExactly("user", "assistant");
        assertThat(msgs.getLast().content()).isEqualTo("Verified answer");
    }

    @Test
    void aiReportingQueriesPassSisAiModeOneSoRestrictedPlanDetailsReturnZeroRowsAndRespectSchoolScope() {
        // Confirm outside AI mode, both spedDirector and explicitClinicalGrantee DO see the clinical plan row!
        SisQueryRunner plainRunner = new SisQueryRunner();
        assertThat(plainRunner.queryAsUser(
                        tenant, spedDirector, "SELECT sis_id FROM restricted.plan_details_v", Duration.ofSeconds(10))
                .rows()).hasSize(1);
        assertThat(plainRunner.queryAsUser(
                        tenant, explicitClinicalGrantee, "SELECT sis_id FROM restricted.plan_details_v", Duration.ofSeconds(10))
                .rows()).hasSize(1);

        // Configure verified stub AiProvider that runs a SQL lookup on turn 1, then summarizes on turn 2.
        AtomicInteger step = new AtomicInteger();
        AiProvider sqlToolProvider = stubVerifiedProvider(req -> {
            if (!req.userPrompt().contains("TOOL_RESULT:")) {
                int n = step.incrementAndGet();
                if (n == 1) {
                    return new AiProvider.AiResponse(
                            "{\"tool\":\"run_query\",\"sql\":\"SELECT sis_id FROM restricted.plan_details_v\"}",
                            20,
                            15);
                }
                return new AiProvider.AiResponse(
                        "{\"tool\":\"run_query\",\"sql\":\"SELECT sis_id FROM reporting.students_v ORDER BY sis_id\"}",
                        20,
                        15);
            }
            return new AiProvider.AiResponse("Result summary -> " + req.userPrompt(), 30, 18);
        });

        AiAssistantService service = new AiAssistantService(
                () -> List.of(sqlToolProvider), roles, Duration.ofSeconds(10));
        service.updateDistrictSettings(
                ds,
                districtAdmin,
                new AiAssistantService.UpdateAiSettingsRequest(
                        true, "stub-zdr", "us-east-1", null, null, null, false));

        // 1. restricted.* is not reachable from Ask AI at all: the AI path validates under ValidationPolicy.DEFAULT,
        //    so the clinical view is refused before SQL Server, for the SpEd director and the explicit grantee alike.
        assertThatThrownBy(() -> service.executeReportingQuery(
                        tenant, ds, spedDirector, "SELECT sis_id FROM restricted.plan_details_v"))
                .isInstanceOf(AiException.class)
                .extracting(e -> ((AiException) e).kind())
                .isEqualTo(AiException.Kind.INVALID);
        assertThatThrownBy(() -> service.executeReportingQuery(
                        tenant, ds, explicitClinicalGrantee, "SELECT sis_id FROM restricted.plan_details_v"))
                .isInstanceOf(AiException.class)
                .extracting(e -> ((AiException) e).kind())
                .isEqualTo(AiException.Kind.INVALID);

        // 2. A model tool call at the clinical view is answered with the refusal, leaves no provenance entry,
        //    and the clinical data never reaches the model.
        AiConversation spedConv = service.submitUserPrompt(
                tenant, ds, spedDirector, null, "Check restricted plans", null, true);
        List<AiMessage> spedMessages = service.listMessages(ds, spedDirector, spedConv.id());
        AiMessage assistant1 = spedMessages.getLast();
        assertThat(assistant1.provenance()).isEmpty();
        assertThat(assistant1.content()).contains("AI query rejected").doesNotContain("AI-A1");

        // 3. Registrar A querying reporting.students_v via AI tool sees ONLY North High (AI-A1), NEVER South High (AI-B1)!
        AiConversation regAConv = service.submitUserPrompt(
                tenant, ds, registrarA, null, "Who is enrolled at my school?", null, true);
        AiMessage assistant2 = service.listMessages(ds, registrarA, regAConv.id()).getLast();
        assertThat(assistant2.provenance()).hasSize(1);
        assertThat(assistant2.provenance().getFirst().rowCount()).isEqualTo(1);
        assertThat(assistant2.content()).contains("AI-A1").doesNotContain("AI-B1");

        // 4. Raw dbo.* table or DML is rejected by TsqlAllowlistValidator and logged as 'rejected'.
        assertThatThrownBy(() -> service.executeReportingQuery(
                        tenant, ds, districtAdmin, "SELECT * FROM dbo.students"))
                .isInstanceOf(AiException.class)
                .extracting(e -> ((AiException) e).kind())
                .isEqualTo(AiException.Kind.INVALID);
        // Both restricted.* lookups, the model's restricted.* tool call and the raw dbo.* query were logged as rejected.
        assertThat(JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.query_log_entries WHERE source = N'ai' AND status = N'rejected'")
                .query(Integer.class)
                .single()).isEqualTo(4);
    }

    @Test
    void conversationsAreStrictlyScopedToUserIdAndEnforcePermissionsAndHourlyCaps() {
        AiProvider verified = stubVerifiedProvider(req -> new AiProvider.AiResponse("Hello!", 10, 5));
        AiAssistantService service = new AiAssistantService(
                () -> List.of(verified), roles, Duration.ofSeconds(10));
        service.updateDistrictSettings(
                ds,
                districtAdmin,
                new AiAssistantService.UpdateAiSettingsRequest(
                        true, "stub-zdr", "us-east-1", null, null, 1, false));

        // Teacher without data.query permission is refused with FORBIDDEN.
        assertThatThrownBy(() -> service.submitUserPrompt(
                        tenant, ds, teacherNoDataPerm, null, "Hello", null, true))
                .isInstanceOf(AiException.class)
                .extracting(e -> ((AiException) e).kind())
                .isEqualTo(AiException.Kind.FORBIDDEN);

        // Registrar A creates a thread.
        AiConversation convA = service.submitUserPrompt(
                tenant, ds, registrarA, null, "Registrar A private chat", null, true);

        // Registrar B cannot list, view, read messages of, append to, or complete Registrar A's conversation!
        assertThat(service.listConversations(ds, registrarB)).isEmpty();
        assertThatThrownBy(() -> service.getConversation(ds, registrarB, convA.id()))
                .isInstanceOf(AiException.class)
                .extracting(e -> ((AiException) e).kind())
                .isEqualTo(AiException.Kind.NOT_FOUND);
        assertThatThrownBy(() -> service.listMessages(ds, registrarB, convA.id()))
                .isInstanceOf(AiException.class)
                .extracting(e -> ((AiException) e).kind())
                .isEqualTo(AiException.Kind.NOT_FOUND);
        assertThatThrownBy(() -> service.submitUserPrompt(
                        tenant, ds, registrarB, convA.id(), "Hijack attempt", null, true))
                .isInstanceOf(AiException.class)
                .extracting(e -> ((AiException) e).kind())
                .isEqualTo(AiException.Kind.NOT_FOUND);

        // Registrar A hits per_user_hourly_cap = 1 on their second prompt.
        assertThatThrownBy(() -> service.submitUserPrompt(
                        tenant, ds, registrarA, convA.id(), "Second question over cap", null, true))
                .isInstanceOf(AiException.class)
                .extracting(e -> ((AiException) e).kind())
                .isEqualTo(AiException.Kind.CAP_EXCEEDED);
    }

    @Test
    void districtZdrStatusIsDerivedFromTheInstalledProviderNeverFromTheRequest() {
        AiProvider unverified = new AiProvider() {
            @Override
            public String providerId() {
                return "stub-unverified";
            }

            @Override
            public ZdrStatus zdrStatus() {
                return ZdrStatus.NOT_VERIFIED;
            }

            @Override
            public AiResponse complete(AiRequest request) {
                throw new AssertionError("an unverified provider must never be called");
            }
        };
        AiAssistantService withUnverified =
                new AiAssistantService(() -> List.of(unverified), roles, Duration.ofSeconds(10));

        // An administrator cannot switch AI on over a provider that has not verified ZDR; there is no request
        // field left that could claim otherwise.
        assertThatThrownBy(() -> withUnverified.updateDistrictSettings(
                        ds,
                        districtAdmin,
                        new AiAssistantService.UpdateAiSettingsRequest(
                                true, "stub-unverified", "us-east-1", null, null, null, false)))
                .isInstanceOf(AiException.class)
                .extracting(e -> ((AiException) e).kind())
                .isEqualTo(AiException.Kind.UNAVAILABLE);
        AiDistrictSettings blocked = withUnverified.getDistrictSettings(ds);
        assertThat(blocked.enabled()).isFalse();
        assertThat(blocked.zdrStatus()).isEqualTo("unverified");

        // Saving with AI off records what the provider really is, and never a verification timestamp.
        AiDistrictSettings saved = withUnverified.updateDistrictSettings(
                ds,
                districtAdmin,
                new AiAssistantService.UpdateAiSettingsRequest(
                        false, "stub-unverified", "us-east-1", null, null, null, false));
        assertThat(saved.zdrStatus()).isEqualTo("blocked");
        assertThat(saved.zdrVerifiedAt()).isNull();

        // With a really verified provider, the status and timestamp come from it.
        AiAssistantService withVerified = new AiAssistantService(
                () -> List.of(stubVerifiedProvider(req -> new AiProvider.AiResponse("ok", 1, 1))),
                roles,
                Duration.ofSeconds(10));
        AiDistrictSettings enabled = withVerified.updateDistrictSettings(
                ds,
                districtAdmin,
                new AiAssistantService.UpdateAiSettingsRequest(
                        true, "stub-zdr", "us-east-1", null, null, null, false));
        assertThat(enabled.enabled()).isTrue();
        assertThat(enabled.zdrStatus()).isEqualTo("verified_none");
        assertThat(enabled.zdrVerifiedAt()).isNotNull();
    }

    @Test
    void concurrentCompletionsOfOneConversationCallTheProviderOnce() throws Exception {
        AtomicInteger providerCalls = new AtomicInteger();
        AiProvider slow = stubVerifiedProvider(req -> {
            providerCalls.incrementAndGet();
            try {
                Thread.sleep(400);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new AiProvider.AiResponse("One answer", 10, 5);
        });
        AiAssistantService service = new AiAssistantService(() -> List.of(slow), roles, Duration.ofSeconds(10));
        service.updateDistrictSettings(
                ds,
                districtAdmin,
                new AiAssistantService.UpdateAiSettingsRequest(
                        true, "stub-zdr", "us-east-1", null, null, null, false));

        AiConversation conv = service.submitUserPrompt(tenant, ds, registrarA, null, "Double click", null, false);

        int callers = 4;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<AiMessage>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(() -> {
                    go.await();
                    return service.completePendingTurn(tenant, ds, registrarA, conv.id());
                }));
            }
            go.countDown();
            List<Long> messageIds = new java.util.ArrayList<>();
            for (Future<AiMessage> f : futures) {
                messageIds.add(f.get(20, TimeUnit.SECONDS).id());
            }
            assertThat(messageIds).hasSize(callers).containsOnly(messageIds.getFirst());
        } finally {
            pool.shutdownNow();
        }

        assertThat(providerCalls.get()).as("the provider is called, and paid for, exactly once").isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.ai_messages WHERE role = N'assistant'")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM dbo.ai_usage_ledger WHERE status = N'succeeded'")).isEqualTo(1);
    }

    @Test
    void autowiredProviderDiscoveryRunsOnceNotOnEveryRequest() {
        AtomicInteger discoveries = new AtomicInteger();
        java.util.function.Supplier<List<AiProvider>> memoized = AiAssistantService.memoized(() -> {
            discoveries.incrementAndGet();
            return List.of(stubVerifiedProvider(req -> new AiProvider.AiResponse("x", 1, 1)));
        });
        for (int i = 0; i < 25; i++) {
            assertThat(memoized.get()).hasSize(1);
        }
        assertThat(discoveries.get()).isEqualTo(1);
    }

    // ---- Helpers ----------------------------------------------------------------------------------------

    private static AiProvider stubVerifiedProvider(
            java.util.function.Function<AiProvider.AiRequest, AiProvider.AiResponse> handler) {
        return new AiProvider() {
            @Override
            public String providerId() {
                return "stub-zdr";
            }

            @Override
            public ZdrStatus zdrStatus() {
                return ZdrStatus.VERIFIED;
            }

            @Override
            public AiResponse complete(AiRequest request) {
                return handler.apply(request);
            }
        };
    }

    private static void assign(long userId, String roleKey, Long schoolId) throws SQLException {
        String schoolSql = schoolId == null ? "NULL" : schoolId.toString();
        execute("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                + "SELECT " + userId + ", id, " + schoolSql + " FROM dbo.roles WHERE role_key = N'" + roleKey + "'");
    }

    private static int count(String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static long insert(String sql) throws SQLException {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                keys.next();
                return keys.getLong(1);
            }
        }
    }
}
