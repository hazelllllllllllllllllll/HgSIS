package org.hydrogen.feeds.wayne;

import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.LogicalType;

/**
 * Immutable point-in-time snapshot of the SIS data a feed is projected from, supplied by the host as the JSON
 * {@code payload} export parameter.
 *
 * <p>The snapshot may carry sensitive columns (date of birth, address, state id, IEP/504 flags, guardian phone,
 * court-order flag). They are modelled so the data-minimization tests can prove each vendor projection leaves them
 * out; no provider copies them to output. Unknown JSON properties are ignored at parse time, so a field this module
 * does not model can never reach any projection.
 *
 * <p>Parsing is fail-closed: missing, blank, malformed, duplicate-keyed or trailing-garbage payloads and rows missing
 * required identifiers raise {@link FeedExportException} with a fixed message that never echoes payload content.
 */
public record FeedPayload(
        String districtSlug,
        LocalDate asOfDate,
        List<Student> students,
        List<Guardian> guardians,
        List<Staff> staff) {

    /** Export parameter that carries the snapshot JSON. */
    public static final String PARAM_PAYLOAD = "payload";

    private static final Pattern SLUG = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");
    private static final String ACTIVE = "ACTIVE";

    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .withCoercionConfig(LogicalType.Boolean, cfg -> cfg
                    .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.String, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.EmptyString, CoercionAction.Fail))
            .build();

    public FeedPayload {
        students = copy(students);
        guardians = copy(guardians);
        staff = copy(staff);
    }

    /** Student row. Only the columns a given vendor needs are ever projected from it. */
    public record Student(
            String sisId,
            String lastName,
            String firstName,
            String schoolCode,
            String gradeLevel,
            String homeroom,
            String enrollmentStatus,
            String mealStatusCode,
            Integer graduationYear,
            String email,
            // Sensitive: modelled only so tests can prove they are never exported.
            String dateOfBirth,
            String homeAddress,
            String stateId,
            Boolean iepFlag,
            Boolean plan504Flag,
            Boolean courtOrderRestricted) {

        /** Enrolled today. Anything but an explicit ACTIVE (withdrawn, graduated, blank, unknown) is excluded. */
        public boolean active() {
            return isActive(enrollmentStatus);
        }

        /** Fail-closed: a court order is assumed unless the snapshot explicitly says there is none. */
        public boolean courtOrderAssumed() {
            return !Boolean.FALSE.equals(courtOrderRestricted);
        }
    }

    /** Guardian linked to one student. */
    public record Guardian(
            String studentSisId,
            String guardianName,
            String relationship,
            // Sensitive: never exported.
            String phone,
            Boolean pickupAuthorized,
            Boolean custodyRestricted) {

        /** Fail-closed: only an explicit pickupAuthorized=true with an explicit custodyRestricted=false qualifies. */
        public boolean mayPickUp() {
            return Boolean.TRUE.equals(pickupAuthorized) && Boolean.FALSE.equals(custodyRestricted);
        }
    }

    /** Staff member. */
    public record Staff(String staffId, String lastName, String firstName, String schoolCode, String email, String status) {

        public boolean active() {
            return isActive(status);
        }
    }

    /** Parses and validates the snapshot; never returns a partially valid payload. */
    public static FeedPayload parse(String json) {
        if (json == null || json.isBlank()) {
            throw new FeedExportException("Feed payload is missing");
        }
        FeedPayload payload;
        try {
            payload = MAPPER.readValue(json, FeedPayload.class);
        } catch (RuntimeException e) {
            // Deliberately no cause and no message: Jackson messages can quote the offending (student) value.
            throw new FeedExportException("Feed payload is malformed (" + e.getClass().getSimpleName() + ")");
        }
        if (payload == null) {
            throw new FeedExportException("Feed payload is missing");
        }
        payload.validate();
        return payload;
    }

    private void validate() {
        if (districtSlug == null || !SLUG.matcher(districtSlug).matches()) {
            throw invalid("districtSlug must be lowercase letters, digits and hyphens");
        }
        if (asOfDate == null) {
            throw invalid("asOfDate is required");
        }
        if (students == null || guardians == null || staff == null) {
            throw invalid("students, guardians and staff are all required (may be empty)");
        }
        Set<String> sisIds = new HashSet<>();
        for (Student s : students) {
            if (s == null) {
                throw invalid("students contains a null row");
            }
            requireText(s.sisId(), "student sisId");
            requireText(s.lastName(), "student lastName");
            requireText(s.firstName(), "student firstName");
            requireText(s.schoolCode(), "student schoolCode");
            if (s.graduationYear() != null && (s.graduationYear() < 1900 || s.graduationYear() > 2200)) {
                throw invalid("student graduationYear out of range");
            }
            if (!sisIds.add(cleanKey(s.sisId()))) {
                throw invalid("duplicate student sisId");
            }
        }
        for (Guardian g : guardians) {
            if (g == null) {
                throw invalid("guardians contains a null row");
            }
            requireText(g.studentSisId(), "guardian studentSisId");
            requireText(g.guardianName(), "guardian guardianName");
        }
        Set<String> staffIds = new HashSet<>();
        for (Staff st : staff) {
            if (st == null) {
                throw invalid("staff contains a null row");
            }
            requireText(st.staffId(), "staff staffId");
            requireText(st.lastName(), "staff lastName");
            requireText(st.firstName(), "staff firstName");
            requireText(st.schoolCode(), "staff schoolCode");
            if (!staffIds.add(cleanKey(st.staffId()))) {
                throw invalid("duplicate staff staffId");
            }
        }
    }

    private static String cleanKey(String value) {
        return SafeCsvWriter.stripControls(value == null ? "" : value).strip().toLowerCase(Locale.ROOT);
    }

    private static void requireText(String value, String what) {
        if (value == null || SafeCsvWriter.stripControls(value).isBlank()) {
            throw invalid(what + " is required");
        }
    }

    private static FeedExportException invalid(String why) {
        return new FeedExportException("Feed payload is invalid: " + why);
    }

    private static boolean isActive(String status) {
        return status != null && ACTIVE.equals(status.strip().toUpperCase(Locale.ROOT));
    }

    private static <T> List<T> copy(List<T> rows) {
        if (rows == null) {
            return null;
        }
        // List.copyOf would throw an NPE on a null element; keep nulls so validate() reports them uniformly.
        return java.util.Collections.unmodifiableList(new java.util.ArrayList<>(rows));
    }
}
