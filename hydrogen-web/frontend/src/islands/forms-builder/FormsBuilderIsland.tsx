import { h, render } from "preact";
import { useLayoutEffect, useState } from "preact/hooks";
import {
  createFieldForType,
  FIELD_TYPES,
  LANGUAGES,
  moveFieldItem,
  normalizeKey,
  parseBuilderState,
  removeFieldItem,
  serializeBuilderState,
  type FieldType,
  type FormFieldModel,
  type LanguageCode,
} from "./schema";

interface FieldsStore {
  getFields: () => FormFieldModel[];
  setFields: (updater: (prev: FormFieldModel[]) => FormFieldModel[]) => void;
  replaceFields: (next: FormFieldModel[]) => void;
  subscribe: (listener: () => void) => () => void;
}

function createFieldsStore(
  initial: FormFieldModel[],
  onChange: (fields: FormFieldModel[]) => void
): FieldsStore {
  let current = initial;
  const listeners = new Set<() => void>();

  function emit(next: FormFieldModel[], notifyChange: boolean): void {
    current = next;
    if (notifyChange) {
      onChange(current);
    }
    for (const listener of listeners) {
      listener();
    }
  }

  return {
    getFields: () => current,
    setFields: (updater) => emit(updater(current), true),
    replaceFields: (next) => emit(next, false),
    subscribe: (listener) => {
      listeners.add(listener);
      return () => listeners.delete(listener);
    },
  };
}

function FieldCardList({ store }: { store: FieldsStore }) {
  const [fields, setFields] = useState<FormFieldModel[]>(() => store.getFields());

  useLayoutEffect(() => {
    setFields(store.getFields());
    return store.subscribe(() => setFields(store.getFields()));
  }, [store]);

  if (fields.length === 0) {
    return (
      <div class="df-empty-box">
        No fields yet. Choose a field type above and click Add field.
      </div>
    );
  }

  return (
    <div>
      {fields.map((field, index) => {
        const keyId = `df-fld-key-${index}`;
        const typeId = `df-fld-type-${index}`;
        const defId = `df-fld-def-${index}`;
        const optsId = `df-fld-opts-${index}`;

        return (
          <div key={field.id} class="df-field-card" data-df-field-index={String(index)}>
            <div class="df-field-card__head">
              <div class="df-field-card__title">
                <span class="df-pill df-pill--accent">Field {index + 1}</span>
                <span class="df-code-key">{normalizeKey(field.key, index)}</span>
              </div>
              <div class="df-field-card__controls">
                <button
                  type="button"
                  class="app-button app-button--standard"
                  disabled={index === 0}
                  onClick={() => store.setFields((prev) => moveFieldItem(prev, index, -1))}
                >
                  Move up
                </button>
                <button
                  type="button"
                  class="app-button app-button--standard"
                  disabled={index === fields.length - 1}
                  onClick={() => store.setFields((prev) => moveFieldItem(prev, index, 1))}
                >
                  Move down
                </button>
                <button
                  type="button"
                  class="app-button app-button--standard"
                  disabled={fields.length <= 1}
                  onClick={() => store.setFields((prev) => removeFieldItem(prev, index))}
                >
                  Remove
                </button>
              </div>
            </div>

            <div class="df-field-card__body">
              <div class="df-field-card__grid">
                <div class="app-field">
                  <label class="app-field__label" htmlFor={keyId}>
                    Field key
                  </label>
                  <input
                    class="app-field__input df-code-key"
                    type="text"
                    id={keyId}
                    value={field.key}
                    maxLength={64}
                    required
                    placeholder="e.g. emergency_phone"
                    onInput={(e) => {
                      const val = (e.currentTarget as HTMLInputElement).value;
                      store.setFields((prev) =>
                        prev.map((item, i) => (i === index ? { ...item, key: val } : item))
                      );
                    }}
                  />
                </div>

                <div class="app-field">
                  <label class="app-field__label" htmlFor={typeId}>
                    Field type
                  </label>
                  <select
                    class="app-field__select"
                    id={typeId}
                    value={field.type}
                    onChange={(e) => {
                      const val = (e.currentTarget as HTMLSelectElement).value as FieldType;
                      store.setFields((prev) =>
                        prev.map((item, i) => (i === index ? { ...item, type: val } : item))
                      );
                    }}
                  >
                    {FIELD_TYPES.map((t) => (
                      <option key={t.value} value={t.value}>
                        {t.label}
                      </option>
                    ))}
                  </select>
                </div>

                <div class="app-field">
                  <label class="app-field__label" htmlFor={defId}>
                    Default value (optional)
                  </label>
                  <input
                    class="app-field__input"
                    type="text"
                    id={defId}
                    value={field.defaultValue}
                    maxLength={200}
                    onInput={(e) => {
                      const val = (e.currentTarget as HTMLInputElement).value;
                      store.setFields((prev) =>
                        prev.map((item, i) => (i === index ? { ...item, defaultValue: val } : item))
                      );
                    }}
                  />
                </div>
              </div>

              <label class="app-check">
                <input
                  type="checkbox"
                  checked={field.required}
                  onChange={(e) => {
                    const checked = (e.currentTarget as HTMLInputElement).checked;
                    store.setFields((prev) =>
                      prev.map((item, i) => (i === index ? { ...item, required: checked } : item))
                    );
                  }}
                />
                <span>Required before signature can be submitted</span>
              </label>

              <div class="app-field df-field-card__options" hidden={field.type !== "select"}>
                <label class="app-field__label" htmlFor={optsId}>
                  Dropdown options (comma-separated, required for Select)
                </label>
                <input
                  class="app-field__input"
                  type="text"
                  id={optsId}
                  value={field.optionsText}
                  placeholder="e.g. School Bus, Parent Pickup, Walk Home"
                  onInput={(e) => {
                    const val = (e.currentTarget as HTMLInputElement).value;
                    store.setFields((prev) =>
                      prev.map((item, i) => (i === index ? { ...item, optionsText: val } : item))
                    );
                  }}
                />
              </div>

              <div class="df-field-card__langs">
                {LANGUAGES.map((lang) => {
                  const lfId = `df-fld-lbl-${index}-${lang.code}`;
                  return (
                    <div key={lang.code} class="app-field">
                      <label class="app-field__label" htmlFor={lfId}>
                        Prompt label · {lang.label}
                      </label>
                      <input
                        class="app-field__input"
                        type="text"
                        id={lfId}
                        maxLength={240}
                        dir={lang.rtl ? "rtl" : undefined}
                        placeholder={
                          lang.code === "en" ? "Question or prompt shown to families" : undefined
                        }
                        value={field.labels[lang.code] ?? ""}
                        onInput={(e) => {
                          const val = (e.currentTarget as HTMLInputElement).value;
                          store.setFields((prev) =>
                            prev.map((item, i) =>
                              i === index
                                ? { ...item, labels: { ...item.labels, [lang.code]: val } }
                                : item
                            )
                          );
                        }}
                      />
                    </div>
                  );
                })}
              </div>
            </div>
          </div>
        );
      })}
    </div>
  );
}

export function mountTemplateBuilder(root: HTMLElement): () => void {
  const form = root.closest("form");
  const fieldsJsonEl = root.querySelector<HTMLTextAreaElement>("#df-fields-schema-json");
  const labelsJsonEl = root.querySelector<HTMLTextAreaElement>("#df-labels-json");
  const listEl = root.querySelector<HTMLElement>("#df-fields-list");
  const countEl = root.querySelector<HTMLElement>("#df-fields-count");
  const addTypeEl = root.querySelector<HTMLSelectElement>("#df-new-field-type");
  const addBtn = root.querySelector<HTMLButtonElement>("[data-df-add-field]");
  const syncJsonBtn = root.querySelector<HTMLButtonElement>("[data-df-sync-from-json]");
  const statusEl = root.querySelector<HTMLElement>("#df-builder-status");

  if (!fieldsJsonEl || !labelsJsonEl || !listEl) {
    return () => {};
  }

  const ac = new AbortController();
  const { signal } = ac;
  let rawOverride = false;

  function readLocalizedCopy(): Record<LanguageCode, { title: string; body: string }> {
    const out: Record<LanguageCode, { title: string; body: string }> = {
      en: { title: "", body: "" },
      es: { title: "", body: "" },
      ar: { title: "", body: "" },
      bn: { title: "", body: "" },
    };
    for (const lang of LANGUAGES) {
      const titleInput = root.querySelector<HTMLInputElement>(`#df-title-${lang.code}`);
      const bodyInput = root.querySelector<HTMLTextAreaElement>(`#df-body-${lang.code}`);
      out[lang.code] = {
        title: titleInput?.value ?? "",
        body: bodyInput?.value ?? "",
      };
    }
    return out;
  }

  function writeLocalizedCopy(copy: ReturnType<typeof parseBuilderState>["labels"]): void {
    for (const lang of LANGUAGES) {
      const entry = copy[lang.code];
      const titleInput = root.querySelector<HTMLInputElement>(`#df-title-${lang.code}`);
      const bodyInput = root.querySelector<HTMLTextAreaElement>(`#df-body-${lang.code}`);
      if (titleInput) titleInput.value = entry.title;
      if (bodyInput) bodyInput.value = entry.body;
    }
  }

  function syncToTextareas(fields: readonly FormFieldModel[]): void {
    const { fieldsJson, labelsJson } = serializeBuilderState(fields, readLocalizedCopy());
    fieldsJsonEl!.value = fieldsJson;
    labelsJsonEl!.value = labelsJson;
    if (countEl) {
      countEl.textContent = String(fields.length);
    }
  }

  const initialParsed = parseBuilderState(fieldsJsonEl.value, labelsJsonEl.value);
  writeLocalizedCopy(initialParsed.labels);

  const store = createFieldsStore(initialParsed.fields, (nextFields) => {
    rawOverride = false;
    syncToTextareas(nextFields);
  });

  function loadFromTextareas(): void {
    const parsed = parseBuilderState(fieldsJsonEl!.value, labelsJsonEl!.value);
    writeLocalizedCopy(parsed.labels);
    rawOverride = false;
    store.replaceFields(parsed.fields);
    syncToTextareas(parsed.fields);
  }

  listEl.replaceChildren();
  render(h(FieldCardList, { store }), listEl);
  syncToTextareas(initialParsed.fields);

  // Language tabs
  const langTabs = root.querySelectorAll<HTMLElement>("[data-df-lang-tab]");
  const langPanels = root.querySelectorAll<HTMLElement>("[data-df-lang-panel]");
  langTabs.forEach((tab) => {
    tab.addEventListener(
      "click",
      () => {
        const target = tab.getAttribute("data-df-lang-tab");
        langTabs.forEach((t) => {
          t.setAttribute(
            "aria-selected",
            t.getAttribute("data-df-lang-tab") === target ? "true" : "false"
          );
        });
        langPanels.forEach((panel) => {
          panel.hidden = panel.getAttribute("data-df-lang-panel") !== target;
        });
      },
      { signal }
    );
  });

  for (const lang of LANGUAGES) {
    const titleInput = root.querySelector<HTMLInputElement>(`#df-title-${lang.code}`);
    const bodyInput = root.querySelector<HTMLTextAreaElement>(`#df-body-${lang.code}`);
    const onCopyInput = () => {
      rawOverride = false;
      syncToTextareas(store.getFields());
    };
    titleInput?.addEventListener("input", onCopyInput, { signal });
    bodyInput?.addEventListener("input", onCopyInput, { signal });
  }

  addBtn?.addEventListener(
    "click",
    () => {
      const chosenType = addTypeEl ? addTypeEl.value : "text";
      const created = createFieldForType(chosenType, store.getFields().length);
      store.setFields((prev) => [...prev, created]);
      if (statusEl) {
        statusEl.textContent = `Added ${created.type} field (${created.key}).`;
      }
    },
    { signal }
  );

  fieldsJsonEl.addEventListener("input", () => { rawOverride = true; }, { signal });
  labelsJsonEl.addEventListener("input", () => { rawOverride = true; }, { signal });

  syncJsonBtn?.addEventListener(
    "click",
    () => {
      loadFromTextareas();
      if (statusEl) {
        statusEl.textContent = "Loaded field definitions and labels from JSON.";
      }
    },
    { signal }
  );

  form?.addEventListener(
    "submit",
    () => {
      if (!rawOverride) {
        syncToTextareas(store.getFields());
      }
    },
    { signal }
  );

  return () => {
    ac.abort();
    render(null, listEl);
  };
}

export function mountAssignmentForm(form: HTMLElement): () => void {
  const ac = new AbortController();
  const { signal } = ac;

  const scopeSelect = form.querySelector<HTMLSelectElement>("#df-target-scope");
  const scopePanels = form.querySelectorAll<HTMLElement>("[data-df-scope-panel]");
  const templateSelect = form.querySelector<HTMLSelectElement>("#df-template-select");
  const titleInput = form.querySelector<HTMLInputElement>("#df-assignment-title");
  const feeSelect = form.querySelector<HTMLSelectElement>("#df-fee-catalog-id");
  const autoAssess = form.querySelector<HTMLInputElement>("#df-auto-assess-fee");

  function syncScopePanels(): void {
    const scope = scopeSelect ? scopeSelect.value : "school";
    scopePanels.forEach((panel) => {
      const kinds = (panel.getAttribute("data-df-scope-panel") ?? "").split(",");
      panel.hidden = !kinds.includes(scope);
    });
  }

  function syncFeeToggle(): void {
    if (!feeSelect || !autoAssess) return;
    const hasFee = Boolean(feeSelect.value.trim());
    autoAssess.disabled = !hasFee;
    if (!hasFee) {
      autoAssess.checked = false;
    }
  }

  if (scopeSelect) {
    scopeSelect.addEventListener("change", syncScopePanels, { signal });
    syncScopePanels();
  }

  templateSelect?.addEventListener(
    "change",
    () => {
      const selected = templateSelect.options[templateSelect.selectedIndex];
      if (!selected) return;
      const defaultTitle = selected.getAttribute("data-default-title") ?? "";
      const defaultFeeId = selected.getAttribute("data-default-fee-id") ?? "";
      if (titleInput && !titleInput.value.trim() && defaultTitle) {
        titleInput.value = defaultTitle;
      }
      if (feeSelect && !feeSelect.value && defaultFeeId) {
        feeSelect.value = defaultFeeId;
        syncFeeToggle();
      }
    },
    { signal }
  );

  if (feeSelect) {
    feeSelect.addEventListener("change", syncFeeToggle, { signal });
    syncFeeToggle();
  }

  return () => ac.abort();
}
