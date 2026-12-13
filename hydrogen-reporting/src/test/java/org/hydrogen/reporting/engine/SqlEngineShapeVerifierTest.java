package org.hydrogen.reporting.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hydrogen.reporting.engine.FakeReportingQueryExecutor.column;
import static org.hydrogen.reporting.engine.FakeReportingQueryExecutor.describeResult;
import static org.hydrogen.reporting.engine.FakeReportingQueryExecutor.describeRow;

import java.util.List;
import java.util.Map;
import org.hydrogen.reporting.tsql.TsqlAllowlistValidator;
import org.hydrogen.reporting.tsql.ValidationResult;
import org.junit.jupiter.api.Test;

class SqlEngineShapeVerifierTest {

    private final TsqlAllowlistValidator validator = new TsqlAllowlistValidator();

    private static SqlEngineShapeVerifier verifierAnswering(List<Map<String, Object>> rows) {
        return new SqlEngineShapeVerifier(new FakeReportingQueryExecutor((sql, params) -> describeResult(rows)));
    }

    @Test
    void asksTheEngineToDescribeTheValidatedSqlAsABoundParameter() {
        FakeReportingQueryExecutor executor = new FakeReportingQueryExecutor(
                (sql, params) -> describeResult(List.of(column("student_id", "bigint"))));
        ValidationResult validated = validator.validate("SELECT student_id FROM reporting.students;");

        new SqlEngineShapeVerifier(executor).verify(validated);

        assertThat(executor.calls).hasSize(1);
        FakeReportingQueryExecutor.Call call = executor.calls.getFirst();
        assertThat(call.sql()).isEqualTo(SqlEngineShapeVerifier.DESCRIBE_FIRST_RESULT_SET);
        assertThat(call.sql())
                .isEqualTo("SELECT name, system_type_name, is_hidden, error_number, error_message "
                        + "FROM sys.dm_exec_describe_first_result_set(?, NULL, 0)");
        assertThat(call.parameters()).containsExactly("SELECT student_id FROM reporting.students");
    }

    @Test
    void returnsTheVisibleColumnsWhenTheEngineAgrees() {
        ShapeVerification result = verifierAnswering(List.of(
                        column("student_id", "bigint"),
                        column("last_name", "nvarchar(100)"),
                        describeRow("row_key", "int", true, null, null)))
                .verify(validator.validate("SELECT student_id, last_name FROM reporting.students"));

        assertThat(result.ok()).isTrue();
        assertThat(result.failure()).isNull();
        assertThat(result.columns())
                .containsExactly(new ResultColumn("student_id", "bigint"), new ResultColumn("last_name", "nvarchar(100)"));
    }

    @Test
    void anEngineErrorRowIsRejected() {
        ShapeVerification result = verifierAnswering(List.of(describeRow(
                        null, null, false, 208, "Invalid object name 'reporting.nope'.")))
                .verify(validator.validate("SELECT * FROM reporting.nope"));

        assertThat(result.ok()).isFalse();
        assertThat(result.failure()).isEqualTo(ShapeFailure.ENGINE_ERROR);
        assertThat(result.reason()).contains("208").contains("Invalid object name");
    }

    @Test
    void anErrorOnAnyRowIsRejectedEvenAfterGoodColumns() {
        ShapeVerification result = verifierAnswering(List.of(
                        column("a", "int"), describeRow(null, null, false, 11_514, "dynamic SQL")))
                .verify(validator.validate("SELECT a FROM reporting.x"));

        assertThat(result.failure()).isEqualTo(ShapeFailure.ENGINE_ERROR);
    }

    @Test
    void noRowsMeansNoResultSet() {
        ShapeVerification result =
                verifierAnswering(List.of()).verify(validator.validate("SELECT a FROM reporting.x"));

        assertThat(result.ok()).isFalse();
        assertThat(result.failure()).isEqualTo(ShapeFailure.NO_RESULT_SET);
    }

    @Test
    void onlyHiddenColumnsMeansNoResultSet() {
        ShapeVerification result = verifierAnswering(List.of(describeRow("k", "int", true, null, null)))
                .verify(validator.validate("SELECT a FROM reporting.x"));

        assertThat(result.failure()).isEqualTo(ShapeFailure.NO_RESULT_SET);
    }

    @Test
    void aColumnCountTheParserDidNotPredictIsAParserDifferential() {
        ShapeVerification result = verifierAnswering(List.of(column("a", "int"), column("b", "int")))
                .verify(validator.validate("SELECT a FROM reporting.x"));

        assertThat(result.ok()).isFalse();
        assertThat(result.failure()).isEqualTo(ShapeFailure.PARSER_DIFFERENTIAL);
        assertThat(result.reason()).contains("1").contains("2");
    }

    @Test
    void aStarSelectListSkipsTheColumnCountCheck() {
        ShapeVerification result = verifierAnswering(List.of(column("a", "int"), column("b", "int")))
                .verify(validator.validate("SELECT * FROM reporting.x"));

        assertThat(result.ok()).isTrue();
        assertThat(result.columns()).hasSize(2);
    }

    @Test
    void anExecutorFailureIsRejectedNotThrown() {
        SqlEngineShapeVerifier verifier = new SqlEngineShapeVerifier(new FakeReportingQueryExecutor((sql, params) -> {
            throw new IllegalStateException("connection refused");
        }));

        ShapeVerification result = verifier.verify(validator.validate("SELECT a FROM reporting.x"));

        assertThat(result.ok()).isFalse();
        assertThat(result.failure()).isEqualTo(ShapeFailure.VERIFIER_UNAVAILABLE);
        assertThat(result.reason()).contains("connection refused");
    }

    @Test
    void sqlTheValidatorRejectedIsNeverSentToTheEngine() {
        FakeReportingQueryExecutor executor =
                new FakeReportingQueryExecutor((sql, params) -> describeResult(List.of(column("a", "int"))));

        assertThatThrownBy(() -> new SqlEngineShapeVerifier(executor).verify(validator.validate("DROP TABLE dbo.x")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(executor.calls).isEmpty();
    }

    @Test
    void isHiddenAndErrorNumberAcceptTheTypesJdbcDriversReturn() {
        Map<String, Object> row = describeRow("a", "int", false, null, null);
        row.put("is_hidden", 0);
        Map<String, Object> hidden = describeRow("k", "int", false, null, null);
        hidden.put("is_hidden", (short) 1);

        ShapeVerification result =
                verifierAnswering(List.of(row, hidden)).verify(validator.validate("SELECT a FROM reporting.x"));

        assertThat(result.ok()).isTrue();
        assertThat(result.columns()).containsExactly(new ResultColumn("a", "int"));
    }

    @Test
    void nullDescribeResultFailsClosedAsVerifierUnavailable() {
        SqlEngineShapeVerifier verifier = new SqlEngineShapeVerifier(new FakeReportingQueryExecutor((sql, params) -> null));

        ShapeVerification result = verifier.verify(validator.validate("SELECT a FROM reporting.x"));

        assertThat(result.ok()).isFalse();
        assertThat(result.failure()).isEqualTo(ShapeFailure.VERIFIER_UNAVAILABLE);
    }
}
