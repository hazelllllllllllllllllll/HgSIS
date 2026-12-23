import {
  computeDropPayload,
  hotkeyToFlexWinStatus,
  summarizeFlexWinStatuses,
} from "./logic";

function setFormField(form: HTMLFormElement | null, name: string, value: string): void {
  if (!form) return;
  const el = form.querySelector<HTMLInputElement | HTMLSelectElement>(`[name="${name}"]`);
  if (el) {
    el.value = value;
  }
}

export function mountGridBoard(board: HTMLElement): () => void {
  const ac = new AbortController();
  const { signal } = ac;

  const axis = board.getAttribute("data-mg-axis") ?? "teacher";
  const canEdit = board.getAttribute("data-mg-can-edit") === "true";
  const dragForm = board.querySelector<HTMLFormElement>("[data-mg-drag-form]");
  const popoverBackdrop = board.querySelector<HTMLElement>("[data-mg-popover-backdrop]");
  const popover = board.querySelector<HTMLElement>("[data-mg-move-popover]");
  const liveRegion = board.querySelector<HTMLElement>("[data-mg-live-announce]");
  let draggedCard: HTMLElement | null = null;
  let lastTrigger: HTMLElement | null = null;

  function announce(message: string): void {
    if (liveRegion) liveRegion.textContent = message;
  }

  function openMovePopover(card: HTMLElement, trigger: HTMLElement | null): void {
    if (!popoverBackdrop || !popover) return;
    lastTrigger = trigger;
    const moveForm = popover.querySelector<HTMLFormElement>("[data-mg-move-form]");
    const heading = popover.querySelector<HTMLElement>("[data-mg-popover-section-label]");
    if (heading) {
      heading.textContent = card.getAttribute("data-sec-label") ?? "Move section";
    }
    setFormField(moveForm, "sectionId", card.getAttribute("data-sec-id") ?? "");
    setFormField(moveForm, "bellPeriodId", card.getAttribute("data-period-id") ?? "");
    setFormField(moveForm, "rotationDayCode", card.getAttribute("data-rotation-day") ?? "");
    setFormField(moveForm, "teacherUserId", card.getAttribute("data-teacher-id") ?? "");
    setFormField(moveForm, "room", card.getAttribute("data-room") ?? "");

    popoverBackdrop.hidden = false;
    const firstField = moveForm?.querySelector<HTMLElement>('select, input:not([type="hidden"])');
    firstField?.focus();
  }

  function closeMovePopover(): void {
    if (!popoverBackdrop) return;
    popoverBackdrop.hidden = true;
    if (lastTrigger?.isConnected) {
      lastTrigger.focus();
    }
    lastTrigger = null;
  }

  board.addEventListener(
    "click",
    (event) => {
      const target = event.target as HTMLElement | null;
      const moveBtn = target?.closest<HTMLElement>("[data-mg-move-trigger]");
      if (moveBtn && canEdit) {
        const card = moveBtn.closest<HTMLElement>("[data-mg-card]");
        if (card) openMovePopover(card, moveBtn);
        return;
      }
      if (target?.closest("[data-mg-popover-close]") || (popoverBackdrop && target === popoverBackdrop)) {
        closeMovePopover();
      }
    },
    { signal }
  );

  board.addEventListener(
    "keydown",
    (event) => {
      if (event.key === "Escape" && popoverBackdrop && !popoverBackdrop.hidden) {
        event.preventDefault();
        closeMovePopover();
      }
    },
    { signal }
  );

  if (canEdit && dragForm) {
    board.addEventListener(
      "dragstart",
      (event) => {
        const target = event.target as HTMLElement | null;
        const card = target?.closest<HTMLElement>("[data-mg-card]");
        if (!card || card.getAttribute("data-locked") === "true") {
          event.preventDefault();
          return;
        }
        draggedCard = card;
        card.classList.add("is-dragging");
        if (event.dataTransfer) {
          event.dataTransfer.effectAllowed = "move";
          event.dataTransfer.setData("text/plain", card.getAttribute("data-sec-id") ?? "");
        }
        announce(`Dragging ${card.getAttribute("data-sec-label") ?? "section"}`);
      },
      { signal }
    );

    board.addEventListener(
      "dragend",
      () => {
        draggedCard?.classList.remove("is-dragging");
        draggedCard = null;
        board.querySelectorAll(".mg-cell.is-drop-over").forEach((c) => c.classList.remove("is-drop-over"));
      },
      { signal }
    );

    board.addEventListener(
      "dragover",
      (event) => {
        if (!draggedCard) return;
        const cell = (event.target as HTMLElement | null)?.closest<HTMLElement>("[data-mg-dropzone]");
        if (!cell) return;
        event.preventDefault();
        if (event.dataTransfer) event.dataTransfer.dropEffect = "move";
        cell.classList.add("is-drop-over");
      },
      { signal }
    );

    board.addEventListener(
      "dragleave",
      (event) => {
        const cell = (event.target as HTMLElement | null)?.closest<HTMLElement>("[data-mg-dropzone]");
        if (cell && !cell.contains(event.relatedTarget as Node | null)) {
          cell.classList.remove("is-drop-over");
        }
      },
      { signal }
    );

    board.addEventListener(
      "drop",
      (event) => {
        if (!draggedCard) return;
        const cell = (event.target as HTMLElement | null)?.closest<HTMLElement>("[data-mg-dropzone]");
        if (!cell) return;
        event.preventDefault();
        cell.classList.remove("is-drop-over");

        const payload = computeDropPayload(
          axis,
          {
            sectionId: draggedCard.getAttribute("data-sec-id") ?? "",
            rotationDay: draggedCard.getAttribute("data-rotation-day") ?? "",
            teacherId: draggedCard.getAttribute("data-teacher-id") ?? "",
            room: draggedCard.getAttribute("data-room") ?? "",
          },
          {
            periodId: cell.getAttribute("data-period-id") ?? "",
            rowKey: cell.getAttribute("data-row-key") ?? "",
          }
        );

        setFormField(dragForm, "sectionId", payload.sectionId);
        setFormField(dragForm, "bellPeriodId", payload.bellPeriodId);
        setFormField(dragForm, "rotationDayCode", payload.rotationDayCode);
        setFormField(dragForm, "teacherUserId", payload.teacherUserId);
        setFormField(dragForm, "room", payload.room);

        announce("Moving section to selected period.");
        dragForm.submit();
      },
      { signal }
    );
  }

  return () => ac.abort();
}

export function mountFlexWinCatalog(root: HTMLElement): () => void {
  const ac = new AbortController();
  const { signal } = ac;

  const drawer = root.querySelector<HTMLElement>("[data-fw-signup-drawer]");
  const form = drawer?.querySelector<HTMLFormElement>("[data-fw-signup-form]") ?? null;
  const titleEl = drawer?.querySelector<HTMLElement>("[data-fw-drawer-offering-label]") ?? null;
  let lastTrigger: HTMLElement | null = null;

  function closeDrawer(): void {
    if (!drawer) return;
    drawer.hidden = true;
    if (lastTrigger?.isConnected) lastTrigger.focus();
    lastTrigger = null;
  }

  root.addEventListener(
    "click",
    (event) => {
      const target = event.target as HTMLElement | null;
      const openBtn = target?.closest<HTMLElement>("[data-fw-open-signup]");
      if (openBtn && drawer && form) {
        lastTrigger = openBtn;
        const url = openBtn.getAttribute("data-signup-url") ?? "";
        if (url.startsWith("/")) {
          form.setAttribute("action", url);
        }
        if (titleEl) {
          titleEl.textContent = openBtn.getAttribute("data-offering-label") ?? "Sign up student";
        }
        drawer.hidden = false;
        form.querySelector<HTMLElement>('select[name="studentId"]')?.focus();
        return;
      }
      if (target?.closest("[data-fw-drawer-close]")) {
        closeDrawer();
      }
    },
    { signal }
  );

  root.addEventListener(
    "keydown",
    (event) => {
      if (event.key === "Escape" && drawer && !drawer.hidden) {
        event.preventDefault();
        closeDrawer();
      }
    },
    { signal }
  );

  return () => ac.abort();
}

export function mountFlexWinAttendance(sheet: HTMLElement): () => void {
  const ac = new AbortController();
  const { signal } = ac;

  function allRows(): HTMLElement[] {
    return Array.from(sheet.querySelectorAll<HTMLElement>("[data-fw-att-row]"));
  }

  function setMetric(key: string, val: number): void {
    sheet.querySelectorAll<HTMLElement>(`[data-fw-count="${key}"]`).forEach((el) => {
      el.textContent = String(val);
    });
  }

  function recompute(): void {
    const statuses = allRows().map((row) => {
      const checked = row.querySelector<HTMLInputElement>("input[data-fw-att-radio]:checked");
      return checked ? checked.value : null;
    });
    const counts = summarizeFlexWinStatuses(statuses);
    setMetric("total", counts.total);
    setMetric("present", counts.present);
    setMetric("absent", counts.absent);
    setMetric("tardy", counts.tardy);
    setMetric("unmarked", counts.unmarked);

    const live = sheet.querySelector<HTMLElement>("[data-fw-att-live]");
    if (live) {
      live.textContent = `Present ${counts.present}, Absent ${counts.absent}, Tardy ${counts.tardy}, Unmarked ${counts.unmarked}.`;
    }
  }

  sheet.addEventListener(
    "change",
    (event) => {
      const target = event.target as HTMLElement | null;
      if (target?.matches("input[data-fw-att-radio]")) {
        recompute();
      }
    },
    { signal }
  );

  sheet.addEventListener(
    "keydown",
    (event) => {
      const row = (event.target as HTMLElement | null)?.closest<HTMLElement>("[data-fw-att-row]");
      if (!row) return;
      const status = hotkeyToFlexWinStatus(event.key);
      if (!status) return;
      const radio = row.querySelector<HTMLInputElement>(
        `input[data-fw-att-radio][value="${status}"]`
      );
      if (radio && !radio.disabled) {
        event.preventDefault();
        radio.checked = true;
        recompute();
      }
    },
    { signal }
  );

  sheet.querySelector<HTMLElement>("[data-fw-mark-all-present]")?.addEventListener(
    "click",
    () => {
      allRows().forEach((row) => {
        const presentRadio = row.querySelector<HTMLInputElement>(
          'input[data-fw-att-radio][value="present"]'
        );
        if (presentRadio && !presentRadio.disabled) {
          presentRadio.checked = true;
        }
      });
      recompute();
    },
    { signal }
  );

  recompute();
  return () => ac.abort();
}
