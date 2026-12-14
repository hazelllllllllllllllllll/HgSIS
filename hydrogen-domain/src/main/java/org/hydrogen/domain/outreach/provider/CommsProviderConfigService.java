package org.hydrogen.domain.outreach.provider;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.domain.outreach.OutreachDestinationNormalizer;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.SaveSmtpConfigCommand;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.SaveTwilioConfigCommand;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.SmtpConfigView;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.SmtpRuntimeConfig;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TlsMode;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TwilioConfigView;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TwilioRuntimeConfig;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.WrappedDek;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Manages per-district SMTP and Twilio provider configurations in {@code dbo.comms_provider_configs}
 * with AES-256-GCM envelope encryption ({@link DistrictEnvelopeCipher}) and environment-level fallback.
 *
 * <ul>
 *   <li>Strict write-only secret model: {@link #getSmtpConfigView} and {@link #getTwilioConfigView}
 *       NEVER decrypt or expose stored secrets — only {@code hasPassword} / {@code hasAuthToken}.</li>
 *   <li>GCM AAD binds every ciphertext to {@code <districtSlug>|comms_provider_configs|<providerType>}
 *       and purpose {@value #CRYPTO_PURPOSE}; transplanting ciphertext across districts or providers
 *       fails authentication with {@link EnvelopeCryptoException}.</li>
 *   <li>All audited writes execute inside {@link ActorContextConnection} so the V042 trigger writes
 *       {@code actor_user_id} and ONLY {@code secret_ciphertext_sha256} into {@code dbo.record_changes}.</li>
 * </ul>
 */
public class CommsProviderConfigService {

    public static final String CRYPTO_PURPOSE = "comms-provider-secrets";
    private static final int ENVELOPE_SCHEMA_VERSION = 2;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final Pattern TWILIO_SID_PATTERN = Pattern.compile("^AC[0-9a-zA-Z]{32}$");
    private static final Pattern WHITESPACE_OR_CTRL = Pattern.compile("[\\s\\r\\n\\u0000-\\u001F]");
    private static final Pattern CTRL_ONLY = Pattern.compile("[\\r\\n\\u0000-\\u001F]");

    private final CommsAccessService accessService;
    private final Supplier<DistrictEnvelopeCipher> cipherSupplier;
    private final AppLockService appLock;
    private final Environment environment;
    private final ConcurrentHashMap<String, WrappedDek> districtDeks = new ConcurrentHashMap<>();

    public CommsProviderConfigService(
            CommsAccessService accessService,
            DistrictEnvelopeCipher cipher,
            AppLockService appLock,
            Environment environment) {
        this(accessService, () -> Objects.requireNonNull(cipher, "cipher"), appLock, environment);
    }

    public CommsProviderConfigService(
            CommsAccessService accessService,
            Supplier<DistrictEnvelopeCipher> cipherSupplier,
            AppLockService appLock,
            Environment environment) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.cipherSupplier = Objects.requireNonNull(cipherSupplier, "cipherSupplier");
        this.appLock = appLock;
        this.environment = environment;
    }

    /** Exact AAD context string binding a provider secret to its district and provider type. */
    public static String aadContext(String districtSlug, String providerType) {
        return normalizeSlug(districtSlug) + "|comms_provider_configs|"
                + providerType.trim().toLowerCase(Locale.ROOT);
    }

    /** Returns the write-only SMTP configuration view (never decrypts password). */
    public SmtpConfigView getSmtpConfigView(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requireViewAccess(ds, actorUserId);
        boolean envFallback = resolveEnvSmtpConfig().isPresent();
        return loadRawRow(JdbcClient.create(ds), CommsProviderModels.PROVIDER_SMTP)
                .map(row -> new SmtpConfigView(
                        row.enabled(),
                        nonNull(row.host()),
                        row.port() == null ? TlsMode.STARTTLS.defaultPort() : row.port(),
                        row.tlsMode() == null ? CommsProviderModels.TLS_STARTTLS : row.tlsMode(),
                        nonNull(row.username()),
                        nonNull(row.fromAddress()),
                        nonNull(row.fromName()),
                        row.secretCiphertext() != null && !row.secretCiphertext().isBlank(),
                        row.lastTestedAt(),
                        row.lastTestStatus(),
                        row.lastTestMessage(),
                        row.updatedAt(),
                        !row.enabled() && envFallback))
                .orElseGet(() -> SmtpConfigView.unconfigured(envFallback));
    }

    /** Returns the write-only Twilio configuration view (never decrypts auth token). */
    public TwilioConfigView getTwilioConfigView(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requireViewAccess(ds, actorUserId);
        boolean envFallback = resolveEnvTwilioConfig().isPresent();
        return loadRawRow(JdbcClient.create(ds), CommsProviderModels.PROVIDER_TWILIO)
                .map(row -> new TwilioConfigView(
                        row.enabled(),
                        nonNull(row.accountSid()),
                        nonNull(row.fromPhoneE164()),
                        nonNull(row.webhookBaseUrl()),
                        row.secretCiphertext() != null && !row.secretCiphertext().isBlank(),
                        row.lastTestedAt(),
                        row.lastTestStatus(),
                        row.lastTestMessage(),
                        row.updatedAt(),
                        !row.enabled() && envFallback))
                .orElseGet(() -> TwilioConfigView.unconfigured(envFallback));
    }

    /**
     * Validates and saves district SMTP configuration. When {@code writeOnlyPassword} is blank, the
     * existing encrypted {@code secret_ciphertext} and {@code kek_version} are preserved untouched.
     */
    public ServiceResult<SmtpConfigView> saveSmtpConfig(
            DataSource ds, String districtSlug, long actorUserId, SaveSmtpConfigCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        accessService.requireManageAccess(ds, actorUserId);
        String slug = normalizeSlug(districtSlug);

        List<Problem> problems = new ArrayList<>();
        String host = trimToNull(cmd.host());
        String username = trimToNull(cmd.username());
        String fromAddressRaw = trimToNull(cmd.fromAddress());
        String fromName = trimToNull(cmd.fromName());

        TlsMode tlsMode = TlsMode.parse(cmd.tlsMode());
        if (tlsMode == null) {
            if (cmd.tlsMode() == null || cmd.tlsMode().isBlank()) {
                tlsMode = TlsMode.STARTTLS;
            } else {
                problems.add(Problem.of("tlsMode", "Select STARTTLS or SMTPS. Plaintext SMTP is not allowed."));
            }
        }
        int port = cmd.port() != null ? cmd.port() : (tlsMode != null ? tlsMode.defaultPort() : 587);
        if (port < 1 || port > 65535) {
            problems.add(Problem.of("port", "Enter a valid TCP port between 1 and 65535."));
        }
        if (host != null && (host.length() > 255 || WHITESPACE_OR_CTRL.matcher(host).find())) {
            problems.add(Problem.of("host", "Enter a valid SMTP host name without spaces or control characters."));
        }
        if (username != null && (username.length() > 255 || CTRL_ONLY.matcher(username).find())) {
            problems.add(Problem.of("username", "SMTP username must be at most 255 characters without line breaks."));
        }
        if (fromName != null && (fromName.length() > 160 || CTRL_ONLY.matcher(fromName).find())) {
            problems.add(Problem.of("fromName", "From display name must be at most 160 characters without line breaks."));
        }

        String normalizedFrom = null;
        if (fromAddressRaw != null) {
            Optional<String> emailOpt = OutreachDestinationNormalizer.normalizeEmail(fromAddressRaw);
            if (emailOpt.isEmpty() || CTRL_ONLY.matcher(fromAddressRaw).find()) {
                problems.add(Problem.of("fromAddress", "Enter a valid From email address."));
            } else {
                normalizedFrom = emailOpt.get();
            }
        }
        if (cmd.enabled()) {
            if (host == null) {
                problems.add(Problem.of("host", "SMTP host is required when live SMTP delivery is enabled."));
            }
            if (normalizedFrom == null) {
                problems.add(Problem.of("fromAddress", "From address is required when live SMTP delivery is enabled."));
            }
        }
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }

        String cleanHost = host;
        String cleanUser = username;
        String cleanFrom = normalizedFrom;
        String cleanFromName = fromName;
        TlsMode finalTlsMode = tlsMode;
        String rawSecret = (cmd.writeOnlyPassword() == null || cmd.writeOnlyPassword().isBlank())
                ? null
                : cmd.writeOnlyPassword();

        String newCiphertext = null;
        String newKekVersion = null;
        if (rawSecret != null) {
            EncryptedSecret enc = encryptSecret(slug, CommsProviderModels.PROVIDER_SMTP, rawSecret);
            newCiphertext = enc.envelope();
            newKekVersion = enc.kekVersion();
        }
        String finalNewCiphertext = newCiphertext;
        String finalNewKekVersion = newKekVersion;

        withProviderLock(ds, CommsProviderModels.PROVIDER_SMTP, actorUserId, jdbc -> {
            Optional<RawProviderRow> existing = loadRawRow(jdbc, CommsProviderModels.PROVIDER_SMTP);
            String effectiveCipher = finalNewCiphertext != null
                    ? finalNewCiphertext
                    : existing.map(RawProviderRow::secretCiphertext).orElse(null);
            String effectiveKek = finalNewKekVersion != null
                    ? finalNewKekVersion
                    : existing.map(RawProviderRow::kekVersion).orElse(null);

            if (existing.isEmpty()) {
                jdbc.sql("""
                        INSERT INTO dbo.comms_provider_configs
                            (provider_type, enabled, host, port, tls_mode, username, from_address, from_name,
                             secret_ciphertext, kek_version, updated_by_user_id)
                        VALUES (N'smtp', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)
                        .params(
                                cmd.enabled(),
                                nullable(cleanHost, Types.NVARCHAR),
                                port,
                                finalTlsMode.dbValue(),
                                nullable(cleanUser, Types.NVARCHAR),
                                nullable(cleanFrom, Types.NVARCHAR),
                                nullable(cleanFromName, Types.NVARCHAR),
                                nullable(effectiveCipher, Types.NVARCHAR),
                                nullable(effectiveKek, Types.NVARCHAR),
                                actorUserId)
                        .update();
            } else {
                jdbc.sql("""
                        UPDATE dbo.comms_provider_configs
                        SET enabled = ?,
                            host = ?,
                            port = ?,
                            tls_mode = ?,
                            username = ?,
                            from_address = ?,
                            from_name = ?,
                            secret_ciphertext = ?,
                            kek_version = ?,
                            updated_by_user_id = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE provider_type = N'smtp'
                        """)
                        .params(
                                cmd.enabled(),
                                nullable(cleanHost, Types.NVARCHAR),
                                port,
                                finalTlsMode.dbValue(),
                                nullable(cleanUser, Types.NVARCHAR),
                                nullable(cleanFrom, Types.NVARCHAR),
                                nullable(cleanFromName, Types.NVARCHAR),
                                nullable(effectiveCipher, Types.NVARCHAR),
                                nullable(effectiveKek, Types.NVARCHAR),
                                actorUserId)
                        .update();
            }
            return null;
        });

        return ServiceResult.ok(getSmtpConfigView(ds, actorUserId));
    }

    /**
     * Validates and saves district Twilio configuration. When {@code writeOnlyAuthToken} is blank,
     * the existing encrypted {@code secret_ciphertext} and {@code kek_version} are preserved untouched.
     */
    public ServiceResult<TwilioConfigView> saveTwilioConfig(
            DataSource ds, String districtSlug, long actorUserId, SaveTwilioConfigCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        accessService.requireManageAccess(ds, actorUserId);
        String slug = normalizeSlug(districtSlug);

        List<Problem> problems = new ArrayList<>();
        String accountSid = trimToNull(cmd.accountSid());
        String fromPhoneRaw = trimToNull(cmd.fromPhoneE164());
        String webhookBaseUrl = trimToNull(cmd.webhookBaseUrl());

        if (accountSid != null && !TWILIO_SID_PATTERN.matcher(accountSid).matches()) {
            problems.add(Problem.of("accountSid", "Account SID must start with AC followed by 32 characters."));
        }
        String normalizedPhone = null;
        if (fromPhoneRaw != null) {
            Optional<String> phoneOpt = OutreachDestinationNormalizer.normalizePhone(fromPhoneRaw);
            if (phoneOpt.isEmpty()) {
                problems.add(Problem.of("fromPhoneE164", "Enter a valid E.164 phone number (for example +17345550100)."));
            } else {
                normalizedPhone = phoneOpt.get();
            }
        }
        if (webhookBaseUrl != null) {
            webhookBaseUrl = webhookBaseUrl.replaceAll("/+$", "");
            boolean validScheme = webhookBaseUrl.startsWith("https://")
                    || webhookBaseUrl.startsWith("http://127.0.0.1")
                    || webhookBaseUrl.startsWith("http://localhost");
            if (!validScheme || webhookBaseUrl.length() > 512
                    || WHITESPACE_OR_CTRL.matcher(webhookBaseUrl).find()) {
                problems.add(Problem.of("webhookBaseUrl", "Webhook base URL must be a valid https:// origin."));
            }
        }

        Optional<RawProviderRow> preCheck = loadRawRow(JdbcClient.create(ds), CommsProviderModels.PROVIDER_TWILIO);
        boolean hasExistingToken = preCheck.map(r -> r.secretCiphertext() != null && !r.secretCiphertext().isBlank())
                .orElse(false);
        String rawSecret = (cmd.writeOnlyAuthToken() == null || cmd.writeOnlyAuthToken().isBlank())
                ? null
                : cmd.writeOnlyAuthToken().trim();

        if (cmd.enabled()) {
            if (accountSid == null) {
                problems.add(Problem.of("accountSid", "Account SID is required when live Twilio delivery is enabled."));
            }
            if (normalizedPhone == null) {
                problems.add(Problem.of("fromPhoneE164", "From phone number is required when live Twilio delivery is enabled."));
            }
            if (rawSecret == null && !hasExistingToken) {
                problems.add(Problem.of("authToken", "Auth token is required to enable live Twilio delivery."));
            }
        }
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }

        String finalSid = accountSid;
        String finalPhone = normalizedPhone;
        String finalWebhookBase = webhookBaseUrl;
        String newCiphertext = null;
        String newKekVersion = null;
        if (rawSecret != null) {
            EncryptedSecret enc = encryptSecret(slug, CommsProviderModels.PROVIDER_TWILIO, rawSecret);
            newCiphertext = enc.envelope();
            newKekVersion = enc.kekVersion();
        }
        String finalNewCiphertext = newCiphertext;
        String finalNewKekVersion = newKekVersion;

        withProviderLock(ds, CommsProviderModels.PROVIDER_TWILIO, actorUserId, jdbc -> {
            Optional<RawProviderRow> existing = loadRawRow(jdbc, CommsProviderModels.PROVIDER_TWILIO);
            String effectiveCipher = finalNewCiphertext != null
                    ? finalNewCiphertext
                    : existing.map(RawProviderRow::secretCiphertext).orElse(null);
            String effectiveKek = finalNewKekVersion != null
                    ? finalNewKekVersion
                    : existing.map(RawProviderRow::kekVersion).orElse(null);

            if (existing.isEmpty()) {
                jdbc.sql("""
                        INSERT INTO dbo.comms_provider_configs
                            (provider_type, enabled, account_sid, from_phone_e164, webhook_base_url,
                             secret_ciphertext, kek_version, updated_by_user_id)
                        VALUES (N'twilio', ?, ?, ?, ?, ?, ?, ?)
                        """)
                        .params(
                                cmd.enabled(),
                                nullable(finalSid, Types.NVARCHAR),
                                nullable(finalPhone, Types.NVARCHAR),
                                nullable(finalWebhookBase, Types.NVARCHAR),
                                nullable(effectiveCipher, Types.NVARCHAR),
                                nullable(effectiveKek, Types.NVARCHAR),
                                actorUserId)
                        .update();
            } else {
                jdbc.sql("""
                        UPDATE dbo.comms_provider_configs
                        SET enabled = ?,
                            account_sid = ?,
                            from_phone_e164 = ?,
                            webhook_base_url = ?,
                            secret_ciphertext = ?,
                            kek_version = ?,
                            updated_by_user_id = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE provider_type = N'twilio'
                        """)
                        .params(
                                cmd.enabled(),
                                nullable(finalSid, Types.NVARCHAR),
                                nullable(finalPhone, Types.NVARCHAR),
                                nullable(finalWebhookBase, Types.NVARCHAR),
                                nullable(effectiveCipher, Types.NVARCHAR),
                                nullable(effectiveKek, Types.NVARCHAR),
                                actorUserId)
                        .update();
            }
            return null;
        });

        return ServiceResult.ok(getTwilioConfigView(ds, actorUserId));
    }

    /**
     * Resolves the active SMTP configuration for runtime dispatch: per-district DB config
     * ({@code enabled = 1}) first, falling back to {@code hydrogen.comms.smtp.*} environment settings.
     */
    public Optional<SmtpRuntimeConfig> resolveEffectiveSmtpConfig(DataSource ds, String districtSlug) {
        if (ds != null && districtSlug != null && !districtSlug.isBlank()) {
            String slug = normalizeSlug(districtSlug);
            Optional<RawProviderRow> rowOpt = loadRawRow(JdbcClient.create(ds), CommsProviderModels.PROVIDER_SMTP);
            if (rowOpt.isPresent()) {
                RawProviderRow row = rowOpt.get();
                if (row.enabled() && row.host() != null && !row.host().isBlank()
                        && row.fromAddress() != null && !row.fromAddress().isBlank()) {
                    TlsMode mode = TlsMode.parse(row.tlsMode());
                    if (mode == null) {
                        mode = TlsMode.STARTTLS;
                    }
                    int port = row.port() != null ? row.port() : mode.defaultPort();
                    String password = (row.secretCiphertext() != null && !row.secretCiphertext().isBlank())
                            ? decryptSecret(row.secretCiphertext(), slug, CommsProviderModels.PROVIDER_SMTP, row.kekVersion())
                            : null;
                    return Optional.of(new SmtpRuntimeConfig(
                            CommsProviderModels.EVENT_PROVIDER_SMTP,
                            row.host(),
                            port,
                            mode,
                            row.username(),
                            password,
                            row.fromAddress(),
                            row.fromName()));
                }
            }
        }
        return resolveEnvSmtpConfig();
    }

    /**
     * Resolves the active Twilio configuration for runtime dispatch & webhook signature verification:
     * per-district DB config ({@code enabled = 1}) first, falling back to {@code hydrogen.comms.twilio.*}.
     */
    public Optional<TwilioRuntimeConfig> resolveEffectiveTwilioConfig(DataSource ds, String districtSlug) {
        String apiBaseOverride = envProp("hydrogen.comms.twilio.api-base-url");
        if (ds != null && districtSlug != null && !districtSlug.isBlank()) {
            String slug = normalizeSlug(districtSlug);
            Optional<RawProviderRow> rowOpt = loadRawRow(JdbcClient.create(ds), CommsProviderModels.PROVIDER_TWILIO);
            if (rowOpt.isPresent()) {
                RawProviderRow row = rowOpt.get();
                if (row.enabled() && row.accountSid() != null && !row.accountSid().isBlank()
                        && row.fromPhoneE164() != null && !row.fromPhoneE164().isBlank()
                        && row.secretCiphertext() != null && !row.secretCiphertext().isBlank()) {
                    String authToken = decryptSecret(
                            row.secretCiphertext(), slug, CommsProviderModels.PROVIDER_TWILIO, row.kekVersion());
                    return Optional.of(new TwilioRuntimeConfig(
                            CommsProviderModels.EVENT_PROVIDER_TWILIO,
                            row.accountSid(),
                            authToken,
                            row.fromPhoneE164(),
                            row.webhookBaseUrl(),
                            apiBaseOverride));
                }
            }
        }
        return resolveEnvTwilioConfig();
    }

    public boolean hasEnvSmtpFallback() {
        return resolveEnvSmtpConfig().isPresent();
    }

    /** Records the latest test-dispatch result on {@code dbo.comms_provider_configs} (sanitized, max 400 chars). */
    public void recordTestOutcome(
            DataSource ds, long actorUserId, String providerType, boolean succeeded, String rawSummary) {
        Objects.requireNonNull(ds, "ds");
        String status = succeeded ? CommsProviderModels.TEST_SUCCEEDED : CommsProviderModels.TEST_FAILED;
        String cleanSummary = CommsDeliveryEventService.sanitizeSummary(rawSummary);
        withProviderLock(ds, providerType, actorUserId, jdbc -> {
            jdbc.sql("""
                    UPDATE dbo.comms_provider_configs
                    SET last_tested_at = SYSUTCDATETIME(),
                        last_test_status = ?,
                        last_test_message = ?,
                        updated_by_user_id = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE provider_type = ?
                    """)
                    .params(
                            status,
                            nullable(cleanSummary, Types.NVARCHAR),
                            actorUserId > 0 ? actorUserId : new SqlParameterValue(Types.BIGINT, null),
                            providerType)
                    .update();
            return null;
        });
    }

    /** Decrypts a stored secret envelope verifying exact district slug, purpose, KEK version, and provider AAD. */
    public String decryptSecret(
            String storedCiphertext,
            String expectedDistrictSlug,
            String expectedProviderType,
            String expectedKekVersion) {
        if (storedCiphertext == null || storedCiphertext.isBlank()) {
            throw new EnvelopeCryptoException("Provider secret ciphertext is empty");
        }
        String slug = normalizeSlug(expectedDistrictSlug);
        JsonNode root;
        try {
            root = JSON.readTree(storedCiphertext);
        } catch (RuntimeException e) {
            throw new EnvelopeCryptoException("Provider secret ciphertext envelope is malformed", e);
        }
        if (root == null || root.path("v").asInt(-1) != ENVELOPE_SCHEMA_VERSION) {
            throw new EnvelopeCryptoException("Unsupported provider secret ciphertext version");
        }
        String encodedDek = root.path("dek").asString(null);
        String encodedCt = root.path("ct").asString(null);
        if (encodedDek == null || encodedCt == null) {
            throw new EnvelopeCryptoException("Provider secret ciphertext envelope missing required fields");
        }
        WrappedDek dek = WrappedDek.decode(encodedDek);
        if (!dek.districtSlug().equals(slug)
                || !CRYPTO_PURPOSE.equals(dek.purpose())
                || (expectedKekVersion != null && !dek.kekVersion().equals(expectedKekVersion))) {
            throw new EnvelopeCryptoException(
                    "Authentication failed: wrong key, wrong district binding, or corrupted secret");
        }
        byte[] ctBytes;
        try {
            ctBytes = Base64.getUrlDecoder().decode(encodedCt);
        } catch (IllegalArgumentException e) {
            throw new EnvelopeCryptoException("Provider secret ciphertext is not valid base64url", e);
        }
        String expectedContext = aadContext(slug, expectedProviderType);
        byte[] plainBytes = cipher().decrypt(dek, ctBytes, expectedContext);
        return new String(plainBytes, StandardCharsets.UTF_8);
    }

    private EncryptedSecret encryptSecret(String districtSlug, String providerType, String plaintext) {
        DistrictEnvelopeCipher activeCipher = cipher();
        WrappedDek dek = districtDeks.compute(districtSlug, (slug, existing) -> {
            if (existing == null || activeCipher.needsRewrap(existing)) {
                return activeCipher.generateDek(slug, CRYPTO_PURPOSE);
            }
            return existing;
        });
        String context = aadContext(districtSlug, providerType);
        byte[] encryptedBytes = activeCipher.encrypt(dek, plaintext.getBytes(StandardCharsets.UTF_8), context);
        ObjectNode node = JSON.createObjectNode();
        node.put("v", ENVELOPE_SCHEMA_VERSION);
        node.put("dek", dek.encode());
        node.put("ct", Base64.getUrlEncoder().withoutPadding().encodeToString(encryptedBytes));
        return new EncryptedSecret(JSON.writeValueAsString(node), dek.kekVersion());
    }

    private DistrictEnvelopeCipher cipher() {
        return Objects.requireNonNull(cipherSupplier.get(), "commsProviderCipher");
    }

    private Optional<SmtpRuntimeConfig> resolveEnvSmtpConfig() {
        if (environment == null || !environment.getProperty("hydrogen.comms.smtp.enabled", Boolean.class, false)) {
            return Optional.empty();
        }
        String host = envProp("hydrogen.comms.smtp.host");
        String fromAddress = envProp("hydrogen.comms.smtp.from-address");
        if (host == null || fromAddress == null) {
            return Optional.empty();
        }
        TlsMode mode = TlsMode.parse(envProp("hydrogen.comms.smtp.tls-mode"));
        if (mode == null) {
            mode = TlsMode.STARTTLS;
        }
        Integer port = environment.getProperty("hydrogen.comms.smtp.port", Integer.class, mode.defaultPort());
        return Optional.of(new SmtpRuntimeConfig(
                CommsProviderModels.EVENT_PROVIDER_ENV_SMTP,
                host,
                port == null ? mode.defaultPort() : port,
                mode,
                envProp("hydrogen.comms.smtp.username"),
                envProp("hydrogen.comms.smtp.password"),
                fromAddress,
                envProp("hydrogen.comms.smtp.from-name")));
    }

    private Optional<TwilioRuntimeConfig> resolveEnvTwilioConfig() {
        if (environment == null || !environment.getProperty("hydrogen.comms.twilio.enabled", Boolean.class, false)) {
            return Optional.empty();
        }
        String sid = envProp("hydrogen.comms.twilio.account-sid");
        String token = envProp("hydrogen.comms.twilio.auth-token");
        String fromPhone = envProp("hydrogen.comms.twilio.from-phone-e164");
        if (sid == null || token == null || fromPhone == null) {
            return Optional.empty();
        }
        return Optional.of(new TwilioRuntimeConfig(
                CommsProviderModels.EVENT_PROVIDER_ENV_TWILIO,
                sid,
                token,
                fromPhone,
                envProp("hydrogen.comms.twilio.webhook-base-url"),
                envProp("hydrogen.comms.twilio.api-base-url")));
    }

    private String envProp(String key) {
        return environment == null ? null : trimToNull(environment.getProperty(key));
    }

    private Optional<RawProviderRow> loadRawRow(JdbcClient jdbc, String providerType) {
        return jdbc.sql("""
                        SELECT id, provider_type, enabled, host, port, tls_mode, username, from_address,
                               from_name, account_sid, from_phone_e164, webhook_base_url,
                               secret_ciphertext, kek_version, last_tested_at, last_test_status,
                               last_test_message, updated_at
                        FROM dbo.comms_provider_configs
                        WHERE provider_type = ?
                        """)
                .param(providerType)
                .query((rs, n) -> {
                    int rawPort = rs.getInt("port");
                    Integer port = rs.wasNull() ? null : rawPort;
                    Timestamp lastTested = rs.getTimestamp("last_tested_at");
                    Timestamp updated = rs.getTimestamp("updated_at");
                    return new RawProviderRow(
                            rs.getLong("id"),
                            rs.getString("provider_type"),
                            rs.getBoolean("enabled"),
                            rs.getString("host"),
                            port,
                            rs.getString("tls_mode"),
                            rs.getString("username"),
                            rs.getString("from_address"),
                            rs.getString("from_name"),
                            rs.getString("account_sid"),
                            rs.getString("from_phone_e164"),
                            rs.getString("webhook_base_url"),
                            rs.getString("secret_ciphertext"),
                            rs.getString("kek_version"),
                            lastTested == null ? null : lastTested.toInstant(),
                            rs.getString("last_test_status"),
                            rs.getString("last_test_message"),
                            updated == null ? null : updated.toInstant());
                })
                .optional();
    }

    private <T> T withProviderLock(
            DataSource ds,
            String providerType,
            long actorUserId,
            java.util.function.Function<JdbcClient, T> work) {
        String lockKey = "comms:provider-config:" + providerType;
        if (appLock != null) {
            return appLock.withTransactionLock(ds, lockKey, 5, jdbc -> runAudited(ds, actorUserId, () -> work.apply(jdbc)));
        }
        return runAudited(ds, actorUserId, () -> work.apply(JdbcClient.create(ds)));
    }

    private static <T> T runAudited(DataSource ds, long actorUserId, Supplier<T> work) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return new TransactionTemplate(new DataSourceTransactionManager(ds))
                    .execute(status -> runAudited(ds, actorUserId, work));
        }
        if (actorUserId <= 0) {
            return work.get();
        }
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.get());
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Setting communications audit actor", null, e);
        }
    }

    private record EncryptedSecret(String envelope, String kekVersion) {}

    private record RawProviderRow(
            long id,
            String providerType,
            boolean enabled,
            String host,
            Integer port,
            String tlsMode,
            String username,
            String fromAddress,
            String fromName,
            String accountSid,
            String fromPhoneE164,
            String webhookBaseUrl,
            String secretCiphertext,
            String kekVersion,
            Instant lastTestedAt,
            String lastTestStatus,
            String lastTestMessage,
            Instant updatedAt) {}

    private static String normalizeSlug(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("District slug is required");
        }
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }

    private static Object nullable(Object value, int sqlType) {
        return value == null ? new SqlParameterValue(sqlType, null) : value;
    }
}
