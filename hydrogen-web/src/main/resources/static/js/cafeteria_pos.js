/* Hydrogen SIS Serving-Line POS: vanilla CSP-nonce progressive enhancement.
   Provides rapid barcode/PIN scan focus, mode switching, interactive tray assembly,
   allergy hard-stop acknowledgement, IndexedDB offline transaction queuing,
   reconnect flush to POST /cafeteria/pos/sync, and session-reauth detection.
   Degrades cleanly to standard server-rendered forms when JS is disabled. */
(function () {
  'use strict';

  var root = document.querySelector('[data-caf-pos-root]');
  if (!root) {
    return;
  }

  var DB_NAME = 'hydrogen_pos_v1';
  var STORE_PENDING = 'pending_sales';
  var schoolId = parseInt(root.getAttribute('data-caf-school-id') || '0', 10);
  var shiftId = parseInt(root.getAttribute('data-caf-shift-id') || '0', 10);
  var mealPeriod = root.getAttribute('data-caf-meal-period') || 'lunch';

  var scanInput = document.querySelector('[data-caf-scan-input]');
  var lookupForm = document.querySelector('[data-caf-lookup-form]');
  var syncPill = document.querySelector('[data-caf-sync-pill]');
  var queuedCountEl = document.querySelector('[data-caf-queued-count]');
  var offlineBanner = document.querySelector('[data-caf-offline-banner]');
  var offlineText = document.querySelector('[data-caf-offline-text]');
  var reauthBanner = document.querySelector('[data-caf-reauth-banner]');
  var syncNowBtn = document.querySelector('[data-caf-sync-now]');

  var saleForm = document.querySelector('[data-caf-sale-form]');
  var trayList = document.querySelector('[data-caf-tray-list]');
  var trayTotalEl = document.querySelector('[data-caf-tray-total]');
  var chargeBtn = document.querySelector('[data-caf-charge-btn]');
  var cashBtn = document.querySelector('[data-caf-cash-btn]');
  var clearTrayBtn = document.querySelector('[data-caf-clear-tray]');
  var allergyBanner = document.querySelector('[data-caf-allergy-banner]');
  var confirmAllergyBtn = document.querySelector('[data-caf-confirm-allergy]');
  var allergyCheckbox = document.querySelector('[data-caf-allergy-checkbox]');
  var txnUuidInput = document.querySelector('[data-caf-txn-uuid]');
  var activeStudentEl = document.querySelector('[data-caf-active-student]');

  var trayItems = [];
  var allergyConfirmed = !allergyBanner;

  function makeUuid() {
    if (globalThis.crypto && typeof globalThis.crypto.randomUUID === 'function') {
      return globalThis.crypto.randomUUID();
    }
    return 'caf-' + Date.now() + '-' + Math.floor(Math.random() * 1e9);
  }

  function formatUsd(cents) {
    var neg = cents < 0;
    var abs = Math.abs(cents);
    var dollars = (abs / 100).toFixed(2);
    return (neg ? '-$' : '$') + dollars;
  }

  function currentCsrf() {
    var inp = root.querySelector('input[name="_csrf"]');
    return inp ? inp.value : '';
  }

  function updateCsrf(token) {
    if (!token) {
      return;
    }
    var inputs = document.querySelectorAll('input[name="_csrf"]');
    Array.prototype.forEach.call(inputs, function (el) {
      el.value = token;
    });
  }

  function focusScan() {
    if (scanInput) {
      scanInput.focus();
      scanInput.select();
    }
  }

  // ---- IndexedDB offline sale queue ------------------------------------------------------------------

  function openPosDb() {
    return new Promise(function (resolve, reject) {
      if (!globalThis.indexedDB) {
        reject(new Error('IndexedDB unavailable'));
        return;
      }
      var req = globalThis.indexedDB.open(DB_NAME, 1);
      req.onupgradeneeded = function (ev) {
        var db = ev.target.result;
        if (!db.objectStoreNames.contains(STORE_PENDING)) {
          db.createObjectStore(STORE_PENDING, { keyPath: 'clientTxnUuid' });
        }
      };
      req.onsuccess = function () { resolve(req.result); };
      req.onerror = function () { reject(req.error); };
    });
  }

  function queueOfflineSale(salePayload) {
    return openPosDb().then(function (db) {
      return new Promise(function (resolve, reject) {
        var tx = db.transaction(STORE_PENDING, 'readwrite');
        tx.objectStore(STORE_PENDING).put(salePayload);
        tx.oncomplete = function () { db.close(); resolve(); };
        tx.onerror = function () { db.close(); reject(tx.error); };
      });
    });
  }

  function readPendingSales() {
    return openPosDb().then(function (db) {
      return new Promise(function (resolve, reject) {
        var tx = db.transaction(STORE_PENDING, 'readonly');
        var req = tx.objectStore(STORE_PENDING).getAll();
        req.onsuccess = function () { db.close(); resolve(req.result || []); };
        req.onerror = function () { db.close(); reject(req.error); };
      });
    }).catch(function () { return []; });
  }

  function removePendingSales(uuids) {
    if (!uuids || uuids.length === 0) {
      return Promise.resolve();
    }
    return openPosDb().then(function (db) {
      return new Promise(function (resolve, reject) {
        var tx = db.transaction(STORE_PENDING, 'readwrite');
        var store = tx.objectStore(STORE_PENDING);
        uuids.forEach(function (id) { store.delete(id); });
        tx.oncomplete = function () { db.close(); resolve(); };
        tx.onerror = function () { db.close(); reject(tx.error); };
      });
    });
  }

  function refreshQueueIndicator() {
    readPendingSales().then(function (list) {
      var count = list.length;
      if (queuedCountEl) {
        queuedCountEl.textContent = String(count);
      }
      var offline = navigator.onLine === false;
      if (syncPill) {
        syncPill.className = 'b3c-chip' + (offline || count > 0 ? ' b3c-chip--warn' : ' b3c-chip--ok');
      }
      if (offlineBanner) {
        offlineBanner.hidden = !(offline || count > 0);
      }
      if (offlineText) {
        offlineText.textContent = count + ' sale(s) queued on this device · syncing automatically when online';
      }
    });
  }

  function flushOfflineQueue() {
    if (navigator.onLine === false) {
      refreshQueueIndicator();
      return;
    }
    readPendingSales().then(function (pending) {
      if (pending.length === 0) {
        refreshQueueIndicator();
        return;
      }
      fetch('/cafeteria/pos/session-ping', {
        credentials: 'same-origin',
        headers: { 'Accept': 'application/json' }
      }).then(function (pingResp) {
        if (pingResp.status === 401 || pingResp.status === 403 || pingResp.redirected) {
          if (reauthBanner) { reauthBanner.hidden = false; }
          return null;
        }
        return pingResp.json();
      }).then(function (pingData) {
        if (!pingData || !pingData.ok) {
          return;
        }
        if (reauthBanner) { reauthBanner.hidden = true; }
        updateCsrf(pingData.csrfToken);
        var headers = {
          'Content-Type': 'application/json',
          'Accept': 'application/json'
        };
        if (pingData.csrfToken) {
          headers['X-CSRF-TOKEN'] = pingData.csrfToken;
        }
        return fetch('/cafeteria/pos/sync', {
          method: 'POST',
          credentials: 'same-origin',
          headers: headers,
          body: JSON.stringify({ sales: pending.slice(0, 25) })
        }).then(function (resp) {
          if (resp.status === 401 || resp.status === 403) {
            if (reauthBanner) { reauthBanner.hidden = false; }
            return null;
          }
          return resp.json();
        }).then(function (result) {
          if (!result || !Array.isArray(result.receipts)) {
            return;
          }
          var done = result.receipts.map(function (r) { return r.clientTxnUuid; });
          return removePendingSales(done).then(refreshQueueIndicator);
        });
      }).catch(function () {
        refreshQueueIndicator();
      });
    });
  }

  // ---- Mode switching & PIN keypad -------------------------------------------------------------------

  var modeTabs = document.querySelectorAll('[data-caf-mode-tab]');
  var modePanels = document.querySelectorAll('[data-caf-panel]');
  Array.prototype.forEach.call(modeTabs, function (tab) {
    tab.addEventListener('click', function () {
      var target = tab.getAttribute('data-caf-mode-tab');
      Array.prototype.forEach.call(modeTabs, function (t) {
        var active = t === tab;
        t.classList.toggle('app-button--main', active);
        t.classList.toggle('app-button--standard', !active);
        t.setAttribute('aria-pressed', active ? 'true' : 'false');
      });
      Array.prototype.forEach.call(modePanels, function (p) {
        p.hidden = p.getAttribute('data-caf-panel') !== target;
      });
    });
  });

  Array.prototype.forEach.call(document.querySelectorAll('[data-caf-pin-key]'), function (btn) {
    btn.addEventListener('click', function () {
      if (scanInput) {
        scanInput.value += btn.getAttribute('data-caf-pin-key') || '';
        scanInput.focus();
      }
    });
  });
  var pinBack = document.querySelector('[data-caf-pin-back]');
  if (pinBack) {
    pinBack.addEventListener('click', function () {
      if (scanInput && scanInput.value.length > 0) {
        scanInput.value = scanInput.value.slice(0, -1);
        scanInput.focus();
      }
    });
  }
  var pinGo = document.querySelector('[data-caf-pin-go]');
  if (pinGo && lookupForm) {
    pinGo.addEventListener('click', function () {
      lookupForm.submit();
    });
  }

  // ---- Allergy hard-stop confirmation ----------------------------------------------------------------

  function updateCheckoutEnabled() {
    var blocked = shiftId <= 0 || !allergyConfirmed;
    if (chargeBtn) { chargeBtn.disabled = blocked; }
    if (cashBtn) { cashBtn.disabled = blocked; }
  }

  function acknowledgeAllergy() {
    allergyConfirmed = true;
    if (allergyCheckbox) {
      allergyCheckbox.checked = true;
    }
    if (allergyBanner) {
      allergyBanner.className = 'caf-banner caf-banner--ok';
      var title = allergyBanner.querySelector('.caf-banner__title');
      if (title) { title.textContent = 'Tray checked safe · logged'; }
      if (confirmAllergyBtn) { confirmAllergyBtn.hidden = true; }
    }
    updateCheckoutEnabled();
  }

  if (confirmAllergyBtn) {
    confirmAllergyBtn.addEventListener('click', acknowledgeAllergy);
  }
  if (allergyCheckbox) {
    allergyCheckbox.addEventListener('change', function () {
      allergyConfirmed = !!allergyCheckbox.checked;
      updateCheckoutEnabled();
    });
  }

  // ---- Interactive tray management -------------------------------------------------------------------

  function renderTray() {
    if (!trayList) {
      return;
    }
    while (trayList.firstChild) {
      trayList.removeChild(trayList.firstChild);
    }
    var sum = 0;
    var hasReimbursable = false;
    trayItems.forEach(function (line, idx) {
      if (line.reimbursable) {
        hasReimbursable = true;
      } else {
        sum += line.priceCents * line.quantity;
      }
      var li = document.createElement('li');
      var label = document.createElement('span');
      label.textContent = line.quantity + 'x ' + line.name;
      var right = document.createElement('span');
      var amt = document.createElement('strong');
      amt.className = line.reimbursable ? '' : 'b3c-num';
      amt.textContent = line.reimbursable ? 'Meal' : formatUsd(line.priceCents * line.quantity);
      var rm = document.createElement('button');
      rm.type = 'button';
      rm.className = 'app-button app-button--text';
      rm.textContent = 'Remove';
      rm.addEventListener('click', function () {
        trayItems.splice(idx, 1);
        renderTray();
      });
      right.appendChild(amt);
      right.appendChild(document.createTextNode(' '));
      right.appendChild(rm);
      li.appendChild(label);
      li.appendChild(right);
      trayList.appendChild(li);
    });
    if (trayTotalEl) {
      if (hasReimbursable) {
        trayTotalEl.textContent = sum > 0 ? formatUsd(sum) + ' + meal' : 'Calculated at checkout';
      } else {
        trayTotalEl.textContent = formatUsd(sum);
      }
    }
  }

  Array.prototype.forEach.call(document.querySelectorAll('[data-caf-add-item]'), function (btn) {
    btn.addEventListener('click', function () {
      if (btn.getAttribute('aria-disabled') === 'true' && !allergyConfirmed) {
        return;
      }
      var id = parseInt(btn.getAttribute('data-caf-add-item') || '0', 10);
      var name = btn.getAttribute('data-caf-item-name') || 'Item';
      var reimbursable = btn.getAttribute('data-caf-item-reimbursable') === 'true';
      var priceCents = reimbursable ? 0 : parseInt(btn.getAttribute('data-caf-item-price-cents') || '0', 10);
      var existing = trayItems.find(function (x) { return x.menuItemId === id; });
      if (existing) {
        existing.quantity += 1;
      } else {
        trayItems.push({ menuItemId: id, name: name, priceCents: priceCents, reimbursable: reimbursable, quantity: 1 });
      }
      renderTray();
    });
  });

  if (clearTrayBtn) {
    clearTrayBtn.addEventListener('click', function () {
      trayItems = [];
      renderTray();
      focusScan();
    });
  }

  // ---- Sale submission with offline IndexedDB fallback -----------------------------------------------

  if (saleForm && activeStudentEl) {
    var activeTender = 'account';
    if (chargeBtn) {
      chargeBtn.addEventListener('click', function () { activeTender = 'account'; });
    }
    if (cashBtn) {
      cashBtn.addEventListener('click', function () { activeTender = 'cash'; });
    }

    saleForm.addEventListener('submit', function (ev) {
      if (!activeStudentEl || shiftId <= 0) {
        return;
      }
      if (!allergyConfirmed) {
        ev.preventDefault();
        return;
      }
      var itemsToPost = trayItems.length > 0
        ? trayItems.map(function (l) { return { menuItemId: l.menuItemId, quantity: l.quantity }; })
        : [];
      if (itemsToPost.length === 0) {
        var fallbackSel = document.getElementById('pos-fallback-item');
        if (fallbackSel && fallbackSel.value) {
          itemsToPost.push({ menuItemId: parseInt(fallbackSel.value, 10), quantity: 1 });
        }
      }
      if (itemsToPost.length === 0) {
        return;
      }

      ev.preventDefault();
      var studentId = parseInt(activeStudentEl.getAttribute('data-caf-active-student') || '0', 10);
      var txnUuid = makeUuid();
      if (txnUuidInput) { txnUuidInput.value = txnUuid; }

      var payload = {
        clientTxnUuid: txnUuid,
        schoolId: schoolId,
        shiftId: shiftId,
        studentId: studentId,
        mealPeriod: mealPeriod,
        tenderType: activeTender,
        cashTenderedCents: 0,
        allergyConfirmed: allergyConfirmed,
        offlineCaptured: false,
        offlineCapturedAt: new Date().toISOString(),
        items: itemsToPost
      };

      var headers = {
        'Content-Type': 'application/json',
        'Accept': 'application/json'
      };
      var token = currentCsrf();
      if (token) {
        headers['X-CSRF-TOKEN'] = token;
      }

      fetch('/cafeteria/pos/sale', {
        method: 'POST',
        credentials: 'same-origin',
        headers: headers,
        body: JSON.stringify(payload)
      }).then(function (resp) {
        if (resp.status === 401 || resp.status === 403) {
          payload.offlineCaptured = true;
          return queueOfflineSale(payload).then(function () {
            if (reauthBanner) { reauthBanner.hidden = false; }
            refreshQueueIndicator();
          });
        }
        return resp.json().then(function (data) {
          if (data && data.ok) {
            trayItems = [];
            renderTray();
            location.assign('/cafeteria/pos?schoolId=' + encodeURIComponent(String(schoolId))
              + '&mealPeriod=' + encodeURIComponent(mealPeriod)
              + '&notice=' + encodeURIComponent('Sale recorded'));
          }
        });
      }).catch(function () {
        payload.offlineCaptured = true;
        queueOfflineSale(payload).then(function () {
          trayItems = [];
          renderTray();
          refreshQueueIndicator();
          focusScan();
        });
      });
    });
  }

  // ---- Keyboard shortcuts & reconnect listeners ------------------------------------------------------

  document.addEventListener('keydown', function (ev) {
    if (ev.key === 'Escape') {
      trayItems = [];
      renderTray();
      if (scanInput) { scanInput.value = ''; }
      focusScan();
    } else if (ev.key === ' ' && allergyBanner && !allergyConfirmed && document.activeElement !== scanInput) {
      ev.preventDefault();
      acknowledgeAllergy();
    }
  });

  if (syncNowBtn) {
    syncNowBtn.addEventListener('click', flushOfflineQueue);
  }
  globalThis.addEventListener('online', flushOfflineQueue);
  globalThis.addEventListener('offline', refreshQueueIndicator);
  globalThis.setInterval(flushOfflineQueue, 15000);

  updateCheckoutEnabled();
  refreshQueueIndicator();
  if (!activeStudentEl) {
    focusScan();
  }
})();
