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

export interface PaletteComponentSpec {
  type: FieldType;
  title: string;
  subtitle: string;
  icon: string;
  defaultPromptEn: string;
  defaultOptions: string[];
  defaultRequired: boolean;
}

export const PALETTE_COMPONENTS: readonly PaletteComponentSpec[] = [
  {
    type: "yes_no",
    title: "Yes / No Question",
    subtitle: "Opt-in toggle or simple choice",
    icon: "radio_button_checked",
    defaultPromptEn: "Do you want to participate in this program?",
    defaultOptions: [],
    defaultRequired: true,
  },
  {
    type: "select",
    title: "Dropdown Menu",
    subtitle: "Choose one from a list of options",
    icon: "expand_more",
    defaultPromptEn: "Choose an option",
    defaultOptions: ["Option 1", "Option 2"],
    defaultRequired: true,
  },
  {
    type: "checkbox",
    title: "Checkbox",
    subtitle: "Single acknowledgment or opt-in box",
    icon: "check_circle",
    defaultPromptEn: "I acknowledge and accept this item.",
    defaultOptions: [],
    defaultRequired: true,
  },
  {
    type: "text",
    title: "Text Answer",
    subtitle: "Short note, name, or explanation",
    icon: "short_text",
    defaultPromptEn: "Additional notes or response",
    defaultOptions: [],
    defaultRequired: false,
  },
  {
    type: "date",
    title: "Date Picker",
    subtitle: "Calendar date selection",
    icon: "calendar_month",
    defaultPromptEn: "Select a date",
    defaultOptions: [],
    defaultRequired: false,
  },
  {
    type: "emergency_contact",
    title: "Emergency Contact",
    subtitle: "Contact name and phone number",
    icon: "assignment_ind",
    defaultPromptEn: "Emergency contact name and phone",
    defaultOptions: [],
    defaultRequired: true,
  },
  {
    type: "attestation",
    title: "Agreement Check",
    subtitle: "Required policy consent before signing",
    icon: "verified",
    defaultPromptEn: "I have read and agree to the district policy above.",
    defaultOptions: [],
    defaultRequired: true,
  },
] as const;

export const LANGUAGES = [
  { code: "en", label: "English", shortLabel: "EN", rtl: false },
  { code: "es", label: "Español", shortLabel: "ES", rtl: false },
  { code: "ar", label: "العربية", shortLabel: "AR", rtl: true },
  { code: "bn", label: "বাংলা", shortLabel: "BN", rtl: false },
] as const;

export type LanguageCode = (typeof LANGUAGES)[number]["code"];

export interface FormFieldModel {
  id: number;
  key: string;
  keyAutoSynced?: boolean;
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
    .replace(/_+/g, "_")
    .replace(/_+$/, "")
    .slice(0, 64);
  return cleaned || `field_${index + 1}`;
}

export function slugifyToKey(raw: string, fallback: string): string {
  const cleaned = String(raw ?? "")
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, "_")
    .replace(/^_+/, "")
    .replace(/_+$/, "")
    .slice(0, 60);
  if (cleaned.length >= 2) {
    return cleaned;
  }
  return fallback;
}

export function uniqueFieldKey(
  candidate: string,
  existingKeys: ReadonlySet<string>
): string {
  const base = normalizeKey(candidate, 0);
  if (!existingKeys.has(base)) {
    return base;
  }
  let suffix = 2;
  while (existingKeys.has(`${base}_${suffix}`)) {
    suffix += 1;
  }
  return `${base}_${suffix}`;
}

export function parseOptionsList(optionsText: string): string[] {
  return String(optionsText ?? "")
    .split(",")
    .map((s) => s.trim())
    .filter((s) => s.length > 0);
}

export function joinOptionsList(options: readonly string[]): string {
  return options
    .map((s) => s.replace(/,/g, " ").trim())
    .filter((s) => s.length > 0)
    .join(", ");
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
      keyAutoSynced: false,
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
      keyAutoSynced: false,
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
    keyAutoSynced: true,
    type,
    required: type === "attestation" || type === "checkbox",
    optionsText: type === "select" ? "Option 1, Option 2" : "",
    defaultValue: "",
    labels: { en: "", es: "", ar: "", bn: "" },
  };
}

export function createRichFieldForType(
  chosenType: string,
  existingFields: readonly FormFieldModel[]
): FormFieldModel {
  const type: FieldType = isFieldType(chosenType) ? chosenType : "text";
  const spec =
    PALETTE_COMPONENTS.find((c) => c.type === type) ?? PALETTE_COMPONENTS[0];
  const usedKeys = new Set(existingFields.map((f, idx) => normalizeKey(f.key, idx)));
  const key = uniqueFieldKey(`${type}_${existingFields.length + 1}`, usedKeys);
  return {
    id: allocateFieldId(),
    key,
    keyAutoSynced: true,
    type,
    required: spec.defaultRequired,
    optionsText: spec.defaultOptions.join(", "),
    defaultValue: "",
    labels: {
      en: spec.defaultPromptEn,
      es: "",
      ar: "",
      bn: "",
    },
  };
}

export function insertFieldAt(
  fields: readonly FormFieldModel[],
  field: FormFieldModel,
  targetIndex: number
): FormFieldModel[] {
  const clamped = Math.max(0, Math.min(fields.length, targetIndex));
  const next = [...fields];
  next.splice(clamped, 0, field);
  return next;
}

export function reorderFieldItem(
  fields: readonly FormFieldModel[],
  fromIndex: number,
  toIndex: number
): FormFieldModel[] {
  if (
    fromIndex < 0 ||
    fromIndex >= fields.length ||
    toIndex < 0 ||
    toIndex > fields.length
  ) {
    return [...fields];
  }
  if (fromIndex === toIndex || fromIndex + 1 === toIndex) {
    return [...fields];
  }
  const next = [...fields];
  const [moved] = next.splice(fromIndex, 1);
  const adjustedTarget = fromIndex < toIndex ? toIndex - 1 : toIndex;
  next.splice(adjustedTarget, 0, moved);
  return next;
}

export function duplicateFieldItem(
  fields: readonly FormFieldModel[],
  index: number
): { fields: FormFieldModel[]; insertedId: number } {
  if (index < 0 || index >= fields.length) {
    return { fields: [...fields], insertedId: -1 };
  }
  const src = fields[index];
  const usedKeys = new Set(fields.map((f, idx) => normalizeKey(f.key, idx)));
  const newKey = uniqueFieldKey(`${src.key}_copy`, usedKeys);
  const clone: FormFieldModel = {
    ...src,
    id: allocateFieldId(),
    key: newKey,
    keyAutoSynced: true,
    labels: { ...src.labels },
  };
  return {
    fields: insertFieldAt(fields, clone, index + 1),
    insertedId: clone.id,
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
  const usedKeys = new Set<string>();
  const resolvedKeys: string[] = fields.map((f, idx) => {
    const clean = uniqueFieldKey(normalizeKey(f.key, idx), usedKeys);
    usedKeys.add(clean);
    return clean;
  });

  const serializedFields: SerializedFormField[] = fields.map((f, idx) => {
    const cleanKey = resolvedKeys[idx];
    const obj: SerializedFormField = {
      key: cleanKey,
      type: f.type,
      required: Boolean(f.required),
    };
    if (f.type === "select") {
      obj.options = parseOptionsList(f.optionsText);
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
      const cleanKey = resolvedKeys[idx];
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
