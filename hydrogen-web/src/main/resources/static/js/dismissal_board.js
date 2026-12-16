/* Progressive enhancement for the Daily Dismissal live tablet board and override forms.
   Works 100% server-rendered when script is disabled. Zero inline styles; uses hidden attribute only. */
(function () {
  'use strict';

  if (window.__hydrogenBound_dismissalBoard) {
    if (typeof window.__hydrogenInit_dismissalBoard === 'function') {
      window.__hydrogenInit_dismissalBoard();
    }
    return;
  }
  window.__hydrogenBound_dismissalBoard = true;

  function initCarlineQuickFilter() {
    var input = document.querySelector('[data-trn-carline-filter]');
    var list = document.querySelector('[data-trn-queue-list]');
    if (!input || !list || input.getAttribute('data-trn-filter-bound') === '1') {
      return;
    }
    input.setAttribute('data-trn-filter-bound', '1');
    var items = Array.prototype.slice.call(list.querySelectorAll('[data-trn-search-text]'));
    input.addEventListener('input', function () {
      var q = (input.value || '').trim().toLowerCase();
      items.forEach(function (item) {
        var text = (item.getAttribute('data-trn-search-text') || '').toLowerCase();
        item.hidden = q.length > 0 && text.indexOf(q) === -1;
      });
    });
  }

  function initOverrideModeToggle() {
    var forms = document.querySelectorAll('[data-trn-override-form]');
    forms.forEach(function (form) {
      if (form.getAttribute('data-trn-override-bound') === '1') {
        return;
      }
      var select = form.querySelector('[data-trn-mode-select]');
      if (!select) {
        return;
      }
      form.setAttribute('data-trn-override-bound', '1');
      var busFields = form.querySelectorAll('[data-trn-bus-fields]');
      var pickupFields = form.querySelectorAll('[data-trn-pickup-fields]');

      function syncVisibility() {
        var mode = (select.value || '').toLowerCase();
        var isBus = mode === 'bus';
        var needsPickup = mode === 'carline' || mode === 'parent_pickup';
        busFields.forEach(function (el) {
          el.hidden = !isBus;
        });
        pickupFields.forEach(function (el) {
          el.hidden = !needsPickup;
        });
      }

      select.addEventListener('change', syncVisibility);
      syncVisibility();
    });
  }

  function initDismissalBoard() {
    initCarlineQuickFilter();
    initOverrideModeToggle();
  }

  window.__hydrogenInit_dismissalBoard = initDismissalBoard;
  document.addEventListener('hydrogen:load', initDismissalBoard);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initDismissalBoard);
  } else {
    initDismissalBoard();
  }
})();
