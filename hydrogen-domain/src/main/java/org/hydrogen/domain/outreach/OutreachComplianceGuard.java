package org.hydrogen.domain.outreach;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Central compliance guard for family outreach:
 * <ul>
 *   <li>Custody restrictions &amp; {@code receive_notifications = 0} exclusion: guardians with custody blocks
 *       or disabled notifications on a student link are never contacted.</li>
 *   <li>TCPA / carrier {@code STOP} enforcement:
 *     <ul>
 *       <li>Standard ({@code routine}) and {@code attendance} outreach skips opted-out destinations
 *           ({@code status = 'suppressed_opt_out'}).</li>
 *       <li>{@code emergency} outreach bypasses opt-out for {@code voice} and {@code email} where legally
 *           permitted, while <strong>strictly respecting</strong> SMS carrier {@code STOP}
 *           ({@code sms_stop_never_override}, logged and recorded with {@code suppressed_carrier_stop}).</li>
 *     </ul>
 *   </li>
 *   <li>District quiet hours (default {@code 21:00}–{@code 07:00 America/Detroit}) suppress/defer
 *       non-emergency {@code sms} and {@code voice} outreach ({@code status = 'suppressed_quiet_hours'}).</li>
 * </ul>
 */
public class OutreachComplianceGuard {

    public static final String STATUS_QUEUED = "queued";
    public static final String STATUS_SENT = "sent";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_SUPPRESSED_OPT_OUT = "suppressed_opt_out";
    public static final String STATUS_SUPPRESSED_QUIET_HOURS = "suppressed_quiet_hours";

    public static final String CODE_SUPPRESSED_CARRIER_STOP = "suppressed_carrier_stop";
    public static final String CODE_SMS_STOP_NEVER_OVERRIDE = "sms_stop_never_override";
    public static final String CODE_SUPPRESSED_OPT_OUT = "suppressed_opt_out";
    public static final String CODE_QUIET_HOURS = "quiet_hours";
    public static final String CODE_CUSTODY_RESTRICTED = "custody_restricted";
    /** The guardian link's {@code flags_json} could not be read, so the link is treated as restricted. */
    public static final String CODE_LINK_FLAGS_MALFORMED = "link_flags_malformed";
    /** No {@code student_guardians} row links this guardian to this student any more. */
    public static final String CODE_GUARDIAN_LINK_MISSING = "guardian_link_missing";
    /** The student is no longer {@code active}, so the family is not contacted about them. */
    public static final String CODE_STUDENT_INACTIVE = "student_inactive";

    private static final Logger log = LoggerFactory.getLogger(OutreachComplianceGuard.class);

    private static final Set<String> CUSTODY_BLOCK_FLAGS = Set.of(
            "no_contact",
            "do_not_release",
            "custody_order",
            "custody_restriction",
            "custody_restrictions",
            "custody_restricted",
            "custody_no_contact",
            "court_order_no_contact",
            "restricted_custody",
            "restricted_contact",
            "do_not_contact");

    private static final Set<String> NOTIFICATION_OFF_FLAGS = Set.of(
            "no_notifications",
            "notifications_off",
            "notifications_disabled",
            "receive_notifications:0",
            "receive_notifications:false",
            "receive_notifications=0",
            "receive_notifications=false",
            "no_outreach");

    public record ComplianceDecision(
            boolean allowed,
            String normalizedDestination,
            String dbStatus,
            String errorCode,
            String auditOutcome,
            Instant deferredUntil) {

        public static ComplianceDecision allowed(String normalizedDestination) {
            return new ComplianceDecision(true, normalizedDestination, STATUS_QUEUED, null, STATUS_QUEUED, null);
        }

        public static ComplianceDecision suppressedOptOut(String normalizedDestination) {
            return new ComplianceDecision(
                    false, normalizedDestination, STATUS_SUPPRESSED_OPT_OUT,
                    CODE_SUPPRESSED_OPT_OUT, STATUS_SUPPRESSED_OPT_OUT, null);
        }

        public static ComplianceDecision suppressedCarrierStop(String normalizedDestination) {
            return new ComplianceDecision(
                    false, normalizedDestination, STATUS_SUPPRESSED_OPT_OUT,
                    CODE_SUPPRESSED_CARRIER_STOP, CODE_SUPPRESSED_CARRIER_STOP, null);
        }

        public static ComplianceDecision suppressedQuietHours(String normalizedDestination, Instant deferredUntil) {
            return new ComplianceDecision(
                    false, normalizedDestination, STATUS_SUPPRESSED_QUIET_HOURS,
                    CODE_QUIET_HOURS, STATUS_SUPPRESSED_QUIET_HOURS, deferredUntil);
        }

        public static ComplianceDecision invalidDestination() {
            return new ComplianceDecision(false, null, STATUS_FAILED, "invalid_destination", STATUS_FAILED, null);
        }
    }

    private final ContactOptOutService optOutService;
    private final OutreachSettings settings;

    public OutreachComplianceGuard(ContactOptOutService optOutService, OutreachSettings settings) {
        this.optOutService = Objects.requireNonNull(optOutService, "optOutService");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    public OutreachSettings settings() {
        return settings;
    }

    public ContactOptOutService optOutService() {
        return optOutService;
    }

    /**
     * Evaluates whether a guardian link on {@code dbo.student_guardians} is eligible to receive outreach at all.
     * Custody restrictions and {@code receive_notifications = 0} block outreach across ALL priorities,
     * including emergency broadcasts.
     */
    public boolean isGuardianLinkContactable(
            boolean linkEnded,
            String flagsJson,
            Boolean educationalRights,
            OutreachPriority priority) {
        Objects.requireNonNull(priority, "priority");
        if (linkEnded) {
            return false;
        }
        if (!OutreachDb.isWellFormedFlags(flagsJson)) {
            // Fail closed: flags that cannot be read might be a custody restriction.
            return false;
        }
        if (hasCustodyRestriction(flagsJson) || !receivesNotifications(flagsJson)) {
            return false;
        }
        if (!priority.isEmergency() && Boolean.FALSE.equals(educationalRights)) {
            return false;
        }
        return true;
    }

    /**
     * True when {@code flagsJson} is present but is not a JSON array of strings or a JSON object. Such a link
     * is treated as restricted everywhere in outreach rather than guessed at.
     */
    public static boolean hasMalformedFlags(String flagsJson) {
        return !OutreachDb.isWellFormedFlags(flagsJson);
    }

    /** True if {@code flagsJson} indicates a custody or no-contact restriction. */
    public static boolean hasCustodyRestriction(String flagsJson) {
        if (flagsJson == null || flagsJson.isBlank()) {
            return false;
        }
        String trimmed = flagsJson.trim();
        if (!OutreachDb.isWellFormedFlags(trimmed)) {
            return true;
        }
        if (trimmed.startsWith("[")) {
            for (String raw : OutreachDb.parseStringList(trimmed)) {
                if (raw == null) {
                    continue;
                }
                String flag = raw.trim().toLowerCase(Locale.ROOT);
                if (CUSTODY_BLOCK_FLAGS.contains(flag) || flag.startsWith("custody_restriction:")) {
                    return true;
                }
            }
            return false;
        }
        if (trimmed.startsWith("{")) {
            Map<String, Object> map = OutreachDb.parseObject(trimmed);
            if (isTruthy(map.get("no_contact"))
                    || isTruthy(map.get("do_not_release"))
                    || isTruthy(map.get("custody_order"))
                    || isTruthy(map.get("custody_restricted"))
                    || isTruthyRestrictionValue(map.get("custody_restrictions"))
                    || isTruthyRestrictionValue(map.get("custodyRestrictions"))) {
                return true;
            }
        }
        return false;
    }

    /** True unless {@code flagsJson} disables notifications ({@code receive_notifications = 0 / false}). */
    public static boolean receivesNotifications(String flagsJson) {
        if (flagsJson == null || flagsJson.isBlank()) {
            return true;
        }
        String trimmed = flagsJson.trim();
        if (!OutreachDb.isWellFormedFlags(trimmed)) {
            return false;
        }
        if (trimmed.startsWith("[")) {
            for (String raw : OutreachDb.parseStringList(trimmed)) {
                if (raw == null) {
                    continue;
                }
                String flag = raw.trim().toLowerCase(Locale.ROOT);
                if (NOTIFICATION_OFF_FLAGS.contains(flag)) {
                    return false;
                }
            }
            return true;
        }
        if (trimmed.startsWith("{")) {
            Map<String, Object> map = OutreachDb.parseObject(trimmed);
            if (map.containsKey("receive_notifications") && isFalsy(map.get("receive_notifications"))) {
                return false;
            }
            if (map.containsKey("receiveNotifications") && isFalsy(map.get("receiveNotifications"))) {
                return false;
            }
            if (isTruthy(map.get("no_notifications"))) {
                return false;
            }
        }
        return true;
    }

    /** True if {@code flagsJson} records a channel-level opt-out on the guardian link itself. */
    public static boolean hasLinkChannelOptOut(String flagsJson, OutreachChannel channel) {
        if (flagsJson == null || flagsJson.isBlank()) {
            return false;
        }
        String targetFlag = "opt_out_" + channel.dbValue();
        String trimmed = flagsJson.trim();
        if (!OutreachDb.isWellFormedFlags(trimmed)) {
            return true;
        }
        if (trimmed.startsWith("[")) {
            List<String> flags = OutreachDb.parseStringList(trimmed);
            return flags.stream().anyMatch(f -> f != null
                    && (targetFlag.equalsIgnoreCase(f.trim()) || "opt_out_all".equalsIgnoreCase(f.trim())));
        }
        if (trimmed.startsWith("{")) {
            Map<String, Object> map = OutreachDb.parseObject(trimmed);
            return isTruthy(map.get(targetFlag)) || isTruthy(map.get("opt_out_all"));
        }
        return false;
    }

    /** Evaluates compliance against the live SQL Server opt-out ledger and configured district clock. */
    public ComplianceDecision evaluate(
            DataSource ds,
            OutreachChannel channel,
            String rawDestination,
            OutreachPriority priority,
            boolean linkChannelOptOut) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(channel, "channel");
        Objects.requireNonNull(priority, "priority");

        Optional<String> normalizedOpt = OutreachDestinationNormalizer.normalize(channel, rawDestination);
        if (normalizedOpt.isEmpty()) {
            return ComplianceDecision.invalidDestination();
        }
        String normalized = normalizedOpt.get();
        boolean optedOut = linkChannelOptOut || optOutService.isOptedOut(ds, channel, normalized);
        return decide(channel, normalized, priority, optedOut, settings.nowInstant());
    }

    /** Batch-friendly evaluation using a preloaded snapshot of active opt-out keys. */
    public ComplianceDecision evaluateWithSnapshot(
            Set<String> activeOptOutKeys,
            OutreachChannel channel,
            String rawDestination,
            OutreachPriority priority,
            boolean linkChannelOptOut,
            Instant evaluationTime) {
        Objects.requireNonNull(activeOptOutKeys, "activeOptOutKeys");
        Objects.requireNonNull(channel, "channel");
        Objects.requireNonNull(priority, "priority");

        Optional<String> normalizedOpt = OutreachDestinationNormalizer.normalize(channel, rawDestination);
        if (normalizedOpt.isEmpty()) {
            return ComplianceDecision.invalidDestination();
        }
        String normalized = normalizedOpt.get();
        boolean optedOut = linkChannelOptOut
                || optOutService.isOptedOutInSnapshot(activeOptOutKeys, channel, normalized);
        Instant effectiveInstant = evaluationTime == null ? settings.nowInstant() : evaluationTime;
        return decide(channel, normalized, priority, optedOut, effectiveInstant);
    }

    private ComplianceDecision decide(
            OutreachChannel channel,
            String normalized,
            OutreachPriority priority,
            boolean optedOut,
            Instant evaluationTime) {
        if (optedOut) {
            if (channel == OutreachChannel.SMS) {
                if (priority.isEmergency()) {
                    // NEVER send SMS to an opted-out phone number, even on emergency broadcasts.
                    log.info("Outreach compliance: {} ({}) enforced for emergency SMS recipient",
                            CODE_SUPPRESSED_CARRIER_STOP, CODE_SMS_STOP_NEVER_OVERRIDE);
                    return ComplianceDecision.suppressedCarrierStop(normalized);
                }
                return ComplianceDecision.suppressedOptOut(normalized);
            }
            // Voice and email opt-outs are bypassed ONLY when explicitly marked emergency.
            if (!priority.isEmergency()) {
                return ComplianceDecision.suppressedOptOut(normalized);
            }
        }

        if (!priority.isEmergency() && channel.isPhoneChannel() && settings.isQuietHours(evaluationTime)) {
            return ComplianceDecision.suppressedQuietHours(normalized, settings.nextAllowedInstant(evaluationTime));
        }

        return ComplianceDecision.allowed(normalized);
    }

    private static boolean isTruthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.intValue() != 0;
        }
        String s = value.toString().trim().toLowerCase(Locale.ROOT);
        return "true".equals(s) || "1".equals(s) || "yes".equals(s);
    }

    private static boolean isTruthyRestrictionValue(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.intValue() != 0;
        }
        String s = value.toString().trim().toLowerCase(Locale.ROOT);
        return !s.isEmpty() && !"false".equals(s) && !"0".equals(s) && !"none".equals(s) && !"no".equals(s);
    }

    private static boolean isFalsy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return !b;
        }
        if (value instanceof Number n) {
            return n.intValue() == 0;
        }
        String s = value.toString().trim().toLowerCase(Locale.ROOT);
        return "false".equals(s) || "0".equals(s) || "no".equals(s) || "off".equals(s);
    }
}
