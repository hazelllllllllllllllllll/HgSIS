export const FULL_WAIVER_COVERAGES = new Set([
  "manufacturer_warranty",
  "normal_wear_waived",
  "police_report_waived",
]);

export function computeBillableAmount(
  coverage: string,
  rawAssessed: string,
  rawWaived: string
): { billable: number; showPoliceReport: boolean } {
  const assessed = parseFloat(rawAssessed.replace(/[^0-9.]/g, "")) || 0;
  let waived = parseFloat(rawWaived.replace(/[^0-9.]/g, "")) || 0;
  if (FULL_WAIVER_COVERAGES.has(coverage)) {
    waived = assessed;
  }
  return {
    billable: Math.max(0, assessed - waived),
    showPoliceReport: coverage === "police_report_waived",
  };
}

export function formatElapsedMs(ms: number | null | undefined): string {
  if (!ms || ms < 1000) {
    return `${ms || 1} ms`;
  }
  return `${(ms / 1000).toFixed(2)} s`;
}

export function clampConditionHotkey(num: number): number {
  return num >= 1 && num <= 6 ? num : 1;
}
