import { h, render } from "preact";
import { useLayoutEffect, useMemo, useState } from "preact/hooks";
import {
  addAggregate,
  addFilter,
  addSort,
  changeView,
  computeSortFields,
  createInitialSpec,
  filterCatalogViews,
  findCatalogView,
  MAX_LIMIT,
  MIN_LIMIT,
  moveColumn,
  removeAggregate,
  removeFilter,
  removeSort,
  safeJsonParse,
  serializeSpec,
  setLimit,
  toggleColumn,
  toggleGroupBy,
  updateAggregate,
  updateFilter,
  updateSort,
} from "./spec";
import {
  AGGREGATE_FUNCTIONS,
  FILTER_OPERATORS,
  type AggregateFunction,
  type BuilderQuerySpec,
  type CatalogView,
  type FilterOperator,
  type SortDirection,
} from "./types";

interface BuilderStore {
  getSpec: () => BuilderQuerySpec;
  update: (updater: (prev: BuilderQuerySpec) => BuilderQuerySpec) => void;
  subscribe: (listener: () => void) => () => void;
}

function createBuilderStore(
  initial: BuilderQuerySpec,
  onChange: (spec: BuilderQuerySpec) => void
): BuilderStore {
  let current = initial;
  const listeners = new Set<() => void>();

  return {
    getSpec: () => current,
    update: (updater) => {
      const next = updater(current);
      if (next === current) {
        return;
      }
      current = next;
      onChange(current);
      for (const listener of listeners) {
        listener();
      }
    },
    subscribe: (listener) => {
      listeners.add(listener);
      return () => {
        listeners.delete(listener);
      };
    },
  };
}

function useBuilderSpec(store: BuilderStore): BuilderQuerySpec {
  const [spec, setSpec] = useState<BuilderQuerySpec>(() => store.getSpec());
  useLayoutEffect(() => {
    setSpec(store.getSpec());
    return store.subscribe(() => setSpec(store.getSpec()));
  }, [store]);
  return spec;
}

interface SlotProps {
  catalog: readonly CatalogView[];
  store: BuilderStore;
}

export function SchemaBrowserIsland({ catalog, store }: SlotProps) {
  const spec = useBuilderSpec(store);
  const [search, setSearch] = useState("");

  const visibleViews = useMemo(
    () => filterCatalogViews(catalog, search, spec.view),
    [catalog, search, spec.view]
  );
  const activeView = useMemo(() => findCatalogView(catalog, spec.view), [catalog, spec.view]);

  return (
    <div>
      <div class="vrb-field">
        <label htmlFor="vrb-view-search">Filter views</label>
        <input
          id="vrb-view-search"
          type="search"
          placeholder="Search reporting views"
          value={search}
          onInput={(e) => setSearch((e.currentTarget as HTMLInputElement).value)}
          data-vrb-view-search
        />
      </div>

      <div class="vrb-field">
        <label htmlFor="vrb-view-select">Active view</label>
        <select
          id="vrb-view-select"
          value={spec.view}
          onChange={(e) => {
            const nextView = (e.currentTarget as HTMLSelectElement).value;
            store.update((prev) => changeView(prev, catalog, nextView));
          }}
          data-vrb-view-select
        >
          {visibleViews.map((view) => (
            <option key={view.qualifiedName} value={view.qualifiedName}>
              {view.qualifiedName}
            </option>
          ))}
        </select>
      </div>

      <p class="vrb-view-desc" data-vrb-view-desc>
        {activeView.description ?? ""}
      </p>

      <div class="vrb-col-picker">
        <h3 class="vrb-subhead">Columns</h3>
        <div class="vrb-col-list" data-vrb-column-list>
          {activeView.columns.map((col) => {
            const checked = spec.columns.includes(col.name);
            return (
              <label key={col.name} class="vrb-col-item">
                <span class="vrb-col-item__left">
                  <input
                    type="checkbox"
                    checked={checked}
                    onChange={(e) => {
                      const nextChecked = (e.currentTarget as HTMLInputElement).checked;
                      store.update((prev) => toggleColumn(prev, col.name, nextChecked));
                    }}
                  />
                  <span>{col.name}</span>
                </span>
                <span class="vrb-col-item__type">{col.dataType}</span>
              </label>
            );
          })}
        </div>
      </div>
    </div>
  );
}

export function QueryDefinitionIsland({ catalog, store }: SlotProps) {
  const spec = useBuilderSpec(store);
  const activeView = useMemo(() => findCatalogView(catalog, spec.view), [catalog, spec.view]);
  const columnNames = useMemo(() => activeView.columns.map((c) => c.name), [activeView]);
  const groupCandidates = useMemo(
    () => (spec.columns.length > 0 ? spec.columns : columnNames.slice(0, 6)),
    [spec.columns, columnNames]
  );
  const sortFields = useMemo(
    () => computeSortFields(columnNames, spec.aggregates),
    [columnNames, spec.aggregates]
  );

  return (
    <div>
      <div class="vrb-section">
        <h3 class="vrb-subhead">Selected columns</h3>
        <div class="vrb-pill-row" data-vrb-selected-pills>
          {spec.columns.length === 0 ? (
            <p class="vrb-empty-hint">
              No plain columns selected (aggregates-only query or pick columns from the left).
            </p>
          ) : (
            spec.columns.map((colName, idx) => (
              <span key={colName} class="vrb-pill">
                <span>{colName}</span>
                {idx > 0 && (
                  <button
                    type="button"
                    class="vrb-pill__btn"
                    aria-label={`Move ${colName} left`}
                    onClick={() => store.update((prev) => moveColumn(prev, idx, -1))}
                  >
                    &lt;
                  </button>
                )}
                {idx < spec.columns.length - 1 && (
                  <button
                    type="button"
                    class="vrb-pill__btn"
                    aria-label={`Move ${colName} right`}
                    onClick={() => store.update((prev) => moveColumn(prev, idx, 1))}
                  >
                    &gt;
                  </button>
                )}
                <button
                  type="button"
                  class="vrb-pill__btn"
                  aria-label={`Remove ${colName}`}
                  onClick={() => store.update((prev) => toggleColumn(prev, colName, false))}
                >
                  x
                </button>
              </span>
            ))
          )}
        </div>
      </div>

      <div class="vrb-section">
        <div class="vrb-section-head">
          <h3 class="vrb-subhead">Filter pills</h3>
          <button
            type="button"
            class="app-button app-button--standard"
            data-vrb-add-filter
            onClick={() => {
              if (columnNames.length > 0) {
                store.update((prev) => addFilter(prev, columnNames[0]));
              }
            }}
          >
            Add filter
          </button>
        </div>
        <div class="vrb-rows" data-vrb-filters>
          {spec.filters.length === 0 ? (
            <p class="vrb-empty-hint">No filter pills active.</p>
          ) : (
            spec.filters.map((flt, idx) => (
              <div key={idx} class="vrb-row">
                <select
                  aria-label="Filter column"
                  value={flt.column}
                  onChange={(e) =>
                    store.update((prev) =>
                      updateFilter(prev, idx, {
                        column: (e.currentTarget as HTMLSelectElement).value,
                      })
                    )
                  }
                >
                  {columnNames.map((c) => (
                    <option key={c} value={c}>
                      {c}
                    </option>
                  ))}
                </select>
                <select
                  aria-label="Filter operator"
                  value={flt.operator}
                  onChange={(e) =>
                    store.update((prev) =>
                      updateFilter(prev, idx, {
                        operator: (e.currentTarget as HTMLSelectElement).value as FilterOperator,
                      })
                    )
                  }
                >
                  {FILTER_OPERATORS.map((op) => (
                    <option key={op} value={op}>
                      {op}
                    </option>
                  ))}
                </select>
                <input
                  type="text"
                  aria-label="Filter value"
                  placeholder={flt.operator === "IN" ? "Comma-separated values" : "Value"}
                  value={flt.operator === "IN" && flt.values.length > 0 ? flt.values.join(", ") : flt.value}
                  onInput={(e) =>
                    store.update((prev) =>
                      updateFilter(prev, idx, {
                        rawValue: (e.currentTarget as HTMLInputElement).value,
                      })
                    )
                  }
                />
                <button
                  type="button"
                  class="app-button app-button--standard"
                  onClick={() => store.update((prev) => removeFilter(prev, idx))}
                >
                  Remove
                </button>
              </div>
            ))
          )}
        </div>
      </div>

      <div class="vrb-section">
        <div class="vrb-section-head">
          <h3 class="vrb-subhead">Group by and aggregates</h3>
          <button
            type="button"
            class="app-button app-button--standard"
            data-vrb-add-aggregate
            onClick={() => store.update((prev) => addAggregate(prev))}
          >
            Add aggregate
          </button>
        </div>
        <div class="vrb-groupby-row" data-vrb-groupby>
          {groupCandidates.map((colName) => (
            <label key={colName} class="ai-check">
              <input
                type="checkbox"
                checked={spec.groupBy.includes(colName)}
                onChange={(e) => {
                  const checked = (e.currentTarget as HTMLInputElement).checked;
                  store.update((prev) => toggleGroupBy(prev, colName, checked));
                }}
              />
              <span>Group by {colName}</span>
            </label>
          ))}
        </div>
        <div class="vrb-rows" data-vrb-aggregates>
          {spec.aggregates.length === 0 ? (
            <p class="vrb-empty-hint">No aggregate functions added.</p>
          ) : (
            spec.aggregates.map((agg, idx) => (
              <div key={idx} class="vrb-row">
                <select
                  aria-label="Aggregate function"
                  value={agg.function}
                  onChange={(e) =>
                    store.update((prev) =>
                      updateAggregate(prev, idx, {
                        function: (e.currentTarget as HTMLSelectElement).value as AggregateFunction,
                      })
                    )
                  }
                >
                  {AGGREGATE_FUNCTIONS.map((fn) => (
                    <option key={fn} value={fn}>
                      {fn}
                    </option>
                  ))}
                </select>
                <select
                  aria-label="Aggregate column"
                  value={agg.column || "*"}
                  onChange={(e) =>
                    store.update((prev) =>
                      updateAggregate(prev, idx, {
                        column: (e.currentTarget as HTMLSelectElement).value,
                      })
                    )
                  }
                >
                  <option value="*">* (all rows)</option>
                  {columnNames.map((c) => (
                    <option key={c} value={c}>
                      {c}
                    </option>
                  ))}
                </select>
                <input
                  type="text"
                  aria-label="Aggregate alias"
                  placeholder="Alias (optional)"
                  value={agg.alias}
                  onInput={(e) =>
                    store.update((prev) =>
                      updateAggregate(prev, idx, {
                        alias: (e.currentTarget as HTMLInputElement).value,
                      })
                    )
                  }
                />
                <button
                  type="button"
                  class="app-button app-button--standard"
                  onClick={() => store.update((prev) => removeAggregate(prev, idx))}
                >
                  Remove
                </button>
              </div>
            ))
          )}
        </div>
      </div>

      <div class="vrb-section">
        <div class="vrb-section-head">
          <h3 class="vrb-subhead">Sort and row limit</h3>
          <button
            type="button"
            class="app-button app-button--standard"
            data-vrb-add-sort
            onClick={() => {
              if (columnNames.length > 0) {
                store.update((prev) => addSort(prev, columnNames[0]));
              }
            }}
          >
            Add sort
          </button>
        </div>
        <div class="vrb-rows" data-vrb-sorts>
          {spec.orderBy.length === 0 ? (
            <p class="vrb-empty-hint">Default ordering.</p>
          ) : (
            spec.orderBy.map((sort, idx) => (
              <div key={idx} class="vrb-row vrb-row--sort">
                <select
                  aria-label="Sort field"
                  value={sort.field}
                  onChange={(e) =>
                    store.update((prev) =>
                      updateSort(prev, idx, {
                        field: (e.currentTarget as HTMLSelectElement).value,
                      })
                    )
                  }
                >
                  {sortFields.map((f) => (
                    <option key={f} value={f}>
                      {f}
                    </option>
                  ))}
                </select>
                <select
                  aria-label="Sort direction"
                  value={sort.direction}
                  onChange={(e) =>
                    store.update((prev) =>
                      updateSort(prev, idx, {
                        direction: (e.currentTarget as HTMLSelectElement).value as SortDirection,
                      })
                    )
                  }
                >
                  <option value="ASC">Ascending</option>
                  <option value="DESC">Descending</option>
                </select>
                <button
                  type="button"
                  class="app-button app-button--standard"
                  onClick={() => store.update((prev) => removeSort(prev, idx))}
                >
                  Remove
                </button>
              </div>
            ))
          )}
        </div>
        <div class="vrb-limit-row">
          <label htmlFor="vrb-limit">Maximum rows (TOP N, 1-500)</label>
          <input
            id="vrb-limit"
            type="number"
            min={MIN_LIMIT}
            max={MAX_LIMIT}
            value={spec.limit}
            onInput={(e) =>
              store.update((prev) => setLimit(prev, (e.currentTarget as HTMLInputElement).value))
            }
            data-vrb-limit
          />
        </div>
      </div>
    </div>
  );
}

/**
 * Mounts the dual-slot Visual Report Builder Preact Island inside a `[data-island="visual-report-builder"]`
 * workbench, keeping all server-rendered CSRF forms, saved reports, and FERPA-blurred preview tables intact.
 */
export function mountVisualReportBuilder(root: HTMLElement): () => void {
  const catalog = safeJsonParse<CatalogView[]>(root.getAttribute("data-catalog"), []);
  const initialRaw = safeJsonParse<Partial<BuilderQuerySpec>>(
    root.getAttribute("data-initial-spec"),
    {}
  );
  const initialSpec = createInitialSpec(catalog, initialRaw);

  function syncHiddenInputs(spec: BuilderQuerySpec): void {
    const serialized = serializeSpec(spec);
    root.querySelectorAll<HTMLInputElement>("[data-vrb-spec-input]").forEach((inp) => {
      inp.value = serialized;
    });
  }

  function syncSaveFormFields(): void {
    root.querySelectorAll<HTMLInputElement | HTMLSelectElement>("[data-vrb-source]").forEach((src) => {
      const key = src.getAttribute("data-vrb-source");
      if (!key) return;
      root.querySelectorAll<HTMLInputElement>(`[data-vrb-sync="${key}"]`).forEach((target) => {
        target.value = src.value;
      });
    });
  }

  const store = createBuilderStore(initialSpec, syncHiddenInputs);
  const schemaSlot = root.querySelector<HTMLElement>("[data-vrb-schema-slot]");
  const querySlot = root.querySelector<HTMLElement>("[data-vrb-query-slot]");

  if (schemaSlot) {
    schemaSlot.replaceChildren();
    render(h(SchemaBrowserIsland, { catalog, store }), schemaSlot);
  }
  if (querySlot) {
    querySlot.replaceChildren();
    render(h(QueryDefinitionIsland, { catalog, store }), querySlot);
  }

  const sourceInputs = Array.from(
    root.querySelectorAll<HTMLInputElement | HTMLSelectElement>("[data-vrb-source]")
  );
  for (const src of sourceInputs) {
    src.addEventListener("input", syncSaveFormFields);
    src.addEventListener("change", syncSaveFormFields);
  }

  syncHiddenInputs(initialSpec);
  syncSaveFormFields();

  return () => {
    for (const src of sourceInputs) {
      src.removeEventListener("input", syncSaveFormFields);
      src.removeEventListener("change", syncSaveFormFields);
    }
    if (schemaSlot) {
      render(null, schemaSlot);
    }
    if (querySlot) {
      render(null, querySlot);
    }
  };
}
