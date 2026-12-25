/* Admin Discipline Resolution Desk progressive enhancement (/discipline/{id}).
   Strict CSP safe: external script only, zero inline styles, plain textContent updates,
   class / hidden / disabled / aria-* toggles only.
   Supports:
   - Tappable action preset chips synced with #act-type (<select name="actionType">)
   - Progressive disclosure of removal fields ([data-disc-removal-fields]) for ISS / OSS / Expulsion only,
     automatically resetting removalDays to "0.00" when switching to a non-removal action
   - Live IDEA 10-day MDR heads-up banner based on selected student support plan + YTD removal days
   - Dynamic custom form template field panel switching inside the inline Attach Form drawer. */
(function () {
  'use strict';

  if (window.__discResolutionBound) {
    if (typeof window.__discResolutionInit === 'function') {
      window.__discResolutionInit();
    }
    return;
  }
  window.__discResolutionBound = true;

  var REMOVAL_ACTIONS = {
    in_school_suspension: true,
    out_of_school_suspension: true,
    expulsion_hearing: true
  };

  function isRemovalAction(actionCode) {
    return !!(actionCode && REMOVAL_ACTIONS[actionCode]);
  }

  function parseNumber(raw) {
    var num = parseFloat(raw);
    if (!isFinite(num) || num < 0) {
      return 0;
    }
    return num;
  }

  function initActionForm(form) {
    if (!form || form.getAttribute('data-disc-action-bound') === '1') {
      return;
    }
    form.setAttribute('data-disc-action-bound', '1');

    var actionSelect = form.querySelector('[data-disc-action-select]') || form.querySelector('#act-type');
    var studentSelect = form.querySelector('[data-disc-student-select]') || form.querySelector('#act-student');
    var removalBox = form.querySelector('[data-disc-removal-fields]');
    var daysInput = form.querySelector('input[name="removalDays"]');
    var mdrHeadsUp = form.querySelector('[data-disc-mdr-headsup]');
    var actionChips = Array.prototype.slice.call(form.querySelectorAll('[data-disc-action-chip]'));
    var dayPresets = Array.prototype.slice.call(form.querySelectorAll('[data-disc-day-preset]'));

    function syncDayPresetState() {
      if (!daysInput || dayPresets.length === 0) {
        return;
      }
      var current = parseNumber(daysInput.value).toFixed(2);
      dayPresets.forEach(function (btn) {
        var preset = parseNumber(btn.getAttribute('data-disc-day-preset')).toFixed(2);
        var active = current === preset && parseNumber(daysInput.value) > 0;
        btn.classList.toggle('is-active', active);
        btn.setAttribute('aria-pressed', active ? 'true' : 'false');
      });
    }

    function syncMdrHeadsUp() {
      if (!studentSelect || !mdrHeadsUp) {
        return;
      }
      var opt = studentSelect.options[studentSelect.selectedIndex];
      if (!opt || opt.getAttribute('data-has-plan') !== 'true') {
        mdrHeadsUp.hidden = true;
        mdrHeadsUp.textContent = '';
        mdrHeadsUp.className = 'disc-mdr-headsup';
        return;
      }

      var planType = opt.getAttribute('data-plan-type') || 'IEP/504';
      var ytd = parseNumber(opt.getAttribute('data-ytd-days') || '0');
      var removal = actionSelect ? isRemovalAction(actionSelect.value) : false;
      var addDays = removal && daysInput ? parseNumber(daysInput.value || '0') : 0;
      var projected = ytd + addDays;

      if (ytd >= 10) {
        mdrHeadsUp.className = 'disc-mdr-headsup disc-mdr-headsup--alert';
        mdrHeadsUp.textContent = 'IDEA 10-day MDR threshold reached — active ' + planType +
          ' student has ' + ytd.toFixed(2) + ' cumulative removal days YTD. Any removal requires Special Education MDR review (34 CFR 300.530).';
      } else if (removal && projected >= 10) {
        mdrHeadsUp.className = 'disc-mdr-headsup disc-mdr-headsup--alert';
        mdrHeadsUp.textContent = 'IDEA 10-day MDR heads-up — recording ' + addDays.toFixed(2) +
          ' removal day(s) brings this ' + planType + ' student to ' + projected.toFixed(2) +
          ' days YTD and triggers a mandatory MDR hold.';
      } else if (projected >= 7) {
        mdrHeadsUp.className = 'disc-mdr-headsup disc-mdr-headsup--warn';
        mdrHeadsUp.textContent = 'IDEA 10-day MDR watch — active ' + planType + ' student at ' +
          ytd.toFixed(2) + ' removal days YTD' +
          (addDays > 0 ? ' (' + projected.toFixed(2) + ' projected with this action)' : '') +
          '. Threshold is 10.00 cumulative days.';
      } else {
        mdrHeadsUp.className = 'disc-mdr-headsup disc-mdr-headsup--info';
        mdrHeadsUp.textContent = 'Active ' + planType + ' on file — ' + ytd.toFixed(2) +
          ' cumulative removal days YTD (IDEA 10-day MDR threshold)' +
          (addDays > 0 ? '; projected total: ' + projected.toFixed(2) + ' days.' : '.');
      }
      mdrHeadsUp.hidden = false;
    }

    function syncActionState() {
      if (!actionSelect) {
        return;
      }
      var selected = actionSelect.value;
      var removal = isRemovalAction(selected);

      actionChips.forEach(function (chip) {
        var match = chip.getAttribute('data-disc-action-chip') === selected;
        chip.classList.toggle('is-active', match);
        chip.setAttribute('aria-pressed', match ? 'true' : 'false');
      });

      if (removalBox) {
        removalBox.hidden = !removal;
      }

      if (!removal && daysInput) {
        daysInput.value = '0.00';
      }

      syncDayPresetState();
      syncMdrHeadsUp();
    }

    actionChips.forEach(function (chip) {
      chip.addEventListener('click', function () {
        if (!actionSelect) {
          return;
        }
        var code = chip.getAttribute('data-disc-action-chip');
        if (code) {
          actionSelect.value = code;
          syncActionState();
        }
      });
    });

    dayPresets.forEach(function (btn) {
      btn.addEventListener('click', function () {
        if (!daysInput) {
          return;
        }
        var preset = btn.getAttribute('data-disc-day-preset');
        if (preset) {
          daysInput.value = preset;
          syncDayPresetState();
          syncMdrHeadsUp();
        }
      });
    });

    if (actionSelect) {
      actionSelect.addEventListener('change', syncActionState);
    }
    if (studentSelect) {
      studentSelect.addEventListener('change', syncMdrHeadsUp);
    }
    if (daysInput) {
      daysInput.addEventListener('input', function () {
        syncDayPresetState();
        syncMdrHeadsUp();
      });
      daysInput.addEventListener('change', function () {
        syncDayPresetState();
        syncMdrHeadsUp();
      });
    }

    syncActionState();
  }

  function initAttachForm(form) {
    if (!form || form.getAttribute('data-disc-attach-bound') === '1') {
      return;
    }
    form.setAttribute('data-disc-attach-bound', '1');

    var templateSelect = form.querySelector('[data-disc-template-select]');
    var panels = Array.prototype.slice.call(form.querySelectorAll('[data-disc-template-panel]'));

    function syncTemplatePanels() {
      var chosen = templateSelect ? templateSelect.value : '';
      panels.forEach(function (panel) {
        var active = chosen !== '' && panel.getAttribute('data-disc-template-panel') === chosen;
        panel.hidden = !active;
        panel.disabled = !active;
      });
    }

    if (templateSelect) {
      templateSelect.addEventListener('change', syncTemplatePanels);
    }

    syncTemplatePanels();
  }

  function initAll() {
    var actionForms = document.querySelectorAll('[data-disc-action-form]');
    Array.prototype.forEach.call(actionForms, initActionForm);

    var attachForms = document.querySelectorAll('[data-disc-attach-form]');
    Array.prototype.forEach.call(attachForms, initAttachForm);
  }

  window.__discResolutionInit = initAll;
  document.addEventListener('hydrogen:nav', initAll);
  document.addEventListener('hydrogen:load', initAll);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initAll);
  } else {
    initAll();
  }
})();
