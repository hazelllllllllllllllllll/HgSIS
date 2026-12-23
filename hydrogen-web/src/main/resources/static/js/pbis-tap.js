/* Hydrogen SIS PBIS 1-Tap Award, School Store filter, and Daily CICO calculator.
   Strict CSP safe: external script only, plain textContent updates, classList and hidden toggles only.
   Plain textContent updates, classList and hidden toggles, and same-origin requests only. */
(function () {
  'use strict';

  if (window.__hydrogenBound_pbisTap) {
    if (typeof window.__hydrogenInit_pbisTap === 'function') {
      window.__hydrogenInit_pbisTap();
    }
    return;
  }
  window.__hydrogenBound_pbisTap = true;

  function initTapSheet(root) {
    if (!root || root.getAttribute('data-pbis-bound') === '1') {
      return;
    }
    root.setAttribute('data-pbis-bound', '1');

    var pointsInput = root.querySelector('[data-pbis-points-input]');
    var filterInput = root.querySelector('[data-pbis-roster-filter]');
    var selectAllBtn = root.querySelector('[data-pbis-select-all]');
    var clearAllBtn = root.querySelector('[data-pbis-clear-all]');
    var selectedCountEl = root.querySelector('[data-pbis-selected-count]');
    var totalPointsEl = root.querySelector('[data-pbis-total-points]');
    var activePointsEl = root.querySelector('[data-pbis-active-points]');
    var liveRegion = root.querySelector('[data-pbis-live-announce]');

    function allCards() {
      return Array.prototype.slice.call(root.querySelectorAll('[data-pbis-student-card]'));
    }

    function currentPointsPerStudent() {
      if (pointsInput && pointsInput.value !== '') {
        var custom = parseInt(pointsInput.value, 10);
        if (!isNaN(custom) && custom > 0) {
          return custom;
        }
      }
      var checkedExp = root.querySelector('input[data-pbis-exp-radio]:checked');
      if (checkedExp) {
        var defPts = parseInt(checkedExp.getAttribute('data-default-points') || '1', 10);
        if (!isNaN(defPts) && defPts > 0) {
          return defPts;
        }
      }
      return 1;
    }

    function syncTapSummary() {
      var cards = allCards();
      var selected = 0;
      cards.forEach(function (card) {
        var box = card.querySelector('input[data-pbis-student-check]');
        var isChecked = Boolean(box && box.checked);
        card.classList.toggle('is-selected', isChecked);
        if (isChecked) {
          selected += 1;
        }
      });

      var ptsEach = currentPointsPerStudent();
      var total = selected * ptsEach;

      if (selectedCountEl) {
        selectedCountEl.textContent = String(selected);
      }
      if (activePointsEl) {
        activePointsEl.textContent = '+' + String(ptsEach);
      }
      if (totalPointsEl) {
        totalPointsEl.textContent = String(total);
      }
      if (liveRegion) {
        liveRegion.textContent = selected + ' students selected for ' + ptsEach + ' points each (' + total + ' total points).';
      }
    }

    root.addEventListener('change', function (event) {
      var target = event.target;
      if (!target || !target.matches) {
        return;
      }
      if (target.matches('input[data-pbis-student-check]') || target.matches('input[data-pbis-exp-radio]')) {
        syncTapSummary();
      }
    });

    if (pointsInput) {
      pointsInput.addEventListener('input', syncTapSummary);
    }

    if (selectAllBtn) {
      selectAllBtn.addEventListener('click', function () {
        allCards().forEach(function (card) {
          if (card.hidden) {
            return;
          }
          var box = card.querySelector('input[data-pbis-student-check]');
          if (box && !box.disabled) {
            box.checked = true;
          }
        });
        syncTapSummary();
      });
    }

    if (clearAllBtn) {
      clearAllBtn.addEventListener('click', function () {
        allCards().forEach(function (card) {
          var box = card.querySelector('input[data-pbis-student-check]');
          if (box) {
            box.checked = false;
          }
        });
        syncTapSummary();
      });
    }

    if (filterInput) {
      filterInput.addEventListener('input', function () {
        var term = (filterInput.value || '').trim().toLowerCase();
        allCards().forEach(function (card) {
          var hay = (card.getAttribute('data-search') || '').toLowerCase();
          card.hidden = term.length > 0 && hay.indexOf(term) === -1;
        });
      });
    }

    syncTapSummary();
  }

  function initCicoSheet(sheet) {
    if (!sheet || sheet.getAttribute('data-pbis-cico-bound') === '1') {
      return;
    }
    sheet.setAttribute('data-pbis-cico-bound', '1');

    var goalInput = sheet.querySelector('[data-pbis-cico-goal]');
    var earnedEl = sheet.querySelector('[data-pbis-cico-earned]');
    var possibleEl = sheet.querySelector('[data-pbis-cico-possible]');
    var pctEl = sheet.querySelector('[data-pbis-cico-pct]');
    var statusChip = sheet.querySelector('[data-pbis-cico-status]');
    var allTwoBtn = sheet.querySelector('[data-pbis-cico-all-two]');
    var liveRegion = sheet.querySelector('[data-pbis-cico-live]');

    function recomputeCico() {
      var periods = Array.prototype.slice.call(sheet.querySelectorAll('[data-pbis-cico-period]'));
      var earned = 0;
      var possible = 0;
      periods.forEach(function (period) {
        var maxVal = parseInt(period.getAttribute('data-possible') || '2', 10);
        if (!isNaN(maxVal) && maxVal > 0) {
          possible += maxVal;
        }
        var checked = period.querySelector('input[data-pbis-cico-score]:checked');
        if (checked) {
          var got = parseInt(checked.value || '0', 10);
          if (!isNaN(got) && got >= 0) {
            earned += got;
          }
        }
      });

      var goalPct = 80.0;
      if (goalInput && goalInput.value !== '') {
        var parsedGoal = parseFloat(goalInput.value);
        if (!isNaN(parsedGoal) && parsedGoal >= 0 && parsedGoal <= 100) {
          goalPct = parsedGoal;
        }
      }

      var pct = possible > 0 ? Math.round((earned * 10000) / possible) / 100 : 0;
      var met = possible > 0 && pct >= goalPct;
      var pctText = pct.toFixed(2) + '%';

      if (earnedEl) {
        earnedEl.textContent = String(earned);
      }
      if (possibleEl) {
        possibleEl.textContent = String(possible);
      }
      if (pctEl) {
        pctEl.textContent = pctText;
      }
      if (statusChip) {
        statusChip.textContent = possible === 0 ? 'Not scored' : (met ? 'Goal met' : 'Below goal');
        statusChip.classList.toggle('b3c-chip--ok', met);
        statusChip.classList.toggle('b3c-chip--warn', !met);
      }
      if (liveRegion) {
        liveRegion.textContent = 'CICO score: ' + earned + ' of ' + possible + ' points (' + pctText + ').';
      }
    }

    sheet.addEventListener('change', function (event) {
      var target = event.target;
      if (!target || !target.matches) {
        return;
      }
      if (target.matches('input[data-pbis-cico-score]') || target === goalInput) {
        recomputeCico();
      }
    });

    if (goalInput) {
      goalInput.addEventListener('input', recomputeCico);
    }

    if (allTwoBtn) {
      allTwoBtn.addEventListener('click', function () {
        var maxRadios = sheet.querySelectorAll('input[data-pbis-cico-score][value="2"]');
        Array.prototype.forEach.call(maxRadios, function (radio) {
          if (!radio.disabled) {
            radio.checked = true;
          }
        });
        recomputeCico();
      });
    }

    recomputeCico();
  }

  function initStoreFilter(root) {
    if (!root || root.getAttribute('data-pbis-store-bound') === '1') {
      return;
    }
    root.setAttribute('data-pbis-store-bound', '1');

    var filterInput = root.querySelector('[data-pbis-store-student-filter]');
    var studentSelect = root.querySelector('[data-pbis-store-student-select]');
    if (!filterInput || !studentSelect) {
      return;
    }

    filterInput.addEventListener('input', function () {
      var term = (filterInput.value || '').trim().toLowerCase();
      Array.prototype.forEach.call(studentSelect.options, function (opt) {
        if (!opt.value) {
          opt.hidden = false;
          return;
        }
        var hay = (opt.getAttribute('data-search') || opt.textContent || '').toLowerCase();
        opt.hidden = term.length > 0 && hay.indexOf(term) === -1;
      });
    });
  }

  function initAll() {
    Array.prototype.forEach.call(document.querySelectorAll('[data-pbis-tap-sheet]'), initTapSheet);
    Array.prototype.forEach.call(document.querySelectorAll('[data-pbis-cico-sheet]'), initCicoSheet);
    Array.prototype.forEach.call(document.querySelectorAll('[data-pbis-store-sheet]'), initStoreFilter);
  }

  window.__hydrogenInit_pbisTap = initAll;
  document.addEventListener('hydrogen:load', initAll);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initAll);
  } else {
    initAll();
  }
})();
