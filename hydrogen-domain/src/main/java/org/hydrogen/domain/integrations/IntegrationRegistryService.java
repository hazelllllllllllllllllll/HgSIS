package org.hydrogen.domain.integrations;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.hydrogen.domain.integrations.IntegrationModels.DataFlowSpec;
import org.hydrogen.domain.integrations.IntegrationModels.MappingRuleSpec;
import org.hydrogen.domain.integrations.IntegrationModels.ServiceCatalogEntry;
import org.hydrogen.spi.LoadedPlugins;
import org.hydrogen.spi.PluginDescriptor;
import org.hydrogen.spi.integrations.IntegrationCategory;
import org.hydrogen.spi.integrations.IntegrationDescriptor;
import org.hydrogen.spi.integrations.IntegrationHealthProbe;

/**
 * Registry of all built-in external service descriptors and signed SPI connector plugins.
 *
 * <p>Enforces two non-negotiable UI/accessibility invariants for every registered service:
 * <ol>
 *   <li><b>WCAG 2.1 AA contrast &ge; 4.5:1 against {@code #FFFFFF}:</b> any out-of-spec or malformed
 *       banner color falls back to {@link #FALLBACK_BANNER_HEX} ({@code #005B9E}, 7.02:1).</li>
 *   <li><b>Teal lock:</b> {@code #007278} and {@code #077568} are reserved exclusively for audited
 *       Tier-3 confidential compartments and are rejected if supplied by any plugin.</li>
 * </ol>
 */
public class IntegrationRegistryService {

    public static final String FALLBACK_BANNER_HEX = "#005B9E";
    public static final double MIN_BANNER_CONTRAST = 4.5;

    private static final Pattern HEX_COLOR = Pattern.compile("^#[0-9A-Fa-f]{6}$");
    private static final Set<String> RESERVED_TEAL_HEX = Set.of("#007278", "#077568", "#055B51", "#00634C");

    /** 8 deterministic non-teal monogram banner fills (6.84:1 to 11.69:1 against #FFFFFF). */
    public static final List<String> MONOGRAM_BANNER_HEX = List.of(
            "#005B9E", "#22467B", "#1A5C38", "#662E62",
            "#4A2474", "#9D3216", "#8F4700", "#455360");

    private static final Map<String, String> BUILT_IN_BRAND_CLASSES = Map.ofEntries(
            Map.entry("canvas", "int-brand--canvas"),
            Map.entry("bedrock", "int-brand--bedrock"),
            Map.entry("twilio", "int-brand--twilio"),
            Map.entry("google", "int-brand--google"),
            Map.entry("entra", "int-brand--entra"),
            Map.entry("cepi", "int-brand--cepi"),
            Map.entry("mcir", "int-brand--mcir"),
            Map.entry("wayne", "int-brand--wayne"),
            Map.entry("webhooks", "int-brand--webhooks"),
            Map.entry("county_hub", "int-brand--county-hub"),
            Map.entry("clever", "int-brand--clever"),
            Map.entry("revtrak", "int-brand--revtrak"),
            Map.entry("traversa", "int-brand--traversa"));

    private final Map<String, ServiceCatalogEntry> entries = new LinkedHashMap<>();
    private final Map<String, IntegrationHealthProbe> probes = new LinkedHashMap<>();
    private final Path pluginDirectory;

    public IntegrationRegistryService() {
        this(List.of(), null, null);
    }

    public IntegrationRegistryService(
            Collection<IntegrationHealthProbe> registeredProbes,
            LoadedPlugins loadedPlugins,
            Path pluginDirectory) {
        this.pluginDirectory = pluginDirectory;

        Map<String, PluginDescriptor> loadedJarsByName = new LinkedHashMap<>();
        if (loadedPlugins != null) {
            for (PluginDescriptor pd : loadedPlugins.plugins()) {
                loadedJarsByName.put(pd.fileName().toLowerCase(Locale.ROOT), pd);
            }
        }

        for (BuiltInSpec spec : builtInSpecs()) {
            IntegrationDescriptor d = spec.descriptor();
            String validBanner = validateBannerColor(d.bannerColorHex());
            boolean jarInstalled = !d.requiresPluginJar();
            boolean jarVerified = !d.requiresPluginJar();
            String jarFile = d.expectedPluginJarName();
            if (d.requiresPluginJar() && jarFile != null) {
                PluginDescriptor loaded = loadedJarsByName.get(jarFile.toLowerCase(Locale.ROOT));
                if (loaded != null) {
                    jarInstalled = true;
                    jarVerified = true;
                } else if (pluginDirectory != null && Files.isRegularFile(pluginDirectory.resolve(jarFile))) {
                    jarInstalled = true;
                    jarVerified = false;
                }
            }
            String cssClass = BUILT_IN_BRAND_CLASSES.getOrDefault(d.serviceKey(), monogramBrandClass(d.serviceKey()));
            entries.put(d.serviceKey(), new ServiceCatalogEntry(
                    d, validBanner, cssClass, jarInstalled, jarVerified, jarFile, spec.flows(), spec.mappingRule()));
        }

        if (registeredProbes != null) {
            for (IntegrationHealthProbe probe : registeredProbes) {
                registerProbe(probe, false);
            }
        }
        if (loadedPlugins != null) {
            for (IntegrationHealthProbe probe : loadedPlugins.services(IntegrationHealthProbe.class)) {
                registerProbe(probe, true);
            }
        }
    }

    private void registerProbe(IntegrationHealthProbe probe, boolean fromSignedPlugin) {
        if (probe == null || probe.serviceKey() == null || probe.serviceKey().isBlank()) {
            return;
        }
        String key = probe.serviceKey().trim().toLowerCase(Locale.ROOT);
        probes.put(key, probe);
        IntegrationDescriptor supplied = probe.descriptor();
        if (supplied != null && !entries.containsKey(key)) {
            String validBanner = validateBannerColor(supplied.bannerColorHex());
            String cssClass = BUILT_IN_BRAND_CLASSES.getOrDefault(key, monogramBrandClass(key));
            entries.put(key, new ServiceCatalogEntry(
                    supplied,
                    validBanner,
                    cssClass,
                    true,
                    fromSignedPlugin || !supplied.requiresPluginJar(),
                    supplied.expectedPluginJarName(),
                    List.of(new DataFlowSpec("Hydrogen SIS", supplied.directionLabel(), supplied.displayName())),
                    new MappingRuleSpec("student.opaque_sis_id", "Current active school year", "Hydrogen SIS is source of truth")));
        } else if (entries.containsKey(key) && fromSignedPlugin) {
            ServiceCatalogEntry existing = entries.get(key);
            entries.put(key, new ServiceCatalogEntry(
                    existing.descriptor(),
                    existing.effectiveBannerColorHex(),
                    existing.brandCssClass(),
                    true,
                    true,
                    existing.pluginJarFileName(),
                    existing.dataFlows(),
                    existing.mappingRule()));
        }
    }

    public List<ServiceCatalogEntry> listAll() {
        return List.copyOf(entries.values());
    }

    public Optional<ServiceCatalogEntry> findByKey(String serviceKey) {
        if (serviceKey == null || serviceKey.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(entries.get(serviceKey.trim().toLowerCase(Locale.ROOT)));
    }

    public ServiceCatalogEntry requireByKey(String serviceKey) {
        return findByKey(serviceKey)
                .orElseThrow(() -> new IllegalArgumentException("Unknown integration service: " + serviceKey));
    }

    public Optional<IntegrationHealthProbe> findProbe(String serviceKey) {
        if (serviceKey == null || serviceKey.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(probes.get(serviceKey.trim().toLowerCase(Locale.ROOT)));
    }

    public Path pluginDirectory() {
        return pluginDirectory;
    }

    /**
     * Validates a candidate banner background hex color against WCAG 2.1 AA (&ge; 4.5:1 against {@code #FFFFFF})
     * and the Tier-3 teal lock. Returns {@link #FALLBACK_BANNER_HEX} if invalid, teal, or below contrast floor.
     */
    public static String validateBannerColor(String candidateHex) {
        if (candidateHex == null || !HEX_COLOR.matcher(candidateHex.trim()).matches()) {
            return FALLBACK_BANNER_HEX;
        }
        String normalized = candidateHex.trim().toUpperCase(Locale.ROOT);
        if (RESERVED_TEAL_HEX.contains(normalized)) {
            return FALLBACK_BANNER_HEX;
        }
        if (contrastRatio("#FFFFFF", normalized) < MIN_BANNER_CONTRAST) {
            return FALLBACK_BANNER_HEX;
        }
        return normalized;
    }

    /** WCAG 2.1 sRGB contrast ratio between two {@code #RRGGBB} colors. */
    public static double contrastRatio(String hexA, String hexB) {
        double lumA = relativeLuminance(hexA);
        double lumB = relativeLuminance(hexB);
        return (Math.max(lumA, lumB) + 0.05) / (Math.min(lumA, lumB) + 0.05);
    }

    private static double relativeLuminance(String hex) {
        Objects.requireNonNull(hex, "hex");
        String h = hex.trim();
        if (!HEX_COLOR.matcher(h).matches()) {
            throw new IllegalArgumentException("Expected #RRGGBB color, got: " + hex);
        }
        double[] c = new double[3];
        for (int i = 0; i < 3; i++) {
            double v = Integer.parseInt(h.substring(1 + 2 * i, 3 + 2 * i), 16) / 255.0;
            c[i] = v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
        }
        return 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2];
    }

    /** Deterministic non-teal bucket index {@code 0..7} for custom OAuth apps and SPI plugins. */
    public static int monogramBucket(String seed) {
        String safe = (seed == null || seed.isBlank()) ? "integration" : seed.trim().toLowerCase(Locale.ROOT);
        return Math.floorMod(safe.hashCode(), 8);
    }

    public static String monogramBrandClass(String seed) {
        return "int-brand--mono-" + monogramBucket(seed);
    }

    public static String monogramBannerHex(String seed) {
        return MONOGRAM_BANNER_HEX.get(monogramBucket(seed));
    }

    /** Computes crisp 2-letter uppercase initials for the monogram fallback tile. */
    public static String monogramInitials(String fallbackName) {
        if (fallbackName == null || fallbackName.isBlank()) {
            return "IN";
        }
        String[] parts = fallbackName.trim().split("[\\s\\-_./]+");
        List<String> words = new ArrayList<>();
        for (String part : parts) {
            String alnum = part.replaceAll("[^A-Za-z0-9]", "");
            if (!alnum.isEmpty()) {
                words.add(alnum);
            }
        }
        if (words.isEmpty()) {
            return "IN";
        }
        if (words.size() >= 2) {
            return ("" + words.get(0).charAt(0) + words.get(1).charAt(0)).toUpperCase(Locale.ROOT);
        }
        String single = words.getFirst();
        if (single.length() >= 2) {
            return single.substring(0, 2).toUpperCase(Locale.ROOT);
        }
        return (single + single).toUpperCase(Locale.ROOT);
    }

    private record BuiltInSpec(
            IntegrationDescriptor descriptor,
            List<DataFlowSpec> flows,
            MappingRuleSpec mappingRule) {}

    private static List<BuiltInSpec> builtInSpecs() {
        List<String> standardWithheld = List.of(
                "Clinical nursing encounters and clinic logs",
                "Confidential counseling notes and safety plans",
                "Special education IEP narratives and evaluations",
                "Social Security numbers and federal tax identifiers",
                "Free and reduced meal eligibility tiers");

        return List.of(
                new BuiltInSpec(
                        new IntegrationDescriptor(
                                "canvas", "Canvas LMS", "Instructure", IntegrationCategory.LMS,
                                "Bidirectional", "canvas", "#E72429", "#B81B20",
                                "Nightly roster provisioning and assignment grade passback to Gradebook.",
                                "hydrogen-lms-canvas", "/gradebook", "Open Gradebook",
                                List.of("Course sections and term boundaries", "Active roster enrollments (opaque SIS ID)", "Assignment scores and passback status"),
                                standardWithheld,
                                List.of("sections:read", "enrollments:write", "grades:passback"),
                                false, null),
                        List.of(
                                new DataFlowSpec("Scheduling & Rosters", "Outbound · Nightly", "Canvas Courses & Sections"),
                                new DataFlowSpec("Gradebook", "Inbound · Every 15 min", "Canvas Assignment Passback")),
                        new MappingRuleSpec("student.opaque_sis_id + section_code", "Active district school year and grading terms", "Hydrogen SIS owns rosters; Canvas passes assignment scores")),

                new BuiltInSpec(
                        new IntegrationDescriptor(
                                "bedrock", "Amazon Bedrock", "Amazon Web Services", IntegrationCategory.AI,
                                "ZDR API", "bedrock", "#232F3E", "#1C2632",
                                "Powers Ask AI over read-only reporting views under Zero Data Retention.",
                                "hydrogen-ai-bedrock", "/district/ai-settings", "Open AI settings",
                                List.of("Schema catalog metadata (view and column names)", "Authorized aggregate query summaries under ZDR", "Token usage and budget cap counters"),
                                List.of("Raw database credentials or encryption keys", "Tier-3 confidential clinical, counseling, or meal eligibility records", "Model training or third-party retention (Zero Data Retention enforced)"),
                                List.of("bedrock:InvokeModel", "zdr:enforced"),
                                false, null),
                        List.of(
                                new DataFlowSpec("Ask AI Drawer", "Bidirectional · On demand (ZDR)", "Amazon Bedrock Runtime")),
                        new MappingRuleSpec("reporting_* schema catalog only (no direct table access)", "Current district reporting context", "Read-only via sis_query; zero model training retention")),

                new BuiltInSpec(
                        new IntegrationDescriptor(
                                "twilio", "Twilio Voice & SMS", "Twilio", IntegrationCategory.COMMS,
                                "Voice & SMS", "twilio", "#F22F46", "#B81B2E",
                                "Family outreach broadcasts, attendance callouts, and STOP opt-out ledger.",
                                "hydrogen-voice-twilio", "/outreach", "Open family outreach",
                                List.of("Guardian opted-in phone numbers (SMS and voice)", "Preferred family language code", "Delivery receipts and STOP/START opt-out events"),
                                List.of("Student grades, discipline logs, and clinical records", "Unverified or opted-out guardian numbers", "Special education and confidential counseling data"),
                                List.of("messages:send", "voice:call", "optout:webhook"),
                                false, null),
                        List.of(
                                new DataFlowSpec("Family Outreach", "Outbound · Real time", "Twilio SMS & Voice Relay"),
                                new DataFlowSpec("Opt-Out Ledger", "Inbound · Webhook", "Twilio STOP / Delivery Callbacks")),
                        new MappingRuleSpec("guardian.phone_e164 + outreach_delivery_id", "Active school year guardian contacts", "STOP opt-outs immediately override district broadcast lists")),

                new BuiltInSpec(
                        new IntegrationDescriptor(
                                "google", "Google Workspace", "Google", IntegrationCategory.IDENTITY,
                                "OIDC & Directory", "google", "#4285F4", "#1A5FD0",
                                "Staff and student OIDC sign-in plus Chromebook directory sync for Assets.",
                                "hydrogen-domain (OIDC / Assets)", "/assets", "Open Assets workspace",
                                List.of("Staff and student organizational email (UPN)", "OIDC subject identifier and MFA claim", "Chromebook serial numbers and organizational unit posture"),
                                standardWithheld,
                                List.of("openid", "email", "profile", "chromeosdevices.readonly"),
                                false, null),
                        List.of(
                                new DataFlowSpec("Sign-In & Sessions", "Inbound · OIDC Auth", "Google Identity Provider"),
                                new DataFlowSpec("Assets Fleet Catalog", "Inbound · Scheduled sync", "Google Admin Chromebook Directory")),
                        new MappingRuleSpec("user.email / asset.serial_number", "Continuous identity and device sync", "Hydrogen SIS owns custody; Google supplies device telemetry")),

                new BuiltInSpec(
                        new IntegrationDescriptor(
                                "entra", "Microsoft Entra ID", "Microsoft", IntegrationCategory.IDENTITY,
                                "OIDC SSO", "entra", "#0078D4", "#005A9E",
                                "Enterprise staff single sign-on via Microsoft 365 OIDC with MFA claims.",
                                "hydrogen-domain (OIDC)", "/district/roles", "Open Roles & Access",
                                List.of("Staff organizational email and object identifier", "OIDC authentication method references (MFA)"),
                                standardWithheld,
                                List.of("openid", "email", "profile"),
                                false, null),
                        List.of(
                                new DataFlowSpec("Sign-In & Sessions", "Inbound · OIDC Auth", "Microsoft Entra ID Tenant")),
                        new MappingRuleSpec("user.email + oidc_subject", "Continuous identity verification", "Role assignments remain strictly governed inside Hydrogen SIS")),

                new BuiltInSpec(
                        new IntegrationDescriptor(
                                "cepi", "Michigan CEPI", "State of Michigan", IntegrationCategory.STATE,
                                "Outbound XML", "cepi", "#1F4E79", "#173B5C",
                                "MSDS General, SRM, and EOY state compliance XML generation and pre-flight validation.",
                                "hydrogen-cepi-mi", "/data", "Open Data Workspace",
                                List.of("UIC, enrollment dates, EEM building codes, and FTE counts", "Attendance totals and required MSDS submission elements", "Validated XML batch schemas for state reporting periods"),
                                List.of("Internal staff notes and draft gradebook entries", "Confidential counseling process notes", "Unrelated payment or cafeteria transaction ledgers"),
                                List.of("msds:general", "msds:srm", "msds:eoy"),
                                false, null),
                        List.of(
                                new DataFlowSpec("Michigan State Pack", "Outbound · Submission periods", "CEPI MSDS XML Package")),
                        new MappingRuleSpec("student.uic + school.state_school_code (EEM)", "Current state collection cycle", "Hydrogen SIS validates locally before district admin upload")),

                new BuiltInSpec(
                        new IntegrationDescriptor(
                                "mcir", "Michigan MCIR", "Michigan DHHS", IntegrationCategory.STATE,
                                "Registry Exchange", "mcir", "#217346", "#185A36",
                                "Immunization registry reconciliation with aggregate compliance posture.",
                                "hydrogen-state-mi", "/health/mcir", "Open MCIR compliance desk",
                                List.of("Minimal student identity keys required for vaccine registry matching", "Immunization dose dates and exemption status updates"),
                                List.of("Grades, transcripts, attendance, and discipline records", "Counseling notes and special education narratives", "Aggregate-only view here: clinical rows stay restricted to School Health & Clinic"),
                                List.of("mcir:match", "mcir:compliance_summary"),
                                false, null),
                        List.of(
                                new DataFlowSpec("School Health & Clinic", "Bidirectional · Reconciliation", "Michigan MCIR Registry")),
                        new MappingRuleSpec("student.uic + birth_date (restricted to clinical roles)", "Current school year compliance target", "Clinical details stay locked inside School Health & Clinic")),

                new BuiltInSpec(
                        new IntegrationDescriptor(
                                "wayne", "Wayne RESA Feeds", "Wayne RESA", IntegrationCategory.FEEDS,
                                "Outbound SFTP", "wayne", "#2B579A", "#21457B",
                                "Scheduled formula-safe CSV and TSV district feeds for regional partners.",
                                "hydrogen-feeds-wayne", "/data", "Open Data Workspace",
                                List.of("Approved directory and schedule extracts per feed contract", "Building codes and active enrollment rosters"),
                                standardWithheld,
                                List.of("sftp:upload", "feeds:export"),
                                false, null),
                        List.of(
                                new DataFlowSpec("District Feed Exporter", "Outbound · Nightly SFTP", "Wayne RESA Feed Drop")),
                        new MappingRuleSpec("student.sis_id + school.state_school_code", "Active school year schedules", "Hydrogen SIS generates formula-safe RFC-4180 CSV/TSV extracts")),

                new BuiltInSpec(
                        new IntegrationDescriptor(
                                "webhooks", "Webhooks & OAuth Apps", "Hydrogen Platform", IntegrationCategory.PLATFORM,
                                "HTTPS & OAuth 2.0", "webhooks", "#5C2D91", "#472270",
                                "Signed HMAC-SHA256 outbound webhooks and district OAuth 2.0 PKCE client apps.",
                                "hydrogen-webhooks", "/integrations?tab=webhooks", "View webhooks & OAuth",
                                List.of("Subscribed event envelopes signed with HMAC-SHA256", "Role-bounded OAuth 2.0 API responses matching approved scopes"),
                                List.of("Unrequested PII fields outside approved OAuth scopes", "Private network or metadata webhook targets (SSRF blocked)", "Plaintext signing secrets (AES-256-GCM encrypted at rest)"),
                                List.of("webhooks:dispatch", "oauth2:pkce_s256"),
                                false, null),
                        List.of(
                                new DataFlowSpec("Domain Event Outbox", "Outbound · Real time", "Subscribed HTTPS Webhook Endpoints"),
                                new DataFlowSpec("OAuth 2.0 PKCE", "Inbound · Bearer API", "Approved District Applications")),
                        new MappingRuleSpec("event_id + oauth_client_id", "Continuous platform lifecycle", "Every webhook target passes SSRF egress validation before send")),

                new BuiltInSpec(
                        new IntegrationDescriptor(
                                "county_hub", "County Hub Rollup", "ISD / County Hub", IntegrationCategory.FEEDS,
                                "Outbound Rollup", "county_hub", "#0072C6", "#005B9E",
                                "Multi-district aggregate attendance, enrollment, and compliance rollups.",
                                "hydrogen-hub", "/data", "Open Data Workspace",
                                List.of("District-level and building-level aggregate KPI rollups", "Operational compliance completion percentages"),
                                List.of("Individual student names, guardians, or contact records", "Clinical, counseling, discipline, or special education rows"),
                                List.of("hub:aggregate_push"),
                                false, null),
                        List.of(
                                new DataFlowSpec("Reporting Views", "Outbound · Scheduled", "County Hub Aggregate Rollup")),
                        new MappingRuleSpec("district.slug + school.state_school_code", "Active district reporting period", "Strictly aggregate metrics; zero student-level PII leaves district")),

                new BuiltInSpec(
                        new IntegrationDescriptor(
                                "clever", "Clever / OneRoster", "Clever", IntegrationCategory.LMS,
                                "OneRoster 1.2", "clever", "#2F68F6", "#2150C8",
                                "Built-in OneRoster 1.1/1.2 REST + writable gradebook and Clever 5-file CSV exports.",
                                "hydrogen-domain (OneRoster + Clever)", "/integrations/rostering", "Open OneRoster + Clever",
                                List.of("Schools, academic sessions, classes, and active enrollments", "Student and teacher opaque SIS identifiers"),
                                standardWithheld,
                                List.of("oneroster:read", "rostering:sync"),
                                false, null),
                        List.of(
                                new DataFlowSpec("Scheduling & Rosters", "Outbound · Nightly", "Clever OneRoster Sync")),
                        new MappingRuleSpec("student.opaque_sis_id + section.id", "Current active school year", "Hydrogen SIS is authoritative for all roster changes")),

                new BuiltInSpec(
                        new IntegrationDescriptor(
                                "revtrak", "RevTrak Payments", "RevTrak", IntegrationCategory.FINANCE,
                                "Payment Gateway", "revtrak", "#0E6B47", "#0B5438",
                                "Online family fee payments and cafeteria account top-ups via signed SPI plugin.",
                                "hydrogen-payments-revtrak", "/fees", "Open Fees workspace",
                                List.of("Invoice totals, fee categories, and opaque payment reference IDs", "Settlement confirmation receipts"),
                                List.of("Raw payment card numbers (tokenized externally)", "Student academic, attendance, health, or meal eligibility tier data"),
                                List.of("payments:checkout", "settlements:reconcile"),
                                true, "hydrogen-payments-revtrak.jar"),
                        List.of(
                                new DataFlowSpec("Fees & Cafeteria Ledgers", "Bidirectional · Real time", "RevTrak Payment Gateway")),
                        new MappingRuleSpec("fee_charge.id + opaque_family_ref", "Current billing cycle", "Settlement webhooks post ledger credits idempotently")),

                new BuiltInSpec(
                        new IntegrationDescriptor(
                                "traversa", "Tyler Traversa", "Tyler Technologies", IntegrationCategory.OPERATIONS,
                                "Routing Sync", "traversa", "#B35900", "#8D4600",
                                "Bus route, stop assignment, and daily dismissal sync via signed SPI plugin.",
                                "hydrogen-transport-traversa", "/transportation", "Open Transportation",
                                List.of("Student opaque SIS ID, building code, and geocoded stop eligibility", "Route numbers, AM/PM bus stops, and stop times"),
                                standardWithheld,
                                List.of("routes:sync", "stops:read"),
                                true, "hydrogen-transport-traversa.jar"),
                        List.of(
                                new DataFlowSpec("Transportation & Dismissal", "Bidirectional · Nightly", "Tyler Traversa Routing")),
                        new MappingRuleSpec("student.opaque_sis_id + school_id", "Current school year transportation assignments", "Traversa supplies route stops; Hydrogen SIS owns student eligibility")));
    }
}
