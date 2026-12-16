/* Hydrogen SIS attendance roll-call grid: pure vanilla JS, zero external dependencies, CSP-safe (no inline
   handlers; loaded with the page nonce). It sets no colours, sizes or fonts: it only toggles shared classes.
   The codes, their labels and their one-key shortcuts all come from the page (the district's teacher-selectable
   codes, data-code-option / data-code-label / data-shortcut on each choice, data-default-code on the sheet), so
   nothing here knows which letters a district uses. Supports keyboard row-stepping (ArrowUp/ArrowDown), single-key
   stamping with auto-advance, 1-click "Mark All Unmarked Present", and live per-code totals, while strictly
   preserving rows the Attendance Desk locked or set. */
(function () {
  'use strict';

  if (window.__hydrogenBound_attendanceGrid) {
    if (typeof window.__hydrogenInit_attendanceGrid === 'function') {
      window.__hydrogenInit_attendanceGrid();
    }
    return;
  }
  window.__hydrogenBound_attendanceGrid = true;

  var attAppBar = null;
  var attBarTitleEl = null;
  var attBarSubEl = null;
  var attBarSaveBtn = null;
  var attBarAllPresentBtn = null;
  var attBarDiscardBtn = null;
  var activeSheetApi = null;

  function buildAttCommand(iconName, label, onClick) {
    var btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'app-bar__command';
    var ring = document.createElement('span');
    ring.className = 'app-bar__ring';
    var ic = document.createElement('span');
    ic.className = 'icon';
    ic.setAttribute('data-icon', iconName);
    ic.setAttribute('aria-hidden', 'true');
    ring.appendChild(ic);
    var text = document.createElement('span');
    text.className = 'app-bar__label';
    text.textContent = label;
    btn.appendChild(ring);
    btn.appendChild(text);
    btn.addEventListener('click', onClick);
    return btn;
  }

  function ensureAttAppBar() {
    if (attAppBar && document.body.contains(attAppBar)) {
      return attAppBar;
    }
    attAppBar = document.createElement('div');
    attAppBar.className = 'app-bar';
    attAppBar.setAttribute('role', 'region');
    attAppBar.setAttribute('aria-label', 'Attendance roll call actions');
    attAppBar.setAttribute('data-att-app-bar', '');
    attAppBar.hidden = true;

    var left = document.createElement('div');
    left.className = 'app-bar__note';
    attBarTitleEl = document.createElement('strong');
    attBarTitleEl.className = 'app-bar__title';
    attBarSubEl = document.createElement('span');
    attBarSubEl.className = 'app-bar__sub';
    left.appendChild(attBarTitleEl);
    left.appendChild(attBarSubEl);

    var cmds = document.createElement('div');
    cmds.className = 'app-bar__commands';
    attBarSaveBtn = buildAttCommand('save', 'Submit', function () {
      if (activeSheetApi) { activeSheetApi.submit(); }
    });
    attBarAllPresentBtn = buildAttCommand('check', 'All present', function () {
      if (activeSheetApi) { activeSheetApi.markAllPresent(); }
    });
    attBarDiscardBtn = buildAttCommand('close', 'Discard', function () {
      if (activeSheetApi) { activeSheetApi.discard(); }
    });
    cmds.appendChild(attBarSaveBtn);
    cmds.appendChild(attBarAllPresentBtn);
    cmds.appendChild(attBarDiscardBtn);

    attAppBar.appendChild(left);
    attAppBar.appendChild(cmds);
    document.body.appendChild(attAppBar);
    return attAppBar;
  }

  function hideAttAppBar() {
    if (attAppBar) {
      attAppBar.classList.remove('is-open');
      attAppBar.hidden = true;
    }
    if (document.body) {
      document.body.classList.remove('app-bar-up');
    }
  }

  function initAttendanceSheet(sheet) {
    if (!sheet || sheet.getAttribute('data-attendance-bound') === '1') {
      return;
    }
    sheet.setAttribute('data-attendance-bound', '1');
    var defaultCode = (sheet.getAttribute('data-default-code') || '').toUpperCase();
    var baselineMarks = {};
    var formEl = sheet.tagName === 'FORM' ? sheet : sheet.closest('form');

  /* The codes in page order, with their label and shortcut, read from the first row that offers them. */
  var codes = [];
  var codeByShortcut = {};
  Array.prototype.forEach.call(sheet.querySelectorAll('[data-code-option]'), function (label) {
    var code = (label.getAttribute('data-code-option') || '').toUpperCase();
    if (!code || codes.some(function (c) { return c.code === code; })) {
      return;
    }
    var shortcut = (label.getAttribute('data-shortcut') || '').toUpperCase();
    codes.push({ code: code, label: label.getAttribute('data-code-label') || code, shortcut: shortcut });
    if (shortcut && !codeByShortcut[shortcut]) {
      codeByShortcut[shortcut] = code;
    }
  });

  function inTextInput(el) {
    if (!el) {
      return false;
    }
    var tag = el.tagName;
    if (tag === 'TEXTAREA' || tag === 'SELECT' || el.isContentEditable) {
      return true;
    }
    if (tag === 'INPUT') {
      var type = (el.getAttribute('type') || 'text').toLowerCase();
      return type !== 'radio' && type !== 'checkbox' && type !== 'button' && type !== 'submit';
    }
    return false;
  }

  function allRows() {
    return Array.prototype.slice.call(sheet.querySelectorAll('[data-attendance-row]'));
  }

  function isLocked(row) {
    return row.getAttribute('data-locked') === 'true';
  }

  function isDeskSet(row) {
    return row.getAttribute('data-desk-set') === 'true';
  }

  function unlockedRows() {
    return allRows().filter(function (row) {
      return !isLocked(row);
    });
  }

  function selectedCode(row) {
    var checked = row.querySelector('input[type="radio"]:checked');
    return checked ? checked.value.toUpperCase() : '';
  }

  function syncRowVisuals(row) {
    var current = selectedCode(row);
    row.setAttribute('data-current-code', current);
    var labels = row.querySelectorAll('[data-code-option]');
    /* The chosen mark uses the filled shared button, the others the quiet one. The checked radio inside the label
       says the same thing without relying on colour; all styling comes from the shared stylesheets. */
    Array.prototype.forEach.call(labels, function (label) {
      var code = (label.getAttribute('data-code-option') || '').toUpperCase();
      label.classList.toggle('sx-button-quiet', code !== current);
    });
  }

  function stampRow(row, code) {
    if (!row || isLocked(row)) {
      return false;
    }
    var upper = code.toUpperCase();
    var radios = row.querySelectorAll('input[type="radio"]');
    var radio = null;
    Array.prototype.forEach.call(radios, function (r) {
      if (r.value.toUpperCase() === upper) {
        radio = r;
      }
    });
    if (!radio || radio.disabled) {
      return false;
    }
    radio.checked = true;
    syncRowVisuals(row);
    updateSummary();
    return true;
  }

  function updateSummary() {
    var counts = {};
    var unmarked = 0;
    var locked = 0;
    var desk = 0;
    allRows().forEach(function (row) {
      if (isLocked(row)) {
        locked += 1;
        return;
      }
      var code = selectedCode(row);
      if (code) {
        counts[code] = (counts[code] || 0) + 1;
      } else if (isDeskSet(row)) {
        desk += 1;
      } else {
        unmarked += 1;
      }
    });

    var parts = codes.map(function (c) {
      return c.label + ': ' + (counts[c.code] || 0);
    });
    parts.push('Unmarked: ' + unmarked);
    if (desk > 0) {
      parts.push('Set by desk: ' + desk);
    }
    if (locked > 0) {
      parts.push('Locked: ' + locked);
    }
    var summary = sheet.querySelector('[data-attendance-summary]');
    if (summary) {
      summary.textContent = parts.join(' · ');
    }

    var submitBtn = sheet.querySelector('[data-attendance-submit]');
    if (submitBtn) {
      var exceptions = codes
        .filter(function (c) { return c.code !== defaultCode && counts[c.code]; })
        .map(function (c) { return counts[c.code] + ' ' + c.label; });
      submitBtn.textContent = exceptions.length > 0
        ? 'Submit Attendance (' + exceptions.join(', ') + ')'
        : 'Submit Attendance';
    }

    var changedCount = 0;
    allRows().forEach(function (row, idx) {
      var key = row.getAttribute('data-student-id') || String(idx);
      if (baselineMarks[key] !== undefined && selectedCode(row) !== baselineMarks[key]) {
        changedCount += 1;
      }
    });
    if (sheet.isConnected && changedCount > 0) {
      ensureAttAppBar();
      activeSheetApi = sheetApi;
      if (attBarTitleEl) {
        attBarTitleEl.textContent = 'Unsaved attendance changes';
      }
      if (attBarSubEl) {
        attBarSubEl.textContent = (changedCount === 1 ? '1 student updated' : changedCount + ' students updated') + ' · Esc to discard';
      }
      if (attBarAllPresentBtn) {
        attBarAllPresentBtn.hidden = !defaultCode || unmarked === 0;
      }
      attAppBar.hidden = false;
      attAppBar.classList.add('is-open');
      if (document.body) {
        document.body.classList.add('app-bar-up');
      }
    } else if (activeSheetApi && activeSheetApi.sheet === sheet) {
      hideAttAppBar();
    }
  }

  function focusRowAt(rows, index) {
    if (rows.length === 0) {
      return;
    }
    var bounded = Math.max(0, Math.min(index, rows.length - 1));
    rows[bounded].focus();
  }

  /* ---- Row radio clicks ---- */
  sheet.addEventListener('change', function (event) {
    var target = event.target;
    if (target && target.matches && target.matches('input[type="radio"][data-attendance-radio]')) {
      var row = target.closest('[data-attendance-row]');
      if (row) {
        syncRowVisuals(row);
        updateSummary();
      }
    }
  });

  /* ---- Keyboard stepping & single-key stamping (the page's shortcuts) ---- */
  sheet.addEventListener('keydown', function (event) {
    if (event.ctrlKey || event.metaKey || event.altKey) {
      return;
    }
    if (inTextInput(event.target)) {
      return;
    }
    var row = event.target.closest ? event.target.closest('[data-attendance-row]') : null;
    if (!row) {
      return;
    }
    var open = unlockedRows();
    var idx = open.indexOf(row);

    if (event.key === 'ArrowDown') {
      event.preventDefault();
      focusRowAt(open, idx + 1);
      return;
    }
    if (event.key === 'ArrowUp') {
      event.preventDefault();
      focusRowAt(open, idx - 1);
      return;
    }

    var key = (event.key || '').toUpperCase();
    var code = key.length === 1 ? codeByShortcut[key] : null;
    if (code && !isLocked(row)) {
      if (stampRow(row, code)) {
        event.preventDefault();
        if (idx >= 0 && idx + 1 < open.length) {
          focusRowAt(open, idx + 1);
        }
      }
    }
  });

  function markAllUnmarkedPresent() {
    if (!defaultCode) {
      return;
    }
    unlockedRows().forEach(function (row) {
      if (selectedCode(row) === '' && !isDeskSet(row)) {
        stampRow(row, defaultCode);
      }
    });
    updateSummary();
  }

  function discardMarks() {
    allRows().forEach(function (row, idx) {
      var key = row.getAttribute('data-student-id') || String(idx);
      var orig = baselineMarks[key];
      if (orig === undefined) { return; }
      var radios = row.querySelectorAll('input[type="radio"]');
      Array.prototype.forEach.call(radios, function (r) {
        r.checked = orig !== '' && r.value.toUpperCase() === orig;
      });
      syncRowVisuals(row);
    });
    updateSummary();
  }

  var sheetApi = {
    sheet: sheet,
    submit: function () {
      if (formEl && typeof formEl.requestSubmit === 'function') {
        formEl.requestSubmit();
      } else if (formEl) {
        formEl.submit();
      }
    },
    markAllPresent: markAllUnmarkedPresent,
    discard: discardMarks
  };

  /* ---- 1-click "Mark All Unmarked Present": never touches a row the desk locked or set ---- */
  var markAllBtn = sheet.querySelector('[data-mark-all-present]');
  if (markAllBtn) {
    markAllBtn.addEventListener('click', markAllUnmarkedPresent);
  }

  /* ---- Initial baseline & sync ---- */
  allRows().forEach(function (row, idx) {
    var key = row.getAttribute('data-student-id') || String(idx);
    baselineMarks[key] = selectedCode(row);
    syncRowVisuals(row);
  });
  updateSummary();
  }

  function initAllSheets() {
    var sheets = document.querySelectorAll('[data-attendance-sheet]');
    if (sheets.length === 0) {
      activeSheetApi = null;
      hideAttAppBar();
      return;
    }
    Array.prototype.forEach.call(sheets, initAttendanceSheet);
  }

  document.addEventListener('keydown', function (event) {
    if (event.key === 'Escape' && activeSheetApi && activeSheetApi.sheet && activeSheetApi.sheet.isConnected
        && attAppBar && attAppBar.classList.contains('is-open')) {
      event.preventDefault();
      activeSheetApi.discard();
    }
  });

  window.__hydrogenInit_attendanceGrid = initAllSheets;
  document.addEventListener('hydrogen:load', initAllSheets);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initAllSheets);
  } else {
    initAllSheets();
  }
})();
