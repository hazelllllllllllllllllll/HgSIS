import { describe, expect, it } from "vitest";
import {
  addTrayLine,
  formatTrayTotal,
  formatUsd,
  isCheckoutBlocked,
  removeTrayLine,
  type TrayLine,
} from "./tray";

describe("Cafeteria POS tray calculations", () => {
  it("formats USD cents cleanly including negative balances", () => {
    expect(formatUsd(0)).toBe("$0.00");
    expect(formatUsd(375)).toBe("$3.75");
    expect(formatUsd(-125)).toBe("-$1.25");
  });

  it("accumulates duplicate menu items and computes reimbursable + a-la-carte totals", () => {
    let tray: TrayLine[] = [];
    tray = addTrayLine(tray, { menuItemId: 1, name: "Lunch Meal", priceCents: 0, reimbursable: true });
    expect(formatTrayTotal(tray)).toBe("Calculated at checkout");

    tray = addTrayLine(tray, { menuItemId: 2, name: "Milk", priceCents: 75, reimbursable: false });
    tray = addTrayLine(tray, { menuItemId: 2, name: "Milk", priceCents: 75, reimbursable: false });
    expect(tray[1].quantity).toBe(2);
    expect(formatTrayTotal(tray)).toBe("$1.50 + meal");

    tray = removeTrayLine(tray, 0);
    expect(formatTrayTotal(tray)).toBe("$1.50");
  });

  it("blocks checkout when shift is missing or allergy is unconfirmed", () => {
    expect(isCheckoutBlocked(0, true)).toBe(true);
    expect(isCheckoutBlocked(5, false)).toBe(true);
    expect(isCheckoutBlocked(5, true)).toBe(false);
  });
});
