/* Progressive enhancement for the Daily Dismissal live tablet board and override forms.
   Works 100% server-rendered when script is disabled. Zero inline styles; uses hidden attribute only. */
(function () {
  'use strict';

  function initCarlineQuickFilter() {
    var input = document.querySelector('[data-trn-carline-filter]');
    var list = document.querySelector('[data-trn-queue-list]');
    if (!input || !list) {
      return;
    }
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
      var select = form.querySelector('[data-trn-mode-select]');
      if (!select) {
        return;
      }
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

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', function () {
      initCarlineQuickFilter();
      initOverrideModeToggle();
    });
  } else {
    initCarlineQuickFilter();
    initOverrideModeToggle();
  }
})();
