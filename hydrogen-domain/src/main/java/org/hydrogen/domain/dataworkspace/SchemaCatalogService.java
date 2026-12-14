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
            Map.entry("reporting_transportation.se4094_reconciliation_v", "Specialized transportation IEP/route reconciliation records."));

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
                        WHERE s.name IN (N'reporting', N'reporting_plans', N'reporting_health', N'reporting_transportation')
                        ORDER BY
                            CASE s.name
                                WHEN N'reporting' THEN 0
                                WHEN N'reporting_plans' THEN 1
                                WHEN N'reporting_health' THEN 2
                                ELSE 3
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
