import { afterEach, describe, expect, it } from "vitest";
import { act, fireEvent } from "@testing-library/preact";
import { mountVisualReportBuilder } from "./VisualReportBuilderIsland";
import type { CatalogView } from "./types";

const CATALOG: CatalogView[] = [
  {
    qualifiedName: "reporting.students_v",
    description: "Student directory view",
    columns: [
      { name: "sis_id", dataType: "nvarchar" },
      { name: "last_name", dataType: "nvarchar" },
      { name: "grade_level", dataType: "nvarchar" },
    ],
  },
];

describe("VisualReportBuilderIsland DOM integration", () => {
  let cleanup: (() => void) | null = null;

  afterEach(() => {
    if (cleanup) {
      cleanup();
      cleanup = null;
    }
    document.body.replaceChildren();
  });

  it("hydrates both slots, syncs hidden specJson & save-form fields, and unmounts cleanly", async () => {
    const root = document.createElement("div");
    root.setAttribute("data-island", "visual-report-builder");
    root.setAttribute("data-catalog", JSON.stringify(CATALOG));
    root.setAttribute(
      "data-initial-spec",
      JSON.stringify({ view: "reporting.students_v", columns: ["sis_id"], limit: 25 })
    );

    const schemaSlot = document.createElement("div");
    schemaSlot.setAttribute("data-vrb-schema-slot", "");
    const querySlot = document.createElement("div");
    querySlot.setAttribute("data-vrb-query-slot", "");

    const specInput = document.createElement("input");
    specInput.type = "hidden";
    specInput.setAttribute("data-vrb-spec-input", "");

    const titleSource = document.createElement("input");
    titleSource.value = "Grade 10 Roster";
    titleSource.setAttribute("data-vrb-source", "title");

    const titleSync = document.createElement("input");
    titleSync.type = "hidden";
    titleSync.setAttribute("data-vrb-sync", "title");

    root.append(schemaSlot, querySlot, specInput, titleSource, titleSync);
    document.body.appendChild(root);

    await act(async () => {
      cleanup = mountVisualReportBuilder(root);
    });

    // Initial hydration synced both hidden specJson and title mirror
    expect(JSON.parse(specInput.value)).toMatchObject({
      view: "reporting.students_v",
      columns: ["sis_id"],
      limit: 25,
    });
    expect(titleSync.value).toBe("Grade 10 Roster");

    // Toggle a column checkbox in SchemaBrowser -> pill appears in QueryDefinition & hidden specJson updates
    const checkboxes = schemaSlot.querySelectorAll<HTMLInputElement>('input[type="checkbox"]');
    expect(checkboxes).toHaveLength(3);
    await act(async () => {
      fireEvent.click(checkboxes[2]); // grade_level
    });

    expect(JSON.parse(specInput.value).columns).toEqual(["sis_id", "grade_level"]);
    expect(querySlot.textContent).toContain("grade_level");

    // Add a filter pill
    const addFilterBtn = querySlot.querySelector<HTMLButtonElement>("[data-vrb-add-filter]");
    expect(addFilterBtn).not.toBeNull();
    await act(async () => {
      fireEvent.click(addFilterBtn!);
    });
    expect(JSON.parse(specInput.value).filters).toHaveLength(1);

    // Editing save-form title updates mirrored hidden field
    titleSource.value = "Updated Title";
    fireEvent.input(titleSource);
    expect(titleSync.value).toBe("Updated Title");

    // Clean unmount clears both Preact roots and stops mirroring
    await act(async () => {
      cleanup?.();
      cleanup = null;
    });
    expect(schemaSlot.childElementCount).toBe(0);
    expect(querySlot.childElementCount).toBe(0);
  });
});
