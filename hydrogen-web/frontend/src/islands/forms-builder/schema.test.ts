import { describe, expect, it } from "vitest";
import {
  createFieldForType,
  moveFieldItem,
  normalizeKey,
  parseBuilderState,
  removeFieldItem,
  serializeBuilderState,
} from "./schema";

describe("Forms Builder schema & localization logic", () => {
  it("normalizes keys cleanly and falls back to indexed field name", () => {
    expect(normalizeKey(" Emergency Phone! #1 ", 0)).toBe("emergency_phone_1");
    expect(normalizeKey("!!!", 2)).toBe("field_3");
  });

  it("seeds a default guardian_consent attestation when initial JSON is empty", () => {
    const parsed = parseBuilderState("[]", "{}");
    expect(parsed.fields).toHaveLength(1);
    expect(parsed.fields[0].key).toBe("guardian_consent");
    expect(parsed.fields[0].type).toBe("attestation");
    expect(parsed.fields[0].required).toBe(true);
    expect(parsed.fields[0].labels.en).toContain("agree");
  });

  it("adds, moves, removes (keeping >= 1), and serializes select options + multilingual labels", () => {
    const f1 = createFieldForType("select", 0);
    f1.key = "bus_choice";
    f1.optionsText = "Bus A, Bus B, , Parent Pickup ";
    f1.labels.en = "Transportation";
    f1.labels.ar = "المواصلات";

    const f2 = createFieldForType("checkbox", 1);
    f2.key = "photo_ok";
    f2.labels.en = "Photo release";

    const reordered = moveFieldItem([f1, f2], 1, -1);
    expect(reordered.map((f) => f.key)).toEqual(["photo_ok", "bus_choice"]);

    const { fieldsJson, labelsJson } = serializeBuilderState(reordered, {
      en: { title: "Field Trip", body: "Please sign." },
      es: { title: "", body: "" },
      ar: { title: "رحلة", body: "" },
      bn: { title: "", body: "" },
    });

    const parsedFields = JSON.parse(fieldsJson);
    expect(parsedFields[1].options).toEqual(["Bus A", "Bus B", "Parent Pickup"]);

    const parsedLabels = JSON.parse(labelsJson);
    expect(parsedLabels.en.title).toBe("Field Trip");
    expect(parsedLabels.ar.fields.bus_choice).toBe("المواصلات");
    expect(parsedLabels.es).toBeUndefined();
    expect(parsedLabels.bn).toBeUndefined();

    // Never removes the last remaining field
    const single = removeFieldItem(reordered, 0);
    expect(single).toHaveLength(1);
    expect(removeFieldItem(single, 0)).toHaveLength(1);
  });
});
