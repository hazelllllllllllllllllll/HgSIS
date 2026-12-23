import {
  formatFieldValue,
  formatGroupLabels,
  formatSpecialFactorsSummary,
} from "./bindings";

type SaveState = "saved" | "dirty" | "saving" | "error";

function setSaveState(studio: HTMLElement, state: SaveState, text: string): void {
  const indicator = studio.querySelector<HTMLElement>("[data-studio-save-state]");
  if (!indicator) return;
  indicator.classList.remove(
    "sped-studio-save--saved",
    "sped-studio-save--dirty",
    "sped-studio-save--saving",
    "sped-studio-save--error"
  );
  indicator.classList.add(`sped-studio-save--${state}`);
  const label = indicator.querySelector<HTMLElement>("[data-studio-save-text]");
  if (label) {
    label.textContent = text;
  } else {
    indicator.textContent = text;
  }
}

function showLiveBanner(studio: HTMLElement, kind: "ok" | "error" | "", message: string): void {
  const banner = studio.querySelector<HTMLElement>("[data-studio-live-banner]");
  if (!banner) return;
  if (!message) {
    banner.hidden = true;
    banner.textContent = "";
    return;
  }
  banner.classList.remove("sped-studio-alert--ok", "sped-studio-alert--error");
  if (kind === "error") banner.classList.add("sped-studio-alert--error");
  else if (kind === "ok") banner.classList.add("sped-studio-alert--ok");
  banner.textContent = message;
  banner.hidden = false;
}

function syncSingleBinding(studio: HTMLElement, el: HTMLElement): void {
  const key = el.getAttribute("data-iep-source");
  if (!key) return;
  const formatted = formatFieldValue(el);
  studio.querySelectorAll<HTMLElement>(`[data-iep-bind="${key}"]`).forEach((t) => {
    t.textContent = formatted;
  });
}

function syncGroupBinding(studio: HTMLElement, groupKey: string | null): void {
  if (!groupKey) return;
  const boxes = studio.querySelectorAll<HTMLInputElement>(
    `input[type="checkbox"][data-iep-group="${groupKey}"]`
  );
  const labels: string[] = [];
  boxes.forEach((box) => {
    if (box.checked) {
      labels.push(box.getAttribute("data-iep-label") ?? box.value ?? "");
    }
  });
  const text = formatGroupLabels(labels);
  studio.querySelectorAll<HTMLElement>(`[data-iep-bind="${groupKey}"]`).forEach((t) => {
    t.textContent = text;
  });
}

function syncSpecialFactors(studio: HTMLElement): void {
  const rows = studio.querySelectorAll<HTMLElement>("[data-special-factor-row]");
  if (rows.length === 0) return;
  const items = Array.from(rows).map((row) => {
    const box = row.querySelector<HTMLInputElement>('input[type="checkbox"]');
    const label = row.getAttribute("data-special-factor-label") ?? "";
    const noteEl = row.querySelector<HTMLInputElement | HTMLTextAreaElement>(
      'input[type="text"], textarea'
    );
    return {
      checked: Boolean(box?.checked),
      label,
      note: noteEl?.value ?? "",
    };
  });
  const text = formatSpecialFactorsSummary(items);
  studio.querySelectorAll<HTMLElement>('[data-iep-bind="specialFactorsSummary"]').forEach((t) => {
    t.textContent = text;
  });
}

function switchRightTab(studio: HTMLElement, tabName: string): void {
  studio.querySelectorAll<HTMLElement>("[data-studio-right-tab]").forEach((tab) => {
    const active = tab.getAttribute("data-studio-right-tab") === tabName;
    tab.setAttribute("aria-selected", active ? "true" : "false");
  });
  studio.querySelectorAll<HTMLElement>("[data-studio-right-panel]").forEach((panel) => {
    panel.hidden = panel.getAttribute("data-studio-right-panel") !== tabName;
  });
}

function switchMobilePane(studio: HTMLElement, pane: string): void {
  studio.setAttribute("data-mobile-pane", pane);
  studio.querySelectorAll<HTMLElement>("[data-studio-mobile-tab]").forEach((btn) => {
    const active = btn.getAttribute("data-studio-mobile-tab") === pane;
    btn.setAttribute("aria-selected", active ? "true" : "false");
  });
  if (pane === "doc" || pane === "context") {
    switchRightTab(studio, pane);
  }
}

export function mountSpedIepStudio(studio: HTMLElement): () => void {
  const ac = new AbortController();
  const { signal } = ac;

  let isDirty = false;
  const activeSection = studio.getAttribute("data-active-section") ?? "";

  function markDirty(): void {
    if (!isDirty) {
      isDirty = true;
      setSaveState(studio, "dirty", "Unsaved changes");
    }
  }

  function markSaved(message: string): void {
    isDirty = false;
    setSaveState(studio, "saved", "All changes saved");
    if (message) {
      showLiveBanner(studio, "ok", message);
    }
  }

  if (activeSection) {
    const activeDocSection = studio.querySelector<HTMLElement>(
      `[data-doc-section="${activeSection}"]`
    );
    if (activeDocSection && typeof activeDocSection.scrollIntoView === "function") {
      try {
        activeDocSection.scrollIntoView({ block: "nearest", behavior: "auto" });
      } catch {
        activeDocSection.scrollIntoView();
      }
    }
  }

  studio.addEventListener(
    "click",
    (event) => {
      const target = event.target as HTMLElement | null;

      const rightTab = target?.closest<HTMLElement>("[data-studio-right-tab]");
      if (rightTab) {
        event.preventDefault();
        switchRightTab(studio, rightTab.getAttribute("data-studio-right-tab") ?? "doc");
        return;
      }

      const mobileTab = target?.closest<HTMLElement>("[data-studio-mobile-tab]");
      if (mobileTab) {
        event.preventDefault();
        switchMobilePane(studio, mobileTab.getAttribute("data-studio-mobile-tab") ?? "edit");
        return;
      }

      const presetBtn = target?.closest<HTMLElement>("[data-accomm-preset]");
      if (presetBtn) {
        event.preventDefault();
        const cat = presetBtn.getAttribute("data-preset-category") ?? "instructional";
        const scope = presetBtn.getAttribute("data-preset-scope") ?? "classroom";
        const desc = presetBtn.getAttribute("data-preset-description") ?? "";
        const form = studio.querySelector<HTMLFormElement>("[data-accomm-add-form]");
        if (form) {
          const catEl = form.querySelector<HTMLSelectElement>('[name="category"]');
          const scopeEl = form.querySelector<HTMLSelectElement>('[name="accommodationScope"]');
          const descEl = form.querySelector<HTMLInputElement | HTMLTextAreaElement>(
            '[name="description"]'
          );
          if (catEl) catEl.value = cat;
          if (scopeEl) scopeEl.value = scope;
          if (descEl) {
            descEl.value = desc;
            descEl.focus();
          }
          markDirty();
        }
        return;
      }

      const prefillBtn = target?.closest<HTMLElement>("[data-pwn-prefill]");
      if (prefillBtn) {
        event.preventDefault();
        const targetId = prefillBtn.getAttribute("data-pwn-prefill-target") ?? "";
        const prefillText = prefillBtn.getAttribute("data-pwn-prefill-text") ?? "";
        const targetEl = targetId
          ? (document.getElementById(targetId) as HTMLInputElement | HTMLTextAreaElement | null)
          : null;
        if (targetEl && prefillText) {
          targetEl.value = prefillText;
          targetEl.focus();
          markDirty();
        }
        return;
      }

      const navLink = target?.closest<HTMLElement>("[data-studio-nav-link]");
      if (navLink && isDirty) {
        const proceed = window.confirm(
          "You have unsaved changes in this section. Leave without saving?"
        );
        if (!proceed) {
          event.preventDefault();
        } else {
          isDirty = false;
        }
      }
    },
    { signal }
  );

  const meetingSelect = studio.querySelector<HTMLSelectElement>("[data-meeting-section-select]");
  meetingSelect?.addEventListener(
    "change",
    () => {
      if (isDirty) {
        const ok = window.confirm(
          "You have unsaved changes in this section. Switch sections without saving?"
        );
        if (!ok) {
          meetingSelect.value = activeSection;
          return;
        }
        isDirty = false;
      }
      meetingSelect.form?.submit();
    },
    { signal }
  );

  const handleFieldEvent = (event: Event) => {
    const el = event.target as HTMLElement | null;
    if (!el) return;
    if (el.closest("[data-studio-form]")) {
      markDirty();
    }
    if (el.hasAttribute("data-iep-source")) {
      syncSingleBinding(studio, el);
    }
    if (el.hasAttribute("data-iep-group")) {
      syncGroupBinding(studio, el.getAttribute("data-iep-group"));
    }
    if (el.closest("[data-special-factor-row]")) {
      syncSpecialFactors(studio);
    }
  };

  studio.addEventListener("input", handleFieldEvent, { signal });
  studio.addEventListener("change", handleFieldEvent, { signal });

  studio.addEventListener(
    "submit",
    (event) => {
      const form = (event.target as HTMLElement | null)?.closest<HTMLFormElement>(
        'form[data-studio-ajax="true"]'
      );
      if (!form) {
        isDirty = false;
        return;
      }
      if (typeof window.fetch !== "function" || typeof window.FormData !== "function") {
        isDirty = false;
        return;
      }

      event.preventDefault();
      const formData = new FormData(form);
      const submitter = (event as SubmitEvent).submitter as HTMLButtonElement | HTMLInputElement | null;
      if (submitter?.name) {
        formData.append(submitter.name, submitter.value ?? "");
      }

      const params = new URLSearchParams();
      formData.forEach((val, key) => {
        if (typeof val === "string") {
          params.append(key, val);
        }
      });

      const headers: Record<string, string> = {
        Accept: "application/json",
        "X-Requested-With": "XMLHttpRequest",
        "Content-Type": "application/x-www-form-urlencoded;charset=UTF-8",
      };
      const csrfInput = form.querySelector<HTMLInputElement>('input[name="_csrf"]');
      if (csrfInput?.value) {
        headers["X-CSRF-TOKEN"] = csrfInput.value;
      }

      setSaveState(studio, "saving", "Saving...");
      showLiveBanner(studio, "", "");

      window
        .fetch(form.action, {
          method: "POST",
          credentials: "same-origin",
          headers,
          body: params.toString(),
          signal,
        })
        .then(async (resp) => {
          const ct = (resp.headers.get("Content-Type") ?? "").toLowerCase();
          const data = ct.includes("application/json")
            ? ((await resp.json()) as {
                ok?: boolean;
                message?: string;
                error?: string;
                reload?: boolean;
                redirectUrl?: string;
              })
            : null;
          if (resp.ok && data && data.ok !== false) {
            markSaved(data.message ?? "Changes saved.");
            if (data.reload) {
              window.location.assign(data.redirectUrl ?? window.location.href);
            }
          } else {
            const errMsg = data?.error ?? `Save failed (HTTP ${resp.status}).`;
            setSaveState(studio, "error", "Save failed");
            showLiveBanner(studio, "error", errMsg);
          }
        })
        .catch(() => {
          if (signal.aborted) return;
          setSaveState(studio, "error", "Network error");
          showLiveBanner(studio, "error", "Could not reach server. Please try saving again.");
        });
    },
    { signal }
  );

  window.addEventListener(
    "beforeunload",
    (event) => {
      if (isDirty) {
        event.preventDefault();
        event.returnValue = "";
      }
    },
    { signal }
  );

  return () => ac.abort();
}
