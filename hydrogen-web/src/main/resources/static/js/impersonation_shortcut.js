/* Keyboard shortcut (Ctrl+Shift+U / Cmd+Shift+U) to open Admin Impersonation ("View As"). */
(function () {
  'use strict';

  if (window.__hydrogenBound_impersonationShortcut) {
    return;
  }
  window.__hydrogenBound_impersonationShortcut = true;

  document.addEventListener('keydown', function (event) {
    if (event.defaultPrevented) {
      return;
    }
    var chord = (event.ctrlKey || event.metaKey) && event.shiftKey && !event.altKey &&
      (event.key === 'u' || event.key === 'U');
    if (!chord) {
      return;
    }
    event.preventDefault();
    if (window.location.pathname === '/district/impersonate') {
      var searchInput = document.getElementById('imp-search');
      if (searchInput) {
        searchInput.focus();
        searchInput.select();
      }
      return;
    }
    window.location.assign('/district/impersonate');
  });
})();
