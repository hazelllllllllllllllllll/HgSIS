package org.hydrogen.domain.ai;

import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.query.SisQueryResult;
import org.hydrogen.domain.roles.Access;
import org.hydrogen.domain.roles.PermissionCatalog;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.spi.AiProvider;
import org.hydrogen.spi.SpiVersion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Separable Ask AI domain service.
 *
 * <p><b>Physical JAR Omission invariant:</b> This class has zero compile-time or reflective coupling to any
 * concrete vendor provider module. {@link AiProvider} implementations are
 * discovered strictly through optional Spring {@link ObjectProvider} injection and {@link ServiceLoader}.
 * When no {@link AiProvider} JAR is installed on the classpath, the application boots cleanly and every Ask AI
 * operation reports unavailable and fails closed.
 */
@Component
public class AiAssistantService {

    public static final String DATA_QUERY_PERMISSION = "data.query";
    public static final int MAX_PROMPT_LENGTH = 8_000;
    public static final int MAX_TOOL_TURNS = 3;
    public static final int AI_QUERY_ROW_CAP = 50;
    public static final Duration DEFAULT_QUERY_TIMEOUT = Duration.ofSeconds(15);

    private static final String SYSTEM_PROMPT =
            "You are Hydrogen Ask AI, a read-only assistant for school staff. "
                    + "Answer strictly from reporting.* views for students within the signed-in user's reach. "
                    + "If you need data, reply with JSON {\"tool\":\"run_query\",\"sql\":\"SELECT ...\"}.";

    private static final Logger log = LoggerFactory.getLogger(AiAssistantService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<AiProvenanceEntry>> PROVENANCE_LIST = new TypeReference<>() {};
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final Supplier<List<AiProvider>> providerSupplier;
    private final RoleService roles;
    private final AiQueryRunner queryRunner = new AiQueryRunner();
    private final Duration queryTimeout;

    /** One entry per (district, conversation) whose turn is being completed; reference counted so it never leaks. */
    private final ConcurrentHashMap<String, TurnLock> turnLocks = new ConcurrentHashMap<>();

    private static final class TurnLock {
        int holders;
    }

    @Autowired
    public AiAssistantService(ObjectProvider<AiProvider> springProviders, RoleService roles) {
        this(
                memoized(() -> discoverProviders(springProviders, AiAssistantService.class.getClassLoader())),
                roles,
                DEFAULT_QUERY_TIMEOUT);
    }

    /**
     * Constructor for deterministic unit and integration testing (for example, testing an isolated
     * {@link ClassLoader} with zero {@link AiProvider} implementations, or injecting a stub {@link AiProvider}).
     */
    public AiAssistantService(
            Supplier<List<AiProvider>> providerSupplier, RoleService roles, Duration queryTimeout) {
        this.providerSupplier = Objects.requireNonNull(providerSupplier, "providerSupplier");
        this.roles = Objects.requireNonNull(roles, "roles");
        this.queryTimeout = Objects.requireNonNull(queryTimeout, "queryTimeout");
    }

    /** Convenience factory loading providers strictly from the given {@link ClassLoader} via {@link ServiceLoader}. */
    public static AiAssistantService fromClassLoader(ClassLoader classLoader, RoleService roles) {
        Objects.requireNonNull(classLoader, "classLoader");
        return new AiAssistantService(
                () -> discoverFromServiceLoader(classLoader), roles, DEFAULT_QUERY_TIMEOUT);
    }

    // ---- SPI discovery ----------------------------------------------------------------------------------

    /**
     * Discovers the installed providers once. The installed JARs and Spring beans do not change while the
     * process runs, and discovery instantiates every {@link ServiceLoader} entry, so it must not run on every
     * request. Supplied-by-test suppliers are NOT wrapped: they may deliberately change between calls.
     */
    static Supplier<List<AiProvider>> memoized(Supplier<List<AiProvider>> discovery) {
        return new Supplier<>() {
            private volatile List<AiProvider> cached;

            @Override
            public List<AiProvider> get() {
                List<AiProvider> local = cached;
                if (local == null) {
                    synchronized (this) {
                        local = cached;
                        if (local == null) {
                            local = List.copyOf(discovery.get());
                            cached = local;
                        }
                    }
                }
                return local;
            }
        };
    }

    static List<AiProvider> discoverProviders(ObjectProvider<AiProvider> springProviders, ClassLoader classLoader) {
        List<AiProvider> found = new ArrayList<>();
        if (springProviders != null) {
            for (AiProvider bean : springProviders.orderedStream().toList()) {
                if (bean != null && hasCompatibleSpiVersion(bean)) {
                    found.add(bean);
                }
            }
        }
        if (found.isEmpty() && classLoader != null) {
            found.addAll(discoverFromServiceLoader(classLoader));
        }
        return List.copyOf(found);
    }

    static List<AiProvider> discoverFromServiceLoader(ClassLoader classLoader) {
        List<AiProvider> found = new ArrayList<>();
        Iterator<ServiceLoader.Provider<AiProvider>> it =
                ServiceLoader.load(AiProvider.class, classLoader).stream().iterator();
        while (true) {
            ServiceLoader.Provider<AiProvider> entry;
            try {
                if (!it.hasNext()) {
                    break;
                }
                entry = it.next();
            } catch (ServiceConfigurationError | LinkageError | RuntimeException e) {
                log.error("An AiProvider SPI entry could not be read; failing closed for remaining entries", e);
                break;
            }
            try {
                AiProvider provider = entry.get();
                if (provider != null && hasCompatibleSpiVersion(provider)) {
                    found.add(provider);
                }
            } catch (ServiceConfigurationError | LinkageError | RuntimeException e) {
                log.error("AiProvider {} failed during instantiation; skipped", entry.type().getName(), e);
            }
        }
        return List.copyOf(found);
    }

    private static boolean hasCompatibleSpiVersion(AiProvider provider) {
        if (provider.spiVersion() != SpiVersion.CURRENT) {
            log.warn(
                    "AiProvider {} built for SPI version {} (expected {}); skipped",
                    provider.getClass().getName(),
                    provider.spiVersion(),
                    SpiVersion.CURRENT);
            return false;
        }
        return true;
    }

    // ---- District settings & fail-closed ZDR gate -------------------------------------------------------

    public AiDistrictSettings getDistrictSettings(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        ensureSettingsRow(jdbc);
        return jdbc.sql("""
                        SELECT enabled, provider_id, aws_region, zdr_verified_at, zdr_status,
                               daily_token_cap, monthly_budget_cents, per_user_hourly_cap,
                               haiku_why_enabled, updated_by_user_id, updated_at
                        FROM dbo.ai_district_settings
                        WHERE id = 1""")
                .query((rs, n) -> new AiDistrictSettings(
                        rs.getBoolean("enabled"),
                        rs.getString("provider_id"),
                        rs.getString("aws_region"),
                        toInstant(rs.getTimestamp("zdr_verified_at")),
                        rs.getString("zdr_status"),
                        nullableLongCol(rs, "daily_token_cap"),
                        nullableIntCol(rs, "monthly_budget_cents"),
                        nullableIntCol(rs, "per_user_hourly_cap"),
                        rs.getBoolean("haiku_why_enabled"),
                        nullableLongCol(rs, "updated_by_user_id"),
                        toInstant(rs.getTimestamp("updated_at"))))
                .single();
    }

    public record UpdateAiSettingsRequest(
            boolean enabled,
            String providerId,
            String awsRegion,
            Long dailyTokenCap,
            Integer monthlyBudgetCents,
            Integer perUserHourlyCap,
            boolean haikuWhyEnabled) {}

    public AiDistrictSettings updateDistrictSettings(
            DataSource ds, long actorUserId, UpdateAiSettingsRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        Access access = roles.accessOf(ds, actorUserId);
        if (!access.isDistrictAdmin()) {
            throw new AiException(AiException.Kind.FORBIDDEN, "Only district administrators may change AI settings.");
        }

        validateNonNegative("Daily token cap", request.dailyTokenCap());
        validateNonNegative("Monthly budget (cents)", request.monthlyBudgetCents());
        validateNonNegative("Per-user hourly cap", request.perUserHourlyCap());

        String providerId = clean(request.providerId());
        String awsRegion = clean(request.awsRegion());

        // The district's ZDR status is never taken from the request: an administrator typing "verified_none"
        // must not be able to switch student data on. It is read from the provider JAR actually installed.
        Optional<AiProvider> matched = resolveProvider(providerId);
        String zdrStatus = deriveZdrStatus(matched);

        if (request.enabled()) {
            if (matched.isEmpty()) {
                throw new AiException(
                        AiException.Kind.UNAVAILABLE,
                        "Ask AI cannot be enabled because no matching AiProvider JAR is installed.");
            }
            if (!AiDistrictSettings.ZDR_VERIFIED_NONE.equals(zdrStatus)) {
                throw new AiException(
                        AiException.Kind.UNAVAILABLE,
                        "Ask AI cannot be enabled because the installed AiProvider has not verified Zero Data Retention.");
            }
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        ensureSettingsRow(jdbc);
        boolean setVerifiedAt = AiDistrictSettings.ZDR_VERIFIED_NONE.equals(zdrStatus);
        jdbc.sql("""
                        UPDATE dbo.ai_district_settings
                        SET enabled = ?,
                            provider_id = ?,
                            aws_region = ?,
                            zdr_status = ?,
                            zdr_verified_at = CASE
                                WHEN ? = 1 THEN SYSUTCDATETIME()
                                ELSE NULL
                            END,
                            daily_token_cap = ?,
                            monthly_budget_cents = ?,
                            per_user_hourly_cap = ?,
                            haiku_why_enabled = ?,
                            updated_by_user_id = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = 1""")
                .params(
                        request.enabled() ? 1 : 0,
                        param(providerId, Types.NVARCHAR),
                        param(awsRegion, Types.NVARCHAR),
                        zdrStatus,
                        setVerifiedAt ? 1 : 0,
                        param(request.dailyTokenCap(), Types.BIGINT),
                        param(request.monthlyBudgetCents(), Types.INTEGER),
                        param(request.perUserHourlyCap(), Types.INTEGER),
                        request.haikuWhyEnabled() ? 1 : 0,
                        actorUserId)
                .update();

        // Keep dbo.district_modules ('ai_assistant') synchronized when present.
        jdbc.sql("""
                        UPDATE dbo.district_modules
                        SET enabled = ?, updated_by_user_id = ?, updated_at = SYSUTCDATETIME()
                        WHERE module_key = N'ai_assistant'""")
                .params(request.enabled() ? 1 : 0, actorUserId)
                .update();

        return getDistrictSettings(ds);
    }

    /**
     * Evaluates whether Ask AI is operational right now. Fails closed whenever the SPI provider is absent,
     * the provider's own ZDR posture is unverified, the district's {@code zdr_status} is not
     * {@code verified_none}, or {@code enabled = 0}.
     */
    public AiAvailability availability(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        AiDistrictSettings settings = getDistrictSettings(ds);
        Optional<AiProvider> providerOpt = resolveProvider(settings.providerId());

        if (providerOpt.isEmpty()) {
            return new AiAvailability(
                    false,
                    false,
                    null,
                    false,
                    settings.enabled(),
                    settings.isZdrVerifiedNone(),
                    "Ask AI is unavailable because no AI provider JAR is installed.");
        }

        AiProvider provider = providerOpt.get();
        boolean providerZdr =
                provider.zdrStatus() == AiProvider.ZdrStatus.VERIFIED && provider.mayReceiveStudentData();

        if (!providerZdr) {
            return new AiAvailability(
                    false,
                    true,
                    provider.providerId(),
                    false,
                    settings.enabled(),
                    settings.isZdrVerifiedNone(),
                    "Ask AI is blocked because provider '" + provider.providerId()
                            + "' has not verified Zero Data Retention.");
        }
        if (!settings.isZdrVerifiedNone()) {
            return new AiAvailability(
                    false,
                    true,
                    provider.providerId(),
                    true,
                    settings.enabled(),
                    false,
                    "Ask AI is blocked because district Zero Data Retention status is '"
                            + settings.zdrStatus() + "' (requires verified_none).");
        }
        if (!settings.enabled()) {
            return new AiAvailability(
                    false,
                    true,
                    provider.providerId(),
                    true,
                    false,
                    true,
                    "Ask AI is disabled in district settings.");
        }

        return new AiAvailability(
                true,
                true,
                provider.providerId(),
                true,
                true,
                true,
                "Ask AI is enabled with verified Zero Data Retention (" + provider.providerId() + ").");
    }

    public boolean mayUseAi(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        Access access = roles.accessOf(ds, userId);
        return access.grants().stream().anyMatch(g -> g.permissions().contains(DATA_QUERY_PERMISSION));
    }

    public boolean isDistrictAdmin(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        return roles.accessOf(ds, userId).isDistrictAdmin();
    }

    // ---- Conversations & messages (strictly scoped to user_id) ------------------------------------------

    public List<AiConversation> listConversations(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        requireQueryPermission(ds, userId);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, user_id, title, context_json, created_at, updated_at
                        FROM dbo.ai_conversations
                        WHERE user_id = ?
                        ORDER BY updated_at DESC, id DESC""")
                .param(userId)
                .query(AiAssistantService::mapConversation)
                .list();
    }

    public AiConversation getConversation(DataSource ds, long userId, long conversationId) {
        Objects.requireNonNull(ds, "ds");
        requireQueryPermission(ds, userId);
        return findOwnedConversation(JdbcClient.create(ds), userId, conversationId)
                .orElseThrow(() -> new AiException(AiException.Kind.NOT_FOUND, "Conversation not found."));
    }

    public List<AiMessage> listMessages(DataSource ds, long userId, long conversationId) {
        Objects.requireNonNull(ds, "ds");
        requireQueryPermission(ds, userId);
        JdbcClient jdbc = JdbcClient.create(ds);
        if (findOwnedConversation(jdbc, userId, conversationId).isEmpty()) {
            throw new AiException(AiException.Kind.NOT_FOUND, "Conversation not found.");
        }
        return loadMessages(jdbc, conversationId);
    }

    /**
     * Starts a new user-scoped conversation (or appends to {@code existingConversationId} if non-null) and
     * optionally completes the assistant turn immediately. Fails closed before creating or writing anything
     * if the AI provider is absent, disabled, or ZDR is unverified.
     */
    public AiConversation submitUserPrompt(
            TenantDescriptor tenant,
            DataSource ds,
            long userId,
            Long existingConversationId,
            String prompt,
            String contextJson,
            boolean completeNow) {
        Objects.requireNonNull(tenant, "tenant");
        Objects.requireNonNull(ds, "ds");
        requireQueryPermission(ds, userId);

        AiDistrictSettings settings = getDistrictSettings(ds);
        requireActiveVerifiedProvider(ds, settings, userId);
        enforceCaps(ds, settings, userId);

        String cleanedPrompt = clean(prompt);
        if (cleanedPrompt == null) {
            throw new AiException(AiException.Kind.INVALID, "Enter a question for Ask AI.");
        }
        if (cleanedPrompt.length() > MAX_PROMPT_LENGTH) {
            throw new AiException(
                    AiException.Kind.INVALID,
                    "Question is longer than " + MAX_PROMPT_LENGTH + " characters.");
        }
        String validatedContext = validateOptionalJson(contextJson);

        JdbcClient jdbc = JdbcClient.create(ds);
        long conversationId;
        if (existingConversationId != null) {
            AiConversation owned = findOwnedConversation(jdbc, userId, existingConversationId)
                    .orElseThrow(() -> new AiException(AiException.Kind.NOT_FOUND, "Conversation not found."));
            conversationId = owned.id();
            jdbc.sql("UPDATE dbo.ai_conversations SET updated_at = SYSUTCDATETIME() WHERE id = ? AND user_id = ?")
                    .params(conversationId, userId)
                    .update();
        } else {
            String title = deriveTitle(cleanedPrompt);
            conversationId = jdbc.sql("""
                            INSERT INTO dbo.ai_conversations (user_id, title, context_json)
                            VALUES (?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT)""")
                    .params(userId, title, param(validatedContext, Types.NVARCHAR))
                    .query(Long.class)
                    .single();
        }

        jdbc.sql("""
                        INSERT INTO dbo.ai_messages (conversation_id, role, content, sql_provenance_json)
                        VALUES (?, N'user', ?, NULL)""")
                .params(conversationId, cleanedPrompt)
                .update();

        if (completeNow) {
            completePendingTurn(tenant, ds, userId, conversationId);
        }
        return findOwnedConversation(jdbc, userId, conversationId).orElseThrow();
    }

    /**
     * Completes the latest unanswered user message on {@code conversationId} (or returns the latest assistant
     * message if already answered). Always enforces conversation ownership, the fail-closed ZDR gate, and
     * {@code SESSION_CONTEXT(N'sis_ai_mode') = 1} on any reporting query.
     */
    public AiMessage completePendingTurn(
            TenantDescriptor tenant, DataSource ds, long userId, long conversationId) {
        Objects.requireNonNull(tenant, "tenant");
        Objects.requireNonNull(ds, "ds");
        requireQueryPermission(ds, userId);

        // One turn at a time per conversation: a second concurrent request (a double click, a reconnecting
        // stream) waits here, then finds the assistant reply already written and returns it instead of
        // calling the provider, and spending the budget, a second time.
        String key = tenant.slug() + ":" + conversationId;
        TurnLock lock = turnLocks.compute(key, (k, existing) -> {
            TurnLock l = existing == null ? new TurnLock() : existing;
            l.holders++;
            return l;
        });
        try {
            synchronized (lock) {
                return completePendingTurnExclusively(tenant, ds, userId, conversationId);
            }
        } finally {
            turnLocks.compute(key, (k, l) -> l == null || --l.holders <= 0 ? null : l);
        }
    }

    private AiMessage completePendingTurnExclusively(
            TenantDescriptor tenant, DataSource ds, long userId, long conversationId) {
        AiDistrictSettings settings = getDistrictSettings(ds);
        AiProvider provider = requireActiveVerifiedProvider(ds, settings, userId);

        JdbcClient jdbc = JdbcClient.create(ds);
        AiConversation conversation = findOwnedConversation(jdbc, userId, conversationId)
                .orElseThrow(() -> new AiException(AiException.Kind.NOT_FOUND, "Conversation not found."));

        List<AiMessage> messages = loadMessages(jdbc, conversation.id());
        if (messages.isEmpty()) {
            throw new AiException(AiException.Kind.INVALID, "Conversation has no messages.");
        }
        AiMessage last = messages.getLast();
        if (AiMessage.ROLE_ASSISTANT.equals(last.role())) {
            return last;
        }

        enforceCaps(ds, settings, userId);

        List<AiProvenanceEntry> provenance = new ArrayList<>();
        StringBuilder transcript = new StringBuilder();
        for (AiMessage m : messages) {
            if (!AiMessage.ROLE_TOOL.equals(m.role())) {
                transcript.append(m.role().toUpperCase()).append(": ").append(m.content()).append("\n");
            }
        }

        String finalAnswer = null;
        for (int turn = 0; turn < MAX_TOOL_TURNS; turn++) {
            // Re-check provider ZDR posture immediately prior to every outbound call.
            if (!provider.mayReceiveStudentData() || provider.zdrStatus() != AiProvider.ZdrStatus.VERIFIED) {
                recordLedger(jdbc, userId, provider.providerId(), 0, 0, "blocked_zdr");
                throw new AiException(
                        AiException.Kind.UNAVAILABLE,
                        "Ask AI call blocked because provider Zero Data Retention is not verified.");
            }

            AiProvider.AiResponse response;
            try {
                response = provider.complete(new AiProvider.AiRequest(SYSTEM_PROMPT, transcript.toString(), true));
            } catch (RuntimeException e) {
                recordLedger(jdbc, userId, provider.providerId(), 0, 0, "failed");
                throw new AiException(AiException.Kind.UNAVAILABLE, "AI provider failed to complete request.", e);
            }

            recordLedger(
                    jdbc,
                    userId,
                    provider.providerId(),
                    Math.max(0, response.inputTokens()),
                    Math.max(0, response.outputTokens()),
                    "succeeded");

            Optional<String> toolSql = extractToolSql(response.text());
            if (toolSql.isEmpty()) {
                finalAnswer = response.text().isBlank() ? "No matching records were returned." : response.text();
                break;
            }

            String proposedSql = toolSql.get();
            String toolPayloadJson;
            try {
                AiQueryRunner.ExecutedAiQuery executed =
                        queryRunner.execute(tenant, ds, userId, proposedSql, queryTimeout);
                SisQueryResult qr = executed.result();
                // The runner already stopped reading at the cap, so a huge result set was never materialized.
                List<Map<String, Object>> capped = qr.rows();
                provenance.add(new AiProvenanceEntry(
                        executed.normalizedSql(), executed.referencedViews(), capped.size(), executed.truncated()));

                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("ok", true);
                payload.put("sql", executed.normalizedSql());
                payload.put("columns", qr.columns());
                payload.put("rows", capped);
                payload.put("rowCount", capped.size());
                payload.put("truncated", executed.truncated());
                toolPayloadJson = JSON.writeValueAsString(payload);
            } catch (AiException queryRefused) {
                Map<String, Object> errPayload = new LinkedHashMap<>();
                errPayload.put("ok", false);
                errPayload.put("error", queryRefused.getMessage());
                toolPayloadJson = JSON.writeValueAsString(errPayload);
            }

            jdbc.sql("""
                            INSERT INTO dbo.ai_messages (conversation_id, role, content, sql_provenance_json)
                            VALUES (?, N'tool', ?, NULL)""")
                    .params(conversation.id(), toolPayloadJson)
                    .update();
            transcript.append("TOOL_RESULT: ").append(toolPayloadJson).append("\n");
        }

        if (finalAnswer == null) {
            finalAnswer = "Reached the maximum number of reporting lookups for this question.";
        }

        String provenanceJson = provenance.isEmpty() ? null : JSON.writeValueAsString(provenance);
        long messageId = jdbc.sql("""
                        INSERT INTO dbo.ai_messages (conversation_id, role, content, sql_provenance_json)
                        VALUES (?, N'assistant', ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)""")
                .params(conversation.id(), finalAnswer, param(provenanceJson, Types.NVARCHAR))
                .query(Long.class)
                .single();
        jdbc.sql("UPDATE dbo.ai_conversations SET updated_at = SYSUTCDATETIME() WHERE id = ?")
                .param(conversation.id())
                .update();

        return jdbc.sql("""
                        SELECT id, conversation_id, role, content, sql_provenance_json, created_at
                        FROM dbo.ai_messages
                        WHERE id = ?""")
                .param(messageId)
                .query(AiAssistantService::mapMessage)
                .single();
    }

    /**
     * Executes a read-only reporting query in AI mode ({@code SESSION_CONTEXT(N'sis_ai_mode') = 1} and
     * {@code sis_user_id} set read-only as {@code sis_query}) after enforcing the district ZDR/enabled gate,
     * {@code data.query} permission, and {@code TsqlAllowlistValidator}.
     */
    public SisQueryResult executeReportingQuery(
            TenantDescriptor tenant, DataSource ds, long userId, String selectSql) {
        Objects.requireNonNull(tenant, "tenant");
        Objects.requireNonNull(ds, "ds");
        requireQueryPermission(ds, userId);
        AiDistrictSettings settings = getDistrictSettings(ds);
        requireActiveVerifiedProvider(ds, settings, userId);
        return queryRunner.execute(tenant, ds, userId, selectSql, queryTimeout).result();
    }

    // ---- Internal helpers -------------------------------------------------------------------------------

    /** The district ZDR status the installed provider supports; {@code unverified} when there is none. */
    static String deriveZdrStatus(Optional<AiProvider> provider) {
        if (provider.isEmpty()) {
            return AiDistrictSettings.ZDR_UNVERIFIED;
        }
        AiProvider p = provider.get();
        return switch (p.zdrStatus()) {
            case VERIFIED -> p.mayReceiveStudentData()
                    ? AiDistrictSettings.ZDR_VERIFIED_NONE
                    : AiDistrictSettings.ZDR_BLOCKED;
            case NOT_VERIFIED -> AiDistrictSettings.ZDR_BLOCKED;
            case UNKNOWN -> AiDistrictSettings.ZDR_UNVERIFIED;
        };
    }

    private Optional<AiProvider> resolveProvider(String wantedProviderId) {
        List<AiProvider> providers = providerSupplier.get();
        if (providers == null || providers.isEmpty()) {
            return Optional.empty();
        }
        String wanted = clean(wantedProviderId);
        if (wanted == null) {
            return Optional.of(providers.getFirst());
        }
        return providers.stream()
                .filter(p -> p.providerId() != null && p.providerId().equalsIgnoreCase(wanted))
                .findFirst();
    }

    private AiProvider requireActiveVerifiedProvider(DataSource ds, AiDistrictSettings settings, long userId) {
        AiAvailability status = availability(ds);
        if (!status.available()) {
            if (status.providerPresent() && (!status.providerZdrVerified() || !status.districtZdrVerified())) {
                String modelId = status.detectedProviderId() == null ? "unknown" : status.detectedProviderId();
                recordLedger(JdbcClient.create(ds), userId, modelId, 0, 0, "blocked_zdr");
            }
            throw new AiException(AiException.Kind.UNAVAILABLE, status.reason());
        }
        return resolveProvider(settings.providerId())
                .filter(p -> p.zdrStatus() == AiProvider.ZdrStatus.VERIFIED && p.mayReceiveStudentData())
                .orElseThrow(() -> new AiException(AiException.Kind.UNAVAILABLE, "No verified AI provider available."));
    }

    private void requireQueryPermission(DataSource ds, long userId) {
        if (!mayUseAi(ds, userId)) {
            throw new AiException(
                    AiException.Kind.FORBIDDEN,
                    "Your role does not hold permission to use Ask AI (" + DATA_QUERY_PERMISSION + ").");
        }
    }

    private static void enforceCaps(DataSource ds, AiDistrictSettings settings, long userId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        if (settings.perUserHourlyCap() != null) {
            int callsLastHour = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.ai_usage_ledger
                            WHERE user_id = ?
                              AND status = N'succeeded'
                              AND created_at >= DATEADD(HOUR, -1, SYSUTCDATETIME())""")
                    .param(userId)
                    .query(Integer.class)
                    .single();
            if (callsLastHour >= settings.perUserHourlyCap()) {
                recordLedger(
                        jdbc,
                        userId,
                        settings.providerId() == null ? "capped" : settings.providerId(),
                        0,
                        0,
                        "capped");
                throw new AiException(
                        AiException.Kind.CAP_EXCEEDED, "Hourly Ask AI request limit reached for your account.");
            }
        }
        if (settings.dailyTokenCap() != null) {
            long tokensToday = jdbc.sql("""
                            SELECT COALESCE(SUM(CAST(input_tokens AS BIGINT) + CAST(output_tokens AS BIGINT)), 0)
                            FROM dbo.ai_usage_ledger
                            WHERE status = N'succeeded'
                              AND created_at >= CAST(CAST(SYSUTCDATETIME() AS DATE) AS DATETIME2(3))""")
                    .query(Long.class)
                    .single();
            if (tokensToday >= settings.dailyTokenCap()) {
                recordLedger(
                        jdbc,
                        userId,
                        settings.providerId() == null ? "capped" : settings.providerId(),
                        0,
                        0,
                        "capped");
                throw new AiException(
                        AiException.Kind.CAP_EXCEEDED, "District daily Ask AI token cap has been reached.");
            }
        }
    }

    private static void recordLedger(
            JdbcClient jdbc, long userId, String modelId, int inputTokens, int outputTokens, String status) {
        long estimatedMicros = Math.max(0L, inputTokens) * 3L + Math.max(0L, outputTokens) * 15L;
        jdbc.sql("""
                        INSERT INTO dbo.ai_usage_ledger
                            (user_id, feature, model_id, input_tokens, output_tokens, estimated_cost_micros, status)
                        VALUES (?, N'chat', ?, ?, ?, ?, ?)""")
                .params(
                        userId,
                        modelId == null || modelId.isBlank() ? "unknown" : modelId,
                        Math.max(0, inputTokens),
                        Math.max(0, outputTokens),
                        estimatedMicros,
                        status)
                .update();
    }

    private static Optional<String> extractToolSql(String text) {
        if (text == null) {
            return Optional.empty();
        }
        String trimmed = text.trim();
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
            return Optional.empty();
        }
        try {
            Map<String, Object> parsed = JSON.readValue(trimmed, MAP_TYPE);
            if ("run_query".equals(parsed.get("tool")) && parsed.get("sql") instanceof String sql && !sql.isBlank()) {
                return Optional.of(sql);
            }
        } catch (RuntimeException ignored) {
            // Normal natural-language assistant response that happens to start with '{'.
        }
        return Optional.empty();
    }

    private static Optional<AiConversation> findOwnedConversation(JdbcClient jdbc, long userId, long conversationId) {
        return jdbc.sql("""
                        SELECT id, user_id, title, context_json, created_at, updated_at
                        FROM dbo.ai_conversations
                        WHERE id = ? AND user_id = ?""")
                .params(conversationId, userId)
                .query(AiAssistantService::mapConversation)
                .optional();
    }

    private static List<AiMessage> loadMessages(JdbcClient jdbc, long conversationId) {
        return jdbc.sql("""
                        SELECT id, conversation_id, role, content, sql_provenance_json, created_at
                        FROM dbo.ai_messages
                        WHERE conversation_id = ?
                        ORDER BY id ASC""")
                .param(conversationId)
                .query(AiAssistantService::mapMessage)
                .list();
    }

    private static AiConversation mapConversation(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new AiConversation(
                rs.getLong("id"),
                rs.getLong("user_id"),
                rs.getString("title"),
                rs.getString("context_json"),
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at")));
    }

    private static AiMessage mapMessage(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        String provJson = rs.getString("sql_provenance_json");
        List<AiProvenanceEntry> provenance = List.of();
        if (provJson != null && !provJson.isBlank()) {
            try {
                provenance = JSON.readValue(provJson, PROVENANCE_LIST);
            } catch (RuntimeException ignored) {
                provenance = List.of();
            }
        }
        return new AiMessage(
                rs.getLong("id"),
                rs.getLong("conversation_id"),
                rs.getString("role"),
                rs.getString("content"),
                provJson,
                provenance,
                toInstant(rs.getTimestamp("created_at")));
    }

    private static void ensureSettingsRow(JdbcClient jdbc) {
        jdbc.sql("""
                        IF NOT EXISTS (SELECT 1 FROM dbo.ai_district_settings WHERE id = 1)
                            INSERT INTO dbo.ai_district_settings (id) VALUES (1)""")
                .update();
    }

    private static String validateOptionalJson(String json) {
        String cleaned = clean(json);
        if (cleaned == null) {
            return null;
        }
        try {
            JSON.readTree(cleaned);
            return cleaned;
        } catch (RuntimeException e) {
            throw new AiException(AiException.Kind.INVALID, "Context payload is not valid JSON.", e);
        }
    }

    private static String deriveTitle(String prompt) {
        String singleLine = prompt.replaceAll("\\s+", " ").trim();
        return singleLine.length() <= 120 ? singleLine : singleLine.substring(0, 117) + "...";
    }

    private static void validateNonNegative(String label, Number value) {
        if (value != null && value.longValue() < 0L) {
            throw new AiException(AiException.Kind.INVALID, label + " cannot be negative.");
        }
    }

    private static String clean(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static Object param(Object value, int sqlType) {
        return value == null ? new SqlParameterValue(sqlType, null) : value;
    }

    private static Long nullableLongCol(java.sql.ResultSet rs, String col) throws java.sql.SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private static Integer nullableIntCol(java.sql.ResultSet rs, String col) throws java.sql.SQLException {
        int v = rs.getInt(col);
        return rs.wasNull() ? null : v;
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
