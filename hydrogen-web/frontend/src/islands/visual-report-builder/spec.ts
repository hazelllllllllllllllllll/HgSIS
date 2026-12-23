import {
  AGGREGATE_FUNCTIONS,
  FILTER_OPERATORS,
  type AggregateFunction,
  type AggregateSpec,
  type BuilderQuerySpec,
  type CatalogView,
  type FilterOperator,
  type FilterSpec,
  type SortDirection,
  type SortSpec,
} from "./types";

const DEFAULT_VIEW = "reporting.students_v";
export const MIN_LIMIT = 1;
export const MAX_LIMIT = 500;
export const DEFAULT_LIMIT = 50;

export function safeJsonParse<T>(raw: string | null | undefined, fallback: T): T {
  if (!raw || !raw.trim()) {
    return fallback;
  }
  try {
    const parsed = JSON.parse(raw) as T;
    return parsed !== null && parsed !== undefined ? parsed : fallback;
  } catch {
    return fallback;
  }
}

function normalizeOperator(raw: unknown): FilterOperator {
  const s = String(raw ?? "=");
  return (FILTER_OPERATORS as readonly string[]).includes(s) ? (s as FilterOperator) : "=";
}

function normalizeAggFn(raw: unknown): AggregateFunction {
  const s = String(raw ?? "COUNT");
  return (AGGREGATE_FUNCTIONS as readonly string[]).includes(s) ? (s as AggregateFunction) : "COUNT";
}

function normalizeSortDirection(raw: unknown): SortDirection {
  return raw === "DESC" ? "DESC" : "ASC";
}

export function normalizeFilter(raw: Partial<FilterSpec> | null | undefined): FilterSpec {
  return {
    column: raw?.column ? String(raw.column) : "",
    operator: normalizeOperator(raw?.operator),
    value: raw?.value ? String(raw.value) : "",
    values: Array.isArray(raw?.values) ? raw.values.map(String) : [],
  };
}

export function normalizeAggregate(raw: Partial<AggregateSpec> | null | undefined): AggregateSpec {
  return {
    function: normalizeAggFn(raw?.function),
    column: raw?.column ? String(raw.column) : "*",
    alias: raw?.alias ? String(raw.alias) : "",
  };
}

export function normalizeSort(raw: Partial<SortSpec> | null | undefined): SortSpec {
  return {
    field: raw?.field ? String(raw.field) : "",
    direction: normalizeSortDirection(raw?.direction),
  };
}

export function createInitialSpec(
  catalog: readonly CatalogView[],
  initialRaw: Partial<BuilderQuerySpec> | null | undefined
): BuilderQuerySpec {
  const viewNames = new Set(catalog.map((v) => v.qualifiedName));
  const defaultView = catalog.length > 0 ? catalog[0].qualifiedName : DEFAULT_VIEW;
  const view =
    initialRaw?.view && viewNames.has(initialRaw.view) ? initialRaw.view : defaultView;
  const limit =
    typeof initialRaw?.limit === "number" &&
    Number.isFinite(initialRaw.limit) &&
    initialRaw.limit >= MIN_LIMIT &&
    initialRaw.limit <= MAX_LIMIT
      ? Math.trunc(initialRaw.limit)
      : DEFAULT_LIMIT;

  return {
    view,
    columns: Array.isArray(initialRaw?.columns) ? initialRaw.columns.map(String) : [],
    filters: Array.isArray(initialRaw?.filters) ? initialRaw.filters.map(normalizeFilter) : [],
    groupBy: Array.isArray(initialRaw?.groupBy) ? initialRaw.groupBy.map(String) : [],
    aggregates: Array.isArray(initialRaw?.aggregates)
      ? initialRaw.aggregates.map(normalizeAggregate)
      : [],
    orderBy: Array.isArray(initialRaw?.orderBy) ? initialRaw.orderBy.map(normalizeSort) : [],
    limit,
  };
}

export function findCatalogView(
  catalog: readonly CatalogView[],
  viewName: string
): CatalogView {
  return (
    catalog.find((v) => v.qualifiedName === viewName) ?? {
      qualifiedName: viewName,
      description: "",
      columns: [],
    }
  );
}

export function filterCatalogViews(
  catalog: readonly CatalogView[],
  searchTerm: string,
  activeView: string
): CatalogView[] {
  const q = searchTerm.trim().toLowerCase();
  if (!q) {
    return [...catalog];
  }
  return catalog.filter((v) => {
    const hay = `${v.qualifiedName} ${v.description ?? ""}`.toLowerCase();
    return hay.includes(q) || v.qualifiedName === activeView;
  });
}

export function changeView(
  spec: BuilderQuerySpec,
  catalog: readonly CatalogView[],
  nextView: string
): BuilderQuerySpec {
  const viewObj = findCatalogView(catalog, nextView);
  return {
    view: nextView,
    columns: viewObj.columns.slice(0, 4).map((c) => c.name),
    filters: [],
    groupBy: [],
    aggregates: [],
    orderBy: [],
    limit: spec.limit,
  };
}

export function toggleColumn(
  spec: BuilderQuerySpec,
  colName: string,
  enabled: boolean
): BuilderQuerySpec {
  const exists = spec.columns.includes(colName);
  if (enabled && !exists) {
    return { ...spec, columns: [...spec.columns, colName] };
  }
  if (!enabled && exists) {
    return {
      ...spec,
      columns: spec.columns.filter((c) => c !== colName),
      groupBy: spec.groupBy.filter((g) => g !== colName),
    };
  }
  return spec;
}

export function moveColumn(
  spec: BuilderQuerySpec,
  index: number,
  delta: -1 | 1
): BuilderQuerySpec {
  const target = index + delta;
  if (index < 0 || index >= spec.columns.length || target < 0 || target >= spec.columns.length) {
    return spec;
  }
  const next = [...spec.columns];
  const [moved] = next.splice(index, 1);
  next.splice(target, 0, moved);
  return { ...spec, columns: next };
}

export function addFilter(spec: BuilderQuerySpec, defaultColumn: string): BuilderQuerySpec {
  if (!defaultColumn) {
    return spec;
  }
  return {
    ...spec,
    filters: [...spec.filters, { column: defaultColumn, operator: "=", value: "", values: [] }],
  };
}

export function updateFilter(
  spec: BuilderQuerySpec,
  index: number,
  patch: { column?: string; operator?: FilterOperator; rawValue?: string }
): BuilderQuerySpec {
  if (index < 0 || index >= spec.filters.length) {
    return spec;
  }
  const current = spec.filters[index];
  const nextOp = patch.operator ?? current.operator;
  const nextColumn = patch.column ?? current.column;
  const rawVal =
    patch.rawValue !== undefined
      ? patch.rawValue
      : nextOp === "IN" && current.values.length > 0
        ? current.values.join(", ")
        : current.value;

  const updated: FilterSpec =
    nextOp === "IN"
      ? {
          column: nextColumn,
          operator: nextOp,
          value: rawVal,
          values: rawVal
            .split(",")
            .map((p) => p.trim())
            .filter((p) => p.length > 0),
        }
      : {
          column: nextColumn,
          operator: nextOp,
          value: rawVal,
          values: [],
        };

  const filters = spec.filters.map((f, i) => (i === index ? updated : f));
  return { ...spec, filters };
}

export function removeFilter(spec: BuilderQuerySpec, index: number): BuilderQuerySpec {
  return { ...spec, filters: spec.filters.filter((_, i) => i !== index) };
}

export function toggleGroupBy(
  spec: BuilderQuerySpec,
  colName: string,
  enabled: boolean
): BuilderQuerySpec {
  const inGroup = spec.groupBy.includes(colName);
  if (enabled && !inGroup) {
    const columns = spec.columns.includes(colName) ? spec.columns : [...spec.columns, colName];
    return { ...spec, columns, groupBy: [...spec.groupBy, colName] };
  }
  if (!enabled && inGroup) {
    return { ...spec, groupBy: spec.groupBy.filter((g) => g !== colName) };
  }
  return spec;
}

export function addAggregate(spec: BuilderQuerySpec): BuilderQuerySpec {
  return {
    ...spec,
    aggregates: [...spec.aggregates, { function: "COUNT", column: "*", alias: "row_count" }],
  };
}

export function updateAggregate(
  spec: BuilderQuerySpec,
  index: number,
  patch: Partial<AggregateSpec>
): BuilderQuerySpec {
  if (index < 0 || index >= spec.aggregates.length) {
    return spec;
  }
  const aggregates = spec.aggregates.map((agg, i) =>
    i === index ? { ...agg, ...patch } : agg
  );
  return { ...spec, aggregates };
}

export function removeAggregate(spec: BuilderQuerySpec, index: number): BuilderQuerySpec {
  return { ...spec, aggregates: spec.aggregates.filter((_, i) => i !== index) };
}

export function computeSortFields(
  columnNames: readonly string[],
  aggregates: readonly AggregateSpec[]
): string[] {
  const fields = [...columnNames];
  for (const agg of aggregates) {
    const trimmedAlias = agg.alias.trim();
    const alias = trimmedAlias
      ? trimmedAlias
      : agg.column === "*" || !agg.column
        ? "count_all"
        : `${agg.function.toLowerCase()}_${agg.column}`;
    if (!fields.includes(alias)) {
      fields.push(alias);
    }
  }
  return fields;
}

export function addSort(spec: BuilderQuerySpec, defaultField: string): BuilderQuerySpec {
  if (!defaultField) {
    return spec;
  }
  return {
    ...spec,
    orderBy: [...spec.orderBy, { field: defaultField, direction: "ASC" }],
  };
}

export function updateSort(
  spec: BuilderQuerySpec,
  index: number,
  patch: Partial<SortSpec>
): BuilderQuerySpec {
  if (index < 0 || index >= spec.orderBy.length) {
    return spec;
  }
  const orderBy = spec.orderBy.map((s, i) => (i === index ? { ...s, ...patch } : s));
  return { ...spec, orderBy };
}

export function removeSort(spec: BuilderQuerySpec, index: number): BuilderQuerySpec {
  return { ...spec, orderBy: spec.orderBy.filter((_, i) => i !== index) };
}

export function setLimit(spec: BuilderQuerySpec, rawLimit: string | number): BuilderQuerySpec {
  const parsed = typeof rawLimit === "number" ? rawLimit : parseInt(rawLimit, 10);
  if (!Number.isFinite(parsed) || parsed < MIN_LIMIT || parsed > MAX_LIMIT) {
    return spec;
  }
  return { ...spec, limit: Math.trunc(parsed) };
}

export function serializeSpec(spec: BuilderQuerySpec): string {
  return JSON.stringify(spec);
}
