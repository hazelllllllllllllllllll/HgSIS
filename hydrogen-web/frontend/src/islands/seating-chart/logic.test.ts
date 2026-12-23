import { describe, expect, it } from "vitest";
import { formatSeatingSummary, nextSeatSwapSelection } from "./logic";

describe("Seating chart logic", () => {
  it("formats roster summary with per-code counts, locked, and unmarked", () => {
    const summary = formatSeatingSummary([
      { locked: false, code: "P" },
      { locked: false, code: "p" },
      { locked: false, code: "A" },
      { locked: true, code: "E" },
      { locked: false, code: "" },
    ]);
    expect(summary).toBe("Roster: 5 \u00b7 P: 2 \u00b7 A: 1 \u00b7 Locked: 1 \u00b7 Unmarked: 1");
  });

  it("maintains a sliding 2-seat swap window and deselects on repeat click", () => {
    let sel = nextSeatSwapSelection([], "1,1");
    sel = nextSeatSwapSelection(sel, "1,2");
    expect(sel).toEqual(["1,1", "1,2"]);

    sel = nextSeatSwapSelection(sel, "2,3");
    expect(sel).toEqual(["1,2", "2,3"]);

    sel = nextSeatSwapSelection(sel, "1,2");
    expect(sel).toEqual(["2,3"]);
  });
});
