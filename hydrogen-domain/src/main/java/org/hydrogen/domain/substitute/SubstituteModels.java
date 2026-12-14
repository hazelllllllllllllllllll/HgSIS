package org.hydrogen.domain.substitute;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Records, constants and vocabulary shared by the Substitute Console and Coverage Desk services. */
public final class SubstituteModels {

    private SubstituteModels() {}

    public static final String MODULE_KEY = "substitutes";

    /** Purpose label for the keyed HMAC-SHA256 hashes of Day Pass secrets ({@code AuthSecrets.keyedHash}). */
    public static final String PASS_HASH_PURPOSE = "sub-day-pass";

    /** {@code attendance_records.source} written by a substitute. */
    public static final String ATTENDANCE_SOURCE = "substitute";

    /** Unambiguous Base32 alphabet: no 0, 1, I or O. 32 symbols, so 8 characters carry 40 bits. */
    public static final String CODE_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";

    public static final int CODE_LENGTH = 8;
    public static final int MAX_FAILED_ATTEMPTS = 5;
    public static final Duration DEFAULT_IDLE_TIMEOUT = Duration.ofMinutes(120);
    public static final int MAX_ASSIGNMENT_DAYS = 366;

    public static final String TIER_DAY_PASS = "day_pass";
    public static final String TIER_SUB_ACCOUNT = "sub_account";
    public static final String TIER_INTERNAL_PREP = "internal_prep";
    public static final String TIER_UNFILLED = "unfilled";

    public static final Map<String, String> TIERS = orderedMap(
            TIER_DAY_PASS, "Walk-in or agency substitute (Day Pass)",
            TIER_SUB_ACCOUNT, "Rostered building substitute (account)",
            TIER_INTERNAL_PREP, "Teacher covering on prep",
            TIER_UNFILLED, "Not yet filled");

    public static final Map<String, String> SPANS = orderedMap(
            "full_day", "Full day",
            "am_half", "AM half-day",
            "pm_half", "PM half-day",
            "period_split", "Selected periods");

    public static final Map<String, String> VENDORS = orderedMap(
            "edustaff", "EDUStaff",
            "red_rover", "Red Rover",
            "frontline", "Frontline",
            "pesg", "PESG",
            "district_pool", "District pool",
            "other", "Other");

    public static final Set<String> REVOKE_REASONS =
            Set.of("manual", "reissued", "assignment_cancelled", "visitor_checked_out", "locked_attempts");

    private static Map<String, String> orderedMap(String... pairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put(pairs[i], pairs[i + 1]);
        }
        return java.util.Collections.unmodifiableMap(map);
    }

    // ---- Actors and settings -------------------------------------------------------------------------------

    /**
     * Who is working the console: a Day Pass (no user row) or a signed-in user (a Tier-2 substitute account or an
     * internal teacher covering on prep). Never the absent teacher.
     */
    public record SubstituteActor(Long userId, Long passId, Long passAssignmentId, String displayName) {

        public static SubstituteActor pass(long passId, long assignmentId, String displayName) {
            return new SubstituteActor(null, passId, assignmentId, displayName);
        }

        public static SubstituteActor user(long userId, String displayName) {
            return new SubstituteActor(userId, null, null, displayName);
        }

        public boolean isPass() {
            return passId != null;
        }
    }

    /** Effective settings for a school (its own row, else the district default). */
    public record Settings(
            int passGraceMinutes,
            LocalTime passFallbackEndLocal,
            int idleTimeoutMinutes,
            boolean dayPassShowAccommodations,
            boolean requireClerkReview,
            boolean autoHoldOnCountDay,
            boolean autoRevokeOnVisitorCheckout,
            boolean singleUseRedemption) {

        public static Settings defaults() {
            return new Settings(60, LocalTime.of(18, 0), 120, true, false, true, true, false);
        }
    }

    // ---- Day Passes ----------------------------------------------------------------------------------------

    /** A freshly issued pass. The plaintext exists only in this object and the immediate response; never stored. */
    public record IssuedPass(
            long passId,
            long assignmentId,
            String code,
            String qrToken,
            Instant expiresAt,
            String substituteName,
            String schoolName,
            String coveringFor,
            String coverageDate) {

        /** The code as printed: {@code XXXX-XXXX}. */
        public String formattedCode() {
            return code.substring(0, 4) + "-" + code.substring(4);
        }
    }

    public record RedeemedPass(
            long passId,
            long assignmentId,
            long schoolId,
            String substituteDisplayName,
            Instant expiresAt,
            int idleTimeoutMinutes) {}

    public record RedeemOutcome(boolean ok, String error, boolean locked, RedeemedPass pass) {

        public static RedeemOutcome success(RedeemedPass pass) {
            return new RedeemOutcome(true, null, false, pass);
        }

        public static RedeemOutcome refused(String error, boolean locked) {
            return new RedeemOutcome(false, error, locked, null);
        }
    }

    /** What the QR confirmation screen shows. Never redeems. */
    public record PassPreview(String schoolName, String coveringFor, String dateLabel) {}

    /** Result of the per-request live check of a Day Pass session. */
    public record PassState(boolean valid, String reason) {

        public static PassState ok() {
            return new PassState(true, null);
        }

        public static PassState invalid(String reason) {
            return new PassState(false, reason);
        }
    }

    // ---- Coverage assignments ------------------------------------------------------------------------------

    public record AssignmentRequest(
            long schoolId,
            long absentTeacherUserId,
            String coverageTier,
            String coverageSpan,
            Long substituteUserId,
            String substituteFirstName,
            String substituteLastName,
            String substituteEmail,
            LocalDate startsOn,
            LocalDate endsOn,
            List<Long> sectionIds,
            boolean allowGradebook,
            String externalVendor,
            String externalJobId,
            String deskNotes) {}

    /** {@code pass} is set only for a Day Pass assignment, and carries the one-time plaintext. */
    public record AssignmentResult(long assignmentId, IssuedPass pass) {}

    public record BoardRow(
            long assignmentId,
            String absentTeacherName,
            String substituteName,
            String tier,
            String tierLabel,
            String spanLabel,
            String startsOn,
            String endsOn,
            String sectionSummary,
            int sectionCount,
            Long passId,
            String passPrefix,
            String passStatus,
            String passExpires,
            int submittedCount,
            int needsSpotCheckCount,
            Long spotCheckSubmissionId,
            boolean allowGradebook) {

        public boolean unfilled() {
            return TIER_UNFILLED.equals(tier);
        }

        public boolean hasActivePass() {
            return passId != null && "Active".equals(passStatus);
        }
    }

    public record DeskBoard(
            List<BoardRow> rows,
            int absentTeachers,
            int uncoveredSections,
            int rollCallsDone,
            int rollCallsTotal,
            int needsSpotCheck) {}

    public record TeacherSection(long sectionId, long teacherUserId, String teacherName, String label) {}

    public record PersonOption(long id, String name) {}

    public record DeskFormData(
            List<PersonOption> teachers,
            List<TeacherSection> sections,
            List<PersonOption> substituteAccounts) {}

    // ---- Console -------------------------------------------------------------------------------------------

    public record ConsoleSection(
            long sectionId,
            long assignmentId,
            String schoolName,
            String title,
            String periodLabel,
            String room,
            int studentCount,
            boolean submitted,
            String submittedAt,
            String coveringFor,
            boolean allowGradebook) {}

    public record HealthChip(
            String label, String severity, String category, String actionSummary, String rescueLocation) {}

    public record Accommodation(String category, String description) {}

    public record RosterStudent(
            long studentId,
            String listName,
            String preferredFirstName,
            String seat,
            List<HealthChip> chips,
            List<Accommodation> accommodations,
            String inClinicSince,
            String currentCode,
            boolean deskLocked) {}

    public record CodeOption(String code, String label) {}

    public record SectionSheet(
            ConsoleSection section,
            List<RosterStudent> students,
            List<CodeOption> codes,
            boolean accommodationsVisible) {}

    public record RollCallResult(
            boolean ok, int savedCount, int deskLockedPreserved, int rosterCount, Long submissionId, String error) {

        public static RollCallResult failure(String error) {
            return new RollCallResult(false, 0, 0, 0, null, error);
        }
    }
}
