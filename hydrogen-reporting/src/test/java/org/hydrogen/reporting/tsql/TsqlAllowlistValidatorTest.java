package org.hydrogen.reporting.tsql;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.OptionalInt;
import org.junit.jupiter.api.Test;

/**
 * The validator's Java API. Breadth (every attack class) lives in the language-agnostic vectors that
 * {@link TsqlValidatorVectorsTest} runs; these tests pin what the vectors cannot express.
 */
class TsqlAllowlistValidatorTest {

    private final TsqlAllowlistValidator validator = new TsqlAllowlistValidator();

    @Test
    void acceptsATwoPartReportingViewAndReportsItNormalized() {
        ValidationResult result = validator.validate("SELECT COUNT(*) FROM [Reporting].[Students_V];");

        assertThat(result.valid()).isTrue();
        assertThat(result.errorCode()).isNull();
        assertThat(result.referencedViews()).containsExactly("reporting.students_v");
        assertThat(result.sql()).isEqualTo("SELECT COUNT(*) FROM [Reporting].[Students_V]");
    }

    @Test
    void stripsOnlyTheTrailingSemicolonAndKeepsComments() {
        ValidationResult result =
                validator.validate("-- Count Day\nSELECT student_id FROM reporting.students_v; -- end");

        assertThat(result.valid()).isTrue();
        assertThat(result.sql()).isEqualTo("-- Count Day\nSELECT student_id FROM reporting.students_v -- end");
    }

    @Test
    void keepsSemicolonsInsideStringsAndComments() {
        ValidationResult result = validator.validate("SELECT ';' AS semi FROM reporting.schools_v -- keep ; here");

        assertThat(result.valid()).isTrue();
        assertThat(result.sql()).isEqualTo("SELECT ';' AS semi FROM reporting.schools_v -- keep ; here");
    }

    @Test
    void listsEachViewOnceInFirstSeenOrder() {
        ValidationResult result = validator.validate(
                "SELECT a.student_id FROM reporting.students_v a "
                        + "JOIN reporting.enrollments_v e ON e.student_id = a.student_id "
                        + "JOIN reporting.students_v b ON a.student_id = b.student_id");

        assertThat(result.referencedViews()).containsExactly("reporting.students_v", "reporting.enrollments_v");
    }

    @Test
    void countsTheProjectedColumnsWhenTheSelectListHasNoStar() {
        assertThat(validator.validate("SELECT a, b AS c, d = 1 + 2 FROM reporting.x_v").projectedColumnCount())
                .isEqualTo(OptionalInt.of(3));
        assertThat(validator.validate("SELECT * FROM reporting.x_v").projectedColumnCount())
                .isEqualTo(OptionalInt.empty());
        assertThat(validator.validate("SELECT t.*, 1 AS n FROM reporting.x_v t").projectedColumnCount())
                .isEqualTo(OptionalInt.empty());
    }

    @Test
    void restrictedViewsNeedThePolicyToAllowThem() {
        String sql = "SELECT * FROM restricted.special_ed_plans_v";

        ValidationResult denied = validator.validate(sql);
        assertThat(denied.valid()).isFalse();
        assertThat(denied.errorCode()).isEqualTo(ErrorCode.RESTRICTED_SCHEMA_DENIED);

        ValidationResult allowed = validator.validate(sql, ValidationPolicy.allowingRestricted());
        assertThat(allowed.valid()).isTrue();
        assertThat(allowed.referencedViews()).containsExactly("restricted.special_ed_plans_v");
    }

    @Test
    void everyRejectionCarriesACodeAndAHumanReason() {
        ValidationResult result = validator.validate("SELECT * FROM otherdb.reporting.students_v");

        assertThat(result.valid()).isFalse();
        assertThat(result.errorCode()).isEqualTo(ErrorCode.CROSS_DATABASE_REFERENCE);
        assertThat(result.reason()).contains("otherdb.reporting.students_v");
        assertThat(result.referencedViews()).isEmpty();
        assertThat(result.sql()).isNull();
    }

    @Test
    void nullInputIsAnEmptyQuery() {
        assertThat(validator.validate(null).errorCode()).isEqualTo(ErrorCode.EMPTY_QUERY);
    }

    @Test
    void longOperatorChainsAreDecidedWithoutThrowing() {
        for (String sql : new String[] {
            "SELECT " + "1 + ".repeat(20_000) + "1",
            "SELECT 1 AS x FROM reporting.x_v WHERE " + "NOT ".repeat(20_000) + "1 = 1",
            "SELECT 1 AS x FROM reporting.x_v WHERE " + "a = 1 OR ".repeat(9_000) + "a = 2",
        }) {
            ValidationResult result = validator.validate(sql);
            assertThat(result.valid() || result.errorCode() == ErrorCode.QUERY_TOO_COMPLEX)
                    .as("%s...: %s", sql.substring(0, 40), result.reason())
                    .isTrue();
        }
    }

    @Test
    void theDeepestAllowedNestingParsesQuicklyOnASmallStack() throws Exception {
        int depth = TsqlAllowlistValidator.MAX_NESTING;
        String sql = "SELECT " + "(".repeat(depth) + "1" + ")".repeat(depth) + " AS n FROM reporting.x_v WHERE "
                + "(".repeat(depth) + "a = 1" + ")".repeat(depth);
        ValidationResult[] result = new ValidationResult[1];
        Thread small = new Thread(null, () -> result[0] = validator.validate(sql), "small-stack", 512 * 1024);

        long started = System.nanoTime();
        small.start();
        small.join(10_000);

        assertThat(small.isAlive()).as("still parsing after 10 s").isFalse();
        assertThat(result[0].valid()).as("%s", result[0].reason()).isTrue();
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(5_000);
    }

    @Test
    void anOverlongQueryIsRejected() {
        String sql = "SELECT 1 AS x" + " ".repeat(TsqlAllowlistValidator.MAX_SQL_LENGTH);

        assertThat(validator.validate(sql).errorCode()).isEqualTo(ErrorCode.QUERY_TOO_COMPLEX);
    }

    @Test
    void aVeryDeeplyNestedQueryIsRejectedNotAStackOverflow() {
        String sql = "SELECT " + "(".repeat(5_000) + "1" + ")".repeat(5_000);

        ValidationResult result = validator.validate(sql);

        assertThat(result.valid()).isFalse();
        assertThat(result.errorCode()).isEqualTo(ErrorCode.QUERY_TOO_COMPLEX);
    }

    @Test
    void dosPayloadsRejectInMilliseconds() {
        String unclosedComments = "SELECT 1 " + "/*".repeat(20_000);
        String deepComments = "/*".repeat(5_000) + "*/".repeat(5_000) + " SELECT 1";
        String deepCase = "SELECT " + "CASE WHEN 1=1 THEN ".repeat(1_000) + "1" + " END".repeat(1_000);
        String unaryChain = "SELECT " + "+".repeat(20_000) + "1";

        long start = System.nanoTime();
        assertThat(validator.validate(unclosedComments).errorCode()).isEqualTo(ErrorCode.QUERY_TOO_COMPLEX);
        assertThat(validator.validate(deepComments).errorCode()).isEqualTo(ErrorCode.QUERY_TOO_COMPLEX);
        assertThat(validator.validate(deepCase).errorCode()).isEqualTo(ErrorCode.QUERY_TOO_COMPLEX);
        assertThat(validator.validate(unaryChain).errorCode()).isEqualTo(ErrorCode.QUERY_TOO_COMPLEX);
        assertThat(validator.validate("SELECT 1 /* unclosed").errorCode()).isEqualTo(ErrorCode.SYNTAX_ERROR);
        assertThat(validator.validate("SELECT 1) FROM reporting.students").errorCode()).isEqualTo(ErrorCode.SYNTAX_ERROR);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(elapsedMs).as("all DoS vectors combined must reject quickly").isLessThan(1_000);
    }
}
