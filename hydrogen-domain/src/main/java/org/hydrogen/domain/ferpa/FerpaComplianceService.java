package org.hydrogen.domain.ferpa;

import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.ferpa.FerpaComplianceModels.DirectoryInfoUse;
import org.hydrogen.domain.ferpa.FerpaComplianceModels.FerpaDisclosureLogRow;
import org.hydrogen.domain.ferpa.FerpaComplianceModels.RecordDisclosureRequest;
import org.hydrogen.domain.ferpa.FerpaComplianceModels.StudentDirectoryOptOutRow;
import org.hydrogen.domain.ferpa.FerpaComplianceModels.StudentDirectoryOptOutState;
import org.hydrogen.domain.ferpa.FerpaComplianceModels.StudentEligibility;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Central FERPA compliance domain service:
 * <ul>
 *   <li>Immutable {@code 34 CFR § 99.32} Record of Disclosures logging &amp; read-only inspection;</li>
 *   <li>Per-use and all-directory opt-out management ({@code 34 CFR § 99.37} / {@code MCL 380.1136(6)});</li>
 *   <li>FERPA Age-18 &amp; postsecondary eligible-student transfer-of-rights and parent waiver verification
 *       ({@code 34 CFR §§ 99.3, 99.5(a)(1)}).</li>
 * </ul>
 */
@Service
public class FerpaComplianceService {

    public static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");

    private static final int SQL_INVALID_COLUMN_NAME = 207;
    private static final int SQL_INVALID_OBJECT_NAME = 208;
    private static final int BATCH_CHUNK_SIZE = 200;

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    public FerpaComplianceService() {}

    // ---- 1. Record of Disclosures (34 CFR § 99.32) ------------------------------------------------------

    /**
     * Appends an immutable disclosure record to {@code dbo.ferpa_disclosure_logs}.
     */
    public FerpaDisclosureLogRow recordDisclosure(
            DataSource ds, Long actorUserId, RecordDisclosureRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");

        if (request.studentId() <= 0) {
            throw new IllegalArgumentException("studentId must be positive.");
        }
        String recipientParty = requireTrimmed(request.recipientParty(), "Recipient party", 240);
        String recipientOrganization = optionalTrimmed(request.recipientOrganization(), "Recipient organization", 240);
        String exceptionCode = requireTrimmed(request.ferpaExceptionCode(), "FERPA exception code", 64)
                .toLowerCase(Locale.ROOT);
        if (!FerpaComplianceModels.EXCEPTION_CODES.containsKey(exceptionCode)) {
            throw new IllegalArgumentException("Unsupported FERPA exception code: " + exceptionCode);
        }
        String basis = requireTrimmed(request.legitimateInterestBasis(), "Legitimate interest basis", 500);

        List<String> categories = new ArrayList<>();
        for (String raw : request.recordCategories()) {
            if (raw != null && !raw.isBlank()) {
                categories.add(raw.trim());
            }
        }
        if (categories.isEmpty()) {
            throw new IllegalArgumentException("At least one record category is required.");
        }
        String threatNotes = optionalTrimmed(request.articulableThreatNotes(), "Articulable threat notes", 1000);
        if ("health_safety_emergency".equals(exceptionCode) && threatNotes == null) {
            throw new IllegalArgumentException(
                    "Articulable and significant threat notes are required for health/safety emergency disclosures (34 CFR 99.36).");
        }
        String sourceAction = optionalTrimmed(request.sourceAction(), "Source action", 120);
        String categoriesJson = JSON.writeValueAsString(categories);

        long insertedId = inOptionalActorContext(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.ferpa_disclosure_logs
                        (student_id, disclosed_by_user_id, recipient_party, recipient_organization,
                         ferpa_exception_code, legitimate_interest_basis, record_categories_json,
                         redisclosure_notice_included, articulable_threat_notes, source_action)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, request.studentId());
                if (actorUserId == null || actorUserId <= 0) {
                    ps.setNull(2, Types.BIGINT);
                } else {
                    ps.setLong(2, actorUserId);
                }
                ps.setString(3, recipientParty);
                setNullableString(ps, 4, recipientOrganization);
                ps.setString(5, exceptionCode);
                ps.setString(6, basis);
                ps.setString(7, categoriesJson);
                ps.setBoolean(8, request.redisclosureNoticeIncluded());
                setNullableString(ps, 9, threatNotes);
                setNullableString(ps, 10, sourceAction);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new SQLException("Failed to read generated id from dbo.ferpa_disclosure_logs");
                    }
                    return keys.getLong(1);
                }
            }
        });

        return JdbcClient.create(ds)
                .sql("""
                        SELECT l.id, l.student_id, l.disclosed_at, l.disclosed_by_user_id,
                               u.display_name AS disclosed_by_name,
                               l.recipient_party, l.recipient_organization, l.ferpa_exception_code,
                               l.legitimate_interest_basis, l.record_categories_json,
                               l.redisclosure_notice_included, l.articulable_threat_notes, l.source_action
                        FROM dbo.ferpa_disclosure_logs AS l
                        LEFT JOIN dbo.users AS u ON u.id = l.disclosed_by_user_id
                        WHERE l.id = ?
                        """)
                .param(insertedId)
                .query(FerpaComplianceService::mapDisclosureRow)
                .single();
    }

    /**
     * Lists FERPA disclosure logs for {@code studentId}, newest first. Degrades cleanly to an empty list
     * on pre-V061 schemas.
     */
    public List<FerpaDisclosureLogRow> listDisclosuresForStudent(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (studentId <= 0) {
            return List.of();
        }
        try {
            return JdbcClient.create(ds)
                    .sql("""
                            SELECT l.id, l.student_id, l.disclosed_at, l.disclosed_by_user_id,
                                   u.display_name AS disclosed_by_name,
                                   l.recipient_party, l.recipient_organization, l.ferpa_exception_code,
                                   l.legitimate_interest_basis, l.record_categories_json,
                                   l.redisclosure_notice_included, l.articulable_threat_notes, l.source_action
                            FROM dbo.ferpa_disclosure_logs AS l
                            LEFT JOIN dbo.users AS u ON u.id = l.disclosed_by_user_id
                            WHERE l.student_id = ?
                            ORDER BY l.disclosed_at DESC, l.id DESC
                            """)
                    .param(studentId)
                    .query(FerpaComplianceService::mapDisclosureRow)
                    .list();
        } catch (DataAccessException ex) {
            if (isMissingObject(ex)) {
                return List.of();
            }
            throw ex;
        }
    }

    // ---- 2. Directory Information Opt-Outs (34 CFR § 99.37 / MCL 380.1136(6)) ---------------------------

    /**
     * Lists active district directory information uses in display order. Degrades cleanly on pre-V061 schemas.
     */
    public List<DirectoryInfoUse> listDirectoryUses(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        try {
            return JdbcClient.create(ds)
                    .sql("""
                            SELECT use_key, label, description, is_active, sort_order
                            FROM dbo.district_directory_info_uses
                            WHERE is_active = 1
                            ORDER BY sort_order ASC, use_key ASC
                            """)
                    .query((rs, n) -> new DirectoryInfoUse(
                            trimToEmpty(rs.getString("use_key")),
                            trimToEmpty(rs.getString("label")),
                            trimToEmpty(rs.getString("description")),
                            rs.getBoolean("is_active"),
                            rs.getInt("sort_order")))
                    .list();
        } catch (DataAccessException ex) {
            if (isMissingObject(ex)) {
                return List.of();
            }
            throw ex;
        }
    }

    /**
     * Loads a student's directory information opt-out elections. Degrades cleanly on pre-V061 schemas.
     */
    public StudentDirectoryOptOutState loadStudentDirectoryOptOuts(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (studentId <= 0) {
            return StudentDirectoryOptOutState.empty(studentId);
        }
        try {
            List<StudentDirectoryOptOutRow> rows = JdbcClient.create(ds)
                    .sql("""
                            SELECT id, student_id, school_year_id, use_key, opted_out,
                                   recorded_by_user_id, recorded_by_source, recorded_at, notes
                            FROM dbo.student_directory_opt_outs
                            WHERE student_id = ?
                            ORDER BY use_key ASC
                            """)
                    .param(studentId)
                    .query((rs, n) -> new StudentDirectoryOptOutRow(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            nullableLong(rs, "school_year_id"),
                            trimToEmpty(rs.getString("use_key")).toLowerCase(Locale.ROOT),
                            rs.getBoolean("opted_out"),
                            nullableLong(rs, "recorded_by_user_id"),
                            trimToEmpty(rs.getString("recorded_by_source")),
                            readUtcInstant(rs, "recorded_at"),
                            rs.getString("notes")))
                    .list();

            Set<String> activeKeys = new LinkedHashSet<>();
            boolean allOptedOut = false;
            for (StudentDirectoryOptOutRow row : rows) {
                if (row.optedOut()) {
                    activeKeys.add(row.useKey());
                    if (FerpaComplianceModels.USE_KEY_ALL_DIRECTORY.equals(row.useKey())) {
                        allOptedOut = true;
                    }
                }
            }
            return new StudentDirectoryOptOutState(studentId, allOptedOut, activeKeys, rows);
        } catch (DataAccessException ex) {
            if (isMissingObject(ex)) {
                return StudentDirectoryOptOutState.empty(studentId);
            }
            throw ex;
        }
    }

    /**
     * Saves the complete set of directory opt-out keys for {@code studentId} in an audited transaction.
     * Previously opted-out keys not in {@code optedOutKeys} are updated to {@code opted_out = 0} so the
     * audit history preserves every election change.
     */
    public StudentDirectoryOptOutState saveStudentDirectoryOptOuts(
            DataSource ds,
            Long actorUserId,
            long studentId,
            String source,
            Set<String> optedOutKeys,
            String notes) {
        Objects.requireNonNull(ds, "ds");
        if (studentId <= 0) {
            throw new IllegalArgumentException("studentId must be positive.");
        }
        String normalizedSource = (source == null || source.isBlank())
                ? "staff"
                : source.trim().toLowerCase(Locale.ROOT);
        if (!FerpaComplianceModels.RECORD_SOURCES.contains(normalizedSource)) {
            throw new IllegalArgumentException("Invalid directory opt-out source: " + normalizedSource);
        }
        String cleanNotes = optionalTrimmed(notes, "Notes", 500);

        Set<String> allowedKeys = new LinkedHashSet<>();
        allowedKeys.add(FerpaComplianceModels.USE_KEY_ALL_DIRECTORY);
        for (DirectoryInfoUse use : listDirectoryUses(ds)) {
            allowedKeys.add(use.useKey().toLowerCase(Locale.ROOT));
        }

        Set<String> normalizedRequested = new LinkedHashSet<>();
        if (optedOutKeys != null) {
            for (String rawKey : optedOutKeys) {
                if (rawKey == null || rawKey.isBlank()) {
                    continue;
                }
                String key = rawKey.trim().toLowerCase(Locale.ROOT);
                if (!allowedKeys.contains(key)) {
                    throw new IllegalArgumentException("Unknown directory information use key: " + rawKey);
                }
                normalizedRequested.add(key);
            }
        }

        Long currentSchoolYearId = JdbcClient.create(ds)
                .sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC, id DESC")
                .query(Long.class)
                .optional()
                .orElse(null);

        inOptionalActorContext(ds, actorUserId, conn -> {
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                Set<String> existingKeys = new LinkedHashSet<>();
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT use_key FROM dbo.student_directory_opt_outs WHERE student_id = ?")) {
                    ps.setLong(1, studentId);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            existingKeys.add(trimToEmpty(rs.getString(1)).toLowerCase(Locale.ROOT));
                        }
                    }
                }

                // Clear opt-outs for any existing key no longer selected.
                for (String existingKey : existingKeys) {
                    if (!normalizedRequested.contains(existingKey)) {
                        try (PreparedStatement ps = conn.prepareStatement("""
                                UPDATE dbo.student_directory_opt_outs
                                SET opted_out = 0,
                                    school_year_id = ?,
                                    recorded_by_user_id = ?,
                                    recorded_by_source = ?,
                                    recorded_at = SYSUTCDATETIME(),
                                    notes = ?
                                WHERE student_id = ?
                                  AND use_key COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                                  AND opted_out = 1
                                """)) {
                            setNullableLong(ps, 1, currentSchoolYearId);
                            setNullableLong(ps, 2, (actorUserId != null && actorUserId > 0) ? actorUserId : null);
                            ps.setString(3, normalizedSource);
                            setNullableString(ps, 4, cleanNotes);
                            ps.setLong(5, studentId);
                            ps.setString(6, existingKey);
                            ps.executeUpdate();
                        }
                    }
                }

                // Upsert opt-out = 1 for every requested key.
                for (String key : normalizedRequested) {
                    if (existingKeys.contains(key)) {
                        try (PreparedStatement ps = conn.prepareStatement("""
                                UPDATE dbo.student_directory_opt_outs
                                SET opted_out = 1,
                                    school_year_id = ?,
                                    recorded_by_user_id = ?,
                                    recorded_by_source = ?,
                                    recorded_at = SYSUTCDATETIME(),
                                    notes = ?
                                WHERE student_id = ?
                                  AND use_key COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                                """)) {
                            setNullableLong(ps, 1, currentSchoolYearId);
                            setNullableLong(ps, 2, (actorUserId != null && actorUserId > 0) ? actorUserId : null);
                            ps.setString(3, normalizedSource);
                            setNullableString(ps, 4, cleanNotes);
                            ps.setLong(5, studentId);
                            ps.setString(6, key);
                            ps.executeUpdate();
                        }
                    } else {
                        try (PreparedStatement ps = conn.prepareStatement("""
                                INSERT INTO dbo.student_directory_opt_outs
                                    (student_id, school_year_id, use_key, opted_out,
                                     recorded_by_user_id, recorded_by_source, notes)
                                VALUES (?, ?, ?, 1, ?, ?, ?)
                                """)) {
                            ps.setLong(1, studentId);
                            setNullableLong(ps, 2, currentSchoolYearId);
                            ps.setString(3, key);
                            setNullableLong(ps, 4, (actorUserId != null && actorUserId > 0) ? actorUserId : null);
                            ps.setString(5, normalizedSource);
                            setNullableString(ps, 6, cleanNotes);
                            ps.executeUpdate();
                        }
                    }
                }

                conn.commit();
                return null;
            } catch (Throwable t) {
                try {
                    conn.rollback();
                } catch (SQLException ignored) {
                }
                if (t instanceof SQLException se) {
                    throw se;
                }
                if (t instanceof RuntimeException re) {
                    throw re;
                }
                throw new IllegalStateException("Failed to save directory opt-outs", t);
            } finally {
                try {
                    conn.setAutoCommit(prevAutoCommit);
                } catch (SQLException ignored) {
                }
            }
        });

        return loadStudentDirectoryOptOuts(ds, studentId);
    }

    /**
     * Returns {@code true} if {@code studentId} has opted out of either {@code all_directory} or
     * {@code useKey}. Gracefully returns {@code false} on pre-V061 schemas.
     */
    public boolean isDirectoryOptedOut(DataSource ds, long studentId, String useKey) {
        Objects.requireNonNull(ds, "ds");
        if (studentId <= 0 || useKey == null || useKey.isBlank()) {
            return false;
        }
        String normalizedUse = useKey.trim().toLowerCase(Locale.ROOT);
        try {
            Integer count = JdbcClient.create(ds)
                    .sql("""
                            SELECT COUNT(*)
                            FROM dbo.student_directory_opt_outs
                            WHERE student_id = ?
                              AND opted_out = 1
                              AND use_key COLLATE DATABASE_DEFAULT IN (N'all_directory', ?)
                            """)
                    .params(studentId, normalizedUse)
                    .query(Integer.class)
                    .single();
            return count != null && count > 0;
        } catch (DataAccessException ex) {
            if (isMissingObject(ex)) {
                return false;
            }
            throw ex;
        }
    }

    /**
     * Batched directory opt-out check returning the subset of {@code studentIds} opted out of either
     * {@code all_directory} or {@code useKey}. Degrades cleanly to {@link Set#of()} on pre-V061 schemas.
     */
    public Set<Long> findDirectoryOptedOutStudentIds(
            DataSource ds, Collection<Long> studentIds, String useKey) {
        Objects.requireNonNull(ds, "ds");
        if (studentIds == null || studentIds.isEmpty() || useKey == null || useKey.isBlank()) {
            return Set.of();
        }
        String normalizedUse = useKey.trim().toLowerCase(Locale.ROOT);
        List<Long> uniqueIds = new ArrayList<>(new LinkedHashSet<>(studentIds));
        Set<Long> optedOut = new LinkedHashSet<>();
        JdbcClient jdbc = JdbcClient.create(ds);
        try {
            for (int start = 0; start < uniqueIds.size(); start += BATCH_CHUNK_SIZE) {
                List<Long> chunk = uniqueIds.subList(start, Math.min(start + BATCH_CHUNK_SIZE, uniqueIds.size()));
                String placeholders = String.join(", ", Collections.nCopies(chunk.size(), "?"));
                List<Object> params = new ArrayList<>(chunk.size() + 1);
                params.add(normalizedUse);
                params.addAll(chunk);
                List<Long> found = jdbc.sql("""
                                SELECT DISTINCT student_id
                                FROM dbo.student_directory_opt_outs
                                WHERE opted_out = 1
                                  AND use_key COLLATE DATABASE_DEFAULT IN (N'all_directory', ?)
                                  AND student_id IN (""" + placeholders + ")")
                        .params(params)
                        .query(Long.class)
                        .list();
                optedOut.addAll(found);
            }
            return Set.copyOf(optedOut);
        } catch (DataAccessException ex) {
            if (isMissingObject(ex)) {
                return Set.of();
            }
            throw ex;
        }
    }

    // ---- 3. Age-18 & Postsecondary Eligible Student Transfer-of-Rights (34 CFR §§ 99.3, 99.5(a)(1)) ------

    /**
     * Returns {@code true} when FERPA educational rights have transferred to the student: either the student
     * has reached age 18 on or before {@code today}, or {@code postsecondaryEligible} is {@code true}
     * (attending a postsecondary institution under age 18).
     */
    public static boolean isEligibleStudent(LocalDate dob, boolean postsecondaryEligible, LocalDate today) {
        if (postsecondaryEligible) {
            return true;
        }
        if (dob == null) {
            return false;
        }
        LocalDate effectiveToday = today != null ? today : LocalDate.now(DISTRICT_ZONE);
        return !dob.plusYears(18).isAfter(effectiveToday);
    }

    /**
     * Checks {@code dbo.student_ferpa_waivers} for an active, unrevoked waiver authorizing guardian access
     * on {@code today}. Degrades cleanly to {@code false} if the table does not exist.
     */
    public boolean hasActiveParentFerpaWaiver(DataSource ds, long studentId, long guardianId, LocalDate today) {
        Objects.requireNonNull(ds, "ds");
        if (studentId <= 0 || guardianId <= 0) {
            return false;
        }
        LocalDate effectiveToday = today != null ? today : LocalDate.now(DISTRICT_ZONE);
        Date sqlToday = Date.valueOf(effectiveToday);
        try {
            Integer count = JdbcClient.create(ds)
                    .sql("""
                            SELECT COUNT(*)
                            FROM dbo.student_ferpa_waivers
                            WHERE student_id = ?
                              AND guardian_id = ?
                              AND revoked_at IS NULL
                              AND effective_on <= ?
                              AND (expires_on IS NULL OR expires_on >= ?)
                            """)
                    .params(studentId, guardianId, sqlToday, sqlToday)
                    .query(Integer.class)
                    .single();
            return count != null && count > 0;
        } catch (DataAccessException ex) {
            if (isMissingObject(ex)) {
                return false;
            }
            throw ex;
        }
    }

    /**
     * Returns {@code true} if the guardian may receive non-emergency educational records or outreach for
     * {@code studentId}. Returns {@code false} if the student is an eligible student (age 18+ or
     * postsecondary) AND no active parent FERPA waiver exists in {@code dbo.student_ferpa_waivers}.
     */
    public boolean canContactGuardianForStudent(
            DataSource ds,
            long studentId,
            long guardianId,
            LocalDate dob,
            boolean postsecondaryEligible,
            LocalDate today) {
        Objects.requireNonNull(ds, "ds");
        if (!isEligibleStudent(dob, postsecondaryEligible, today)) {
            return true;
        }
        return hasActiveParentFerpaWaiver(ds, studentId, guardianId, today);
    }

    /**
     * Batched lookup of {@code birth_date} and {@code is_postsecondary_eligible} for {@code studentIds}.
     * Falls back gracefully on pre-V061 schemas lacking {@code is_postsecondary_eligible}.
     */
    public Map<Long, StudentEligibility> loadStudentEligibilityBatch(DataSource ds, Collection<Long> studentIds) {
        Objects.requireNonNull(ds, "ds");
        if (studentIds == null || studentIds.isEmpty()) {
            return Map.of();
        }
        List<Long> uniqueIds = new ArrayList<>(new LinkedHashSet<>(studentIds));
        Map<Long, StudentEligibility> result = new HashMap<>(uniqueIds.size());
        JdbcClient jdbc = JdbcClient.create(ds);
        for (int start = 0; start < uniqueIds.size(); start += BATCH_CHUNK_SIZE) {
            List<Long> chunk = uniqueIds.subList(start, Math.min(start + BATCH_CHUNK_SIZE, uniqueIds.size()));
            String placeholders = String.join(", ", Collections.nCopies(chunk.size(), "?"));
            List<StudentEligibility> rows;
            try {
                rows = jdbc.sql("""
                                SELECT id, birth_date, is_postsecondary_eligible
                                FROM dbo.students
                                WHERE id IN (""" + placeholders + ")")
                        .params(chunk)
                        .query((rs, n) -> {
                            Date dob = rs.getDate("birth_date");
                            return new StudentEligibility(
                                    rs.getLong("id"),
                                    dob == null ? null : dob.toLocalDate(),
                                    rs.getBoolean("is_postsecondary_eligible"));
                        })
                        .list();
            } catch (DataAccessException ex) {
                if (isMissingColumn(ex)) {
                    rows = jdbc.sql("""
                                    SELECT id, birth_date
                                    FROM dbo.students
                                    WHERE id IN (""" + placeholders + ")")
                            .params(chunk)
                            .query((rs, n) -> {
                                Date dob = rs.getDate("birth_date");
                                return new StudentEligibility(
                                        rs.getLong("id"),
                                        dob == null ? null : dob.toLocalDate(),
                                        false);
                            })
                            .list();
                } else {
                    throw ex;
                }
            }
            for (StudentEligibility row : rows) {
                result.put(row.studentId(), row);
            }
        }
        return result;
    }

    /**
     * Batched lookup of active {@code student_ferpa_waivers} pairs encoded as {@code studentId + ":" + guardianId}.
     * Degrades cleanly to {@link Set#of()} if {@code dbo.student_ferpa_waivers} is absent.
     */
    public Set<String> loadActiveWaiverPairs(DataSource ds, Collection<Long> studentIds, LocalDate today) {
        Objects.requireNonNull(ds, "ds");
        if (studentIds == null || studentIds.isEmpty()) {
            return Set.of();
        }
        LocalDate effectiveToday = today != null ? today : LocalDate.now(DISTRICT_ZONE);
        Date sqlToday = Date.valueOf(effectiveToday);
        List<Long> uniqueIds = new ArrayList<>(new LinkedHashSet<>(studentIds));
        Set<String> pairs = new LinkedHashSet<>();
        JdbcClient jdbc = JdbcClient.create(ds);
        try {
            for (int start = 0; start < uniqueIds.size(); start += BATCH_CHUNK_SIZE) {
                List<Long> chunk = uniqueIds.subList(start, Math.min(start + BATCH_CHUNK_SIZE, uniqueIds.size()));
                String placeholders = String.join(", ", Collections.nCopies(chunk.size(), "?"));
                List<Object> params = new ArrayList<>(chunk.size() + 2);
                params.add(sqlToday);
                params.add(sqlToday);
                params.addAll(chunk);
                List<String> found = jdbc.sql("""
                                SELECT DISTINCT student_id, guardian_id
                                FROM dbo.student_ferpa_waivers
                                WHERE revoked_at IS NULL
                                  AND effective_on <= ?
                                  AND (expires_on IS NULL OR expires_on >= ?)
                                  AND student_id IN (""" + placeholders + ")")
                        .params(params)
                        .query((rs, n) -> waiverKey(rs.getLong("student_id"), rs.getLong("guardian_id")))
                        .list();
                pairs.addAll(found);
            }
            return Set.copyOf(pairs);
        } catch (DataAccessException ex) {
            if (isMissingObject(ex)) {
                return Set.of();
            }
            throw ex;
        }
    }

    public static String waiverKey(long studentId, long guardianId) {
        return studentId + ":" + guardianId;
    }

    // ---- 4. Permission Helper ---------------------------------------------------------------------------

    /**
     * Returns {@code true} if {@code actorUserId} is an active user holding an active, non-ended role
     * assignment with {@code permissionKey}.
     */
    public boolean hasPermission(DataSource ds, long actorUserId, String permissionKey) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || permissionKey == null || permissionKey.isBlank()) {
            return false;
        }
        Long count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status COLLATE DATABASE_DEFAULT = N'active'
                          AND rp.permission_key COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                        """)
                .params(actorUserId, permissionKey.trim())
                .query(Long.class)
                .single();
        return count != null && count > 0;
    }

    // ---- Internals --------------------------------------------------------------------------------------

    @FunctionalInterface
    private interface SqlWork<T> {
        T run(java.sql.Connection conn) throws SQLException;
    }

    private static <T> T inOptionalActorContext(DataSource ds, Long actorUserId, SqlWork<T> work) {
        try {
            if (actorUserId != null && actorUserId > 0) {
                return new ActorContextConnection(ds).callAs(actorUserId, work::run);
            }
            try (var conn = ds.getConnection()) {
                return work.run(conn);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("FERPA database operation failed", ex);
        }
    }

    private static FerpaDisclosureLogRow mapDisclosureRow(ResultSet rs, int rowNum) throws SQLException {
        return new FerpaDisclosureLogRow(
                rs.getLong("id"),
                rs.getLong("student_id"),
                readUtcInstant(rs, "disclosed_at"),
                nullableLong(rs, "disclosed_by_user_id"),
                rs.getString("disclosed_by_name"),
                trimToEmpty(rs.getString("recipient_party")),
                rs.getString("recipient_organization"),
                trimToEmpty(rs.getString("ferpa_exception_code")),
                trimToEmpty(rs.getString("legitimate_interest_basis")),
                parseCategories(rs.getString("record_categories_json")),
                rs.getBoolean("redisclosure_notice_included"),
                rs.getString("articulable_threat_notes"),
                rs.getString("source_action"));
    }

    private static List<String> parseCategories(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> list = JSON.readValue(json.trim(), STRING_LIST_TYPE);
            return list == null ? List.of() : List.copyOf(list);
        } catch (RuntimeException ex) {
            return List.of(json);
        }
    }

    private static String requireTrimmed(String raw, String field, int max) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(field + " is required.");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > max) {
            throw new IllegalArgumentException(field + " must be at most " + max + " characters.");
        }
        return trimmed;
    }

    private static String optionalTrimmed(String raw, String field, int max) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > max) {
            throw new IllegalArgumentException(field + " must be at most " + max + " characters.");
        }
        return trimmed;
    }

    private static String trimToEmpty(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long val = rs.getLong(col);
        return rs.wasNull() ? null : val;
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.BIGINT);
        } else {
            ps.setLong(index, value);
        }
    }

    private static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private static Instant readUtcInstant(ResultSet rs, String col) throws SQLException {
        LocalDateTime ldt = rs.getObject(col, LocalDateTime.class);
        if (ldt != null) {
            return ldt.toInstant(ZoneOffset.UTC);
        }
        Timestamp ts = rs.getTimestamp(col);
        return ts == null ? Instant.EPOCH : ts.toInstant();
    }

    private static boolean isMissingObject(Throwable t) {
        return hasSqlError(t, SQL_INVALID_OBJECT_NAME);
    }

    private static boolean isMissingColumn(Throwable t) {
        return hasSqlError(t, SQL_INVALID_COLUMN_NAME);
    }

    private static boolean hasSqlError(Throwable t, int code) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx && sqlEx.getErrorCode() == code) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }
}
