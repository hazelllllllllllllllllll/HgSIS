export interface DragDropPayload {
  sectionId: string;
  bellPeriodId: string;
  rotationDayCode: string;
  teacherUserId: string;
  room: string;
}

export interface FlexWinCounts {
  total: number;
  present: number;
  absent: number;
  tardy: number;
  unmarked: number;
}

export function computeDropPayload(
  axis: string,
  cardAttrs: {
    sectionId: string;
    rotationDay: string;
    teacherId: string;
    room: string;
  },
  cellAttrs: {
    periodId: string;
    rowKey: string;
  }
): DragDropPayload {
  let teacherUserId = cardAttrs.teacherId;
  let room = cardAttrs.room;
  if (axis === "teacher") {
    teacherUserId = cellAttrs.rowKey;
  } else if (axis === "room") {
    room = cellAttrs.rowKey;
  }
  return {
    sectionId: cardAttrs.sectionId,
    bellPeriodId: cellAttrs.periodId,
    rotationDayCode: cardAttrs.rotationDay,
    teacherUserId,
    room,
  };
}

export function hotkeyToFlexWinStatus(key: string): "present" | "absent" | "tardy" | null {
  const k = key.toLowerCase();
  if (k === "p") return "present";
  if (k === "a") return "absent";
  if (k === "t") return "tardy";
  return null;
}

export function summarizeFlexWinStatuses(statuses: readonly (string | null)[]): FlexWinCounts {
  const counts: FlexWinCounts = { total: 0, present: 0, absent: 0, tardy: 0, unmarked: 0 };
  for (const raw of statuses) {
    counts.total += 1;
    const st = (raw ?? "").toLowerCase();
    if (st === "present") counts.present += 1;
    else if (st === "absent") counts.absent += 1;
    else if (st === "tardy") counts.tardy += 1;
    else counts.unmarked += 1;
  }
  return counts;
}
