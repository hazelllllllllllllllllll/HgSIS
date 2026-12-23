import { describe, expect, it } from "vitest";
import { formatGroupLabels, formatSpecialFactorsSummary } from "./bindings";

describe("SPED IEP Studio live bindings", () => {
  it("formats checkbox group labels and special factors summary cleanly", () => {
    expect(formatGroupLabels([])).toBe("None specified");
    expect(formatGroupLabels([" Reading ", "", "Writing"])).toBe("Reading, Writing");

    expect(
      formatSpecialFactorsSummary([
        { checked: true, label: "Behavior", note: "FBA active" },
        { checked: false, label: "Braille", note: "ignored" },
        { checked: true, label: "Assistive tech", note: "" },
      ])
    ).toBe("Behavior: FBA active \u00b7 Assistive tech");

    expect(formatSpecialFactorsSummary([{ checked: false, label: "Behavior", note: "" }])).toBe(
      "None flagged"
    );
  });
});
