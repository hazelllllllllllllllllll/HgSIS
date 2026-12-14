/* Hydrogen SIS spreadsheet-grade gradebook grid: pure vanilla JS, zero external dependencies,
   CSP-nonce safe (no inline handlers or eval). Supports:
   - Keyboard navigation: ArrowUp, ArrowDown, ArrowLeft, ArrowRight, Enter, Shift+Enter, Tab, Shift+Tab
   - Shorthand entry: M (missing), L / L 85 / 85L (late), X / E (exempt), I (incomplete), numeric, percentage (%)
   - Multi-cell clipboard paste (TSV/newline grid blocks from spreadsheets)
   - Fill-down (Ctrl+D / Cmd+D or Fill Down button)
   - 50-step atomic Undo/Redo stack (Ctrl+Z, Ctrl+Y / Ctrl+Shift+Z, or Undo/Redo buttons)
   - Per-cell dirty indicator and optimistic JSON batch save with CSRF header */
(function () {
  'use strict';

  var MAX_HISTORY = 50;
  var MAX_INPUT_CHARS = 32;

  var form = document.querySelector('[data-gb-grid-form]');
  if (!form) {
    return;
  }

  var saveUrl = form.getAttribute('action') || '';
  var periodInput = form.querySelector('input[name="gradingPeriodId"]');
  var csrfInput = form.querySelector('input[name="_csrf"]');
  var dirtyBadge = form.querySelector('[data-gb-dirty-badge]');
  var statusLive = form.querySelector('[data-gb-status-live]');
  var saveBtn = form.querySelector('[data-gb-save-btn]');
  var undoBtn = form.querySelector('[data-gb-undo-btn]');
  var redoBtn = form.querySelector('[data-gb-redo-btn]');
  var fillDownBtn = form.querySelector('[data-gb-fill-down-btn]');
  var errorBox = form.querySelector('[data-gb-ajax-error]');

  var undoStack = [];
  var redoStack = [];
  var lastFocused = null;
  var baseline = {};
  var inFlight = false;

  function cellKey(input) {
    return input.getAttribute('data-student-id') + ':' + input.getAttribute('data-assignment-id');
  }

  function allInputs() {
    return Array.prototype.slice.call(form.querySelectorAll('[data-gb-cell-input]'));
  }

  function findInput(row, col) {
    return form.querySelector('[data-gb-cell-input][data-row="' + row + '"][data-col="' + col + '"]');
  }

  function classifyShorthand(raw) {
    var trimmed = (raw || '').trim();
    if (trimmed === '') {
      return { status: 'scored', valid: true };
    }
    var upper = trimmed.toUpperCase();
    if (upper === 'M' || upper === 'MISSING') {
      return { status: 'missing', valid: true };
    }
    if (upper === 'X' || upper === 'E' || upper === 'EX' || upper === 'EXEMPT' || upper === 'EXCUSED') {
      return { status: 'exempt', valid: true };
    }
    if (upper === 'I' || upper === 'INC' || upper === 'INCOMPLETE') {
      return { status: 'incomplete', valid: true };
    }
    if (upper === 'L' || upper === 'LATE') {
      return { status: 'late', valid: true };
    }
    var lateBody = lateRemainder(trimmed);
    if (lateBody !== null) {
      return { status: 'late', valid: isValidNumericOrPercent(lateBody.trim()) };
    }
    return { status: 'scored', valid: isValidNumericOrPercent(trimmed) };
  }

  function isValidNumericOrPercent(token) {
    var s = token;
    if (s.length > MAX_INPUT_CHARS) {
      return false;
    }
    if (s.slice(-1) === '%') {
      s = s.slice(0, -1).trim();
    }
    return /^\d+(?:\.\d+)?$/.test(s);
  }

  /* Linear late-marker detection (no backtracking regex); mirrors GradebookCalculator.lateRemainder. Returns the
     score text around an L/LATE prefix ("L 85", "late:8.5") or suffix ("85L", "85 L", "85 LATE"), else null. */
  function lateRemainder(trimmed) {
    var len = trimmed.length;
    if (len < 2) {
      return null;
    }
    var first = trimmed.charAt(0);
    if (first === 'L' || first === 'l') {
      var p = trimmed.substr(1, 3).toUpperCase() === 'ATE' ? 4 : 1;
      if (p < len) {
        var c = trimmed.charAt(p);
        var q = -1;
        if (/\s/.test(c)) {
          q = p;
        } else if (c === ':' || c === '=') {
          q = p + 1;
        }
        if (q >= 0) {
          while (q < len && /\s/.test(trimmed.charAt(q))) {
            q += 1;
          }
          if (q < len) {
            return trimmed.substring(q);
          }
        }
      }
    }
    var last = trimmed.charAt(len - 1);
    if (last === 'L' || last === 'l') {
      var body = trimmed.substring(0, len - 1).replace(/\s+$/, '');
      return body === '' ? null : body;
    }
    if (len >= 6 && trimmed.substring(len - 4).toUpperCase() === 'LATE' && /\s/.test(trimmed.charAt(len - 5))) {
      var body2 = trimmed.substring(0, len - 4).replace(/\s+$/, '');
      return body2 === '' ? null : body2;
    }
    return null;
  }

  function syncCellClasses(input) {
    var td = input.closest('[data-gb-cell]');
    if (!td) {
      return;
    }
    var key = cellKey(input);
    var dirty = input.value.trim() !== (baseline[key] || '').trim();
    var info = classifyShorthand(input.value);

    td.classList.toggle('gb-cell--dirty', dirty);
    td.classList.toggle('gb-cell--invalid', !info.valid);
    td.classList.toggle('gb-cell--missing', info.valid && info.status === 'missing');
    td.classList.toggle('gb-cell--late', info.valid && info.status === 'late');
    td.classList.toggle('gb-cell--exempt', info.valid && info.status === 'exempt');
    td.classList.toggle('gb-cell--incomplete', info.valid && info.status === 'incomplete');
    td.setAttribute('data-dirty', dirty ? 'true' : 'false');
    input.setAttribute('aria-invalid', info.valid ? 'false' : 'true');
  }

  function dirtyInputs() {
    return allInputs().filter(function (input) {
      return !input.disabled && input.value.trim() !== (baseline[cellKey(input)] || '').trim();
    });
  }

  function updateToolbarState() {
    var dirty = dirtyInputs();
    if (dirtyBadge) {
      dirtyBadge.hidden = dirty.length === 0;
      dirtyBadge.textContent = dirty.length === 1
        ? '1 unsaved cell'
        : dirty.length + ' unsaved cells';
    }
    if (undoBtn) {
      undoBtn.disabled = undoStack.length === 0;
    }
    if (redoBtn) {
      redoBtn.disabled = redoStack.length === 0;
    }
  }

  function pushHistory(changes) {
    if (!changes || changes.length === 0) {
      return;
    }
    undoStack.push(changes);
    if (undoStack.length > MAX_HISTORY) {
      undoStack.shift();
    }
    redoStack.length = 0;
    updateToolbarState();
  }

  function applyHistoryEntry(changes, direction) {
    var lastInput = null;
    changes.forEach(function (c) {
      var input = findInput(c.row, c.col);
      if (!input || input.disabled) {
        return;
      }
      input.value = direction === 'undo' ? c.before : c.after;
      input.setAttribute('data-prev-value', input.value);
      syncCellClasses(input);
      lastInput = input;
    });
    if (lastInput) {
      lastInput.focus();
    }
    updateToolbarState();
  }

  function undo() {
    if (undoStack.length === 0) {
      return;
    }
    var entry = undoStack.pop();
    redoStack.push(entry);
    applyHistoryEntry(entry, 'undo');
  }

  function redo() {
    if (redoStack.length === 0) {
      return;
    }
    var entry = redoStack.pop();
    undoStack.push(entry);
    applyHistoryEntry(entry, 'redo');
  }

  function focusCell(input) {
    if (!input || input.disabled) {
      return;
    }
    input.focus();
    if (typeof input.select === 'function') {
      input.select();
    }
  }

  function fillDownFrom(sourceInput) {
    if (!sourceInput || sourceInput.disabled) {
      return;
    }
    var startRow = parseInt(sourceInput.getAttribute('data-row'), 10);
    var col = parseInt(sourceInput.getAttribute('data-col'), 10);
    if (isNaN(startRow) || isNaN(col)) {
      return;
    }
    var fillValue = sourceInput.value;
    var changes = [];
    for (var r = startRow + 1; ; r += 1) {
      var target = findInput(r, col);
      if (!target) {
        break;
      }
      if (target.disabled || target.value === fillValue) {
        continue;
      }
      changes.push({ row: r, col: col, before: target.value, after: fillValue });
      target.value = fillValue;
      target.setAttribute('data-prev-value', fillValue);
      syncCellClasses(target);
    }
    pushHistory(changes);
    if (statusLive && changes.length > 0) {
      statusLive.textContent = 'Filled ' + changes.length + ' cell(s) down.';
    }
  }

  function handlePaste(event, startInput) {
    if (!event.clipboardData) {
      return;
    }
    var text = event.clipboardData.getData('text/plain');
    if (!text || (text.indexOf('\t') === -1 && text.indexOf('\n') === -1 && text.indexOf('\r') === -1)) {
      return;
    }
    event.preventDefault();
    var startRow = parseInt(startInput.getAttribute('data-row'), 10);
    var startCol = parseInt(startInput.getAttribute('data-col'), 10);
    if (isNaN(startRow) || isNaN(startCol)) {
      return;
    }
    var lines = text.replace(/\r\n/g, '\n').replace(/\r/g, '\n').split('\n');
    if (lines.length > 1 && lines[lines.length - 1] === '') {
      lines.pop();
    }
    var changes = [];
    lines.forEach(function (line, rOffset) {
      var cols = line.split('\t');
      cols.forEach(function (val, cOffset) {
        var r = startRow + rOffset;
        var c = startCol + cOffset;
        var target = findInput(r, c);
        if (!target || target.disabled) {
          return;
        }
        var nextVal = val.trim();
        if (target.value !== nextVal) {
          changes.push({ row: r, col: c, before: target.value, after: nextVal });
          target.value = nextVal;
          target.setAttribute('data-prev-value', nextVal);
          syncCellClasses(target);
        }
      });
    });
    pushHistory(changes);
    if (statusLive && changes.length > 0) {
      statusLive.textContent = 'Pasted ' + changes.length + ' cell(s).';
    }
  }

  function showError(msg) {
    if (!errorBox) {
      return;
    }
    if (!msg) {
      errorBox.hidden = true;
      errorBox.textContent = '';
    } else {
      errorBox.hidden = false;
      errorBox.textContent = msg;
    }
  }

  function updateStudentGradeDisplay(studentId, grade) {
    var pill = form.querySelector('[data-gb-grade-pill="' + studentId + '"]');
    if (!pill) {
      return;
    }
    pill.classList.remove('gb-grade-pill--high', 'gb-grade-pill--mid', 'gb-grade-pill--low', 'gb-grade-pill--inc');
    if (!grade || (grade.percent == null && !grade.letterGrade)) {
      pill.textContent = '—';
      return;
    }
    var parts = [];
    if (grade.percent != null) {
      parts.push(grade.percent + '%');
    }
    if (grade.letterGrade) {
      parts.push(grade.letterGrade);
    }
    pill.textContent = parts.join(' ');
    if (grade.incomplete) {
      pill.classList.add('gb-grade-pill--inc');
    } else if (grade.percent != null) {
      var num = parseFloat(grade.percent);
      if (num >= 80) {
        pill.classList.add('gb-grade-pill--high');
      } else if (num >= 60) {
        pill.classList.add('gb-grade-pill--mid');
      } else {
        pill.classList.add('gb-grade-pill--low');
      }
    }
  }

  function saveOptimistically() {
    if (inFlight) {
      return;
    }
    var dirty = dirtyInputs();
    var invalid = dirty.filter(function (i) { return !classifyShorthand(i.value).valid; });
    if (invalid.length > 0) {
      showError('Fix highlighted invalid score entries before saving.');
      focusCell(invalid[0]);
      return;
    }
    if (dirty.length === 0) {
      if (statusLive) {
        statusLive.textContent = 'All scores are already saved.';
      }
      return;
    }

    var payload = {
      gradingPeriodId: periodInput ? parseInt(periodInput.value, 10) : 0,
      cells: dirty.map(function (input) {
        var expected = input.getAttribute('data-updated-at');
        return {
          studentId: parseInt(input.getAttribute('data-student-id'), 10),
          assignmentId: parseInt(input.getAttribute('data-assignment-id'), 10),
          input: input.value.trim(),
          expectedUpdatedAt: expected && expected.length > 0 ? expected : null
        };
      })
    };

    var headers = {
      'Content-Type': 'application/json',
      'Accept': 'application/json'
    };
    if (csrfInput && csrfInput.value) {
      headers['X-CSRF-TOKEN'] = csrfInput.value;
    }

    inFlight = true;
    showError('');
    if (saveBtn) {
      saveBtn.disabled = true;
      saveBtn.textContent = 'Saving…';
    }

    fetch(saveUrl, {
      method: 'POST',
      credentials: 'same-origin',
      headers: headers,
      body: JSON.stringify(payload)
    })
      .then(function (resp) {
        return resp.json().then(function (data) {
          return { status: resp.status, data: data };
        });
      })
      .then(function (result) {
        if (!result.data || !result.data.ok) {
          showError((result.data && result.data.error) || 'Could not save scores.');
          return;
        }
        var updatedByKey = {};
        (result.data.cells || []).forEach(function (c) {
          updatedByKey[c.studentId + ':' + c.assignmentId] = c;
        });
        dirty.forEach(function (input) {
          var key = cellKey(input);
          var serverCell = updatedByKey[key];
          if (!serverCell) {
            // The server reports every submitted cell; never blank one it did not mention.
            return;
          }
          // Unchanged cells (e.g. typed 85.0, stored 85) come back too: adopt the server's value and version stamp.
          input.value = serverCell.display || '';
          input.setAttribute('data-updated-at', serverCell.updatedAt || '');
          var stamp = input.parentNode && input.parentNode.querySelector
            ? input.parentNode.querySelector('input[type="hidden"]')
            : null;
          if (stamp) {
            stamp.value = serverCell.updatedAt || '';
          }
          input.setAttribute('data-prev-value', input.value);
          baseline[key] = input.value;
          syncCellClasses(input);
        });
        if (result.data.grades) {
          Object.keys(result.data.grades).forEach(function (sid) {
            updateStudentGradeDisplay(sid, result.data.grades[sid]);
          });
        }
        if (statusLive) {
          statusLive.textContent = 'Saved ' + (result.data.savedCount || 0) + ' score(s).';
        }
        updateToolbarState();
      })
      .catch(function () {
        showError('Network error while saving scores. Try again.');
      })
      .finally(function () {
        inFlight = false;
        if (saveBtn) {
          saveBtn.disabled = false;
          saveBtn.textContent = 'Save Scores';
        }
      });
  }

  /* ---- Initial baseline snapshot ---- */
  allInputs().forEach(function (input) {
    baseline[cellKey(input)] = input.value;
    input.setAttribute('data-prev-value', input.value);
    syncCellClasses(input);
  });
  updateToolbarState();

  /* ---- Focus tracking ---- */
  form.addEventListener('focusin', function (event) {
    var input = event.target.closest ? event.target.closest('[data-gb-cell-input]') : null;
    if (input) {
      lastFocused = input;
    }
  });

  /* ---- Live shorthand classification + dirty tracking ---- */
  form.addEventListener('input', function (event) {
    var input = event.target.closest ? event.target.closest('[data-gb-cell-input]') : null;
    if (!input) {
      return;
    }
    syncCellClasses(input);
    updateToolbarState();
  });

  form.addEventListener('change', function (event) {
    var input = event.target.closest ? event.target.closest('[data-gb-cell-input]') : null;
    if (!input) {
      return;
    }
    var prev = input.getAttribute('data-prev-value');
    if (prev === null) {
      prev = '';
    }
    if (prev !== input.value) {
      var row = parseInt(input.getAttribute('data-row'), 10);
      var col = parseInt(input.getAttribute('data-col'), 10);
      pushHistory([{ row: row, col: col, before: prev, after: input.value }]);
      input.setAttribute('data-prev-value', input.value);
    }
    syncCellClasses(input);
    updateToolbarState();
  });

  /* ---- Multi-cell paste ---- */
  form.addEventListener('paste', function (event) {
    var input = event.target.closest ? event.target.closest('[data-gb-cell-input]') : null;
    if (input) {
      handlePaste(event, input);
    }
  });

  /* ---- Keyboard navigation, Ctrl+D fill-down, Ctrl+Z/Y undo/redo, Ctrl+S save ---- */
  form.addEventListener('keydown', function (event) {
    var mod = event.ctrlKey || event.metaKey;
    var keyLower = (event.key || '').toLowerCase();

    if (mod && keyLower === 'z' && !event.shiftKey) {
      event.preventDefault();
      undo();
      return;
    }
    if (mod && (keyLower === 'y' || (keyLower === 'z' && event.shiftKey))) {
      event.preventDefault();
      redo();
      return;
    }
    if (mod && keyLower === 's') {
      event.preventDefault();
      saveOptimistically();
      return;
    }

    var input = event.target.closest ? event.target.closest('[data-gb-cell-input]') : null;
    if (!input) {
      return;
    }

    if (mod && keyLower === 'd') {
      event.preventDefault();
      fillDownFrom(input);
      return;
    }

    var row = parseInt(input.getAttribute('data-row'), 10);
    var col = parseInt(input.getAttribute('data-col'), 10);
    if (isNaN(row) || isNaN(col)) {
      return;
    }

    if (event.key === 'Enter') {
      event.preventDefault();
      focusCell(findInput(event.shiftKey ? row - 1 : row + 1, col));
      return;
    }
    if (event.key === 'ArrowDown') {
      event.preventDefault();
      focusCell(findInput(row + 1, col));
      return;
    }
    if (event.key === 'ArrowUp') {
      event.preventDefault();
      focusCell(findInput(row - 1, col));
      return;
    }
    if (event.key === 'Tab') {
      var target = findInput(row, event.shiftKey ? col - 1 : col + 1);
      if (target) {
        event.preventDefault();
        focusCell(target);
      }
      return;
    }
    if (event.key === 'ArrowRight') {
      var atEnd = input.selectionStart === input.value.length && input.selectionEnd === input.value.length;
      var allSel = input.selectionStart === 0 && input.selectionEnd === input.value.length;
      if (input.value === '' || atEnd || allSel) {
        var right = findInput(row, col + 1);
        if (right) {
          event.preventDefault();
          focusCell(right);
        }
      }
      return;
    }
    if (event.key === 'ArrowLeft') {
      var atStart = input.selectionStart === 0 && input.selectionEnd === 0;
      var fullSel = input.selectionStart === 0 && input.selectionEnd === input.value.length;
      if (input.value === '' || atStart || fullSel) {
        var left = findInput(row, col - 1);
        if (left) {
          event.preventDefault();
          focusCell(left);
        }
      }
    }
  });

  /* ---- Toolbar buttons ---- */
  if (undoBtn) {
    undoBtn.addEventListener('click', undo);
  }
  if (redoBtn) {
    redoBtn.addEventListener('click', redo);
  }
  if (fillDownBtn) {
    fillDownBtn.addEventListener('click', function () {
      fillDownFrom(lastFocused || allInputs()[0]);
    });
  }

  /* ---- Optimistic batch save on form submit ---- */
  form.addEventListener('submit', function (event) {
    if (typeof fetch !== 'function') {
      return;
    }
    event.preventDefault();
    saveOptimistically();
  });
})();
