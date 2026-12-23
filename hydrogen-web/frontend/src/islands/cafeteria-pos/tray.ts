export interface TrayLine {
  menuItemId: number;
  name: string;
  priceCents: number;
  reimbursable: boolean;
  quantity: number;
}

export function formatUsd(cents: number): string {
  const neg = cents < 0;
  const abs = Math.abs(cents);
  return `${neg ? "-$" : "$"}${(abs / 100).toFixed(2)}`;
}

export function addTrayLine(
  items: readonly TrayLine[],
  incoming: Omit<TrayLine, "quantity">
): TrayLine[] {
  const existing = items.find((x) => x.menuItemId === incoming.menuItemId);
  if (existing) {
    return items.map((x) =>
      x.menuItemId === incoming.menuItemId ? { ...x, quantity: x.quantity + 1 } : x
    );
  }
  return [...items, { ...incoming, quantity: 1 }];
}

export function removeTrayLine(items: readonly TrayLine[], index: number): TrayLine[] {
  return items.filter((_, i) => i !== index);
}

export function formatTrayTotal(items: readonly TrayLine[]): string {
  let sum = 0;
  let hasReimbursable = false;
  for (const line of items) {
    if (line.reimbursable) {
      hasReimbursable = true;
    } else {
      sum += line.priceCents * line.quantity;
    }
  }
  if (hasReimbursable) {
    return sum > 0 ? `${formatUsd(sum)} + meal` : "Calculated at checkout";
  }
  return formatUsd(sum);
}

export function isCheckoutBlocked(shiftId: number, allergyConfirmed: boolean): boolean {
  return shiftId <= 0 || !allergyConfirmed;
}
