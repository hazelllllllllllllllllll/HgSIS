/* Orbital Dock (orbital) progressive chrome enhancement.
   Strict CSP hygiene: zero inline style mutations (classes, hidden, aria-*, open, and data-* only). */
(function () {
  'use strict';

  var body = document.body;
  if (!body || !body.classList.contains('skin--orbital')) {
    return;
  }

  var STORAGE_TRAY = 'hydrogen_orbital_tray';

  function safeGet(store, key) {
    try { return store ? store.getItem(key) : null; } catch (e) { return null; }
  }

  function safeSet(store, key, value) {
    try { if (store) { store.setItem(key, value); } } catch (e) { /* ignore storage restrictions */ }
  }

  /* ---- 1. Mutual-exclusivity popovers (.odk-popover & [data-b3c-account]) ---- */

  var popoverDetails = Array.prototype.slice.call(document.querySelectorAll('details.odk-popover'));
  var accountDetails = document.querySelector('details[data-b3c-account]');
  var allDetails = accountDetails ? popoverDetails.concat([accountDetails]) : popoverDetails.slice();

  function closeOtherDetails(except) {
    allDetails.forEach(function (det) {
      if (det !== except && det.open) {
        det.open = false;
      }
    });
  }

  allDetails.forEach(function (det) {
    det.addEventListener('toggle', function () {
      if (det.open) {
        closeOtherDetails(det);
      }
    });
  });

  document.addEventListener('click', function (event) {
    popoverDetails.forEach(function (det) {
      if (det.open && !det.contains(event.target)) {
        det.open = false;
      }
    });
  });

  document.addEventListener('keydown', function (event) {
    if (event.key !== 'Escape') {
      return;
    }
    popoverDetails.forEach(function (det) {
      if (det.open) {
        event.preventDefault();
        det.open = false;
        var summary = det.querySelector('summary');
        if (summary && typeof summary.focus === 'function') {
          summary.focus();
        }
      }
    });
  });

  /* ---- 2. Floating Bottom Dock: Domain Switching, Tray Collapse/Expand & Arrow Keys ---- */

  var dockWrap = document.querySelector('.odk-dock-wrap');
  var tray = document.querySelector('[data-odk-tray]');
  var trayToggle = document.querySelector('[data-odk-tray-toggle]');
  var domainButtons = dockWrap ? Array.prototype.slice.call(dockWrap.querySelectorAll('[data-odk-domain]')) : [];
  var trayGroups = tray ? Array.prototype.slice.call(tray.querySelectorAll('[data-odk-area]')) : [];

  if (!dockWrap || !tray || domainButtons.length === 0) {
    return;
  }

  var activeAreaId = dockWrap.getAttribute('data-odk-active-area') ||
    domainButtons[0].getAttribute('data-odk-domain');
  var trayCollapsed = safeGet(window.localStorage, STORAGE_TRAY) === 'collapsed';

  function syncDockState() {
    body.classList.toggle('odk-tray-collapsed', trayCollapsed);
    tray.hidden = trayCollapsed;
    tray.classList.toggle('is-open', !trayCollapsed);
    dockWrap.setAttribute('data-odk-active-area', activeAreaId);

    domainButtons.forEach(function (btn) {
      var isMatch = btn.getAttribute('data-odk-domain') === activeAreaId;
      btn.classList.toggle('is-active', isMatch);
      btn.setAttribute('aria-pressed', isMatch ? 'true' : 'false');
      btn.setAttribute('aria-expanded', (isMatch && !trayCollapsed) ? 'true' : 'false');
    });

    trayGroups.forEach(function (group) {
      var isMatch = group.getAttribute('data-odk-area') === activeAreaId;
      group.hidden = !isMatch;
    });

    if (trayToggle) {
      trayToggle.setAttribute('aria-expanded', trayCollapsed ? 'false' : 'true');
      trayToggle.setAttribute('aria-label', trayCollapsed ? 'Show module tray' : 'Hide module tray');
    }
  }

  function setTrayCollapsed(collapsed) {
    trayCollapsed = Boolean(collapsed);
    safeSet(window.localStorage, STORAGE_TRAY, trayCollapsed ? 'collapsed' : 'expanded');
    syncDockState();
  }

  function selectDomain(areaId) {
    if (!areaId) {
      return;
    }
    activeAreaId = areaId;
    if (trayCollapsed) {
      trayCollapsed = false;
      safeSet(window.localStorage, STORAGE_TRAY, 'expanded');
    }
    syncDockState();
  }

  domainButtons.forEach(function (btn) {
    btn.addEventListener('click', function () {
      var areaId = btn.getAttribute('data-odk-domain');
      selectDomain(areaId);
    });

    btn.addEventListener('keydown', function (event) {
      var idx = domainButtons.indexOf(btn);
      if (idx === -1) {
        return;
      }
      var nextIdx = -1;
      if (event.key === 'ArrowRight') {
        nextIdx = (idx + 1) % domainButtons.length;
      } else if (event.key === 'ArrowLeft') {
        nextIdx = (idx - 1 + domainButtons.length) % domainButtons.length;
      } else if (event.key === 'Home') {
        nextIdx = 0;
      } else if (event.key === 'End') {
        nextIdx = domainButtons.length - 1;
      } else if (event.key === 'ArrowUp' && !trayCollapsed) {
        var visibleGroup = trayGroups.filter(function (g) { return !g.hidden; })[0];
        var firstItem = visibleGroup ? visibleGroup.querySelector('a, button') : null;
        if (firstItem && typeof firstItem.focus === 'function') {
          event.preventDefault();
          firstItem.focus();
        }
        return;
      } else {
        return;
      }

      event.preventDefault();
      var targetBtn = domainButtons[nextIdx];
      selectDomain(targetBtn.getAttribute('data-odk-domain'));
      targetBtn.focus();
    });
  });

  tray.addEventListener('keydown', function (event) {
    if (event.key === 'ArrowDown') {
      var activeBtn = domainButtons.filter(function (b) {
        return b.getAttribute('data-odk-domain') === activeAreaId;
      })[0];
      if (activeBtn && typeof activeBtn.focus === 'function') {
        event.preventDefault();
        activeBtn.focus();
      }
    }
  });

  if (trayToggle) {
    trayToggle.addEventListener('click', function () {
      setTrayCollapsed(!trayCollapsed);
    });
  }

  syncDockState();
})();
