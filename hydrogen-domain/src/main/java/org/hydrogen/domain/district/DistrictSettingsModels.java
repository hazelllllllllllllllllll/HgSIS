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
                new ModuleCatalogEntry("outreach", "Family Outreach & Broadcasts", "Communication",
                        "Multilingual SMS, email, and voice broadcasts with quiet-hours guards and STOP opt-out compliance."),
                new ModuleCatalogEntry("standards", "K-5 Standards Gradebook & Report Cards", "Academics",
                        "Standards-based evidence scoring, multilingual K-5 report card runs, bulk print packets, and family mastery views."),
                new ModuleCatalogEntry("substitute", "Substitute Console & Coverage Desk", "Daily Operations",
                        "Daily teacher absence coverage, QR day-pass sign-in, digital sub binders, payroll export, and Count Day holds."),
                new ModuleCatalogEntry("transportation", "Transportation & Live Dismissal", "Daily Operations",
                        "Bus routes, stops, rider manifests, live afternoon dismissal board, parent change requests, and Count Week logs."),
                new ModuleCatalogEntry("visitors", "Visitor Tracking & Front Desk", "Daily Operations",
                        "Campus visitor sign-in/out, watchlist screening, printable badges, and student late-arrival / early-dismissal logs."),
                new ModuleCatalogEntry("cafeteria", "Cafeteria POS & Child Nutrition", "Finance & Operations",
                        "Serving-line touch POS, meal accounts, USDA CEP & Direct Certification, and monthly reimbursement claims."),
                new ModuleCatalogEntry("fees", "Fees, Fines & Athletic Accounts", "Finance & Operations",
                        "Double-entry student fee ledger, cash drawers, online checkout, athletic fee clearance, and MPSAM GL exports."),
                new ModuleCatalogEntry("assets", "1:1 Devices & Asset Tracking", "Technology",
                        "Chromebook/iPad inventory, barcode kiosk check-in/out, repair/RMA tickets, damage billing, and MDM sync."),
                new ModuleCatalogEntry("data_workspace", "Data Workspace & Reports", "Data & Analytics",
                        "Read-only SQL reporting workspace, saved district queries, block reports, and count-only scheduled emails."),
                new ModuleCatalogEntry("integrations", "Integration Hub & Webhooks", "Technology",
                        "Central connector hub for LMS, Clever, CEPI, payments, routing, Google/Microsoft directories, and OAuth/webhooks."),
                new ModuleCatalogEntry("ai_assistant", "AI Reporting Assistant (Bedrock)", "Data & Analytics",
                        "Zero-data-retention AWS Bedrock assistant for natural-language SQL exploration inside Data Workspace."),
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
            Instant updatedAt) {

        public String effectiveHeaderName() {
            return (shortName != null && !shortName.isBlank()) ? shortName : name;
        }

        public String accentLabel() {
            return DistrictSettingsModels.accentLabel(accentColor);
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
            String websiteUrl) {}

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

    /** One school/building row with enrollment & staff counts. */
    public record SchoolSummary(
            long id,
            String name,
            String entityType,
            String stateSchoolCode,
            Long campusId,
            String campusName,
            boolean active,
            int activeStudentCount,
            int assignedStaffCount) {

        public String entityTypeLabel() {
            return DistrictSettingsModels.entityTypeLabel(entityType);
        }
    }

    /** Command to create or edit a building in {@code dbo.schools}. */
    public record SaveSchoolCommand(
            String name,
            String entityType,
            String stateSchoolCode,
            Long campusId) {}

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
