package org.hydrogen.domain.dataworkspace;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.reporting.tsql.TsqlAllowlistValidator;
import org.hydrogen.reporting.tsql.ValidationPolicy;
import org.hydrogen.reporting.tsql.ValidationResult;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * CRUD for {@code dbo.saved_queries} with strict per-user isolation, allowlist SQL validation before
 * saving, district-share permission checks, and {@link ActorContextConnection} audit wrapping on all writes.
 */
public class SavedQueryService {

    public static final int MAX_TITLE_LENGTH = 200;
    public static final int MAX_DESCRIPTION_LENGTH = 1000;

    private final TsqlAllowlistValidator validator;

    public SavedQueryService() {
        this(new TsqlAllowlistValidator());
    }

    SavedQueryService(TsqlAllowlistValidator validator) {
        this.validator = Objects.requireNonNull(validator, "validator");
    }

    /** Saved queries owned by {@code userId}, most recently updated first. */
    public List<SavedQuery> listMyQueries(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds).sql("""
                        SELECT sq.id, sq.user_id, u.display_name AS author_name, sq.school_id,
                               sq.title, sq.description, sq.sql_text, sq.shared_with_district,
                               sq.created_at, sq.updated_at
                        FROM dbo.saved_queries AS sq
                        JOIN dbo.users AS u ON u.id = sq.user_id
                        WHERE sq.user_id = ?
                        ORDER BY sq.updated_at DESC, sq.id DESC""")
                .param(userId)
                .query(SavedQueryService::mapRow)
                .list();
    }

    /** District-shared saved queries authored by other users. */
    public List<SavedQuery> listSharedQueries(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds).sql("""
                        SELECT sq.id, sq.user_id, u.display_name AS author_name, sq.school_id,
                               sq.title, sq.description, sq.sql_text, sq.shared_with_district,
                               sq.created_at, sq.updated_at
                        FROM dbo.saved_queries AS sq
                        JOIN dbo.users AS u ON u.id = sq.user_id
                        WHERE sq.shared_with_district = 1
                          AND sq.user_id <> ?
                        ORDER BY sq.updated_at DESC, sq.id DESC""")
                .param(userId)
                .query(SavedQueryService::mapRow)
                .list();
    }

    /**
     * Loads a saved query ONLY if {@code userId} owns it or it is shared district-wide.
     * Another user's private saved query returns {@link Optional#empty()}.
     */
    public Optional<SavedQuery> findAccessible(DataSource ds, long userId, long savedQueryId) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds).sql("""
                        SELECT sq.id, sq.user_id, u.display_name AS author_name, sq.school_id,
                               sq.title, sq.description, sq.sql_text, sq.shared_with_district,
                               sq.created_at, sq.updated_at
                        FROM dbo.saved_queries AS sq
                        JOIN dbo.users AS u ON u.id = sq.user_id
                        WHERE sq.id = ?
                          AND (sq.user_id = ? OR sq.shared_with_district = 1)""")
                .params(savedQueryId, userId)
                .query(SavedQueryService::mapRow)
                .optional();
    }

    /**
     * Validates metadata and SQL (via {@link TsqlAllowlistValidator}), enforces {@code canShareDistrict},
     * and inserts a new row into {@code dbo.saved_queries} under {@link ActorContextConnection}.
     */
    public ServiceResult<SavedQuery> create(
            DataSource ds, long actorUserId, SavedQueryInput input, boolean canShareDistrict) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(input, "input");

        List<Problem> problems = new ArrayList<>();
        String title = input.title() == null ? "" : input.title().trim();
        if (title.isEmpty()) {
            problems.add(Problem.of("title", "Enter a title for this saved query."));
        } else if (title.length() > MAX_TITLE_LENGTH) {
            problems.add(Problem.of("title", "Title must be " + MAX_TITLE_LENGTH + " characters or fewer."));
        }

        String description = input.description() == null ? "" : input.description().trim();
        if (description.length() > MAX_DESCRIPTION_LENGTH) {
            problems.add(Problem.of(
                    "description", "Description must be " + MAX_DESCRIPTION_LENGTH + " characters or fewer."));
        }
        String descriptionOrNull = description.isEmpty() ? null : description;

        if (input.sharedWithDistrict() && !canShareDistrict) {
            problems.add(Problem.of(
                    "sharedWithDistrict", "Your role does not permit sharing queries district-wide."));
        }

        String rawSql = input.sqlText() == null ? "" : input.sqlText();
        // Oversized SQL is refused before the ANTLR parse.
        String storedSql = null;
        if (rawSql.length() > DataWorkspaceService.MAX_SQL_LENGTH) {
            problems.add(Problem.of(
                    "sql", "SQL must be " + DataWorkspaceService.MAX_SQL_LENGTH + " characters or fewer."));
        } else {
            ValidationResult validated = validator.validate(rawSql, ValidationPolicy.DEFAULT);
            if (validated.valid()) {
                storedSql = validated.sql();
            } else {
                problems.add(Problem.of("sql", validated.reason()));
            }
        }

        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }
        final String sqlToStore = storedSql;

        long insertedId;
        try {
            insertedId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.saved_queries
                            (user_id, school_id, title, description, sql_text, shared_with_district)
                        OUTPUT INSERTED.id
                        VALUES (?, ?, ?, ?, ?, ?)""")) {
                    ps.setLong(1, actorUserId);
                    if (input.schoolId() == null) {
                        ps.setNull(2, Types.BIGINT);
                    } else {
                        ps.setLong(2, input.schoolId());
                    }
                    ps.setNString(3, title);
                    if (descriptionOrNull == null) {
                        ps.setNull(4, Types.NVARCHAR);
                    } else {
                        ps.setNString(4, descriptionOrNull);
                    }
                    ps.setNString(5, sqlToStore);
                    ps.setBoolean(6, input.sharedWithDistrict());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            throw new SQLException("INSERT into dbo.saved_queries returned no id");
                        }
                        return rs.getLong(1);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Could not save query for user " + actorUserId, e);
        }

        SavedQuery created = findAccessible(ds, actorUserId, insertedId)
                .orElseThrow(() -> new IllegalStateException("Newly saved query " + insertedId + " could not be loaded"));
        return ServiceResult.ok(created);
    }

    /**
     * Deletes a saved query ONLY when {@code actorUserId} owns it, wrapped in {@link ActorContextConnection}.
     *
     * @return {@code true} if a row owned by {@code actorUserId} was deleted; {@code false} otherwise
     */
    public boolean delete(DataSource ds, long actorUserId, long savedQueryId) {
        Objects.requireNonNull(ds, "ds");
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM dbo.saved_queries WHERE id = ? AND user_id = ?")) {
                    ps.setLong(1, savedQueryId);
                    ps.setLong(2, actorUserId);
                    return ps.executeUpdate() > 0;
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Could not delete saved query " + savedQueryId, e);
        }
    }

    private static SavedQuery mapRow(ResultSet rs, int rowNum) throws SQLException {
        long rawSchool = rs.getLong("school_id");
        Long schoolId = rs.wasNull() ? null : rawSchool;
        LocalDateTime createdLdt = rs.getObject("created_at", LocalDateTime.class);
        LocalDateTime updatedLdt = rs.getObject("updated_at", LocalDateTime.class);
        Instant createdAt = createdLdt == null ? Instant.EPOCH : createdLdt.toInstant(ZoneOffset.UTC);
        Instant updatedAt = updatedLdt == null ? createdAt : updatedLdt.toInstant(ZoneOffset.UTC);
        return new SavedQuery(
                rs.getLong("id"),
                rs.getLong("user_id"),
                rs.getString("author_name"),
                schoolId,
                rs.getString("title"),
                rs.getString("description"),
                rs.getString("sql_text"),
                rs.getBoolean("shared_with_district"),
                createdAt,
                updatedAt);
    }
}
