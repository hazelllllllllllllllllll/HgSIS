/* Hydrogen SIS K-5 Elementary AM/PM Roll-Call + 1-Click Lunch Count progressive enhancement.
   Strict CSP safe: event listeners via external script, plain textContent updates, class/hidden toggles only.
   Supports:
   - Auto-clearing and disabling lunch choices when AM Absent is selected
   - Re-enabling lunch choices immediately when AM switches back to Present or Tardy
   - 1-click "Mark all present" button (never touches clerk-locked slots)
   - Live room totals bar updating Hot/Cold/Sack/Milk/Home, Meals, Absent Excluded, and AM/PM Present counts. */
(function () {
  'use strict';

  if (window.__hydrogenBound_elementaryRollCall) {
    if (typeof window.__hydrogenInit_elementaryRollCall === 'function') {
      window.__hydrogenInit_elementaryRollCall();
    }
    return;
  }
  window.__hydrogenBound_elementaryRollCall = true;

  var LUNCH_KEYS = ['hot', 'cold', 'sack', 'milk', 'home'];

  function selectedRadio(container, selector) {
    return container.querySelector(selector + ':checked');
  }

  function isAmAbsent(row) {
    if (row.getAttribute('data-am-locked') === 'true') {
      var lockedCat = (row.getAttribute('data-am-locked-category') || '').toLowerCase();
      return lockedCat === 'absent' || lockedCat.indexOf('absent') === 0;
    }
    var checked = selectedRadio(row, 'input[data-erc-slot="AM"]');
    if (!checked) {
      return false;
    }
    var cat = (checked.getAttribute('data-att-category') || '').toLowerCase();
    if (cat === 'absent' || cat.indexOf('absent') === 0) {
      return true;
    }
    return (checked.value || '').toUpperCase() === 'A';
  }

  function isSlotPresent(row, slot) {
    var lockedAttr = slot === 'AM' ? 'data-am-locked' : 'data-pm-locked';
    var lockedCatAttr = slot === 'AM' ? 'data-am-locked-category' : 'data-pm-locked-category';
    if (row.getAttribute(lockedAttr) === 'true') {
      return row.getAttribute(lockedCatAttr) === 'present';
    }
    var checked = selectedRadio(row, 'input[data-erc-slot="' + slot + '"]');
    if (!checked) {
      return false;
    }
    var cat = (checked.getAttribute('data-att-category') || '').toLowerCase();
    return cat === 'present' || (checked.value || '').toUpperCase() === 'P';
  }

  function syncRowLunchState(row) {
    var absent = isAmAbsent(row);
    row.classList.toggle('erc-row--am-absent', absent);
    var lunchInputs = row.querySelectorAll('input[data-erc-lunch]');
    Array.prototype.forEach.call(lunchInputs, function (input) {
      if (absent) {
        input.checked = false;
        input.disabled = true;
      } else {
        input.disabled = false;
      }
    });
    var note = row.querySelector('[data-erc-excluded-note]');
    if (note) {
      note.hidden = !absent;
    }
  }

  function initSheet(sheet) {
    if (!sheet || sheet.getAttribute('data-erc-bound') === '1') {
      return;
    }
    sheet.setAttribute('data-erc-bound', '1');

    var activeSession = (sheet.getAttribute('data-active-session') || 'AM').toUpperCase();
    var defaultPresentCode = (sheet.getAttribute('data-default-present-code') || 'P').toUpperCase();

    function allRows() {
      return Array.prototype.slice.call(sheet.querySelectorAll('[data-erc-row]'));
    }

    function setMetric(name, value) {
      var nodes = sheet.querySelectorAll('[data-erc-count="' + name + '"]');
      Array.prototype.forEach.call(nodes, function (el) {
        el.textContent = String(value);
      });
    }

    function recomputeTotals() {
      var counts = {
        hot: 0,
        cold: 0,
        sack: 0,
        milk: 0,
        home: 0,
        meals: 0,
        excluded: 0,
        amPresent: 0,
        pmPresent: 0
      };

      allRows().forEach(function (row) {
        if (isSlotPresent(row, 'AM')) {
          counts.amPresent += 1;
        }
        if (isSlotPresent(row, 'PM')) {
          counts.pmPresent += 1;
        }
        if (isAmAbsent(row)) {
          counts.excluded += 1;
          return;
        }
        var lunch = selectedRadio(row, 'input[data-erc-lunch]');
        if (lunch && !lunch.disabled) {
          var choice = (lunch.value || '').toLowerCase();
          if (LUNCH_KEYS.indexOf(choice) !== -1) {
            counts[choice] += 1;
            if (choice === 'hot' || choice === 'cold' || choice === 'sack') {
              counts.meals += 1;
            }
          }
        }
      });

      setMetric('hot', counts.hot);
      setMetric('cold', counts.cold);
      setMetric('sack', counts.sack);
      setMetric('milk', counts.milk);
      setMetric('home', counts.home);
      setMetric('meals', counts.meals);
      setMetric('excluded', counts.excluded);
      setMetric('am-present', counts.amPresent);
      setMetric('pm-present', counts.pmPresent);

      var liveRegion = sheet.querySelector('[data-erc-live-announce]');
      if (liveRegion) {
        liveRegion.textContent =
          'Totals: Hot ' + counts.hot +
          ', Cold ' + counts.cold +
          ', Sack ' + counts.sack +
          ', Milk ' + counts.milk +
          ', Home ' + counts.home +
          ', Absent excluded ' + counts.excluded + '.';
      }
    }

    function markSlotAllPresent(targetSlot) {
      allRows().forEach(function (row) {
        var lockedAttr = targetSlot === 'AM' ? 'data-am-locked' : 'data-pm-locked';
        if (row.getAttribute(lockedAttr) === 'true') {
          return;
        }
        var radios = row.querySelectorAll('input[data-erc-slot="' + targetSlot + '"]');
        var chosen = null;
        Array.prototype.forEach.call(radios, function (radio) {
          if (!chosen && !radio.disabled) {
            var cat = (radio.getAttribute('data-att-category') || '').toLowerCase();
            if (cat === 'present' || (radio.value || '').toUpperCase() === defaultPresentCode) {
              chosen = radio;
            }
          }
        });
        if (chosen) {
          chosen.checked = true;
        }
        if (targetSlot === 'AM') {
          syncRowLunchState(row);
        }
      });
      recomputeTotals();
    }

    sheet.addEventListener('change', function (event) {
      var target = event.target;
      if (!target || !target.matches) {
        return;
      }
      if (target.matches('input[data-erc-slot]')) {
        var row = target.closest('[data-erc-row]');
        if (row && target.getAttribute('data-erc-slot') === 'AM') {
          syncRowLunchState(row);
        }
        recomputeTotals();
        return;
      }
      if (target.matches('input[data-erc-lunch]')) {
        recomputeTotals();
      }
    });

    var markAllButtons = sheet.querySelectorAll('[data-erc-mark-all-present]');
    Array.prototype.forEach.call(markAllButtons, function (btn) {
      btn.addEventListener('click', function () {
        var slot = (btn.getAttribute('data-erc-mark-all-present') || activeSession || 'AM').toUpperCase();
        if (slot === 'BOTH') {
          markSlotAllPresent('AM');
          markSlotAllPresent('PM');
        } else {
          markSlotAllPresent(slot === 'PM' ? 'PM' : 'AM');
        }
      });
    });

    allRows().forEach(syncRowLunchState);
    recomputeTotals();
  }

  function initAll() {
    var sheets = document.querySelectorAll('[data-elementary-rollcall]');
    Array.prototype.forEach.call(sheets, initSheet);
  }

  window.__hydrogenInit_elementaryRollCall = initAll;
  document.addEventListener('hydrogen:load', initAll);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initAll);
  } else {
    initAll();
  }
})();
