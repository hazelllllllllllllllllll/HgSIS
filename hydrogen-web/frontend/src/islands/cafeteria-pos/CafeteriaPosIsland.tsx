import { h, render } from "preact";
import { useLayoutEffect, useState } from "preact/hooks";
import {
  addTrayLine,
  formatTrayTotal,
  formatUsd,
  isCheckoutBlocked,
  removeTrayLine,
  type TrayLine,
} from "./tray";

const DB_NAME = "hydrogen_pos_v1";
const STORE_PENDING = "pending_sales";

interface PendingSalePayload {
  clientTxnUuid: string;
  schoolId: number;
  shiftId: number;
  studentId: number;
  mealPeriod: string;
  tenderType: string;
  cashTenderedCents: number;
  allergyConfirmed: boolean;
  offlineCaptured: boolean;
  offlineCapturedAt: string;
  items: { menuItemId: number; quantity: number }[];
}

interface TrayStore {
  get: () => TrayLine[];
  set: (updater: (prev: TrayLine[]) => TrayLine[]) => void;
  subscribe: (fn: () => void) => () => void;
}

function createTrayStore(onChange: (items: TrayLine[]) => void): TrayStore {
  let items: TrayLine[] = [];
  const listeners = new Set<() => void>();
  return {
    get: () => items,
    set: (updater) => {
      items = updater(items);
      onChange(items);
      for (const fn of listeners) fn();
    },
    subscribe: (fn) => {
      listeners.add(fn);
      return () => listeners.delete(fn);
    },
  };
}

function TrayList({ store }: { store: TrayStore }) {
  const [items, setItems] = useState<TrayLine[]>(() => store.get());
  useLayoutEffect(() => {
    setItems(store.get());
    return store.subscribe(() => setItems(store.get()));
  }, [store]);

  return (
    <>
      {items.map((line, idx) => (
        <li key={`${line.menuItemId}-${idx}`}>
          <span>
            {line.quantity}x {line.name}
          </span>
          <span>
            <strong class={line.reimbursable ? "" : "b3c-num"}>
              {line.reimbursable ? "Meal" : formatUsd(line.priceCents * line.quantity)}
            </strong>{" "}
            <button
              type="button"
              class="app-button app-button--text"
              onClick={() => store.set((prev) => removeTrayLine(prev, idx))}
            >
              Remove
            </button>
          </span>
        </li>
      ))}
    </>
  );
}

function makeUuid(): string {
  if (globalThis.crypto && typeof globalThis.crypto.randomUUID === "function") {
    return globalThis.crypto.randomUUID();
  }
  return `caf-${Date.now()}-${Math.floor(Math.random() * 1e9)}`;
}

function openPosDb(): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    if (!globalThis.indexedDB) {
      reject(new Error("IndexedDB unavailable"));
      return;
    }
    const req = globalThis.indexedDB.open(DB_NAME, 1);
    req.onupgradeneeded = () => {
      const db = req.result;
      if (!db.objectStoreNames.contains(STORE_PENDING)) {
        db.createObjectStore(STORE_PENDING, { keyPath: "clientTxnUuid" });
      }
    };
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error);
  });
}

async function queueOfflineSale(salePayload: PendingSalePayload): Promise<void> {
  const db = await openPosDb();
  await new Promise<void>((resolve, reject) => {
    const tx = db.transaction(STORE_PENDING, "readwrite");
    tx.objectStore(STORE_PENDING).put(salePayload);
    tx.oncomplete = () => {
      db.close();
      resolve();
    };
    tx.onerror = () => {
      db.close();
      reject(tx.error);
    };
  });
}

async function readPendingSales(): Promise<PendingSalePayload[]> {
  try {
    const db = await openPosDb();
    return await new Promise<PendingSalePayload[]>((resolve, reject) => {
      const tx = db.transaction(STORE_PENDING, "readonly");
      const req = tx.objectStore(STORE_PENDING).getAll();
      req.onsuccess = () => {
        db.close();
        resolve((req.result as PendingSalePayload[]) ?? []);
      };
      req.onerror = () => {
        db.close();
        reject(req.error);
      };
    });
  } catch {
    return [];
  }
}

async function removePendingSales(uuids: readonly string[]): Promise<void> {
  if (uuids.length === 0) return;
  const db = await openPosDb();
  await new Promise<void>((resolve, reject) => {
    const tx = db.transaction(STORE_PENDING, "readwrite");
    const store = tx.objectStore(STORE_PENDING);
    uuids.forEach((id) => store.delete(id));
    tx.oncomplete = () => {
      db.close();
      resolve();
    };
    tx.onerror = () => {
      db.close();
      reject(tx.error);
    };
  });
}

export function mountCafeteriaPos(root: HTMLElement): () => void {
  const ac = new AbortController();
  const { signal } = ac;

  const schoolId = parseInt(root.getAttribute("data-caf-school-id") ?? "0", 10);
  const shiftId = parseInt(root.getAttribute("data-caf-shift-id") ?? "0", 10);
  const mealPeriod = root.getAttribute("data-caf-meal-period") ?? "lunch";

  const scanInput = root.querySelector<HTMLInputElement>("[data-caf-scan-input]");
  const lookupForm = root.querySelector<HTMLFormElement>("[data-caf-lookup-form]");
  const syncPill = root.querySelector<HTMLElement>("[data-caf-sync-pill]");
  const queuedCountEl = root.querySelector<HTMLElement>("[data-caf-queued-count]");
  const offlineBanner = root.querySelector<HTMLElement>("[data-caf-offline-banner]");
  const offlineText = root.querySelector<HTMLElement>("[data-caf-offline-text]");
  const reauthBanner = root.querySelector<HTMLElement>("[data-caf-reauth-banner]");
  const syncNowBtn = root.querySelector<HTMLButtonElement>("[data-caf-sync-now]");

  const saleForm = root.querySelector<HTMLFormElement>("[data-caf-sale-form]");
  const trayList = root.querySelector<HTMLElement>("[data-caf-tray-list]");
  const trayTotalEl = root.querySelector<HTMLElement>("[data-caf-tray-total]");
  const chargeBtn = root.querySelector<HTMLButtonElement>("[data-caf-charge-btn]");
  const cashBtn = root.querySelector<HTMLButtonElement>("[data-caf-cash-btn]");
  const clearTrayBtn = root.querySelector<HTMLButtonElement>("[data-caf-clear-tray]");
  const allergyBanner = root.querySelector<HTMLElement>("[data-caf-allergy-banner]");
  const confirmAllergyBtn = root.querySelector<HTMLButtonElement>("[data-caf-confirm-allergy]");
  const allergyCheckbox = root.querySelector<HTMLInputElement>("[data-caf-allergy-checkbox]");
  const txnUuidInput = root.querySelector<HTMLInputElement>("[data-caf-txn-uuid]");
  const activeStudentEl = root.querySelector<HTMLElement>("[data-caf-active-student]");

  let allergyConfirmed = !allergyBanner;

  const trayStore = createTrayStore((items) => {
    if (trayTotalEl) {
      trayTotalEl.textContent = formatTrayTotal(items);
    }
  });

  if (trayList) {
    trayList.replaceChildren();
    render(h(TrayList, { store: trayStore }), trayList);
  }

  function currentCsrf(): string {
    return root.querySelector<HTMLInputElement>('input[name="_csrf"]')?.value ?? "";
  }

  function updateCsrf(token: string | undefined): void {
    if (!token) return;
    document.querySelectorAll<HTMLInputElement>('input[name="_csrf"]').forEach((el) => {
      el.value = token;
    });
  }

  function focusScan(): void {
    if (scanInput) {
      scanInput.focus();
      scanInput.select();
    }
  }

  function refreshQueueIndicator(): void {
    void readPendingSales().then((list) => {
      if (signal.aborted) return;
      const count = list.length;
      if (queuedCountEl) queuedCountEl.textContent = String(count);
      const offline = navigator.onLine === false;
      if (syncPill) {
        syncPill.className = `b3c-chip${offline || count > 0 ? " b3c-chip--warn" : " b3c-chip--ok"}`;
      }
      if (offlineBanner) offlineBanner.hidden = !(offline || count > 0);
      if (offlineText) {
        offlineText.textContent = `${count} sale(s) queued on this device \u00b7 syncing automatically when online`;
      }
    });
  }

  function flushOfflineQueue(): void {
    if (navigator.onLine === false) {
      refreshQueueIndicator();
      return;
    }
    void readPendingSales().then(async (pending) => {
      if (signal.aborted || pending.length === 0) {
        refreshQueueIndicator();
        return;
      }
      try {
        const pingResp = await fetch("/cafeteria/pos/session-ping", {
          credentials: "same-origin",
          headers: { Accept: "application/json" },
          signal,
        });
        if (pingResp.status === 401 || pingResp.status === 403 || pingResp.redirected) {
          if (reauthBanner) reauthBanner.hidden = false;
          return;
        }
        const pingData = (await pingResp.json()) as { ok?: boolean; csrfToken?: string };
        if (!pingData?.ok) return;
        if (reauthBanner) reauthBanner.hidden = true;
        updateCsrf(pingData.csrfToken);

        const headers: Record<string, string> = {
          "Content-Type": "application/json",
          Accept: "application/json",
        };
        if (pingData.csrfToken) headers["X-CSRF-TOKEN"] = pingData.csrfToken;

        const syncResp = await fetch("/cafeteria/pos/sync", {
          method: "POST",
          credentials: "same-origin",
          headers,
          body: JSON.stringify({ sales: pending.slice(0, 25) }),
          signal,
        });
        if (syncResp.status === 401 || syncResp.status === 403) {
          if (reauthBanner) reauthBanner.hidden = false;
          return;
        }
        const result = (await syncResp.json()) as { receipts?: { clientTxnUuid: string }[] };
        if (Array.isArray(result?.receipts)) {
          await removePendingSales(result.receipts.map((r) => r.clientTxnUuid));
          refreshQueueIndicator();
        }
      } catch {
        refreshQueueIndicator();
      }
    });
  }

  const modeTabs = root.querySelectorAll<HTMLElement>("[data-caf-mode-tab]");
  const modePanels = root.querySelectorAll<HTMLElement>("[data-caf-panel]");
  modeTabs.forEach((tab) => {
    tab.addEventListener(
      "click",
      () => {
        const target = tab.getAttribute("data-caf-mode-tab");
        modeTabs.forEach((t) => {
          const active = t === tab;
          t.classList.toggle("app-button--main", active);
          t.classList.toggle("app-button--standard", !active);
          t.setAttribute("aria-pressed", active ? "true" : "false");
        });
        modePanels.forEach((p) => {
          p.hidden = p.getAttribute("data-caf-panel") !== target;
        });
      },
      { signal }
    );
  });

  root.querySelectorAll<HTMLElement>("[data-caf-pin-key]").forEach((btn) => {
    btn.addEventListener(
      "click",
      () => {
        if (scanInput) {
          scanInput.value += btn.getAttribute("data-caf-pin-key") ?? "";
          scanInput.focus();
        }
      },
      { signal }
    );
  });

  root.querySelector<HTMLElement>("[data-caf-pin-back]")?.addEventListener(
    "click",
    () => {
      if (scanInput && scanInput.value.length > 0) {
        scanInput.value = scanInput.value.slice(0, -1);
        scanInput.focus();
      }
    },
    { signal }
  );

  root.querySelector<HTMLElement>("[data-caf-pin-go]")?.addEventListener(
    "click",
    () => lookupForm?.submit(),
    { signal }
  );

  function updateCheckoutEnabled(): void {
    const blocked = isCheckoutBlocked(shiftId, allergyConfirmed);
    if (chargeBtn) chargeBtn.disabled = blocked;
    if (cashBtn) cashBtn.disabled = blocked;
  }

  function acknowledgeAllergy(): void {
    allergyConfirmed = true;
    if (allergyCheckbox) allergyCheckbox.checked = true;
    if (allergyBanner) {
      allergyBanner.className = "caf-banner caf-banner--ok";
      const title = allergyBanner.querySelector<HTMLElement>(".caf-banner__title");
      if (title) title.textContent = "Tray checked safe \u00b7 logged";
      if (confirmAllergyBtn) confirmAllergyBtn.hidden = true;
    }
    updateCheckoutEnabled();
  }

  confirmAllergyBtn?.addEventListener("click", acknowledgeAllergy, { signal });
  allergyCheckbox?.addEventListener(
    "change",
    () => {
      allergyConfirmed = Boolean(allergyCheckbox.checked);
      updateCheckoutEnabled();
    },
    { signal }
  );

  root.querySelectorAll<HTMLElement>("[data-caf-add-item]").forEach((btn) => {
    btn.addEventListener(
      "click",
      () => {
        if (btn.getAttribute("aria-disabled") === "true" && !allergyConfirmed) return;
        const menuItemId = parseInt(btn.getAttribute("data-caf-add-item") ?? "0", 10);
        const name = btn.getAttribute("data-caf-item-name") ?? "Item";
        const reimbursable = btn.getAttribute("data-caf-item-reimbursable") === "true";
        const priceCents = reimbursable
          ? 0
          : parseInt(btn.getAttribute("data-caf-item-price-cents") ?? "0", 10);
        trayStore.set((prev) => addTrayLine(prev, { menuItemId, name, priceCents, reimbursable }));
      },
      { signal }
    );
  });

  clearTrayBtn?.addEventListener(
    "click",
    () => {
      trayStore.set(() => []);
      focusScan();
    },
    { signal }
  );

  if (saleForm && activeStudentEl) {
    let activeTender = "account";
    chargeBtn?.addEventListener("click", () => { activeTender = "account"; }, { signal });
    cashBtn?.addEventListener("click", () => { activeTender = "cash"; }, { signal });

    saleForm.addEventListener(
      "submit",
      (ev) => {
        if (shiftId <= 0) return;
        if (!allergyConfirmed) {
          ev.preventDefault();
          return;
        }
        const itemsToPost = trayStore.get().map((l) => ({
          menuItemId: l.menuItemId,
          quantity: l.quantity,
        }));
        if (itemsToPost.length === 0) {
          const fallbackSel = document.getElementById("pos-fallback-item") as HTMLSelectElement | null;
          if (fallbackSel?.value) {
            itemsToPost.push({ menuItemId: parseInt(fallbackSel.value, 10), quantity: 1 });
          }
        }
        if (itemsToPost.length === 0) return;

        ev.preventDefault();
        const studentId = parseInt(
          activeStudentEl.getAttribute("data-caf-active-student") ?? "0",
          10
        );
        const txnUuid = makeUuid();
        if (txnUuidInput) txnUuidInput.value = txnUuid;

        const payload: PendingSalePayload = {
          clientTxnUuid: txnUuid,
          schoolId,
          shiftId,
          studentId,
          mealPeriod,
          tenderType: activeTender,
          cashTenderedCents: 0,
          allergyConfirmed,
          offlineCaptured: false,
          offlineCapturedAt: new Date().toISOString(),
          items: itemsToPost,
        };

        const headers: Record<string, string> = {
          "Content-Type": "application/json",
          Accept: "application/json",
        };
        const token = currentCsrf();
        if (token) headers["X-CSRF-TOKEN"] = token;

        void fetch("/cafeteria/pos/sale", {
          method: "POST",
          credentials: "same-origin",
          headers,
          body: JSON.stringify(payload),
          signal,
        })
          .then(async (resp) => {
            if (resp.status === 401 || resp.status === 403) {
              payload.offlineCaptured = true;
              await queueOfflineSale(payload);
              if (reauthBanner) reauthBanner.hidden = false;
              refreshQueueIndicator();
              return;
            }
            const data = (await resp.json()) as { ok?: boolean };
            if (data?.ok) {
              trayStore.set(() => []);
              window.location.assign(
                `/cafeteria/pos?schoolId=${encodeURIComponent(String(schoolId))}&mealPeriod=${encodeURIComponent(mealPeriod)}&notice=${encodeURIComponent("Sale recorded")}`
              );
            }
          })
          .catch(() => {
            if (signal.aborted) return;
            payload.offlineCaptured = true;
            void queueOfflineSale(payload).then(() => {
              trayStore.set(() => []);
              refreshQueueIndicator();
              focusScan();
            });
          });
      },
      { signal }
    );
  }

  document.addEventListener(
    "keydown",
    (ev) => {
      if (ev.key === "Escape") {
        trayStore.set(() => []);
        if (scanInput) scanInput.value = "";
        focusScan();
      } else if (
        ev.key === " " &&
        allergyBanner &&
        !allergyConfirmed &&
        document.activeElement !== scanInput
      ) {
        ev.preventDefault();
        acknowledgeAllergy();
      }
    },
    { signal }
  );

  syncNowBtn?.addEventListener("click", flushOfflineQueue, { signal });
  window.addEventListener("online", flushOfflineQueue, { signal });
  window.addEventListener("offline", refreshQueueIndicator, { signal });
  const flushInterval = window.setInterval(flushOfflineQueue, 15000);

  updateCheckoutEnabled();
  refreshQueueIndicator();
  if (!activeStudentEl) {
    focusScan();
  }

  return () => {
    ac.abort();
    window.clearInterval(flushInterval);
    if (trayList) {
      render(null, trayList);
    }
  };
}
