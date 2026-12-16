package org.hydrogen.reporting.tsql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link ValidationPolicy#AI_ASSISTANT}, verifying that Ask AI queries may read
 * strictly {@code reporting.*} views and are rejected for health, plans, counseling, restricted,
 * and other specialized reporting schemas.
 */
class AiAssistantValidationPolicyTest {

    private final TsqlAllowlistValidator validator = new TsqlAllowlistValidator();

    @Test
    void allowsCoreReportingViewsAndCtes() {
        ValidationResult simple = validator.validate(
                "SELECT id, sis_id, grade_level FROM reporting.students_v",
                ValidationPolicy.AI_ASSISTANT);
        assertThat(simple.valid()).isTrue();
        assertThat(simple.errorCode()).isNull();
        assertThat(simple.referencedViews()).containsExactly("reporting.students_v");

        ValidationResult bracketed = validator.validate(
                "WITH active_students AS (SELECT id, school_id FROM [Reporting].[Students_V]) "
                        + "SELECT school_id, COUNT(*) AS n FROM active_students GROUP BY school_id",
                ValidationPolicy.AI_ASSISTANT);
        assertThat(bracketed.valid()).isTrue();
        assertThat(bracketed.referencedViews()).containsExactly("reporting.students_v");
    }

    @Test
    void rejectsHealthPlansCounselingAndOtherSpecializedSchemas() {
        List<String> disallowedViews = List.of(
                "reporting_health.clinic_visits_v",
                "reporting_health.mar_administrations_v",
                "reporting_health.safety_alerts_v",
                "reporting_health.mcir_compliance_v",
                "reporting_plans.active_plans_v",
                "reporting_plans.accommodations_v",
                "reporting_counseling.caseload_assignments_v",
                "reporting_counseling.edp_status_v",
                "reporting_counseling.mtss_plans_v",
                "reporting_counseling.ews_risk_v",
                "reporting_counseling.support_referrals_v",
                "reporting_transportation.routes_v",
                "reporting_cafeteria.daily_counts_v",
                "reporting_fees.balances_v",
                "reporting_assets.assignments_v",
                "reporting_integrations.sync_runs_v",
                "dbo.students");

        for (String view : disallowedViews) {
            ValidationResult result = validator.validate(
                    "SELECT * FROM " + view,
                    ValidationPolicy.AI_ASSISTANT);
            assertThat(result.valid())
                    .as("AI_ASSISTANT must reject %s", view)
                    .isFalse();
            assertThat(result.errorCode())
                    .as("ErrorCode for %s", view)
                    .isEqualTo(ErrorCode.SCHEMA_NOT_ALLOWED);
        }
    }

    @Test
    void rejectsJoinOrSubqueryCrossingIntoDisallowedSchema() {
        ValidationResult joinAttempt = validator.validate(
                "SELECT s.sis_id, v.chief_complaint_code "
                        + "FROM reporting.students_v AS s "
                        + "JOIN reporting_health.clinic_visits_v AS v ON v.student_id = s.id",
                ValidationPolicy.AI_ASSISTANT);
        assertThat(joinAttempt.valid()).isFalse();
        assertThat(joinAttempt.errorCode()).isEqualTo(ErrorCode.SCHEMA_NOT_ALLOWED);

        ValidationResult subqueryAttempt = validator.validate(
                "SELECT s.sis_id FROM reporting.students_v AS s "
                        + "WHERE EXISTS (SELECT 1 FROM reporting_plans.active_plans_v AS p WHERE p.student_id = s.id)",
                ValidationPolicy.AI_ASSISTANT);
        assertThat(subqueryAttempt.valid()).isFalse();
        assertThat(subqueryAttempt.errorCode()).isEqualTo(ErrorCode.SCHEMA_NOT_ALLOWED);
    }

    @Test
    void rejectsRestrictedViewsAndRejectsConflictingPolicyFlags() {
        ValidationResult restricted = validator.validate(
                "SELECT * FROM restricted.plan_details_v",
                ValidationPolicy.AI_ASSISTANT);
        assertThat(restricted.valid()).isFalse();
        assertThat(restricted.errorCode()).isEqualTo(ErrorCode.RESTRICTED_SCHEMA_DENIED);

        assertThatThrownBy(() -> new ValidationPolicy(true, true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void defaultPolicyContinuesToAllowNonRestrictedSpecializedSchemas() {
        assertThat(validator.validate("SELECT * FROM reporting_health.clinic_visits_v", ValidationPolicy.DEFAULT).valid())
                .isTrue();
        assertThat(validator.validate("SELECT * FROM reporting_plans.active_plans_v", ValidationPolicy.DEFAULT).valid())
                .isTrue();
        assertThat(validator.validate("SELECT * FROM reporting_counseling.edp_status_v", ValidationPolicy.DEFAULT).valid())
                .isTrue();
    }
}
