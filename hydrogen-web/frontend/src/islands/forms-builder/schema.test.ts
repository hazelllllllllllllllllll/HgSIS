import { describe, expect, it } from "vitest";
import {
  createFieldForType,
  createRichFieldForType,
  duplicateFieldItem,
  insertFieldAt,
  moveFieldItem,
  normalizeKey,
  parseBuilderState,
  removeFieldItem,
  reorderFieldItem,
  serializeBuilderState,
  slugifyToKey,
} from "./schema";

describe("Forms Builder schema & visual designer logic", () => {
  it("normalizes keys cleanly and falls back to indexed field name", () => {
    expect(normalizeKey(" Emergency Phone! #1 ", 0)).toBe("emergency_phone_1");
    expect(normalizeKey("!!!", 2)).toBe("field_3");
    expect(slugifyToKey("1:1 Device Take-Home Program", "custom_form")).toBe(
      "1_1_device_take_home_program"
    );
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

  it("supports drag-and-drop insertion, arbitrary reordering, and duplicating blocks", () => {
    const a = createRichFieldForType("yes_no", []);
    const b = createRichFieldForType("select", [a]);
    const c = createRichFieldForType("text", [a, b]);

    const inserted = insertFieldAt([a, c], b, 1);
    expect(inserted.map((f) => f.type)).toEqual(["yes_no", "select", "text"]);

    // Drag index 0 to drop slot 3 (end)
    const draggedDown = reorderFieldItem(inserted, 0, 3);
    expect(draggedDown.map((f) => f.type)).toEqual(["select", "text", "yes_no"]);

    // Drag index 2 back to drop slot 0 (top)
    const draggedUp = reorderFieldItem(draggedDown, 2, 0);
    expect(draggedUp.map((f) => f.type)).toEqual(["yes_no", "select", "text"]);

    // Duplicate index 1 with a unique key
    const { fields: duped, insertedId } = duplicateFieldItem(draggedUp, 1);
    expect(duped).toHaveLength(4);
    expect(duped[2].id).toBe(insertedId);
    expect(duped[2].key).not.toBe(duped[1].key);
  });
});
