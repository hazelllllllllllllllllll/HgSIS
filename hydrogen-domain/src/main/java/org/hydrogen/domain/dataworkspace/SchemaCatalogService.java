package org.hydrogen.domain.dataworkspace;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Introspects ONLY the safe reporting views ({@code reporting.*} and {@code reporting_plans.*}) and their
 * columns for the Data Workspace left-pane schema browser.
 *
 * <p>Never exposes {@code dbo.*}, {@code sis_internal.*}, or {@code restricted.*} views or base tables.
 */
public class SchemaCatalogService {

    private static final Map<String, String> VIEW_DESCRIPTIONS = Map.ofEntries(
            Map.entry("reporting.students_v", "Students in your role scope with SIS ID, state ID, school, grade, and status."),
            Map.entry("reporting.sections_v", "Active course sections in your scope with course code, period, room, and seats."),
            Map.entry("reporting.student_schedules_v", "Student section enrollments scoped to your school or classes."),
            Map.entry("reporting.attendance_records_v", "Period-level attendance marks with code, category, and minutes."),
            Map.entry("reporting.daily_attendances_v", "Home-school daily attendance rollups, ratios, and clerk overrides."),
            Map.entry("reporting.term_marks_v", "Grading-period term marks with letter grade, percentage, and credits."),
            Map.entry("reporting.transcript_entries_v", "Transcript history entries for staff holding transcript data permission."),
            Map.entry("reporting.gpa_summary_v", "Exact decimal unweighted and weighted GPA summaries per student."),
            Map.entry("reporting.student_custom_fields_v", "Active district-defined custom field values for scoped students."),
            Map.entry("reporting_plans.active_plans_v", "Active IEP and 504 plan metadata and counts (no clinical notes)."),
            Map.entry("reporting_plans.accommodations_v", "Active classroom accommodations scoped to authorized staff."),
            Map.entry("reporting_health.safety_alerts_v", "Active Tier-1 student health safety alerts scoped to home or host schools."),
            Map.entry("reporting_health.mcir_compliance_v", "School-level MCIR immunization compliance statuses (no clinical notes)."),
            Map.entry("reporting_health.screenings_v", "Kindergarten Vision, Hearing, and KOHA screening completion records."),
            Map.entry("reporting_transportation.routes_v", "Active bus routes, vehicles, and assigned staff in your scope."),
            Map.entry("reporting_transportation.student_assignments_v", "Effective-dated AM/PM student bus route and stop assignments."),
            Map.entry("reporting_transportation.daily_dismissal_v", "Daily dismissal modes, bus runs, and parent pickup clearances."),
            Map.entry("reporting_transportation.count_week_se4159_v", "Michigan SE-4159 October Count Week ridership totals."),
            Map.entry("reporting_transportation.se4094_reconciliation_v", "Specialized transportation IEP/route reconciliation records."),
            Map.entry("reporting_cafeteria.accounts_v", "Operational student, staff, and guest meal account balances and restrictions (no eligibility status)."),
            Map.entry("reporting_cafeteria.pos_safety_v", "Active cafeteria food-allergy alerts and dietary notes for serving-line safety."),
            Map.entry("reporting_cafeteria.classroom_counts_v", "Daily morning classroom lunch counts grouped by school, section, and option."),
            Map.entry("reporting_cafeteria.ledger_transactions_v", "Append-only operational double-entry meal ledger transactions."),
            Map.entry("reporting_cafeteria.shift_closeouts_v", "Cashier shift drawer expected vs counted totals and variances."),
            Map.entry("reporting_cafeteria.monthly_claims_v", "Aggregate monthly USDA and state meal claims by school."),
            Map.entry("reporting_cafeteria.edit_checks_v", "Daily reimbursable meal counts cross-checked against present attendance counts."),
            Map.entry("reporting_cafeteria.cep_summary_v", "Aggregate school CEP Identified Student Percentages (ISP x 1.6) with small-cell suppression."),
            Map.entry("reporting_fees.student_balances_v", "Student fee account balances and overdue totals in your school scope."),
            Map.entry("reporting_fees.obligations_v", "Itemized student fee obligations, funds, payments, and open balances."),
            Map.entry("reporting_fees.ledger_transactions_v", "Append-only student fee ledger history with neutral adjustment labels."),
            Map.entry("reporting_fees.athletic_clearance_v", "Stigma-free Cleared or Pending athletic fee clearance roster (zero dollar or waiver columns)."),
            Map.entry("reporting_fees.cash_drawers_v", "Cash drawer closeout reconciliations and variance tracking."),
            Map.entry("reporting_fees.gl_journal_summary_v", "PII-free Michigan MPSAM Fund 11 and Fund 29 General Ledger summary."),
            Map.entry("reporting_counseling.caseload_assignments_v", "Resolved counselor caseload assignments by school, grade, and rule/override."),
            Map.entry("reporting_counseling.edp_status_v", "Grade 7-12 Educational Development Plan (EDP) completion and annual review status."),
            Map.entry("reporting_counseling.mtss_plans_v", "Active Tier 2-3 MTSS and Read by Grade Three IRIP intervention plans."),
            Map.entry("reporting_counseling.mtss_progress_v", "MTSS/IRIP progress-monitoring probe results and goal targets."),
            Map.entry("reporting_counseling.ews_risk_v", "Explainable ABC Early Warning System risk tiers and component flags."),
            Map.entry("reporting_counseling.postsecondary_milestones_v", "Postsecondary, FAFSA, and scholarship tracking milestones."),
            Map.entry("reporting_counseling.support_referrals_v", "504 and IEP support referral handoffs and review status."),
            Map.entry("reporting_assets.inventory_v", "Fleet catalog with asset tags, serials, models, states, and MDM telemetry (no student PII)."),
            Map.entry("reporting_assets.assignments_v", "Active and historical device and equipment assignments with minimal student identity."),
            Map.entry("reporting_assets.custody_events_v", "Read-only projection of append-only asset chain-of-custody events."),
            Map.entry("reporting_assets.repair_tickets_v", "Asset repair queue with SLA open days, swap loaners, and billing status."),
            Map.entry("reporting_assets.withdrawal_clearance_v", "Withdrawn and transferred students holding unreturned equipment."),
            Map.entry("reporting_assets.fleet_summary_v", "PII-free grouped fleet counts by school, category, and lifecycle state."),
            Map.entry("reporting_integrations.connections_v", "External service integration posture, health latency, and open attention counts (zero secrets or PII)."),
            Map.entry("reporting_integrations.daily_sync_summary_v", "Daily aggregate integration sync and delivery run counts by service."));

    private static final int SAMPLE_COLUMN_LIMIT = 6;

    public List<CatalogView> listViews(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);

        List<ColumnRow> rows = jdbc.sql("""
                        SELECT
                            s.name AS schema_name,
                            v.name AS view_name,
                            c.name AS column_name,
                            t.name AS type_name,
                            c.max_length,
                            c.precision,
                            c.scale,
                            c.is_nullable
                        FROM sys.views AS v
                        JOIN sys.schemas AS s ON s.schema_id = v.schema_id
                        JOIN sys.columns AS c ON c.object_id = v.object_id
                        JOIN sys.types AS t ON t.user_type_id = c.user_type_id
                        WHERE s.name IN (
                            N'reporting', N'reporting_plans', N'reporting_health', N'reporting_transportation',
                            N'reporting_cafeteria', N'reporting_fees', N'reporting_counseling', N'reporting_assets',
                            N'reporting_integrations'
                        )
                        ORDER BY
                            CASE s.name
                                WHEN N'reporting' THEN 0
                                WHEN N'reporting_plans' THEN 1
                                WHEN N'reporting_health' THEN 2
                                WHEN N'reporting_transportation' THEN 3
                                WHEN N'reporting_cafeteria' THEN 4
                                WHEN N'reporting_fees' THEN 5
                                WHEN N'reporting_counseling' THEN 6
                                WHEN N'reporting_assets' THEN 7
                                ELSE 8
                            END,
                            v.name,
                            c.column_id""")
                .query((rs, rowNum) -> new ColumnRow(
                        rs.getString("schema_name"),
                        rs.getString("view_name"),
                        rs.getString("column_name"),
                        formatType(
                                rs.getString("type_name"),
                                rs.getInt("max_length"),
                                rs.getInt("precision"),
                                rs.getInt("scale")),
                        rs.getBoolean("is_nullable")))
                .list();

        Map<String, ViewAcc> grouped = new LinkedHashMap<>();
        for (ColumnRow row : rows) {
            String qualified = row.schemaName() + "." + row.viewName();
            ViewAcc acc = grouped.computeIfAbsent(
                    qualified, k -> new ViewAcc(row.schemaName(), row.viewName(), qualified));
            acc.columns.add(new CatalogColumn(row.columnName(), row.formattedType(), row.nullable()));
        }

        List<CatalogView> views = new ArrayList<>(grouped.size());
        for (ViewAcc acc : grouped.values()) {
            String desc = VIEW_DESCRIPTIONS.getOrDefault(
                    acc.qualifiedName.toLowerCase(Locale.ROOT),
                    "Scoped reporting view in " + acc.schemaName + ".");
            String sample = buildSampleSql(acc.qualifiedName, acc.columns);
            views.add(new CatalogView(acc.schemaName, acc.viewName, acc.qualifiedName, desc, sample, acc.columns));
        }
        return List.copyOf(views);
    }

    private static String buildSampleSql(String qualifiedName, List<CatalogColumn> columns) {
        String selectCols = columns.stream()
                .limit(SAMPLE_COLUMN_LIMIT)
                .map(CatalogColumn::name)
                .collect(Collectors.joining(", "));
        if (selectCols.isEmpty()) {
            selectCols = "*";
        }
        return "SELECT TOP 25 " + selectCols + "\nFROM " + qualifiedName;
    }

    static String formatType(String typeName, int maxLength, int precision, int scale) {
        if (typeName == null) {
            return "unknown";
        }
        String lower = typeName.toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "nvarchar", "nchar" -> maxLength < 0 ? lower + "(max)" : lower + "(" + (maxLength / 2) + ")";
            case "varchar", "char", "varbinary", "binary" ->
                maxLength < 0 ? lower + "(max)" : lower + "(" + maxLength + ")";
            case "decimal", "numeric" -> lower + "(" + precision + "," + scale + ")";
            case "datetime2", "datetimeoffset", "time" -> lower + "(" + scale + ")";
            default -> lower;
        };
    }

    private record ColumnRow(
            String schemaName, String viewName, String columnName, String formattedType, boolean nullable) {}

    private static final class ViewAcc {
        final String schemaName;
        final String viewName;
        final String qualifiedName;
        final List<CatalogColumn> columns = new ArrayList<>();

        ViewAcc(String schemaName, String viewName, String qualifiedName) {
            this.schemaName = schemaName;
            this.viewName = viewName;
            this.qualifiedName = qualifiedName;
        }
    }
}
