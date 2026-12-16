/* Hydrogen SIS spreadsheet-grade gradebook grid: pure vanilla JS, zero external dependencies,
   strict CSP-nonce safe (zero inline handlers, zero inline layout mutations, DOM node creation only).
   Supports:
   - Keyboard navigation: ArrowUp, ArrowDown, ArrowLeft, ArrowRight, Enter, Shift+Enter, Tab, Shift+Tab
   - Shorthand entry: M (missing), L / L 85 / 85L (late), X / E / EX (exempt), I (incomplete), numeric, percentage (%)
   - Auto-opening side-anchored Quick-Mark popover mounted inside active cell via pure CSS classes
   - Per-column quick actions (Fill Empty -> Full Credit / Missing / Excused, Clear Column)
   - Instant client-side Category and Student filtering
   - Slide-over New Assignment drawer and 1-click marking period auto-submit
   - Multi-cell clipboard paste (TSV/newline grid blocks from spreadsheets)
   - Fill-down (Ctrl+D / Cmd+D or Fill Down button)
   - 50-step atomic Undo/Redo stack (Ctrl+Z, Ctrl+Y / Ctrl+Shift+Z, or Undo/Redo buttons)
   - Per-cell dirty indicator, dark Bottom App Bar, and optimistic JSON batch save with CSRF header */
(function () {
  'use strict';

  if (window.__hydrogenBound_gradebookGrid) {
    if (typeof window.__hydrogenInit_gradebookGrid === 'function') {
      window.__hydrogenInit_gradebookGrid();
    }
    return;
  }
  window.__hydrogenBound_gradebookGrid = true;

  var MAX_HISTORY = 50;
  var MAX_INPUT_CHARS = 32;
  var gbAppBar = null;
  var barTitleEl = null;
  var barSubEl = null;
  var barSaveBtn = null;
  var barUndoBtn = null;
  var barRedoBtn = null;
  var barFillBtn = null;
  var barDiscardBtn = null;
  var activeController = null;

  function makeIcon(iconName) {
    var ic = document.createElement('span');
    ic.className = 'icon';
    ic.setAttribute('data-icon', iconName);
    ic.setAttribute('aria-hidden', 'true');
    return ic;
  }

  function buildAppBarCommand(iconName, label, onClick) {
    var btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'app-bar__command';
    var ring = document.createElement('span');
    ring.className = 'app-bar__ring';
    ring.appendChild(makeIcon(iconName));
    var text = document.createElement('span');
    text.className = 'app-bar__label';
    text.textContent = label;
    btn.appendChild(ring);
    btn.appendChild(text);
    btn.addEventListener('click', onClick);
    return btn;
  }

  function ensureGbAppBar() {
    if (gbAppBar && document.body.contains(gbAppBar)) {
      return gbAppBar;
    }
    gbAppBar = document.createElement('div');
    gbAppBar.className = 'app-bar';
    gbAppBar.setAttribute('role', 'region');
    gbAppBar.setAttribute('aria-label', 'Gradebook edit actions');
    gbAppBar.setAttribute('data-gb-app-bar', '');
    gbAppBar.hidden = true;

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

    barSaveBtn = buildAppBarCommand('save', 'Save', function () {
      if (activeController) { activeController.save(); }
    });
    barUndoBtn = buildAppBarCommand('undo', 'Undo', function () {
      if (activeController) { activeController.undo(); }
    });
    barRedoBtn = buildAppBarCommand('sync', 'Redo', function () {
      if (activeController) { activeController.redo(); }
    });
    barFillBtn = buildAppBarCommand('arrow_downward', 'Fill down', function () {
      if (activeController) { activeController.fillDown(); }
    });
    barDiscardBtn = buildAppBarCommand('close', 'Discard', function () {
      if (activeController) { activeController.discard(); }
    });

    cmds.appendChild(barSaveBtn);
    cmds.appendChild(barUndoBtn);
    cmds.appendChild(barRedoBtn);
    cmds.appendChild(barFillBtn);
    cmds.appendChild(barDiscardBtn);

    gbAppBar.appendChild(left);
    gbAppBar.appendChild(cmds);
    document.body.appendChild(gbAppBar);
    return gbAppBar;
  }

  function hideGbAppBar() {
    if (gbAppBar) {
      gbAppBar.classList.remove('is-open');
      gbAppBar.hidden = true;
    }
    if (document.body) {
      document.body.classList.remove('app-bar-up');
    }
  }

  function showSavedToast(message) {
    if (!message || !document.body) { return; }
    var stack = document.querySelector('[data-orbit-toast-stack]');
    if (!stack) {
      stack = document.createElement('div');
      stack.className = 'orbit-toast-stack';
      stack.setAttribute('data-orbit-toast-stack', '');
      stack.setAttribute('aria-live', 'polite');
      document.body.appendChild(stack);
    }
    var toast = document.createElement('div');
    toast.className = 'orbit-toast';
    toast.setAttribute('role', 'status');
    var icon = document.createElement('span');
    icon.className = 'icon orbit-toast__icon';
    icon.setAttribute('data-icon', 'check');
    icon.setAttribute('aria-hidden', 'true');
    var body = document.createElement('span');
    body.className = 'orbit-toast__text';
    body.textContent = message;
    var closeBtn = document.createElement('button');
    closeBtn.type = 'button';
    closeBtn.className = 'orbit-toast__close';
    closeBtn.setAttribute('aria-label', 'Dismiss notification');
    closeBtn.appendChild(makeIcon('close'));
    function dismiss() {
      toast.classList.add('is-leaving');
      setTimeout(function () { if (toast.parentNode) { toast.parentNode.removeChild(toast); } }, 220);
    }
    closeBtn.addEventListener('click', dismiss);
    toast.appendChild(icon);
    toast.appendChild(body);
    toast.appendChild(closeBtn);
    stack.appendChild(toast);
    setTimeout(dismiss, 4500);
  }

  function submitSelectForm(select) {
    var form = select && select.form ? select.form : (select && select.closest ? select.closest('form') : null);
    if (!form) {
      return;
    }
    if (typeof form.requestSubmit === 'function') {
      form.requestSubmit();
    } else {
      form.submit();
    }
  }

  /* ---- Reusable Side-Anchored Quick-Mark Popover (100% pure CSS class positioning) ---- */

  var quickPopEl = null;
  var quickPopPtsEl = null;
  var quickPopMaxEl = null;
  var quickPopTd = null;
  var quickPopInput = null;
  var quickPopController = null;

  function buildQuickPopButton(action, label, extraClass, iconName, isFullCredit) {
    var btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'gb-cell-pop__btn' + (extraClass ? ' ' + extraClass : '');
    btn.setAttribute('role', 'menuitem');
    btn.setAttribute('data-gb-pop-action', action);
    if (iconName) {
      btn.appendChild(makeIcon(iconName));
    }
    var txt = document.createElement('span');
    if (isFullCredit) {
      txt.appendChild(document.createTextNode('Full Credit ('));
      quickPopMaxEl = document.createElement('span');
      quickPopMaxEl.textContent = '10';
      txt.appendChild(quickPopMaxEl);
      txt.appendChild(document.createTextNode(')'));
    } else {
      txt.textContent = label;
    }
    btn.appendChild(txt);
    return btn;
  }

  function ensureQuickPop() {
    if (quickPopEl) {
      return quickPopEl;
    }
    quickPopEl = document.createElement('div');
    quickPopEl.className = 'gb-cell-pop';
    quickPopEl.setAttribute('role', 'menu');
    quickPopEl.setAttribute('aria-label', 'Quick mark options');
    quickPopEl.setAttribute('data-gb-quick-pop', '');

    var head = document.createElement('div');
    head.className = 'gb-cell-pop__head';
    var titleSpan = document.createElement('span');
    titleSpan.textContent = 'Quick Mark';
    quickPopPtsEl = document.createElement('span');
    quickPopPtsEl.className = 'b3c-num';
    head.appendChild(titleSpan);
    head.appendChild(quickPopPtsEl);

    var grid = document.createElement('div');
    grid.className = 'gb-cell-pop__grid';
    grid.appendChild(buildQuickPopButton('full', '', 'gb-cell-pop__btn--ok gb-cell-pop__btn--full', 'check', true));
    grid.appendChild(buildQuickPopButton('X', 'X Excused', 'gb-cell-pop__btn--muted', null, false));
    grid.appendChild(buildQuickPopButton('M', 'M Missing', 'gb-cell-pop__btn--bad', null, false));
    grid.appendChild(buildQuickPopButton('L', 'L Late', 'gb-cell-pop__btn--warn', null, false));
    grid.appendChild(buildQuickPopButton('I', 'I Incomp.', '', null, false));
    grid.appendChild(buildQuickPopButton('clear', 'Clear', 'gb-cell-pop__btn--full', 'close', false));

    quickPopEl.appendChild(head);
    quickPopEl.appendChild(grid);

    quickPopEl.addEventListener('mousedown', function (event) {
      if (event.target && event.target.closest && event.target.closest('[data-gb-pop-action]')) {
        event.preventDefault();
      }
    });

    quickPopEl.addEventListener('click', function (event) {
      var btn = event.target && event.target.closest ? event.target.closest('[data-gb-pop-action]') : null;
      if (!btn || !quickPopInput || !quickPopController) {
        return;
      }
      var action = btn.getAttribute('data-gb-pop-action');
      quickPopController.applyQuickMark(quickPopInput, action);
    });

    return quickPopEl;
  }

  function closeQuickPop() {
    if (quickPopTd) {
      quickPopTd.classList.remove('gb-cell--pop-active');
      quickPopTd = null;
    }
    if (quickPopEl && quickPopEl.parentNode) {
      quickPopEl.parentNode.removeChild(quickPopEl);
    }
    quickPopInput = null;
    quickPopController = null;
  }

  function hasVisibleNextSiblingCell(td) {
    var next = td ? td.nextElementSibling : null;
    while (next) {
      if (!next.classList.contains('is-col-filtered')) {
        return true;
      }
      next = next.nextElementSibling;
    }
    return false;
  }

  function openQuickPop(input, controller) {
    if (!input || input.disabled) {
      closeQuickPop();
      return;
    }
    var td = input.closest ? input.closest('[data-gb-cell]') : null;
    if (!td) {
      closeQuickPop();
      return;
    }
    var pop = ensureQuickPop();
    if (quickPopTd && quickPopTd !== td) {
      quickPopTd.classList.remove('gb-cell--pop-active');
    }
    quickPopTd = td;
    quickPopInput = input;
    quickPopController = controller;

    var pts = td.getAttribute('data-points-possible') || input.getAttribute('data-points-possible') || '';
    if (quickPopPtsEl) {
      quickPopPtsEl.textContent = pts ? (pts + ' pts') : '';
    }
    if (quickPopMaxEl) {
      quickPopMaxEl.textContent = pts || '100';
    }

    td.classList.add('gb-cell--pop-active');
    if (pop.parentNode !== td) {
      td.appendChild(pop);
    }

    var rect = td.getBoundingClientRect();
    var wrap = controller && controller.form ? controller.form.querySelector('[data-gb-grid-wrap]') : null;
    var wrapRect = wrap ? wrap.getBoundingClientRect() : null;
    var rightLimit = wrapRect ? Math.min(window.innerWidth, wrapRect.right) : window.innerWidth;
    var flipLeft = (rect.right + 190 > rightLimit) || !hasVisibleNextSiblingCell(td);
    pop.classList.toggle('gb-cell-pop--flip-left', flipLeft);

    var bottomLimit = wrapRect ? Math.min(window.innerHeight, wrapRect.bottom) : window.innerHeight;
    var flipUp = (rect.top + 175 > bottomLimit) && (rect.top > 180);
    pop.classList.toggle('gb-cell-pop--flip-up', flipUp);
  }

  function closeAllMenus(exceptDetails) {
    var openMenus = document.querySelectorAll('.gb-menu-wrap[open], .gb-col-menu[open]');
    Array.prototype.forEach.call(openMenus, function (det) {
      if (det !== exceptDetails) {
        det.open = false;
      }
    });
  }

  var DRAWER_FOCUSABLE_SELECTOR =
    'a[href], button:not([disabled]), input:not([disabled]):not([type="hidden"]), ' +
    'select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])';
  var drawerPreviouslyFocused = null;
  var drawerInertNodes = [];

  function getDrawerFocusable(drawer) {
    if (!drawer) {
      return [];
    }
    return Array.prototype.slice.call(drawer.querySelectorAll(DRAWER_FOCUSABLE_SELECTOR)).filter(function (el) {
      return !el.hidden && el.offsetParent !== null && !el.closest('[hidden]');
    });
  }

  function setBackgroundInertForDrawer(drawer, makeInert) {
    if (!makeInert) {
      drawerInertNodes.forEach(function (node) {
        if (node) {
          node.inert = false;
        }
      });
      drawerInertNodes = [];
      return;
    }
    setBackgroundInertForDrawer(drawer, false);
    if (!drawer || !document.body) {
      return;
    }
    var cur = drawer;
    while (cur && cur !== document.body && cur.parentElement) {
      var parent = cur.parentElement;
      var child = parent.firstElementChild;
      while (child) {
        if (child !== cur && !child.hasAttribute('data-gb-drawer-backdrop')
            && child.tagName !== 'SCRIPT' && child.tagName !== 'STYLE'
            && !child.inert) {
          child.inert = true;
          drawerInertNodes.push(child);
        }
        child = child.nextElementSibling;
      }
      cur = parent;
    }
  }

  function closeNewAssignmentDrawer(restoreFocus) {
    var drawer = document.querySelector('[data-gb-new-drawer]');
    var backdrop = document.querySelector('[data-gb-drawer-backdrop]');
    if (!drawer || !drawer.classList.contains('is-open')) {
      setBackgroundInertForDrawer(null, false);
      return false;
    }
    drawer.classList.remove('is-open');
    drawer.hidden = true;
    if (backdrop) {
      backdrop.classList.remove('is-open');
      backdrop.hidden = true;
    }
    setBackgroundInertForDrawer(drawer, false);
    var returnTarget = drawerPreviouslyFocused;
    drawerPreviouslyFocused = null;
    if (restoreFocus) {
      if (returnTarget && returnTarget.isConnected && typeof returnTarget.focus === 'function') {
        returnTarget.focus();
      } else {
        var trigger = document.querySelector('[data-gb-open-drawer]');
        if (trigger && typeof trigger.focus === 'function') {
          trigger.focus();
        }
      }
    }
    return true;
  }

  function openNewAssignmentDrawer() {
    var drawer = document.querySelector('[data-gb-new-drawer]');
    var backdrop = document.querySelector('[data-gb-drawer-backdrop]');
    if (!drawer) {
      return;
    }
    drawerPreviouslyFocused = document.activeElement;
    closeQuickPop();
    closeAllMenus(null);
    drawer.hidden = false;
    drawer.classList.add('is-open');
    if (backdrop) {
      backdrop.hidden = false;
      backdrop.classList.add('is-open');
    }
    setBackgroundInertForDrawer(drawer, true);
    var firstField = drawer.querySelector('#asgn-title, input:not([type="hidden"]):not([disabled])');
    var focusables = getDrawerFocusable(drawer);
    var initialTarget = firstField || (focusables.length > 0 ? focusables[0] : drawer);
    if (initialTarget && typeof initialTarget.focus === 'function') {
      initialTarget.focus();
    }
  }

  function initGradebookPage() {
    var page = document.querySelector('[data-gradebook-page]');
    if (!page || page.getAttribute('data-gb-page-bound') === '1') {
      return;
    }
    page.setAttribute('data-gb-page-bound', '1');

    /* Period auto-submit (hides no-JS Load button when JS is active) */
    var periodSelect = page.querySelector('[data-gb-period-select]');
    var periodSubmit = page.querySelector('[data-gb-period-submit]');
    if (periodSelect) {
      if (periodSubmit) {
        periodSubmit.hidden = true;
      }
      periodSelect.addEventListener('change', function () {
        submitSelectForm(periodSelect);
      });
    }

    /* Legacy section switcher auto-submit */
    var sectionSelect = page.querySelector('[data-gb-section-select]');
    var sectionSubmit = page.querySelector('[data-gb-section-submit]');
    if (sectionSelect) {
      if (sectionSubmit) {
        sectionSubmit.hidden = true;
      }
      sectionSelect.addEventListener('change', function () {
        submitSelectForm(sectionSelect);
      });
    }

    /* Slide-over New Assignment drawer */
    var openDrawerBtn = page.querySelector('[data-gb-open-drawer]');
    if (openDrawerBtn) {
      openDrawerBtn.addEventListener('click', openNewAssignmentDrawer);
    }
    var backdrop = page.querySelector('[data-gb-drawer-backdrop]');
    if (backdrop) {
      backdrop.addEventListener('click', function () {
        closeNewAssignmentDrawer(true);
      });
    }
    var closeBtns = page.querySelectorAll('[data-gb-close-drawer]');
    Array.prototype.forEach.call(closeBtns, function (btn) {
      btn.addEventListener('click', function () {
        closeNewAssignmentDrawer(true);
      });
    });

    /* Instant client-side Category filter */
    var catFilter = page.querySelector('[data-gb-cat-filter]');
    if (catFilter) {
      catFilter.addEventListener('change', function () {
        var selected = catFilter.value || 'all';
        var colNodes = page.querySelectorAll('th[data-category-id], td[data-category-id]');
        Array.prototype.forEach.call(colNodes, function (el) {
          var match = selected === 'all' || el.getAttribute('data-category-id') === selected;
          el.classList.toggle('is-col-filtered', !match);
        });
        if (quickPopTd && quickPopTd.classList.contains('is-col-filtered')) {
          closeQuickPop();
        }
      });
    }

    /* Instant client-side Student filter (reads rendered name/ID text; zero extra PII attributes) */
    var stuFilter = page.querySelector('[data-gb-stu-filter]');
    var filterEmpty = page.querySelector('[data-gb-filter-empty]');
    if (stuFilter) {
      stuFilter.addEventListener('input', function () {
        var q = (stuFilter.value || '').trim().toLowerCase();
        var rows = page.querySelectorAll('tr[data-gb-student-row]');
        var visibleCount = 0;
        Array.prototype.forEach.call(rows, function (row) {
          var nameEl = row.querySelector('.gb-student-name');
          var metaEl = row.querySelector('.gb-student-meta');
          var hay = ((nameEl ? nameEl.textContent : '') + ' ' + (metaEl ? metaEl.textContent : '')).toLowerCase();
          var hidden = q !== '' && hay.indexOf(q) === -1;
          row.classList.toggle('is-row-filtered', hidden);
          if (!hidden) {
            visibleCount += 1;
          }
        });
        if (filterEmpty) {
          filterEmpty.hidden = !(rows.length > 0 && visibleCount === 0);
        }
        if (quickPopTd) {
          var activeRow = quickPopTd.closest ? quickPopTd.closest('tr') : null;
          if (activeRow && activeRow.classList.contains('is-row-filtered')) {
            closeQuickPop();
          }
        }
      });
    }

    /* Keep only one dropdown menu open at a time */
    page.addEventListener('toggle', function (event) {
      var det = event.target;
      if (det && det.open && (det.classList.contains('gb-menu-wrap') || det.classList.contains('gb-col-menu'))) {
        closeAllMenus(det);
      }
    }, true);
  }

  function initGradebookForm(form) {
    if (!form || form.getAttribute('data-gb-grid-bound') === '1') {
      return;
    }
    form.setAttribute('data-gb-grid-bound', '1');
    var inlineToolbar = form.querySelector('.gb-toolbar');
    if (inlineToolbar) {
      inlineToolbar.hidden = true;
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

    function isInputVisible(input) {
      if (!input || input.disabled) {
        return false;
      }
      var td = input.closest ? input.closest('[data-gb-cell]') : null;
      if (td && td.classList.contains('is-col-filtered')) {
        return false;
      }
      var tr = input.closest ? input.closest('tr') : null;
      if (tr && tr.classList.contains('is-row-filtered')) {
        return false;
      }
      return true;
    }

    function findNextVisibleInput(startRow, startCol, dRow, dCol) {
      var r = startRow + dRow;
      var c = startCol + dCol;
      while (r >= 0 && c >= 0) {
        var candidate = findInput(r, c);
        if (!candidate) {
          return null;
        }
        if (isInputVisible(candidate)) {
          return candidate;
        }
        r += dRow;
        c += dCol;
      }
      return null;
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

    function discardChanges() {
      var changed = dirtyInputs();
      if (changed.length === 0) {
        undoStack.length = 0;
        redoStack.length = 0;
        updateToolbarState();
        return;
      }
      changed.forEach(function (input) {
        var orig = baseline[cellKey(input)] || '';
        input.value = orig;
        input.setAttribute('data-prev-value', orig);
        syncCellClasses(input);
      });
      undoStack.length = 0;
      redoStack.length = 0;
      showError('');
      updateToolbarState();
      showSavedToast('Discarded unsaved gradebook changes.');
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

      var shouldShowBar = form.isConnected && (dirty.length > 0 || inFlight);
      if (!shouldShowBar) {
        if (activeController && activeController.form === form) {
          hideGbAppBar();
        }
        return;
      }
      ensureGbAppBar();
      activeController = controllerApi;
      if (barTitleEl) {
        barTitleEl.textContent = inFlight ? 'Saving gradebook...' : 'Unsaved gradebook edits';
      }
      if (barSubEl) {
        var countText = dirty.length === 1 ? '1 unsaved cell' : dirty.length + ' unsaved cells';
        barSubEl.textContent = inFlight
          ? 'Updating student grades and term calculations'
          : countText + ' · Ctrl+S to save · Esc to discard';
      }
      if (barSaveBtn) { barSaveBtn.disabled = inFlight || dirty.length === 0; }
      if (barUndoBtn) { barUndoBtn.disabled = inFlight || undoStack.length === 0; }
      if (barRedoBtn) { barRedoBtn.disabled = inFlight || redoStack.length === 0; }
      if (barFillBtn) { barFillBtn.disabled = inFlight || !lastFocused; }
      if (barDiscardBtn) { barDiscardBtn.disabled = inFlight; }
      gbAppBar.hidden = false;
      gbAppBar.classList.add('is-open');
      if (document.body) {
        document.body.classList.add('app-bar-up');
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
      if (lastInput && isInputVisible(lastInput)) {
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

    function applyQuickMark(input, action) {
      if (!input || input.disabled) {
        return;
      }
      var td = input.closest ? input.closest('[data-gb-cell]') : null;
      var pts = (td && td.getAttribute('data-points-possible')) || input.getAttribute('data-points-possible') || '';
      var cur = (input.value || '').trim();
      var prev = input.getAttribute('data-prev-value');
      if (prev === null) {
        prev = input.value;
      }
      var nextVal = cur;
      if (action === 'full') {
        nextVal = pts || '100';
      } else if (action === 'clear') {
        nextVal = '';
      } else if (action === 'L') {
        nextVal = cur && /^\d+(?:\.\d+)?%?$/.test(cur) ? (cur + 'L') : 'L';
      } else {
        nextVal = action;
      }

      var row = parseInt(input.getAttribute('data-row'), 10);
      var col = parseInt(input.getAttribute('data-col'), 10);
      if (prev !== nextVal) {
        input.value = nextVal;
        input.setAttribute('data-prev-value', nextVal);
        syncCellClasses(input);
        if (!isNaN(row) && !isNaN(col)) {
          pushHistory([{ row: row, col: col, before: prev, after: nextVal }]);
        } else {
          updateToolbarState();
        }
      }

      if (!isNaN(row) && !isNaN(col)) {
        var below = findNextVisibleInput(row, col, 1, 0);
        if (below) {
          focusCell(below);
        }
      }
    }

    function fillColumnAction(assignmentId, fillValue, clearAll) {
      if (!assignmentId) {
        return 0;
      }
      var targets = Array.prototype.slice.call(
        form.querySelectorAll('[data-gb-cell-input][data-assignment-id="' + assignmentId + '"]')
      );
      var changes = [];
      targets.forEach(function (input) {
        if (!isInputVisible(input)) {
          return;
        }
        var cur = input.value;
        var shouldUpdate = clearAll ? cur.trim() !== '' : cur.trim() === '';
        if (!shouldUpdate || cur === fillValue) {
          return;
        }
        var r = parseInt(input.getAttribute('data-row'), 10);
        var c = parseInt(input.getAttribute('data-col'), 10);
        if (!isNaN(r) && !isNaN(c)) {
          changes.push({ row: r, col: c, before: cur, after: fillValue });
        }
        input.value = fillValue;
        input.setAttribute('data-prev-value', fillValue);
        syncCellClasses(input);
      });
      if (changes.length > 0) {
        pushHistory(changes);
      }
      return changes.length;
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
        if (!isInputVisible(target) || target.value === fillValue) {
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
          undoStack.length = 0;
          redoStack.length = 0;
          inFlight = false;
          updateToolbarState();
          showSavedToast('Saved ' + (result.data.savedCount || 0) + ' score' + ((result.data.savedCount || 0) === 1 ? '.' : 's.'));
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
          updateToolbarState();
        });
    }

    var controllerApi = {
      form: form,
      save: saveOptimistically,
      undo: undo,
      redo: redo,
      fillDown: function () { fillDownFrom(lastFocused || allInputs()[0]); },
      discard: discardChanges,
      applyQuickMark: applyQuickMark
    };

    /* ---- Initial baseline snapshot ---- */
    allInputs().forEach(function (input) {
      baseline[cellKey(input)] = input.value;
      input.setAttribute('data-prev-value', input.value);
      syncCellClasses(input);
    });
    updateToolbarState();

    /* ---- Focus tracking & auto-opening Side Quick-Mark popover ---- */
    form.addEventListener('focusin', function (event) {
      var input = event.target.closest ? event.target.closest('[data-gb-cell-input]') : null;
      if (input) {
        lastFocused = input;
        openQuickPop(input, controllerApi);
      }
    });

    /* ---- Per-column header quick actions & re-open Quick-Mark on empty cell click ---- */
    form.addEventListener('click', function (event) {
      var cellInput = event.target && event.target.closest ? event.target.closest('[data-gb-cell-input]') : null;
      if (cellInput && !cellInput.disabled && !quickPopTd && (cellInput.value || '').trim() === '') {
        openQuickPop(cellInput, controllerApi);
      }
      var fillBtn = event.target && event.target.closest ? event.target.closest('[data-gb-col-fill]') : null;
      if (!fillBtn) {
        return;
      }
      var targetId = fillBtn.getAttribute('data-gb-col-target');
      var fillVal = fillBtn.getAttribute('data-gb-col-fill') || '';
      var clearAll = fillBtn.getAttribute('data-gb-col-clear') === 'all';
      var count = fillColumnAction(targetId, fillVal, clearAll);
      var details = fillBtn.closest ? fillBtn.closest('details') : null;
      if (details) {
        details.open = false;
      }
      if (count > 0) {
        if (clearAll) {
          showSavedToast('Cleared ' + count + ' cell' + (count === 1 ? '' : 's') + ' (unsaved).');
        } else {
          showSavedToast('Filled ' + count + ' empty cell' + (count === 1 ? '' : 's') + ' with "' + fillVal + '" (unsaved).');
        }
      } else {
        showSavedToast(clearAll ? 'Column is already clear.' : 'No empty cells to fill in this column.');
      }
    });

    /* ---- Live shorthand classification + dirty tracking ---- */
    form.addEventListener('input', function (event) {
      var input = event.target.closest ? event.target.closest('[data-gb-cell-input]') : null;
      if (!input) {
        return;
      }
      if (quickPopInput === input && /^[0-9.]/.test((input.value || '').trim())) {
        closeQuickPop();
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

      if (!mod && !event.altKey) {
        if (event.key === '.' || (event.key && event.key.length === 1 && event.key >= '0' && event.key <= '9')) {
          closeQuickPop();
        } else if (event.key === ' ' && (input.value || '').trim() === '') {
          event.preventDefault();
          openQuickPop(input, controllerApi);
          return;
        }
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
        focusCell(findNextVisibleInput(row, col, event.shiftKey ? -1 : 1, 0));
        return;
      }
      if (event.key === 'ArrowDown') {
        event.preventDefault();
        focusCell(findNextVisibleInput(row, col, 1, 0));
        return;
      }
      if (event.key === 'ArrowUp') {
        event.preventDefault();
        focusCell(findNextVisibleInput(row, col, -1, 0));
        return;
      }
      if (event.key === 'Tab') {
        var target = findNextVisibleInput(row, col, 0, event.shiftKey ? -1 : 1);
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
          var right = findNextVisibleInput(row, col, 0, 1);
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
          var left = findNextVisibleInput(row, col, 0, -1);
          if (left) {
            event.preventDefault();
            focusCell(left);
          }
        }
      }
    });

    /* ---- Hidden no-JS fallback toolbar buttons ---- */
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
  }

  function initAllForms() {
    setBackgroundInertForDrawer(null, false);
    if (quickPopTd && !quickPopTd.isConnected) {
      closeQuickPop();
    }
    initGradebookPage();
    var forms = document.querySelectorAll('[data-gb-grid-form]');
    if (forms.length === 0) {
      closeQuickPop();
      activeController = null;
      hideGbAppBar();
      return;
    }
    Array.prototype.forEach.call(forms, initGradebookForm);
  }

  /* Close popover / dropdown menus on outside click */
  document.addEventListener('mousedown', function (event) {
    var target = event.target;
    if (quickPopTd && (!target || !target.closest || (!target.closest('[data-gb-quick-pop]') && !target.closest('[data-gb-cell-input]')))) {
      closeQuickPop();
    }
    if (!target || !target.closest || (!target.closest('.gb-menu-wrap') && !target.closest('.gb-col-menu'))) {
      closeAllMenus(null);
    }
  });

  /* Global keyboard shortcuts: Tab focus trap inside modal drawer; Escape closes drawer -> menus -> quick-mark popover -> discards unsaved edits */
  document.addEventListener('keydown', function (event) {
    if (event.key === 'Tab') {
      var openDrawer = document.querySelector('[data-gb-new-drawer].is-open');
      if (openDrawer) {
        var focusables = getDrawerFocusable(openDrawer);
        if (focusables.length === 0) {
          event.preventDefault();
          openDrawer.focus();
          return;
        }
        var first = focusables[0];
        var last = focusables[focusables.length - 1];
        if (event.shiftKey) {
          if (document.activeElement === first || !openDrawer.contains(document.activeElement)) {
            event.preventDefault();
            last.focus();
          }
        } else if (document.activeElement === last || !openDrawer.contains(document.activeElement)) {
          event.preventDefault();
          first.focus();
        }
      }
      return;
    }
    if (event.key !== 'Escape') {
      return;
    }
    if (closeNewAssignmentDrawer(true)) {
      event.preventDefault();
      return;
    }
    var openMenu = document.querySelector('.gb-menu-wrap[open], .gb-col-menu[open]');
    if (openMenu) {
      event.preventDefault();
      closeAllMenus(null);
      return;
    }
    if (quickPopTd) {
      event.preventDefault();
      closeQuickPop();
      return;
    }
    if (activeController && activeController.form && activeController.form.isConnected
        && gbAppBar && gbAppBar.classList.contains('is-open')) {
      event.preventDefault();
      activeController.discard();
    }
  });

  window.__hydrogenInit_gradebookGrid = initAllForms;
  document.addEventListener('hydrogen:load', initAllForms);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initAllForms);
  } else {
    initAllForms();
  }
})();
