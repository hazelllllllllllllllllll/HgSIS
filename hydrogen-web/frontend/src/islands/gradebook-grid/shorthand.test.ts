import { describe, expect, it } from "vitest";
import {
  classifyShorthand,
  computeQuickMarkValue,
  HistoryStack,
  lateRemainder,
  MAX_HISTORY,
  parseTsvClipboard,
} from "./shorthand";

describe("Gradebook Grid shorthand, clipboard, and 50-step history", () => {
  it("classifies missing, exempt, incomplete, late, numeric, percentage, and invalid entries", () => {
    expect(classifyShorthand("")).toEqual({ status: "scored", valid: true });
    expect(classifyShorthand("92.5")).toEqual({ status: "scored", valid: true });
    expect(classifyShorthand("88%")).toEqual({ status: "scored", valid: true });
    expect(classifyShorthand("m")).toEqual({ status: "missing", valid: true });
    expect(classifyShorthand("EX")).toEqual({ status: "exempt", valid: true });
    expect(classifyShorthand("inc")).toEqual({ status: "incomplete", valid: true });
    expect(classifyShorthand("L")).toEqual({ status: "late", valid: true });
    expect(classifyShorthand("L 85")).toEqual({ status: "late", valid: true });
    expect(classifyShorthand("late:8.5")).toEqual({ status: "late", valid: true });
    expect(classifyShorthand("85L")).toEqual({ status: "late", valid: true });
    expect(classifyShorthand("90% LATE")).toEqual({ status: "late", valid: true });
    expect(classifyShorthand("L abc")).toEqual({ status: "late", valid: false });
    expect(classifyShorthand("not-a-score")).toEqual({ status: "scored", valid: false });
    expect(lateRemainder("L 75")).toBe("75");
    expect(lateRemainder("80")).toBeNull();
  });

  it("computes Quick Mark values including preserving numeric scores when toggling Late", () => {
    expect(computeQuickMarkValue("full", "", "25")).toBe("25");
    expect(computeQuickMarkValue("clear", "20", "25")).toBe("");
    expect(computeQuickMarkValue("L", "18", "25")).toBe("18L");
    expect(computeQuickMarkValue("L", "M", "25")).toBe("L");
    expect(computeQuickMarkValue("M", "", "25")).toBe("M");
  });

  it("parses multi-cell TSV spreadsheet blocks and ignores plain single-cell text", () => {
    expect(parseTsvClipboard("95")).toBeNull();
    expect(parseTsvClipboard("90\t85\r\n100\tM\r\n")).toEqual([
      ["90", "85"],
      ["100", "M"],
    ]);
  });

  it("caps undo history at MAX_HISTORY (50) and supports undo/redo cleanly", () => {
    const stack = new HistoryStack(MAX_HISTORY);
    for (let i = 0; i < 60; i++) {
      stack.push([{ row: 0, col: 0, before: String(i), after: String(i + 1) }]);
    }
    expect(stack.size).toBe(50);
    expect(stack.canUndo).toBe(true);
    expect(stack.canRedo).toBe(false);

    const undone = stack.undo();
    expect(undone?.[0].after).toBe("60");
    expect(stack.canRedo).toBe(true);

    const redone = stack.redo();
    expect(redone?.[0].after).toBe("60");
    expect(stack.canRedo).toBe(false);
  });
});
