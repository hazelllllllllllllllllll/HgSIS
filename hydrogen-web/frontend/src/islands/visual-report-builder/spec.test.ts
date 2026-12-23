import { describe, expect, it } from "vitest";
import {
  addAggregate,
  addFilter,
  addSort,
  changeView,
  computeSortFields,
  createInitialSpec,
  filterCatalogViews,
  moveColumn,
  removeAggregate,
  removeFilter,
  removeSort,
  setLimit,
  toggleColumn,
  toggleGroupBy,
  updateAggregate,
  updateFilter,
  updateSort,
} from "./spec";
import type { CatalogView } from "./types";

const SAMPLE_CATALOG: CatalogView[] = [
  {
    qualifiedName: "reporting.students_v",
    description: "Active and historical student roster",
    columns: [
      { name: "sis_id", dataType: "nvarchar" },
      { name: "last_name", dataType: "nvarchar" },
      { name: "first_name", dataType: "nvarchar" },
      { name: "grade_level", dataType: "nvarchar" },
      { name: "school_name", dataType: "nvarchar" },
    ],
  },
  {
    qualifiedName: "reporting.attendance_daily_v",
    description: "Daily attendance rollups",
    columns: [
      { name: "attendance_date", dataType: "date" },
      { name: "status", dataType: "nvarchar" },
      { name: "school_name", dataType: "nvarchar" },
    ],
  },
];

describe("Visual Report Builder query spec reducer", () => {
  it("normalizes initial spec and falls back safely to first catalog view and limit 50", () => {
    const spec = createInitialSpec(SAMPLE_CATALOG, {
      view: "reporting.nonexistent_v",
      columns: ["sis_id", "grade_level"],
      limit: 9999,
    });
    expect(spec.view).toBe("reporting.students_v");
    expect(spec.columns).toEqual(["sis_id", "grade_level"]);
    expect(spec.limit).toBe(50);
  });

  it("resets filters, groupBy, aggregates, and sorts when switching views while picking first 4 columns", () => {
    let spec = createInitialSpec(SAMPLE_CATALOG, {
      view: "reporting.students_v",
      columns: ["sis_id"],
      limit: 120,
    });
    spec = addFilter(spec, "sis_id");
    spec = addAggregate(spec);
    spec = addSort(spec, "sis_id");

    const switched = changeView(spec, SAMPLE_CATALOG, "reporting.attendance_daily_v");
    expect(switched.view).toBe("reporting.attendance_daily_v");
    expect(switched.columns).toEqual(["attendance_date", "status", "school_name"]);
    expect(switched.filters).toEqual([]);
    expect(switched.aggregates).toEqual([]);
    expect(switched.orderBy).toEqual([]);
    expect(switched.limit).toBe(120);
  });

  it("toggles columns, reorders pills, and removes dropped columns from groupBy", () => {
    let spec = createInitialSpec(SAMPLE_CATALOG, {
      view: "reporting.students_v",
      columns: ["sis_id", "grade_level", "school_name"],
      groupBy: ["grade_level"],
    });

    spec = moveColumn(spec, 2, -1);
    expect(spec.columns).toEqual(["sis_id", "school_name", "grade_level"]);

    spec = toggleColumn(spec, "grade_level", false);
    expect(spec.columns).toEqual(["sis_id", "school_name"]);
    expect(spec.groupBy).toEqual([]);

    spec = toggleGroupBy(spec, "first_name", true);
    expect(spec.columns).toContain("first_name");
    expect(spec.groupBy).toEqual(["first_name"]);
  });

  it("parses IN filters into trimmed non-empty value lists and clears values for scalar operators", () => {
    let spec = createInitialSpec(SAMPLE_CATALOG, { view: "reporting.students_v" });
    spec = addFilter(spec, "grade_level");
    spec = updateFilter(spec, 0, { operator: "IN", rawValue: "09, 10, , 11 " });
    expect(spec.filters[0]).toEqual({
      column: "grade_level",
      operator: "IN",
      value: "09, 10, , 11 ",
      values: ["09", "10", "11"],
    });

    spec = updateFilter(spec, 0, { operator: "=", rawValue: "10" });
    expect(spec.filters[0].values).toEqual([]);
    expect(spec.filters[0].value).toBe("10");

    spec = removeFilter(spec, 0);
    expect(spec.filters).toEqual([]);
  });

  it("derives aggregate aliases for sort fields and clamps limits strictly to 1..500", () => {
    let spec = createInitialSpec(SAMPLE_CATALOG, { view: "reporting.students_v" });
    spec = addAggregate(spec);
    spec = updateAggregate(spec, 0, { function: "COUNT", column: "*", alias: "" });
    spec = addAggregate(spec);
    spec = updateAggregate(spec, 1, { function: "AVG", column: "grade_level", alias: "avg_grade" });

    const sortFields = computeSortFields(["sis_id", "grade_level"], spec.aggregates);
    expect(sortFields).toEqual(["sis_id", "grade_level", "count_all", "avg_grade"]);

    spec = addSort(spec, "avg_grade");
    spec = updateSort(spec, 0, { direction: "DESC" });
    expect(spec.orderBy).toEqual([{ field: "avg_grade", direction: "DESC" }]);

    spec = removeSort(spec, 0);
    spec = removeAggregate(spec, 0);
    expect(spec.orderBy).toEqual([]);
    expect(spec.aggregates).toHaveLength(1);

    expect(setLimit(spec, 250).limit).toBe(250);
    expect(setLimit(spec, 0).limit).toBe(50);
    expect(setLimit(spec, 501).limit).toBe(50);
  });

  it("always keeps the active view visible when filtering views by search term", () => {
    const filtered = filterCatalogViews(SAMPLE_CATALOG, "attendance", "reporting.students_v");
    expect(filtered.map((v) => v.qualifiedName)).toEqual([
      "reporting.students_v",
      "reporting.attendance_daily_v",
    ]);
  });
});
