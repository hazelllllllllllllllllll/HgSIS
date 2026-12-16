package org.hydrogen.domain.onboarding;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;

/**
 * Immutable domain models and exceptions for the District Onboarding Launchpad,
 * 7-Stage Readiness Engine, Sandbox Mode, and Go-Live Handoff ({@code V049}).
 */
public final class DistrictOnboardingModels {

    public static final String PERM_ONBOARDING_MANAGE = "district.onboarding_manage";
    public static final String PERM_DISTRICT_SETTINGS = "district.settings";

    private DistrictOnboardingModels() {}

    public enum LaunchStatus {
        IN_SETUP("in_setup", "In Setup"),
        READY_FOR_LAUNCH("ready_for_launch", "Ready for Launch"),
        LIVE("live", "Live");

        private final String dbValue;
        private final String displayLabel;

        LaunchStatus(String dbValue, String displayLabel) {
            this.dbValue = dbValue;
            this.displayLabel = displayLabel;
        }

        public String dbValue() {
            return dbValue;
        }

        public String displayLabel() {
            return displayLabel;
        }

        public static LaunchStatus fromDb(String raw) {
            if (raw == null || raw.isBlank()) {
                return IN_SETUP;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "ready_for_launch" -> READY_FOR_LAUNCH;
                case "live" -> LIVE;
                default -> IN_SETUP;
            };
        }
    }

    public enum CheckStatus {
        COMPLETE,
        ACTION_NEEDED,
        BLOCKER,
        SKIPPED
    }

    public record ReadinessCheck(
            String key,
            String label,
            CheckStatus status,
            String detail,
            String actionHref,
            String actionLabel,
            boolean optional,
            String overrideNote) {}

    public record OnboardingStage(
            int number,
            String key,
            String title,
            String description,
            boolean complete,
            int completedChecks,
            int totalChecks,
            List<ReadinessCheck> checks) {

        public OnboardingStage {
            checks = checks == null ? List.of() : List.copyOf(checks);
        }
    }

    public record DataCounts(
            int schools,
            int schoolYears,
            int terms,
            int staff,
            int students,
            int guardians,
            int sections,
            int schedules) {}

    public record OnboardingState(
            LaunchStatus status,
            boolean sandboxMode,
            LocalDate targetGoLiveDate,
            String implementationLead,
            String handoffNotes,
            Instant launchedAt) {}

    public record LaunchpadSnapshot(
            OnboardingState state,
            DataCounts counts,
            int completedStages,
            int totalStages,
            int percentComplete,
            int blockerCount,
            List<OnboardingStage> stages) {

        public LaunchpadSnapshot {
            stages = stages == null ? List.of() : List.copyOf(stages);
        }
    }

    public record UpdatePlanCommand(
            LocalDate targetGoLiveDate,
            String implementationLead,
            String handoffNotes) {}

    public static final class OnboardingAccessDeniedException extends RuntimeException {
        public OnboardingAccessDeniedException(String message) {
            super(message);
        }
    }

    public static final class OnboardingValidationException extends RuntimeException {
        public OnboardingValidationException(String message) {
            super(message);
        }
    }
}
