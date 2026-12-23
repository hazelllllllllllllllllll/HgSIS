(function () {
    "use strict";

    var FILTER_OPS = ["=", "!=", ">", ">=", "<", "<=", "CONTAINS", "IN"];
    var AGG_FNS = ["COUNT", "SUM", "AVG", "MIN", "MAX"];

    function parseJsonSafe(raw, fallback) {
        if (!raw) {
            return fallback;
        }
        try {
            return JSON.parse(raw);
        } catch (err) {
            return fallback;
        }
    }

    function createOption(value, label, selected) {
        var opt = document.createElement("option");
        opt.value = value;
        opt.textContent = label;
        if (selected) {
            opt.selected = true;
        }
        return opt;
    }

    function initWorkbench(root) {
        var catalog = parseJsonSafe(root.getAttribute("data-catalog"), []);
        var initialSpec = parseJsonSafe(root.getAttribute("data-initial-spec"), {});
        var catalogMap = Object.create(null);
        catalog.forEach(function (v) {
            catalogMap[v.qualifiedName] = v;
        });

        var defaultView = catalog.length > 0 ? catalog[0].qualifiedName : "reporting.students_v";
        var state = {
            view: catalogMap[initialSpec.view] ? initialSpec.view : defaultView,
            columns: Array.isArray(initialSpec.columns) ? initialSpec.columns.slice() : [],
            filters: Array.isArray(initialSpec.filters) ? initialSpec.filters.map(normalizeFilter) : [],
            groupBy: Array.isArray(initialSpec.groupBy) ? initialSpec.groupBy.slice() : [],
            aggregates: Array.isArray(initialSpec.aggregates) ? initialSpec.aggregates.map(normalizeAgg) : [],
            orderBy: Array.isArray(initialSpec.orderBy) ? initialSpec.orderBy.map(normalizeSort) : [],
            limit: typeof initialSpec.limit === "number" && initialSpec.limit >= 1 && initialSpec.limit <= 500
                ? initialSpec.limit
                : 50
        };

        var viewSearch = root.querySelector("[data-vrb-view-search]");
        var viewSelect = root.querySelector("[data-vrb-view-select]");
        var viewDesc = root.querySelector("[data-vrb-view-desc]");
        var colList = root.querySelector("[data-vrb-column-list]");
        var selectedPills = root.querySelector("[data-vrb-selected-pills]");
        var filtersHost = root.querySelector("[data-vrb-filters]");
        var groupByHost = root.querySelector("[data-vrb-groupby]");
        var aggregatesHost = root.querySelector("[data-vrb-aggregates]");
        var sortsHost = root.querySelector("[data-vrb-sorts]");
        var limitInput = root.querySelector("[data-vrb-limit]");
        var addFilterBtn = root.querySelector("[data-vrb-add-filter]");
        var addAggBtn = root.querySelector("[data-vrb-add-aggregate]");
        var addSortBtn = root.querySelector("[data-vrb-add-sort]");

        function currentView() {
            return catalogMap[state.view] || { qualifiedName: state.view, description: "", columns: [] };
        }

        function currentColumnNames() {
            return currentView().columns.map(function (c) { return c.name; });
        }

        function syncHiddenInputs() {
            var serialized = JSON.stringify(state);
            var inputs = root.querySelectorAll("[data-vrb-spec-input]");
            inputs.forEach(function (inp) {
                inp.value = serialized;
            });
        }

        function syncSaveFormFields() {
            var sources = root.querySelectorAll("[data-vrb-source]");
            sources.forEach(function (src) {
                var key = src.getAttribute("data-vrb-source");
                var targets = root.querySelectorAll('[data-vrb-sync="' + key + '"]');
                targets.forEach(function (target) {
                    target.value = src.value;
                });
            });
        }

        function renderViewOptions(filterTerm) {
            if (!viewSelect) {
                return;
            }
            var q = (filterTerm || "").trim().toLowerCase();
            var frag = document.createDocumentFragment();
            catalog.forEach(function (v) {
                var hay = (v.qualifiedName + " " + (v.description || "")).toLowerCase();
                if (!q || hay.indexOf(q) >= 0 || v.qualifiedName === state.view) {
                    frag.appendChild(createOption(v.qualifiedName, v.qualifiedName, v.qualifiedName === state.view));
                }
            });
            viewSelect.replaceChildren(frag);
            viewSelect.value = state.view;
        }

        function renderColumns() {
            var view = currentView();
            if (viewDesc) {
                viewDesc.textContent = view.description || "";
            }
            if (!colList) {
                return;
            }
            var frag = document.createDocumentFragment();
            view.columns.forEach(function (col) {
                var label = document.createElement("label");
                label.className = "vrb-col-item";

                var left = document.createElement("span");
                left.className = "vrb-col-item__left";

                var cb = document.createElement("input");
                cb.type = "checkbox";
                cb.checked = state.columns.indexOf(col.name) >= 0;
                cb.addEventListener("change", function () {
                    toggleColumn(col.name, cb.checked);
                });

                var nameSpan = document.createElement("span");
                nameSpan.textContent = col.name;

                left.appendChild(cb);
                left.appendChild(nameSpan);

                var typeSpan = document.createElement("span");
                typeSpan.className = "vrb-col-item__type";
                typeSpan.textContent = col.dataType;

                label.appendChild(left);
                label.appendChild(typeSpan);
                frag.appendChild(label);
            });
            colList.replaceChildren(frag);
        }

        function toggleColumn(colName, enabled) {
            var idx = state.columns.indexOf(colName);
            if (enabled && idx < 0) {
                state.columns.push(colName);
            } else if (!enabled && idx >= 0) {
                state.columns.splice(idx, 1);
                var gIdx = state.groupBy.indexOf(colName);
                if (gIdx >= 0) {
                    state.groupBy.splice(gIdx, 1);
                }
            }
            renderAll();
        }

        function renderSelectedPills() {
            if (!selectedPills) {
                return;
            }
            if (state.columns.length === 0) {
                var empty = document.createElement("p");
                empty.className = "vrb-empty-hint";
                empty.textContent = "No plain columns selected (aggregates-only query or pick columns from the left).";
                selectedPills.replaceChildren(empty);
                return;
            }
            var frag = document.createDocumentFragment();
            state.columns.forEach(function (colName, idx) {
                var pill = document.createElement("span");
                pill.className = "vrb-pill";

                var txt = document.createElement("span");
                txt.textContent = colName;
                pill.appendChild(txt);

                if (idx > 0) {
                    var leftBtn = document.createElement("button");
                    leftBtn.type = "button";
                    leftBtn.className = "vrb-pill__btn";
                    leftBtn.setAttribute("aria-label", "Move " + colName + " left");
                    leftBtn.textContent = "<";
                    leftBtn.addEventListener("click", function () {
                        var tmp = state.columns[idx - 1];
                        state.columns[idx - 1] = state.columns[idx];
                        state.columns[idx] = tmp;
                        renderAll();
                    });
                    pill.appendChild(leftBtn);
                }

                if (idx < state.columns.length - 1) {
                    var rightBtn = document.createElement("button");
                    rightBtn.type = "button";
                    rightBtn.className = "vrb-pill__btn";
                    rightBtn.setAttribute("aria-label", "Move " + colName + " right");
                    rightBtn.textContent = ">";
                    rightBtn.addEventListener("click", function () {
                        var tmp = state.columns[idx + 1];
                        state.columns[idx + 1] = state.columns[idx];
                        state.columns[idx] = tmp;
                        renderAll();
                    });
                    pill.appendChild(rightBtn);
                }

                var removeBtn = document.createElement("button");
                removeBtn.type = "button";
                removeBtn.className = "vrb-pill__btn";
                removeBtn.setAttribute("aria-label", "Remove " + colName);
                removeBtn.textContent = "x";
                removeBtn.addEventListener("click", function () {
                    toggleColumn(colName, false);
                });
                pill.appendChild(removeBtn);

                frag.appendChild(pill);
            });
            selectedPills.replaceChildren(frag);
        }

        function renderFilters() {
            if (!filtersHost) {
                return;
            }
            var cols = currentColumnNames();
            if (state.filters.length === 0) {
                var empty = document.createElement("p");
                empty.className = "vrb-empty-hint";
                empty.textContent = "No filter pills active.";
                filtersHost.replaceChildren(empty);
                return;
            }
            var frag = document.createDocumentFragment();
            state.filters.forEach(function (flt, idx) {
                var row = document.createElement("div");
                row.className = "vrb-row";

                var colSel = document.createElement("select");
                colSel.setAttribute("aria-label", "Filter column");
                cols.forEach(function (c) {
                    colSel.appendChild(createOption(c, c, c === flt.column));
                });
                colSel.addEventListener("change", function () {
                    flt.column = colSel.value;
                    syncHiddenInputs();
                });

                var opSel = document.createElement("select");
                opSel.setAttribute("aria-label", "Filter operator");
                FILTER_OPS.forEach(function (op) {
                    opSel.appendChild(createOption(op, op, op === flt.operator));
                });
                opSel.addEventListener("change", function () {
                    flt.operator = opSel.value;
                    syncHiddenInputs();
                });

                var valInput = document.createElement("input");
                valInput.type = "text";
                valInput.setAttribute("aria-label", "Filter value");
                valInput.placeholder = flt.operator === "IN" ? "Comma-separated values" : "Value";
                valInput.value = flt.operator === "IN" && flt.values.length > 0 ? flt.values.join(", ") : flt.value;
                valInput.addEventListener("input", function () {
                    if (flt.operator === "IN") {
                        flt.value = valInput.value;
                        flt.values = valInput.value
                            .split(",")
                            .map(function (p) { return p.trim(); })
                            .filter(function (p) { return p.length > 0; });
                    } else {
                        flt.value = valInput.value;
                        flt.values = [];
                    }
                    syncHiddenInputs();
                });

                var rmBtn = document.createElement("button");
                rmBtn.type = "button";
                rmBtn.className = "app-button app-button--standard";
                rmBtn.textContent = "Remove";
                rmBtn.addEventListener("click", function () {
                    state.filters.splice(idx, 1);
                    renderAll();
                });

                row.appendChild(colSel);
                row.appendChild(opSel);
                row.appendChild(valInput);
                row.appendChild(rmBtn);
                frag.appendChild(row);
            });
            filtersHost.replaceChildren(frag);
        }

        function renderGroupBy() {
            if (!groupByHost) {
                return;
            }
            var cols = state.columns.length > 0 ? state.columns : currentColumnNames().slice(0, 6);
            var frag = document.createDocumentFragment();
            cols.forEach(function (colName) {
                var label = document.createElement("label");
                label.className = "ai-check";
                var cb = document.createElement("input");
                cb.type = "checkbox";
                cb.checked = state.groupBy.indexOf(colName) >= 0;
                cb.addEventListener("change", function () {
                    var pos = state.groupBy.indexOf(colName);
                    if (cb.checked && pos < 0) {
                        state.groupBy.push(colName);
                        if (state.columns.indexOf(colName) < 0) {
                            state.columns.push(colName);
                        }
                    } else if (!cb.checked && pos >= 0) {
                        state.groupBy.splice(pos, 1);
                    }
                    renderAll();
                });
                var text = document.createElement("span");
                text.textContent = "Group by " + colName;
                label.appendChild(cb);
                label.appendChild(text);
                frag.appendChild(label);
            });
            groupByHost.replaceChildren(frag);
        }

        function renderAggregates() {
            if (!aggregatesHost) {
                return;
            }
            var cols = currentColumnNames();
            if (state.aggregates.length === 0) {
                var empty = document.createElement("p");
                empty.className = "vrb-empty-hint";
                empty.textContent = "No aggregate functions added.";
                aggregatesHost.replaceChildren(empty);
                return;
            }
            var frag = document.createDocumentFragment();
            state.aggregates.forEach(function (agg, idx) {
                var row = document.createElement("div");
                row.className = "vrb-row";

                var fnSel = document.createElement("select");
                fnSel.setAttribute("aria-label", "Aggregate function");
                AGG_FNS.forEach(function (fn) {
                    fnSel.appendChild(createOption(fn, fn, fn === agg.function));
                });
                fnSel.addEventListener("change", function () {
                    agg.function = fnSel.value;
                    syncHiddenInputs();
                });

                var colSel = document.createElement("select");
                colSel.setAttribute("aria-label", "Aggregate column");
                colSel.appendChild(createOption("*", "* (all rows)", agg.column === "*" || agg.column === ""));
                cols.forEach(function (c) {
                    colSel.appendChild(createOption(c, c, c === agg.column));
                });
                colSel.addEventListener("change", function () {
                    agg.column = colSel.value;
                    syncHiddenInputs();
                });

                var aliasInp = document.createElement("input");
                aliasInp.type = "text";
                aliasInp.setAttribute("aria-label", "Aggregate alias");
                aliasInp.placeholder = "Alias (optional)";
                aliasInp.value = agg.alias || "";
                aliasInp.addEventListener("input", function () {
                    agg.alias = aliasInp.value;
                    syncHiddenInputs();
                });

                var rmBtn = document.createElement("button");
                rmBtn.type = "button";
                rmBtn.className = "app-button app-button--standard";
                rmBtn.textContent = "Remove";
                rmBtn.addEventListener("click", function () {
                    state.aggregates.splice(idx, 1);
                    renderAll();
                });

                row.appendChild(fnSel);
                row.appendChild(colSel);
                row.appendChild(aliasInp);
                row.appendChild(rmBtn);
                frag.appendChild(row);
            });
            aggregatesHost.replaceChildren(frag);
        }

        function renderSorts() {
            if (!sortsHost) {
                return;
            }
            var sortFields = currentColumnNames().slice();
            state.aggregates.forEach(function (agg) {
                var alias = agg.alias && agg.alias.trim()
                    ? agg.alias.trim()
                    : (agg.column === "*" || !agg.column ? "count_all" : agg.function.toLowerCase() + "_" + agg.column);
                if (sortFields.indexOf(alias) < 0) {
                    sortFields.push(alias);
                }
            });

            if (state.orderBy.length === 0) {
                var empty = document.createElement("p");
                empty.className = "vrb-empty-hint";
                empty.textContent = "Default ordering.";
                sortsHost.replaceChildren(empty);
                return;
            }
            var frag = document.createDocumentFragment();
            state.orderBy.forEach(function (sort, idx) {
                var row = document.createElement("div");
                row.className = "vrb-row vrb-row--sort";

                var fieldSel = document.createElement("select");
                fieldSel.setAttribute("aria-label", "Sort field");
                sortFields.forEach(function (f) {
                    fieldSel.appendChild(createOption(f, f, f === sort.field));
                });
                fieldSel.addEventListener("change", function () {
                    sort.field = fieldSel.value;
                    syncHiddenInputs();
                });

                var dirSel = document.createElement("select");
                dirSel.setAttribute("aria-label", "Sort direction");
                dirSel.appendChild(createOption("ASC", "Ascending", sort.direction !== "DESC"));
                dirSel.appendChild(createOption("DESC", "Descending", sort.direction === "DESC"));
                dirSel.addEventListener("change", function () {
                    sort.direction = dirSel.value;
                    syncHiddenInputs();
                });

                var rmBtn = document.createElement("button");
                rmBtn.type = "button";
                rmBtn.className = "app-button app-button--standard";
                rmBtn.textContent = "Remove";
                rmBtn.addEventListener("click", function () {
                    state.orderBy.splice(idx, 1);
                    renderAll();
                });

                row.appendChild(fieldSel);
                row.appendChild(dirSel);
                row.appendChild(rmBtn);
                frag.appendChild(row);
            });
            sortsHost.replaceChildren(frag);
        }

        function renderAll() {
            renderColumns();
            renderSelectedPills();
            renderFilters();
            renderGroupBy();
            renderAggregates();
            renderSorts();
            if (limitInput) {
                limitInput.value = String(state.limit);
            }
            syncHiddenInputs();
        }

        if (viewSearch) {
            viewSearch.addEventListener("input", function () {
                renderViewOptions(viewSearch.value);
            });
        }

        if (viewSelect) {
            viewSelect.addEventListener("change", function () {
                state.view = viewSelect.value;
                var cols = currentColumnNames();
                state.columns = cols.slice(0, 4);
                state.filters = [];
                state.groupBy = [];
                state.aggregates = [];
                state.orderBy = [];
                renderAll();
            });
        }

        if (addFilterBtn) {
            addFilterBtn.addEventListener("click", function () {
                var cols = currentColumnNames();
                if (cols.length > 0) {
                    state.filters.push({ column: cols[0], operator: "=", value: "", values: [] });
                    renderAll();
                }
            });
        }

        if (addAggBtn) {
            addAggBtn.addEventListener("click", function () {
                state.aggregates.push({ function: "COUNT", column: "*", alias: "row_count" });
                renderAll();
            });
        }

        if (addSortBtn) {
            addSortBtn.addEventListener("click", function () {
                var cols = currentColumnNames();
                if (cols.length > 0) {
                    state.orderBy.push({ field: cols[0], direction: "ASC" });
                    renderAll();
                }
            });
        }

        if (limitInput) {
            limitInput.addEventListener("input", function () {
                var parsed = parseInt(limitInput.value, 10);
                if (!isNaN(parsed) && parsed >= 1 && parsed <= 500) {
                    state.limit = parsed;
                    syncHiddenInputs();
                }
            });
        }

        root.querySelectorAll("[data-vrb-source]").forEach(function (src) {
            src.addEventListener("input", syncSaveFormFields);
            src.addEventListener("change", syncSaveFormFields);
        });

        renderViewOptions("");
        renderAll();
        syncSaveFormFields();
    }

    function normalizeFilter(f) {
        return {
            column: (f && f.column) ? String(f.column) : "",
            operator: (f && f.operator) ? String(f.operator) : "=",
            value: (f && f.value) ? String(f.value) : "",
            values: (f && Array.isArray(f.values)) ? f.values.map(String) : []
        };
    }

    function normalizeAgg(a) {
        return {
            function: (a && a.function) ? String(a.function) : "COUNT",
            column: (a && a.column) ? String(a.column) : "*",
            alias: (a && a.alias) ? String(a.alias) : ""
        };
    }

    function normalizeSort(s) {
        return {
            field: (s && s.field) ? String(s.field) : "",
            direction: (s && s.direction) ? String(s.direction) : "ASC"
        };
    }

    document.addEventListener("DOMContentLoaded", function () {
        document.querySelectorAll("[data-vrb-root]").forEach(initWorkbench);
    });
})();
