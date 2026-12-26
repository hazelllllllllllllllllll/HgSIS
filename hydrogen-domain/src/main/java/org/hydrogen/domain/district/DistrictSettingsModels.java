package org.hydrogen.domain.district;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Immutable domain models, accent allowlist, and module metadata for District Settings ({@code V043}). */
public final class DistrictSettingsModels {

    private DistrictSettingsModels() {}

    public static final String PERM_DISTRICT_SETTINGS = "district.settings";

    public static final String EDITION_FULL_SIS = "full_sis";
    public static final String EDITION_MTSS_STANDALONE = "mtss_standalone";
    public static final Set<String> VALID_PRODUCT_EDITIONS = Set.of(EDITION_FULL_SIS, EDITION_MTSS_STANDALONE);

    public static String normalizeProductEdition(String raw) {
        if (raw == null || raw.isBlank()) {
            return EDITION_FULL_SIS;
        }
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        return EDITION_MTSS_STANDALONE.equals(clean) ? EDITION_MTSS_STANDALONE : EDITION_FULL_SIS;
    }

    public static String productEditionLabel(String edition) {
        return EDITION_MTSS_STANDALONE.equals(normalizeProductEdition(edition))
                ? "MTSS Standalone"
                : "Full SIS";
    }

    /** Curated non-teal accent preset backed by {@code tokens.css} {@code .school-color--<key>} classes. */
    public record AccentPreset(String key, String label, String cssBodyClass, String swatchClass) {}

    /**
     * All 11 contrast-verified non-teal school accent colors from {@code css/ui/tokens.css}.
     * Teal is deliberately excluded to preserve the Tier-3 confidential compartment hue lock.
     */
    public static final List<AccentPreset> ACCENT_PRESETS = List.of(
            new AccentPreset("blue", "School Blue", "school-color--blue", "ds-swatch--blue"),
            new AccentPreset("indigo", "Deep Navy", "school-color--indigo", "ds-swatch--indigo"),
            new AccentPreset("green", "Forest Green", "school-color--green", "ds-swatch--green"),
            new AccentPreset("purple", "Royal Purple", "school-color--purple", "ds-swatch--purple"),
            new AccentPreset("deep_purple", "Plum", "school-color--deep_purple", "ds-swatch--deep-purple"),
            new AccentPreset("pink", "Berry", "school-color--pink", "ds-swatch--pink"),
            new AccentPreset("red", "Crimson", "school-color--red", "ds-swatch--red"),
            new AccentPreset("deep_orange", "Burnt Orange", "school-color--deep_orange", "ds-swatch--deep-orange"),
            new AccentPreset("orange", "Amber", "school-color--orange", "ds-swatch--orange"),
            new AccentPreset("blue_grey", "Slate", "school-color--blue_grey", "ds-swatch--blue-grey"),
            new AccentPreset("brown", "Bronze", "school-color--brown", "ds-swatch--brown"));

    public static final Set<String> VALID_ACCENT_KEYS = Set.of(
            "blue", "indigo", "green", "purple", "deep_purple",
            "pink", "red", "deep_orange", "orange", "blue_grey", "brown");

    public static final List<String> COMMON_TIME_ZONES = List.of(
            "America/Detroit",
            "America/New_York",
            "America/Chicago",
            "America/Indiana/Indianapolis",
            "America/Denver",
            "America/Phoenix",
            "America/Los_Angeles",
            "America/Anchorage",
            "Pacific/Honolulu");

    public static final Set<String> VALID_ENTITY_TYPES = Set.of(
            "lea_school", "unique_education_provider", "early_college");

    public static final Set<String> VALID_TSDL_MODES = Set.of(
            "single_entry_pepe", "multi_entry_facility");

    /** Plain-English display metadata for {@code dbo.district_modules} switches. */
    public record ModuleCatalogEntry(String key, String label, String category, String description) {}

    private static final Map<String, ModuleCatalogEntry> MODULE_CATALOG = buildModuleCatalog();

    private static Map<String, ModuleCatalogEntry> buildModuleCatalog() {
        List<ModuleCatalogEntry> items = List.of(
                new ModuleCatalogEntry("special_ed", "Special Programs (IEP, 504, EL & Stability)", "Student Support",
                        "IEP/504 case management, MARSE timelines, service delivery, Medicaid SBS, EL/WIDA, and sealed stability liaison."),
                new ModuleCatalogEntry("health", "Health Clinic & MCIR Immunizations", "Student Support",
                        "Daily clinic visits, medication orders & MAR logs, vision/hearing/dental screenings, and Michigan MCIR tracking."),
                new ModuleCatalogEntry("counseling", "Counseling, EDP, EWS & MTSS / IRIP", "Student Support",
                        "Counselor caseloads, Michigan 7-12 EDPs, Early Warning System, MTSS Tier 2/3 plans, and Read by Grade Three IRIPs."),
                new ModuleCatalogEntry("outreach", "Family Messaging & Broadcasts", "Communication",
                        "Multilingual SMS, email, and voice broadcasts with quiet-hours guards and STOP opt-out compliance."),
                new ModuleCatalogEntry("standards", "K-5 Standards Gradebook & Report Cards", "Academics",
                        "Standards-based evidence scoring, multilingual K-5 report card runs, bulk print packets, and family mastery views."),
                new ModuleCatalogEntry("substitute", "Sub Coverage & Substitute Console", "Daily Operations",
                        "Daily teacher absence coverage, QR day-pass sign-in, digital sub binders, payroll export, and Count Day holds."),
                new ModuleCatalogEntry("transportation", "Transportation & Live Dismissal", "Daily Operations",
                        "Bus routes, stops, rider manifests, live afternoon dismissal board, parent change requests, and Count Week logs."),
                new ModuleCatalogEntry("visitors", "Visitor Check-In & Front Desk", "Daily Operations",
                        "Building visitor sign-in/out, watchlist screening, printable badges, and student late-arrival / early-dismissal logs."),
                new ModuleCatalogEntry("cafeteria", "Cafeteria POS & Child Nutrition", "Finance & Operations",
                        "Serving-line touch POS, meal accounts, USDA CEP & Direct Certification, and monthly reimbursement claims."),
                new ModuleCatalogEntry("fees", "Fees, Fines & Athletic Accounts", "Finance & Operations",
                        "Double-entry student fee ledger, cash drawers, online checkout, athletic fee clearance, and MPSAM GL exports."),
                new ModuleCatalogEntry("assets", "Devices & Chromebooks (1:1)", "Technology",
                        "Chromebook/iPad inventory, barcode kiosk check-in/out, repair/RMA tickets, damage billing, and MDM sync."),
                new ModuleCatalogEntry("data_workspace", "Custom Reports & Queries", "Data & Analytics",
                        "Read-only SQL reporting workspace, saved district queries, block reports, and count-only scheduled emails."),
                new ModuleCatalogEntry("integrations", "Integration Hub & Webhooks", "Technology",
                        "Central connector hub for LMS, Clever, CEPI, payments, routing, Google/Microsoft directories, and OAuth/webhooks."),
                new ModuleCatalogEntry("ai_assistant", "AI Reporting Assistant (Bedrock)", "Data & Analytics",
                        "Zero-data-retention AWS Bedrock assistant for natural-language SQL exploration inside Custom Reports & Queries."),
                new ModuleCatalogEntry("county_hub", "ISD / County Aggregate Hub", "Data & Analytics",
                        "Anonymized small-cell-suppressed aggregate snapshot publishing to an Intermediate School District hub."));
        Map<String, ModuleCatalogEntry> map = new LinkedHashMap<>();
        for (ModuleCatalogEntry item : items) {
            map.put(item.key(), item);
        }
        return Map.copyOf(map);
    }

    public static ModuleCatalogEntry describeModule(String moduleKey) {
        if (moduleKey == null) {
            return new ModuleCatalogEntry("", "Unknown Module", "Other", "");
        }
        String normalized = moduleKey.trim().toLowerCase(Locale.ROOT);
        return MODULE_CATALOG.getOrDefault(normalized, new ModuleCatalogEntry(
                normalized,
                humanizeKey(normalized),
                "Other",
                "Optional district module switch."));
    }

    public static String normalizeAccentColor(String raw) {
        if (raw == null || raw.isBlank()) {
            return "blue";
        }
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        return VALID_ACCENT_KEYS.contains(clean) ? clean : "blue";
    }

    /** Preset option for configurable district terminology labels. */
    public record TerminologyOption(String value, String plural, String label) {}

    public static final List<TerminologyOption> BUILDING_LABEL_PRESETS = List.of(
            new TerminologyOption("Track", "Tracks", "Track / Tracks"),
            new TerminologyOption("Building", "Buildings", "Building / Buildings"),
            new TerminologyOption("School", "Schools", "School / Schools"),
            new TerminologyOption("Campus", "Campuses", "Campus / Campuses"));

    public static final List<TerminologyOption> MARKING_PERIOD_PRESETS = List.of(
            new TerminologyOption("Marking Period", "Marking Periods", "Marking Period / Marking Periods"),
            new TerminologyOption("Quarter", "Quarters", "Quarter / Quarters"),
            new TerminologyOption("Trimester", "Trimesters", "Trimester / Trimesters"),
            new TerminologyOption("Grading Period", "Grading Periods", "Grading Period / Grading Periods"));

    public static final List<String> LOCAL_ID_PRESETS = List.of("Local ID", "Student ID", "District ID");
    public static final List<String> STATE_ID_PRESETS = List.of("State ID", "UIC", "SSID");
    public static final List<String> GUARDIAN_PRESETS = List.of("Parent / Guardian", "Guardian", "Family Contact");
    public static final List<String> HOMEROOM_PRESETS = List.of("Homeroom", "Advisory", "Mentor Group");

    /**
     * Per-district K-12 terminology preferences ({@code dbo.districts.terminology_json}, {@code V047}).
     * Defaults use familiar school-office vocabulary: Track/Tracks, Marking Period, Local ID, State ID.
     */
    public record DistrictTerminology(
            String buildingSingular,
            String buildingPlural,
            String markingPeriodSingular,
            String markingPeriodPlural,
            String localIdLabel,
            String stateIdLabel,
            String guardianLabel,
            String homeroomLabel) {

        public static final DistrictTerminology DEFAULT = new DistrictTerminology(
                "Track",
                "Tracks",
                "Marking Period",
                "Marking Periods",
                "Local ID",
                "State ID",
                "Parent / Guardian",
                "Homeroom");

        public static DistrictTerminology fromJson(String json) {
            if (json == null || json.isBlank()) {
                return DEFAULT;
            }
            String bSing = readJsonString(json, "buildingSingular", DEFAULT.buildingSingular);
            String bPlur = readJsonString(json, "buildingPlural", inferPlural(bSing, DEFAULT.buildingPlural));
            String mSing = readJsonString(json, "markingPeriodSingular", DEFAULT.markingPeriodSingular);
            String mPlur = readJsonString(json, "markingPeriodPlural", inferPlural(mSing, DEFAULT.markingPeriodPlural));
            String localId = readJsonString(json, "localIdLabel", DEFAULT.localIdLabel);
            String stateId = readJsonString(json, "stateIdLabel", DEFAULT.stateIdLabel);
            String guardian = readJsonString(json, "guardianLabel", DEFAULT.guardianLabel);
            String homeroom = readJsonString(json, "homeroomLabel", DEFAULT.homeroomLabel);
            return new DistrictTerminology(bSing, bPlur, mSing, mPlur, localId, stateId, guardian, homeroom);
        }

        public String toJson() {
            return "{"
                    + "\"buildingSingular\":\"" + escapeJson(buildingSingular) + "\","
                    + "\"buildingPlural\":\"" + escapeJson(buildingPlural) + "\","
                    + "\"markingPeriodSingular\":\"" + escapeJson(markingPeriodSingular) + "\","
                    + "\"markingPeriodPlural\":\"" + escapeJson(markingPeriodPlural) + "\","
                    + "\"localIdLabel\":\"" + escapeJson(localIdLabel) + "\","
                    + "\"stateIdLabel\":\"" + escapeJson(stateIdLabel) + "\","
                    + "\"guardianLabel\":\"" + escapeJson(guardianLabel) + "\","
                    + "\"homeroomLabel\":\"" + escapeJson(homeroomLabel) + "\""
                    + "}";
        }

        private static String inferPlural(String singular, String fallback) {
            if (singular == null || singular.isBlank()) {
                return fallback;
            }
            for (TerminologyOption opt : BUILDING_LABEL_PRESETS) {
                if (opt.value().equalsIgnoreCase(singular)) {
                    return opt.plural();
                }
            }
            for (TerminologyOption opt : MARKING_PERIOD_PRESETS) {
                if (opt.value().equalsIgnoreCase(singular)) {
                    return opt.plural();
                }
            }
            return singular.endsWith("s") ? singular + "es" : singular + "s";
        }

        private static String readJsonString(String json, String key, String fallback) {
            String needle = "\"" + key + "\"";
            int idx = json.indexOf(needle);
            if (idx < 0) {
                return fallback;
            }
            int colon = json.indexOf(':', idx + needle.length());
            if (colon < 0) {
                return fallback;
            }
            int open = json.indexOf('"', colon + 1);
            if (open < 0) {
                return fallback;
            }
            StringBuilder out = new StringBuilder();
            boolean escape = false;
            for (int i = open + 1; i < json.length(); i++) {
                char c = json.charAt(i);
                if (escape) {
                    out.append(c);
                    escape = false;
                } else if (c == '\\') {
                    escape = true;
                } else if (c == '"') {
                    String val = out.toString().trim();
                    return val.isEmpty() ? fallback : val;
                } else {
                    out.append(c);
                }
            }
            return fallback;
        }

        private static String escapeJson(String s) {
            if (s == null) {
                return "";
            }
            return s.replace("\\", "\\\\").replace("\"", "\\\"");
        }
    }

    public static String accentLabel(String key) {
        String normalized = normalizeAccentColor(key);
        for (AccentPreset preset : ACCENT_PRESETS) {
            if (preset.key().equals(normalized)) {
                return preset.label();
            }
        }
        return "School Blue";
    }

    public static String entityTypeLabel(String entityType) {
        if (entityType == null) {
            return "Regular LEA School";
        }
        return switch (entityType.trim().toLowerCase(Locale.ROOT)) {
            case "unique_education_provider" -> "Unique Education Provider (CTE / Center)";
            case "early_college" -> "Early / Middle College";
            default -> "Regular LEA School";
        };
    }

    public static String tsdlModeLabel(String mode) {
        if (mode == null || mode.isBlank()) {
            return "Not set";
        }
        return switch (mode.trim().toLowerCase(Locale.ROOT)) {
            case "single_entry_pepe" -> "Single-Entry PEPE";
            case "multi_entry_facility" -> "Multi-Entry Facility";
            default -> mode;
        };
    }

    private static String humanizeKey(String key) {
        if (key == null || key.isBlank()) {
            return "";
        }
        String[] parts = key.split("_");
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append(' ');
            }
            sb.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
        }
        return sb.toString();
    }

    /** Binary logo asset loaded from {@code dbo.districts} or {@code dbo.schools}. */
    public record LogoAsset(
            byte[] bytes,
            String contentType,
            String etag,
            Instant updatedAt) {}

    /** Snapshot of district and per-school custom hex overrides for {@code /branding/theme.css}. */
    public record ThemePaletteSnapshot(
            String districtCustomHex,
            Map<Long, String> schoolCustomHexes,
            String themeVersion) {

        public ThemePaletteSnapshot {
            schoolCustomHexes = schoolCustomHexes == null ? Map.of() : Map.copyOf(schoolCustomHexes);
        }

        public static final ThemePaletteSnapshot EMPTY = new ThemePaletteSnapshot(null, Map.of(), null);
    }

    /** Full district profile and branding record ({@code dbo.districts}). */
    public record DistrictProfile(
            long id,
            String slug,
            String name,
            String shortName,
            String stateDistrictCode,
            String accentColor,
            String timeZone,
            String streetLine1,
            String city,
            String stateCode,
            String postalCode,
            String phone,
            String websiteUrl,
            Instant updatedAt,
            String productEdition,
            String hostSisLabel,
            String customAccentHex,
            String logoEtag,
            Instant logoUpdatedAt) {

        public DistrictProfile {
            productEdition = DistrictSettingsModels.normalizeProductEdition(productEdition);
        }

        /** Backward-compatible 16-arg constructor without V102 branding columns. */
        public DistrictProfile(
                long id,
                String slug,
                String name,
                String shortName,
                String stateDistrictCode,
                String accentColor,
                String timeZone,
                String streetLine1,
                String city,
                String stateCode,
                String postalCode,
                String phone,
                String websiteUrl,
                Instant updatedAt,
                String productEdition,
                String hostSisLabel) {
            this(id, slug, name, shortName, stateDistrictCode, accentColor, timeZone,
                    streetLine1, city, stateCode, postalCode, phone, websiteUrl, updatedAt,
                    productEdition, hostSisLabel, null, null, null);
        }

        /** Backward-compatible 14-arg constructor defaulting to {@code full_sis}. */
        public DistrictProfile(
                long id,
                String slug,
                String name,
                String shortName,
                String stateDistrictCode,
                String accentColor,
                String timeZone,
                String streetLine1,
                String city,
                String stateCode,
                String postalCode,
                String phone,
                String websiteUrl,
                Instant updatedAt) {
            this(id, slug, name, shortName, stateDistrictCode, accentColor, timeZone,
                    streetLine1, city, stateCode, postalCode, phone, websiteUrl, updatedAt,
                    EDITION_FULL_SIS, null, null, null, null);
        }

        public String effectiveHeaderName() {
            return (shortName != null && !shortName.isBlank()) ? shortName : name;
        }

        public String accentLabel() {
            if (customAccentHex != null && !customAccentHex.isBlank()) {
                return "Custom (" + customAccentHex + ")";
            }
            return DistrictSettingsModels.accentLabel(accentColor);
        }

        public boolean hasLogo() {
            return logoEtag != null && !logoEtag.isBlank();
        }

        public String logoUrl() {
            return hasLogo() ? "/branding/district/logo?v=" + logoEtag : null;
        }

        public boolean isMtssStandalone() {
            return EDITION_MTSS_STANDALONE.equals(productEdition);
        }

        public String productEditionLabel() {
            return DistrictSettingsModels.productEditionLabel(productEdition);
        }
    }

    /** Command for updating district profile & branding metadata. */
    public record UpdateDistrictProfileCommand(
            String name,
            String shortName,
            String stateDistrictCode,
            String accentColor,
            String timeZone,
            String streetLine1,
            String city,
            String stateCode,
            String postalCode,
            String phone,
            String websiteUrl,
            String productEdition,
            String hostSisLabel,
            String customAccentHex) {

        /** Backward-compatible 13-arg constructor without customAccentHex. */
        public UpdateDistrictProfileCommand(
                String name,
                String shortName,
                String stateDistrictCode,
                String accentColor,
                String timeZone,
                String streetLine1,
                String city,
                String stateCode,
                String postalCode,
                String phone,
                String websiteUrl,
                String productEdition,
                String hostSisLabel) {
            this(name, shortName, stateDistrictCode, accentColor, timeZone,
                    streetLine1, city, stateCode, postalCode, phone, websiteUrl,
                    productEdition, hostSisLabel, null);
        }

        /** Backward-compatible 11-arg constructor defaulting to {@code full_sis}. */
        public UpdateDistrictProfileCommand(
                String name,
                String shortName,
                String stateDistrictCode,
                String accentColor,
                String timeZone,
                String streetLine1,
                String city,
                String stateCode,
                String postalCode,
                String phone,
                String websiteUrl) {
            this(name, shortName, stateDistrictCode, accentColor, timeZone,
                    streetLine1, city, stateCode, postalCode, phone, websiteUrl,
                    EDITION_FULL_SIS, null, null);
        }
    }

    /** Summary metrics for the Settings KPI strip. */
    public record SettingsOverviewMetrics(
            int activeSchools,
            int archivedSchools,
            int activeCampuses,
            int activeStudents,
            int enabledModules,
            int totalModules,
            String currentSchoolYearName,
            String accentLabel) {}

    /** One school/building row with enrollment, staff, campus, LMS track, and branding details. */
    public record SchoolSummary(
            long id,
            String name,
            String entityType,
            String stateSchoolCode,
            Long campusId,
            String campusName,
            boolean active,
            int activeStudentCount,
            int assignedStaffCount,
            boolean lmsEnabled,
            String trackLabel,
            String accentColor,
            String customAccentHex,
            String shortName,
            String mascotName,
            String logoEtag,
            Instant logoUpdatedAt) {

        public SchoolSummary(
                long id,
                String name,
                String entityType,
                String stateSchoolCode,
                Long campusId,
                String campusName,
                boolean active,
                int activeStudentCount,
                int assignedStaffCount,
                boolean lmsEnabled,
                String trackLabel) {
            this(id, name, entityType, stateSchoolCode, campusId, campusName, active,
                    activeStudentCount, assignedStaffCount, lmsEnabled, trackLabel,
                    null, null, null, null, null, null);
        }

        public SchoolSummary(
                long id,
                String name,
                String entityType,
                String stateSchoolCode,
                Long campusId,
                String campusName,
                boolean active,
                int activeStudentCount,
                int assignedStaffCount) {
            this(id, name, entityType, stateSchoolCode, campusId, campusName, active,
                    activeStudentCount, assignedStaffCount, true, null,
                    null, null, null, null, null, null);
        }

        public String entityTypeLabel() {
            return DistrictSettingsModels.entityTypeLabel(entityType);
        }

        public String lmsDisplayLabel() {
            if (trackLabel != null && !trackLabel.isBlank()) {
                return trackLabel;
            }
            return lmsEnabled ? "HgLMS" : "Own LMS / SIS only";
        }

        public boolean hasLogo() {
            return logoEtag != null && !logoEtag.isBlank();
        }

        public String logoUrl() {
            return hasLogo() ? "/branding/schools/" + id + "/logo?v=" + logoEtag : null;
        }

        public String brandingColorClass() {
            if (customAccentHex != null && !customAccentHex.isBlank()) {
                return "school-color--school-" + id;
            }
            if (accentColor != null && VALID_ACCENT_KEYS.contains(accentColor)) {
                return "school-color--" + accentColor;
            }
            return null;
        }

        public String brandingColorLabel() {
            if (customAccentHex != null && !customAccentHex.isBlank()) {
                return "Custom (" + customAccentHex + ")";
            }
            if (accentColor != null && VALID_ACCENT_KEYS.contains(accentColor)) {
                return DistrictSettingsModels.accentLabel(accentColor);
            }
            return "District default";
        }
    }

    /** Command to create or edit a building in {@code dbo.schools}. */
    public record SaveSchoolCommand(
            String name,
            String entityType,
            String stateSchoolCode,
            Long campusId,
            String accentColor,
            String customAccentHex,
            String shortName,
            String mascotName) {

        public SaveSchoolCommand(
                String name,
                String entityType,
                String stateSchoolCode,
                Long campusId) {
            this(name, entityType, stateSchoolCode, campusId, null, null, null, null);
        }
    }

    /** One shared campus row ({@code dbo.campuses}). */
    public record CampusSummary(
            long id,
            String name,
            Integer passingMinutes,
            String tsdlReportingMode,
            int schoolCount) {

        public String tsdlModeLabel() {
            return DistrictSettingsModels.tsdlModeLabel(tsdlReportingMode);
        }
    }

    /** Command to create or edit a campus in {@code dbo.campuses}. */
    public record SaveCampusCommand(
            String name,
            Integer passingMinutes,
            String tsdlReportingMode) {}

    /** One district module switch ({@code dbo.district_modules}). */
    public record ModuleSwitchRow(
            String moduleKey,
            String label,
            String category,
            String description,
            boolean enabled,
            String updatedByName,
            Instant updatedAt) {}
}
