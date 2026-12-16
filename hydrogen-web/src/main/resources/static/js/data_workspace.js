/* Hydrogen SIS Data Workspace workbench: pure vanilla JS, zero external dependencies, CSP-nonce safe
   (no inline handlers). Handles catalog pane toggle, Views/Saved tabs, live catalog filtering,
   click-to-insert view/column names at cursor, sample query loading, save-panel SQL sync, and
   Ctrl+Enter / Cmd+Enter query submission. */
(function () {
  'use strict';

  if (window.__hydrogenBound_dataWorkspace) {
    if (typeof window.__hydrogenInit_dataWorkspace === 'function') {
      window.__hydrogenInit_dataWorkspace();
    }
    return;
  }
  window.__hydrogenBound_dataWorkspace = true;

  var STORAGE_HIDDEN = 'hydrogen.dataWorkspace.catalogHidden';
  var STORAGE_TAB = 'hydrogen.dataWorkspace.catalogTab';

  function readStorage(key) {
    try {
      return window.localStorage.getItem(key);
    } catch (_err) {
      return null;
    }
  }

  function writeStorage(key, value) {
    try {
      window.localStorage.setItem(key, value);
    } catch (_err) {
      // Ignore storage errors in restricted browsing contexts.
    }
  }

  function insertTextAtCursor(textarea, text) {
    var start = typeof textarea.selectionStart === 'number' ? textarea.selectionStart : textarea.value.length;
    var end = typeof textarea.selectionEnd === 'number' ? textarea.selectionEnd : start;
    if (typeof textarea.setRangeText === 'function') {
      textarea.setRangeText(text, start, end, 'end');
    } else {
      textarea.value = textarea.value.slice(0, start) + text + textarea.value.slice(end);
      var pos = start + text.length;
      textarea.selectionStart = pos;
      textarea.selectionEnd = pos;
    }
    textarea.focus();
    textarea.dispatchEvent(new Event('input', { bubbles: true }));
  }

  function initWorkspace(root) {
    if (!root || root.dataset.workspaceInitialized === 'true' || root.getAttribute('data-workspace-bound') === '1') {
      return;
    }
    root.dataset.workspaceInitialized = 'true';
    root.setAttribute('data-workspace-bound', '1');

    var toggleCatalogBtn = root.querySelector('[data-catalog-toggle]');
    var tabButtons = Array.prototype.slice.call(root.querySelectorAll('[data-catalog-tab]'));
    var tabPanels = Array.prototype.slice.call(root.querySelectorAll('[data-catalog-panel]'));
    var filterInput = root.querySelector('[data-catalog-filter]');
    var catalogGroups = Array.prototype.slice.call(root.querySelectorAll('[data-catalog-group]'));
    var catalogEmpty = root.querySelector('[data-catalog-empty]');

    var saveToggleBtn = root.querySelector('[data-save-toggle]');
    var saveCancelBtn = root.querySelector('[data-save-cancel]');
    var savePanel = root.querySelector('[data-save-panel]');
    var queryForm = root.querySelector('[data-query-form]');
    var sqlEditor = root.querySelector('[data-sql-editor]');
    var savedQueryIdInput = document.getElementById('sis-saved-query-id');

    /* 1. Toggle catalog pane (persisted in localStorage) */
    function setCatalogHidden(hidden) {
      root.classList.toggle('sis-workspace--catalog-hidden', hidden);
      if (toggleCatalogBtn) {
        var label = toggleCatalogBtn.querySelector('.app-button__label');
        if (label) {
          label.textContent = hidden ? 'Show catalog' : 'Hide catalog';
        }
        toggleCatalogBtn.setAttribute('aria-expanded', hidden ? 'false' : 'true');
      }
      writeStorage(STORAGE_HIDDEN, hidden ? '1' : '0');
    }

    if (readStorage(STORAGE_HIDDEN) === '1') {
      setCatalogHidden(true);
    }

    if (toggleCatalogBtn) {
      toggleCatalogBtn.addEventListener('click', function () {
        setCatalogHidden(!root.classList.contains('sis-workspace--catalog-hidden'));
      });
    }

    /* 2. Views / Saved catalog tabs */
    function setActiveTab(tabKey) {
      tabButtons.forEach(function (btn) {
        var active = btn.dataset.catalogTab === tabKey;
        btn.setAttribute('aria-selected', active ? 'true' : 'false');
        btn.tabIndex = active ? 0 : -1;
      });
      tabPanels.forEach(function (panel) {
        panel.hidden = panel.dataset.catalogPanel !== tabKey;
      });
      writeStorage(STORAGE_TAB, tabKey);
    }

    var savedTab = readStorage(STORAGE_TAB);
    if (savedTab === 'views' || savedTab === 'saved') {
      setActiveTab(savedTab);
    }

    tabButtons.forEach(function (btn, index) {
      btn.addEventListener('click', function () {
        setActiveTab(btn.dataset.catalogTab);
      });
      btn.addEventListener('keydown', function (event) {
        if (event.key !== 'ArrowLeft' && event.key !== 'ArrowRight') {
          return;
        }
        event.preventDefault();
        var nextIdx = event.key === 'ArrowRight'
          ? (index + 1) % tabButtons.length
          : (index - 1 + tabButtons.length) % tabButtons.length;
        var nextBtn = tabButtons[nextIdx];
        setActiveTab(nextBtn.dataset.catalogTab);
        nextBtn.focus();
      });
    });

    /* 3. Live filter over views and columns */
    function applyCatalogFilter() {
      if (!filterInput) {
        return;
      }
      var query = filterInput.value.trim().toLowerCase();
      var totalVisible = 0;

      catalogGroups.forEach(function (group) {
        var items = Array.prototype.slice.call(group.querySelectorAll('[data-catalog-relation]'));
        var groupVisible = 0;
        items.forEach(function (item) {
          var haystack = item.dataset.searchText || '';
          var match = !query || haystack.indexOf(query) !== -1;
          item.hidden = !match;
          if (match) {
            groupVisible += 1;
            totalVisible += 1;
          }
        });
        group.hidden = groupVisible === 0;
      });

      if (catalogEmpty) {
        catalogEmpty.hidden = totalVisible > 0;
      }
    }

    if (filterInput) {
      filterInput.addEventListener('input', applyCatalogFilter);
    }

    /* 4. Save panel toggle & live SQL sync */
    function syncSqlToSaveInputs() {
      if (!sqlEditor) {
        return;
      }
      Array.prototype.forEach.call(root.querySelectorAll('[data-sync-sql-input]'), function (input) {
        input.value = sqlEditor.value;
      });
    }

    function setSavePanelOpen(open) {
      if (!savePanel) {
        return;
      }
      savePanel.hidden = !open;
      if (saveToggleBtn) {
        saveToggleBtn.setAttribute('aria-expanded', open ? 'true' : 'false');
      }
      if (open) {
        syncSqlToSaveInputs();
        var titleInput = savePanel.querySelector('input[type="text"]');
        if (titleInput) {
          titleInput.focus();
        }
      }
    }

    if (saveToggleBtn && savePanel) {
      saveToggleBtn.addEventListener('click', function () {
        setSavePanelOpen(savePanel.hidden);
      });
    }

    if (saveCancelBtn && savePanel) {
      saveCancelBtn.addEventListener('click', function () {
        setSavePanelOpen(false);
        if (saveToggleBtn) {
          saveToggleBtn.focus();
        }
      });
    }

    Array.prototype.forEach.call(root.querySelectorAll('[data-saved-query-form]'), function (form) {
      form.addEventListener('submit', syncSqlToSaveInputs);
    });

    /* 5. Click view/column inserts identifier at cursor; Sample query loads starter SQL */
    root.addEventListener('click', function (event) {
      if (!sqlEditor) {
        return;
      }
      var insertBtn = event.target.closest ? event.target.closest('[data-insert-sql]') : null;
      if (insertBtn && root.contains(insertBtn)) {
        insertTextAtCursor(sqlEditor, insertBtn.getAttribute('data-insert-sql') || '');
        return;
      }
      var sampleBtn = event.target.closest ? event.target.closest('[data-sample-sql]') : null;
      if (sampleBtn && root.contains(sampleBtn)) {
        sqlEditor.value = sampleBtn.getAttribute('data-sample-sql') || '';
        if (savedQueryIdInput) {
          savedQueryIdInput.value = '';
        }
        sqlEditor.focus();
        sqlEditor.dispatchEvent(new Event('input', { bubbles: true }));
      }
    });

    /* 6. SQL editor keyboard shortcuts (Ctrl+Enter / Cmd+Enter runs query; Tab indents 2 spaces) */
    if (sqlEditor) {
      sqlEditor.addEventListener('input', syncSqlToSaveInputs);
      sqlEditor.addEventListener('keydown', function (event) {
        if ((event.ctrlKey || event.metaKey) && event.key === 'Enter') {
          event.preventDefault();
          if (queryForm) {
            if (typeof queryForm.requestSubmit === 'function') {
              queryForm.requestSubmit();
            } else {
              queryForm.submit();
            }
          }
          return;
        }
        if (event.key === 'Tab' && !event.shiftKey && !event.ctrlKey && !event.metaKey && !event.altKey) {
          event.preventDefault();
          insertTextAtCursor(sqlEditor, '  ');
        }
      });
    }
  }

  function initAll() {
    Array.prototype.forEach.call(document.querySelectorAll('[data-workspace]'), initWorkspace);
  }

  window.__hydrogenInit_dataWorkspace = initAll;
  document.addEventListener('hydrogen:load', initAll);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initAll);
  } else {
    initAll();
  }
})();
