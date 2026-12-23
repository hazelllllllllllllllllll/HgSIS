/* Digital Hall Pass live countdown and overdue badge updater.
   Pure vanilla JS, zero external dependencies, strict CSP-nonce safe, zero inline styles.
   Updates elements carrying data-expected-return-epoch using textContent and CSS classes only. */
(function () {
  'use strict';

  if (window.__hydrogenBound_hallpassTimer) {
    if (typeof window.__hydrogenInit_hallpassTimer === 'function') {
      window.__hydrogenInit_hallpassTimer();
    }
    return;
  }
  window.__hydrogenBound_hallpassTimer = true;

  var WARN_THRESHOLD_SECONDS = 120;
  var activeTimerId = null;

  function pad2(n) {
    return n < 10 ? '0' + String(n) : String(n);
  }

  function formatDuration(totalSeconds) {
    var abs = Math.max(0, Math.floor(totalSeconds));
    var hours = Math.floor(abs / 3600);
    var mins = Math.floor((abs % 3600) / 60);
    var secs = abs % 60;
    if (hours > 0) {
      return String(hours) + ':' + pad2(mins) + ':' + pad2(secs);
    }
    return pad2(mins) + ':' + pad2(secs);
  }

  function updateTimers() {
    var nowSec = Math.floor(Date.now() / 1000);
    var nodes = document.querySelectorAll('[data-expected-return-epoch]');
    var overdueCount = 0;

    for (var i = 0; i < nodes.length; i++) {
      var el = nodes[i];
      var raw = el.getAttribute('data-expected-return-epoch');
      var targetSec = parseInt(raw, 10);
      if (isNaN(targetSec) || targetSec <= 0) {
        continue;
      }

      var delta = targetSec - nowSec;
      var isOverdue = delta < 0;
      var isWarn = !isOverdue && delta <= WARN_THRESHOLD_SECONDS;

      if (isOverdue) {
        overdueCount++;
        el.textContent = 'Overdue +' + formatDuration(-delta);
      } else {
        el.textContent = formatDuration(delta) + ' left';
      }

      el.classList.toggle('hp-timer--overdue', isOverdue);
      el.classList.toggle('hp-timer--warn', isWarn);
      el.classList.toggle('hp-timer--ok', !isOverdue && !isWarn);

      var row = el.closest('[data-hp-pass-row]');
      if (row) {
        row.classList.toggle('hp-row--overdue', isOverdue);
        row.classList.toggle('hp-kiosk-pass--overdue', isOverdue && row.classList.contains('hp-kiosk-pass'));
        var statusChip = row.querySelector('[data-hp-status-chip]');
        if (statusChip && isOverdue && statusChip.getAttribute('data-hp-status') === 'active') {
          statusChip.textContent = 'Overdue';
          statusChip.setAttribute('data-hp-status', 'overdue');
          statusChip.classList.remove('b3c-chip--ok');
          statusChip.classList.add('b3c-chip--alert');
        }
      }
    }

    var elapsedNodes = document.querySelectorAll('[data-issued-at-epoch]');
    for (var j = 0; j < elapsedNodes.length; j++) {
      var elNode = elapsedNodes[j];
      var issuedSec = parseInt(elNode.getAttribute('data-issued-at-epoch'), 10);
      if (!isNaN(issuedSec) && issuedSec > 0) {
        var elapsed = Math.max(0, nowSec - issuedSec);
        elNode.textContent = formatDuration(elapsed) + ' out';
      }
    }

    var overdueCounter = document.querySelector('[data-hp-overdue-count]');
    if (overdueCounter && nodes.length > 0) {
      overdueCounter.textContent = String(overdueCount);
    }
  }

  function wireStudentQuickFilter() {
    var filterInput = document.querySelector('[data-hp-student-filter]');
    var studentSelect = document.querySelector('[data-hp-student-select]');
    if (!filterInput || !studentSelect) {
      return;
    }

    var allOptions = [];
    for (var i = 0; i < studentSelect.options.length; i++) {
      var opt = studentSelect.options[i];
      allOptions.push({
        value: opt.value,
        text: opt.textContent || '',
        searchText: (opt.getAttribute('data-search') || opt.textContent || '').toLowerCase()
      });
    }

    filterInput.addEventListener('input', function () {
      var query = filterInput.value.trim().toLowerCase();
      var currentVal = studentSelect.value;
      while (studentSelect.firstChild) {
        studentSelect.removeChild(studentSelect.firstChild);
      }
      var matched = 0;
      for (var k = 0; k < allOptions.length; k++) {
        var item = allOptions[k];
        if (item.value === '' || query === '' || item.searchText.indexOf(query) !== -1) {
          var option = document.createElement('option');
          option.value = item.value;
          option.textContent = item.text;
          if (item.value === currentVal) {
            option.selected = true;
          }
          studentSelect.appendChild(option);
          if (item.value !== '') {
            matched++;
          }
        }
      }
      if (matched === 1 && studentSelect.options.length === 2 && studentSelect.options[0].value === '') {
        studentSelect.selectedIndex = 1;
      }
    });
  }

  function stopTimers() {
    if (activeTimerId !== null) {
      window.clearInterval(activeTimerId);
      activeTimerId = null;
    }
  }

  function boot() {
    stopTimers();
    var hasTimers = Boolean(
      document.querySelector('[data-expected-return-epoch]') ||
      document.querySelector('[data-issued-at-epoch]')
    );
    if (hasTimers) {
      updateTimers();
      activeTimerId = window.setInterval(updateTimers, 1000);
      if (window.HydrogenNav && typeof window.HydrogenNav.onCleanup === 'function') {
        window.HydrogenNav.onCleanup(stopTimers);
      }
    }
    wireStudentQuickFilter();
  }

  window.__hydrogenInit_hallpassTimer = boot;
  document.addEventListener('hydrogen:before-swap', stopTimers);
  document.addEventListener('hydrogen:load', boot);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', boot);
  } else {
    boot();
  }
})();
