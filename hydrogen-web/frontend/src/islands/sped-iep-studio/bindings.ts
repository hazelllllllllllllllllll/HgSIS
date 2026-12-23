export interface SpecialFactorInput {
  checked: boolean;
  label: string;
  note: string;
}

export function formatFieldValue(el: HTMLElement | null): string {
  if (!el) return "";
  const tag = el.tagName.toUpperCase();
  if (tag === "SELECT") {
    const sel = el as HTMLSelectElement;
    const opt = sel.selectedIndex >= 0 ? sel.options[sel.selectedIndex] : null;
    if (!opt || !opt.value) {
      return sel.getAttribute("data-iep-empty") ?? "Not specified";
    }
    return (opt.textContent ?? opt.value).trim();
  }
  if ((el as HTMLInputElement).type === "checkbox") {
    const cb = el as HTMLInputElement;
    const trueText = cb.getAttribute("data-iep-true-text") ?? "Yes";
    const falseText = cb.getAttribute("data-iep-false-text") ?? "No";
    return cb.checked ? trueText : falseText;
  }
  const val = ((el as HTMLInputElement | HTMLTextAreaElement).value ?? "").trim();
  if (!val) {
    return el.getAttribute("data-iep-empty") ?? "Not on file";
  }
  const suffix = el.getAttribute("data-iep-suffix") ?? "";
  return val + suffix;
}

export function formatGroupLabels(labels: readonly string[]): string {
  const cleaned = labels.map((l) => l.trim()).filter((l) => l.length > 0);
  return cleaned.length > 0 ? cleaned.join(", ") : "None specified";
}

export function formatSpecialFactorsSummary(items: readonly SpecialFactorInput[]): string {
  const active: string[] = [];
  for (const item of items) {
    if (item.checked && item.label) {
      const note = item.note.trim();
      active.push(note ? `${item.label}: ${note}` : item.label);
    }
  }
  return active.length > 0 ? active.join(" \u00b7 ") : "None flagged";
}
