/* Administrative Suite (orbit) progressive chrome enhancement.
   Strict CSP hygiene: zero inline style mutations (classes, hidden, aria-*, and data-* only). */
(function () {
  'use strict';

  var body = document.body;
  if (!body || !body.classList.contains('skin--orbit')) {
    return;
  }

  var STORAGE_COMPRESS = 'hydrogen_orbit_compressed';
  var STORAGE_DOCK = 'hydrogen_orbit_docked';
  var HOVER_INTENT_MS = 55;

  function safeGet(store, key) {
    try { return store ? store.getItem(key) : null; } catch (e) { return null; }
  }

  function safeSet(store, key, value) {
    try { if (store) { store.setItem(key, value); } } catch (e) { /* ignore storage restrictions */ }
  }

  /* ---- 1. Mutual-exclusivity popovers (Mega-Menu, Favorites, Workspaces, Account) ---- */

  var triggers = Array.prototype.slice.call(document.querySelectorAll('[data-orbit-popover-trigger]'));
  var popovers = {};
  Array.prototype.forEach.call(document.querySelectorAll('[data-orbit-popover]'), function (el) {
    popovers[el.getAttribute('data-orbit-popover')] = el;
  });
  var accountDetails = document.querySelector('[data-b3c-account]');
  var activePopoverName = null;
  var lastTriggerEl = null;

  function setTriggerExpanded(name, expanded) {
    triggers.forEach(function (btn) {
      if (btn.getAttribute('data-orbit-popover-trigger') === name) {
        btn.setAttribute('aria-expanded', expanded ? 'true' : 'false');
      }
    });
  }

  function closeAllPopovers(restoreFocus) {
    Object.keys(popovers).forEach(function (name) {
      var panel = popovers[name];
      panel.classList.remove('is-open');
      panel.hidden = true;
      setTriggerExpanded(name, false);
    });
    if (accountDetails && accountDetails.open) {
      accountDetails.open = false;
    }
    var triggerToFocus = restoreFocus ? lastTriggerEl : null;
    activePopoverName = null;
    lastTriggerEl = null;
    if (triggerToFocus && typeof triggerToFocus.focus === 'function') {
      triggerToFocus.focus();
    }
  }

  function openPopover(name, triggerEl) {
    var panel = popovers[name];
    if (!panel) { return; }
    if (activePopoverName === name) {
      closeAllPopovers(false);
      return;
    }
    closeAllPopovers(false);
    panel.hidden = false;
    panel.classList.add('is-open');
    setTriggerExpanded(name, true);
    activePopoverName = name;
    lastTriggerEl = triggerEl || document.querySelector('[data-orbit-popover-trigger="' + name + '"]');
  }

  triggers.forEach(function (btn) {
    btn.addEventListener('click', function (event) {
      event.stopPropagation();
      var name = btn.getAttribute('data-orbit-popover-trigger');
      var wasOpen = activePopoverName === name;
      openPopover(name, btn);
      if (!wasOpen && name === 'megamenu') {
        focusActiveAreaTab();
      }
    });
  });

  if (accountDetails) {
    accountDetails.addEventListener('toggle', function () {
      if (accountDetails.open && activePopoverName) {
        Object.keys(popovers).forEach(function (name) {
          popovers[name].classList.remove('is-open');
          popovers[name].hidden = true;
          setTriggerExpanded(name, false);
        });
        activePopoverName = null;
      }
    });
  }

  Array.prototype.forEach.call(document.querySelectorAll('[data-orbit-popover-close]'), function (btn) {
    btn.addEventListener('click', function () {
      closeAllPopovers(true);
    });
  });

  document.addEventListener('click', function (event) {
    if (!activePopoverName) { return; }
    var panel = popovers[activePopoverName];
    if (panel && panel.contains(event.target)) { return; }
    var hitTrigger = triggers.some(function (t) { return t.contains(event.target); });
    var crumb = document.querySelector('[data-orbit-open-area]');
    if (hitTrigger || (crumb && crumb.contains(event.target))) { return; }
    closeAllPopovers(false);
  });

  document.addEventListener('keydown', function (event) {
    if (event.key === 'Escape' && activePopoverName) {
      event.preventDefault();
      closeAllPopovers(true);
      return;
    }
    if (event.altKey && !event.ctrlKey && !event.metaKey && !event.shiftKey &&
        (event.key === 'm' || event.key === 'M')) {
      var mm = popovers.megamenu;
      if (!mm) { return; }
      event.preventDefault();
      var menuTrigger = document.querySelector('[data-orbit-popover-trigger="megamenu"]');
      if (activePopoverName === 'megamenu') {
        closeAllPopovers(true);
      } else {
        openPopover('megamenu', menuTrigger);
        focusActiveAreaTab();
      }
    }
  });

  /* ---- 2. 3-Column Mega-Menu: 55ms hover-intent, breadcrumb jump & arrow-key choreography ---- */

  var megaMenu = popovers.megamenu;
  var areaTabs = megaMenu ? Array.prototype.slice.call(megaMenu.querySelectorAll('[data-orbit-area-tab]')) : [];
  var areaPanes = megaMenu ? Array.prototype.slice.call(megaMenu.querySelectorAll('[data-orbit-area-pane]')) : [];
  var hoverTimer = null;

  function activateArea(areaId) {
    if (!megaMenu || !areaId) { return; }
    megaMenu.setAttribute('data-orbit-active-area', areaId);
    areaTabs.forEach(function (tab) {
      var match = tab.getAttribute('data-orbit-area-tab') === areaId;
      tab.classList.toggle('is-active', match);
      tab.setAttribute('aria-selected', match ? 'true' : 'false');
    });
    areaPanes.forEach(function (pane) {
      var match = pane.getAttribute('data-orbit-area-pane') === areaId;
      pane.hidden = !match;
    });
  }

  function focusActiveAreaTab() {
    if (!megaMenu) { return; }
    var currentId = megaMenu.getAttribute('data-orbit-active-area');
    var activeTab = areaTabs.filter(function (t) { return t.getAttribute('data-orbit-area-tab') === currentId; })[0] || areaTabs[0];
    if (activeTab) { activeTab.focus(); }
  }

  areaTabs.forEach(function (tab) {
    var areaId = tab.getAttribute('data-orbit-area-tab');
    tab.addEventListener('click', function () {
      if (hoverTimer) { window.clearTimeout(hoverTimer); hoverTimer = null; }
      activateArea(areaId);
    });
    tab.addEventListener('mouseenter', function () {
      if (hoverTimer) { window.clearTimeout(hoverTimer); }
      hoverTimer = window.setTimeout(function () {
        activateArea(areaId);
        hoverTimer = null;
      }, HOVER_INTENT_MS);
    });
    tab.addEventListener('mouseleave', function () {
      if (hoverTimer) { window.clearTimeout(hoverTimer); hoverTimer = null; }
    });
  });

  var crumbBtn = document.querySelector('[data-orbit-open-area]');
  if (crumbBtn && megaMenu) {
    crumbBtn.addEventListener('click', function (event) {
      event.stopPropagation();
      var areaId = crumbBtn.getAttribute('data-orbit-open-area');
      activateArea(areaId);
      openPopover('megamenu', crumbBtn);
      focusActiveAreaTab();
    });
  }

  if (megaMenu) {
    megaMenu.addEventListener('keydown', function (event) {
      var key = event.key;
      if (key !== 'ArrowDown' && key !== 'ArrowUp' && key !== 'ArrowRight' && key !== 'ArrowLeft') {
        return;
      }
      var target = event.target;
      var activePane = areaPanes.filter(function (p) { return !p.hidden; })[0];
      var col2Links = activePane ? Array.prototype.slice.call(activePane.querySelectorAll('.orbit-mm-col2 .orbit-mm-link')) : [];
      var col3Links = activePane ? Array.prototype.slice.call(activePane.querySelectorAll('.orbit-mm-col3 .orbit-mm-link')) : [];

      var col1Index = areaTabs.indexOf(target);
      var col2Index = col2Links.indexOf(target);
      var col3Index = col3Links.indexOf(target);

      if (col1Index !== -1) {
        if (key === 'ArrowDown' || key === 'ArrowUp') {
          event.preventDefault();
          var next1 = (col1Index + (key === 'ArrowDown' ? 1 : -1) + areaTabs.length) % areaTabs.length;
          activateArea(areaTabs[next1].getAttribute('data-orbit-area-tab'));
          areaTabs[next1].focus();
        } else if (key === 'ArrowRight' && col2Links.length > 0) {
          event.preventDefault();
          col2Links[0].focus();
        }
      } else if (col2Index !== -1) {
        if (key === 'ArrowDown' || key === 'ArrowUp') {
          event.preventDefault();
          var next2 = (col2Index + (key === 'ArrowDown' ? 1 : -1) + col2Links.length) % col2Links.length;
          col2Links[next2].focus();
        } else if (key === 'ArrowLeft') {
          event.preventDefault();
          focusActiveAreaTab();
        } else if (key === 'ArrowRight' && col3Links.length > 0) {
          event.preventDefault();
          col3Links[0].focus();
        }
      } else if (col3Index !== -1) {
        if (key === 'ArrowDown' || key === 'ArrowUp') {
          event.preventDefault();
          var next3 = (col3Index + (key === 'ArrowDown' ? 1 : -1) + col3Links.length) % col3Links.length;
          col3Links[next3].focus();
        } else if (key === 'ArrowLeft') {
          event.preventDefault();
          if (col2Links.length > 0) {
            col2Links[0].focus();
          } else {
            focusActiveAreaTab();
          }
        }
      }
    });
  }

  /* ---- 3. Compress & Dock mode toggles (localStorage, class-only) ---- */

  var compressBtn = document.querySelector('[data-orbit-compress]');
  var dockBtn = document.querySelector('[data-orbit-dock]');

  function applyToggle(className, button, active) {
    body.classList.toggle(className, active);
    if (button) {
      button.setAttribute('aria-pressed', active ? 'true' : 'false');
    }
  }

  if (compressBtn) {
    var savedCompress = safeGet(window.localStorage, STORAGE_COMPRESS) === '1';
    applyToggle('orbit-compressed', compressBtn, savedCompress);
    compressBtn.addEventListener('click', function () {
      var next = !body.classList.contains('orbit-compressed');
      applyToggle('orbit-compressed', compressBtn, next);
      safeSet(window.localStorage, STORAGE_COMPRESS, next ? '1' : '0');
    });
  }

  if (dockBtn) {
    var savedDock = safeGet(window.localStorage, STORAGE_DOCK) === '1';
    applyToggle('orbit-docked', dockBtn, savedDock);
    dockBtn.addEventListener('click', function () {
      var next = !body.classList.contains('orbit-docked');
      applyToggle('orbit-docked', dockBtn, next);
      safeSet(window.localStorage, STORAGE_DOCK, next ? '1' : '0');
    });
  }

  /* ---- 4. Print Screen ---- */

  var printBtn = document.querySelector('[data-orbit-print]');
  if (printBtn) {
    printBtn.addEventListener('click', function () {
      window.print();
    });
  }

  /* ---- 5. Dense data table row selection & Up/Down keyboard focus ---- */

  var tables = document.querySelectorAll('#page-content .admin-list__table, #page-content .b3c-table-wide');
  Array.prototype.forEach.call(tables, function (table) {
    var tbody = table.querySelector('tbody');
    if (!tbody) { return; }
    tbody.addEventListener('click', function (event) {
      var row = event.target && event.target.closest ? event.target.closest('tr') : null;
      if (!row || row.parentElement !== tbody) { return; }
      Array.prototype.forEach.call(tbody.querySelectorAll('tr.is-row-selected'), function (other) {
        if (other !== row) { other.classList.remove('is-row-selected'); }
      });
      row.classList.add('is-row-selected');
    });
    tbody.addEventListener('keydown', function (event) {
      if (event.key !== 'ArrowDown' && event.key !== 'ArrowUp') { return; }
      var row = event.target && event.target.closest ? event.target.closest('tr') : null;
      if (!row || row.parentElement !== tbody) { return; }
      var rows = Array.prototype.slice.call(tbody.querySelectorAll('tr'));
      var idx = rows.indexOf(row);
      var nextIdx = idx + (event.key === 'ArrowDown' ? 1 : -1);
      if (nextIdx >= 0 && nextIdx < rows.length) {
        event.preventDefault();
        rows[nextIdx].setAttribute('tabindex', '-1');
        rows[nextIdx].focus();
        rows[nextIdx].classList.add('is-row-selected');
        row.classList.remove('is-row-selected');
      }
    });
  });
})();
