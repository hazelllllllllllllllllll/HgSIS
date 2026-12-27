package org.hydrogen.domain.district;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Canonical catalog of sellable SIS product modules, curated 1-click starter bundles for the
 * Vendor Operator Licensing Console, and longest-prefix URL-to-module route rules for fail-closed
 * zero-leakage enforcement.
 */
public final class ModuleCatalog {

    private ModuleCatalog() {}

    public static final String CORE_SIS = "core_sis";
    public static final String MTSS = "mtss";
    public static final String BEHAVIOR = "behavior";
    public static final String HALL_PASS = "hall_pass";
    public static final String TV_SIGNAGE = "tv_signage";
    public static final String SPECIAL_ED = "special_ed";
    public static final String HEALTH = "health";
    public static final String COUNSELING = "counseling";
    public static final String FORMS = "forms";
    public static final String OUTREACH = "outreach";
    public static final String VISITORS = "visitors";
    public static final String TRANSPORTATION = "transportation";
    public static final String CAFETERIA = "cafeteria";
    public static final String FEES = "fees";
    public static final String ASSETS = "assets";
    public static final String SUBSTITUTE = "substitute";
    public static final String STANDARDS = "standards";
    public static final String DATA_WORKSPACE = "data_workspace";
    public static final String AI_ASSISTANT = "ai_assistant";
    public static final String INTEGRATIONS = "integrations";
    public static final String COUNTY_HUB = "county_hub";

    /** One licensable product module. */
    public record ModuleDefinition(
            String key,
            String label,
            String shortLabel,
            String category,
            String description,
            String icon,
            String homeHref,
            boolean studentFacing) {}

    /** Curated 1-click starter bundle selectable in the Vendor Operator Licensing Console. */
    public record LicenseBundle(
            String key,
            String label,
            String tagline,
            Set<String> moduleKeys) {

        public LicenseBundle {
            moduleKeys = moduleKeys == null ? Set.of() : Set.copyOf(moduleKeys);
        }
    }

    /** Longest-prefix route guard entry. */
    public record RouteRule(String prefix, String moduleKey) {}

    public static final List<ModuleDefinition> MODULES = List.of(
            new ModuleDefinition(CORE_SIS, "Core SIS (Attendance, Gradebook, Scheduling, Enrollment, State)", "Core SIS",
                    "Core SIS",
                    "Daily & period attendance, traditional gradebook, master schedule, course requests, registrar rollover, transcripts, graduation, and CEPI/CRDC state reporting.",
                    "school", "/attendance/clerk", true),
            new ModuleDefinition(MTSS, "MTSS, Early Warning & Roster Sync", "MTSS & EWS",
                    "Student Support",
                    "Tier 2/3 intervention plans, small-group probe logging, Early Warning System risk radar, Read by Grade Three IRIPs, and external Host SIS roster sync.",
                    "insights", "/counseling/mtss", true),
            new ModuleDefinition(BEHAVIOR, "Behavior Referrals & PBIS", "Behavior & PBIS",
                    "Student Support",
                    "20-second teacher behavior referrals, smart admin resolution workspace, PBIS points & house/grade standings, and school store.",
                    "policy", "/discipline", true),
            new ModuleDefinition(HALL_PASS, "Digital Hall Pass & Encounter Guards", "Hall Pass",
                    "Campus Safety",
                    "Live hallway movement tracking, destination capacity limits, student encounter separation guards, campus freeze, and kiosk station.",
                    "badge", "/hall-pass", true),
            new ModuleDefinition(TV_SIGNAGE, "Hallway TV Signage & Slide Studio", "TV Signage",
                    "Campus Media",
                    "Google Slides-style 16:9 visual slide editor, live FERPA-safe SIS widgets, zero-URL fleet TV pairing, and instant emergency screen takeover.",
                    "devices", "/signage", false),
            new ModuleDefinition(SPECIAL_ED, "Special Programs (IEP, 504, EL & Stability)", "Special Ed",
                    "Student Support",
                    "IEP/504 case management, MARSE timelines, service delivery, SpEd custom digital forms, Medicaid SBS, EL/WIDA, and sealed stability liaison.",
                    "verified", "/sped", true),
            new ModuleDefinition(HEALTH, "Health Clinic & MCIR Immunizations", "Health Clinic",
                    "Student Support",
                    "Daily clinic visits, medication orders & MAR logs, vision/hearing/dental screenings, and immunization compliance tracking.",
                    "assignment_ind", "/health", true),
            new ModuleDefinition(COUNSELING, "Counseling Caseloads & 7–12 EDPs", "Counseling & EDP",
                    "Student Support",
                    "Counselor caseload management, 7–12 Educational Development Plans (EDPs), and postsecondary readiness workflows.",
                    "support_agent", "/counseling", true),
            new ModuleDefinition(FORMS, "Custom Forms, Open Enrollment & Lottery", "Forms & Enrollment",
                    "Enrollment & Forms",
                    "Drag-and-drop custom digital form designer (1:1 take-home, field trips, consents), public open enrollment, and school-of-choice lottery.",
                    "description", "/forms", true),
            new ModuleDefinition(OUTREACH, "Family Communications Hub, Broadcasts & Conferences", "Family Messaging",
                    "Communication",
                    "Unified school and class feed, custom clubs and groups, 6 PM Smart Daily Digest, RSVPs, volunteer sign-ups, polls, zero-login magic links, multilingual SMS/email/voice alerts, and parent-teacher conferences.",
                    "mail", "/comms", true),
            new ModuleDefinition(VISITORS, "Visitor Check-In & Front Desk Kiosk", "Visitors",
                    "Campus Safety",
                    "Front-desk visitor check-in/out kiosk, watchlist screening, printable visitor badges, and student late-arrival / early-dismissal logs.",
                    "how_to_reg", "/visitors", false),
            new ModuleDefinition(TRANSPORTATION, "Transportation & Live Dismissal", "Transportation",
                    "Campus Operations",
                    "Bus routes, stops, rider manifests, live afternoon dismissal board, parent dismissal change requests, and ridership logs.",
                    "route", "/transportation", true),
            new ModuleDefinition(CAFETERIA, "Cafeteria POS & Child Nutrition", "Cafeteria POS",
                    "Finance & Operations",
                    "Touch serving-line POS, student meal accounts, daily menus, USDA CEP & Direct Certification, and monthly reimbursement claims.",
                    "shopping_bag", "/cafeteria", true),
            new ModuleDefinition(FEES, "Fees, Fines & Athletics Clearance", "Fees & Athletics",
                    "Finance & Operations",
                    "Double-entry student fee ledger, cash drawers, online checkout, athletic fee & eligibility clearance, and GL exports.",
                    "payments", "/fees", true),
            new ModuleDefinition(ASSETS, "1:1 Devices & Chromebooks", "1:1 Devices",
                    "Technology",
                    "Chromebook/iPad inventory, barcode check-in/out kiosk, repair/RMA tickets, damage billing, and MDM sync.",
                    "devices", "/assets", true),
            new ModuleDefinition(SUBSTITUTE, "Sub Coverage & Substitute Console", "Sub Coverage",
                    "Daily Operations",
                    "Daily teacher absence coverage, QR day-pass sign-in, digital sub binders, payroll export, and coverage fill tracking.",
                    "supervisor_account", "/substitutes", false),
            new ModuleDefinition(STANDARDS, "K–5 Standards Gradebook & Report Cards", "K–5 Standards",
                    "Academics",
                    "Standards-based evidence scoring, multilingual K–5 report card runs, bulk print packets, and family mastery views.",
                    "checklist", "/standards", true),
            new ModuleDefinition(DATA_WORKSPACE, "Custom Reports & Queries", "Reports & Data",
                    "Data & Analytics",
                    "Read-only SQL reporting workspace, saved district queries, visual report builder, and count-only scheduled digests.",
                    "analytics", "/data", false),
            new ModuleDefinition(AI_ASSISTANT, "AI Reporting Assistant", "AI Assistant",
                    "Data & Analytics",
                    "Zero-data-retention natural-language SQL exploration inside Custom Reports & Queries.",
                    "auto_awesome", "/data", false),
            new ModuleDefinition(INTEGRATIONS, "Integration Hub, Rostering & Webhooks", "Integrations",
                    "Technology",
                    "Central connector hub for LMS federation, OneRoster/Clever, Ed-Fi/MiDataHub, Google/Microsoft directories, and OAuth/webhooks.",
                    "hub", "/integrations", false),
            new ModuleDefinition(COUNTY_HUB, "ISD / County Aggregate Hub", "County Hub",
                    "Data & Analytics",
                    "Anonymized small-cell-suppressed aggregate snapshot publishing to an Intermediate School District hub.",
                    "public", "/consortium", false));

    private static final Map<String, ModuleDefinition> BY_KEY = buildByKey();

    public static final Set<String> ALL_MODULE_KEYS = Set.copyOf(BY_KEY.keySet());

    public static final List<LicenseBundle> BUNDLES = List.of(
            new LicenseBundle(
                    "mtss_starter",
                    "MTSS Starter",
                    "MTSS Tier 2/3, Early Warning, Host SIS Sync & Family Messaging",
                    Set.of(MTSS, OUTREACH, INTEGRATIONS)),
            new LicenseBundle(
                    "behavior_hallpass",
                    "Behavior & Hall Pass",
                    "20-Second Referrals, PBIS Standings, Digital Hall Pass & Messaging",
                    Set.of(BEHAVIOR, HALL_PASS, OUTREACH)),
            new LicenseBundle(
                    "campus_safety_signage",
                    "Campus Safety & Signage",
                    "Hallway TV Signage, Visitor Kiosk, Hall Pass & Live Dismissal",
                    Set.of(TV_SIGNAGE, VISITORS, HALL_PASS, TRANSPORTATION)),
            new LicenseBundle(
                    "student_support",
                    "Student Support Suite",
                    "MTSS, Special Ed/IEP/504, Health Clinic, Counseling, Behavior, Forms & Messaging",
                    Set.of(MTSS, SPECIAL_ED, HEALTH, COUNSELING, BEHAVIOR, FORMS, OUTREACH, INTEGRATIONS)),
            new LicenseBundle(
                    "operations_finance",
                    "Operations & Finance Pack",
                    "Cafeteria POS, Fees & Athletics, 1:1 Devices, Sub Coverage, Visitors, Buses & TV Signage",
                    Set.of(CAFETERIA, FEES, ASSETS, SUBSTITUTE, VISITORS, TRANSPORTATION, TV_SIGNAGE)),
            new LicenseBundle(
                    "full_sis",
                    "Full SIS Suite",
                    "Core SIS plus all student support, campus operations, finance, signage, and analytics modules",
                    ALL_MODULE_KEYS));

    private static final Pattern FINGERPRINTED_STATIC_ASSET =
            Pattern.compile("^/assets/[0-9a-f]{12}/(?:css|js|img|fonts)/.*$");

    private static final List<RouteRule> ROUTE_RULES = buildRouteRules();

    private static Map<String, ModuleDefinition> buildByKey() {
        Map<String, ModuleDefinition> map = new LinkedHashMap<>();
        for (ModuleDefinition def : MODULES) {
            map.put(def.key(), def);
        }
        return Map.copyOf(map);
    }

    private static List<RouteRule> buildRouteRules() {
        List<RouteRule> rules = List.of(
                // Specific sub-paths first (longest prefix wins)
                new RouteRule("/counseling/mtss", MTSS),
                new RouteRule("/counseling/ews", MTSS),
                new RouteRule("/mtss", MTSS),
                new RouteRule("/counseling", COUNSELING),
                new RouteRule("/discipline", BEHAVIOR),
                new RouteRule("/pbis", BEHAVIOR),
                new RouteRule("/hall-pass", HALL_PASS),
                new RouteRule("/hallpass", HALL_PASS),
                new RouteRule("/signage", TV_SIGNAGE),
                new RouteRule("/sped", SPECIAL_ED),
                new RouteRule("/special-programs", SPECIAL_ED),
                new RouteRule("/health", HEALTH),
                new RouteRule("/forms", FORMS),
                new RouteRule("/register", FORMS),
                new RouteRule("/lottery", FORMS),
                new RouteRule("/outreach", OUTREACH),
                new RouteRule("/comms", OUTREACH),
                new RouteRule("/conferences", OUTREACH),
                new RouteRule("/visitors", VISITORS),
                new RouteRule("/transportation", TRANSPORTATION),
                new RouteRule("/dismissal", TRANSPORTATION),
                new RouteRule("/cafeteria", CAFETERIA),
                new RouteRule("/kitchen", CAFETERIA),
                new RouteRule("/fees", FEES),
                new RouteRule("/athletics", FEES),
                new RouteRule("/assets", ASSETS),
                new RouteRule("/substitutes", SUBSTITUTE),
                new RouteRule("/sub", SUBSTITUTE),
                new RouteRule("/standards", STANDARDS),
                new RouteRule("/district/standards", STANDARDS),
                new RouteRule("/district/communications", OUTREACH),
                new RouteRule("/district/ai-settings", AI_ASSISTANT),
                new RouteRule("/district/settings/lms-federation", INTEGRATIONS),
                new RouteRule("/data-workspace", DATA_WORKSPACE),
                new RouteRule("/data", DATA_WORKSPACE),
                new RouteRule("/reports", DATA_WORKSPACE),
                new RouteRule("/ai", AI_ASSISTANT),
                new RouteRule("/integrations", INTEGRATIONS),
                new RouteRule("/midatahub", INTEGRATIONS),
                new RouteRule("/federation/lms-launch", INTEGRATIONS),
                new RouteRule("/consortium", COUNTY_HUB),
                // Core SIS routes
                new RouteRule("/attendance", CORE_SIS),
                new RouteRule("/gradebook", CORE_SIS),
                new RouteRule("/classes", CORE_SIS),
                new RouteRule("/scheduling", CORE_SIS),
                new RouteRule("/registrar", CORE_SIS),
                new RouteRule("/report-cards", CORE_SIS),
                new RouteRule("/transcripts", CORE_SIS),
                new RouteRule("/academics", CORE_SIS),
                new RouteRule("/cepi", CORE_SIS),
                new RouteRule("/crdc", CORE_SIS),
                new RouteRule("/assessments", CORE_SIS),
                new RouteRule("/home/briefing", CORE_SIS),
                new RouteRule("/flex", CORE_SIS),
                new RouteRule("/lockers", CORE_SIS),
                new RouteRule("/parking", CORE_SIS),
                new RouteRule("/printing", CORE_SIS));
        return rules.stream()
                .sorted(Comparator.comparingInt((RouteRule r) -> r.prefix().length()).reversed())
                .toList();
    }

    public static ModuleDefinition find(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        return BY_KEY.get(key.trim().toLowerCase(Locale.ROOT));
    }

    public static boolean isKnownModule(String key) {
        return find(key) != null;
    }

    public static LicenseBundle findBundle(String bundleKey) {
        if (bundleKey == null || bundleKey.isBlank()) {
            return null;
        }
        String clean = bundleKey.trim().toLowerCase(Locale.ROOT);
        for (LicenseBundle b : BUNDLES) {
            if (b.key().equals(clean)) {
                return b;
            }
        }
        return null;
    }

    public static String bundleLabel(String bundleKey) {
        LicenseBundle b = findBundle(bundleKey);
        if (b != null) {
            return b.label();
        }
        if (bundleKey == null || bundleKey.isBlank() || "custom".equalsIgnoreCase(bundleKey.trim())) {
            return "Custom Package";
        }
        return bundleKey.trim();
    }

    /**
     * Resolves the module key required to access {@code rawPath}, or {@code null} when the path is
     * part of the always-on platform foundation (auth, home, branding, operator console, settings, etc.).
     */
    public static String requiredModuleForPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }
        String path = rawPath.trim();
        int q = path.indexOf('?');
        if (q >= 0) {
            path = path.substring(0, q);
        }
        if (path.isEmpty() || "/".equals(path)) {
            return null;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        // Never gate foundational platform / static / auth / operator / branding / kiosk-bootstrap endpoints
        if (lower.startsWith("/css/")
                || lower.startsWith("/js/")
                || lower.startsWith("/img/")
                || lower.startsWith("/branding/")
                || FINGERPRINTED_STATIC_ASSET.matcher(lower).matches()
                || lower.startsWith("/sign-in")
                || lower.startsWith("/sign-out")
                || lower.startsWith("/verify-2fa")
                || lower.startsWith("/choose-track")
                || lower.startsWith("/operator")
                || (lower.startsWith("/district/settings") && !lower.startsWith("/district/settings/lms-federation"))
                || lower.startsWith("/district/roles")
                || lower.startsWith("/district/passkeys")
                || lower.startsWith("/district/sso")
                || lower.startsWith("/district/kiosks")
                || lower.startsWith("/district/calendar")
                || lower.startsWith("/district/custom-fields")
                || lower.startsWith("/account")
                || lower.startsWith("/ui/")
                || lower.startsWith("/api/")
                || lower.startsWith("/webhooks/")
                || lower.startsWith("/_conformance/")
                || lower.startsWith("/setup")
                || lower.startsWith("/tv/pair")
                || lower.startsWith("/portal")
                || lower.equals("/healthz")
                || lower.equals("/favicon.ico")
                || lower.equals("/home")
                || lower.equals("/error")) {
            return null;
        }
        for (RouteRule rule : ROUTE_RULES) {
            String prefix = rule.prefix();
            if (lower.equals(prefix) || lower.startsWith(prefix + "/")) {
                return rule.moduleKey();
            }
        }
        return null;
    }

    /** Normalizes a raw collection of module keys to known keys only, preserving catalog order. */
    public static Set<String> normalizeModuleKeys(Iterable<String> rawKeys) {
        Set<String> normalized = new LinkedHashSet<>();
        if (rawKeys == null) {
            return Set.of();
        }
        Set<String> wanted = new LinkedHashSet<>();
        for (String k : rawKeys) {
            if (k != null && !k.isBlank()) {
                wanted.add(k.trim().toLowerCase(Locale.ROOT));
            }
        }
        for (ModuleDefinition def : MODULES) {
            if (wanted.contains(def.key())) {
                normalized.add(def.key());
            }
        }
        return Set.copyOf(normalized);
    }

    /** Infers the matching bundle key if the licensed set matches a curated bundle exactly, else {@code "custom"}. */
    public static String inferBundleKey(Set<String> licensedKeys) {
        if (licensedKeys == null) {
            return "custom";
        }
        for (LicenseBundle b : BUNDLES) {
            if (b.moduleKeys().equals(licensedKeys)) {
                return b.key();
            }
        }
        return "custom";
    }
}
