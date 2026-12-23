import { formatSeatingSummary, nextSeatSwapSelection } from "./logic";

export function mountSeatingChart(root: HTMLElement): () => void {
  const ac = new AbortController();
  const { signal } = ac;

  const defaultCode = (root.getAttribute("data-default-code") ?? "").toUpperCase();
  const deskModeActive = root.getAttribute("data-desk-mode") === "true";
  let observer: MutationObserver | null = null;
  let selectedSeats: string[] = [];

  function allStudentTiles(): HTMLElement[] {
    return Array.from(root.querySelectorAll<HTMLElement>("[data-attendance-row]"));
  }

  function selectedCode(tile: HTMLElement): string {
    const checked = tile.querySelector<HTMLInputElement>('input[type="radio"]:checked');
    return checked ? checked.value.toUpperCase() : "";
  }

  function updateSummary(): void {
    const summaryEl = root.querySelector<HTMLElement>("[data-seating-summary]");
    if (!summaryEl) return;
    const states = allStudentTiles().map((tile) => ({
      locked: tile.getAttribute("data-locked") === "true",
      code: selectedCode(tile),
    }));
    summaryEl.textContent = formatSeatingSummary(states);
  }

  // Hard Privacy Blur submit fail-safe: strips deskMode from redirect URL while Desk Mode is active.
  if (deskModeActive) {
    document.addEventListener(
      "submit",
      (event) => {
        const blurForm = (event.target as HTMLElement | null)?.closest<HTMLFormElement>(
          "[data-privacy-blur-toggle]"
        );
        if (!blurForm) return;
        const nextInput = blurForm.querySelector<HTMLInputElement>('input[name="next"]');
        const cleanUrl = root.getAttribute("data-clean-url");
        if (nextInput && cleanUrl?.startsWith("/")) {
          nextInput.value = cleanUrl;
        }
      },
      { signal }
    );

    if (document.body && typeof MutationObserver !== "undefined") {
      observer = new MutationObserver(() => {
        if (document.body.classList.contains("is-privacy-blurred")) {
          const cleanUrl = root.getAttribute("data-clean-url");
          if (cleanUrl?.startsWith("/")) {
            window.location.replace(cleanUrl);
          }
        }
      });
      observer.observe(document.body, { attributes: true, attributeFilter: ["class"] });
    }
  }

  const markAllBtn = root.querySelector<HTMLElement>("[data-mark-all-present]");
  if (markAllBtn && defaultCode) {
    markAllBtn.addEventListener(
      "click",
      () => {
        allStudentTiles().forEach((tile) => {
          if (
            tile.getAttribute("data-locked") === "true" ||
            tile.getAttribute("data-desk-set") === "true" ||
            selectedCode(tile)
          ) {
            return;
          }
          tile.querySelectorAll<HTMLInputElement>('input[type="radio"]').forEach((radio) => {
            if (radio.value.toUpperCase() === defaultCode && !radio.disabled) {
              radio.checked = true;
            }
          });
        });
        updateSummary();
      },
      { signal }
    );
  }

  root.addEventListener(
    "change",
    (event) => {
      const target = event.target as HTMLElement | null;
      if (target?.matches('input[type="radio"][data-attendance-radio]')) {
        updateSummary();
      }
    },
    { signal }
  );

  const editorDetails = root.querySelector<HTMLDetailsElement>("[data-gbs-layout-editor]");
  const seatASelect = root.querySelector<HTMLSelectElement>("[data-gbs-swap-a]");
  const seatBSelect = root.querySelector<HTMLSelectElement>("[data-gbs-swap-b]");

  function syncSwapHighlights(): void {
    root.querySelectorAll<HTMLElement>("[data-seat-coord]").forEach((tile) => {
      const coord = tile.getAttribute("data-seat-coord") ?? "";
      tile.classList.toggle("is-swap-selected", selectedSeats.includes(coord));
    });
  }

  if (editorDetails && seatASelect && seatBSelect) {
    root.addEventListener(
      "click",
      (event) => {
        if (!editorDetails.open) return;
        const target = event.target as HTMLElement | null;
        if (target?.closest("label, input, button, a, select")) return;
        const tile = target?.closest<HTMLElement>("[data-seat-coord]");
        const coord = tile?.getAttribute("data-seat-coord");
        if (!coord) return;
        selectedSeats = nextSeatSwapSelection(selectedSeats, coord);
        if (selectedSeats.length >= 1) seatASelect.value = selectedSeats[0];
        if (selectedSeats.length >= 2) seatBSelect.value = selectedSeats[1];
        syncSwapHighlights();
      },
      { signal }
    );
  }

  updateSummary();

  return () => {
    ac.abort();
    if (observer) {
      observer.disconnect();
      observer = null;
    }
  };
}
