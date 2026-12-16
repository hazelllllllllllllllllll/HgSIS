/* Progressive enhancement for the Coverage Desk assign-coverage form.
   Filters section checkboxes by the chosen absent teacher, auto-checks all of that teacher's
   sections when Scope is Full day, and toggles coverage-tier field groups cleanly using the
   hidden attribute only (zero inline styles; works 100% server-rendered when script is disabled). */
(function () {
  'use strict';

  if (window.__hydrogenBound_substituteDesk) {
    if (typeof window.__hydrogenInit_substituteDesk === 'function') {
      window.__hydrogenInit_substituteDesk();
    }
    return;
  }
  window.__hydrogenBound_substituteDesk = true;

  function initCoverageDeskForm() {
    var absentSelect = document.getElementById('sub-absent');
    var spanSelect = document.getElementById('sub-span');
    var tierSelect = document.getElementById('sub-tier');
    var anchor = absentSelect || spanSelect || tierSelect;
    if (!anchor) {
      return;
    }
    var root = anchor.closest ? (anchor.closest('form') || anchor) : anchor;
    if (root.getAttribute('data-sub-desk-bound') === '1') {
      return;
    }
    root.setAttribute('data-sub-desk-bound', '1');
    var sectionItems = Array.prototype.slice.call(document.querySelectorAll('[data-teacher-id]'));
    var tierGroups = Array.prototype.slice.call(document.querySelectorAll('[data-sub-tier-group]'));

    function syncSections(autoCheckFullDay) {
      if (!absentSelect || sectionItems.length === 0) {
        return;
      }
      var teacherId = (absentSelect.value || '').trim();
      var isFullDay = spanSelect && (spanSelect.value || '').trim() === 'full_day';
      sectionItems.forEach(function (item) {
        var itemTeacher = (item.getAttribute('data-teacher-id') || '').trim();
        var visible = teacherId === '' || itemTeacher === teacherId;
        item.hidden = !visible;
        var cb = item.querySelector('input[type="checkbox"]');
        if (!cb) {
          return;
        }
        if (!visible) {
          cb.checked = false;
        } else if (teacherId !== '' && isFullDay && autoCheckFullDay) {
          cb.checked = true;
        }
      });
    }

    function syncTierGroups() {
      if (!tierSelect || tierGroups.length === 0) {
        return;
      }
      var tier = (tierSelect.value || '').trim();
      tierGroups.forEach(function (group) {
        var raw = (group.getAttribute('data-sub-tier-group') || '').trim();
        var allowed = raw ? raw.split(/\s+/) : [];
        var visible = tier !== '' && allowed.indexOf(tier) !== -1;
        group.hidden = !visible;
        if (!visible) {
          var checkboxes = group.querySelectorAll('input[type="checkbox"]');
          Array.prototype.forEach.call(checkboxes, function (cb) {
            cb.checked = false;
          });
        }
      });
    }

    if (absentSelect) {
      absentSelect.addEventListener('change', function () {
        syncSections(true);
      });
    }
    if (spanSelect) {
      spanSelect.addEventListener('change', function () {
        syncSections(true);
      });
    }
    if (tierSelect) {
      tierSelect.addEventListener('change', syncTierGroups);
    }

    syncSections(false);
    syncTierGroups();
  }

  window.__hydrogenInit_substituteDesk = initCoverageDeskForm;
  document.addEventListener('hydrogen:load', initCoverageDeskForm);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initCoverageDeskForm);
  } else {
    initCoverageDeskForm();
  }
})();
