/* Hydrogen SIS attendance roll-call grid: pure vanilla JS, zero external dependencies, CSP-safe (no inline
   handlers; loaded with the page nonce). It sets no colours, sizes or fonts: it only toggles shared classes.
   The codes, their labels and their one-key shortcuts all come from the page (the district's teacher-selectable
   codes, data-code-option / data-code-label / data-shortcut on each choice, data-default-code on the sheet), so
   nothing here knows which letters a district uses. Supports keyboard row-stepping (ArrowUp/ArrowDown), single-key
   stamping with auto-advance, 1-click "Mark All Unmarked Present", and live per-code totals, while strictly
   preserving rows the Attendance Desk locked or set. */
(function () {
  'use strict';

  var sheet = document.querySelector('[data-attendance-sheet]');
  if (!sheet) {
    return;
  }
  var defaultCode = (sheet.getAttribute('data-default-code') || '').toUpperCase();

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

  /* ---- 1-click "Mark All Unmarked Present": never touches a row the desk locked or set ---- */
  var markAllBtn = sheet.querySelector('[data-mark-all-present]');
  if (markAllBtn) {
    markAllBtn.addEventListener('click', function () {
      if (!defaultCode) {
        return;
      }
      unlockedRows().forEach(function (row) {
        if (selectedCode(row) === '' && !isDeskSet(row)) {
          stampRow(row, defaultCode);
        }
      });
      updateSummary();
    });
  }

  /* ---- Initial sync ---- */
  allRows().forEach(syncRowVisuals);
  updateSummary();
})();
