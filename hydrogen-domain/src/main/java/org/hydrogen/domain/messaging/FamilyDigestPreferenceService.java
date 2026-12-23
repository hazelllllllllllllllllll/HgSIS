package org.hydrogen.domain.messaging;

import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.messaging.MessagingModels.DigestDeliveryChannel;
import org.hydrogen.domain.messaging.MessagingModels.FamilyDigestPreference;
import org.hydrogen.domain.messaging.MessagingModels.GuardianProfile;
import org.hydrogen.domain.messaging.MessagingModels.MessagingLanguage;
import org.hydrogen.domain.messaging.MessagingModels.UpsertDigestPreferenceRequest;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Manages guardian Weekly Digest preferences ({@code dbo.family_digest_preferences}) and guardian
 * language resolution ({@code family_digest_preferences.preferred_language} -> {@code dbo.guardians.preferred_language}
 * -> {@code en}).
 */
public class FamilyDigestPreferenceService {

    private final MessagingAccessService accessService;

    public FamilyDigestPreferenceService(MessagingAccessService accessService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
    }

    /** Lists all persisted digest preference rows (household default + student overrides) for a signed-in guardian. */
    public List<FamilyDigestPreference> listPreferencesForGuardian(DataSource ds, long guardianUserId) {
        Objects.requireNonNull(ds, "ds");
        GuardianProfile profile = accessService.requireGuardianProfile(ds, guardianUserId);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, guardian_id, student_id, enabled, delivery_channel, preferred_language,
                               include_grades, include_attendance, include_balances, updated_by_user_id, updated_at
                        FROM dbo.family_digest_preferences
                        WHERE guardian_id = ?
                        ORDER BY CASE WHEN student_id IS NULL THEN 0 ELSE 1 END, student_id ASC
                        """)
                .param(profile.guardianId())
                .query((rs, n) -> mapRow(rs))
                .list();
    }

    /**
     * Resolves the effective digest preference for {@code (guardianId, studentId)}:
     * per-student override -> household default ({@code student_id IS NULL}) -> synthesized default
     * inheriting {@code dbo.guardians.preferred_language} (falling back to {@code en}).
     */
    public FamilyDigestPreference getEffectivePreference(DataSource ds, long guardianId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<FamilyDigestPreference> perStudent = findRow(jdbc, guardianId, studentId);
        if (perStudent.isPresent()) {
            return perStudent.get();
        }
        Optional<FamilyDigestPreference> household = findRow(jdbc, guardianId, null);
        if (household.isPresent()) {
            return household.get();
        }
        MessagingLanguage fallbackLang = loadGuardianDefaultLanguage(jdbc, guardianId);
        return new FamilyDigestPreference(
                null,
                guardianId,
                null,
                true,
                DigestDeliveryChannel.EMAIL,
                fallbackLang,
                true,
                true,
                true,
                null,
                null);
    }

    /**
     * Resolves a guardian's preferred language in precedence order:
     * {@code family_digest_preferences.preferred_language} (student override, then household default)
     * -> {@code dbo.guardians.preferred_language} -> {@code en}.
     */
    public MessagingLanguage resolveGuardianLanguage(DataSource ds, long guardianId, Long studentId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        if (studentId != null) {
            Optional<FamilyDigestPreference> perStudent = findRow(jdbc, guardianId, studentId);
            if (perStudent.isPresent()) {
                return perStudent.get().preferredLanguage();
            }
        }
        Optional<FamilyDigestPreference> household = findRow(jdbc, guardianId, null);
        if (household.isPresent()) {
            return household.get().preferredLanguage();
        }
        return loadGuardianDefaultLanguage(jdbc, guardianId);
    }

    /** Self-service guardian upsert for household default ({@code studentId == null}) or one linked student. */
    public FamilyDigestPreference upsertGuardianPreference(
            DataSource ds,
            long guardianUserId,
            UpsertDigestPreferenceRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        GuardianProfile profile = request.studentId() != null
                ? accessService.requireGuardianForStudent(ds, guardianUserId, request.studentId())
                : accessService.requireGuardianProfile(ds, guardianUserId);
        return upsertInternal(ds, guardianUserId, profile.guardianId(), request);
    }

    /** Staff-managed upsert requiring {@code messaging.digest_manage} or {@code messaging.manage} at {@code schoolId}. */
    public FamilyDigestPreference upsertPreferenceByStaff(
            DataSource ds,
            long staffUserId,
            long guardianId,
            long schoolId,
            UpsertDigestPreferenceRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        var perms = accessService.staffPermissionsForSchool(ds, staffUserId, schoolId);
        if (!perms.canManage() && !perms.canManageDigests()) {
            throw new MessagingModels.MessagingAccessDeniedException(
                    "Requires messaging.manage or messaging.digest_manage for school " + schoolId + ".");
        }
        return upsertInternal(ds, staffUserId, guardianId, request);
    }

    private FamilyDigestPreference upsertInternal(
            DataSource ds,
            long actorUserId,
            long guardianId,
            UpsertDigestPreferenceRequest request) {
        DigestDeliveryChannel channel = request.deliveryChannel() == null
                ? DigestDeliveryChannel.EMAIL
                : request.deliveryChannel();
        MessagingLanguage language = request.preferredLanguage() == null
                ? MessagingLanguage.EN
                : request.preferredLanguage();
        Long studentId = request.studentId();

        return audited(ds, actorUserId, () -> {
            JdbcClient jdbc = JdbcClient.create(ds);
            Optional<FamilyDigestPreference> existing = findRow(jdbc, guardianId, studentId);
            if (existing.isPresent()) {
                long id = existing.get().id();
                jdbc.sql("""
                        UPDATE dbo.family_digest_preferences
                        SET enabled = ?,
                            delivery_channel = ?,
                            preferred_language = ?,
                            include_grades = ?,
                            include_attendance = ?,
                            include_balances = ?,
                            updated_by_user_id = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(
                                request.enabled(),
                                channel.dbValue(),
                                language.code(),
                                request.includeGrades(),
                                request.includeAttendance(),
                                request.includeBalances(),
                                actorUserId,
                                id)
                        .update();
                return findById(jdbc, id).orElseThrow();
            }

            long insertedId = jdbc.sql("""
                    INSERT INTO dbo.family_digest_preferences
                        (guardian_id, student_id, enabled, delivery_channel, preferred_language,
                         include_grades, include_attendance, include_balances, updated_by_user_id, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, SYSUTCDATETIME());
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                    """)
                    .params(
                            guardianId,
                            studentId == null ? new SqlParameterValue(Types.BIGINT, null) : studentId,
                            request.enabled(),
                            channel.dbValue(),
                            language.code(),
                            request.includeGrades(),
                            request.includeAttendance(),
                            request.includeBalances(),
                            actorUserId)
                    .query(Long.class)
                    .single();
            return findById(jdbc, insertedId).orElseThrow();
        });
    }

    private static Optional<FamilyDigestPreference> findRow(JdbcClient jdbc, long guardianId, Long studentId) {
        if (studentId == null) {
            return jdbc.sql("""
                            SELECT id, guardian_id, student_id, enabled, delivery_channel, preferred_language,
                                   include_grades, include_attendance, include_balances, updated_by_user_id, updated_at
                            FROM dbo.family_digest_preferences
                            WHERE guardian_id = ? AND student_id IS NULL
                            """)
                    .param(guardianId)
                    .query((rs, n) -> mapRow(rs))
                    .optional();
        }
        return jdbc.sql("""
                        SELECT id, guardian_id, student_id, enabled, delivery_channel, preferred_language,
                               include_grades, include_attendance, include_balances, updated_by_user_id, updated_at
                        FROM dbo.family_digest_preferences
                        WHERE guardian_id = ? AND student_id = ?
                        """)
                .params(guardianId, studentId)
                .query((rs, n) -> mapRow(rs))
                .optional();
    }

    private static Optional<FamilyDigestPreference> findById(JdbcClient jdbc, long id) {
        return jdbc.sql("""
                        SELECT id, guardian_id, student_id, enabled, delivery_channel, preferred_language,
                               include_grades, include_attendance, include_balances, updated_by_user_id, updated_at
                        FROM dbo.family_digest_preferences
                        WHERE id = ?
                        """)
                .param(id)
                .query((rs, n) -> mapRow(rs))
                .optional();
    }

    private static MessagingLanguage loadGuardianDefaultLanguage(JdbcClient jdbc, long guardianId) {
        return jdbc.sql("SELECT preferred_language FROM dbo.guardians WHERE id = ?")
                .param(guardianId)
                .query((rs, n) -> MessagingLanguage.fromCodeOrDefault(rs.getString("preferred_language")))
                .optional()
                .orElse(MessagingLanguage.EN);
    }

    private static FamilyDigestPreference mapRow(java.sql.ResultSet rs) throws SQLException {
        long id = rs.getLong("id");
        long guardianId = rs.getLong("guardian_id");
        long studentIdRaw = rs.getLong("student_id");
        Long studentId = rs.wasNull() ? null : studentIdRaw;
        boolean enabled = rs.getBoolean("enabled");
        DigestDeliveryChannel channel = DigestDeliveryChannel.fromDb(rs.getString("delivery_channel"));
        MessagingLanguage language = MessagingLanguage.fromCodeOrDefault(rs.getString("preferred_language"));
        boolean includeGrades = rs.getBoolean("include_grades");
        boolean includeAttendance = rs.getBoolean("include_attendance");
        boolean includeBalances = rs.getBoolean("include_balances");
        long updatedByRaw = rs.getLong("updated_by_user_id");
        Long updatedBy = rs.wasNull() ? null : updatedByRaw;
        Timestamp updatedTs = rs.getTimestamp("updated_at");
        Instant updatedAt = updatedTs == null ? null : updatedTs.toLocalDateTime().toInstant(ZoneOffset.UTC);
        return new FamilyDigestPreference(
                id, guardianId, studentId, enabled, channel, language,
                includeGrades, includeAttendance, includeBalances, updatedBy, updatedAt);
    }

    private static <T> T audited(DataSource ds, long actorUserId, Supplier<T> work) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return new TransactionTemplate(new DataSourceTransactionManager(ds))
                    .execute(status -> audited(ds, actorUserId, work));
        }
        if (actorUserId <= 0) {
            return work.get();
        }
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, c -> work.get());
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Setting digest preference audit actor", null, e);
        }
    }
}
