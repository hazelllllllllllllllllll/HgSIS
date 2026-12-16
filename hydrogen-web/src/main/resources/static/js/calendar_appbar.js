/* District Calendar checkbox selection and bottom command App Bar.
   Strict CSP hygiene: zero inline style mutations (classes, hidden, aria-*, and data-* only). */
(function () {
  'use strict';

  if (window.__hydrogenBound_calendarAppbar) {
    if (typeof window.__hydrogenInit_calendarAppbar === 'function') {
      window.__hydrogenInit_calendarAppbar();
    }
    return;
  }
  window.__hydrogenBound_calendarAppbar = true;

  var current = null;
  var calAppBar = null;
  var barTitleEl = null;
  var barSubEl = null;
  var editCmdBtn = null;
  var holidayCmdBtn = null;
  var snowCmdBtn = null;
  var pdCmdBtn = null;
  var schoolCmdBtn = null;
  var clearCmdBtn = null;
  var holidayPanel = null;
  var holidayLabelInput = null;
  var holidaySaveBtn = null;

  function cellTick(cell) {
    return cell.querySelector('[data-cal-day-tick]');
  }

  function isCellSelected(cell) {
    var cb = cellTick(cell);
    return !!(cb && cb.checked);
  }

  function setCellSelected(cell, selected) {
    var cb = cellTick(cell);
    if (cb) {
      cb.checked = selected;
    }
    cell.classList.toggle('is-cal-selected', selected);
    cell.setAttribute('aria-selected', selected ? 'true' : 'false');
  }

  function isActivePage() {
    return Boolean(current && current.grid && current.grid.isConnected);
  }

  function selectedCells() {
    if (!isActivePage()) { return []; }
    return current.cells.filter(isCellSelected);
  }

  function hideAppBar() {
    if (holidayPanel) {
      holidayPanel.hidden = true;
    }
    if (calAppBar) {
      calAppBar.classList.remove('is-open');
      calAppBar.hidden = true;
    }
    if (document.body) {
      document.body.classList.remove('app-bar-up');
    }
  }

  function clearSelection() {
    if (isActivePage()) {
      current.cells.forEach(function (c) { setCellSelected(c, false); });
      current.lastAnchorCell = null;
      if (current.editSelectedDatesInput) {
        current.editSelectedDatesInput.value = '';
      }
    }
    hideAppBar();
  }

  function formatShortDate(iso) {
    var parts = (iso || '').split('-');
    if (parts.length !== 3) { return iso; }
    var months = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
    var m = parseInt(parts[1], 10);
    var d = parseInt(parts[2], 10);
    if (isNaN(m) || isNaN(d) || m < 1 || m > 12) { return iso; }
    return months[m - 1] + ' ' + d;
  }

  function submitBulk(dayType, reason) {
    if (!isActivePage()) { return; }
    var picked = selectedCells();
    if (picked.length === 0) { return; }
    var isoDates = picked.map(function (c) { return c.getAttribute('data-cal-date'); }).filter(Boolean);
    current.bulkDatesInput.value = isoDates.join(',');
    current.bulkTypeInput.value = dayType;
    current.bulkReasonInput.value = reason || '';
    current.bulkForm.submit();
  }

  function openEditFormForSelection() {
    if (!isActivePage()) { return; }
    var picked = selectedCells();
    if (picked.length === 0 || !current.editSection) { return; }
    var isoDates = picked.map(function (c) { return c.getAttribute('data-cal-date'); }).filter(Boolean).sort();
    if (current.editSelectedDatesInput) {
      current.editSelectedDatesInput.value = isoDates.join(',');
    }
    if (current.editStartInput && isoDates.length > 0) {
      current.editStartInput.value = isoDates[0];
    }
    if (current.editEndInput) {
      current.editEndInput.value = isoDates.length > 1 ? isoDates[isoDates.length - 1] : '';
    }
    if (picked.length === 1) {
      var single = picked[0];
      var dt = single.getAttribute('data-cal-day-type') || '';
      var mins = single.getAttribute('data-cal-mins') || '';
      var note = single.getAttribute('data-cal-note') || '';
      if (current.editTypeSelect && dt) {
        current.editTypeSelect.value = dt;
      }
      if (current.editMinsInput && mins) {
        current.editMinsInput.value = mins;
      }
      if (current.editReasonInput) {
        current.editReasonInput.value = note;
      }
      if (current.editSummaryEl) {
        current.editSummaryEl.textContent = 'Editing ' + formatShortDate(isoDates[0]) + ' (' + isoDates[0] + ')';
      }
    } else if (current.editSummaryEl) {
      current.editSummaryEl.textContent = 'Editing ' + isoDates.length + ' selected days (' +
        formatShortDate(isoDates[0]) + ' – ' + formatShortDate(isoDates[isoDates.length - 1]) + ')';
    }
    current.editSection.scrollIntoView({ behavior: 'smooth', block: 'start' });
    if (current.editTypeSelect && typeof current.editTypeSelect.focus === 'function') {
      current.editTypeSelect.focus();
    }
  }

  function buildAppBarCommand(iconName, label, onClick) {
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

  function ensureAppBar() {
    if (calAppBar && document.body.contains(calAppBar)) { return calAppBar; }
    calAppBar = document.createElement('div');
    calAppBar.className = 'app-bar';
    calAppBar.setAttribute('role', 'region');
    calAppBar.setAttribute('aria-label', 'Calendar day actions');
    calAppBar.setAttribute('data-cal-app-bar', '');
    calAppBar.hidden = true;

    var left = document.createElement('div');
    left.className = 'app-bar__note';
    barTitleEl = document.createElement('strong');
    barTitleEl.className = 'app-bar__title';
    barSubEl = document.createElement('span');
    barSubEl.className = 'app-bar__sub';
    left.appendChild(barTitleEl);
    left.appendChild(barSubEl);

    var cmds = document.createElement('div');
    cmds.className = 'app-bar__commands';

    editCmdBtn = buildAppBarCommand('edit', 'Edit day', openEditFormForSelection);
    holidayCmdBtn = buildAppBarCommand('event_busy', 'Add holiday', function () {
      if (!holidayPanel) { return; }
      holidayPanel.hidden = !holidayPanel.hidden;
      if (!holidayPanel.hidden && holidayLabelInput) {
        holidayLabelInput.focus();
        holidayLabelInput.select();
      }
    });
    snowCmdBtn = buildAppBarCommand('cloud', 'Snow day', function () {
      submitBulk('forgiven_weather', 'Snow day');
    });
    pdCmdBtn = buildAppBarCommand('school', 'PD day', function () {
      submitBulk('pd_counted', 'Professional development');
    });
    schoolCmdBtn = buildAppBarCommand('event_available', 'School day', function () {
      submitBulk('instructional', '');
    });

    holidayPanel = document.createElement('div');
    holidayPanel.className = 'cal-appbar-holiday';
    holidayPanel.hidden = true;

    holidayLabelInput = document.createElement('input');
    holidayLabelInput.type = 'text';
    holidayLabelInput.className = 'cal-appbar-holiday__input';
    holidayLabelInput.maxLength = 120;
    holidayLabelInput.value = 'Holiday';
    holidayLabelInput.setAttribute('aria-label', 'Holiday name');
    holidayLabelInput.placeholder = 'Holiday name (e.g. Winter Break)';
    holidayLabelInput.addEventListener('keydown', function (event) {
      if (event.key === 'Enter') {
        event.preventDefault();
        submitBulk('no_school', (holidayLabelInput.value || '').trim() || 'Holiday');
      } else if (event.key === 'Escape') {
        event.preventDefault();
        holidayPanel.hidden = true;
      }
    });

    holidaySaveBtn = document.createElement('button');
    holidaySaveBtn.type = 'button';
    holidaySaveBtn.className = 'cal-appbar-holiday__save';
    holidaySaveBtn.textContent = 'Save holiday';
    holidaySaveBtn.addEventListener('click', function () {
      submitBulk('no_school', (holidayLabelInput.value || '').trim() || 'Holiday');
    });

    holidayPanel.appendChild(holidayLabelInput);
    holidayPanel.appendChild(holidaySaveBtn);

    clearCmdBtn = buildAppBarCommand('close', 'Clear', clearSelection);

    cmds.appendChild(editCmdBtn);
    cmds.appendChild(holidayCmdBtn);
    cmds.appendChild(holidayPanel);
    cmds.appendChild(snowCmdBtn);
    cmds.appendChild(pdCmdBtn);
    cmds.appendChild(schoolCmdBtn);
    cmds.appendChild(clearCmdBtn);

    calAppBar.appendChild(left);
    calAppBar.appendChild(cmds);
    document.body.appendChild(calAppBar);
    return calAppBar;
  }

  function syncAppBar() {
    var picked = selectedCells();
    if (picked.length === 0) {
      hideAppBar();
      return;
    }
    var bar = ensureAppBar();
    var isoDates = picked.map(function (c) { return c.getAttribute('data-cal-date'); }).filter(Boolean).sort();
    if (picked.length === 1) {
      barTitleEl.textContent = formatShortDate(isoDates[0]);
      barSubEl.textContent = '1 day selected · Shift+click for range · Esc to clear';
      var editLbl = editCmdBtn.querySelector('.app-bar__label');
      if (editLbl) { editLbl.textContent = 'Edit day'; }
    } else {
      barTitleEl.textContent = picked.length + ' days selected';
      barSubEl.textContent = formatShortDate(isoDates[0]) + ' – ' + formatShortDate(isoDates[isoDates.length - 1]) + ' · Esc to clear';
      var editLblMulti = editCmdBtn.querySelector('.app-bar__label');
      if (editLblMulti) { editLblMulti.textContent = 'Edit days'; }
    }
    bar.hidden = false;
    window.requestAnimationFrame(function () {
      bar.classList.add('is-open');
    });
    document.body.classList.add('app-bar-up');
  }

  document.addEventListener('keydown', function (event) {
    if (!isActivePage()) { return; }
    if (event.key === 'Escape' && selectedCells().length > 0) {
      if (holidayPanel && !holidayPanel.hidden) {
        event.preventDefault();
        holidayPanel.hidden = true;
        return;
      }
      event.preventDefault();
      clearSelection();
    }
  });

  function initCalendarAppBar() {
    if (current && (!current.grid || !current.grid.isConnected)) {
      current = null;
      hideAppBar();
    }

    var grid = document.querySelector('[data-cal-grid][data-cal-manageable="true"]');
    var bulkForm = document.getElementById('cal-bulk-form');
    if (!grid || !bulkForm) {
      current = null;
      hideAppBar();
      return;
    }

    if (grid.getAttribute('data-cal-bound') === '1') {
      return;
    }

    var cells = Array.prototype.slice.call(grid.querySelectorAll('[data-cal-cell][data-cal-selectable="true"]'));
    if (cells.length === 0) {
      current = null;
      hideAppBar();
      return;
    }

    grid.setAttribute('data-cal-bound', '1');
    hideAppBar();

    var state = {
      grid: grid,
      bulkForm: bulkForm,
      bulkDatesInput: bulkForm.querySelector('[data-cal-bulk-dates]'),
      bulkTypeInput: bulkForm.querySelector('[data-cal-bulk-type]'),
      bulkReasonInput: bulkForm.querySelector('[data-cal-bulk-reason]'),
      editSection: document.getElementById('cal-snow-day'),
      editSelectedDatesInput: document.getElementById('cal-sd-selected-dates'),
      editStartInput: document.getElementById('cal-sd-start'),
      editEndInput: document.getElementById('cal-sd-end'),
      editTypeSelect: document.getElementById('cal-sd-type'),
      editMinsInput: document.getElementById('cal-sd-mins'),
      editReasonInput: document.getElementById('cal-sd-reason'),
      editSummaryEl: document.querySelector('[data-cal-edit-summary]'),
      cells: cells,
      lastAnchorCell: null
    };
    current = state;

    // Keep manual start/end edits clear of stale selectedDates if user manually changes start/end date inputs.
    if (state.editStartInput) {
      state.editStartInput.addEventListener('change', function () {
        if (state.editSelectedDatesInput) { state.editSelectedDatesInput.value = ''; }
      });
    }
    if (state.editEndInput) {
      state.editEndInput.addEventListener('change', function () {
        if (state.editSelectedDatesInput) { state.editSelectedDatesInput.value = ''; }
      });
    }

    state.cells.forEach(function (cell) {
      var cb = cellTick(cell);
      if (cb) {
        cb.addEventListener('click', function (event) {
          event.stopPropagation();
          if (event.shiftKey && state.lastAnchorCell) {
            var a = state.cells.indexOf(state.lastAnchorCell);
            var b = state.cells.indexOf(cell);
            if (a !== -1 && b !== -1) {
              var lo = Math.min(a, b);
              var hi = Math.max(a, b);
              for (var i = lo; i <= hi; i++) {
                setCellSelected(state.cells[i], true);
              }
              syncAppBar();
              return;
            }
          }
          setCellSelected(cell, cb.checked);
          state.lastAnchorCell = cb.checked ? cell : state.lastAnchorCell;
          syncAppBar();
        });
      }

      cell.addEventListener('click', function (event) {
        if (event.target && event.target.closest && event.target.closest('a, button, input, select, textarea, label')) {
          return;
        }
        if (event.shiftKey && state.lastAnchorCell) {
          var a = state.cells.indexOf(state.lastAnchorCell);
          var b = state.cells.indexOf(cell);
          if (a !== -1 && b !== -1) {
            var lo = Math.min(a, b);
            var hi = Math.max(a, b);
            for (var i = lo; i <= hi; i++) {
              setCellSelected(state.cells[i], true);
            }
            syncAppBar();
            return;
          }
        }
        var nextState = !isCellSelected(cell);
        setCellSelected(cell, nextState);
        state.lastAnchorCell = nextState ? cell : state.lastAnchorCell;
        syncAppBar();
      });
    });
  }

  window.__hydrogenInit_calendarAppbar = initCalendarAppBar;
  document.addEventListener('hydrogen:load', initCalendarAppBar);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initCalendarAppBar);
  } else {
    initCalendarAppBar();
  }
})();
