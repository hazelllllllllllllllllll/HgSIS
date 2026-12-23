/* Admissions Lottery progressive enhancements. Pure DOM APIs only; strict CSP compliant. */
(function () {
  'use strict';

  var HEX_64 = /^[0-9a-f]{64}$/i;

  function announce(message) {
    var region = document.querySelector('[data-lottery-live]');
    if (!region) {
      return;
    }
    region.textContent = '';
    window.setTimeout(function () {
      region.textContent = message;
    }, 20);
  }

  function bindCopyButtons() {
    var buttons = document.querySelectorAll('[data-lottery-copy]');
    Array.prototype.forEach.call(buttons, function (btn) {
      if (btn.getAttribute('data-lottery-bound') === '1') {
        return;
      }
      btn.setAttribute('data-lottery-bound', '1');
      btn.addEventListener('click', function () {
        var targetId = btn.getAttribute('data-lottery-copy');
        var source = targetId ? document.getElementById(targetId) : null;
        var text = source ? (source.textContent || '').trim() : '';
        if (!text) {
          return;
        }
        var label = btn.getAttribute('data-lottery-copy-label') || 'Value';
        if (navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
          navigator.clipboard.writeText(text).then(function () {
            btn.textContent = 'Copied';
            announce(label + ' copied to clipboard.');
            window.setTimeout(function () {
              btn.textContent = 'Copy';
            }, 2000);
          }).catch(function () {
            announce('Select and copy ' + label + ' manually.');
          });
        } else {
          announce('Select and copy ' + label + ' manually.');
        }
      });
    });
  }

  function bindCodeNormalizers() {
    var inputs = document.querySelectorAll('[data-lottery-code-input]');
    Array.prototype.forEach.call(inputs, function (input) {
      if (input.getAttribute('data-lottery-bound') === '1') {
        return;
      }
      input.setAttribute('data-lottery-bound', '1');
      input.addEventListener('blur', function () {
        if (typeof input.value === 'string') {
          input.value = input.value.trim().toUpperCase();
        }
      });
    });
  }

  function bindSeedInputs() {
    var inputs = document.querySelectorAll('[data-lottery-seed-input]');
    Array.prototype.forEach.call(inputs, function (input) {
      if (input.getAttribute('data-lottery-bound') === '1') {
        return;
      }
      input.setAttribute('data-lottery-bound', '1');
      var meterId = input.getAttribute('data-lottery-seed-meter');
      var meter = meterId ? document.getElementById(meterId) : null;

      function updateMeter() {
        if (!meter) {
          return;
        }
        var val = (input.value || '').trim();
        meter.classList.remove('is-valid', 'is-invalid');
        if (val.length === 0) {
          meter.textContent = 'Enter the 64-character hexadecimal seed escrowed at commitment.';
          return;
        }
        if (HEX_64.test(val)) {
          meter.classList.add('is-valid');
          meter.textContent = '64 / 64 valid hex characters.';
        } else {
          meter.classList.add('is-invalid');
          meter.textContent = val.length + ' / 64 hex characters (must be 64 hexadecimal characters 0-9, a-f).';
        }
      }

      input.addEventListener('input', updateMeter);
      input.addEventListener('blur', function () {
        if (typeof input.value === 'string') {
          input.value = input.value.trim().toLowerCase();
        }
        updateMeter();
      });
      updateMeter();
    });
  }

  function init() {
    bindCopyButtons();
    bindCodeNormalizers();
    bindSeedInputs();
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
  document.addEventListener('hydrogen:load', init);
})();
