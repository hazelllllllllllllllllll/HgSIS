export const FILTER_OPERATORS = [
  "=",
  "!=",
  ">",
  ">=",
  "<",
  "<=",
  "CONTAINS",
  "IN",
] as const;

export type FilterOperator = (typeof FILTER_OPERATORS)[number];

export const AGGREGATE_FUNCTIONS = ["COUNT", "SUM", "AVG", "MIN", "MAX"] as const;

export type AggregateFunction = (typeof AGGREGATE_FUNCTIONS)[number];

export type SortDirection = "ASC" | "DESC";

export interface CatalogColumn {
  name: string;
  dataType: string;
}

export interface CatalogView {
  qualifiedName: string;
  description?: string;
  columns: CatalogColumn[];
}

export interface FilterSpec {
  column: string;
  operator: FilterOperator;
  value: string;
  values: string[];
}

export interface AggregateSpec {
  function: AggregateFunction;
  column: string;
  alias: string;
}

export interface SortSpec {
  field: string;
  direction: SortDirection;
}

export interface BuilderQuerySpec {
  view: string;
  columns: string[];
  filters: FilterSpec[];
  groupBy: string[];
  aggregates: AggregateSpec[];
  orderBy: SortSpec[];
  limit: number;
}
