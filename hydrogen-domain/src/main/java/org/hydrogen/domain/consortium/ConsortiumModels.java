package org.hydrogen.domain.consortium;

import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * Immutable domain models, commands, enums, and exceptions for the Regional Consortium Console ({@code V050}).
 */
public final class ConsortiumModels {

    public static final String PERM_CONSORTIUM_MANAGE = "consortium.manage";

    private ConsortiumModels() {}

    public enum EntityKind {
        LEA("lea", "Public School District (LEA)"),
        PSA("psa", "Public School Academy (PSA)"),
        ISD_CENTER("isd_center", "ISD Center Program"),
        CTE_CONSORTIUM("cte_consortium", "Regional CTE Center");

        private final String dbValue;
        private final String displayLabel;

        EntityKind(String dbValue, String displayLabel) {
            this.dbValue = dbValue;
            this.displayLabel = displayLabel;
        }

        public String dbValue() {
            return dbValue;
        }

        public String displayLabel() {
            return displayLabel;
        }

        public static EntityKind fromDbValue(String value) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("Entity kind is required.");
            }
            String normalized = value.trim().toLowerCase(Locale.ROOT);
            for (EntityKind kind : values()) {
                if (kind.dbValue.equals(normalized) || kind.name().equalsIgnoreCase(normalized)) {
                    return kind;
                }
            }
            throw new IllegalArgumentException("Unsupported entity kind: " + value);
        }
    }

    public enum DistrictLifecycleStatus {
        PLANNED("planned", "Planned"),
        PROVISIONING("provisioning", "Provisioning"),
        ONBOARDING("onboarding", "Onboarding"),
        LIVE("live", "Live"),
        SUSPENDED("suspended", "Suspended");

        private final String dbValue;
        private final String displayLabel;

        DistrictLifecycleStatus(String dbValue, String displayLabel) {
            this.dbValue = dbValue;
            this.displayLabel = displayLabel;
        }

        public String dbValue() {
            return dbValue;
        }

        public String displayLabel() {
            return displayLabel;
        }

        public static DistrictLifecycleStatus fromDbValue(String value) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("District lifecycle status is required.");
            }
            String normalized = value.trim().toLowerCase(Locale.ROOT);
            for (DistrictLifecycleStatus status : values()) {
                if (status.dbValue.equals(normalized) || status.name().equalsIgnoreCase(normalized)) {
                    return status;
                }
            }
            throw new IllegalArgumentException("Unsupported district lifecycle status: " + value);
        }
    }

    public enum HealthStatus {
        HEALTHY("healthy", "Healthy"),
        DEGRADED("degraded", "Degraded"),
        OFFLINE("offline", "Offline"),
        NOT_PROVISIONED("not_provisioned", "Not provisioned");

        private final String dbValue;
        private final String displayLabel;

        HealthStatus(String dbValue, String displayLabel) {
            this.dbValue = dbValue;
            this.displayLabel = displayLabel;
        }

        public String dbValue() {
            return dbValue;
        }

        public String displayLabel() {
            return displayLabel;
        }

        public static HealthStatus fromDbValue(String value) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("Health status is required.");
            }
            String normalized = value.trim().toLowerCase(Locale.ROOT);
            for (HealthStatus status : values()) {
                if (status.dbValue.equals(normalized) || status.name().equalsIgnoreCase(normalized)) {
                    return status;
                }
            }
            throw new IllegalArgumentException("Unsupported health status: " + value);
        }
    }

    public enum ProgramKind {
        CTE("cte", "Career & Technical Education"),
        CENTER_BASED_SPED("center_based_sped", "Center-Based Special Ed"),
        EARLY_MIDDLE_COLLEGE("early_middle_college", "Early / Middle College"),
        VIRTUAL_CONSORTIUM("virtual_consortium", "Regional Virtual Academy"),
        ALTERNATIVE_ED("alternative_ed", "Alternative Education");

        private final String dbValue;
        private final String displayLabel;

        ProgramKind(String dbValue, String displayLabel) {
            this.dbValue = dbValue;
            this.displayLabel = displayLabel;
        }

        public String dbValue() {
            return dbValue;
        }

        public String displayLabel() {
            return displayLabel;
        }

        public static ProgramKind fromDbValue(String value) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("Program kind is required.");
            }
            String normalized = value.trim().toLowerCase(Locale.ROOT);
            for (ProgramKind kind : values()) {
                if (kind.dbValue.equals(normalized) || kind.name().equalsIgnoreCase(normalized)) {
                    return kind;
                }
            }
            throw new IllegalArgumentException("Unsupported program kind: " + value);
        }
    }

    public record ConsortiumSettingsView(
            String consortiumName,
            String isdCode,
            String countyHubUrl,
            String baseDomain,
            String sqlServerHost,
            String dbNamePrefix,
            String defaultSsoProvider,
            String defaultSsoIssuerUrl,
            boolean defaultMidatahubEnabled,
            String defaultTerminologyJson,
            String defaultModulesJson,
            Instant updatedAt) {}

    public record ConsortiumBlueprintView(
            long id,
            String blueprintKey,
            String displayName,
            String description,
            EntityKind entityKind,
            String terminologyJson,
            String modulesJson,
            String mappingProfilesJson,
            String ssoProvider,
            boolean midatahubEnabled,
            boolean active,
            int assignedDistrictCount,
            Instant updatedAt) {}

    public record HostedDistrictView(
            long id,
            String slug,
            String displayName,
            String stateDistrictCode,
            EntityKind entityKind,
            String hostname,
            String databaseName,
            String jdbcUrl,
            DistrictLifecycleStatus status,
            Long blueprintId,
            String blueprintName,
            String initialAdminEmail,
            String initialAdminName,
            boolean countyHubConnected,
            boolean ssoConfigured,
            boolean midatahubConfigured,
            String schemaVersion,
            int studentCountSnapshot,
            int staffCountSnapshot,
            int onboardingPct,
            Instant lastHealthCheckAt,
            HealthStatus lastHealthStatus,
            String lastHealthDetail,
            Instant provisionedAt) {}

    public record RegionalProgramLinkView(
            long id,
            long sendingDistrictId,
            String sendingDistrictName,
            long hostDistrictId,
            String hostDistrictName,
            ProgramKind programKind,
            String programName,
            String hostBuildingCode,
            boolean active,
            String notes) {}

    public record ProvisioningRunView(
            long id,
            Long consortiumDistrictId,
            String districtName,
            String runKind,
            String status,
            Instant startedAt,
            Instant finishedAt,
            String schemaVersionAfter,
            String summaryText,
            String detailLog) {}

    public record FleetSummary(
            int totalDistricts,
            int liveDistricts,
            int onboardingDistricts,
            int plannedDistricts,
            int suspendedDistricts,
            int healthyDistricts,
            int totalStudents,
            int totalStaff) {}

    public record ConsortiumConsoleSnapshot(
            ConsortiumSettingsView settings,
            FleetSummary summary,
            List<HostedDistrictView> districts,
            List<ConsortiumBlueprintView> blueprints,
            List<RegionalProgramLinkView> programLinks,
            List<ProvisioningRunView> recentRuns) {

        public ConsortiumConsoleSnapshot {
            districts = districts == null ? List.of() : List.copyOf(districts);
            blueprints = blueprints == null ? List.of() : List.copyOf(blueprints);
            programLinks = programLinks == null ? List.of() : List.copyOf(programLinks);
            recentRuns = recentRuns == null ? List.of() : List.copyOf(recentRuns);
        }
    }

    public record UpdateConsortiumSettingsCommand(
            String consortiumName,
            String isdCode,
            String countyHubUrl,
            String baseDomain,
            String sqlServerHost,
            String dbNamePrefix,
            String defaultSsoProvider,
            String defaultSsoIssuerUrl,
            boolean defaultMidatahubEnabled) {}

    public record CreateBlueprintCommand(
            String blueprintKey,
            String displayName,
            String description,
            EntityKind entityKind,
            String terminologyJson,
            String modulesJson,
            String mappingProfilesJson,
            String ssoProvider,
            boolean midatahubEnabled) {}

    public record RegisterDistrictCommand(
            String slug,
            String displayName,
            String stateDistrictCode,
            EntityKind entityKind,
            String hostname,
            String databaseName,
            String jdbcUrl,
            Long blueprintId,
            String initialAdminEmail,
            String initialAdminName,
            boolean countyHubConnected,
            boolean ssoConfigured,
            boolean midatahubConfigured) {}

    public record CreateProgramLinkCommand(
            long sendingDistrictId,
            long hostDistrictId,
            ProgramKind programKind,
            String programName,
            String hostBuildingCode,
            String notes) {}

    public static final class ConsortiumAccessDeniedException extends RuntimeException {
        public ConsortiumAccessDeniedException(String message) {
            super(message);
        }

        public ConsortiumAccessDeniedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static final class ConsortiumValidationException extends RuntimeException {
        public ConsortiumValidationException(String message) {
            super(message);
        }

        public ConsortiumValidationException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
