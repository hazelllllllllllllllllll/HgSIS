import { describe, expect, it } from "vitest";
import { clampConditionHotkey, computeBillableAmount, formatElapsedMs } from "./logic";

describe("Assets Kiosk calculations", () => {
  it("computes billable damage and waives full amount under covered plans", () => {
    expect(computeBillableAmount("family_responsible", "$120.50", "20.50")).toEqual({
      billable: 100,
      showPoliceReport: false,
    });
    expect(computeBillableAmount("police_report_waived", "250.00", "0")).toEqual({
      billable: 0,
      showPoliceReport: true,
    });
    expect(computeBillableAmount("manufacturer_warranty", "180", "0")).toEqual({
      billable: 0,
      showPoliceReport: false,
    });
  });

  it("formats elapsed scan durations and clamps condition hotkeys to 1..6", () => {
    expect(formatElapsedMs(45)).toBe("45 ms");
    expect(formatElapsedMs(1420)).toBe("1.42 s");
    expect(clampConditionHotkey(3)).toBe(3);
    expect(clampConditionHotkey(9)).toBe(1);
    expect(clampConditionHotkey(0)).toBe(1);
  });
});
