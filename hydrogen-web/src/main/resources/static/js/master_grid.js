/* Hydrogen SIS Master Schedule Grid Board & Flex/WIN progressive enhancement.
   Strict CSP safe external script loaded with page nonce. Uses DOM properties,
   textContent, classList, hidden, and standard CSRF-protected form submissions. */
(function () {
  'use strict';

  if (window.__hydrogenBound_masterGrid) {
    if (typeof window.__hydrogenInit_masterGrid === 'function') {
      window.__hydrogenInit_masterGrid();
    }
    return;
  }
  window.__hydrogenBound_masterGrid = true;

  /* ---- Master Schedule Grid Board (drag-and-drop + keyboard/click move popover) ---- */

  function initGridBoard(board) {
    if (!board || board.getAttribute('data-mg-bound') === '1') {
      return;
    }
    board.setAttribute('data-mg-bound', '1');

    var axis = board.getAttribute('data-mg-axis') || 'teacher';
    var canEdit = board.getAttribute('data-mg-can-edit') === 'true';
    var dragForm = board.querySelector('[data-mg-drag-form]');
    var popoverBackdrop = board.querySelector('[data-mg-popover-backdrop]');
    var popover = board.querySelector('[data-mg-move-popover]');
    var liveRegion = board.querySelector('[data-mg-live-announce]');
    var draggedCard = null;
    var lastTrigger = null;

    function announce(message) {
      if (liveRegion) {
        liveRegion.textContent = message;
      }
    }

    function setFormField(form, name, value) {
      if (!form) {
        return;
      }
      var el = form.querySelector('[name="' + name + '"]');
      if (el) {
        el.value = value == null ? '' : String(value);
      }
    }

    function openMovePopover(card, trigger) {
      if (!popoverBackdrop || !popover || !card) {
        return;
      }
      lastTrigger = trigger || null;
      var moveForm = popover.querySelector('[data-mg-move-form]');
      var heading = popover.querySelector('[data-mg-popover-section-label]');
      if (heading) {
        heading.textContent = card.getAttribute('data-sec-label') || 'Move section';
      }
      setFormField(moveForm, 'sectionId', card.getAttribute('data-sec-id') || '');
      setFormField(moveForm, 'bellPeriodId', card.getAttribute('data-period-id') || '');
      setFormField(moveForm, 'rotationDayCode', card.getAttribute('data-rotation-day') || '');
      setFormField(moveForm, 'teacherUserId', card.getAttribute('data-teacher-id') || '');
      setFormField(moveForm, 'room', card.getAttribute('data-room') || '');

      popoverBackdrop.hidden = false;
      var firstField = moveForm ? moveForm.querySelector('select, input:not([type="hidden"])') : null;
      if (firstField) {
        firstField.focus();
      }
    }

    function closeMovePopover() {
      if (!popoverBackdrop) {
        return;
      }
      popoverBackdrop.hidden = true;
      if (lastTrigger && lastTrigger.isConnected) {
        lastTrigger.focus();
      }
      lastTrigger = null;
    }

    board.addEventListener('click', function (event) {
      var target = event.target;
      if (!target || !target.closest) {
        return;
      }
      var moveBtn = target.closest('[data-mg-move-trigger]');
      if (moveBtn && canEdit) {
        var card = moveBtn.closest('[data-mg-card]');
        if (card) {
          openMovePopover(card, moveBtn);
        }
        return;
      }
      if (target.closest('[data-mg-popover-close]')) {
        closeMovePopover();
        return;
      }
      if (popoverBackdrop && target === popoverBackdrop) {
        closeMovePopover();
      }
    });

    board.addEventListener('keydown', function (event) {
      if (event.key === 'Escape' && popoverBackdrop && !popoverBackdrop.hidden) {
        event.preventDefault();
        closeMovePopover();
      }
    });

    if (!canEdit || !dragForm) {
      return;
    }

    board.addEventListener('dragstart', function (event) {
      var card = event.target && event.target.closest ? event.target.closest('[data-mg-card]') : null;
      if (!card || card.getAttribute('data-locked') === 'true') {
        event.preventDefault();
        return;
      }
      draggedCard = card;
      card.classList.add('is-dragging');
      if (event.dataTransfer) {
        event.dataTransfer.effectAllowed = 'move';
        event.dataTransfer.setData('text/plain', card.getAttribute('data-sec-id') || '');
      }
      announce('Dragging ' + (card.getAttribute('data-sec-label') || 'section'));
    });

    board.addEventListener('dragend', function () {
      if (draggedCard) {
        draggedCard.classList.remove('is-dragging');
        draggedCard = null;
      }
      var activeCells = board.querySelectorAll('.mg-cell.is-drop-over');
      Array.prototype.forEach.call(activeCells, function (cell) {
        cell.classList.remove('is-drop-over');
      });
    });

    board.addEventListener('dragover', function (event) {
      if (!draggedCard) {
        return;
      }
      var cell = event.target && event.target.closest ? event.target.closest('[data-mg-dropzone]') : null;
      if (!cell) {
        return;
      }
      event.preventDefault();
      if (event.dataTransfer) {
        event.dataTransfer.dropEffect = 'move';
      }
      cell.classList.add('is-drop-over');
    });

    board.addEventListener('dragleave', function (event) {
      var cell = event.target && event.target.closest ? event.target.closest('[data-mg-dropzone]') : null;
      if (cell && !cell.contains(event.relatedTarget)) {
        cell.classList.remove('is-drop-over');
      }
    });

    board.addEventListener('drop', function (event) {
      if (!draggedCard) {
        return;
      }
      var cell = event.target && event.target.closest ? event.target.closest('[data-mg-dropzone]') : null;
      if (!cell) {
        return;
      }
      event.preventDefault();
      cell.classList.remove('is-drop-over');

      var secId = draggedCard.getAttribute('data-sec-id') || '';
      var targetPeriodId = cell.getAttribute('data-period-id') || '';
      var rotationDay = draggedCard.getAttribute('data-rotation-day') || '';
      var teacherId = draggedCard.getAttribute('data-teacher-id') || '';
      var room = draggedCard.getAttribute('data-room') || '';

      if (axis === 'teacher') {
        teacherId = cell.getAttribute('data-row-key') || '';
      } else if (axis === 'room') {
        room = cell.getAttribute('data-row-key') || '';
      }

      setFormField(dragForm, 'sectionId', secId);
      setFormField(dragForm, 'bellPeriodId', targetPeriodId);
      setFormField(dragForm, 'rotationDayCode', rotationDay);
      setFormField(dragForm, 'teacherUserId', teacherId);
      setFormField(dragForm, 'room', room);

      announce('Moving section to selected period.');
      dragForm.submit();
    });
  }

  /* ---- Flex/WIN Sign-Up / Mandate Drawer ---- */

  function initFlexWinCatalog(root) {
    if (!root || root.getAttribute('data-fw-catalog-bound') === '1') {
      return;
    }
    root.setAttribute('data-fw-catalog-bound', '1');

    var drawer = root.querySelector('[data-fw-signup-drawer]');
    var form = drawer ? drawer.querySelector('[data-fw-signup-form]') : null;
    var titleEl = drawer ? drawer.querySelector('[data-fw-drawer-offering-label]') : null;
    var lastTrigger = null;

    function closeDrawer() {
      if (!drawer) {
        return;
      }
      drawer.hidden = true;
      if (lastTrigger && lastTrigger.isConnected) {
        lastTrigger.focus();
      }
      lastTrigger = null;
    }

    root.addEventListener('click', function (event) {
      var target = event.target;
      if (!target || !target.closest) {
        return;
      }
      var openBtn = target.closest('[data-fw-open-signup]');
      if (openBtn && drawer && form) {
        lastTrigger = openBtn;
        var url = openBtn.getAttribute('data-signup-url') || '';
        if (url && url.charAt(0) === '/') {
          form.setAttribute('action', url);
        }
        if (titleEl) {
          titleEl.textContent = openBtn.getAttribute('data-offering-label') || 'Sign up student';
        }
        drawer.hidden = false;
        var studentSelect = form.querySelector('select[name="studentId"]');
        if (studentSelect) {
          studentSelect.focus();
        }
        return;
      }
      if (target.closest('[data-fw-drawer-close]')) {
        closeDrawer();
      }
    });

    root.addEventListener('keydown', function (event) {
      if (event.key === 'Escape' && drawer && !drawer.hidden) {
        event.preventDefault();
        closeDrawer();
      }
    });
  }

  /* ---- Flex/WIN Fast Single-Click Attendance Roster (P / A / T) ---- */

  function initFlexWinAttendance(sheet) {
    if (!sheet || sheet.getAttribute('data-fw-att-bound') === '1') {
      return;
    }
    sheet.setAttribute('data-fw-att-bound', '1');

    function allRows() {
      return Array.prototype.slice.call(sheet.querySelectorAll('[data-fw-att-row]'));
    }

    function setMetric(key, val) {
      var nodes = sheet.querySelectorAll('[data-fw-count="' + key + '"]');
      Array.prototype.forEach.call(nodes, function (el) {
        el.textContent = String(val);
      });
    }

    function recompute() {
      var counts = { total: 0, present: 0, absent: 0, tardy: 0, unmarked: 0 };
      allRows().forEach(function (row) {
        counts.total += 1;
        var checked = row.querySelector('input[data-fw-att-radio]:checked');
        if (!checked) {
          counts.unmarked += 1;
          return;
        }
        var st = (checked.value || '').toLowerCase();
        if (st === 'present') {
          counts.present += 1;
        } else if (st === 'absent') {
          counts.absent += 1;
        } else if (st === 'tardy') {
          counts.tardy += 1;
        } else {
          counts.unmarked += 1;
        }
      });

      setMetric('total', counts.total);
      setMetric('present', counts.present);
      setMetric('absent', counts.absent);
      setMetric('tardy', counts.tardy);
      setMetric('unmarked', counts.unmarked);

      var live = sheet.querySelector('[data-fw-att-live]');
      if (live) {
        live.textContent =
          'Present ' + counts.present +
          ', Absent ' + counts.absent +
          ', Tardy ' + counts.tardy +
          ', Unmarked ' + counts.unmarked + '.';
      }
    }

    sheet.addEventListener('change', function (event) {
      if (event.target && event.target.matches && event.target.matches('input[data-fw-att-radio]')) {
        recompute();
      }
    });

    sheet.addEventListener('keydown', function (event) {
      var row = event.target && event.target.closest ? event.target.closest('[data-fw-att-row]') : null;
      if (!row) {
        return;
      }
      var k = (event.key || '').toLowerCase();
      var status = k === 'p' ? 'present' : (k === 'a' ? 'absent' : (k === 't' ? 'tardy' : ''));
      if (!status) {
        return;
      }
      var radio = row.querySelector('input[data-fw-att-radio][value="' + status + '"]');
      if (radio && !radio.disabled) {
        event.preventDefault();
        radio.checked = true;
        recompute();
      }
    });

    var markAllBtn = sheet.querySelector('[data-fw-mark-all-present]');
    if (markAllBtn) {
      markAllBtn.addEventListener('click', function () {
        allRows().forEach(function (row) {
          var presentRadio = row.querySelector('input[data-fw-att-radio][value="present"]');
          if (presentRadio && !presentRadio.disabled) {
            presentRadio.checked = true;
          }
        });
        recompute();
      });
    }

    recompute();
  }

  function initAll() {
    Array.prototype.forEach.call(document.querySelectorAll('[data-mg-board]'), initGridBoard);
    Array.prototype.forEach.call(document.querySelectorAll('[data-fw-catalog]'), initFlexWinCatalog);
    Array.prototype.forEach.call(document.querySelectorAll('[data-fw-attendance]'), initFlexWinAttendance);
  }

  window.__hydrogenInit_masterGrid = initAll;
  document.addEventListener('hydrogen:load', initAll);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initAll);
  } else {
    initAll();
  }
})();
