package org.hydrogen.reporting.engine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/** An in-memory {@link ReportingQueryExecutor} that records every call and answers from a script. */
final class FakeReportingQueryExecutor implements ReportingQueryExecutor {

    record Call(String sql, List<Object> parameters) {}

    final List<Call> calls = new ArrayList<>();
    private final BiFunction<String, List<Object>, ReportingRows> answer;

    FakeReportingQueryExecutor(BiFunction<String, List<Object>, ReportingRows> answer) {
        this.answer = answer;
    }

    @Override
    public ReportingRows query(String sql, List<Object> parameters) {
        calls.add(new Call(sql, List.copyOf(parameters)));
        return answer.apply(sql, parameters);
    }

    /** One row of {@code sys.dm_exec_describe_first_result_set} output. */
    static Map<String, Object> describeRow(
            String name, String systemTypeName, boolean hidden, Integer errorNumber, String errorMessage) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", name);
        row.put("system_type_name", systemTypeName);
        row.put("is_hidden", hidden);
        row.put("error_number", errorNumber);
        row.put("error_message", errorMessage);
        return row;
    }

    static Map<String, Object> column(String name, String type) {
        return describeRow(name, type, false, null, null);
    }

    static ReportingRows describeResult(List<Map<String, Object>> rows) {
        return new ReportingRows(
                List.of("name", "system_type_name", "is_hidden", "error_number", "error_message"), rows);
    }
}
