/* Year-End Rollover Orbit Bottom App Bar controller.
   Strict CSP hygiene: zero inline style mutations (classes, hidden, aria-*, and data-* only).
   Idempotent across hydrogen:load soft navigations. */
(function () {
  'use strict';

  if (window.__hydrogenBound_registrarRollover) {
    if (typeof window.__hydrogenInit_registrarRollover === 'function') {
      window.__hydrogenInit_registrarRollover();
    }
    return;
  }
  window.__hydrogenBound_registrarRollover = true;

  var activeApi = null;

  function clearBodyBarState() {
    if (document.body) {
      document.body.classList.remove('app-bar-up');
    }
  }

  function initRolloverForm(form) {
    if (!form || form.getAttribute('data-rollover-bound') === '1') {
      return;
    }
    form.setAttribute('data-rollover-bound', '1');

    var appBar = document.querySelector('[data-rollover-app-bar]');
    var countEl = appBar ? appBar.querySelector('[data-rollover-dirty-count]') : null;
    var saveBtn = appBar ? appBar.querySelector('[data-rollover-save]') : null;
    var discardBtn = appBar ? appBar.querySelector('[data-rollover-discard]') : null;
    var fallbackBar = form.querySelector('[data-rollover-fallback-bar]');

    if (fallbackBar) {
      fallbackBar.hidden = true;
    }

    var inputs = Array.prototype.slice.call(form.querySelectorAll('[data-rollover-input]'));
    var baselines = inputs.map(function (input) {
      var orig = input.getAttribute('data-orig-value');
      return orig !== null ? orig : (input.value || '');
    });

    function computeDirtyRows() {
      var dirtyRowIds = {};
      var rowStatus = {};

      for (var i = 0; i < inputs.length; i += 1) {
        var input = inputs[i];
        var currentVal = (input.value || '').trim();
        var origVal = (baselines[i] || '').trim();
        var isChanged = currentVal !== origVal;
        var row = input.closest ? input.closest('tr[data-rollover-row]') : null;
        var rowId = row ? (row.getAttribute('data-rollover-row') || String(i)) : String(i);
        if (isChanged) {
          dirtyRowIds[rowId] = true;
          rowStatus[rowId] = true;
        } else if (!Object.prototype.hasOwnProperty.call(rowStatus, rowId)) {
          rowStatus[rowId] = false;
        }
      }

      var rows = form.querySelectorAll('tr[data-rollover-row]');
      Array.prototype.forEach.call(rows, function (row) {
        var rowId = row.getAttribute('data-rollover-row') || '';
        var dirty = Boolean(dirtyRowIds[rowId]);
        row.classList.toggle('rg-row--dirty', dirty);
        row.setAttribute('data-dirty', dirty ? 'true' : 'false');
      });

      return Object.keys(dirtyRowIds).length;
    }

    function syncAppBar() {
      var dirtyCount = computeDirtyRows();
      if (!appBar) {
        return dirtyCount;
      }
      if (dirtyCount > 0 && form.isConnected) {
        if (countEl) {
          countEl.textContent = dirtyCount === 1
            ? '1 unsaved rollover override'
            : dirtyCount + ' unsaved rollover overrides';
        }
        if (saveBtn) {
          saveBtn.disabled = false;
        }
        if (discardBtn) {
          discardBtn.disabled = false;
        }
        appBar.hidden = false;
        appBar.classList.add('is-visible');
        appBar.classList.add('is-open');
        if (document.body) {
          document.body.classList.add('app-bar-up');
        }
      } else {
        appBar.classList.remove('is-visible');
        appBar.classList.remove('is-open');
        appBar.hidden = true;
        clearBodyBarState();
      }
      return dirtyCount;
    }

    function saveOverrides() {
      if (!form.isConnected) {
        return;
      }
      if (computeDirtyRows() === 0) {
        return;
      }
      if (typeof form.requestSubmit === 'function') {
        form.requestSubmit();
      } else {
        form.submit();
      }
    }

    function discardOverrides() {
      for (var i = 0; i < inputs.length; i += 1) {
        inputs[i].value = baselines[i];
      }
      syncAppBar();
    }

    form.addEventListener('input', function (event) {
      if (event.target && event.target.hasAttribute && event.target.hasAttribute('data-rollover-input')) {
        syncAppBar();
      }
    });

    form.addEventListener('change', function (event) {
      if (event.target && event.target.hasAttribute && event.target.hasAttribute('data-rollover-input')) {
        syncAppBar();
      }
    });

    if (saveBtn) {
      saveBtn.addEventListener('click', function () {
        saveOverrides();
      });
    }

    if (discardBtn) {
      discardBtn.addEventListener('click', function () {
        discardOverrides();
      });
    }

    activeApi = {
      form: form,
      appBar: appBar,
      dirtyCount: computeDirtyRows,
      save: saveOverrides,
      discard: discardOverrides
    };

    syncAppBar();
  }

  function initAllRolloverForms() {
    var form = document.querySelector('[data-rollover-form][data-run-editable="true"]');
    if (!form) {
      activeApi = null;
      clearBodyBarState();
      var orphanBar = document.querySelector('[data-rollover-app-bar]');
      if (orphanBar) {
        orphanBar.classList.remove('is-visible');
        orphanBar.classList.remove('is-open');
        orphanBar.hidden = true;
      }
      return;
    }
    initRolloverForm(form);
  }

  document.addEventListener('keydown', function (event) {
    if (!activeApi || !activeApi.form || !activeApi.form.isConnected) {
      return;
    }
    if ((event.ctrlKey || event.metaKey) && (event.key === 's' || event.key === 'S')) {
      if (activeApi.dirtyCount() > 0) {
        event.preventDefault();
        activeApi.save();
      }
      return;
    }
    if (event.key === 'Escape' && activeApi.dirtyCount() > 0) {
      event.preventDefault();
      activeApi.discard();
    }
  });

  window.__hydrogenInit_registrarRollover = initAllRolloverForms;
  document.addEventListener('hydrogen:load', initAllRolloverForms);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initAllRolloverForms);
  } else {
    initAllRolloverForms();
  }
})();
