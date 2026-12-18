package org.hydrogen.domain.midatahub;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable data models and exception type for Michigan Data Hub (MiDataHub) Ed-Fi ODS/API v7.x
 * publishing and Michigan Snack-Pack transfer mobility intake ({@code V076}).
 */
public final class MiDataHubSisModels {

    private MiDataHubSisModels() {}

    /** District permission key for configuring MiDataHub credentials and running publishes ({@code V076}). */
    public static final String PERM_MANAGE = "integrations.midatahub_manage";

    /** District permission key for FERPA-audited MiDataHub Snack-Pack transfer lookups ({@code V076}). */
    public static final String PERM_SNACKPACK_VIEW = "integrations.midatahub_snackpack_view";

    /** Live Ed-Fi ODS/API v7.x integration mode. */
    public static final String API_MODE_EDFI_V7 = "edfi_v7";

    /** Built-in Michigan Data Hub sandbox simulator mode for credential-free preview and testing. */
    public static final String API_MODE_SANDBOX = "sandbox";

    /** Supported {@code api_mode} values enforced by {@code ck_midatahub_settings_api_mode}. */
    public static final Set<String> VALID_API_MODES = Set.of(API_MODE_EDFI_V7, API_MODE_SANDBOX);

    /**
     * Write-only view of singleton district MiDataHub settings ({@code dbo.midatahub_settings}).
     * Never exposes raw or encrypted OAuth2 client secrets — only {@code hasClientSecret}.
     */
    public record SettingsView(
            boolean enabled,
            String apiMode,
            String apiBaseUrl,
            String oauthTokenUrl,
            int schoolYear,
            String leaCode,
            String clientId,
            boolean hasClientSecret,
            boolean publishDemographics,
            boolean publishRosters,
            boolean publishAttendance,
            boolean publishGrades,
            boolean snackpackEnabled,
            Instant lastTestedAt,
            String lastTestStatus,
            String lastTestMessage,
            Instant lastPublishedAt,
            String lastPublishSummaryJson) {

        public static final SettingsView DISABLED_DEFAULT = new SettingsView(
                false,
                API_MODE_EDFI_V7,
                null,
                null,
                2026,
                null,
                null,
                false,
                true,
                true,
                true,
                false,
                true,
                null,
                null,
                null,
                null,
                null);
    }

    /** Command payload to update singleton district MiDataHub settings. */
    public record SaveSettingsRequest(
            boolean enabled,
            String apiMode,
            String apiBaseUrl,
            String oauthTokenUrl,
            int schoolYear,
            String leaCode,
            String clientId,
            String clientSecretOrNullToKeep,
            boolean publishDemographics,
            boolean publishRosters,
            boolean publishAttendance,
            boolean publishGrades,
            boolean snackpackEnabled) {}

    /** Result of a MiDataHub Ed-Fi ODS/API v7.x discovery and OAuth2 client-credentials check. */
    public record ConnectionTestResult(
            boolean ok,
            String apiMode,
            String apiVersion,
            List<String> dataModels,
            String message,
            long durationMs) {

        public ConnectionTestResult {
            dataModels = dataModels == null
                    ? List.of()
                    : dataModels.stream().filter(Objects::nonNull).toList();
        }
    }

    /** Result of a dry-run pre-flight check or live Ed-Fi ODS/API v7.x publish execution. */
    public record PublishRunResult(
            long runId,
            boolean dryRun,
            String apiMode,
            String status,
            int schoolsPushed,
            int studentsPushed,
            int staffPushed,
            int sectionsPushed,
            int enrollmentsPushed,
            int attendancePushed,
            int gradesPushed,
            List<String> warnings,
            List<String> errors,
            long durationMs) {

        public PublishRunResult {
            warnings = warnings == null
                    ? List.of()
                    : warnings.stream().filter(Objects::nonNull).toList();
            errors = errors == null
                    ? List.of()
                    : errors.stream().filter(Objects::nonNull).toList();
        }
    }

    /**
     * Deterministic offline pre-flight validation report produced by
     * {@link MiDataHubEdFiPayloadValidator} prior to dry-run or live Ed-Fi ODS/API v7.x publish.
     */
    public record PreflightValidationReport(
            List<String> warnings,
            List<String> blockingErrors,
            int warningCount,
            int blockingErrorCount) {

        public PreflightValidationReport {
            warnings = warnings == null
                    ? List.of()
                    : warnings.stream().filter(Objects::nonNull).toList();
            blockingErrors = blockingErrors == null
                    ? List.of()
                    : blockingErrors.stream().filter(Objects::nonNull).toList();
            warningCount = warnings.size();
            blockingErrorCount = blockingErrors.size();
        }

        /** Convenience constructor deriving counts directly from the warning and blocking error lists. */
        public PreflightValidationReport(List<String> warnings, List<String> blockingErrors) {
            this(
                    warnings,
                    blockingErrors,
                    warnings == null ? 0 : (int) warnings.stream().filter(Objects::nonNull).count(),
                    blockingErrors == null ? 0 : (int) blockingErrors.stream().filter(Objects::nonNull).count());
        }

        /** Returns {@code true} when no blocking Ed-Fi v7.x payload errors were found. */
        public boolean publishable() {
            return blockingErrorCount == 0;
        }

        /** Returns {@code true} when neither warnings nor blocking errors were found. */
        public boolean clean() {
            return warningCount == 0 && blockingErrorCount == 0;
        }
    }

    /** History row returned from {@code dbo.midatahub_publish_runs}. */
    public record PublishRunView(
            long id,
            String runKind,
            String apiMode,
            String triggeredByName,
            String status,
            int schoolsPushed,
            int studentsPushed,
            int staffPushed,
            int sectionsPushed,
            int enrollmentsPushed,
            int attendancePushed,
            int gradesPushed,
            int warningCount,
            int errorCount,
            String errorMessage,
            long durationMs,
            Instant startedAt) {}

    /** One course transcript summary record inside a Michigan Snack-Pack transfer profile. */
    public record SnackPackCourseRecord(
            String courseCode,
            String courseTitle,
            String termName,
            String letterGrade,
            BigDecimal creditsEarned) {}

    /**
     * Michigan transfer mobility summary ("Snack-Pack") retrieved from MiDataHub by 10-digit UIC.
     * Strictly respects FERPA Tier-3 clinical boundaries: exposes boolean program indicators only,
     * never raw IEP clinical notes or confidential counseling text.
     */
    public record SnackPackProfile(
            String uic,
            String firstName,
            String lastName,
            LocalDate birthDate,
            String gradeLevel,
            String sourceLeaCode,
            String sourceDistrictName,
            String sourceSchoolName,
            BigDecimal attendanceRatePct,
            boolean hasIepIndicator,
            boolean hasElIndicator,
            boolean hasStabilityIndicator,
            List<SnackPackCourseRecord> recentCourses,
            String apiMode,
            Instant retrievedAt) {

        public SnackPackProfile {
            recentCourses = recentCourses == null
                    ? List.of()
                    : recentCourses.stream().filter(Objects::nonNull).toList();
        }
    }

    /** FERPA-audited lookup history row returned from {@code dbo.midatahub_snackpack_imports}. */
    public record SnackPackImportView(
            long id,
            String uic,
            Long studentId,
            String sourceLeaCode,
            String sourceDistrictName,
            String sourceSchoolName,
            String apiMode,
            String importedByName,
            Instant importedAt) {}

    /** Domain exception thrown on MiDataHub configuration, SSRF, protocol, or remote API failures. */
    public static class MiDataHubSisException extends RuntimeException {

        public MiDataHubSisException(String message) {
            super(message);
        }

        public MiDataHubSisException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
