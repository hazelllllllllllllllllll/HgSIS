/* Hydrogen SIS Student Action Center & /students Contextual Selection Bar.
   Progressive enhancement: every form and link works natively without script.
   Strict CSP hygiene: DOM textContent, classes, and attributes only. */
(function () {
  'use strict';

  if (window.__hydrogenBound_studentActionCenter) {
    if (typeof window.__hydrogenInit_studentActionCenter === 'function') {
      window.__hydrogenInit_studentActionCenter();
    }
    return;
  }
  window.__hydrogenBound_studentActionCenter = true;

  var dirObserver = null;
  var observedTbody = null;

  function studentWord(count) {
    return count === 1 ? 'student' : 'students';
  }

  /* ---- 1. Student Action Center workspace (/students/action-center) ---- */

  function getCheckedStudentIds(workspace) {
    var ids = [];
    var boxes = workspace.querySelectorAll('[data-sac-student-checkbox]');
    for (var i = 0; i < boxes.length; i++) {
      if (boxes[i].checked && boxes[i].value) {
        ids.push(boxes[i].value);
      }
    }
    return ids;
  }

  function syncActionCenterSelection(workspace, baseline) {
    var ids = getCheckedStudentIds(workspace);
    var count = ids.length;

    var badge = workspace.querySelector('[data-sac-selected-badge]');
    if (badge) {
      badge.textContent = count + ' selected';
    }

    var headerCount = document.querySelector('[data-sac-header-count]');
    if (headerCount) {
      headerCount.textContent = String(count);
    }

    var targetSummary = workspace.querySelector('[data-sac-target-summary]');
    if (targetSummary) {
      targetSummary.textContent = count === 0
        ? 'No students selected yet.'
        : 'Ready to preview on ' + count + ' ' + studentWord(count) + '.';
    }

    var groupIdsInput = workspace.querySelector('[data-sac-group-ids]');
    if (groupIdsInput) {
      groupIdsInput.value = ids.join(',');
    }

    var groupHint = workspace.querySelector('[data-sac-group-selected-hint]');
    if (groupHint) {
      groupHint.textContent = count === 0
        ? 'Check students in the picker below, then save them here.'
        : 'Saves the ' + count + ' currently selected ' + studentWord(count) + '.';
    }

    checkPreviewStaleness(workspace, baseline);
  }

  function checkPreviewStaleness(workspace, baseline) {
    var staleNote = workspace.querySelector('[data-sac-stale-warning]');
    if (!staleNote || !baseline) {
      return;
    }
    var promptEl = workspace.querySelector('[data-sac-prompt]');
    var currentPrompt = promptEl ? promptEl.value.trim() : '';
    var currentIds = getCheckedStudentIds(workspace).join(',');
    var changed = currentIds !== baseline.ids || currentPrompt !== baseline.prompt;
    staleNote.hidden = !changed;
  }

  function applyStudentFilter(workspace) {
    var filterInput = workspace.querySelector('[data-sac-filter]');
    if (!filterInput) {
      return;
    }
    var needle = filterInput.value.trim().toLowerCase();
    var rows = workspace.querySelectorAll('[data-sac-student-row]');
    var visibleCount = 0;
    for (var i = 0; i < rows.length; i++) {
      var hay = (rows[i].getAttribute('data-sac-search') || '').toLowerCase();
      var show = needle.length === 0 || hay.indexOf(needle) !== -1;
      rows[i].hidden = !show;
      if (show) {
        visibleCount++;
      }
    }
    var emptyHint = workspace.querySelector('[data-sac-filter-empty]');
    if (emptyHint) {
      emptyHint.hidden = visibleCount > 0 || rows.length === 0;
    }
  }

  function initActionCenterWorkspace() {
    var workspace = document.querySelector('[data-sac-workspace]');
    if (!workspace || workspace.getAttribute('data-sac-bound') === '1') {
      return;
    }
    workspace.setAttribute('data-sac-bound', '1');

    var hasPreviewCard = Boolean(workspace.querySelector('[data-sac-preview-card]'));
    var promptEl = workspace.querySelector('[data-sac-prompt]');
    var baseline = hasPreviewCard
      ? {
          ids: getCheckedStudentIds(workspace).join(','),
          prompt: promptEl ? promptEl.value.trim() : ''
        }
      : null;

    var filterInput = workspace.querySelector('[data-sac-filter]');
    if (filterInput) {
      filterInput.addEventListener('input', function () {
        applyStudentFilter(workspace);
      });
    }

    var selectAllBtn = workspace.querySelector('[data-sac-select-all]');
    if (selectAllBtn) {
      selectAllBtn.addEventListener('click', function () {
        var rows = workspace.querySelectorAll('[data-sac-student-row]');
        for (var i = 0; i < rows.length; i++) {
          if (rows[i].hidden) {
            continue;
          }
          var cb = rows[i].querySelector('[data-sac-student-checkbox]');
          if (cb) {
            cb.checked = true;
          }
        }
        syncActionCenterSelection(workspace, baseline);
      });
    }

    var clearAllBtn = workspace.querySelector('[data-sac-clear-all]');
    if (clearAllBtn) {
      clearAllBtn.addEventListener('click', function () {
        var boxes = workspace.querySelectorAll('[data-sac-student-checkbox]');
        for (var i = 0; i < boxes.length; i++) {
          boxes[i].checked = false;
        }
        syncActionCenterSelection(workspace, baseline);
      });
    }

    workspace.addEventListener('change', function (event) {
      var target = event.target;
      if (target && target.matches && target.matches('[data-sac-student-checkbox]')) {
        syncActionCenterSelection(workspace, baseline);
      }
    });

    if (promptEl) {
      promptEl.addEventListener('input', function () {
        checkPreviewStaleness(workspace, baseline);
      });
    }

    workspace.addEventListener('click', function (event) {
      var target = event.target;
      if (!target || !target.closest) {
        return;
      }

      var starter = target.closest('[data-prompt-template]');
      if (starter && promptEl) {
        var templateText = starter.getAttribute('data-prompt-template') || '';
        promptEl.value = templateText;
        promptEl.focus();
        try {
          promptEl.setSelectionRange(templateText.length, templateText.length);
        } catch (_err) {
          /* ignore non-selectable controls */
        }
        checkPreviewStaleness(workspace, baseline);
        return;
      }

      var printBtn = target.closest('[data-sac-print-slips]');
      if (printBtn) {
        window.print();
      }
    });

    var groupForm = workspace.querySelector('[data-sac-group-form]');
    if (groupForm) {
      groupForm.addEventListener('submit', function () {
        syncActionCenterSelection(workspace, baseline);
      });
    }

    workspace.addEventListener('submit', function (event) {
      var form = event.target;
      if (!form || !form.getAttribute) {
        return;
      }
      var confirmMsg = form.getAttribute('data-sac-confirm');
      if (confirmMsg && !window.confirm(confirmMsg)) {
        event.preventDefault();
      }
    });

    syncActionCenterSelection(workspace, baseline);
  }

  /* ---- 2. /students Directory Contextual Selection Bar ---- */

  function disconnectDirectoryObserver() {
    if (dirObserver) {
      dirObserver.disconnect();
      dirObserver = null;
    }
    observedTbody = null;
  }

  function collectDirectorySelectedIds(table) {
    var ids = [];
    var rows = table.querySelectorAll('tbody tr.student-result[data-student-id]');
    for (var i = 0; i < rows.length; i++) {
      var row = rows[i];
      var cb = row.querySelector('input[type="checkbox"]');
      var isSelected = row.classList.contains('is-row-selected') || (cb && cb.checked);
      if (isSelected) {
        var id = row.getAttribute('data-student-id');
        if (id && ids.indexOf(id) === -1) {
          ids.push(id);
        }
      }
    }
    return ids;
  }

  function syncDirectoryBar(bar, table) {
    var ids = collectDirectorySelectedIds(table);
    var count = ids.length;
    bar.hidden = count === 0;

    var countEl = bar.querySelector('[data-sac-directory-count]');
    if (countEl) {
      countEl.textContent = count + ' ' + studentWord(count) + ' selected';
    }

    var openLink = bar.querySelector('[data-sac-directory-open]');
    if (openLink) {
      openLink.setAttribute(
        'href',
        count > 0
          ? '/students/action-center?ids=' + encodeURIComponent(ids.join(','))
          : '/students/action-center'
      );
    }
  }

  function clearDirectorySelection(table) {
    var escapeEvent = null;
    if (typeof window.KeyboardEvent === 'function') {
      escapeEvent = new window.KeyboardEvent('keydown', { key: 'Escape', bubbles: true });
      document.dispatchEvent(escapeEvent);
    }

    var rows = table.querySelectorAll('tbody tr.student-result');
    for (var i = 0; i < rows.length; i++) {
      rows[i].classList.remove('is-row-selected');
      rows[i].setAttribute('aria-selected', 'false');
      var cb = rows[i].querySelector('input[type="checkbox"]');
      if (cb) {
        cb.checked = false;
      }
    }
    var master = table.querySelector('thead input[type="checkbox"]');
    if (master) {
      master.checked = false;
      master.indeterminate = false;
    }
  }

  function initDirectorySelectionBar() {
    var bar = document.querySelector('[data-sac-directory-bar]');
    var table = document.querySelector('[data-sac-directory-table]');
    if (!bar || !table) {
      disconnectDirectoryObserver();
      return;
    }

    var tbody = table.querySelector('tbody');
    if (table.getAttribute('data-sac-dir-bound') !== '1') {
      table.setAttribute('data-sac-dir-bound', '1');
      table.addEventListener('change', function () {
        syncDirectoryBar(bar, table);
      });
      table.addEventListener('click', function () {
        window.setTimeout(function () {
          syncDirectoryBar(bar, table);
        }, 0);
      });
    }

    if (bar.getAttribute('data-sac-bar-bound') !== '1') {
      bar.setAttribute('data-sac-bar-bound', '1');
      var clearBtn = bar.querySelector('[data-sac-directory-clear]');
      if (clearBtn) {
        clearBtn.addEventListener('click', function () {
          clearDirectorySelection(table);
          syncDirectoryBar(bar, table);
        });
      }
    }

    if (tbody && tbody !== observedTbody && typeof window.MutationObserver === 'function') {
      disconnectDirectoryObserver();
      observedTbody = tbody;
      dirObserver = new window.MutationObserver(function () {
        syncDirectoryBar(bar, table);
      });
      dirObserver.observe(tbody, {
        subtree: true,
        attributes: true,
        attributeFilter: ['class', 'aria-selected']
      });
    }

    syncDirectoryBar(bar, table);
  }

  function initAll() {
    initActionCenterWorkspace();
    initDirectorySelectionBar();
  }

  window.__hydrogenInit_studentActionCenter = initAll;

  document.addEventListener('hydrogen:load', initAll);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initAll);
  } else {
    initAll();
  }
})();
