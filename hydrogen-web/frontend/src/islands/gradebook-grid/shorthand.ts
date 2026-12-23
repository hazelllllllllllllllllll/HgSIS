export const MAX_HISTORY = 50;
export const MAX_INPUT_CHARS = 32;

export type ShorthandStatus = "scored" | "missing" | "exempt" | "incomplete" | "late";

export interface ShorthandResult {
  status: ShorthandStatus;
  valid: boolean;
}

export interface CellDelta {
  row: number;
  col: number;
  before: string;
  after: string;
}

/**
 * Linear late-marker detection (no backtracking regex); mirrors GradebookCalculator.lateRemainder.
 * Returns the score text around an L/LATE prefix ("L 85", "late:8.5") or suffix ("85L", "85 L", "85 LATE"), else null.
 */
export function lateRemainder(trimmed: string): string | null {
  const len = trimmed.length;
  if (len < 2) {
    return null;
  }
  const first = trimmed.charAt(0);
  if (first === "L" || first === "l") {
    const p = trimmed.substring(1, 4).toUpperCase() === "ATE" ? 4 : 1;
    if (p < len) {
      const c = trimmed.charAt(p);
      let q = -1;
      if (/\s/.test(c)) {
        q = p;
      } else if (c === ":" || c === "=") {
        q = p + 1;
      }
      if (q >= 0) {
        while (q < len && /\s/.test(trimmed.charAt(q))) {
          q += 1;
        }
        if (q < len) {
          return trimmed.substring(q);
        }
      }
    }
  }
  const last = trimmed.charAt(len - 1);
  if (last === "L" || last === "l") {
    const body = trimmed.substring(0, len - 1).replace(/\s+$/, "");
    return body === "" ? null : body;
  }
  if (
    len >= 6 &&
    trimmed.substring(len - 4).toUpperCase() === "LATE" &&
    /\s/.test(trimmed.charAt(len - 5))
  ) {
    const body2 = trimmed.substring(0, len - 4).replace(/\s+$/, "");
    return body2 === "" ? null : body2;
  }
  return null;
}

export function isValidNumericOrPercent(token: string): boolean {
  let s = token;
  if (s.length > MAX_INPUT_CHARS) {
    return false;
  }
  if (s.endsWith("%")) {
    s = s.slice(0, -1).trim();
  }
  return /^\d+(?:\.\d+)?$/.test(s);
}

export function classifyShorthand(raw: string): ShorthandResult {
  const trimmed = (raw ?? "").trim();
  if (trimmed === "") {
    return { status: "scored", valid: true };
  }
  const upper = trimmed.toUpperCase();
  if (upper === "M" || upper === "MISSING") {
    return { status: "missing", valid: true };
  }
  if (
    upper === "X" ||
    upper === "E" ||
    upper === "EX" ||
    upper === "EXEMPT" ||
    upper === "EXCUSED"
  ) {
    return { status: "exempt", valid: true };
  }
  if (upper === "I" || upper === "INC" || upper === "INCOMPLETE") {
    return { status: "incomplete", valid: true };
  }
  if (upper === "L" || upper === "LATE") {
    return { status: "late", valid: true };
  }
  const lateBody = lateRemainder(trimmed);
  if (lateBody !== null) {
    return { status: "late", valid: isValidNumericOrPercent(lateBody.trim()) };
  }
  return { status: "scored", valid: isValidNumericOrPercent(trimmed) };
}

export function computeQuickMarkValue(
  action: string,
  currentValue: string,
  pointsPossible: string
): string {
  const cur = currentValue.trim();
  if (action === "full") {
    return pointsPossible || "100";
  }
  if (action === "clear") {
    return "";
  }
  if (action === "L") {
    return cur && /^\d+(?:\.\d+)?%?$/.test(cur) ? `${cur}L` : "L";
  }
  return action;
}

export function parseTsvClipboard(text: string): string[][] | null {
  if (!text || (!text.includes("\t") && !text.includes("\n") && !text.includes("\r"))) {
    return null;
  }
  const lines = text.replace(/\r\n/g, "\n").replace(/\r/g, "\n").split("\n");
  if (lines.length > 1 && lines[lines.length - 1] === "") {
    lines.pop();
  }
  return lines.map((line) => line.split("\t").map((v) => v.trim()));
}

export class HistoryStack {
  private undoItems: CellDelta[][] = [];
  private redoItems: CellDelta[][] = [];

  constructor(private readonly maxEntries: number = MAX_HISTORY) {}

  push(changes: CellDelta[]): void {
    if (changes.length === 0) return;
    this.undoItems.push(changes);
    if (this.undoItems.length > this.maxEntries) {
      this.undoItems.shift();
    }
    this.redoItems.length = 0;
  }

  undo(): CellDelta[] | null {
    const entry = this.undoItems.pop();
    if (!entry) return null;
    this.redoItems.push(entry);
    return entry;
  }

  redo(): CellDelta[] | null {
    const entry = this.redoItems.pop();
    if (!entry) return null;
    this.undoItems.push(entry);
    return entry;
  }

  clear(): void {
    this.undoItems.length = 0;
    this.redoItems.length = 0;
  }

  get canUndo(): boolean {
    return this.undoItems.length > 0;
  }

  get canRedo(): boolean {
    return this.redoItems.length > 0;
  }

  get size(): number {
    return this.undoItems.length;
  }
}
