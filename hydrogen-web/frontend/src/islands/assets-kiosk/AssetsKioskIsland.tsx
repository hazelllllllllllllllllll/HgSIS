import { h, render } from "preact";
import { clampConditionHotkey, computeBillableAmount, formatElapsedMs } from "./logic";

interface BorrowerRecord {
  studentId: number;
  firstName: string;
  preferredFirstName?: string;
  lastName: string;
  gradeLevel?: string;
  schoolName?: string;
  agreementStatus?: string;
  adpEnrolled?: boolean;
  overdueLoanerCount: number;
  openAssetCount: number;
}

interface KioskApiResponse {
  ok?: boolean;
  headline?: string;
  detail?: string;
  elapsedMs?: number;
  assignmentId?: number;
  assetTag?: string;
  swapLoanerTag?: string;
  primaryAssetTag?: string;
  loanerAssetTag?: string;
  studentName?: string;
  modelDisplay?: string;
  conflictAlreadyCheckedOut?: boolean;
  damageFlagged?: boolean;
  withdrawalCleared?: boolean;
}

function BorrowerMatchView({ borrower }: { borrower: BorrowerRecord }) {
  const signed =
    borrower.agreementStatus === "signed_portal" ||
    borrower.agreementStatus === "signed_paper";
  return (
    <>
      <strong data-pii-blur="true">
        {borrower.preferredFirstName || borrower.firstName} {borrower.lastName}
      </strong>
      <span class="b3c-quiet">
        {" "}
        {"\u00b7"} Grade {borrower.gradeLevel || "-"} {"\u00b7"} {borrower.schoolName || ""}
      </span>
      <span class={`b3c-chip ${signed ? "b3c-chip--ok" : "b3c-chip--warn"}`}>
        {signed
          ? borrower.adpEnrolled
            ? "Agreement signed \u00b7 ADP active"
            : "Agreement signed"
          : "Agreement pending"}
      </span>
      <span class={`b3c-chip ${borrower.overdueLoanerCount > 0 ? "b3c-chip--alert" : ""}`}>
        {borrower.openAssetCount} item(s) out
      </span>
    </>
  );
}

export function mountDamageForm(damageForm: HTMLElement): () => void {
  const ac = new AbortController();
  const { signal } = ac;

  const covSel = damageForm.querySelector<HTMLSelectElement>("[data-ast-coverage]");
  const policeWrap = damageForm.querySelector<HTMLElement>("[data-ast-police-wrap]");
  const assessedInp = damageForm.querySelector<HTMLInputElement>("[data-ast-assessed]");
  const waivedInp = damageForm.querySelector<HTMLInputElement>("[data-ast-waived]");
  const billableOut = damageForm.querySelector<HTMLElement>("[data-ast-billable]");

  function syncDamageUi(): void {
    const { billable, showPoliceReport } = computeBillableAmount(
      covSel?.value ?? "",
      assessedInp?.value ?? "0",
      waivedInp?.value ?? "0"
    );
    if (policeWrap) policeWrap.hidden = !showPoliceReport;
    if (billableOut) billableOut.textContent = `$${billable.toFixed(2)}`;
  }

  covSel?.addEventListener("change", syncDamageUi, { signal });
  assessedInp?.addEventListener("input", syncDamageUi, { signal });
  waivedInp?.addEventListener("input", syncDamageUi, { signal });
  syncDamageUi();

  return () => ac.abort();
}

export function mountAssetsKiosk(root: HTMLElement): () => void {
  const ac = new AbortController();
  const { signal } = ac;

  const mode = root.getAttribute("data-ast-mode") ?? "checkout";
  const resultBanner = root.querySelector<HTMLElement>("[data-ast-result]");
  const resultTitle = root.querySelector<HTMLElement>("[data-ast-result-title]");
  const resultText = root.querySelector<HTMLElement>("[data-ast-result-text]");
  const resultActions = root.querySelector<HTMLElement>("[data-ast-result-actions]");
  const recentList = root.querySelector<HTMLElement>("[data-ast-recent-list]");
  const undoBtn = root.querySelector<HTMLButtonElement>("[data-ast-undo]");
  const rapidCheck = document.getElementById("ast-rapid-fire") as HTMLInputElement | null;
  const soundCheck = document.getElementById("ast-sound") as HTMLInputElement | null;
  const sessionSelect = document.getElementById("ast-session-select") as HTMLSelectElement | null;

  const tallyCo = root.querySelector<HTMLElement>('[data-ast-tally="checked_out"]');
  const tallyRet = root.querySelector<HTMLElement>('[data-ast-tally="returned"]');
  const tallyDmg = root.querySelector<HTMLElement>('[data-ast-tally="damage"]');
  const tallyErr = root.querySelector<HTMLElement>('[data-ast-tally="errors"]');

  let lastAssignmentId: number | null = null;
  let audioCtx: AudioContext | null = null;
  let matchBoxEl: HTMLElement | null = null;

  function csrfToken(): string {
    return root.querySelector<HTMLInputElement>('input[name="_csrf"]')?.value ?? "";
  }

  function playTone(ok: boolean): void {
    if (soundCheck && !soundCheck.checked) return;
    const AudioCtxCtor =
      globalThis.AudioContext ??
      (globalThis as unknown as { webkitAudioContext?: typeof AudioContext }).webkitAudioContext;
    if (!AudioCtxCtor) return;
    try {
      if (!audioCtx) audioCtx = new AudioCtxCtor();
      const osc = audioCtx.createOscillator();
      const gain = audioCtx.createGain();
      osc.type = ok ? "sine" : "square";
      osc.frequency.setValueAtTime(ok ? 880 : 440, audioCtx.currentTime);
      if (!ok) osc.frequency.setValueAtTime(220, audioCtx.currentTime + 0.08);
      gain.gain.setValueAtTime(0.08, audioCtx.currentTime);
      gain.gain.exponentialRampToValueAtTime(0.001, audioCtx.currentTime + (ok ? 0.12 : 0.22));
      osc.connect(gain);
      gain.connect(audioCtx.destination);
      osc.start();
      osc.stop(audioCtx.currentTime + (ok ? 0.13 : 0.23));
    } catch {
      // Autoplay blocked; visual banner still communicates state.
    }
  }

  function bumpTally(el: HTMLElement | null): void {
    if (!el) return;
    const n = parseInt(el.textContent ?? "0", 10);
    if (!Number.isNaN(n)) el.textContent = String(n + 1);
  }

  function showResult(
    tone: "ok" | "warn" | "danger",
    headline: string,
    detail: string,
    elapsedMs: number | undefined,
    actionSpec?: { label: string; onClick: () => void }
  ): void {
    if (!resultBanner || !resultTitle || !resultText) return;
    resultBanner.hidden = false;
    resultBanner.className = `ast-banner ${
      tone === "ok" ? "ast-banner--ok" : tone === "warn" ? "ast-banner--warn" : "ast-banner--danger"
    }`;
    resultBanner.setAttribute("aria-live", tone === "danger" ? "assertive" : "polite");
    resultTitle.textContent = headline;
    render(
      <>
        {detail}
        {typeof elapsedMs === "number" && elapsedMs > 0 ? (
          <>
            {detail ? " \u00b7 " : ""}
            <span class="b3c-num">{formatElapsedMs(elapsedMs)}</span>
          </>
        ) : null}
      </>,
      resultText
    );
    if (resultActions) {
      render(
        actionSpec ? (
          <button
            type="button"
            class="app-button app-button--standard"
            onClick={actionSpec.onClick}
          >
            {actionSpec.label}
          </button>
        ) : null,
        resultActions
      );
    }
  }

  function prependRecentScan(
    tag: string | undefined,
    directionWord: string,
    personName: string | undefined,
    modelDisplay: string | undefined,
    tone: "ok" | "warn" | "danger",
    chipText: string
  ): void {
    if (!recentList) return;
    const emptyNotice = root.querySelector<HTMLElement>("[data-ast-recent-empty]");
    if (emptyNotice) emptyNotice.hidden = true;

    const li = document.createElement("li");
    render(
      <>
        <div class="ast-scans__head">
          <span class="b3c-num">{new Date().toTimeString().slice(0, 8)}</span>
          <strong class="b3c-num">{tag ?? ""}</strong>
          {personName ? (
            <>
              <span>{directionWord} </span>
              <span data-pii-blur="true">{personName}</span>
            </>
          ) : null}
          <span
            class={`b3c-chip ${
              tone === "warn"
                ? "b3c-chip--warn"
                : tone === "danger"
                  ? "b3c-chip--alert"
                  : "b3c-chip--ok"
            }`}
          >
            {chipText}
          </span>
        </div>
        <p class="ast-scans__meta">{modelDisplay ?? ""}</p>
      </>,
      li
    );
    recentList.insertBefore(li, recentList.firstChild);
    while (recentList.children.length > 25) {
      recentList.lastChild?.remove();
    }
  }

  async function postJson(
    url: string,
    payload: Record<string, unknown>
  ): Promise<{ status: number; data: KioskApiResponse }> {
    const headers: Record<string, string> = {
      "Content-Type": "application/json",
      Accept: "application/json",
    };
    const token = csrfToken();
    if (token) headers["X-CSRF-TOKEN"] = token;
    const resp = await fetch(url, {
      method: "POST",
      credentials: "same-origin",
      headers,
      body: JSON.stringify(payload),
      signal,
    });
    const data = (await resp.json()) as KioskApiResponse;
    return { status: resp.status, data };
  }

  if (mode === "checkout") {
    const form = document.getElementById("ast-checkout-form") as HTMLFormElement | null;
    const studentInput = document.getElementById("ast-student-barcode") as HTMLInputElement | null;
    const studentIdField = document.getElementById("ast-student-id") as HTMLInputElement | null;
    matchBoxEl = root.querySelector<HTMLElement>("[data-ast-borrower-match]");
    const assetInput = document.getElementById("ast-asset-barcode") as HTMLInputElement | null;
    const chargerBox = document.getElementById("ast-charger-issued") as HTMLInputElement | null;
    const caseBox = document.getElementById("ast-case-issued") as HTMLInputElement | null;
    const multiItemBox = document.getElementById("ast-multi-item") as HTMLInputElement | null;

    const selectedKind = (): string => {
      const checked = form?.querySelector<HTMLInputElement>('input[name="assignmentKind"]:checked');
      return checked?.value ?? "primary_1to1";
    };

    const clearBorrower = (): void => {
      if (studentIdField) studentIdField.value = "";
      if (studentInput) studentInput.value = "";
      if (assetInput) assetInput.value = "";
      if (matchBoxEl) {
        render(null, matchBoxEl);
        matchBoxEl.hidden = true;
      }
      studentInput?.focus();
    };

    const lookupBorrowerAndAdvance = (): void => {
      const q = studentInput?.value.trim() ?? "";
      if (!q) return;
      void fetch(`/assets/api/lookup-borrower?q=${encodeURIComponent(q)}`, {
        credentials: "same-origin",
        headers: { Accept: "application/json" },
        signal,
      })
        .then((r) => r.json() as Promise<BorrowerRecord[]>)
        .then((list) => {
          if (!Array.isArray(list) || list.length === 0) {
            playTone(false);
            bumpTally(tallyErr);
            showResult(
              "danger",
              `No student matched ${q}`,
              "Check the student ID barcode or school scope.",
              0
            );
            studentInput?.select();
            studentInput?.focus();
            return;
          }
          const b = list[0];
          if (studentIdField) studentIdField.value = String(b.studentId);
          if (matchBoxEl) {
            matchBoxEl.hidden = false;
            render(h(BorrowerMatchView, { borrower: b }), matchBoxEl);
          }
          assetInput?.focus();
          assetInput?.select();
        })
        .catch(() => {
          if (signal.aborted) return;
          playTone(false);
          showResult("danger", "Unable to look up student", "Retry or submit the form directly.", 0);
        });
    };

    const submitCheckout = (forceReassign: boolean): void => {
      const sid = studentIdField ? parseInt(studentIdField.value, 10) : 0;
      const barcode = assetInput?.value.trim() ?? "";
      if (!sid || Number.isNaN(sid)) {
        playTone(false);
        showResult("danger", "Scan a student ID first", "", 0);
        studentInput?.focus();
        return;
      }
      if (!barcode) {
        assetInput?.focus();
        return;
      }
      const sessId = sessionSelect?.value ? parseInt(sessionSelect.value, 10) : null;
      void postJson("/assets/api/kiosk/checkout", {
        studentId: sid,
        assetBarcode: barcode,
        assignmentKind: selectedKind(),
        chargerIssued: Boolean(chargerBox?.checked),
        caseIssued: Boolean(caseBox?.checked),
        sessionId: sessId && !Number.isNaN(sessId) ? sessId : null,
        forceReassign,
      })
        .then(({ data: d }) => {
          if (d.ok) {
            lastAssignmentId = d.assignmentId ?? null;
            if (undoBtn) undoBtn.disabled = !lastAssignmentId;
            playTone(true);
            bumpTally(tallyCo);
            showResult("ok", d.headline ?? "", d.detail ?? "", d.elapsedMs);
            prependRecentScan(d.assetTag, "to", d.studentName, d.modelDisplay, "ok", "Checked out");
            if (assetInput) assetInput.value = "";
            if (multiItemBox?.checked) {
              assetInput?.focus();
            } else if (!rapidCheck || rapidCheck.checked) {
              clearBorrower();
            } else {
              assetInput?.focus();
            }
          } else if (d.conflictAlreadyCheckedOut) {
            playTone(false);
            bumpTally(tallyErr);
            showResult("danger", d.headline ?? "", d.detail ?? "", d.elapsedMs, {
              label: "Check in and reassign",
              onClick: () => submitCheckout(true),
            });
            assetInput?.focus();
            assetInput?.select();
          } else {
            playTone(false);
            bumpTally(tallyErr);
            showResult("danger", d.headline ?? "Checkout failed", d.detail ?? "", d.elapsedMs);
            assetInput?.focus();
            assetInput?.select();
          }
        })
        .catch(() => {
          if (signal.aborted) return;
          playTone(false);
          bumpTally(tallyErr);
          showResult("danger", "Checkout request failed", "Check your connection and retry.", 0);
        });
    };

    studentInput?.addEventListener(
      "keydown",
      (ev) => {
        if (ev.key === "Enter") {
          ev.preventDefault();
          lookupBorrowerAndAdvance();
        }
      },
      { signal }
    );
    assetInput?.addEventListener(
      "keydown",
      (ev) => {
        if (ev.key === "Enter") {
          ev.preventDefault();
          submitCheckout(false);
        }
      },
      { signal }
    );
    form?.addEventListener(
      "submit",
      (ev) => {
        ev.preventDefault();
        if (!studentIdField?.value) lookupBorrowerAndAdvance();
        else submitCheckout(false);
      },
      { signal }
    );
    root.querySelector<HTMLElement>("[data-ast-clear-borrower]")?.addEventListener(
      "click",
      clearBorrower,
      { signal }
    );
  }

  if (mode === "collection") {
    const colForm = document.getElementById("ast-collection-form") as HTMLFormElement | null;
    const colInput = document.getElementById("ast-collect-barcode") as HTMLInputElement | null;
    const hotkeyInput = document.getElementById("ast-condition-hotkey") as HTMLInputElement | null;
    const hotkeyButtons = Array.from(root.querySelectorAll<HTMLElement>("[data-ast-hotkey]"));

    const selectHotkey = (num: number): void => {
      const clamped = clampConditionHotkey(num);
      if (hotkeyInput) hotkeyInput.value = String(clamped);
      hotkeyButtons.forEach((btn) => {
        const val = parseInt(btn.getAttribute("data-ast-hotkey") ?? "1", 10);
        const active = val === clamped;
        btn.classList.toggle("app-button--main", active);
        btn.classList.toggle("app-button--standard", !active);
        btn.setAttribute("aria-pressed", active ? "true" : "false");
      });
      colInput?.focus();
    };

    hotkeyButtons.forEach((btn) => {
      btn.addEventListener(
        "click",
        () => selectHotkey(parseInt(btn.getAttribute("data-ast-hotkey") ?? "1", 10)),
        { signal }
      );
    });

    document.addEventListener(
      "keydown",
      (ev) => {
        if (ev.ctrlKey || ev.metaKey || ev.altKey) return;
        if (ev.key >= "1" && ev.key <= "6") {
          const active = document.activeElement;
          const emptyScan = active === colInput && colInput?.value.trim() === "";
          const outsideText =
            !active ||
            (active.tagName !== "INPUT" &&
              active.tagName !== "TEXTAREA" &&
              active.tagName !== "SELECT");
          if (emptyScan || outsideText) {
            ev.preventDefault();
            selectHotkey(parseInt(ev.key, 10));
          }
        }
      },
      { signal }
    );

    const submitCollect = (): void => {
      const barcode = colInput?.value.trim() ?? "";
      if (!barcode) return;
      const hk = hotkeyInput ? parseInt(hotkeyInput.value, 10) : 1;
      void postJson("/assets/api/kiosk/collect", {
        assetBarcode: barcode,
        conditionHotkey: Number.isNaN(hk) ? 1 : hk,
        chargerReturned: hk !== 2,
        caseReturned: true,
      })
        .then(({ data: d }) => {
          if (d.ok) {
            playTone(true);
            bumpTally(tallyRet);
            if (d.damageFlagged) bumpTally(tallyDmg);
            const tone: "ok" | "warn" = d.withdrawalCleared
              ? "ok"
              : d.damageFlagged
                ? "warn"
                : "ok";
            showResult(tone, d.headline ?? "", d.detail ?? "", d.elapsedMs);
            prependRecentScan(
              d.assetTag,
              "from",
              d.studentName,
              d.modelDisplay,
              tone,
              d.withdrawalCleared ? "Cleared" : d.damageFlagged ? "Damage" : "Returned"
            );
            if (colInput) {
              colInput.value = "";
              colInput.focus();
            }
            if (!rapidCheck || rapidCheck.checked) selectHotkey(1);
          } else {
            playTone(false);
            bumpTally(tallyErr);
            showResult("danger", d.headline ?? "Return failed", d.detail ?? "", d.elapsedMs);
            colInput?.focus();
            colInput?.select();
          }
        })
        .catch(() => {
          if (signal.aborted) return;
          playTone(false);
          bumpTally(tallyErr);
          showResult("danger", "Collection scan failed", "Check your connection and retry.", 0);
        });
    };

    colInput?.addEventListener(
      "keydown",
      (ev) => {
        if (ev.key === "Enter") {
          ev.preventDefault();
          submitCollect();
        }
      },
      { signal }
    );
    colForm?.addEventListener(
      "submit",
      (ev) => {
        ev.preventDefault();
        submitCollect();
      },
      { signal }
    );
  }

  if (mode === "loaner_swap") {
    const swapForm = document.getElementById("ast-swap-form") as HTMLFormElement | null;
    const swapBackForm = document.getElementById("ast-swap-back-form") as HTMLFormElement | null;
    const brokenInput = document.getElementById("ast-broken-barcode") as HTMLInputElement | null;
    const loanerInput = document.getElementById("ast-loaner-barcode") as HTMLInputElement | null;
    const damageSelect = document.getElementById("ast-swap-damage") as HTMLSelectElement | null;
    const sbPrimaryInput = document.getElementById("ast-sb-primary") as HTMLInputElement | null;
    const sbLoanerInput = document.getElementById("ast-sb-loaner") as HTMLInputElement | null;
    const sbNotesInput = document.getElementById("ast-sb-notes") as HTMLInputElement | null;
    const dirRadios = Array.from(root.querySelectorAll<HTMLInputElement>("[data-ast-swap-dir]"));
    const damageHotkeys = Array.from(root.querySelectorAll<HTMLElement>("[data-ast-swap-damage]"));

    const setSwapDirection = (dir: string): void => {
      const isBack = dir === "back";
      if (swapForm) swapForm.hidden = isBack;
      if (swapBackForm) swapBackForm.hidden = !isBack;
      if (isBack) sbPrimaryInput?.focus();
      else brokenInput?.focus();
    };

    dirRadios.forEach((radio) => {
      radio.addEventListener(
        "change",
        () => {
          if (radio.checked) setSwapDirection(radio.getAttribute("data-ast-swap-dir") ?? "out");
        },
        { signal }
      );
    });
    setSwapDirection("out");

    damageHotkeys.forEach((btn) => {
      btn.addEventListener(
        "click",
        () => {
          const code = btn.getAttribute("data-ast-swap-damage") ?? "cracked_screen";
          if (damageSelect) damageSelect.value = code;
          damageHotkeys.forEach((b) => {
            const active = b.getAttribute("data-ast-swap-damage") === code;
            b.classList.toggle("app-button--main", active);
            b.classList.toggle("app-button--standard", !active);
            b.setAttribute("aria-pressed", active ? "true" : "false");
          });
          loanerInput?.focus();
        },
        { signal }
      );
    });

    brokenInput?.addEventListener(
      "keydown",
      (ev) => {
        if (ev.key === "Enter" && brokenInput.value.trim() !== "") {
          ev.preventDefault();
          loanerInput?.focus();
        }
      },
      { signal }
    );

    const submitSwap = (): void => {
      const brokenCode = brokenInput?.value.trim() ?? "";
      const loanerCode = loanerInput?.value.trim() ?? "";
      if (!brokenCode || !loanerCode) return;
      void postJson("/assets/api/kiosk/loaner-swap", {
        brokenAssetBarcode: brokenCode,
        loanerAssetBarcode: loanerCode,
        damageCode: damageSelect?.value ?? "cracked_screen",
        severity: "moderate",
      })
        .then(({ data: d }) => {
          if (d.ok) {
            playTone(true);
            bumpTally(tallyCo);
            bumpTally(tallyDmg);
            showResult("ok", d.headline ?? "", d.detail ?? "", d.elapsedMs);
            prependRecentScan(
              d.swapLoanerTag,
              "to",
              d.studentName,
              `Swap for ${d.assetTag ?? ""}`,
              "warn",
              "Loaner swap"
            );
            if (brokenInput) {
              brokenInput.value = "";
              brokenInput.focus();
            }
            if (loanerInput) loanerInput.value = "";
          } else {
            playTone(false);
            bumpTally(tallyErr);
            showResult("danger", d.headline ?? "Loaner swap failed", d.detail ?? "", d.elapsedMs);
            brokenInput?.focus();
          }
        })
        .catch(() => {
          if (signal.aborted) return;
          playTone(false);
          bumpTally(tallyErr);
          showResult("danger", "Loaner swap request failed", "Retry or submit directly.", 0);
        });
    };

    loanerInput?.addEventListener(
      "keydown",
      (ev) => {
        if (ev.key === "Enter") {
          ev.preventDefault();
          submitSwap();
        }
      },
      { signal }
    );
    swapForm?.addEventListener(
      "submit",
      (ev) => {
        ev.preventDefault();
        submitSwap();
      },
      { signal }
    );

    sbPrimaryInput?.addEventListener(
      "keydown",
      (ev) => {
        if (ev.key === "Enter" && sbPrimaryInput.value.trim() !== "") {
          ev.preventDefault();
          sbLoanerInput?.focus();
        }
      },
      { signal }
    );

    const submitSwapBack = (): void => {
      const primaryCode = sbPrimaryInput?.value.trim() ?? "";
      const loanerCode = sbLoanerInput?.value.trim() ?? "";
      if (!primaryCode && !loanerCode) return;
      void postJson("/assets/api/kiosk/swap-back", {
        primaryAssetBarcode: primaryCode || null,
        loanerAssetBarcode: loanerCode || null,
        resolutionNotes: sbNotesInput?.value.trim() || null,
      })
        .then(({ data: d }) => {
          if (d.ok) {
            playTone(true);
            bumpTally(tallyRet);
            showResult("ok", d.headline ?? "", d.detail ?? "", d.elapsedMs);
            prependRecentScan(
              d.primaryAssetTag,
              "to",
              d.studentName,
              `Swap-back (${d.loanerAssetTag ?? ""} returned)`,
              "ok",
              "Swap-back"
            );
            if (sbPrimaryInput) {
              sbPrimaryInput.value = "";
              sbPrimaryInput.focus();
            }
            if (sbLoanerInput) sbLoanerInput.value = "";
            if (sbNotesInput) sbNotesInput.value = "";
          } else {
            playTone(false);
            bumpTally(tallyErr);
            showResult("danger", d.headline ?? "Swap-back failed", d.detail ?? "", d.elapsedMs);
            sbPrimaryInput?.focus();
          }
        })
        .catch(() => {
          if (signal.aborted) return;
          playTone(false);
          bumpTally(tallyErr);
          showResult("danger", "Swap-back request failed", "Retry or submit directly.", 0);
        });
    };

    sbLoanerInput?.addEventListener(
      "keydown",
      (ev) => {
        if (ev.key === "Enter") {
          ev.preventDefault();
          submitSwapBack();
        }
      },
      { signal }
    );
    swapBackForm?.addEventListener(
      "submit",
      (ev) => {
        ev.preventDefault();
        submitSwapBack();
      },
      { signal }
    );
  }

  if (mode === "audit") {
    const auditForm = document.getElementById("ast-audit-form") as HTMLFormElement | null;
    const auditInput = document.getElementById("ast-audit-barcode") as HTMLInputElement | null;
    const auditSchool = document.getElementById("ast-audit-school") as HTMLSelectElement | null;
    const auditLocation = document.getElementById("ast-audit-location") as HTMLInputElement | null;

    const submitAudit = (): void => {
      const barcode = auditInput?.value.trim() ?? "";
      if (!barcode) return;
      const schoolVal = auditSchool ? parseInt(auditSchool.value, 10) : 0;
      void postJson("/assets/api/kiosk/audit", {
        assetBarcode: barcode,
        schoolId: schoolVal,
        storageLocation: auditLocation?.value.trim() ?? "",
      })
        .then(({ data: d }) => {
          if (d.ok) {
            playTone(true);
            showResult("ok", d.headline ?? "", d.detail ?? "", d.elapsedMs);
            prependRecentScan(d.assetTag, "", "", d.detail, "ok", "Verified");
            if (auditInput) {
              auditInput.value = "";
              auditInput.focus();
            }
          } else {
            playTone(false);
            bumpTally(tallyErr);
            showResult("danger", d.headline ?? "Audit scan failed", d.detail ?? "", d.elapsedMs);
            auditInput?.focus();
            auditInput?.select();
          }
        })
        .catch(() => {
          if (signal.aborted) return;
          playTone(false);
          bumpTally(tallyErr);
          showResult("danger", "Audit request failed", "", 0);
        });
    };

    auditInput?.addEventListener(
      "keydown",
      (ev) => {
        if (ev.key === "Enter") {
          ev.preventDefault();
          submitAudit();
        }
      },
      { signal }
    );
    auditForm?.addEventListener(
      "submit",
      (ev) => {
        ev.preventDefault();
        submitAudit();
      },
      { signal }
    );
  }

  const runUndo = (): void => {
    if (!lastAssignmentId) return;
    const targetId = lastAssignmentId;
    void postJson("/assets/api/kiosk/undo", { assignmentId: targetId }).then(({ data: d }) => {
      if (d.ok) {
        lastAssignmentId = null;
        if (undoBtn) undoBtn.disabled = true;
        playTone(true);
        showResult("warn", d.headline ?? "", d.detail ?? "", d.elapsedMs);
        prependRecentScan(d.assetTag, "from", d.studentName, "Checkout undone", "warn", "Undone");
      } else {
        playTone(false);
        showResult("danger", d.headline ?? "Unable to undo", d.detail ?? "", d.elapsedMs);
      }
    });
  };

  undoBtn?.addEventListener("click", runUndo, { signal });

  document.addEventListener(
    "keydown",
    (ev) => {
      if (ev.key === "Escape") {
        const inputs = root.querySelectorAll<HTMLInputElement>(".ast-scan-input");
        inputs.forEach((inp) => { inp.value = ""; });
        inputs[0]?.focus();
      } else if (
        (ev.ctrlKey || ev.metaKey) &&
        !ev.shiftKey &&
        !ev.altKey &&
        (ev.key === "z" || ev.key === "Z")
      ) {
        if (lastAssignmentId) {
          ev.preventDefault();
          runUndo();
        }
      }
    },
    { signal }
  );

  return () => {
    ac.abort();
    if (matchBoxEl) render(null, matchBoxEl);
    if (resultText) render(null, resultText);
    if (resultActions) render(null, resultActions);
    if (audioCtx && typeof audioCtx.close === "function") {
      void audioCtx.close().catch(() => {});
      audioCtx = null;
    }
  };
}
