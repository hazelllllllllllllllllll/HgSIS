/* Track 2C Classroom Seating Chart progressive enhancement: pure vanilla JS, zero external
   dependencies, CSP-safe (loaded with page nonce, zero inline style mutations).
   Provides:
   1. 1-click "Mark all unmarked present" respecting clerk-locked and desk-set seats.
   2. Live per-code roll-call summary counter.
   3. Hard Privacy Blur fail-safe: turning Privacy Blur ON while Private Desk Mode is active
      immediately strips deskMode from the URL so Tier-1 badges are scrubbed from the DOM.
   4. Optional 2-click seat swap selection when the layout editor panel is expanded. */
(function () {
  'use strict';

  if (window.__hydrogenBound_seatingChart) {
    if (typeof window.__hydrogenInit_seatingChart === 'function') {
      window.__hydrogenInit_seatingChart();
    }
    return;
  }
  window.__hydrogenBound_seatingChart = true;

  var activeRoot = null;
  var activeObserver = null;

  function disconnectObserver() {
    if (activeObserver) {
      activeObserver.disconnect();
      activeObserver = null;
    }
  }

  /* One-time delegated Privacy Blur submit fail-safe: only active while a Desk Mode seating chart is mounted. */
  document.addEventListener('submit', function (event) {
    if (!activeRoot || !activeRoot.isConnected || activeRoot.getAttribute('data-desk-mode') !== 'true') {
      return;
    }
    var blurForm = event.target && event.target.closest ? event.target.closest('[data-privacy-blur-toggle]') : null;
    if (!blurForm) {
      return;
    }
    var nextInput = blurForm.querySelector('input[name="next"]');
    var cleanUrl = activeRoot.getAttribute('data-clean-url');
    if (nextInput && cleanUrl && cleanUrl.charAt(0) === '/') {
      nextInput.value = cleanUrl;
    }
  });

  function initSeatingChart() {
    if (activeRoot && !activeRoot.isConnected) {
      disconnectObserver();
      activeRoot = null;
    }

    var root = document.querySelector('[data-seating-chart]');
    if (!root) {
      disconnectObserver();
      activeRoot = null;
      return;
    }
    if (root.getAttribute('data-seating-chart-bound') === '1') {
      return;
    }

    disconnectObserver();
    activeRoot = root;
    root.setAttribute('data-seating-chart-bound', '1');

    var defaultCode = (root.getAttribute('data-default-code') || '').toUpperCase();
    var deskModeActive = root.getAttribute('data-desk-mode') === 'true';

    function allStudentTiles() {
      return Array.prototype.slice.call(root.querySelectorAll('[data-attendance-row]'));
    }

    function isLocked(tile) {
      return tile.getAttribute('data-locked') === 'true';
    }

    function isDeskSet(tile) {
      return tile.getAttribute('data-desk-set') === 'true';
    }

    function selectedCode(tile) {
      var checked = tile.querySelector('input[type="radio"]:checked');
      return checked ? checked.value.toUpperCase() : '';
    }

    function updateSummary() {
      var summaryEl = root.querySelector('[data-seating-summary]');
      if (!summaryEl) {
        return;
      }
      var tiles = allStudentTiles();
      var counts = {};
      var unmarked = 0;
      tiles.forEach(function (tile) {
        if (isLocked(tile)) {
          counts._locked = (counts._locked || 0) + 1;
          return;
        }
        var code = selectedCode(tile);
        if (!code) {
          unmarked += 1;
        } else {
          counts[code] = (counts[code] || 0) + 1;
        }
      });
      var parts = ['Roster: ' + tiles.length];
      Object.keys(counts).forEach(function (key) {
        if (key === '_locked') {
          return;
        }
        parts.push(key + ': ' + counts[key]);
      });
      if (counts._locked) {
        parts.push('Locked: ' + counts._locked);
      }
      if (unmarked > 0) {
        parts.push('Unmarked: ' + unmarked);
      }
      summaryEl.textContent = parts.join(' \u00b7 ');
    }

    /* 1-click Mark All Unmarked Present (never touches clerk-locked or desk-set students) */
    var markAllBtn = root.querySelector('[data-mark-all-present]');
    if (markAllBtn && defaultCode) {
      markAllBtn.addEventListener('click', function () {
        allStudentTiles().forEach(function (tile) {
          if (isLocked(tile) || isDeskSet(tile)) {
            return;
          }
          if (selectedCode(tile)) {
            return;
          }
          var radios = tile.querySelectorAll('input[type="radio"]');
          Array.prototype.forEach.call(radios, function (radio) {
            if (radio.value.toUpperCase() === defaultCode && !radio.disabled) {
              radio.checked = true;
            }
          });
        });
        updateSummary();
      });
    }

    root.addEventListener('change', function (event) {
      if (event.target && event.target.matches('input[type="radio"][data-attendance-radio]')) {
        updateSummary();
      }
    });

    /* Hard Privacy Blur fail-safe: if Privacy Blur activates while Desk Mode is on, reload clean URL */
    function scrubDeskModeIfBlurred() {
      if (!deskModeActive || !root.isConnected) {
        disconnectObserver();
        return;
      }
      if (document.body && document.body.classList.contains('is-privacy-blurred')) {
        var cleanUrl = root.getAttribute('data-clean-url');
        if (cleanUrl && cleanUrl.charAt(0) === '/') {
          window.location.replace(cleanUrl);
        }
      }
    }

    if (deskModeActive && document.body && typeof MutationObserver !== 'undefined') {
      activeObserver = new MutationObserver(function () {
        scrubDeskModeIfBlurred();
      });
      activeObserver.observe(document.body, { attributes: true, attributeFilter: ['class'] });
    }

    /* Optional 2-click seat swap helper when the separated layout editor <details> is open */
    var editorDetails = root.querySelector('[data-gbs-layout-editor]');
    var seatASelect = root.querySelector('[data-gbs-swap-a]');
    var seatBSelect = root.querySelector('[data-gbs-swap-b]');
    var selectedSeats = [];

    function syncSwapHighlights() {
      Array.prototype.forEach.call(root.querySelectorAll('[data-seat-coord]'), function (tile) {
        var coord = tile.getAttribute('data-seat-coord');
        tile.classList.toggle('is-swap-selected', selectedSeats.indexOf(coord) >= 0);
      });
    }

    if (editorDetails && seatASelect && seatBSelect) {
      root.addEventListener('click', function (event) {
        if (!editorDetails.open) {
          return;
        }
        if (event.target && event.target.closest('label, input, button, a, select')) {
          return;
        }
        var tile = event.target ? event.target.closest('[data-seat-coord]') : null;
        if (!tile) {
          return;
        }
        var coord = tile.getAttribute('data-seat-coord');
        if (!coord) {
          return;
        }
        var idx = selectedSeats.indexOf(coord);
        if (idx >= 0) {
          selectedSeats.splice(idx, 1);
        } else {
          if (selectedSeats.length >= 2) {
            selectedSeats.shift();
          }
          selectedSeats.push(coord);
        }
        if (selectedSeats.length >= 1) {
          seatASelect.value = selectedSeats[0];
        }
        if (selectedSeats.length >= 2) {
          seatBSelect.value = selectedSeats[1];
        }
        syncSwapHighlights();
      });
    }

    updateSummary();
  }

  window.__hydrogenInit_seatingChart = initSeatingChart;
  document.addEventListener('hydrogen:load', initSeatingChart);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initSeatingChart);
  } else {
    initSeatingChart();
  }
})();
