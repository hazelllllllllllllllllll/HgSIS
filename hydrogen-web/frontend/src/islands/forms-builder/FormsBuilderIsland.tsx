import { h, render } from "preact";
import { useEffect, useState } from "preact/hooks";
import {
  createRichFieldForType,
  duplicateFieldItem,
  FIELD_TYPES,
  insertFieldAt,
  joinOptionsList,
  LANGUAGES,
  moveFieldItem,
  normalizeKey,
  PALETTE_COMPONENTS,
  parseBuilderState,
  parseOptionsList,
  removeFieldItem,
  reorderFieldItem,
  serializeBuilderState,
  slugifyToKey,
  uniqueFieldKey,
  type FieldType,
  type FormFieldModel,
  type LanguageCode,
} from "./schema";

type DragPayload =
  | { kind: "palette"; fieldType: FieldType }
  | { kind: "canvas"; fromIndex: number };

type CopyByLang = Record<LanguageCode, { title: string; body: string }>;

function iconNode(name: string, extraClass = "") {
  return (
    <span
      class={`icon${extraClass ? ` ${extraClass}` : ""}`}
      data-icon={name}
      aria-hidden="true"
    />
  );
}

function componentSpecFor(type: FieldType) {
  return (
    PALETTE_COMPONENTS.find((c) => c.type === type) ?? PALETTE_COMPONENTS[0]
  );
}

function fieldDisplayPrompt(
  field: FormFieldModel,
  lang: LanguageCode
): string {
  const exact = (field.labels[lang] ?? "").trim();
  if (exact) return exact;
  const en = (field.labels.en ?? "").trim();
  if (en) return en;
  return componentSpecFor(field.type).defaultPromptEn;
}

/** Realistic, interactive-looking preview of how each field looks to families. */
function FieldLivePreview({
  field,
  lang,
  interactive,
}: {
  field: FormFieldModel;
  lang: LanguageCode;
  interactive: boolean;
}) {
  const prompt = fieldDisplayPrompt(field, lang);
  const options = parseOptionsList(field.optionsText);
  const reqStar = field.required ? (
    <span class="df-req-star" aria-hidden="true">
      {" "}
      *
    </span>
  ) : null;

  if (field.type === "yes_no") {
    return (
      <div class="df-pv-field">
        <p class="df-pv-label">
          {prompt}
          {reqStar}
        </p>
        <div class="df-pv-pills">
          <label class="df-pv-pill">
            <input
              type="radio"
              name={`pv_${field.id}`}
              disabled={!interactive}
            />
            <span>Yes</span>
          </label>
          <label class="df-pv-pill">
            <input
              type="radio"
              name={`pv_${field.id}`}
              disabled={!interactive}
            />
            <span>No</span>
          </label>
        </div>
      </div>
    );
  }

  if (field.type === "select") {
    return (
      <div class="df-pv-field">
        <p class="df-pv-label">
          {prompt}
          {reqStar}
        </p>
        <select class="df-pv-select" disabled={!interactive}>
          <option value="">-- Select an option --</option>
          {(options.length > 0 ? options : ["Option 1", "Option 2"]).map(
            (opt, idx) => (
              <option key={idx} value={opt}>
                {opt}
              </option>
            )
          )}
        </select>
      </div>
    );
  }

  if (field.type === "checkbox") {
    return (
      <div class="df-pv-field">
        <label class="df-pv-check">
          <input type="checkbox" disabled={!interactive} />
          <span>
            {prompt}
            {reqStar}
          </span>
        </label>
      </div>
    );
  }

  if (field.type === "attestation") {
    return (
      <div class="df-pv-attest">
        <label class="df-pv-check">
          <input type="checkbox" disabled={!interactive} />
          <span>
            {prompt}
            {reqStar}
          </span>
        </label>
      </div>
    );
  }

  if (field.type === "date") {
    return (
      <div class="df-pv-field">
        <p class="df-pv-label">
          {prompt}
          {reqStar}
        </p>
        <input
          type="date"
          class="df-pv-input df-pv-input--short"
          disabled={!interactive}
        />
      </div>
    );
  }

  if (field.type === "emergency_contact") {
    return (
      <div class="df-pv-field">
        <p class="df-pv-label">
          {prompt}
          {reqStar}
        </p>
        <div class="df-pv-two">
          <input
            type="text"
            class="df-pv-input"
            placeholder="Contact full name"
            disabled={!interactive}
          />
          <input
            type="tel"
            class="df-pv-input"
            placeholder="Phone number"
            disabled={!interactive}
          />
        </div>
      </div>
    );
  }

  return (
    <div class="df-pv-field">
      <p class="df-pv-label">
        {prompt}
        {reqStar}
      </p>
      <input
        type="text"
        class="df-pv-input"
        placeholder="Parent or guardian answer..."
        disabled={!interactive}
      />
    </div>
  );
}

interface DesignerProps {
  initialFields: FormFieldModel[];
  initialCopy: CopyByLang;
  isEdit: boolean;
  onSync: (fields: readonly FormFieldModel[], copy: CopyByLang) => void;
  onTitleSlugSuggestion: (suggestedKey: string) => void;
  onStatus: (msg: string) => void;
}

function VisualFormDesigner({
  initialFields,
  initialCopy,
  isEdit,
  onSync,
  onTitleSlugSuggestion,
  onStatus,
}: DesignerProps) {
  const [fields, setFields] = useState<FormFieldModel[]>(initialFields);
  const [copy, setCopy] = useState<CopyByLang>(initialCopy);
  const [activeLang, setActiveLang] = useState<LanguageCode>("en");
  const [selectedId, setSelectedId] = useState<number>(
    initialFields[0]?.id ?? -1
  );
  const [previewMode, setPreviewMode] = useState<boolean>(false);
  const [dragState, setDragState] = useState<DragPayload | null>(null);
  const [dropSlot, setDropSlot] = useState<number | null>(null);

  useEffect(() => {
    onSync(fields, copy);
  }, [fields, copy, onSync]);

  const selectedIndex = fields.findIndex((f) => f.id === selectedId);
  const selectedField = selectedIndex >= 0 ? fields[selectedIndex] : null;
  const activeLangSpec =
    LANGUAGES.find((l) => l.code === activeLang) ?? LANGUAGES[0];

  function updateCopy(
    lang: LanguageCode,
    patch: Partial<{ title: string; body: string }>
  ) {
    setCopy((prev) => {
      const next = {
        ...prev,
        [lang]: { ...prev[lang], ...patch },
      };
      if (!isEdit && lang === "en" && patch.title !== undefined) {
        onTitleSlugSuggestion(slugifyToKey(patch.title, ""));
      }
      return next;
    });
  }

  function addComponentAt(type: FieldType, targetIndex: number) {
    const created = createRichFieldForType(type, fields);
    setFields((prev) => insertFieldAt(prev, created, targetIndex));
    setSelectedId(created.id);
    setPreviewMode(false);
    onStatus(`Added ${componentSpecFor(type).title} to form.`);
  }

  function updateField(id: number, updater: (f: FormFieldModel) => FormFieldModel) {
    setFields((prev) => prev.map((item) => (item.id === id ? updater(item) : item)));
  }

  function handleLabelChange(field: FormFieldModel, lang: LanguageCode, value: string) {
    setFields((prev) => {
      const others = new Set(
        prev
          .filter((item) => item.id !== field.id)
          .map((item, idx) => normalizeKey(item.key, idx))
      );
      return prev.map((item) => {
        if (item.id !== field.id) return item;
        const nextLabels = { ...item.labels, [lang]: value };
        let nextKey = item.key;
        if (lang === "en" && item.keyAutoSynced && value.trim().length >= 2) {
          nextKey = uniqueFieldKey(slugifyToKey(value, item.key), others);
        }
        return { ...item, key: nextKey, labels: nextLabels };
      });
    });
  }

  function handleDropAt(slotIndex: number, e: DragEvent) {
    e.preventDefault();
    e.stopPropagation();

    let payload = dragState;
    if (!payload && e.dataTransfer) {
      const paletteType = e.dataTransfer.getData("application/x-df-palette");
      const canvasIdx = e.dataTransfer.getData("application/x-df-canvas");
      if (paletteType) {
        payload = { kind: "palette", fieldType: paletteType as FieldType };
      } else if (canvasIdx !== "") {
        payload = { kind: "canvas", fromIndex: Number(canvasIdx) };
      }
    }

    if (payload?.kind === "palette") {
      addComponentAt(payload.fieldType, slotIndex);
    } else if (payload?.kind === "canvas") {
      setFields((prev) => reorderFieldItem(prev, payload!.fromIndex, slotIndex));
      onStatus("Reordered form field.");
    }

    setDragState(null);
    setDropSlot(null);
  }

  function handleDragOverSlot(slotIndex: number, e: DragEvent) {
    e.preventDefault();
    if (e.dataTransfer) {
      e.dataTransfer.dropEffect =
        dragState?.kind === "canvas" ? "move" : "copy";
    }
    if (dropSlot !== slotIndex) {
      setDropSlot(slotIndex);
    }
  }

  function handleRemoveField(index: number) {
    if (fields.length <= 1) return;
    const removedId = fields[index].id;
    const next = removeFieldItem(fields, index);
    setFields(next);
    if (selectedId === removedId) {
      setSelectedId(next[Math.min(index, next.length - 1)]?.id ?? -1);
    }
    onStatus("Removed field.");
  }

  function handleDuplicateField(index: number) {
    const { fields: next, insertedId } = duplicateFieldItem(fields, index);
    setFields(next);
    if (insertedId > 0) {
      setSelectedId(insertedId);
    }
    onStatus("Duplicated field.");
  }

  // Dropdown choice editor helpers
  function renderChoiceRows(field: FormFieldModel) {
    const rawItems = field.optionsText.length > 0
      ? field.optionsText.split(",").map((s) => s.trim())
      : ["Option 1", "Option 2"];
    const items = rawItems.length > 0 ? rawItems : ["Option 1"];

    return (
      <div class="df-choices-editor">
        <div class="df-choices-editor__head">
          <span class="app-field__label">Dropdown choices</span>
          <button
            type="button"
            class="app-button app-button--text"
            onClick={() => {
              const next = [...items, `Option ${items.length + 1}`];
              updateField(field.id, (f) => ({
                ...f,
                optionsText: joinOptionsList(next),
              }));
            }}
          >
            {iconNode("add")}
            <span>Add choice</span>
          </button>
        </div>
        <div class="df-choices-editor__rows">
          {items.map((opt, idx) => (
            <div key={idx} class="df-choice-row">
              <input
                type="text"
                class="app-field__input"
                value={opt}
                aria-label={`Choice ${idx + 1}`}
                placeholder={`Choice ${idx + 1}`}
                onInput={(e) => {
                  const val = (e.currentTarget as HTMLInputElement).value.replace(/,/g, " ");
                  const next = items.map((x, i) => (i === idx ? val : x));
                  updateField(field.id, (f) => ({
                    ...f,
                    optionsText: next.join(", "),
                  }));
                }}
              />
              <button
                type="button"
                class="df-icon-btn"
                title="Remove choice"
                aria-label={`Remove choice ${idx + 1}`}
                disabled={items.length <= 1}
                onClick={() => {
                  const next = items.filter((_, i) => i !== idx);
                  updateField(field.id, (f) => ({
                    ...f,
                    optionsText: joinOptionsList(next),
                  }));
                }}
              >
                {iconNode("close")}
              </button>
            </div>
          ))}
        </div>
      </div>
    );
  }

  return (
    <div class={`df-studio${previewMode ? " df-studio--preview" : ""}`}>
      {/* ---- LEFT RAIL: DRAGGABLE COMPONENT PALETTE ---- */}
      {!previewMode && (
        <aside class="df-palette" aria-label="Form components">
          <div class="df-pane-head">
            <h2 class="df-pane-head__title">Components</h2>
            <span class="df-pane-head__hint">Drag onto form or click +</span>
          </div>
          <div class="df-palette__list">
            {PALETTE_COMPONENTS.map((comp) => (
              <div
                key={comp.type}
                class="df-palette-item"
                draggable
                onDragStart={(e: DragEvent) => {
                  setDragState({ kind: "palette", fieldType: comp.type });
                  if (e.dataTransfer) {
                    e.dataTransfer.effectAllowed = "copy";
                    e.dataTransfer.setData("application/x-df-palette", comp.type);
                    e.dataTransfer.setData("text/plain", comp.title);
                  }
                }}
                onDragEnd={() => {
                  setDragState(null);
                  setDropSlot(null);
                }}
              >
                <span class="df-palette-item__icon">
                  {iconNode(comp.icon)}
                </span>
                <div class="df-palette-item__text">
                  <span class="df-palette-item__title">{comp.title}</span>
                  <span class="df-palette-item__sub">{comp.subtitle}</span>
                </div>
                <button
                  type="button"
                  class="df-palette-item__add"
                  title={`Add ${comp.title}`}
                  aria-label={`Add ${comp.title}`}
                  onClick={() => addComponentAt(comp.type, fields.length)}
                >
                  {iconNode("add")}
                </button>
              </div>
            ))}
          </div>
        </aside>
      )}

      {/* ---- CENTER STAGE: LIVE INTERACTIVE FORM CANVAS ---- */}
      <section class="df-canvas-pane" aria-label="Visual form canvas">
        <div class="df-canvas-bar">
          <div class="df-canvas-langs" role="tablist" aria-label="Editing language">
            {LANGUAGES.map((l) => (
              <button
                key={l.code}
                type="button"
                role="tab"
                class={`df-canvas-lang${activeLang === l.code ? " df-canvas-lang--active" : ""}`}
                aria-selected={activeLang === l.code ? "true" : "false"}
                onClick={() => setActiveLang(l.code)}
              >
                {l.label}
              </button>
            ))}
          </div>
          <div class="df-canvas-bar__right">
            <span class="df-canvas-count b3c-num">
              {fields.length} {fields.length === 1 ? "item" : "items"}
            </span>
            <button
              type="button"
              class={`app-button ${previewMode ? "app-button--main" : "app-button--standard"}`}
              onClick={() => setPreviewMode((p) => !p)}
            >
              {iconNode(previewMode ? "edit" : "visibility")}
              <span>{previewMode ? "Back to Designer" : "Parent Preview"}</span>
            </button>
          </div>
        </div>

        <div
          class={`df-sheet${activeLangSpec.rtl ? " df-sheet--rtl" : ""}`}
          dir={activeLangSpec.rtl ? "rtl" : "ltr"}
          onDragOver={(e: DragEvent) => {
            if (!previewMode && dragState) {
              e.preventDefault();
            }
          }}
        >
          {/* Sheet Header: Inline Form Title + Instructions */}
          <div class="df-sheet__header">
            {previewMode ? (
              <div>
                <h2 class="df-sheet__preview-title">
                  {copy[activeLang].title || copy.en.title || "Untitled Form"}
                </h2>
                {(copy[activeLang].body || copy.en.body) && (
                  <p class="df-sheet__preview-body">
                    {copy[activeLang].body || copy.en.body}
                  </p>
                )}
              </div>
            ) : (
              <div class="df-sheet__header-inputs">
                <input
                  type="text"
                  class="df-sheet__title-input"
                  maxLength={200}
                  value={copy[activeLang].title}
                  placeholder={
                    activeLang === "en"
                      ? "Form title (e.g. 1:1 Device Take-Home Program)"
                      : `Form title in ${activeLangSpec.label} (optional)`
                  }
                  aria-label={`Form title (${activeLangSpec.label})`}
                  onInput={(e) =>
                    updateCopy(activeLang, {
                      title: (e.currentTarget as HTMLInputElement).value,
                    })
                  }
                />
                <textarea
                  class="df-sheet__body-input"
                  rows={2}
                  value={copy[activeLang].body}
                  placeholder={
                    activeLang === "en"
                      ? "Add a short explanation or policy summary shown to families at the top of this form..."
                      : `Instructions in ${activeLangSpec.label} (optional)...`
                  }
                  aria-label={`Form instructions (${activeLangSpec.label})`}
                  onInput={(e) =>
                    updateCopy(activeLang, {
                      body: (e.currentTarget as HTMLTextAreaElement).value,
                    })
                  }
                />
              </div>
            )}
          </div>

          {/* Canvas Blocks with Drag-and-Drop Insertion Slots */}
          <div class="df-sheet__blocks">
            {fields.map((field, index) => {
              const isSelected = !previewMode && field.id === selectedId;
              const isDraggingThis =
                dragState?.kind === "canvas" && dragState.fromIndex === index;
              const spec = componentSpecFor(field.type);

              return (
                <div key={field.id}>
                  {!previewMode && (
                    <div
                      class={`df-drop-slot${dropSlot === index ? " df-drop-slot--active" : ""}${dragState ? " df-drop-slot--armed" : ""}`}
                      onDragOver={(e: DragEvent) => handleDragOverSlot(index, e)}
                      onDragLeave={() => {
                        if (dropSlot === index) setDropSlot(null);
                      }}
                      onDrop={(e: DragEvent) => handleDropAt(index, e)}
                    >
                      {dropSlot === index && (
                        <span class="df-drop-slot__pill">Drop here</span>
                      )}
                    </div>
                  )}

                  <div
                    class={`df-canvas-block${isSelected ? " df-canvas-block--selected" : ""}${isDraggingThis ? " df-canvas-block--dragging" : ""}${previewMode ? " df-canvas-block--preview" : ""}`}
                    draggable={!previewMode}
                    onClick={() => {
                      if (!previewMode) setSelectedId(field.id);
                    }}
                    onDragStart={(e: DragEvent) => {
                      if (previewMode) return;
                      setDragState({ kind: "canvas", fromIndex: index });
                      setSelectedId(field.id);
                      if (e.dataTransfer) {
                        e.dataTransfer.effectAllowed = "move";
                        e.dataTransfer.setData(
                          "application/x-df-canvas",
                          String(index)
                        );
                      }
                    }}
                    onDragOver={(e: DragEvent) => {
                      if (previewMode || !dragState) return;
                      e.preventDefault();
                      const rect = (
                        e.currentTarget as HTMLElement
                      ).getBoundingClientRect();
                      const isBottomHalf =
                        e.clientY > rect.top + rect.height / 2;
                      const slot = isBottomHalf ? index + 1 : index;
                      if (dropSlot !== slot) setDropSlot(slot);
                    }}
                    onDrop={(e: DragEvent) => {
                      if (previewMode) return;
                      const rect = (
                        e.currentTarget as HTMLElement
                      ).getBoundingClientRect();
                      const isBottomHalf =
                        e.clientY > rect.top + rect.height / 2;
                      handleDropAt(isBottomHalf ? index + 1 : index, e);
                    }}
                    onDragEnd={() => {
                      setDragState(null);
                      setDropSlot(null);
                    }}
                  >
                    {!previewMode && (
                      <div class="df-canvas-block__bar">
                        <span
                          class="df-canvas-block__drag"
                          title="Drag to reorder"
                        >
                          {iconNode("swap_vert")}
                          <span class="df-canvas-block__type">
                            {spec.title}
                          </span>
                        </span>
                        <div
                          class="df-canvas-block__actions"
                          onClick={(e) => e.stopPropagation()}
                        >
                          <button
                            type="button"
                            class="df-icon-btn"
                            title="Move up"
                            aria-label="Move field up"
                            disabled={index === 0}
                            onClick={() =>
                              setFields((prev) => moveFieldItem(prev, index, -1))
                            }
                          >
                            {iconNode("arrow_upward")}
                          </button>
                          <button
                            type="button"
                            class="df-icon-btn"
                            title="Move down"
                            aria-label="Move field down"
                            disabled={index === fields.length - 1}
                            onClick={() =>
                              setFields((prev) => moveFieldItem(prev, index, 1))
                            }
                          >
                            {iconNode("arrow_downward")}
                          </button>
                          <button
                            type="button"
                            class="df-icon-btn"
                            title="Duplicate"
                            aria-label="Duplicate field"
                            onClick={() => handleDuplicateField(index)}
                          >
                            {iconNode("content_copy")}
                          </button>
                          <button
                            type="button"
                            class="df-icon-btn df-icon-btn--danger"
                            title="Delete"
                            aria-label="Delete field"
                            disabled={fields.length <= 1}
                            onClick={() => handleRemoveField(index)}
                          >
                            {iconNode("delete")}
                          </button>
                        </div>
                      </div>
                    )}

                    <FieldLivePreview
                      field={field}
                      lang={activeLang}
                      interactive={previewMode}
                    />
                  </div>
                </div>
              );
            })}

            {/* Final drop zone at bottom of canvas */}
            {!previewMode && (
              <div
                class={`df-drop-tail${dropSlot === fields.length ? " df-drop-tail--active" : ""}${dragState ? " df-drop-tail--armed" : ""}`}
                onDragOver={(e: DragEvent) =>
                  handleDragOverSlot(fields.length, e)
                }
                onDragLeave={() => {
                  if (dropSlot === fields.length) setDropSlot(null);
                }}
                onDrop={(e: DragEvent) => handleDropAt(fields.length, e)}
              >
                {iconNode("add")}
                <span>
                  {dragState
                    ? "Drop component here to add it to the end"
                    : "Drag any component from the left to add it here"}
                </span>
              </div>
            )}
          </div>

          {/* Realistic signature footer preview */}
          <div class="df-sheet__sig-preview">
            <span class="df-sheet__sig-label">
              {iconNode("verified")} Parent / Guardian Electronic Signature
            </span>
            <div class="df-sheet__sig-box">
              Families type their full legal name and submit on mobile or desktop
            </div>
          </div>
        </div>
      </section>

      {/* ---- RIGHT RAIL: SELECTED FIELD INSPECTOR ---- */}
      {!previewMode && (
        <aside class="df-inspector" aria-label="Field inspector">
          <div class="df-pane-head">
            <h2 class="df-pane-head__title">Field Properties</h2>
            {selectedField && (
              <span class="df-pane-head__badge">
                {componentSpecFor(selectedField.type).title}
              </span>
            )}
          </div>

          {!selectedField ? (
            <div class="df-inspector__empty">
              Click any question on the form to edit its label, options, and settings.
            </div>
          ) : (
            <div class="df-inspector__body">
              <div class="app-field">
                <label class="app-field__label" htmlFor="df-insp-prompt">
                  Question / Label ({activeLangSpec.label})
                </label>
                <textarea
                  id="df-insp-prompt"
                  class="df-textarea"
                  rows={3}
                  maxLength={240}
                  dir={activeLangSpec.rtl ? "rtl" : undefined}
                  value={selectedField.labels[activeLang] ?? ""}
                  placeholder="Type the question families will see..."
                  onInput={(e) =>
                    handleLabelChange(
                      selectedField,
                      activeLang,
                      (e.currentTarget as HTMLTextAreaElement).value
                    )
                  }
                />
              </div>

              <label class="app-check df-inspector__check">
                <input
                  type="checkbox"
                  checked={selectedField.required}
                  onChange={(e) => {
                    const checked = (e.currentTarget as HTMLInputElement).checked;
                    updateField(selectedField.id, (f) => ({
                      ...f,
                      required: checked,
                    }));
                  }}
                />
                <span>Required before signing</span>
              </label>

              {selectedField.type === "select" &&
                renderChoiceRows(selectedField)}

              <div class="app-field">
                <label class="app-field__label" htmlFor="df-insp-type">
                  Component type
                </label>
                <select
                  id="df-insp-type"
                  class="app-field__select"
                  value={selectedField.type}
                  onChange={(e) => {
                    const nextType = (e.currentTarget as HTMLSelectElement)
                      .value as FieldType;
                    updateField(selectedField.id, (f) => ({
                      ...f,
                      type: nextType,
                      optionsText:
                        nextType === "select" && !f.optionsText.trim()
                          ? "Option 1, Option 2"
                          : f.optionsText,
                    }));
                  }}
                >
                  {FIELD_TYPES.map((t) => (
                    <option key={t.value} value={t.value}>
                      {t.label}
                    </option>
                  ))}
                </select>
              </div>

              <details class="df-disclosure">
                <summary>Other language labels (es / ar / bn)</summary>
                <div class="df-disclosure__body df-inspector__langs">
                  {LANGUAGES.filter((l) => l.code !== activeLang).map((l) => (
                    <div key={l.code} class="app-field">
                      <label
                        class="app-field__label"
                        htmlFor={`df-insp-lang-${l.code}`}
                      >
                        {l.label}
                      </label>
                      <input
                        id={`df-insp-lang-${l.code}`}
                        type="text"
                        class="app-field__input"
                        maxLength={240}
                        dir={l.rtl ? "rtl" : undefined}
                        value={selectedField.labels[l.code] ?? ""}
                        onInput={(e) =>
                          handleLabelChange(
                            selectedField,
                            l.code,
                            (e.currentTarget as HTMLInputElement).value
                          )
                        }
                      />
                    </div>
                  ))}
                </div>
              </details>

              <details class="df-disclosure">
                <summary>Advanced field settings</summary>
                <div class="df-disclosure__body df-inspector__langs">
                  <div class="app-field">
                    <label class="app-field__label" htmlFor="df-insp-key">
                      Internal field key
                    </label>
                    <input
                      id="df-insp-key"
                      type="text"
                      class="app-field__input df-code-key"
                      maxLength={64}
                      value={selectedField.key}
                      onInput={(e) => {
                        const val = (e.currentTarget as HTMLInputElement).value;
                        updateField(selectedField.id, (f) => ({
                          ...f,
                          key: val,
                          keyAutoSynced: false,
                        }));
                      }}
                    />
                  </div>
                  <div class="app-field">
                    <label class="app-field__label" htmlFor="df-insp-def">
                      Default value (optional)
                    </label>
                    <input
                      id="df-insp-def"
                      type="text"
                      class="app-field__input"
                      maxLength={200}
                      value={selectedField.defaultValue}
                      onInput={(e) => {
                        const val = (e.currentTarget as HTMLInputElement).value;
                        updateField(selectedField.id, (f) => ({
                          ...f,
                          defaultValue: val,
                        }));
                      }}
                    />
                  </div>
                </div>
              </details>
            </div>
          )}
        </aside>
      )}
    </div>
  );
}

export function mountTemplateBuilder(root: HTMLElement): () => void {
  const form = root.closest("form");
  const studioEl = root.querySelector<HTMLElement>("#df-visual-studio");
  const fieldsJsonEl = root.querySelector<HTMLTextAreaElement>(
    "#df-fields-schema-json"
  );
  const labelsJsonEl = root.querySelector<HTMLTextAreaElement>(
    "#df-labels-json"
  );
  const templateKeyEl = root.querySelector<HTMLInputElement>("#df-tpl-key");
  const statusEl = root.querySelector<HTMLElement>("#df-builder-status");

  if (!fieldsJsonEl || !labelsJsonEl || !studioEl) {
    return () => {};
  }

  const isEdit = studioEl.getAttribute("data-df-is-edit") === "true";
  const ac = new AbortController();
  const { signal } = ac;
  let userEditedTemplateKey =
    isEdit || Boolean(templateKeyEl?.value.trim());

  templateKeyEl?.addEventListener(
    "input",
    () => {
      userEditedTemplateKey = true;
    },
    { signal }
  );

  function readHiddenInputs(): CopyByLang {
    const out: CopyByLang = {
      en: { title: "", body: "" },
      es: { title: "", body: "" },
      ar: { title: "", body: "" },
      bn: { title: "", body: "" },
    };
    for (const lang of LANGUAGES) {
      const tEl = root.querySelector<HTMLInputElement>(`#df-title-${lang.code}`);
      const bEl = root.querySelector<HTMLTextAreaElement>(
        `#df-body-${lang.code}`
      );
      out[lang.code] = {
        title: tEl?.value ?? "",
        body: bEl?.value ?? "",
      };
    }
    return out;
  }

  function writeHiddenInputs(copy: CopyByLang): void {
    for (const lang of LANGUAGES) {
      const tEl = root.querySelector<HTMLInputElement>(`#df-title-${lang.code}`);
      const bEl = root.querySelector<HTMLTextAreaElement>(
        `#df-body-${lang.code}`
      );
      if (tEl) tEl.value = copy[lang.code].title;
      if (bEl) bEl.value = copy[lang.code].body;
    }
  }

  const parsed = parseBuilderState(fieldsJsonEl.value, labelsJsonEl.value);
  const fromDom = readHiddenInputs();
  const initialCopy: CopyByLang = {
    en: {
      title: fromDom.en.title || parsed.labels.en.title,
      body: fromDom.en.body || parsed.labels.en.body,
    },
    es: {
      title: fromDom.es.title || parsed.labels.es.title,
      body: fromDom.es.body || parsed.labels.es.body,
    },
    ar: {
      title: fromDom.ar.title || parsed.labels.ar.title,
      body: fromDom.ar.body || parsed.labels.ar.body,
    },
    bn: {
      title: fromDom.bn.title || parsed.labels.bn.title,
      body: fromDom.bn.body || parsed.labels.bn.body,
    },
  };

  let latestFields: readonly FormFieldModel[] = parsed.fields;
  let latestCopy: CopyByLang = initialCopy;

  function syncToForm(fields: readonly FormFieldModel[], copy: CopyByLang): void {
    latestFields = fields;
    latestCopy = copy;
    writeHiddenInputs(copy);
    const { fieldsJson, labelsJson } = serializeBuilderState(fields, copy);
    fieldsJsonEl!.value = fieldsJson;
    labelsJsonEl!.value = labelsJson;
  }

  studioEl.replaceChildren();
  render(
    h(VisualFormDesigner, {
      initialFields: parsed.fields,
      initialCopy,
      isEdit,
      onSync: syncToForm,
      onTitleSlugSuggestion: (suggested) => {
        if (!userEditedTemplateKey && templateKeyEl && suggested) {
          templateKeyEl.value = suggested;
        }
      },
      onStatus: (msg) => {
        if (statusEl) statusEl.textContent = msg;
      },
    }),
    studioEl
  );

  form?.addEventListener(
    "submit",
    (e) => {
      syncToForm(latestFields, latestCopy);
      if (!latestCopy.en.title.trim()) {
        e.preventDefault();
        if (statusEl) {
          statusEl.textContent = "Please enter an English form title at the top of the form canvas before saving.";
        }
        const titleBox = studioEl.querySelector<HTMLInputElement>(
          ".df-sheet__title-input"
        );
        titleBox?.focus();
        return;
      }
      if (!isEdit && templateKeyEl && !templateKeyEl.value.trim()) {
        templateKeyEl.value = slugifyToKey(latestCopy.en.title, "custom_form");
      }
    },
    { signal }
  );

  return () => {
    ac.abort();
    render(null, studioEl);
  };
}

export function mountAssignmentForm(form: HTMLElement): () => void {
  const ac = new AbortController();
  const { signal } = ac;

  const scopeSelect = form.querySelector<HTMLSelectElement>("#df-target-scope");
  const scopePanels = form.querySelectorAll<HTMLElement>("[data-df-scope-panel]");
  const templateSelect = form.querySelector<HTMLSelectElement>(
    "#df-template-select"
  );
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
