/* Progressive enhancement for the Principal Morning Briefing command view (/home/briefing).
   Works 100% server-rendered when script is disabled. Zero inline styles; uses hidden attribute and classes only. */
(function () {
  'use strict';

  if (window.__hydrogenBound_principalBriefing) {
    if (typeof window.__hydrogenInit_principalBriefing === 'function') {
      window.__hydrogenInit_principalBriefing();
    }
    return;
  }
  window.__hydrogenBound_principalBriefing = true;

  var cooldownTimer = null;

  function initRollCallFilter() {
    var input = document.querySelector('[data-pb-filter]');
    var list = document.querySelector('[data-pb-filter-list]');
    if (!input || !list || input.getAttribute('data-pb-filter-bound') === '1') {
      return;
    }
    input.setAttribute('data-pb-filter-bound', '1');
    var rows = Array.prototype.slice.call(list.querySelectorAll('[data-pb-row]'));
    var countEl = document.querySelector('[data-pb-filter-count]');
    var emptyEl = document.querySelector('[data-pb-filter-empty]');

    function applyFilter() {
      var q = (input.value || '').trim().toLowerCase();
      var visible = 0;
      rows.forEach(function (row) {
        var text = (row.getAttribute('data-pb-search') || '').toLowerCase();
        var match = q.length === 0 || text.indexOf(q) !== -1;
        row.hidden = !match;
        if (match) {
          visible += 1;
        }
      });
      if (countEl) {
        countEl.textContent = visible + ' of ' + rows.length + ' shown';
      }
      if (emptyEl) {
        emptyEl.hidden = rows.length === 0 || visible > 0;
      }
    }

    input.addEventListener('input', applyFilter);
    input.addEventListener('keydown', function (event) {
      if (event.key === 'Escape' && input.value) {
        input.value = '';
        applyFilter();
      }
    });
  }

  function initFilterShortcut() {
    if (document.documentElement.getAttribute('data-pb-shortcut-bound') === '1') {
      return;
    }
    document.documentElement.setAttribute('data-pb-shortcut-bound', '1');
    document.addEventListener('keydown', function (event) {
      if (event.defaultPrevented || event.ctrlKey || event.metaKey || event.altKey) {
        return;
      }
      var tag = event.target && event.target.tagName ? event.target.tagName.toLowerCase() : '';
      if (tag === 'input' || tag === 'textarea' || tag === 'select' || (event.target && event.target.isContentEditable)) {
        return;
      }
      if (event.key === 'f' || event.key === 'F') {
        var filterInput = document.querySelector('[data-pb-filter]');
        if (filterInput) {
          event.preventDefault();
          filterInput.focus();
          filterInput.select();
        }
      }
    });
  }

  function initNudgeForms() {
    var forms = document.querySelectorAll('[data-pb-nudge-form]');
    forms.forEach(function (form) {
      if (form.getAttribute('data-pb-nudge-bound') === '1') {
        return;
      }
      form.setAttribute('data-pb-nudge-bound', '1');
      form.addEventListener('submit', function () {
        var button = form.querySelector('[data-pb-nudge-btn]');
        if (button && !button.disabled) {
          button.setAttribute('aria-busy', 'true');
          button.textContent = 'Sending reminder...';
        }
      });
    });
  }

  function refreshCooldownButtons() {
    var buttons = document.querySelectorAll('[data-pb-cooldown-until]');
    if (!buttons.length) {
      if (cooldownTimer !== null) {
        window.clearInterval(cooldownTimer);
        cooldownTimer = null;
      }
      return;
    }
    var nowMs = Date.now();
    var anyActive = false;
    buttons.forEach(function (button) {
      var iso = button.getAttribute('data-pb-cooldown-until');
      var untilMs = iso ? Date.parse(iso) : NaN;
      if (isNaN(untilMs)) {
        return;
      }
      var remainingMs = untilMs - nowMs;
      if (remainingMs <= 0) {
        button.disabled = false;
        button.classList.remove('pb-btn--cooldown');
        button.classList.add('pb-btn--nudge');
        button.removeAttribute('data-pb-cooldown-until');
        button.textContent = 'Nudge teacher';
      } else {
        anyActive = true;
        var mins = Math.max(1, Math.ceil(remainingMs / 60000));
        button.disabled = true;
        button.textContent = 'Nudged (' + mins + 'm left)';
      }
    });
    if (!anyActive && cooldownTimer !== null) {
      window.clearInterval(cooldownTimer);
      cooldownTimer = null;
    }
  }

  function initCooldownTicker() {
    refreshCooldownButtons();
    if (cooldownTimer !== null) {
      window.clearInterval(cooldownTimer);
      cooldownTimer = null;
    }
    if (document.querySelector('[data-pb-cooldown-until]')) {
      cooldownTimer = window.setInterval(refreshCooldownButtons, 15000);
    }
  }

  function initSchoolAutoSubmit() {
    var selects = document.querySelectorAll('[data-pb-auto-submit]');
    selects.forEach(function (select) {
      if (select.getAttribute('data-pb-auto-bound') === '1') {
        return;
      }
      select.setAttribute('data-pb-auto-bound', '1');
      select.addEventListener('change', function () {
        if (select.form) {
          select.form.submit();
        }
      });
    });
  }

  function initPrincipalBriefing() {
    initRollCallFilter();
    initFilterShortcut();
    initNudgeForms();
    initCooldownTicker();
    initSchoolAutoSubmit();
  }

  window.__hydrogenInit_principalBriefing = initPrincipalBriefing;
  document.addEventListener('hydrogen:load', initPrincipalBriefing);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initPrincipalBriefing);
  } else {
    initPrincipalBriefing();
  }
})();
