package org.hydrogen.domain.olr;

import static org.hydrogen.domain.olr.OlrModels.*;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.portals.GuardianPortalFlags;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Domain service for returning-family Annual Data Confirmation ({@code V081}):
 * <ul>
 *   <li>Optional Family Portal schedule-gating check ({@link #isScheduleGatedForGuardian});</li>
 *   <li>Guardian-scoped prefill of active linked students, household addresses, and confirmation status;</li>
 *   <li>Audited submission with address-change detection (routing address changes to
 *       {@code residency_review} without overwriting verified {@code dbo.households} rows, while
 *       applying safe contact/preferred-name updates under {@link ActorContextConnection});</li>
 *   <li>School-by-school completion rollup metrics for registrars.</li>
 * </ul>
 */
@Service
public class AnnualDataConfirmationService {

    public static final String STATUS_PENDING = "pending";
    public static final String STATUS_CONFIRMED = "confirmed";
    public static final String STATUS_RESIDENCY_REVIEW = "residency_review";

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final Clock clock;

    @Autowired
    public AnnualDataConfirmationService() {
        this(Clock.systemUTC());
    }

    public AnnualDataConfirmationService(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Returns {@code true} ONLY when the district's current campaign has both
     * {@code data_confirmation_enabled = 1} and {@code gate_schedule_until_confirmed = 1},
     * {@code guardianUserId} is actively linked to {@code studentId}, AND the student has no
     * {@code confirmed} or {@code residency_review} record in {@code dbo.annual_data_confirmations}
     * for the current school year.
     */
    public boolean isScheduleGatedForGuardian(DataSource ds, long guardianUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (guardianUserId <= 0 || studentId <= 0) {
            return false;
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<Long> schoolYearIdOpt = findCurrentSchoolYearId(jdbc);
        if (schoolYearIdOpt.isEmpty()) {
            return false;
        }
        long schoolYearId = schoolYearIdOpt.get();

        record GateFlags(boolean confirmEnabled, boolean gateSchedule) {}
        Optional<GateFlags> flagsOpt = jdbc.sql("""
                        SELECT data_confirmation_enabled, gate_schedule_until_confirmed
                        FROM dbo.olr_public_campaigns
                        WHERE school_year_id = ?
                        """)
                .param(schoolYearId)
                .query((rs, rowNum) -> new GateFlags(
                        rs.getBoolean("data_confirmation_enabled"),
                        rs.getBoolean("gate_schedule_until_confirmed")))
                .optional();

        if (flagsOpt.isEmpty() || !flagsOpt.get().confirmEnabled() || !flagsOpt.get().gateSchedule()) {
            return false;
        }

        // Only gate guardians actively linked to this student (never student self-viewers or unlinked users).
        Integer linkedCount = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.guardians AS g
                        JOIN dbo.student_guardians AS sg ON sg.guardian_id = g.id
                        WHERE g.user_id = ?
                          AND sg.student_id = ?
                          AND sg.ended_at IS NULL
                        """)
                .params(guardianUserId, studentId)
                .query(Integer.class)
                .single();
        if (linkedCount == null || linkedCount == 0) {
            return false;
        }

        Integer completedCount = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.annual_data_confirmations
                        WHERE school_year_id = ?
                          AND student_id = ?
                          AND status IN (N'confirmed', N'residency_review')
                        """)
                .params(schoolYearId, studentId)
                .query(Integer.class)
                .single();
        return completedCount == null || completedCount == 0;
    }

    /**
     * Lists every active student linked to {@code guardianUserId} ({@code student_guardians.ended_at IS NULL})
     * with prefilled household address, guardian contact info, and current school year confirmation status.
     */
    public List<ConfirmationStudentDraft> listGuardianStudentsForConfirmation(
            DataSource ds, long guardianUserId) {
        Objects.requireNonNull(ds, "ds");
        if (guardianUserId <= 0) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<GuardianInfo> guardianOpt = findGuardianForUser(jdbc, guardianUserId);
        if (guardianOpt.isEmpty()) {
            return List.of();
        }
        GuardianInfo guardian = guardianOpt.get();
        long schoolYearId = findCurrentSchoolYearId(jdbc).orElse(-1L);

        return loadGuardianDrafts(jdbc, guardian, schoolYearId, null);
    }

    /**
     * Submits a guardian's Annual Data Confirmation for one linked student.
     *
     * <p>When the submitted residential address differs from the verified {@code dbo.households}
     * address, records {@code address_changed = 1}, sets {@code status = 'residency_review'}, and
     * persists {@code proposed_address_json} without overwriting the verified {@code dbo.households}
     * row. When unchanged, sets {@code status = 'confirmed'} and applies guardian phone, guardian
     * email, and student preferred first name updates atomically via {@link ActorContextConnection}.
     */
    public ConfirmationStudentDraft submitConfirmation(
            DataSource ds, long guardianUserId, AnnualConfirmationSubmitRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        if (guardianUserId <= 0) {
            throw new IllegalArgumentException("guardianUserId must be positive.");
        }
        if (req.studentId() <= 0) {
            throw new IllegalArgumentException("studentId must be positive.");
        }
        String eSignedName = requireText(req.eSignedName(), "Electronic signature name", 160);

        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolYearId = findCurrentSchoolYearId(jdbc)
                .orElseThrow(() -> new IllegalStateException("No school year is configured in this district."));

        GuardianInfo guardian = findGuardianForUser(jdbc, guardianUserId)
                .orElseThrow(() -> new SecurityException("No guardian profile is linked to user " + guardianUserId));

        Integer activeLink = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.student_guardians AS sg
                        JOIN dbo.students AS s ON s.id = sg.student_id
                        WHERE sg.guardian_id = ?
                          AND sg.student_id = ?
                          AND sg.ended_at IS NULL
                          AND s.status = N'active'
                        """)
                .params(guardian.id(), req.studentId())
                .query(Integer.class)
                .single();
        if (activeLink == null || activeLink == 0) {
            throw new SecurityException(
                    "Guardian is not actively linked to student " + req.studentId());
        }

        Optional<AddressParts> existingAddressOpt = loadStudentHouseholdAddress(jdbc, req.studentId());
        String submittedStreet1 = trimToNull(req.streetLine1(), 200);
        String submittedStreet2 = trimToNull(req.streetLine2(), 200);
        String submittedCity = trimToNull(req.city(), 100);
        String submittedState = trimToNull(req.stateCode(), 2);
        if (submittedState != null) {
            submittedState = submittedState.toUpperCase(Locale.ROOT);
        }
        String submittedPostal = trimToNull(req.postalCode(), 10);

        AddressParts submittedAddress = new AddressParts(
                submittedStreet1, submittedStreet2, submittedCity, submittedState, submittedPostal);
        boolean addressChanged = isAddressChanged(existingAddressOpt.orElse(null), submittedAddress);
        String targetStatus = addressChanged ? STATUS_RESIDENCY_REVIEW : STATUS_CONFIRMED;

        String cleanPreferredFirst = trimToNull(req.preferredFirstName(), 100);
        String cleanHomeLanguage = trimToNull(req.homeLanguage(), 50);
        String cleanPhoneMobile = trimToNull(req.guardianPhoneMobile(), 30);
        String cleanGuardianEmail = trimToNull(req.guardianEmail(), 320);
        String cleanEmergencyName = trimToNull(req.emergencyContactName(), 160);
        String cleanEmergencyPhone = trimToNull(req.emergencyContactPhone(), 30);

        Map<String, Object> demographics = new LinkedHashMap<>();
        demographics.put("preferredFirstName", cleanPreferredFirst);
        demographics.put("homeLanguage", cleanHomeLanguage);

        Map<String, Object> contacts = new LinkedHashMap<>();
        contacts.put("guardianPhoneMobile", cleanPhoneMobile);
        contacts.put("guardianEmail", cleanGuardianEmail);
        contacts.put("emergencyContactName", cleanEmergencyName);
        contacts.put("emergencyContactPhone", cleanEmergencyPhone);

        Map<String, Object> permissions = new LinkedHashMap<>();
        permissions.put("directoryOptOut", req.directoryOptOut());
        permissions.put("handbookAcknowledged", req.handbookAcknowledged());

        String demographicsJson = JSON.writeValueAsString(demographics);
        String contactsJson = JSON.writeValueAsString(contacts);
        String permissionsJson = JSON.writeValueAsString(permissions);

        String proposedAddressJson = null;
        if (addressChanged) {
            Map<String, Object> proposed = new LinkedHashMap<>();
            proposed.put("streetLine1", submittedStreet1);
            proposed.put("streetLine2", submittedStreet2);
            proposed.put("city", submittedCity);
            proposed.put("stateCode", submittedState);
            proposed.put("postalCode", submittedPostal);
            proposedAddressJson = JSON.writeValueAsString(proposed);
        }

        Timestamp signedAtUtc = toUtcTimestamp(clock.instant());
        String finalProposedJson = proposedAddressJson;

        try {
            new ActorContextConnection(ds).runAs(guardianUserId, conn -> {
                boolean previousAutoCommit = conn.getAutoCommit();
                if (previousAutoCommit) {
                    conn.setAutoCommit(false);
                }
                try {
                    Long existingId = null;
                    try (PreparedStatement check = conn.prepareStatement("""
                            SELECT id
                            FROM dbo.annual_data_confirmations
                            WHERE school_year_id = ? AND student_id = ?
                            """)) {
                        check.setLong(1, schoolYearId);
                        check.setLong(2, req.studentId());
                        try (ResultSet rs = check.executeQuery()) {
                            if (rs.next()) {
                                existingId = rs.getLong(1);
                            }
                        }
                    }

                    if (existingId != null) {
                        try (PreparedStatement upd = conn.prepareStatement("""
                                UPDATE dbo.annual_data_confirmations
                                   SET guardian_id = ?,
                                       status = ?,
                                       confirmed_demographics_json = ?,
                                       confirmed_contacts_json = ?,
                                       confirmed_permissions_json = ?,
                                       address_changed = ?,
                                       proposed_address_json = ?,
                                       e_signed_name = ?,
                                       e_signed_at = ?,
                                       updated_at = SYSUTCDATETIME()
                                 WHERE id = ?
                                """)) {
                            upd.setLong(1, guardian.id());
                            upd.setString(2, targetStatus);
                            upd.setString(3, demographicsJson);
                            upd.setString(4, contactsJson);
                            upd.setString(5, permissionsJson);
                            upd.setBoolean(6, addressChanged);
                            setNullableString(upd, 7, finalProposedJson);
                            upd.setString(8, eSignedName);
                            upd.setTimestamp(9, signedAtUtc);
                            upd.setLong(10, existingId);
                            upd.executeUpdate();
                        }
                    } else {
                        try (PreparedStatement ins = conn.prepareStatement("""
                                INSERT INTO dbo.annual_data_confirmations (
                                    school_year_id, student_id, guardian_id, status,
                                    confirmed_demographics_json, confirmed_contacts_json, confirmed_permissions_json,
                                    address_changed, proposed_address_json, e_signed_name, e_signed_at
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """)) {
                            ins.setLong(1, schoolYearId);
                            ins.setLong(2, req.studentId());
                            ins.setLong(3, guardian.id());
                            ins.setString(4, targetStatus);
                            ins.setString(5, demographicsJson);
                            ins.setString(6, contactsJson);
                            ins.setString(7, permissionsJson);
                            ins.setBoolean(8, addressChanged);
                            setNullableString(ins, 9, finalProposedJson);
                            ins.setString(10, eSignedName);
                            ins.setTimestamp(11, signedAtUtc);
                            ins.executeUpdate();
                        }
                    }

                    if (!addressChanged) {
                        if (cleanPreferredFirst != null) {
                            try (PreparedStatement updStudent = conn.prepareStatement("""
                                    UPDATE dbo.students
                                       SET preferred_first_name = ?,
                                           updated_at = SYSUTCDATETIME()
                                     WHERE id = ?
                                    """)) {
                                updStudent.setString(1, cleanPreferredFirst);
                                updStudent.setLong(2, req.studentId());
                                updStudent.executeUpdate();
                            }
                        }

                        if (cleanHomeLanguage != null) {
                            String existingCustomJson = null;
                            try (PreparedStatement selCustom = conn.prepareStatement(
                                    "SELECT custom_fields_json FROM dbo.students WHERE id = ?")) {
                                selCustom.setLong(1, req.studentId());
                                try (ResultSet rs = selCustom.executeQuery()) {
                                    if (rs.next()) {
                                        existingCustomJson = rs.getString(1);
                                    }
                                }
                            }
                            Map<String, Object> fields = new LinkedHashMap<>();
                            if (existingCustomJson != null && !existingCustomJson.isBlank()) {
                                try {
                                    Map<String, Object> parsed = JSON.readValue(existingCustomJson, MAP_TYPE);
                                    if (parsed != null) {
                                        fields.putAll(parsed);
                                    }
                                } catch (RuntimeException ignored) {
                                    // Replace malformed JSON cleanly if present.
                                }
                            }
                            fields.put("homeLanguage", cleanHomeLanguage);
                            try (PreparedStatement updCustom = conn.prepareStatement("""
                                    UPDATE dbo.students
                                       SET custom_fields_json = ?,
                                           updated_at = SYSUTCDATETIME()
                                     WHERE id = ?
                                    """)) {
                                updCustom.setString(1, JSON.writeValueAsString(fields));
                                updCustom.setLong(2, req.studentId());
                                updCustom.executeUpdate();
                            }
                        }

                        if (cleanPhoneMobile != null || cleanGuardianEmail != null) {
                            try (PreparedStatement updGuardian = conn.prepareStatement("""
                                    UPDATE dbo.guardians
                                       SET phone_mobile = COALESCE(?, phone_mobile),
                                           email = COALESCE(?, email),
                                           updated_at = SYSUTCDATETIME()
                                     WHERE id = ?
                                    """)) {
                                setNullableString(updGuardian, 1, cleanPhoneMobile);
                                setNullableString(updGuardian, 2, cleanGuardianEmail);
                                updGuardian.setLong(3, guardian.id());
                                updGuardian.executeUpdate();
                            }
                        }
                    }

                    if (previousAutoCommit) {
                        conn.commit();
                    }
                } catch (SQLException ex) {
                    if (previousAutoCommit) {
                        try {
                            conn.rollback();
                        } catch (SQLException rollbackEx) {
                            ex.addSuppressed(rollbackEx);
                        }
                    }
                    throw ex;
                } finally {
                    if (previousAutoCommit) {
                        try {
                            conn.setAutoCommit(true);
                        } catch (SQLException ignored) {
                            // ActorContextConnection handles cleanup.
                        }
                    }
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException(
                    "Failed to save Annual Data Confirmation for student " + req.studentId(), ex);
        }

        GuardianInfo reloadedGuardian = findGuardianForUser(jdbc, guardianUserId).orElse(guardian);
        List<ConfirmationStudentDraft> refreshed =
                loadGuardianDrafts(jdbc, reloadedGuardian, schoolYearId, req.studentId());
        if (refreshed.isEmpty()) {
            throw new IllegalStateException(
                    "Confirmed student draft could not be reloaded for student " + req.studentId());
        }
        return refreshed.getFirst();
    }

    /** Returns a school-by-school Annual Data Confirmation completion rollup for registrars. */
    public List<ConfirmationCompletionSummary> listSchoolCompletionSummaries(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolYearId = findCurrentSchoolYearId(jdbc).orElse(-1L);

        return jdbc.sql("""
                        SELECT
                            sc.id AS school_id,
                            sc.name AS school_name,
                            COUNT(s.id) AS total_students,
                            SUM(CASE WHEN s.id IS NOT NULL AND adc.status = N'confirmed' THEN 1 ELSE 0 END) AS confirmed_count,
                            SUM(CASE WHEN s.id IS NOT NULL AND adc.status = N'residency_review' THEN 1 ELSE 0 END) AS residency_review_count,
                            SUM(CASE WHEN s.id IS NOT NULL AND (adc.id IS NULL OR adc.status = N'pending') THEN 1 ELSE 0 END) AS pending_count
                        FROM dbo.schools AS sc
                        LEFT JOIN dbo.students AS s
                               ON s.school_id = sc.id
                              AND s.status = N'active'
                        LEFT JOIN dbo.annual_data_confirmations AS adc
                               ON adc.student_id = s.id
                              AND adc.school_year_id = ?
                        WHERE sc.active = 1
                        GROUP BY sc.id, sc.name
                        ORDER BY sc.name ASC, sc.id ASC
                        """)
                .param(schoolYearId)
                .query((rs, rowNum) -> new ConfirmationCompletionSummary(
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getInt("total_students"),
                        rs.getInt("confirmed_count"),
                        rs.getInt("residency_review_count"),
                        rs.getInt("pending_count")))
                .list();
    }

    // ---- Internal queries & helpers --------------------------------------------------------------------

    private record GuardianInfo(
            long id,
            String firstName,
            String lastName,
            String email,
            String phoneMobile,
            String phoneHome,
            String phoneWork,
            String preferredLanguage) {

        String displayName() {
            String f = firstName == null ? "" : firstName.trim();
            String l = lastName == null ? "" : lastName.trim();
            return (f + " " + l).trim();
        }

        String primaryPhone() {
            for (String candidate : new String[] {phoneMobile, phoneHome, phoneWork}) {
                if (candidate != null && !candidate.isBlank()) {
                    return candidate.trim();
                }
            }
            return null;
        }
    }

    private record AddressParts(
            String streetLine1,
            String streetLine2,
            String city,
            String stateCode,
            String postalCode) {

        boolean isAllBlank() {
            return isBlank(streetLine1)
                    && isBlank(streetLine2)
                    && isBlank(city)
                    && isBlank(stateCode)
                    && isBlank(postalCode);
        }
    }

    private static Optional<Long> findCurrentSchoolYearId(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT TOP (1) id
                        FROM dbo.school_years
                        ORDER BY is_current DESC, ends_on DESC, id DESC
                        """)
                .query(Long.class)
                .optional();
    }

    private static Optional<GuardianInfo> findGuardianForUser(JdbcClient jdbc, long userId) {
        return jdbc.sql("""
                        SELECT id, first_name, last_name, email, phone_mobile, phone_home, phone_work, preferred_language
                        FROM dbo.guardians
                        WHERE user_id = ?
                        """)
                .param(userId)
                .query((rs, rowNum) -> new GuardianInfo(
                        rs.getLong("id"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getString("email"),
                        rs.getString("phone_mobile"),
                        rs.getString("phone_home"),
                        rs.getString("phone_work"),
                        rs.getString("preferred_language")))
                .optional();
    }

    private static Optional<AddressParts> loadStudentHouseholdAddress(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT TOP (1) h.street_line_1, h.street_line_2, h.city, h.state_code, h.postal_code
                        FROM dbo.household_members AS hm
                        JOIN dbo.households AS h ON h.id = hm.household_id
                        WHERE hm.student_id = ?
                        ORDER BY h.id ASC
                        """)
                .param(studentId)
                .query((rs, rowNum) -> new AddressParts(
                        rs.getString("street_line_1"),
                        rs.getString("street_line_2"),
                        rs.getString("city"),
                        rs.getString("state_code"),
                        rs.getString("postal_code")))
                .optional();
    }

    private static List<ConfirmationStudentDraft> loadGuardianDrafts(
            JdbcClient jdbc, GuardianInfo guardian, long schoolYearId, Long studentIdFilter) {
        StringBuilder sql = new StringBuilder("""
                SELECT
                    s.id AS student_id,
                    COALESCE(NULLIF(LTRIM(RTRIM(s.preferred_first_name)), N''), s.first_name) AS first_name,
                    s.last_name,
                    s.grade_level,
                    COALESCE(
                        CASE WHEN adc.confirmed_demographics_json IS NOT NULL
                                  AND ISJSON(adc.confirmed_demographics_json) = 1
                             THEN JSON_VALUE(adc.confirmed_demographics_json, N'$.homeLanguage') COLLATE DATABASE_DEFAULT END,
                        el.home_language_code COLLATE DATABASE_DEFAULT,
                        CASE WHEN s.custom_fields_json IS NOT NULL
                                  AND ISJSON(s.custom_fields_json) = 1
                             THEN JSON_VALUE(s.custom_fields_json, N'$.homeLanguage') COLLATE DATABASE_DEFAULT END,
                        CAST(? AS NVARCHAR(100)) COLLATE DATABASE_DEFAULT
                    ) AS home_language,
                    hh.street_line_1,
                    hh.city,
                    hh.state_code,
                    hh.postal_code,
                    sg.educational_rights,
                    sg.flags_json,
                    COALESCE(adc.status, N'pending') AS confirm_status,
                    COALESCE(adc.address_changed, CAST(0 AS BIT)) AS address_changed,
                    adc.e_signed_at,
                    adc.e_signed_name
                FROM dbo.student_guardians AS sg
                JOIN dbo.students AS s ON s.id = sg.student_id
                LEFT JOIN dbo.student_el_profiles AS el ON el.student_id = s.id
                LEFT JOIN dbo.annual_data_confirmations AS adc
                       ON adc.student_id = s.id
                      AND adc.school_year_id = ?
                OUTER APPLY (
                    SELECT TOP (1) h.id, h.street_line_1, h.city, h.state_code, h.postal_code
                    FROM dbo.household_members AS hm
                    JOIN dbo.households AS h ON h.id = hm.household_id
                    WHERE hm.student_id = s.id
                    ORDER BY h.id ASC
                ) AS hh
                WHERE sg.guardian_id = ?
                  AND sg.ended_at IS NULL
                  AND s.status = N'active'
                """);

        List<Object> params = new ArrayList<>();
        params.add(guardian.preferredLanguage() == null
                ? new SqlParameterValue(Types.NVARCHAR, null)
                : guardian.preferredLanguage());
        params.add(schoolYearId);
        params.add(guardian.id());
        if (studentIdFilter != null) {
            sql.append(" AND s.id = ? ");
            params.add(studentIdFilter);
        }
        sql.append(" ORDER BY s.last_name ASC, s.first_name ASC, s.id ASC ");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, rowNum) -> {
                    boolean rightsNotNull = rs.getObject("educational_rights") != null;
                    Boolean edRights = rightsNotNull ? rs.getBoolean("educational_rights") : null;
                    boolean custodyRestricted = GuardianPortalFlags
                            .fromLink(edRights, rs.getString("flags_json"))
                            .custodyRestrictions();
                    return new ConfirmationStudentDraft(
                            rs.getLong("student_id"),
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            rs.getString("grade_level"),
                            rs.getString("home_language"),
                            custodyRestricted ? null : rs.getString("street_line_1"),
                            custodyRestricted ? null : rs.getString("city"),
                            custodyRestricted ? null : rs.getString("state_code"),
                            custodyRestricted ? null : rs.getString("postal_code"),
                            guardian.displayName(),
                            custodyRestricted ? null : guardian.primaryPhone(),
                            custodyRestricted ? null : guardian.email(),
                            rs.getString("confirm_status"),
                            rs.getBoolean("address_changed"),
                            toUtcInstant(rs.getTimestamp("e_signed_at")),
                            rs.getString("e_signed_name"));
                })
                .list();
    }

    private static boolean isAddressChanged(AddressParts existing, AddressParts submitted) {
        if (submitted == null || submitted.isAllBlank()) {
            return false;
        }
        if (existing == null || existing.isAllBlank()) {
            return true;
        }
        return !normAddr(existing.streetLine1()).equals(normAddr(submitted.streetLine1()))
                || !normAddr(existing.streetLine2()).equals(normAddr(submitted.streetLine2()))
                || !normAddr(existing.city()).equals(normAddr(submitted.city()))
                || !normAddr(existing.stateCode()).equals(normAddr(submitted.stateCode()))
                || !normAddr(existing.postalCode()).equals(normAddr(submitted.postalCode()));
    }

    private static String normAddr(String value) {
        if (value == null) {
            return "";
        }
        return value.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static void setNullableString(PreparedStatement ps, int idx, String value) throws SQLException {
        if (value == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, value);
        }
    }

    private static String requireText(String raw, String field, int maxLen) {
        String s = trimToNull(raw, maxLen);
        if (s == null) {
            throw new IllegalArgumentException(field + " is required.");
        }
        return s;
    }

    private static String trimToNull(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String t = raw.trim();
        if (t.isEmpty()) {
            return null;
        }
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }

    private static Timestamp toUtcTimestamp(Instant instant) {
        return Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }

    private static Instant toUtcInstant(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }
}
