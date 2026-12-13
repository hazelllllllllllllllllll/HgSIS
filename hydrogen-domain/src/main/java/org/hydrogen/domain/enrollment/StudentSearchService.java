package org.hydrogen.domain.enrollment;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Finds students by name, student number or state student ID, with the structured filters of
 * {@link SearchQuery}. Names are matched ignoring case and accents (the name columns carry that collation),
 * as the start of a name; typed {@code % _ [} are matched literally.
 *
 * <p>Results are ordered by last name, first name and id, so stepping to the previous or next student of a
 * search ({@link #neighbors}) follows the order of the list on screen.
 */
public final class StudentSearchService {

    /** The most students {@link #neighbors} looks through; a search longer than this cannot be stepped past it. */
    static final int NEIGHBOR_LIMIT = 5000;

    private static final String FROM = " FROM dbo.students s JOIN dbo.schools sc ON sc.id = s.school_id ";

    /** One page of the search, and how many matched in all. */
    public SearchPage search(DataSource ds, SearchQuery query, int limit, int offset) {
        return search(ds, query, limit, offset, ScopeFilter.UNRESTRICTED);
    }

    /** One page of the search restricted to students matching {@code scope}, and how many matched in all. */
    public SearchPage search(DataSource ds, SearchQuery query, int limit, int offset, ScopeFilter scope) {
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(scope, "scope");
        if (limit < 1 || offset < 0) {
            throw new IllegalArgumentException("limit must be at least 1 and offset at least 0");
        }
        if (scope.isNone()) {
            return new SearchPage(List.of(), 0);
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Where where = where(query, scope);
        long total = jdbc.sql("SELECT COUNT_BIG(*)" + FROM + where.sql).params(where.params).query(Long.class).single();
        List<StudentSummary> rows = total == 0 ? List.of() : jdbc.sql(
                        "SELECT s.id, s.sis_id, s.state_student_id, s.first_name, s.last_name, s.preferred_first_name, "
                                + "s.grade_level, s.status, sc.name AS school_name" + FROM + where.sql
                                + " ORDER BY s.last_name, s.first_name, s.id OFFSET ? ROWS FETCH NEXT ? ROWS ONLY")
                .params(concat(where.params, offset, limit))
                .query(StudentSearchService::summary)
                .list();
        return new SearchPage(rows, total);
    }

    /** The student's place in the search, and the students before and after. */
    public Neighbors neighbors(DataSource ds, SearchQuery query, long studentId) {
        return neighbors(ds, query, studentId, ScopeFilter.UNRESTRICTED);
    }

    /** The student's place in the search restricted to {@code scope}, and the students before and after. */
    public Neighbors neighbors(DataSource ds, SearchQuery query, long studentId, ScopeFilter scope) {
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(scope, "scope");
        if (scope.isNone()) {
            return Neighbors.none();
        }
        Where where = where(query, scope);
        List<Long> ids = JdbcClient.create(ds)
                .sql("SELECT TOP (" + NEIGHBOR_LIMIT + ") s.id" + FROM + where.sql + " ORDER BY s.last_name, s.first_name, s.id")
                .params(where.params)
                .query(Long.class)
                .list();
        int index = ids.indexOf(studentId);
        if (index < 0) {
            return new Neighbors(0, ids.size(), null, null);
        }
        return new Neighbors(index + 1, ids.size(), index > 0 ? ids.get(index - 1) : null,
                index < ids.size() - 1 ? ids.get(index + 1) : null);
    }

    private record Where(String sql, List<Object> params) {}

    private static Where where(SearchQuery q, ScopeFilter scope) {
        List<String> clauses = new ArrayList<>();
        List<Object> params = new ArrayList<>();

        switch (q.status()) {
            case ACTIVE -> clauses.add("s.status = N'active'");
            case WITHDRAWN -> clauses.add("s.status = N'withdrawn'");
            case ALL -> { }
        }
        for (String word : q.words()) {
            String prefix = Db.likeLiteral(word) + "%";
            clauses.add("(s.first_name LIKE ? ESCAPE '\\' OR s.last_name LIKE ? ESCAPE '\\' "
                    + "OR s.preferred_first_name LIKE ? ESCAPE '\\' OR s.middle_name LIKE ? ESCAPE '\\' "
                    + "OR s.sis_id LIKE ? ESCAPE '\\' OR s.state_student_id LIKE ? ESCAPE '\\' OR s.uic LIKE ? ESCAPE '\\')");
            for (int i = 0; i < 7; i++) {
                params.add(prefix);
            }
        }
        if (!q.ids().isEmpty()) {
            clauses.add("(" + String.join(" OR ", q.ids().stream().map(i -> "s.sis_id LIKE ? ESCAPE '\\'").toList()) + ")");
            q.ids().forEach(i -> params.add(Db.likeLiteral(i) + "%"));
        }
        if (!q.stateIds().isEmpty()) {
            clauses.add("(" + String.join(" OR ", q.stateIds().stream()
                    .map(i -> "(s.state_student_id LIKE ? ESCAPE '\\' OR s.uic LIKE ? ESCAPE '\\')").toList()) + ")");
            q.stateIds().forEach(i -> {
                params.add(Db.likeLiteral(i) + "%");
                params.add(Db.likeLiteral(i) + "%");
            });
        }

        // Grade, school and kind are facts about an enrollment. Searching active students looks at their open
        // enrollments; searching withdrawn or all students looks at any enrollment they had.
        List<String> enrollment = new ArrayList<>();
        if (!q.grades().isEmpty()) {
            List<String> variants = new ArrayList<>();
            for (String grade : q.grades()) {
                variants.add(grade);
                if (grade.matches("\\d") ) {
                    variants.add("0" + grade);
                }
            }
            enrollment.add("e.grade_level IN (" + String.join(", ", variants.stream().map(v -> "?").toList()) + ")");
            params.addAll(variants);
        }
        if (!q.schools().isEmpty()) {
            List<String> any = new ArrayList<>();
            for (String school : q.schools()) {
                any.add("(sx.name COLLATE Latin1_General_100_CI_AI LIKE ? ESCAPE '\\' OR sx.state_school_code = ?"
                        + (school.matches("\\d{1,18}") ? " OR sx.id = ?" : "") + ")");
                params.add("%" + Db.likeLiteral(school) + "%");
                params.add(school);
                if (school.matches("\\d{1,18}")) {
                    params.add(Long.parseLong(school));
                }
            }
            enrollment.add("e.school_id IN (SELECT sx.id FROM dbo.schools sx WHERE " + String.join(" OR ", any) + ")");
        }
        if (!q.roles().isEmpty()) {
            enrollment.add("e.enrollment_role IN (" + String.join(", ", q.roles().stream().map(r -> "?").toList()) + ")");
            params.addAll(q.roles());
        }
        if (!enrollment.isEmpty()) {
            // The enrollment parameters were added after the word and id ones, in the order the SQL has them.
            clauses.add("EXISTS (SELECT 1 FROM dbo.enrollments e WHERE e.student_id = s.id"
                    + (q.status() == SearchQuery.Status.ACTIVE ? " AND e.end_date IS NULL" : "")
                    + " AND " + String.join(" AND ", enrollment) + ")");
        }
        if (!scope.isUnrestricted()) {
            clauses.add(scope.sql());
            params.addAll(scope.params());
        }
        return new Where(clauses.isEmpty() ? "" : "WHERE " + String.join(" AND ", clauses), params);
    }

    private static List<Object> concat(List<Object> first, Object... more) {
        List<Object> all = new ArrayList<>(first);
        all.addAll(List.of(more));
        return all;
    }

    static StudentSummary summary(java.sql.ResultSet row, int n) throws java.sql.SQLException {
        return new StudentSummary(
                row.getLong("id"),
                row.getString("sis_id"),
                row.getString("state_student_id"),
                row.getString("first_name"),
                row.getString("last_name"),
                row.getString("preferred_first_name"),
                row.getString("grade_level"),
                row.getString("status"),
                row.getString("school_name"));
    }
}
