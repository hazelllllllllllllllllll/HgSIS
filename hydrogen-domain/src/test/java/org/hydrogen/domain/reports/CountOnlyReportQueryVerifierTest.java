package org.hydrogen.domain.reports;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.hydrogen.db.query.SisQueryResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Pure (no database) tests of the structural allowlist behind {@code report_schedules.count_only_verified},
 * the small-cell suppression of scheduled emails, and the schedule cadence floor.
 */
class CountOnlyReportQueryVerifierTest {

    private final CountOnlyQueryVerifier verifier = new CountOnlyQueryVerifier();

    private void assertPiiRejected(String sql) {
        assertThatThrownBy(() -> verifier.analyze(sql))
                .as("must be refused: " + sql)
                .isInstanceOf(ReportException.class)
                .extracting(e -> ((ReportException) e).kind())
                .isEqualTo(ReportException.Kind.PII_REJECTED);
    }

    // ---- Every smuggling route from the audit (C1) -------------------------------------------------------

    @Test
    void windowFunctionThatCarriesAnIdIntoTheResultIsRefused() {
        assertPiiRejected("SELECT SUM(id) OVER (PARTITION BY id) AS n, COUNT(*) AS c FROM reporting.students_v");
        assertPiiRejected("SELECT COUNT(*) OVER () AS c FROM reporting.students_v");
        assertPiiRejected("SELECT COUNT(*) AS c, ROW_NUMBER() OVER (ORDER BY school_id) AS r FROM reporting.students_v");
    }

    @Test
    void sumOverAnIdentifierIsRefusedEvenWhenTheWhereClauseNamesAKey() {
        // SUM of a key equals the key when a WHERE on another key narrows the set to one student.
        assertPiiRejected("SELECT SUM(id) AS n, COUNT(*) AS c FROM reporting.students_v WHERE sis_id = N'N-101'");
        assertPiiRejected("SELECT SUM(id) AS n, COUNT(*) AS c FROM reporting.students_v");
        assertPiiRejected("SELECT SUM(student_id) AS n, COUNT(*) AS c FROM reporting.gpa_summary_v");
    }

    @Test
    void aWhereClauseThatNarrowsAnAggregateToOneStudentIsRefused() {
        assertPiiRejected("SELECT COUNT(*) AS c FROM reporting.students_v WHERE last_name = N'Lovelace'");
        assertPiiRejected("SELECT COUNT(*) AS c FROM reporting.students_v WHERE sis_id = N'AI-A1'");
        assertPiiRejected("SELECT COUNT(*) AS c FROM reporting.students_v WHERE id = 7");
        assertPiiRejected("SELECT COUNT(*) AS c FROM reporting.students_v WHERE first_name LIKE N'A%'");
        assertPiiRejected(
                "SELECT SUM(CASE WHEN last_name = N'Lovelace' THEN 1 ELSE 0 END) AS c, COUNT(*) AS n FROM reporting.students_v");
    }

    @Test
    void anIdentifierCastToANumberIsStillAnIdentifier() {
        assertPiiRejected("SELECT AVG(CAST(id AS FLOAT)) AS a, COUNT(*) AS c FROM reporting.students_v");
        assertPiiRejected("SELECT AVG(CAST(student_id AS DECIMAL(18,2))) AS a, COUNT(*) AS c FROM reporting.gpa_summary_v");
    }

    @Test
    void aDerivedTableThatRenamesAColumnPositionallyIsRefused() {
        assertPiiRejected(
                "SELECT status, COUNT(*) AS c FROM (SELECT last_name, 1 FROM reporting.students_v) AS t (status, x) "
                        + "GROUP BY status");
        assertPiiRejected(
                "SELECT t.status, COUNT(*) AS c FROM (SELECT first_name AS status FROM reporting.students_v) AS t "
                        + "GROUP BY t.status");
    }

    @Test
    void aCommonTableExpressionThatRenamesAColumnIsRefused() {
        assertPiiRejected(
                "WITH c (status, x) AS (SELECT last_name, 1 FROM reporting.students_v) "
                        + "SELECT status, COUNT(*) AS n FROM c GROUP BY status");
        assertPiiRejected(
                "WITH c AS (SELECT first_name AS grade_level FROM reporting.students_v) "
                        + "SELECT grade_level, COUNT(*) AS n FROM c GROUP BY grade_level");
    }

    @Test
    void aFreeTextColumnAliasedAsADimensionIsRefused() {
        assertPiiRejected(
                "SELECT transfer_school_name AS status, COUNT(*) AS c FROM reporting.transcript_entries_v "
                        + "GROUP BY transfer_school_name");
        assertPiiRejected(
                "SELECT description AS plan_type, COUNT(*) AS c FROM reporting_plans.accommodations_v GROUP BY description");
    }

    @Test
    void theOriginalProjectionAndStringAggRoutesStayRefused() {
        assertPiiRejected("SELECT first_name, last_name FROM reporting.students_v");
        assertPiiRejected("SELECT sis_id FROM reporting.students_v");
        assertPiiRejected("SELECT uic AS state_student_id FROM reporting.students_v");
        assertPiiRejected("SELECT first_name AS email, last_name AS birth_date FROM reporting.students_v");
        assertPiiRejected("SELECT * FROM reporting.students_v");
        assertPiiRejected("SELECT STRING_AGG(first_name, N',') AS names FROM reporting.students_v");
        assertPiiRejected("SELECT id, COUNT(*) AS n FROM reporting.students_v GROUP BY id");
        assertPiiRejected("SELECT MIN(first_name) AS m, COUNT(*) AS c FROM reporting.students_v");
        assertPiiRejected("SELECT MAX(sis_id) AS m, COUNT(*) AS c FROM reporting.students_v");
    }

    @Test
    void subqueriesSetOperatorsAndJoinTricksAreRefused() {
        assertPiiRejected(
                "SELECT COUNT(*) AS c FROM reporting.students_v WHERE grade_level IN (SELECT grade_level FROM reporting.students_v)");
        assertPiiRejected("SELECT COUNT(*) AS c FROM reporting.students_v WHERE EXISTS (SELECT 1 FROM reporting.students_v)");
        assertPiiRejected("SELECT (SELECT COUNT(*) FROM reporting.students_v) AS c FROM reporting.students_v");
        assertPiiRejected("SELECT COUNT(*) AS c FROM reporting.students_v UNION ALL SELECT COUNT(*) FROM reporting.students_v");
        assertPiiRejected(
                "SELECT a.school_name, COUNT(*) AS c FROM reporting.students_v a "
                        + "JOIN reporting.gpa_summary_v b ON a.id = b.student_id GROUP BY a.school_name");
        assertPiiRejected(
                "SELECT COUNT(*) AS c FROM reporting.students_v a CROSS APPLY (SELECT 1 AS x) b");
    }

    @Test
    void anIdentifierInHavingOrOrderByIsRefused() {
        assertPiiRejected(
                "SELECT school_name, COUNT(*) AS c FROM reporting.students_v GROUP BY school_name HAVING MIN(id) > 3");
        assertPiiRejected(
                "SELECT school_name, COUNT(*) AS c FROM reporting.students_v GROUP BY school_name ORDER BY MAX(last_name)");
        assertPiiRejected("SELECT COUNT(*) AS c FROM reporting.students_v ORDER BY id");
    }

    @Test
    void aBlockMustCarryACountAndNoMoreThanSixColumns() {
        assertPiiRejected("SELECT school_name, AVG(unweighted_gpa) AS g FROM reporting.gpa_summary_v GROUP BY school_name");
        assertThatThrownBy(() -> verifier.analyze(
                        "SELECT school_id, school_name, grade_level, status, COUNT(*) AS a, COUNT(*) AS b, COUNT(*) AS c "
                                + "FROM reporting.students_v GROUP BY school_id, school_name, grade_level, status"))
                .isInstanceOf(ReportException.class)
                .extracting(e -> ((ReportException) e).kind())
                .isEqualTo(ReportException.Kind.INVALID);
    }

    // ---- What IS allowed, with the role of every column ----------------------------------------------------

    @Test
    void groupedDimensionsCountsDistinctKeyCountsAndMeasureAggregatesAreAccepted() {
        CountOnlyQueryVerifier.Verified verified = verifier.analyze(
                "SELECT school_name, grade_level, COUNT(*) AS students, COUNT(DISTINCT student_id) AS people, "
                        + "AVG(unweighted_gpa) AS mean_gpa, SUM(credits_earned) AS credits "
                        + "FROM reporting.gpa_summary_v WHERE status = N'active' "
                        + "GROUP BY school_name, grade_level HAVING COUNT(*) > 0 ORDER BY school_name, students");
        assertThat(verified.roles())
                .containsExactly(
                        CountOnlyQueryVerifier.Role.DIMENSION,
                        CountOnlyQueryVerifier.Role.DIMENSION,
                        CountOnlyQueryVerifier.Role.COUNT,
                        CountOnlyQueryVerifier.Role.COUNT,
                        CountOnlyQueryVerifier.Role.METRIC,
                        CountOnlyQueryVerifier.Role.METRIC);
    }

    @Test
    void aPercentageOfAConditionalCountOverAnAllowlistedDimensionIsAccepted() {
        CountOnlyQueryVerifier.Verified verified = verifier.analyze(
                "SELECT school_name, COUNT(*) AS total_count, "
                        + "CAST(100.0 * SUM(CASE WHEN status = N'active' THEN 1 ELSE 0 END) "
                        + "/ NULLIF(COUNT(*), 0) AS DECIMAL(5,2)) AS active_pct "
                        + "FROM reporting.students_v GROUP BY school_name ORDER BY school_name");
        assertThat(verified.roles())
                .containsExactly(
                        CountOnlyQueryVerifier.Role.DIMENSION,
                        CountOnlyQueryVerifier.Role.COUNT,
                        CountOnlyQueryVerifier.Role.METRIC);
        assertThat(verifier.analyze("SELECT COUNT(1) AS c FROM reporting.students_v").roles())
                .containsExactly(CountOnlyQueryVerifier.Role.COUNT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"id", "student_id", "sis_id", "last_name", "first_name", "uic", "birth_date", "email"})
    void anAggregateCannotBeNamedAfterAnIdentifyingColumn(String name) {
        assertPiiRejected("SELECT COUNT(*) AS " + name + " FROM reporting.students_v");
    }

    // ---- Runtime row shape -----------------------------------------------------------------------------------

    @Test
    void aNonNumericCountOrMetricCellIsRefusedAtRuntime() {
        List<CountOnlyQueryVerifier.Role> roles =
                List.of(CountOnlyQueryVerifier.Role.DIMENSION, CountOnlyQueryVerifier.Role.COUNT);
        SisQueryResult leak = new SisQueryResult(
                List.of("school_name", "n"), List.of(Map.of("school_name", "North High", "n", "Ada Lovelace")), 1L);
        assertThatThrownBy(() -> verifier.verifyRuntimeRows(leak, roles))
                .isInstanceOf(ReportException.class)
                .extracting(e -> ((ReportException) e).kind())
                .isEqualTo(ReportException.Kind.PII_REJECTED);

        SisQueryResult ok = new SisQueryResult(
                List.of("school_name", "n"), List.of(Map.of("school_name", "North High", "n", 12)), 1L);
        verifier.verifyRuntimeRows(ok, roles);
    }

    // ---- Small-cell suppression (C2) ----------------------------------------------------------------------------

    @Test
    void smallGroupsAreBlankedAcrossEveryCountAndMeasureButLargeOnesAreNot() {
        List<CountOnlyQueryVerifier.Role> roles = List.of(
                CountOnlyQueryVerifier.Role.DIMENSION,
                CountOnlyQueryVerifier.Role.COUNT,
                CountOnlyQueryVerifier.Role.METRIC);
        List<String> columns = List.of("plan_type", "students", "mean_gpa");
        List<Map<String, Object>> rows = List.of(
                row("plan_type", "iep", "students", 3, "mean_gpa", 3.41),
                row("plan_type", "504", "students", 10, "mean_gpa", 3.02),
                row("plan_type", "none", "students", 1480, "mean_gpa", 2.95),
                row("plan_type", "ell", "students", 9, "mean_gpa", 2.50),
                row("plan_type", "gifted", "students", 0, "mean_gpa", null));

        List<Map<String, Object>> shown = ScheduledReportEmailService.suppressSmallCells(columns, rows, roles);

        String hidden = CountOnlyReportEmail.SUPPRESSED_CELL;
        assertThat(shown.get(0)).containsEntry("plan_type", "iep").containsEntry("students", hidden)
                .containsEntry("mean_gpa", hidden);
        assertThat(shown.get(1)).containsEntry("students", 10).containsEntry("mean_gpa", 3.02);
        assertThat(shown.get(2)).containsEntry("students", 1480);
        assertThat(shown.get(3)).containsEntry("students", hidden).containsEntry("mean_gpa", hidden);
        assertThat(shown.get(4)).containsEntry("students", 0);
    }

    @Test
    void aNumericDimensionIsNeverMistakenForACountOrMangled() {
        List<CountOnlyQueryVerifier.Role> roles =
                List.of(CountOnlyQueryVerifier.Role.DIMENSION, CountOnlyQueryVerifier.Role.COUNT);
        List<Map<String, Object>> rows = List.of(row("school_id", 3, "students", 40));
        List<Map<String, Object>> shown =
                ScheduledReportEmailService.suppressSmallCells(List.of("school_id", "students"), rows, roles);
        assertThat(shown.getFirst()).containsEntry("school_id", 3).containsEntry("students", 40);
    }

    // ---- Schedule cadence floor (I3) ---------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {
        "* * * * *",
        "*/5 * * * *",
        "0/30 * * * *",
        "0 0/59 * * * *",
        "* * * * * *",
        "*/10 * * * * *",
        "0,1 * * * *",
        "0 0,30 8 * * *",
        "0 0,30 8 1 * *"
    })
    void schedulesThatCanFireMoreOftenThanOnceAnHourAreRefused(String cron) {
        assertThatThrownBy(() -> ScheduledReportEmailService.normalizeAndValidateCron(cron, Instant.parse("2026-10-05T11:30:00Z")))
                .as(cron)
                .isInstanceOf(ReportException.class)
                .extracting(e -> ((ReportException) e).kind())
                .isEqualTo(ReportException.Kind.INVALID);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0 * * * *", "0 7 * * 1-5", "30 6 1 * *", "0 0 7 * * *", "0 0 */2 * * *", "0 0 0 1 1 *"})
    void schedulesThatFireAtMostHourlyAreAccepted(String cron) {
        assertThat(ScheduledReportEmailService.normalizeAndValidateCron(cron, Instant.parse("2026-10-05T11:30:00Z")))
                .isEqualTo(cron);
    }

    private static Map<String, Object> row(Object... keyValues) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            row.put((String) keyValues[i], keyValues[i + 1]);
        }
        return row;
    }
}
