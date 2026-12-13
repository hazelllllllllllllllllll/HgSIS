/* Hydrogen SIS attendance roll-call grid: pure vanilla JS, zero external dependencies, CSP-safe (no inline
   handlers; loaded with the page nonce). It sets no colours, sizes or fonts: it only toggles shared classes.
   Supports keyboard row-stepping (ArrowUp/ArrowDown), single-key stamping (P/A/T) with auto-advance,
   1-click "Mark All Unmarked Present", and live status totals while strictly preserving clerk-locked rows. */
(function () {
  'use strict';

  var sheet = document.querySelector('[data-attendance-sheet]');
  if (!sheet) {
    return;
  }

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

  function unlockedRows() {
    return allRows().filter(function (row) {
      return row.getAttribute('data-locked') !== 'true';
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
    if (!row || row.getAttribute('data-locked') === 'true') {
      return false;
    }
    var upper = code.toUpperCase();
    var radio = row.querySelector('input[type="radio"][value="' + upper + '"]');
    if (!radio || radio.disabled) {
      return false;
    }
    radio.checked = true;
    syncRowVisuals(row);
    updateSummary();
    return true;
  }

  function updateSummary() {
    var rows = allRows();
    var present = 0;
    var absent = 0;
    var tardy = 0;
    var unmarked = 0;
    var locked = 0;

    rows.forEach(function (row) {
      if (row.getAttribute('data-locked') === 'true') {
        locked += 1;
        return;
      }
      var code = selectedCode(row);
      if (code === 'P') {
        present += 1;
      } else if (code === 'A') {
        absent += 1;
      } else if (code === 'T') {
        tardy += 1;
      } else if (code === '') {
        unmarked += 1;
      }
    });

    var summary = sheet.querySelector('[data-attendance-summary]');
    if (summary) {
      summary.textContent = 'Present: ' + present
        + ' · Absent: ' + absent
        + ' · Tardy: ' + tardy
        + ' · Unmarked: ' + unmarked
        + (locked > 0 ? ' · Locked: ' + locked : '');
    }

    var submitBtn = sheet.querySelector('[data-attendance-submit]');
    if (submitBtn) {
      var exceptions = [];
      if (absent > 0) { exceptions.push(absent + ' Absent'); }
      if (tardy > 0) { exceptions.push(tardy + ' Tardy'); }
      submitBtn.textContent = exceptions.length > 0
        ? 'Submit Attendance (' + exceptions.join(', ') + ')'
        : 'Submit Attendance (All Present)';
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

  /* ---- Keyboard stepping & single-key stamping (P / A / T) ---- */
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
    if ((key === 'P' || key === 'A' || key === 'T') && row.getAttribute('data-locked') !== 'true') {
      if (stampRow(row, key)) {
        event.preventDefault();
        if (idx >= 0 && idx + 1 < open.length) {
          focusRowAt(open, idx + 1);
        }
      }
    }
  });

  /* ---- 1-click "Mark All Unmarked Present" ---- */
  var markAllBtn = sheet.querySelector('[data-mark-all-present]');
  if (markAllBtn) {
    markAllBtn.addEventListener('click', function () {
      unlockedRows().forEach(function (row) {
        if (selectedCode(row) === '') {
          stampRow(row, 'P');
        }
      });
      updateSummary();
    });
  }

  /* ---- Initial sync ---- */
  allRows().forEach(syncRowVisuals);
  updateSummary();
})();
