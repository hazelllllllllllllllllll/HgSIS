export const FIELD_TYPES = [
  { value: "checkbox", label: "Checkbox (consent / check)" },
  { value: "yes_no", label: "Yes / No choice" },
  { value: "text", label: "Short or long text" },
  { value: "date", label: "Date picker" },
  { value: "select", label: "Dropdown select" },
  { value: "emergency_contact", label: "Emergency contact details" },
  { value: "attestation", label: "Attestation statement" },
] as const;

export type FieldType = (typeof FIELD_TYPES)[number]["value"];

export const LANGUAGES = [
  { code: "en", label: "English (en)", rtl: false },
  { code: "es", label: "Spanish (es)", rtl: false },
  { code: "ar", label: "Arabic (ar)", rtl: true },
  { code: "bn", label: "Bengali (bn)", rtl: false },
] as const;

export type LanguageCode = (typeof LANGUAGES)[number]["code"];

export interface FormFieldModel {
  id: number;
  key: string;
  type: FieldType;
  required: boolean;
  optionsText: string;
  defaultValue: string;
  labels: Record<LanguageCode, string>;
}

export interface LocalizedCopy {
  title: string;
  body: string;
  fields: Record<string, string>;
}

export type LocalizedCopyMap = Record<LanguageCode, LocalizedCopy>;

export interface SerializedFormField {
  key: string;
  type: FieldType;
  required: boolean;
  options?: string[];
  defaultValue?: string;
}

let nextFieldId = 1;

export function allocateFieldId(): number {
  nextFieldId += 1;
  return nextFieldId;
}

export function normalizeKey(raw: unknown, index: number): string {
  const cleaned = String(raw ?? "")
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9_.-]+/g, "_")
    .replace(/^[^a-z0-9]+/, "")
    .slice(0, 64);
  return cleaned || `field_${index + 1}`;
}

function safeJsonParse<T>(raw: string, fallback: T): T {
  if (!raw || !raw.trim()) {
    return fallback;
  }
  try {
    const parsed = JSON.parse(raw) as unknown;
    return parsed !== null && typeof parsed === "object" ? (parsed as T) : fallback;
  } catch {
    return fallback;
  }
}

function isFieldType(val: string): val is FieldType {
  return FIELD_TYPES.some((t) => t.value === val);
}

export function createEmptyLabelsMap(): LocalizedCopyMap {
  return {
    en: { title: "", body: "", fields: {} },
    es: { title: "", body: "", fields: {} },
    ar: { title: "", body: "", fields: {} },
    bn: { title: "", body: "", fields: {} },
  };
}

export function parseBuilderState(
  fieldsJson: string,
  labelsJson: string
): { fields: FormFieldModel[]; labels: LocalizedCopyMap } {
  const rawFields = safeJsonParse<unknown>(fieldsJson, []);
  const parsedFields = Array.isArray(rawFields) ? rawFields : [];
  const rawLabels = safeJsonParse<Record<string, Partial<LocalizedCopy>>>(labelsJson, {});
  const labels = createEmptyLabelsMap();

  for (const lang of LANGUAGES) {
    const src = rawLabels[lang.code] ?? {};
    const fieldLabels = src.fields && typeof src.fields === "object" ? src.fields : {};
    const cleanFieldLabels: Record<string, string> = {};
    for (const [k, v] of Object.entries(fieldLabels)) {
      if (typeof v === "string") {
        cleanFieldLabels[k] = v;
      }
    }
    labels[lang.code] = {
      title: typeof src.title === "string" ? src.title : "",
      body: typeof src.body === "string" ? src.body : "",
      fields: cleanFieldLabels,
    };
  }

  const fields: FormFieldModel[] = parsedFields.map((rawItem, idx) => {
    const item = (rawItem && typeof rawItem === "object" ? rawItem : {}) as Record<string, unknown>;
    const key = normalizeKey(item.key ? item.key : `field_${idx + 1}`, idx);
    const rawType = typeof item.type === "string" ? item.type : "text";
    const type: FieldType = isFieldType(rawType) ? rawType : "text";
    const opts = Array.isArray(item.options) ? item.options.map(String) : [];
    const defaultValue = typeof item.defaultValue === "string" ? item.defaultValue : "";
    const langLabels: Record<LanguageCode, string> = { en: "", es: "", ar: "", bn: "" };
    for (const lang of LANGUAGES) {
      const map = labels[lang.code].fields;
      langLabels[lang.code] = typeof map[key] === "string" ? map[key] : "";
    }
    return {
      id: allocateFieldId(),
      key,
      type,
      required: Boolean(item.required),
      optionsText: opts.join(", "),
      defaultValue,
      labels: langLabels,
    };
  });

  if (fields.length === 0) {
    fields.push({
      id: allocateFieldId(),
      key: "guardian_consent",
      type: "attestation",
      required: true,
      optionsText: "",
      defaultValue: "",
      labels: {
        en: "I have read and agree to this form.",
        es: "",
        ar: "",
        bn: "",
      },
    });
  }

  return { fields, labels };
}

export function createFieldForType(chosenType: string, existingCount: number): FormFieldModel {
  const type: FieldType = isFieldType(chosenType) ? chosenType : "text";
  const nextIdx = existingCount + 1;
  return {
    id: allocateFieldId(),
    key: `${type}_${nextIdx}`,
    type,
    required: type === "attestation" || type === "checkbox",
    optionsText: type === "select" ? "Option 1, Option 2" : "",
    defaultValue: "",
    labels: { en: "", es: "", ar: "", bn: "" },
  };
}

export function moveFieldItem(
  fields: readonly FormFieldModel[],
  index: number,
  delta: -1 | 1
): FormFieldModel[] {
  const target = index + delta;
  if (index < 0 || index >= fields.length || target < 0 || target >= fields.length) {
    return [...fields];
  }
  const next = [...fields];
  const [moved] = next.splice(index, 1);
  next.splice(target, 0, moved);
  return next;
}

export function removeFieldItem(
  fields: readonly FormFieldModel[],
  index: number
): FormFieldModel[] {
  if (fields.length <= 1 || index < 0 || index >= fields.length) {
    return [...fields];
  }
  return fields.filter((_, i) => i !== index);
}

export function serializeBuilderState(
  fields: readonly FormFieldModel[],
  copyByLang: Record<LanguageCode, { title: string; body: string }>
): { fieldsJson: string; labelsJson: string } {
  const serializedFields: SerializedFormField[] = fields.map((f, idx) => {
    const cleanKey = normalizeKey(f.key, idx);
    const obj: SerializedFormField = {
      key: cleanKey,
      type: f.type,
      required: Boolean(f.required),
    };
    if (f.type === "select") {
      obj.options = f.optionsText
        .split(",")
        .map((s) => s.trim())
        .filter((s) => s.length > 0);
    }
    if (f.defaultValue.trim()) {
      obj.defaultValue = f.defaultValue.trim();
    }
    return obj;
  });

  const labelsOut: Record<string, LocalizedCopy> = {};
  for (const lang of LANGUAGES) {
    const entry = copyByLang[lang.code] ?? { title: "", body: "" };
    const fieldMap: Record<string, string> = {};
    fields.forEach((f, idx) => {
      const cleanKey = normalizeKey(f.key, idx);
      const textVal = (f.labels[lang.code] ?? "").trim();
      if (textVal) {
        fieldMap[cleanKey] = textVal;
      }
    });
    const hasAnyContent =
      entry.title.trim().length > 0 ||
      entry.body.trim().length > 0 ||
      Object.keys(fieldMap).length > 0;
    if (lang.code === "en" || hasAnyContent) {
      labelsOut[lang.code] = {
        title: entry.title.trim(),
        body: entry.body.trim(),
        fields: fieldMap,
      };
    }
  }

  return {
    fieldsJson: JSON.stringify(serializedFields, null, 2),
    labelsJson: JSON.stringify(labelsOut, null, 2),
  };
}
