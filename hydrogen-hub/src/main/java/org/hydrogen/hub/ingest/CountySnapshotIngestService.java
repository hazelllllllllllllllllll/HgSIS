package org.hydrogen.hub.ingest;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.hub.ingest.CountySnapshotIngestPayload.IngestedAlert;
import org.hydrogen.hub.ingest.CountySnapshotIngestPayload.SubgroupMetricPoint;
import org.hydrogen.hub.model.CountyDistrict;
import org.hydrogen.hub.repository.CountyIngestRepository;
import org.hydrogen.hub.repository.CountyIngestRepository.AlertUpsert;
import org.hydrogen.hub.repository.CountyIngestRepository.MetricPointUpsert;
import org.hydrogen.hub.repository.CountyIngestRepository.PersistCommand;
import org.hydrogen.hub.repository.CountyIngestRepository.PersistResult;
import org.hydrogen.hub.suppression.SmallCellSuppressor;
import org.hydrogen.hub.suppression.SuppressedRate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Strictly validates, PII-filters, small-cell-verifies, and idempotently persists verified county
 * snapshot payloads into {@code hydrogen_county}.
 *
 * <p>Never accepts unsuppressed small cells ({@code 0 < n < threshold}), unknown JSON properties,
 * duplicate keys, or any PII-like field keys.
 */
@Service
@ConditionalOnHydrogenRole(HydrogenRole.HUB)
public class CountySnapshotIngestService {

    private static final int MAX_BASIS_POINTS = 10_000;
    private static final int ATTENDANCE_WARNING_THRESHOLD_BPS = 8_800;
    private static final int ATTENDANCE_CRITICAL_THRESHOLD_BPS = 8_000;
    private static final int MAX_SLUG_LENGTH = 63;
    private static final int MAX_SCHOOL_YEAR_LENGTH = 16;
    private static final int MAX_KEY_LENGTH = 64;
    private static final int MAX_ALERT_SUMMARY_LENGTH = 500;

    private static final Pattern SLUG_PATTERN = Pattern.compile("^[a-z0-9]([a-z0-9-]*[a-z0-9])?$");
    private static final Pattern EMAIL_VALUE_PATTERN =
            Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern SSN_VALUE_PATTERN = Pattern.compile("\\b\\d{3}-\\d{2}-\\d{4}\\b");

    private static final Set<String> VALID_ALERT_SEVERITIES = Set.of("info", "warning", "critical");

    private static final Set<String> FORBIDDEN_PII_EXACT_KEYS = Set.of(
            "firstname",
            "lastname",
            "middlename",
            "preferredfirstname",
            "givenname",
            "familyname",
            "surname",
            "fullname",
            "studentname",
            "studentid",
            "studentids",
            "students",
            "sisid",
            "statestudentid",
            "uic",
            "stateuic",
            "email",
            "emailaddress",
            "guardianemail",
            "parentemail",
            "phone",
            "phonenumber",
            "guardianphone",
            "parentphone",
            "mobile",
            "telephone",
            "birthdate",
            "dateofbirth",
            "dob",
            "ssn",
            "socialsecurity",
            "socialsecuritynumber",
            "address",
            "streetaddress",
            "homeaddress",
            "mailingaddress",
            "guardian",
            "guardianname",
            "parentname");

    private static final List<String> FORBIDDEN_PII_SUBSTRINGS = List.of(
            "firstname",
            "lastname",
            "middlename",
            "studentid",
            "studentname",
            "sisid",
            "birthdate",
            "dateofbirth",
            "socialsecurity",
            "streetaddress",
            "homeaddress",
            "mailingaddress",
            "guardian",
            "parentname",
            "email",
            "phone",
            "ssn");

    private static final JsonMapper STRICT_JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final CountyIngestRepository repository;
    private final SmallCellSuppressor suppressor;
    private final Clock clock;

    @Autowired
    public CountySnapshotIngestService(
            CountyIngestRepository repository,
            SmallCellSuppressor suppressor,
            ObjectProvider<Clock> clockProvider) {
        this(repository, suppressor, clockProvider.getIfAvailable(Clock::systemUTC));
    }

    public CountySnapshotIngestService(
            CountyIngestRepository repository, SmallCellSuppressor suppressor, Clock clock) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.suppressor = Objects.requireNonNull(suppressor, "suppressor");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Extracts the top-level {@code districtSlug} string from a raw JSON body when {@code
     * X-Hydrogen-District} is not provided, strictly rejecting duplicate keys or trailing tokens.
     */
    public Optional<String> peekDistrictSlug(byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0) {
            return Optional.empty();
        }
        try {
            JsonNode root = STRICT_JSON.readTree(rawBody);
            if (root == null || !root.isObject()) {
                return Optional.empty();
            }
            JsonNode slugNode = root.get("districtSlug");
            if (slugNode == null || !slugNode.isString()) {
                return Optional.empty();
            }
            String slug = slugNode.asString();
            return slug.isEmpty() ? Optional.empty() : Optional.of(slug);
        } catch (JacksonException e) {
            return Optional.empty();
        }
    }

    /** Verifies that {@code districtSlug} is registered and active in {@code dbo.county_districts}. */
    public CountyDistrict requireActiveDistrict(String districtSlug) {
        if (districtSlug == null || districtSlug.isBlank()) {
            throw new CountyIngestAuthException("missing_district");
        }
        String normalized = districtSlug.trim();
        Optional<CountyDistrict> found = repository.findDistrictBySlug(normalized);
        if (found.isEmpty() || !found.get().active() || !found.get().slug().equals(normalized)) {
            throw new CountyIngestAuthException("district_unknown_or_inactive");
        }
        return found.get();
    }

    /**
     * Validates and idempotently ingests an already-HMAC-authenticated raw JSON snapshot payload.
     */
    public CountySnapshotIngestReceipt ingest(String authenticatedDistrictSlug, byte[] rawBody) {
        CountyDistrict district = requireActiveDistrict(authenticatedDistrictSlug);
        if (rawBody == null || rawBody.length == 0) {
            throw new CountyIngestValidationException("invalid_schema", "Snapshot payload body must not be empty");
        }

        JsonNode root = parseStrictTree(rawBody);
        if (root == null || !root.isObject()) {
            throw new CountyIngestValidationException("invalid_schema", "Snapshot payload must be a JSON object");
        }

        // PII firewall check runs BEFORE schema binding so PII injections are explicitly rejected.
        rejectPiiKeys(root);

        CountySnapshotIngestPayload payload = bindStrictPayload(rawBody);

        validateHeaderAndSchema(district.slug(), payload);
        validateSmallCellInvariants(payload);

        List<MetricPointUpsert> metricPoints = validateAndMapSubgroups(payload.subgroupMetrics());
        List<AlertUpsert> alerts = validateAndBuildAlerts(payload);

        Instant now = Instant.now(clock);
        Instant recordedAt = payload.generatedAt().isAfter(now) ? now : payload.generatedAt();

        PersistCommand command = new PersistCommand(
                district.slug(),
                payload.schoolYear().trim(),
                payload.snapshotDate(),
                payload.totalEnrollment(),
                payload.attendanceRateBps(),
                payload.chronicAbsentCount(),
                payload.isChronicAbsentSuppressed(),
                payload.graduationCohortCount(),
                payload.graduationRateBps(),
                recordedAt,
                metricPoints,
                alerts);

        PersistResult result = repository.persistSnapshot(command);
        return new CountySnapshotIngestReceipt(
                "accepted",
                result.snapshotId(),
                district.slug(),
                payload.schoolYear().trim(),
                payload.snapshotDate(),
                result.metricPointsUpserted(),
                result.alertsUpserted(),
                now);
    }

    private JsonNode parseStrictTree(byte[] rawBody) {
        try {
            return STRICT_JSON.readTree(rawBody);
        } catch (JacksonException e) {
            throw new CountyIngestValidationException("invalid_schema", "Malformed JSON payload", e);
        }
    }

    private CountySnapshotIngestPayload bindStrictPayload(byte[] rawBody) {
        try {
            return STRICT_JSON.readValue(rawBody, CountySnapshotIngestPayload.class);
        } catch (JacksonException e) {
            throw new CountyIngestValidationException(
                    "invalid_schema", "Payload violates strict aggregate snapshot schema", e);
        }
    }

    private static void rejectPiiKeys(JsonNode node) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> entry : node.properties()) {
                String key = entry.getKey();
                if (isForbiddenPiiKey(key)) {
                    throw new CountyIngestValidationException(
                            "pii_rejected", "Forbidden PII field key rejected: " + key);
                }
                rejectPiiKeys(entry.getValue());
            }
        } else if (node.isArray()) {
            for (JsonNode element : node) {
                rejectPiiKeys(element);
            }
        }
    }

    static boolean isForbiddenPiiKey(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        String normalized = key.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
        if (FORBIDDEN_PII_EXACT_KEYS.contains(normalized)) {
            return true;
        }
        for (String sub : FORBIDDEN_PII_SUBSTRINGS) {
            if (normalized.contains(sub)) {
                return true;
            }
        }
        return false;
    }

    private void validateHeaderAndSchema(String authenticatedDistrictSlug, CountySnapshotIngestPayload payload) {
        if (payload == null) {
            throw new CountyIngestValidationException("invalid_schema", "Snapshot payload is required");
        }
        if (payload.districtSlug() == null || payload.districtSlug().isBlank()) {
            throw new CountyIngestValidationException("invalid_schema", "districtSlug is required");
        }
        if (!authenticatedDistrictSlug.equals(payload.districtSlug())) {
            throw new CountyIngestAuthException("district_slug_mismatch");
        }
        if (payload.districtSlug().length() > MAX_SLUG_LENGTH
                || !SLUG_PATTERN.matcher(payload.districtSlug()).matches()) {
            throw new CountyIngestValidationException("invalid_schema", "Invalid districtSlug format");
        }
        if (!CountySnapshotIngestPayload.CURRENT_SCHEMA_VERSION.equals(payload.schemaVersion())) {
            throw new CountyIngestValidationException(
                    "invalid_schema",
                    "Unsupported schemaVersion: expected " + CountySnapshotIngestPayload.CURRENT_SCHEMA_VERSION);
        }
        if (payload.schoolYear() == null
                || payload.schoolYear().isBlank()
                || payload.schoolYear().trim().length() > MAX_SCHOOL_YEAR_LENGTH) {
            throw new CountyIngestValidationException("invalid_schema", "schoolYear must be 1..16 non-blank chars");
        }
        if (payload.snapshotDate() == null) {
            throw new CountyIngestValidationException("invalid_schema", "snapshotDate is required");
        }
        if (payload.generatedAt() == null) {
            throw new CountyIngestValidationException("invalid_schema", "generatedAt is required");
        }
    }

    private void validateSmallCellInvariants(CountySnapshotIngestPayload payload) {
        int threshold = suppressor.threshold();
        if (payload.suppressionThreshold() == null || payload.suppressionThreshold() < threshold) {
            throw new CountyIngestValidationException(
                    "small_cell_violation",
                    "suppressionThreshold must be at least " + threshold);
        }

        // 1. Suppressed flags MUST null out their corresponding numeric fields.
        if (payload.isTotalEnrollmentSuppressed() && payload.totalEnrollment() != null) {
            throw new CountyIngestValidationException(
                    "small_cell_violation", "Suppressed totalEnrollment must be null");
        }
        if (payload.isAttendanceRateSuppressed() && payload.attendanceRateBps() != null) {
            throw new CountyIngestValidationException(
                    "small_cell_violation", "Suppressed attendanceRateBps must be null");
        }
        if (payload.isChronicAbsentSuppressed()
                && (payload.chronicAbsentCount() != null || payload.chronicAbsentRateBps() != null)) {
            throw new CountyIngestValidationException(
                    "small_cell_violation", "Suppressed chronic absenteeism metrics must be null");
        }
        if (payload.isGraduationCohortSuppressed() && payload.graduationCohortCount() != null) {
            throw new CountyIngestValidationException(
                    "small_cell_violation", "Suppressed graduationCohortCount must be null");
        }
        if (payload.isGraduationRateSuppressed() && payload.graduationRateBps() != null) {
            throw new CountyIngestValidationException(
                    "small_cell_violation", "Suppressed graduationRateBps must be null");
        }

        // 2. Enrollment primary suppression.
        Integer enrollment = payload.totalEnrollment();
        if (enrollment != null) {
            if (enrollment < 0) {
                throw new CountyIngestValidationException("small_cell_violation", "totalEnrollment must be >= 0");
            }
            if (enrollment > 0 && enrollment < threshold) {
                throw new CountyIngestValidationException(
                        "small_cell_violation", "Unsuppressed small cell in totalEnrollment (< " + threshold + ")");
            }
        }

        // 3. Attendance rate range and denominator protection.
        Integer attendanceRateBps = payload.attendanceRateBps();
        if (attendanceRateBps != null) {
            validateRateBpsRange("attendanceRateBps", attendanceRateBps);
            if (payload.isTotalEnrollmentSuppressed() || enrollment == null || enrollment < threshold) {
                throw new CountyIngestValidationException(
                        "small_cell_violation",
                        "attendanceRateBps cannot be reported when totalEnrollment is suppressed or < " + threshold);
            }
        }

        // 4. Chronic absence primary, non-null denominator, numerator <= denominator, and complement protection.
        Integer chronicCount = payload.chronicAbsentCount();
        if (chronicCount != null) {
            if (chronicCount < 0) {
                throw new CountyIngestValidationException(
                        "small_cell_violation", "chronicAbsentCount must be >= 0");
            }
            if (chronicCount > 0 && chronicCount < threshold) {
                throw new CountyIngestValidationException(
                        "small_cell_violation",
                        "Unsuppressed small cell in chronicAbsentCount (< " + threshold + ")");
            }
            if (payload.isTotalEnrollmentSuppressed() || enrollment == null) {
                throw new CountyIngestValidationException(
                        "small_cell_violation",
                        "chronicAbsentCount cannot be reported when totalEnrollment is null or suppressed");
            }
            if (chronicCount > 0 && enrollment < threshold) {
                throw new CountyIngestValidationException(
                        "small_cell_violation",
                        "chronicAbsentCount cannot be reported when totalEnrollment < " + threshold);
            }
            if (chronicCount > enrollment) {
                throw new CountyIngestValidationException(
                        "small_cell_violation", "chronicAbsentCount must not exceed totalEnrollment");
            }
            int complement = enrollment - chronicCount;
            if (enrollment > 0 && complement > 0 && complement < threshold) {
                throw new CountyIngestValidationException(
                        "small_cell_violation",
                        "chronicAbsentCount reveals a small complement (< " + threshold + ")");
            }
        }
        Integer chronicRateBps = payload.chronicAbsentRateBps();
        if (chronicRateBps != null) {
            validateRateBpsRange("chronicAbsentRateBps", chronicRateBps);
            if (payload.isTotalEnrollmentSuppressed() || enrollment == null || enrollment < threshold) {
                throw new CountyIngestValidationException(
                        "small_cell_violation",
                        "chronicAbsentRateBps cannot be reported when totalEnrollment is suppressed or < "
                                + threshold);
            }
        }

        // 5. Graduation cohort & rate protection (graduation cohort MUST be >= threshold when rate present).
        Integer gradCohort = payload.graduationCohortCount();
        if (gradCohort != null) {
            if (gradCohort < 0) {
                throw new CountyIngestValidationException(
                        "small_cell_violation", "graduationCohortCount must be >= 0");
            }
            if (gradCohort > 0 && gradCohort < threshold) {
                throw new CountyIngestValidationException(
                        "small_cell_violation",
                        "Unsuppressed small cell in graduationCohortCount (< " + threshold + ")");
            }
        }
        Integer gradRateBps = payload.graduationRateBps();
        if (gradRateBps != null) {
            validateRateBpsRange("graduationRateBps", gradRateBps);
            if (payload.isGraduationCohortSuppressed() || gradCohort == null || gradCohort < threshold) {
                throw new CountyIngestValidationException(
                        "small_cell_violation",
                        "graduationRateBps requires unsuppressed graduationCohortCount >= " + threshold);
            }
            SuppressedRate check = suppressor.suppressStoredRateBps(gradRateBps, gradCohort, true);
            if (check.suppressed()) {
                throw new CountyIngestValidationException(
                        "small_cell_violation",
                        "graduationRateBps reveals a small numerator or complement (< " + threshold + ")");
            }
        }
    }

    private List<MetricPointUpsert> validateAndMapSubgroups(List<SubgroupMetricPoint> points) {
        if (points == null || points.isEmpty()) {
            return List.of();
        }
        int threshold = suppressor.threshold();
        List<MetricPointUpsert> mapped = new ArrayList<>(points.size());
        Set<String> seenKeys = new HashSet<>();
        Map<String, List<SubgroupMetricPoint>> byMetricAndPeriod = new LinkedHashMap<>();

        for (SubgroupMetricPoint point : points) {
            if (point == null) {
                throw new CountyIngestValidationException(
                        "invalid_schema", "subgroupMetrics must not contain null entries");
            }
            if (point.metricKey() == null
                    || point.metricKey().isBlank()
                    || point.metricKey().trim().length() > MAX_KEY_LENGTH) {
                throw new CountyIngestValidationException(
                        "invalid_schema", "Subgroup metricKey must be 1..64 non-blank chars");
            }
            if (point.subgroupKey() == null
                    || point.subgroupKey().isBlank()
                    || point.subgroupKey().trim().length() > MAX_KEY_LENGTH) {
                throw new CountyIngestValidationException(
                        "invalid_schema", "Subgroup subgroupKey must be 1..64 non-blank chars");
            }
            if (point.periodDate() == null) {
                throw new CountyIngestValidationException("invalid_schema", "Subgroup periodDate is required");
            }

            String metricKey = point.metricKey().trim();
            String subgroupKey = point.subgroupKey().trim();
            String dedupeKey = metricKey + "\0" + subgroupKey + "\0" + point.periodDate();
            if (!seenKeys.add(dedupeKey)) {
                throw new CountyIngestValidationException(
                        "invalid_schema",
                        "Duplicate subgroup metric point for " + metricKey + "/" + subgroupKey);
            }

            if (point.isSuppressed()) {
                if (point.numerator() != null || point.denominator() != null) {
                    throw new CountyIngestValidationException(
                            "small_cell_violation",
                            "Suppressed subgroup metric must have null numerator and denominator");
                }
            } else {
                Integer num = point.numerator();
                Integer den = point.denominator();
                if (num == null || den == null) {
                    throw new CountyIngestValidationException(
                            "invalid_schema",
                            "Unsuppressed subgroup metric must include both numerator and denominator");
                }
                if (num < 0 || den < 0) {
                    throw new CountyIngestValidationException(
                            "small_cell_violation",
                            "Subgroup numerator and denominator must be non-negative");
                }
                if (num > den) {
                    throw new CountyIngestValidationException(
                            "small_cell_violation",
                            "Subgroup numerator must not exceed denominator");
                }
                if (num > 0 && num < threshold) {
                    throw new CountyIngestValidationException(
                            "small_cell_violation",
                            "Unsuppressed small cell in subgroup numerator (< " + threshold + ")");
                }
                if (den > 0 && den < threshold) {
                    throw new CountyIngestValidationException(
                            "small_cell_violation",
                            "Unsuppressed small cell in subgroup denominator (< " + threshold + ")");
                }
                int complement = den - num;
                if (complement > 0 && complement < threshold) {
                    throw new CountyIngestValidationException(
                            "small_cell_violation",
                            "Subgroup metric reveals a small complement (< " + threshold + ")");
                }
            }

            String groupKey = metricKey + "\0" + point.periodDate();
            byMetricAndPeriod.computeIfAbsent(groupKey, k -> new ArrayList<>()).add(point);
            mapped.add(new MetricPointUpsert(
                    metricKey, subgroupKey, point.periodDate(), point.numerator(), point.denominator(), point.isSuppressed()));
        }

        // Verify complementary suppression per (metricKey, periodDate) group.
        for (List<SubgroupMetricPoint> group : byMetricAndPeriod.values()) {
            validateComplementarySuppression(group, threshold);
        }

        return List.copyOf(mapped);
    }

    private static void validateComplementarySuppression(List<SubgroupMetricPoint> group, int threshold) {
        int suppressedCount = 0;
        int visibleNonZeroCount = 0;
        long visibleNumeratorSum = 0;
        Integer sharedDenominator = null;
        boolean consistentDenominator = true;

        for (SubgroupMetricPoint point : group) {
            if (point.isSuppressed()) {
                suppressedCount++;
            } else {
                int num = point.numerator();
                int den = point.denominator();
                if (num > 0) {
                    visibleNonZeroCount++;
                }
                visibleNumeratorSum += num;
                if (sharedDenominator == null) {
                    sharedDenominator = den;
                } else if (sharedDenominator != den) {
                    consistentDenominator = false;
                }
            }
        }

        if (suppressedCount == 1 && visibleNonZeroCount > 0) {
            throw new CountyIngestValidationException(
                    "small_cell_violation",
                    "Subgroup breakdown missing complementary suppression for single suppressed cell");
        }
        if (suppressedCount > 0 && consistentDenominator && sharedDenominator != null) {
            long hiddenSum = sharedDenominator - visibleNumeratorSum;
            if (hiddenSum > 0 && hiddenSum < threshold) {
                throw new CountyIngestValidationException(
                        "small_cell_violation",
                        "Suppressed subgroup cells sum to less than " + threshold + " and leak via subtraction");
            }
        }
    }

    private List<AlertUpsert> validateAndBuildAlerts(CountySnapshotIngestPayload payload) {
        List<AlertUpsert> alerts = new ArrayList<>();
        Set<String> suppliedCategories = new HashSet<>();

        if (payload.alerts() != null) {
            for (IngestedAlert alert : payload.alerts()) {
                if (alert == null) {
                    throw new CountyIngestValidationException(
                            "invalid_schema", "alerts must not contain null entries");
                }
                String severity = alert.severity() == null ? "" : alert.severity().trim().toLowerCase(Locale.ROOT);
                if (!VALID_ALERT_SEVERITIES.contains(severity)) {
                    throw new CountyIngestValidationException(
                            "invalid_schema", "Alert severity must be info, warning, or critical");
                }
                String category = alert.category() == null ? "" : alert.category().trim();
                if (category.isEmpty() || category.length() > MAX_KEY_LENGTH) {
                    throw new CountyIngestValidationException(
                            "invalid_schema", "Alert category must be 1..64 non-blank chars");
                }
                String summary = alert.summaryText() == null ? "" : alert.summaryText().trim();
                if (summary.isEmpty() || summary.length() > MAX_ALERT_SUMMARY_LENGTH) {
                    throw new CountyIngestValidationException(
                            "invalid_schema", "Alert summaryText must be 1..500 non-blank chars");
                }
                if (EMAIL_VALUE_PATTERN.matcher(summary).find() || SSN_VALUE_PATTERN.matcher(summary).find()) {
                    throw new CountyIngestValidationException(
                            "pii_rejected", "Alert summaryText must not contain PII patterns");
                }
                suppliedCategories.add(category.toLowerCase(Locale.ROOT));
                alerts.add(new AlertUpsert(severity, category, summary));
            }
        }

        // Automatically emit an aggregate-only operational alert when attendance dips below 88.0%.
        Integer attendanceBps = payload.attendanceRateBps();
        if (!payload.isAttendanceRateSuppressed()
                && attendanceBps != null
                && attendanceBps < ATTENDANCE_WARNING_THRESHOLD_BPS
                && !suppliedCategories.contains("attendance")) {
            String severity = attendanceBps < ATTENDANCE_CRITICAL_THRESHOLD_BPS ? "critical" : "warning";
            String summary = "Aggregate attendance rate was "
                    + SuppressedRate.formatBps(attendanceBps)
                    + " on "
                    + payload.snapshotDate()
                    + " (below 88.0% threshold).";
            alerts.add(new AlertUpsert(severity, "attendance", summary));
        }

        // Deduplicate alerts by (category, summaryText) preserving order.
        Map<String, AlertUpsert> deduped = new HashMap<>();
        List<AlertUpsert> ordered = new ArrayList<>(alerts.size());
        for (AlertUpsert alert : alerts) {
            String key = alert.category() + "\0" + alert.summaryText();
            if (deduped.putIfAbsent(key, alert) == null) {
                ordered.add(alert);
            }
        }
        return List.copyOf(ordered);
    }

    private static void validateRateBpsRange(String field, int rateBps) {
        if (rateBps < 0 || rateBps > MAX_BASIS_POINTS) {
            throw new CountyIngestValidationException(
                    "small_cell_violation", field + " must be within 0..10000 basis points");
        }
    }
}
