export interface SeatTileState {
  locked: boolean;
  code: string;
}

export function formatSeatingSummary(tiles: readonly SeatTileState[]): string {
  const counts: Record<string, number> = {};
  let locked = 0;
  let unmarked = 0;

  for (const tile of tiles) {
    if (tile.locked) {
      locked += 1;
    } else if (!tile.code) {
      unmarked += 1;
    } else {
      const upper = tile.code.toUpperCase();
      counts[upper] = (counts[upper] ?? 0) + 1;
    }
  }

  const parts: string[] = [`Roster: ${tiles.length}`];
  for (const [code, count] of Object.entries(counts)) {
    parts.push(`${code}: ${count}`);
  }
  if (locked > 0) {
    parts.push(`Locked: ${locked}`);
  }
  if (unmarked > 0) {
    parts.push(`Unmarked: ${unmarked}`);
  }
  return parts.join(" \u00b7 ");
}

export function nextSeatSwapSelection(current: readonly string[], coord: string): string[] {
  const idx = current.indexOf(coord);
  if (idx >= 0) {
    return current.filter((_, i) => i !== idx);
  }
  const next = [...current];
  if (next.length >= 2) {
    next.shift();
  }
  next.push(coord);
  return next;
}
