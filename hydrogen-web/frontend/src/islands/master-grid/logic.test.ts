import { describe, expect, it } from "vitest";
import {
  computeDropPayload,
  hotkeyToFlexWinStatus,
  summarizeFlexWinStatuses,
} from "./logic";

describe("Master Grid & Flex/WIN logic", () => {
  it("routes drag-drop row key to teacherUserId or room based on active board axis", () => {
    const teacherDrop = computeDropPayload(
      "teacher",
      { sectionId: "42", rotationDay: "A", teacherId: "10", room: "201" },
      { periodId: "3", rowKey: "99" }
    );
    expect(teacherDrop).toEqual({
      sectionId: "42",
      bellPeriodId: "3",
      rotationDayCode: "A",
      teacherUserId: "99",
      room: "201",
    });

    const roomDrop = computeDropPayload(
      "room",
      { sectionId: "42", rotationDay: "A", teacherId: "10", room: "201" },
      { periodId: "4", rowKey: "Lab B" }
    );
    expect(roomDrop.teacherUserId).toBe("10");
    expect(roomDrop.room).toBe("Lab B");
  });

  it("summarizes Flex/WIN attendance statuses and maps P/A/T hotkeys", () => {
    expect(hotkeyToFlexWinStatus("P")).toBe("present");
    expect(hotkeyToFlexWinStatus("a")).toBe("absent");
    expect(hotkeyToFlexWinStatus("T")).toBe("tardy");
    expect(hotkeyToFlexWinStatus("x")).toBeNull();

    expect(summarizeFlexWinStatuses(["present", "present", "absent", "tardy", null, ""])).toEqual({
      total: 6,
      present: 2,
      absent: 1,
      tardy: 1,
      unmarked: 2,
    });
  });
});
