/* Hydrogen Kiosk Station client enhancements (strict CSP: zero inline styles or eval). */
(function () {
  'use strict';

  function updateClock() {
    var clockEl = document.querySelector('[data-kiosk-clock]');
    if (!clockEl) { return; }
    var now = new Date();
    clockEl.textContent = now.toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
  }

  function bindPairingInput() {
    var input = document.querySelector('[data-kiosk-pairing-input]');
    if (!input) { return; }
    input.addEventListener('input', function () {
      var clean = input.value.toUpperCase().replace(/[^A-Z0-9]/g, '').slice(0, 6);
      input.value = clean.length > 3 ? clean.slice(0, 3) + '-' + clean.slice(3) : clean;
    });
  }

  function scheduleAutoRefresh() {
    var seconds = parseInt(document.body.getAttribute('data-kiosk-autorefresh') || '0', 10);
    if (seconds > 0) {
      window.setInterval(function () {
        if (!document.hidden && !document.querySelector('.ksk-unpair[open]')) {
          window.location.reload();
        }
      }, seconds * 1000);
    }
  }

  updateClock();
  window.setInterval(updateClock, 15000);
  bindPairingInput();
  scheduleAutoRefresh();
})();
