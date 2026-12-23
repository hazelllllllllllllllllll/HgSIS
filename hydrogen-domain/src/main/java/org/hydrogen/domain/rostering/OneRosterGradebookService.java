package org.hydrogen.domain.rostering;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.rostering.RosteringModels.OneRosterGradebookWriteResult;
import org.hydrogen.domain.rostering.RosteringModels.OneRosterLineItemInput;
import org.hydrogen.domain.rostering.RosteringModels.OneRosterResultInput;
import org.hydrogen.domain.rostering.RosteringModels.OneRosterVersion;
import org.hydrogen.domain.rostering.RosteringModels.VerifiedRosteringToken;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Writable OneRoster 1.1 and 1.2 gradebook service supporting {@code PUT /lineItems/{sourcedId}}
 * and {@code PUT /results/{sourcedId}}.
 *
 * <p>Enforces {@code gradebook.createput} scope, client school scope, open (unlocked) grading periods,
 * verified student section enrollment, non-negative exact {@link BigDecimal} scores, and
 * {@link ActorContextConnection} attribution on every write.
 */
@Service
public class OneRosterGradebookService {

    /** Raised when the token lacks the required scope or school reach (HTTP 403). */
    public static final class ForbiddenScopeException extends RuntimeException {
        public ForbiddenScopeException(String message) {
            super(message);
        }
    }

    /** Raised when a referenced class, lineItem, or student does not exist (HTTP 404). */
    public static final class ResourceNotFoundException extends RuntimeException {
        public ResourceNotFoundException(String message) {
            super(message);
        }
    }

    /**
     * Creates or updates a {@code dbo.assignments} row and its {@code dbo.oneroster_line_item_links}
     * mapping for {@code PUT /ims/oneroster/{version}/lineItems/{sourcedId}}.
     */
    public OneRosterGradebookWriteResult putLineItem(
            DataSource ds,
            VerifiedRosteringToken token,
            OneRosterVersion version,
            String pathSourcedId,
            OneRosterLineItemInput input) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(token, "token");
        Objects.requireNonNull(version, "version");
        Objects.requireNonNull(input, "input");

        if (!token.hasScope(OneRosterOAuthService.SCOPE_GRADEBOOK_CREATEPUT)) {
            throw new ForbiddenScopeException("Token lacks required gradebook.createput scope.");
        }
        if (!token.allowsVersion(version)) {
            throw new ForbiddenScopeException("Client is not authorized for OneRoster " + version.versionNumber() + ".");
        }

        String sourcedId = cleanRequired(pathSourcedId, "sourcedId", 128);
        String title = cleanRequired(input.title(), "title", 200);
        long sectionId = parsePrefixedId(input.classSourcedId(), "section-", "class.sourcedId");

        BigDecimal minVal = input.resultValueMin() != null ? input.resultValueMin() : BigDecimal.ZERO;
        BigDecimal maxVal = input.resultValueMax() != null ? input.resultValueMax() : new BigDecimal("100.00");
        if (minVal.compareTo(BigDecimal.ZERO) < 0 || maxVal.compareTo(minVal) < 0) {
            throw new IllegalArgumentException("resultValueMin must be >= 0 and resultValueMax must be >= resultValueMin.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);

        record SectionInfo(long id, long schoolId, long schoolYearId, Long termId) {}
        SectionInfo section = jdbc.sql("""
                        SELECT id, school_id, school_year_id, term_id
                        FROM dbo.sections
                        WHERE id = ?
                        """)
                .param(sectionId)
                .query((rs, n) -> {
                    long termVal = rs.getLong("term_id");
                    return new SectionInfo(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            rs.getLong("school_year_id"),
                            rs.wasNull() ? null : termVal);
                })
                .optional()
                .orElseThrow(() -> new ResourceNotFoundException("Class not found: " + input.classSourcedId()));

        if (!token.allowsSchool(section.schoolId())) {
            throw new ForbiddenScopeException("Client is not scoped to the school owning class " + input.classSourcedId() + ".");
        }

        record GradingPeriodInfo(long id, String status) {}
        Optional<GradingPeriodInfo> gpOpt;
        if (input.gradingPeriodSourcedId() != null && !input.gradingPeriodSourcedId().isBlank()) {
            long gpId = parsePrefixedId(input.gradingPeriodSourcedId(), "gp-", "gradingPeriod.sourcedId");
            gpOpt = jdbc.sql("SELECT id, status FROM dbo.grading_periods WHERE id = ? AND school_year_id = ?")
                    .params(gpId, section.schoolYearId())
                    .query((rs, n) -> new GradingPeriodInfo(rs.getLong("id"), rs.getString("status")))
                    .optional();
        } else if (section.termId() != null) {
            gpOpt = jdbc.sql("""
                            SELECT TOP 1 id, status
                            FROM dbo.grading_periods
                            WHERE school_year_id = ?
                              AND (school_id = ? OR school_id IS NULL)
                              AND (term_id = ? OR term_id IS NULL)
                            ORDER BY CASE WHEN status = N'open' THEN 0 ELSE 1 END,
                                     CASE WHEN school_id = ? THEN 0 ELSE 1 END,
                                     CASE WHEN term_id = ? THEN 0 ELSE 1 END,
                                     id ASC
                            """)
                    .params(section.schoolYearId(), section.schoolId(), section.termId(),
                            section.schoolId(), section.termId())
                    .query((rs, n) -> new GradingPeriodInfo(rs.getLong("id"), rs.getString("status")))
                    .optional();
        } else {
            gpOpt = jdbc.sql("""
                            SELECT TOP 1 id, status
                            FROM dbo.grading_periods
                            WHERE school_year_id = ?
                              AND (school_id = ? OR school_id IS NULL)
                            ORDER BY CASE WHEN status = N'open' THEN 0 ELSE 1 END,
                                     CASE WHEN school_id = ? THEN 0 ELSE 1 END,
                                     id ASC
                            """)
                    .params(section.schoolYearId(), section.schoolId(), section.schoolId())
                    .query((rs, n) -> new GradingPeriodInfo(rs.getLong("id"), rs.getString("status")))
                    .optional();
        }

        GradingPeriodInfo gradingPeriod = gpOpt.orElseThrow(
                () -> new IllegalStateException("No grading period configured for class " + input.classSourcedId() + "."));
        if (!"open".equalsIgnoreCase(gradingPeriod.status())) {
            throw new IllegalStateException(
                    "Grading period is " + gradingPeriod.status() + " and cannot accept gradebook line item writes.");
        }

        Long categoryId = null;
        if (input.categorySourcedId() != null && !input.categorySourcedId().isBlank()) {
            long parsedCat = parsePrefixedId(input.categorySourcedId(), "cat-", "category.sourcedId");
            Integer catExists = jdbc.sql("SELECT COUNT(*) FROM dbo.assignment_categories WHERE id = ? AND section_id = ?")
                    .params(parsedCat, sectionId)
                    .query(Integer.class)
                    .single();
            if (catExists == 0) {
                throw new ResourceNotFoundException("Category not found for class: " + input.categorySourcedId());
            }
            categoryId = parsedCat;
        }

        String description = input.description() == null ? null : truncate(input.description().trim(), 2000);
        LocalDate dueDate = input.dueDate();
        Long finalCategoryId = categoryId;

        record WriteOutcome(boolean created, long assignmentId) {}
        WriteOutcome outcome = executeWithActor(ds, token.createdByUserId(), conn -> {
            Long existingAssignmentId = null;
            try (PreparedStatement find = conn.prepareStatement(
                    "SELECT assignment_id FROM dbo.oneroster_line_item_links WHERE sourced_id = ?")) {
                find.setString(1, sourcedId);
                try (ResultSet rs = find.executeQuery()) {
                    if (rs.next()) {
                        existingAssignmentId = rs.getLong(1);
                    }
                }
            }

            if (existingAssignmentId != null) {
                try (PreparedStatement upd = conn.prepareStatement("""
                        UPDATE dbo.assignments
                        SET section_id = ?,
                            grading_period_id = ?,
                            category_id = ?,
                            title = ?,
                            description = ?,
                            points_possible = ?,
                            due_date = ?,
                            active = 1,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    upd.setLong(1, sectionId);
                    upd.setLong(2, gradingPeriod.id());
                    if (finalCategoryId == null) {
                        upd.setNull(3, Types.BIGINT);
                    } else {
                        upd.setLong(3, finalCategoryId);
                    }
                    upd.setString(4, title);
                    if (description == null) {
                        upd.setNull(5, Types.NVARCHAR);
                    } else {
                        upd.setString(5, description);
                    }
                    upd.setBigDecimal(6, maxVal);
                    if (dueDate == null) {
                        upd.setNull(7, Types.DATE);
                    } else {
                        upd.setDate(7, Date.valueOf(dueDate));
                    }
                    upd.setLong(8, existingAssignmentId);
                    upd.executeUpdate();
                }

                try (PreparedStatement updLink = conn.prepareStatement("""
                        UPDATE dbo.oneroster_line_item_links
                        SET client_pk_id = ?,
                            result_value_min = ?,
                            result_value_max = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE sourced_id = ?
                        """)) {
                    updLink.setLong(1, token.clientPkId());
                    updLink.setBigDecimal(2, minVal);
                    updLink.setBigDecimal(3, maxVal);
                    updLink.setString(4, sourcedId);
                    updLink.executeUpdate();
                }
                return new WriteOutcome(false, existingAssignmentId);
            }

            long newAssignmentId;
            try (PreparedStatement ins = conn.prepareStatement("""
                    INSERT INTO dbo.assignments
                        (section_id, grading_period_id, category_id, title, description, points_possible,
                         due_date, published, published_at, counts_in_grade, extra_credit,
                         created_by_user_id, sort_order, active)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 1, SYSUTCDATETIME(), 1, 0, ?, 0, 1)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ins.setLong(1, sectionId);
                ins.setLong(2, gradingPeriod.id());
                if (finalCategoryId == null) {
                    ins.setNull(3, Types.BIGINT);
                } else {
                    ins.setLong(3, finalCategoryId);
                }
                ins.setString(4, title);
                if (description == null) {
                    ins.setNull(5, Types.NVARCHAR);
                } else {
                    ins.setString(5, description);
                }
                ins.setBigDecimal(6, maxVal);
                if (dueDate == null) {
                    ins.setNull(7, Types.DATE);
                } else {
                    ins.setDate(7, Date.valueOf(dueDate));
                }
                if (token.createdByUserId() == null) {
                    ins.setNull(8, Types.BIGINT);
                } else {
                    ins.setLong(8, token.createdByUserId());
                }
                ins.executeUpdate();
                try (ResultSet keys = ins.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new SQLException("Failed to read generated assignment id.");
                    }
                    newAssignmentId = keys.getLong(1);
                }
            }

            try (PreparedStatement insLink = conn.prepareStatement("""
                    INSERT INTO dbo.oneroster_line_item_links
                        (sourced_id, assignment_id, client_pk_id, result_value_min, result_value_max)
                    VALUES (?, ?, ?, ?, ?)
                    """)) {
                insLink.setString(1, sourcedId);
                insLink.setLong(2, newAssignmentId);
                insLink.setLong(3, token.clientPkId());
                insLink.setBigDecimal(4, minVal);
                insLink.setBigDecimal(5, maxVal);
                insLink.executeUpdate();
            }

            return new WriteOutcome(true, newAssignmentId);
        });

        Map<String, Object> lineItem = new LinkedHashMap<>();
        lineItem.put("sourcedId", sourcedId);
        lineItem.put("status", "active");
        lineItem.put("dateLastModified", Instant.now().toString());
        lineItem.put("title", title);
        lineItem.put("description", description == null ? "" : description);
        lineItem.put("assignDate", input.assignDate() != null
                ? input.assignDate().toString()
                : LocalDate.now(ZoneOffset.UTC).toString());
        lineItem.put("dueDate", dueDate != null ? dueDate.toString() : "");
        lineItem.put("class", OneRosterExportService.guidRef("section-" + sectionId, "class"));
        lineItem.put("category", finalCategoryId != null
                ? OneRosterExportService.guidRef("cat-" + finalCategoryId, "category")
                : null);
        lineItem.put("gradingPeriod", OneRosterExportService.guidRef("gp-" + gradingPeriod.id(), "academicSession"));
        lineItem.put("resultValueMin", minVal);
        lineItem.put("resultValueMax", maxVal);

        return new OneRosterGradebookWriteResult(
                outcome.created(), sourcedId, outcome.assignmentId(), Map.of("lineItem", lineItem));
    }

    /**
     * Upserts a {@code dbo.gradebook_scores} row for {@code PUT /ims/oneroster/{version}/results/{sourcedId}}.
     */
    public OneRosterGradebookWriteResult putResult(
            DataSource ds,
            VerifiedRosteringToken token,
            OneRosterVersion version,
            String pathSourcedId,
            OneRosterResultInput input) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(token, "token");
        Objects.requireNonNull(version, "version");
        Objects.requireNonNull(input, "input");

        if (!token.hasScope(OneRosterOAuthService.SCOPE_GRADEBOOK_CREATEPUT)) {
            throw new ForbiddenScopeException("Token lacks required gradebook.createput scope.");
        }
        if (!token.allowsVersion(version)) {
            throw new ForbiddenScopeException("Client is not authorized for OneRoster " + version.versionNumber() + ".");
        }

        cleanRequired(pathSourcedId, "sourcedId", 128);
        String lineItemSourcedId = cleanRequired(input.lineItemSourcedId(), "lineItem.sourcedId", 128);
        long studentId = parsePrefixedId(input.studentSourcedId(), "student-", "student.sourcedId");

        BigDecimal score = input.score();
        if (score != null && score.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("score must be >= 0.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);

        // Resolve assignment via oneroster_line_item_links first, falling back to li-{assignmentId}.
        Optional<Long> resolvedAssignmentId = jdbc.sql(
                        "SELECT assignment_id FROM dbo.oneroster_line_item_links WHERE sourced_id = ?")
                .param(lineItemSourcedId)
                .query(Long.class)
                .optional();

        long assignmentId;
        if (resolvedAssignmentId.isPresent()) {
            assignmentId = resolvedAssignmentId.get();
        } else if (lineItemSourcedId.startsWith("li-")) {
            assignmentId = parsePrefixedId(lineItemSourcedId, "li-", "lineItem.sourcedId");
        } else {
            throw new ResourceNotFoundException("Line item not found: " + lineItemSourcedId);
        }

        record AssignmentTarget(long id, long sectionId, long schoolId, String gradingPeriodStatus) {}
        AssignmentTarget target = jdbc.sql("""
                        SELECT a.id, a.section_id, s.school_id, gp.status AS gp_status
                        FROM dbo.assignments AS a
                        JOIN dbo.sections AS s ON s.id = a.section_id
                        JOIN dbo.grading_periods AS gp ON gp.id = a.grading_period_id
                        WHERE a.id = ?
                        """)
                .param(assignmentId)
                .query((rs, n) -> new AssignmentTarget(
                        rs.getLong("id"),
                        rs.getLong("section_id"),
                        rs.getLong("school_id"),
                        rs.getString("gp_status")))
                .optional()
                .orElseThrow(() -> new ResourceNotFoundException("Line item assignment not found: " + lineItemSourcedId));

        if (!token.allowsSchool(target.schoolId())) {
            throw new ForbiddenScopeException("Client is not scoped to the school owning line item " + lineItemSourcedId + ".");
        }
        if (!"open".equalsIgnoreCase(target.gradingPeriodStatus())) {
            throw new IllegalStateException(
                    "Grading period is " + target.gradingPeriodStatus() + " and cannot accept gradebook score writes.");
        }

        Integer studentExists = jdbc.sql("SELECT COUNT(*) FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Integer.class)
                .single();
        if (studentExists == 0) {
            throw new ResourceNotFoundException("Student not found: " + input.studentSourcedId());
        }

        Integer enrolled = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.student_schedules
                        WHERE student_id = ?
                          AND section_id = ?
                          AND status <> N'dropped'
                        """)
                .params(studentId, target.sectionId())
                .query(Integer.class)
                .single();
        if (enrolled == 0) {
            throw new IllegalStateException(
                    "Student " + input.studentSourcedId() + " is not scheduled in the section for line item " + lineItemSourcedId + ".");
        }

        String statusCode = mapOneRosterScoreStatusToDb(input.scoreStatus(), score);
        String comment = input.comment() == null ? null : truncate(input.comment().trim(), 1000);

        record ScoreOutcome(boolean created, long scoreId) {}
        ScoreOutcome outcome = executeWithActor(ds, token.createdByUserId(), conn -> {
            Long existingId = null;
            try (PreparedStatement find = conn.prepareStatement(
                    "SELECT id FROM dbo.gradebook_scores WHERE assignment_id = ? AND student_id = ?")) {
                find.setLong(1, target.id());
                find.setLong(2, studentId);
                try (ResultSet rs = find.executeQuery()) {
                    if (rs.next()) {
                        existingId = rs.getLong(1);
                    }
                }
            }

            if (existingId != null) {
                try (PreparedStatement upd = conn.prepareStatement("""
                        UPDATE dbo.gradebook_scores
                        SET raw_score = ?,
                            status_code = ?,
                            comment = ?,
                            recorded_by_user_id = ?,
                            recorded_at = SYSUTCDATETIME(),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    if (score == null) {
                        upd.setNull(1, Types.DECIMAL);
                    } else {
                        upd.setBigDecimal(1, score);
                    }
                    upd.setString(2, statusCode);
                    if (comment == null) {
                        upd.setNull(3, Types.NVARCHAR);
                    } else {
                        upd.setString(3, comment);
                    }
                    if (token.createdByUserId() == null) {
                        upd.setNull(4, Types.BIGINT);
                    } else {
                        upd.setLong(4, token.createdByUserId());
                    }
                    upd.setLong(5, existingId);
                    upd.executeUpdate();
                }
                return new ScoreOutcome(false, existingId);
            }

            try (PreparedStatement ins = conn.prepareStatement("""
                    INSERT INTO dbo.gradebook_scores
                        (assignment_id, student_id, raw_score, status_code, comment, recorded_by_user_id)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ins.setLong(1, target.id());
                ins.setLong(2, studentId);
                if (score == null) {
                    ins.setNull(3, Types.DECIMAL);
                } else {
                    ins.setBigDecimal(3, score);
                }
                ins.setString(4, statusCode);
                if (comment == null) {
                    ins.setNull(5, Types.NVARCHAR);
                } else {
                    ins.setString(5, comment);
                }
                if (token.createdByUserId() == null) {
                    ins.setNull(6, Types.BIGINT);
                } else {
                    ins.setLong(6, token.createdByUserId());
                }
                ins.executeUpdate();
                try (ResultSet keys = ins.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new SQLException("Failed to read generated gradebook_scores id.");
                    }
                    return new ScoreOutcome(true, keys.getLong(1));
                }
            }
        });

        String resultSourcedId = "res-" + outcome.scoreId();
        Map<String, Object> resultObj = new LinkedHashMap<>();
        resultObj.put("sourcedId", resultSourcedId);
        resultObj.put("status", "active");
        resultObj.put("dateLastModified", Instant.now().toString());
        resultObj.put("lineItem", OneRosterExportService.guidRef(lineItemSourcedId, "lineItem"));
        resultObj.put("student", OneRosterExportService.guidRef("student-" + studentId, "user"));
        resultObj.put("scoreStatus", OneRosterExportService.mapScoreStatusToOneRoster(statusCode));
        resultObj.put("score", score);
        resultObj.put("scoreDate", (input.scoreDate() != null ? input.scoreDate() : Instant.now()).toString());
        resultObj.put("comment", comment == null ? "" : comment);

        return new OneRosterGradebookWriteResult(
                outcome.created(), resultSourcedId, outcome.scoreId(), Map.of("result", resultObj));
    }

    static String mapOneRosterScoreStatusToDb(String scoreStatus, BigDecimal score) {
        if (scoreStatus == null || scoreStatus.isBlank()) {
            return score != null ? "scored" : "missing";
        }
        return switch (scoreStatus.trim().toLowerCase(Locale.ROOT)) {
            case "exempt" -> "exempt";
            case "not submitted", "missing" -> "missing";
            case "partially graded", "incomplete" -> "incomplete";
            case "late" -> "late";
            case "submitted" -> score != null ? "scored" : "late";
            case "fully graded", "scored" -> "scored";
            default -> throw new IllegalArgumentException("Unsupported scoreStatus: " + scoreStatus);
        };
    }

    private static <T> T executeWithActor(
            DataSource ds, Long actorUserId, ActorContextConnection.ConnectionCallback<T> work) {
        try {
            if (actorUserId != null && actorUserId > 0) {
                return new ActorContextConnection(ds).callAs(actorUserId, work);
            }
            try (Connection conn = ds.getConnection()) {
                return work.doInConnection(conn);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("OneRoster gradebook write failed.", ex);
        }
    }

    private static long parsePrefixedId(String raw, String prefix, String fieldName) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(fieldName + " is required.");
        }
        String trimmed = raw.trim();
        if (!trimmed.startsWith(prefix)) {
            throw new IllegalArgumentException(fieldName + " must start with '" + prefix + "'.");
        }
        try {
            long id = Long.parseLong(trimmed.substring(prefix.length()));
            if (id <= 0) {
                throw new IllegalArgumentException(fieldName + " must reference a positive id.");
            }
            return id;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid " + fieldName + ": " + raw);
        }
    }

    private static String cleanRequired(String value, String fieldName, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " is required.");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new IllegalArgumentException(fieldName + " must be at most " + maxLength + " characters.");
        }
        return trimmed;
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
