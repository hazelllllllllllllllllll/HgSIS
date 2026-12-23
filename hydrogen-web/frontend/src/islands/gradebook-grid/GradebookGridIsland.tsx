import { render } from "preact";
import {
  classifyShorthand,
  computeQuickMarkValue,
  HistoryStack,
  MAX_HISTORY,
  parseTsvClipboard,
  type CellDelta,
} from "./shorthand";

interface GradebookController {
  form: HTMLFormElement;
  save: () => void;
  undo: () => void;
  redo: () => void;
  fillDown: () => void;
  discard: () => void;
  applyQuickMark: (input: HTMLInputElement, action: string) => void;
}

interface ServerGrade {
  percent?: string | number | null;
  letterGrade?: string | null;
  incomplete?: boolean;
}

interface ServerSaveResponse {
  ok?: boolean;
  error?: string;
  savedCount?: number;
  cells?: { studentId: number; assignmentId: number; display?: string; updatedAt?: string }[];
  grades?: Record<string, ServerGrade>;
}

const DRAWER_FOCUSABLE_SELECTOR =
  'a[href], button:not([disabled]), input:not([disabled]):not([type="hidden"]), ' +
  'select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])';

let gbAppBar: HTMLElement | null = null;
let activeController: GradebookController | null = null;
let quickPopEl: HTMLElement | null = null;
let quickPopTd: HTMLElement | null = null;
let quickPopInput: HTMLInputElement | null = null;
let quickPopController: GradebookController | null = null;
let drawerPreviouslyFocused: Element | null = null;
let drawerInertNodes: HTMLElement[] = [];

function Icon({ name }: { name: string }) {
  return <span class="icon" data-icon={name} aria-hidden="true" />;
}

function renderAppBar(state: {
  open: boolean;
  inFlight: boolean;
  dirtyCount: number;
  canUndo: boolean;
  canRedo: boolean;
  canFillDown: boolean;
}): void {
  if (!state.open) {
    if (gbAppBar) {
      gbAppBar.classList.remove("is-open");
      gbAppBar.hidden = true;
    }
    document.body?.classList.remove("app-bar-up");
    return;
  }

  if (!gbAppBar || !document.body.contains(gbAppBar)) {
    gbAppBar = document.createElement("div");
    gbAppBar.className = "app-bar";
    gbAppBar.setAttribute("role", "region");
    gbAppBar.setAttribute("aria-label", "Gradebook edit actions");
    gbAppBar.setAttribute("data-gb-app-bar", "");
    document.body.appendChild(gbAppBar);
  }

  const countText =
    state.dirtyCount === 1 ? "1 unsaved cell" : `${state.dirtyCount} unsaved cells`;

  render(
    <>
      <div class="app-bar__note">
        <strong class="app-bar__title">
          {state.inFlight ? "Saving gradebook..." : "Unsaved gradebook edits"}
        </strong>
        <span class="app-bar__sub">
          {state.inFlight
            ? "Updating student grades and term calculations"
            : `${countText} \u00b7 Ctrl+S to save \u00b7 Esc to discard`}
        </span>
      </div>
      <div class="app-bar__commands">
        <button
          type="button"
          class="app-bar__command"
          disabled={state.inFlight || state.dirtyCount === 0}
          onClick={() => activeController?.save()}
        >
          <span class="app-bar__ring">
            <Icon name="save" />
          </span>
          <span class="app-bar__label">Save</span>
        </button>
        <button
          type="button"
          class="app-bar__command"
          disabled={state.inFlight || !state.canUndo}
          onClick={() => activeController?.undo()}
        >
          <span class="app-bar__ring">
            <Icon name="undo" />
          </span>
          <span class="app-bar__label">Undo</span>
        </button>
        <button
          type="button"
          class="app-bar__command"
          disabled={state.inFlight || !state.canRedo}
          onClick={() => activeController?.redo()}
        >
          <span class="app-bar__ring">
            <Icon name="sync" />
          </span>
          <span class="app-bar__label">Redo</span>
        </button>
        <button
          type="button"
          class="app-bar__command"
          disabled={state.inFlight || !state.canFillDown}
          onClick={() => activeController?.fillDown()}
        >
          <span class="app-bar__ring">
            <Icon name="arrow_downward" />
          </span>
          <span class="app-bar__label">Fill down</span>
        </button>
        <button
          type="button"
          class="app-bar__command"
          disabled={state.inFlight}
          onClick={() => activeController?.discard()}
        >
          <span class="app-bar__ring">
            <Icon name="close" />
          </span>
          <span class="app-bar__label">Discard</span>
        </button>
      </div>
    </>,
    gbAppBar
  );

  gbAppBar.hidden = false;
  gbAppBar.classList.add("is-open");
  document.body?.classList.add("app-bar-up");
}

function showSavedToast(message: string): void {
  if (!message || !document.body) return;
  let stack = document.querySelector<HTMLElement>("[data-orbit-toast-stack]");
  if (!stack) {
    stack = document.createElement("div");
    stack.className = "orbit-toast-stack";
    stack.setAttribute("data-orbit-toast-stack", "");
    stack.setAttribute("aria-live", "polite");
    document.body.appendChild(stack);
  }
  const toast = document.createElement("div");
  toast.className = "orbit-toast";
  toast.setAttribute("role", "status");
  const dismiss = () => {
    toast.classList.add("is-leaving");
    window.setTimeout(() => {
      render(null, toast);
      toast.remove();
    }, 220);
  };
  render(
    <>
      <span class="icon orbit-toast__icon" data-icon="check" aria-hidden="true" />
      <span class="orbit-toast__text">{message}</span>
      <button
        type="button"
        class="orbit-toast__close"
        aria-label="Dismiss notification"
        onClick={dismiss}
      >
        <Icon name="close" />
      </button>
    </>,
    toast
  );
  stack.appendChild(toast);
  window.setTimeout(dismiss, 4500);
}

function submitSelectForm(select: HTMLSelectElement | null): void {
  const form = select?.form ?? select?.closest("form");
  if (!form) return;
  if (typeof form.requestSubmit === "function") {
    form.requestSubmit();
  } else {
    form.submit();
  }
}

function closeQuickPop(): void {
  if (quickPopTd) {
    quickPopTd.classList.remove("gb-cell--pop-active");
    quickPopTd = null;
  }
  if (quickPopEl) {
    render(null, quickPopEl);
    quickPopEl.remove();
  }
  quickPopInput = null;
  quickPopController = null;
}

function hasVisibleNextSiblingCell(td: HTMLElement | null): boolean {
  let next = td?.nextElementSibling ?? null;
  while (next) {
    if (!next.classList.contains("is-col-filtered")) return true;
    next = next.nextElementSibling;
  }
  return false;
}

function openQuickPop(input: HTMLInputElement, controller: GradebookController): void {
  if (input.disabled) {
    closeQuickPop();
    return;
  }
  const td = input.closest<HTMLElement>("[data-gb-cell]");
  if (!td) {
    closeQuickPop();
    return;
  }
  if (!quickPopEl) {
    quickPopEl = document.createElement("div");
    quickPopEl.className = "gb-cell-pop";
    quickPopEl.setAttribute("role", "menu");
    quickPopEl.setAttribute("aria-label", "Quick mark options");
    quickPopEl.setAttribute("data-gb-quick-pop", "");
  }

  if (quickPopTd && quickPopTd !== td) {
    quickPopTd.classList.remove("gb-cell--pop-active");
  }
  quickPopTd = td;
  quickPopInput = input;
  quickPopController = controller;

  const pts =
    td.getAttribute("data-points-possible") ?? input.getAttribute("data-points-possible") ?? "";

  const handleAction = (action: string) => {
    if (quickPopInput && quickPopController) {
      quickPopController.applyQuickMark(quickPopInput, action);
    }
  };
  const preventFocusLoss = (ev: MouseEvent) => ev.preventDefault();

  render(
    <>
      <div class="gb-cell-pop__head">
        <span>Quick Mark</span>
        <span class="b3c-num">{pts ? `${pts} pts` : ""}</span>
      </div>
      <div class="gb-cell-pop__grid">
        <button
          type="button"
          class="gb-cell-pop__btn gb-cell-pop__btn--ok gb-cell-pop__btn--full"
          role="menuitem"
          data-gb-pop-action="full"
          onMouseDown={preventFocusLoss}
          onClick={() => handleAction("full")}
        >
          <Icon name="check" />
          <span>
            Full Credit (<span>{pts || "100"}</span>)
          </span>
        </button>
        <button
          type="button"
          class="gb-cell-pop__btn gb-cell-pop__btn--muted"
          role="menuitem"
          data-gb-pop-action="X"
          onMouseDown={preventFocusLoss}
          onClick={() => handleAction("X")}
        >
          <span>X Excused</span>
        </button>
        <button
          type="button"
          class="gb-cell-pop__btn gb-cell-pop__btn--bad"
          role="menuitem"
          data-gb-pop-action="M"
          onMouseDown={preventFocusLoss}
          onClick={() => handleAction("M")}
        >
          <span>M Missing</span>
        </button>
        <button
          type="button"
          class="gb-cell-pop__btn gb-cell-pop__btn--warn"
          role="menuitem"
          data-gb-pop-action="L"
          onMouseDown={preventFocusLoss}
          onClick={() => handleAction("L")}
        >
          <span>L Late</span>
        </button>
        <button
          type="button"
          class="gb-cell-pop__btn"
          role="menuitem"
          data-gb-pop-action="I"
          onMouseDown={preventFocusLoss}
          onClick={() => handleAction("I")}
        >
          <span>I Incomp.</span>
        </button>
        <button
          type="button"
          class="gb-cell-pop__btn gb-cell-pop__btn--full"
          role="menuitem"
          data-gb-pop-action="clear"
          onMouseDown={preventFocusLoss}
          onClick={() => handleAction("clear")}
        >
          <Icon name="close" />
          <span>Clear</span>
        </button>
      </div>
    </>,
    quickPopEl
  );

  td.classList.add("gb-cell--pop-active");
  if (quickPopEl.parentNode !== td) {
    td.appendChild(quickPopEl);
  }

  const rect = td.getBoundingClientRect();
  const wrap = controller.form.querySelector<HTMLElement>("[data-gb-grid-wrap]");
  const wrapRect = wrap ? wrap.getBoundingClientRect() : null;
  const rightLimit = wrapRect ? Math.min(window.innerWidth, wrapRect.right) : window.innerWidth;
  const flipLeft = rect.right + 190 > rightLimit || !hasVisibleNextSiblingCell(td);
  quickPopEl.classList.toggle("gb-cell-pop--flip-left", flipLeft);

  const bottomLimit = wrapRect ? Math.min(window.innerHeight, wrapRect.bottom) : window.innerHeight;
  const flipUp = rect.top + 175 > bottomLimit && rect.top > 180;
  quickPopEl.classList.toggle("gb-cell-pop--flip-up", flipUp);
}

function closeAllMenus(exceptDetails: HTMLDetailsElement | null): void {
  document
    .querySelectorAll<HTMLDetailsElement>(".gb-menu-wrap[open], .gb-col-menu[open]")
    .forEach((det) => {
      if (det !== exceptDetails) det.open = false;
    });
}

function getDrawerFocusable(drawer: HTMLElement | null): HTMLElement[] {
  if (!drawer) return [];
  return Array.from(drawer.querySelectorAll<HTMLElement>(DRAWER_FOCUSABLE_SELECTOR)).filter(
    (el) => !el.hidden && el.offsetParent !== null && !el.closest("[hidden]")
  );
}

function setBackgroundInertForDrawer(drawer: HTMLElement | null, makeInert: boolean): void {
  if (!makeInert) {
    drawerInertNodes.forEach((node) => {
      if (node) node.inert = false;
    });
    drawerInertNodes = [];
    return;
  }
  setBackgroundInertForDrawer(drawer, false);
  if (!drawer || !document.body) return;
  let cur: HTMLElement | null = drawer;
  while (cur && cur !== document.body && cur.parentElement) {
    const parent: HTMLElement = cur.parentElement;
    let child = parent.firstElementChild as HTMLElement | null;
    while (child) {
      if (
        child !== cur &&
        !child.hasAttribute("data-gb-drawer-backdrop") &&
        child.tagName !== "SCRIPT" &&
        child.tagName !== "STYLE" &&
        !child.inert
      ) {
        child.inert = true;
        drawerInertNodes.push(child);
      }
      child = child.nextElementSibling as HTMLElement | null;
    }
    cur = parent;
  }
}

function closeNewAssignmentDrawer(restoreFocus: boolean): boolean {
  const drawer = document.querySelector<HTMLElement>("[data-gb-new-drawer]");
  const backdrop = document.querySelector<HTMLElement>("[data-gb-drawer-backdrop]");
  if (!drawer || !drawer.classList.contains("is-open")) {
    setBackgroundInertForDrawer(null, false);
    return false;
  }
  drawer.classList.remove("is-open");
  drawer.hidden = true;
  if (backdrop) {
    backdrop.classList.remove("is-open");
    backdrop.hidden = true;
  }
  setBackgroundInertForDrawer(drawer, false);
  const returnTarget = drawerPreviouslyFocused as HTMLElement | null;
  drawerPreviouslyFocused = null;
  if (restoreFocus) {
    if (returnTarget?.isConnected && typeof returnTarget.focus === "function") {
      returnTarget.focus();
    } else {
      document.querySelector<HTMLElement>("[data-gb-open-drawer]")?.focus();
    }
  }
  return true;
}

function openNewAssignmentDrawer(): void {
  const drawer = document.querySelector<HTMLElement>("[data-gb-new-drawer]");
  const backdrop = document.querySelector<HTMLElement>("[data-gb-drawer-backdrop]");
  if (!drawer) return;
  drawerPreviouslyFocused = document.activeElement;
  closeQuickPop();
  closeAllMenus(null);
  drawer.hidden = false;
  drawer.classList.add("is-open");
  if (backdrop) {
    backdrop.hidden = false;
    backdrop.classList.add("is-open");
  }
  setBackgroundInertForDrawer(drawer, true);
  const firstField = drawer.querySelector<HTMLElement>(
    '#asgn-title, input:not([type="hidden"]):not([disabled])'
  );
  const focusables = getDrawerFocusable(drawer);
  const initialTarget = firstField ?? (focusables.length > 0 ? focusables[0] : drawer);
  initialTarget?.focus();
}

export function mountGradebookPage(page: HTMLElement): () => void {
  const ac = new AbortController();
  const { signal } = ac;

  const periodSelect = page.querySelector<HTMLSelectElement>("[data-gb-period-select]");
  const periodSubmit = page.querySelector<HTMLElement>("[data-gb-period-submit]");
  if (periodSelect) {
    if (periodSubmit) periodSubmit.hidden = true;
    periodSelect.addEventListener("change", () => submitSelectForm(periodSelect), { signal });
  }

  const sectionSelect = page.querySelector<HTMLSelectElement>("[data-gb-section-select]");
  const sectionSubmit = page.querySelector<HTMLElement>("[data-gb-section-submit]");
  if (sectionSelect) {
    if (sectionSubmit) sectionSubmit.hidden = true;
    sectionSelect.addEventListener("change", () => submitSelectForm(sectionSelect), { signal });
  }

  page
    .querySelector<HTMLElement>("[data-gb-open-drawer]")
    ?.addEventListener("click", openNewAssignmentDrawer, { signal });
  page
    .querySelector<HTMLElement>("[data-gb-drawer-backdrop]")
    ?.addEventListener("click", () => closeNewAssignmentDrawer(true), { signal });
  page.querySelectorAll<HTMLElement>("[data-gb-close-drawer]").forEach((btn) => {
    btn.addEventListener("click", () => closeNewAssignmentDrawer(true), { signal });
  });

  const catFilter = page.querySelector<HTMLSelectElement>("[data-gb-cat-filter]");
  catFilter?.addEventListener(
    "change",
    () => {
      const selected = catFilter.value || "all";
      page.querySelectorAll<HTMLElement>("th[data-category-id], td[data-category-id]").forEach((el) => {
        const match = selected === "all" || el.getAttribute("data-category-id") === selected;
        el.classList.toggle("is-col-filtered", !match);
      });
      if (quickPopTd?.classList.contains("is-col-filtered")) {
        closeQuickPop();
      }
    },
    { signal }
  );

  const stuFilter = page.querySelector<HTMLInputElement>("[data-gb-stu-filter]");
  const filterEmpty = page.querySelector<HTMLElement>("[data-gb-filter-empty]");
  stuFilter?.addEventListener(
    "input",
    () => {
      const q = (stuFilter.value || "").trim().toLowerCase();
      const rows = page.querySelectorAll<HTMLElement>("tr[data-gb-student-row]");
      let visibleCount = 0;
      rows.forEach((row) => {
        const nameEl = row.querySelector(".gb-student-name");
        const metaEl = row.querySelector(".gb-student-meta");
        const hay = `${nameEl?.textContent ?? ""} ${metaEl?.textContent ?? ""}`.toLowerCase();
        const hidden = q !== "" && !hay.includes(q);
        row.classList.toggle("is-row-filtered", hidden);
        if (!hidden) visibleCount += 1;
      });
      if (filterEmpty) filterEmpty.hidden = !(rows.length > 0 && visibleCount === 0);
      if (quickPopTd?.closest("tr")?.classList.contains("is-row-filtered")) {
        closeQuickPop();
      }
    },
    { signal }
  );

  page.addEventListener(
    "toggle",
    (event) => {
      const det = event.target as HTMLDetailsElement | null;
      if (det?.open && (det.classList.contains("gb-menu-wrap") || det.classList.contains("gb-col-menu"))) {
        closeAllMenus(det);
      }
    },
    { capture: true, signal }
  );

  document.addEventListener(
    "mousedown",
    (event) => {
      const target = event.target as HTMLElement | null;
      if (
        quickPopTd &&
        (!target || (!target.closest("[data-gb-quick-pop]") && !target.closest("[data-gb-cell-input]")))
      ) {
        closeQuickPop();
      }
      if (!target || (!target.closest(".gb-menu-wrap") && !target.closest(".gb-col-menu"))) {
        closeAllMenus(null);
      }
    },
    { signal }
  );

  document.addEventListener(
    "keydown",
    (event) => {
      if (event.key === 'Tab') {
        const openDrawer = document.querySelector<HTMLElement>("[data-gb-new-drawer].is-open");
        if (openDrawer) {
          const focusables = getDrawerFocusable(openDrawer);
          if (focusables.length === 0) {
            event.preventDefault();
            openDrawer.focus();
            return;
          }
          const first = focusables[0];
          const last = focusables[focusables.length - 1];
          if (event.shiftKey) {
            if (document.activeElement === first || !openDrawer.contains(document.activeElement)) {
              event.preventDefault();
              last.focus();
            }
          } else if (document.activeElement === last || !openDrawer.contains(document.activeElement)) {
            event.preventDefault();
            first.focus();
          }
        }
        return;
      }
      if (event.key !== "Escape") return;
      if (closeNewAssignmentDrawer(true)) {
        event.preventDefault();
        return;
      }
      const openMenu = document.querySelector(".gb-menu-wrap[open], .gb-col-menu[open]");
      if (openMenu) {
        event.preventDefault();
        closeAllMenus(null);
        return;
      }
      if (quickPopTd) {
        event.preventDefault();
        closeQuickPop();
        return;
      }
      if (
        activeController?.form.isConnected &&
        gbAppBar?.classList.contains("is-open")
      ) {
        event.preventDefault();
        activeController.discard();
      }
    },
    { signal }
  );

  return () => {
    ac.abort();
    closeNewAssignmentDrawer(false);
    closeAllMenus(null);
    closeQuickPop();
  };
}

export function mountGradebookForm(hostEl: HTMLElement): () => void {
  const form = hostEl as HTMLFormElement;
  const ac = new AbortController();
  const { signal } = ac;

  const inlineToolbar = form.querySelector<HTMLElement>(".gb-toolbar");
  if (inlineToolbar) inlineToolbar.hidden = true;

  const saveUrl = form.getAttribute("action") ?? "";
  const periodInput = form.querySelector<HTMLInputElement>('input[name="gradingPeriodId"]');
  const csrfInput = form.querySelector<HTMLInputElement>('input[name="_csrf"]');
  const dirtyBadge = form.querySelector<HTMLElement>("[data-gb-dirty-badge]");
  const statusLive = form.querySelector<HTMLElement>("[data-gb-status-live]");
  const saveBtn = form.querySelector<HTMLButtonElement>("[data-gb-save-btn]");
  const undoBtn = form.querySelector<HTMLButtonElement>("[data-gb-undo-btn]");
  const redoBtn = form.querySelector<HTMLButtonElement>("[data-gb-redo-btn]");
  const fillDownBtn = form.querySelector<HTMLButtonElement>("[data-gb-fill-down-btn]");
  const errorBox = form.querySelector<HTMLElement>("[data-gb-ajax-error]");

  const history = new HistoryStack(MAX_HISTORY);
  let lastFocused: HTMLInputElement | null = null;
  const baseline: Record<string, string> = Object.create(null);
  let inFlight = false;

  const cellKey = (input: HTMLInputElement): string =>
    `${input.getAttribute("data-student-id")}:${input.getAttribute("data-assignment-id")}`;

  const allInputs = (): HTMLInputElement[] =>
    Array.from(form.querySelectorAll<HTMLInputElement>("[data-gb-cell-input]"));

  const findInput = (row: number, col: number): HTMLInputElement | null =>
    form.querySelector<HTMLInputElement>(`[data-gb-cell-input][data-row="${row}"][data-col="${col}"]`);

  const isInputVisible = (input: HTMLInputElement | null): boolean => {
    if (!input || input.disabled) return false;
    if (input.closest("[data-gb-cell]")?.classList.contains("is-col-filtered")) return false;
    if (input.closest("tr")?.classList.contains("is-row-filtered")) return false;
    return true;
  };

  function findNextVisibleInput(
    startRow: number,
    startCol: number,
    dRow: number,
    dCol: number
  ): HTMLInputElement | null {
    let r = startRow + dRow;
    let c = startCol + dCol;
    while (r >= 0 && c >= 0) {
      const candidate = findInput(r, c);
      if (!candidate) return null;
      if (isInputVisible(candidate)) return candidate;
      r += dRow;
      c += dCol;
    }
    return null;
  }

  function syncCellClasses(input: HTMLInputElement): void {
    const td = input.closest<HTMLElement>("[data-gb-cell]");
    if (!td) return;
    const key = cellKey(input);
    const dirty = input.value.trim() !== (baseline[key] ?? "").trim();
    const info = classifyShorthand(input.value);

    td.classList.toggle("gb-cell--dirty", dirty);
    td.classList.toggle("gb-cell--invalid", !info.valid);
    td.classList.toggle("gb-cell--missing", info.valid && info.status === "missing");
    td.classList.toggle("gb-cell--late", info.valid && info.status === "late");
    td.classList.toggle("gb-cell--exempt", info.valid && info.status === "exempt");
    td.classList.toggle("gb-cell--incomplete", info.valid && info.status === "incomplete");
    td.setAttribute("data-dirty", dirty ? "true" : "false");
    input.setAttribute("aria-invalid", info.valid ? "false" : "true");
  }

  const dirtyInputs = (): HTMLInputElement[] =>
    allInputs().filter(
      (input) => !input.disabled && input.value.trim() !== (baseline[cellKey(input)] ?? "").trim()
    );

  function showError(msg: string): void {
    if (!errorBox) return;
    errorBox.hidden = !msg;
    errorBox.textContent = msg;
  }

  function updateToolbarState(): void {
    const dirty = dirtyInputs();
    if (dirtyBadge) {
      dirtyBadge.hidden = dirty.length === 0;
      dirtyBadge.textContent =
        dirty.length === 1 ? "1 unsaved cell" : `${dirty.length} unsaved cells`;
    }
    if (undoBtn) undoBtn.disabled = !history.canUndo;
    if (redoBtn) redoBtn.disabled = !history.canRedo;

    const shouldShowBar = form.isConnected && (dirty.length > 0 || inFlight);
    if (!shouldShowBar) {
      if (activeController?.form === form) {
        renderAppBar({
          open: false,
          inFlight: false,
          dirtyCount: 0,
          canUndo: false,
          canRedo: false,
          canFillDown: false,
        });
      }
      return;
    }
    activeController = controllerApi;
    renderAppBar({
      open: true,
      inFlight,
      dirtyCount: dirty.length,
      canUndo: history.canUndo,
      canRedo: history.canRedo,
      canFillDown: Boolean(lastFocused),
    });
  }

  function applyHistoryEntry(changes: CellDelta[], direction: "undo" | "redo"): void {
    let lastInput: HTMLInputElement | null = null;
    for (const c of changes) {
      const input = findInput(c.row, c.col);
      if (!input || input.disabled) continue;
      input.value = direction === "undo" ? c.before : c.after;
      input.setAttribute("data-prev-value", input.value);
      syncCellClasses(input);
      lastInput = input;
    }
    if (lastInput && isInputVisible(lastInput)) {
      lastInput.focus();
    }
    updateToolbarState();
  }

  function undo(): void {
    const entry = history.undo();
    if (entry) applyHistoryEntry(entry, "undo");
  }

  function redo(): void {
    const entry = history.redo();
    if (entry) applyHistoryEntry(entry, "redo");
  }

  function discardChanges(): void {
    const changed = dirtyInputs();
    if (changed.length === 0) {
      history.clear();
      updateToolbarState();
      return;
    }
    for (const input of changed) {
      const orig = baseline[cellKey(input)] ?? "";
      input.value = orig;
      input.setAttribute("data-prev-value", orig);
      syncCellClasses(input);
    }
    history.clear();
    showError("");
    updateToolbarState();
    showSavedToast("Discarded unsaved gradebook changes.");
  }

  function focusCell(input: HTMLInputElement | null): void {
    if (!input || input.disabled) return;
    input.focus();
    if (typeof input.select === "function") input.select();
  }

  function applyQuickMark(input: HTMLInputElement, action: string): void {
    if (input.disabled) return;
    const td = input.closest<HTMLElement>("[data-gb-cell]");
    const pts =
      td?.getAttribute("data-points-possible") ?? input.getAttribute("data-points-possible") ?? "";
    const prev = input.getAttribute("data-prev-value") ?? input.value;
    const nextVal = computeQuickMarkValue(action, input.value, pts);

    const row = parseInt(input.getAttribute("data-row") ?? "", 10);
    const col = parseInt(input.getAttribute("data-col") ?? "", 10);
    if (prev !== nextVal) {
      input.value = nextVal;
      input.setAttribute("data-prev-value", nextVal);
      syncCellClasses(input);
      if (!Number.isNaN(row) && !Number.isNaN(col)) {
        history.push([{ row, col, before: prev, after: nextVal }]);
      }
      updateToolbarState();
    }
    if (!Number.isNaN(row) && !Number.isNaN(col)) {
      focusCell(findNextVisibleInput(row, col, 1, 0));
    }
  }

  function fillColumnAction(assignmentId: string | null, fillValue: string, clearAll: boolean): number {
    if (!assignmentId) return 0;
    const targets = Array.from(
      form.querySelectorAll<HTMLInputElement>(
        `[data-gb-cell-input][data-assignment-id="${assignmentId}"]`
      )
    );
    const changes: CellDelta[] = [];
    for (const input of targets) {
      if (!isInputVisible(input)) continue;
      const cur = input.value;
      const shouldUpdate = clearAll ? cur.trim() !== "" : cur.trim() === "";
      if (!shouldUpdate || cur === fillValue) continue;
      const row = parseInt(input.getAttribute("data-row") ?? "", 10);
      const col = parseInt(input.getAttribute("data-col") ?? "", 10);
      if (!Number.isNaN(row) && !Number.isNaN(col)) {
        changes.push({ row, col, before: cur, after: fillValue });
      }
      input.value = fillValue;
      input.setAttribute("data-prev-value", fillValue);
      syncCellClasses(input);
    }
    if (changes.length > 0) {
      history.push(changes);
      updateToolbarState();
    }
    return changes.length;
  }

  function fillDownFrom(sourceInput: HTMLInputElement | null): void {
    if (!sourceInput || sourceInput.disabled) return;
    const startRow = parseInt(sourceInput.getAttribute("data-row") ?? "", 10);
    const col = parseInt(sourceInput.getAttribute("data-col") ?? "", 10);
    if (Number.isNaN(startRow) || Number.isNaN(col)) return;
    const fillValue = sourceInput.value;
    const changes: CellDelta[] = [];
    for (let r = startRow + 1; ; r += 1) {
      const target = findInput(r, col);
      if (!target) break;
      if (!isInputVisible(target) || target.value === fillValue) continue;
      changes.push({ row: r, col, before: target.value, after: fillValue });
      target.value = fillValue;
      target.setAttribute("data-prev-value", fillValue);
      syncCellClasses(target);
    }
    history.push(changes);
    updateToolbarState();
    if (statusLive && changes.length > 0) {
      statusLive.textContent = `Filled ${changes.length} cell(s) down.`;
    }
  }

  function handlePaste(event: ClipboardEvent, startInput: HTMLInputElement): void {
    const text = event.clipboardData?.getData("text/plain") ?? "";
    const grid = parseTsvClipboard(text);
    if (!grid) return;
    event.preventDefault();
    const startRow = parseInt(startInput.getAttribute("data-row") ?? "", 10);
    const startCol = parseInt(startInput.getAttribute("data-col") ?? "", 10);
    if (Number.isNaN(startRow) || Number.isNaN(startCol)) return;

    const changes: CellDelta[] = [];
    grid.forEach((cols, rOffset) => {
      cols.forEach((nextVal, cOffset) => {
        const r = startRow + rOffset;
        const c = startCol + cOffset;
        const target = findInput(r, c);
        if (!target || target.disabled) return;
        if (target.value !== nextVal) {
          changes.push({ row: r, col: c, before: target.value, after: nextVal });
          target.value = nextVal;
          target.setAttribute("data-prev-value", nextVal);
          syncCellClasses(target);
        }
      });
    });
    history.push(changes);
    updateToolbarState();
    if (statusLive && changes.length > 0) {
      statusLive.textContent = `Pasted ${changes.length} cell(s).`;
    }
  }

  function updateStudentGradeDisplay(studentId: string, grade: ServerGrade | undefined): void {
    const pill = form.querySelector<HTMLElement>(`[data-gb-grade-pill="${studentId}"]`);
    if (!pill) return;
    pill.classList.remove(
      "gb-grade-pill--high",
      "gb-grade-pill--mid",
      "gb-grade-pill--low",
      "gb-grade-pill--inc"
    );
    if (!grade || (grade.percent == null && !grade.letterGrade)) {
      pill.textContent = "\u2014";
      return;
    }
    const parts: string[] = [];
    if (grade.percent != null) parts.push(`${grade.percent}%`);
    if (grade.letterGrade) parts.push(grade.letterGrade);
    pill.textContent = parts.join(" ");
    if (grade.incomplete) {
      pill.classList.add("gb-grade-pill--inc");
    } else if (grade.percent != null) {
      const num = parseFloat(String(grade.percent));
      if (num >= 80) pill.classList.add("gb-grade-pill--high");
      else if (num >= 60) pill.classList.add("gb-grade-pill--mid");
      else pill.classList.add("gb-grade-pill--low");
    }
  }

  function saveOptimistically(): void {
    if (inFlight) return;
    const dirty = dirtyInputs();
    const invalid = dirty.filter((i) => !classifyShorthand(i.value).valid);
    if (invalid.length > 0) {
      showError("Fix highlighted invalid score entries before saving.");
      focusCell(invalid[0]);
      return;
    }
    if (dirty.length === 0) {
      if (statusLive) statusLive.textContent = "All scores are already saved.";
      return;
    }

    const payload = {
      gradingPeriodId: periodInput ? parseInt(periodInput.value, 10) : 0,
      cells: dirty.map((input) => {
        const expected = input.getAttribute("data-updated-at");
        return {
          studentId: parseInt(input.getAttribute("data-student-id") ?? "0", 10),
          assignmentId: parseInt(input.getAttribute("data-assignment-id") ?? "0", 10),
          input: input.value.trim(),
          expectedUpdatedAt: expected && expected.length > 0 ? expected : null,
        };
      }),
    };

    const headers: Record<string, string> = {
      "Content-Type": "application/json",
      Accept: "application/json",
    };
    if (csrfInput?.value) {
      headers["X-CSRF-TOKEN"] = csrfInput.value;
    }

    inFlight = true;
    showError("");
    if (saveBtn) {
      saveBtn.disabled = true;
      saveBtn.textContent = "Saving\u2026";
    }
    updateToolbarState();

    void fetch(saveUrl, {
      method: "POST",
      credentials: "same-origin",
      headers,
      body: JSON.stringify(payload),
      signal,
    })
      .then(async (resp) => ({ status: resp.status, data: (await resp.json()) as ServerSaveResponse }))
      .then((result) => {
        if (!result.data?.ok) {
          showError(result.data?.error ?? "Could not save scores.");
          return;
        }
        const updatedByKey: Record<string, { display?: string; updatedAt?: string }> = Object.create(null);
        for (const c of result.data.cells ?? []) {
          updatedByKey[`${c.studentId}:${c.assignmentId}`] = c;
        }
        for (const input of dirty) {
          const key = cellKey(input);
          const serverCell = updatedByKey[key];
          if (!serverCell) {
            // The server reports every submitted cell; never blank one it did not mention.
            continue;
          }
          input.value = serverCell.display ?? "";
          input.setAttribute("data-updated-at", serverCell.updatedAt ?? "");
          const stamp = input.parentElement?.querySelector<HTMLInputElement>('input[type="hidden"]');
          if (stamp) stamp.value = serverCell.updatedAt ?? "";
          input.setAttribute("data-prev-value", input.value);
          baseline[key] = input.value;
          syncCellClasses(input);
        }
        if (result.data.grades) {
          for (const [sid, grade] of Object.entries(result.data.grades)) {
            updateStudentGradeDisplay(sid, grade);
          }
        }
        const savedCount = result.data.savedCount ?? 0;
        if (statusLive) statusLive.textContent = `Saved ${savedCount} score(s).`;
        history.clear();
        inFlight = false;
        updateToolbarState();
        showSavedToast(`Saved ${savedCount} score${savedCount === 1 ? "." : "s."}`);
      })
      .catch(() => {
        if (!signal.aborted) {
          showError("Network error while saving scores. Try again.");
        }
      })
      .finally(() => {
        inFlight = false;
        if (saveBtn) {
          saveBtn.disabled = false;
          saveBtn.textContent = "Save Scores";
        }
        updateToolbarState();
      });
  }

  const controllerApi: GradebookController = {
    form,
    save: saveOptimistically,
    undo,
    redo,
    fillDown: () => fillDownFrom(lastFocused ?? allInputs()[0] ?? null),
    discard: discardChanges,
    applyQuickMark,
  };

  allInputs().forEach((input) => {
    baseline[cellKey(input)] = input.value;
    input.setAttribute("data-prev-value", input.value);
    syncCellClasses(input);
  });
  updateToolbarState();

  form.addEventListener(
    "focusin",
    (event) => {
      const input = (event.target as HTMLElement | null)?.closest<HTMLInputElement>(
        "[data-gb-cell-input]"
      );
      if (input) {
        lastFocused = input;
        openQuickPop(input, controllerApi);
      }
    },
    { signal }
  );

  form.addEventListener(
    "click",
    (event) => {
      const target = event.target as HTMLElement | null;
      const cellInput = target?.closest<HTMLInputElement>("[data-gb-cell-input]");
      if (cellInput && !cellInput.disabled && !quickPopTd && cellInput.value.trim() === "") {
        openQuickPop(cellInput, controllerApi);
      }
      const fillBtn = target?.closest<HTMLElement>("[data-gb-col-fill]");
      if (!fillBtn) return;
      const targetId = fillBtn.getAttribute("data-gb-col-target");
      const fillVal = fillBtn.getAttribute("data-gb-col-fill") ?? "";
      const clearAll = fillBtn.getAttribute("data-gb-col-clear") === "all";
      const count = fillColumnAction(targetId, fillVal, clearAll);
      const details = fillBtn.closest<HTMLDetailsElement>("details");
      if (details) details.open = false;
      if (count > 0) {
        showSavedToast(
          clearAll
            ? `Cleared ${count} cell${count === 1 ? "" : "s"} (unsaved).`
            : `Filled ${count} empty cell${count === 1 ? "" : "s"} with "${fillVal}" (unsaved).`
        );
      } else {
        showSavedToast(
          clearAll ? "Column is already clear." : "No empty cells to fill in this column."
        );
      }
    },
    { signal }
  );

  form.addEventListener(
    "input",
    (event) => {
      const input = (event.target as HTMLElement | null)?.closest<HTMLInputElement>(
        "[data-gb-cell-input]"
      );
      if (!input) return;
      if (quickPopInput === input && /^[0-9.]/.test(input.value.trim())) {
        closeQuickPop();
      }
      syncCellClasses(input);
      updateToolbarState();
    },
    { signal }
  );

  form.addEventListener(
    "change",
    (event) => {
      const input = (event.target as HTMLElement | null)?.closest<HTMLInputElement>(
        "[data-gb-cell-input]"
      );
      if (!input) return;
      const prev = input.getAttribute("data-prev-value") ?? "";
      if (prev !== input.value) {
        const row = parseInt(input.getAttribute("data-row") ?? "", 10);
        const col = parseInt(input.getAttribute("data-col") ?? "", 10);
        if (!Number.isNaN(row) && !Number.isNaN(col)) {
          history.push([{ row, col, before: prev, after: input.value }]);
        }
        input.setAttribute("data-prev-value", input.value);
      }
      syncCellClasses(input);
      updateToolbarState();
    },
    { signal }
  );

  form.addEventListener(
    "paste",
    (event) => {
      const input = (event.target as HTMLElement | null)?.closest<HTMLInputElement>(
        "[data-gb-cell-input]"
      );
      if (input) handlePaste(event, input);
    },
    { signal }
  );

  form.addEventListener(
    "keydown",
    (event) => {
      const mod = event.ctrlKey || event.metaKey;
      const keyLower = event.key.toLowerCase();

      if (mod && keyLower === "z" && !event.shiftKey) {
        event.preventDefault();
        undo();
        return;
      }
      if (mod && (keyLower === "y" || (keyLower === "z" && event.shiftKey))) {
        event.preventDefault();
        redo();
        return;
      }
      if (mod && keyLower === "s") {
        event.preventDefault();
        saveOptimistically();
        return;
      }

      const input = (event.target as HTMLElement | null)?.closest<HTMLInputElement>(
        "[data-gb-cell-input]"
      );
      if (!input) return;

      if (!mod && !event.altKey) {
        if (event.key === "." || (event.key.length === 1 && event.key >= "0" && event.key <= "9")) {
          closeQuickPop();
        } else if (event.key === " " && input.value.trim() === "") {
          event.preventDefault();
          openQuickPop(input, controllerApi);
          return;
        }
      }

      if (mod && keyLower === "d") {
        event.preventDefault();
        fillDownFrom(input);
        return;
      }

      const row = parseInt(input.getAttribute("data-row") ?? "", 10);
      const col = parseInt(input.getAttribute("data-col") ?? "", 10);
      if (Number.isNaN(row) || Number.isNaN(col)) return;

      if (event.key === "Enter") {
        event.preventDefault();
        focusCell(findNextVisibleInput(row, col, event.shiftKey ? -1 : 1, 0));
        return;
      }
      if (event.key === "ArrowDown") {
        event.preventDefault();
        focusCell(findNextVisibleInput(row, col, 1, 0));
        return;
      }
      if (event.key === "ArrowUp") {
        event.preventDefault();
        focusCell(findNextVisibleInput(row, col, -1, 0));
        return;
      }
      if (event.key === "Tab") {
        const target = findNextVisibleInput(row, col, 0, event.shiftKey ? -1 : 1);
        if (target) {
          event.preventDefault();
          focusCell(target);
        }
        return;
      }
      if (event.key === "ArrowRight") {
        const atEnd =
          input.selectionStart === input.value.length && input.selectionEnd === input.value.length;
        const allSel = input.selectionStart === 0 && input.selectionEnd === input.value.length;
        if (input.value === "" || atEnd || allSel) {
          const right = findNextVisibleInput(row, col, 0, 1);
          if (right) {
            event.preventDefault();
            focusCell(right);
          }
        }
        return;
      }
      if (event.key === "ArrowLeft") {
        const atStart = input.selectionStart === 0 && input.selectionEnd === 0;
        const fullSel = input.selectionStart === 0 && input.selectionEnd === input.value.length;
        if (input.value === "" || atStart || fullSel) {
          const left = findNextVisibleInput(row, col, 0, -1);
          if (left) {
            event.preventDefault();
            focusCell(left);
          }
        }
      }
    },
    { signal }
  );

  undoBtn?.addEventListener("click", undo, { signal });
  redoBtn?.addEventListener("click", redo, { signal });
  fillDownBtn?.addEventListener(
    "click",
    () => fillDownFrom(lastFocused ?? allInputs()[0] ?? null),
    { signal }
  );

  form.addEventListener(
    "submit",
    (event) => {
      if (typeof fetch !== "function") return;
      event.preventDefault();
      saveOptimistically();
    },
    { signal }
  );

  return () => {
    ac.abort();
    closeQuickPop();
    if (activeController?.form === form) {
      activeController = null;
      renderAppBar({
        open: false,
        inFlight: false,
        dirtyCount: 0,
        canUndo: false,
        canRedo: false,
        canFillDown: false,
      });
    }
  };
}
