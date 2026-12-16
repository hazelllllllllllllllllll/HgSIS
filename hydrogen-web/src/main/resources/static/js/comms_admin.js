/* Progressive enhancement for read-only webhook URL copy controls on /district/communications.
   Zero inline handlers, zero style mutations, zero network requests. */
(function () {
  'use strict';

  if (window.__hydrogenBound_commsAdmin) {
    if (typeof window.__hydrogenInit_commsAdmin === 'function') {
      window.__hydrogenInit_commsAdmin();
    }
    return;
  }
  window.__hydrogenBound_commsAdmin = true;

  function announce(targetId, text) {
    var status = document.querySelector('[data-copy-status="' + targetId + '"]');
    if (status) {
      status.textContent = text;
    }
  }

  document.addEventListener('click', function (event) {
    var button = event.target && event.target.closest ? event.target.closest('[data-copy-target]') : null;
    if (!button) {
      return;
    }
    var targetId = button.getAttribute('data-copy-target');
    if (!targetId) {
      return;
    }
    var input = document.getElementById(targetId);
    if (!input || typeof input.value !== 'string') {
      return;
    }
    if (navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
      navigator.clipboard.writeText(input.value).then(
        function () {
          announce(targetId, 'Webhook URL copied to clipboard.');
        },
        function () {
          input.focus();
          input.select();
          announce(targetId, 'Webhook URL selected. Copy using your browser shortcut.');
        }
      );
      return;
    }
    input.focus();
    input.select();
    announce(targetId, 'Webhook URL selected. Copy using your browser shortcut.');
  });

  function initCommsAdmin() {
    // Delegated click handler on document handles newly swapped webhook copy controls automatically.
  }

  window.__hydrogenInit_commsAdmin = initCommsAdmin;
  document.addEventListener('hydrogen:load', initCommsAdmin);
})();
