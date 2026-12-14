/* Atlas (atlas) progressive chrome enhancement.
   Strict CSP hygiene: zero inline style mutations (classes, hidden, aria-*, and data-* only). */
(function () {
  'use strict';

  var body = document.body;
  if (!body || !body.classList.contains('skin--atlas')) {
    return;
  }

  var STORAGE_SHELF = 'hydrogen_atlas_shelf';

  function safeGet(key) {
    try {
      return window.localStorage ? window.localStorage.getItem(key) : null;
    } catch (e) {
      return null;
    }
  }

  function safeSet(key, value) {
    try {
      if (window.localStorage) {
        window.localStorage.setItem(key, value);
      }
    } catch (e) {
      /* ignore storage restrictions */
    }
  }

  /* ---- 1. Collapsible Module Shelf (persisted in localStorage) ---- */

  var shelfToggle = document.querySelector('[data-atl-shelf-toggle]');
  var shelf = document.querySelector('[data-atl-shelf]');

  function setCollapsed(collapsed, persist) {
    body.classList.toggle('is-atlas-collapsed', collapsed);
    if (shelf) {
      shelf.setAttribute('aria-hidden', collapsed ? 'true' : 'false');
    }
    if (shelfToggle) {
      shelfToggle.setAttribute('aria-expanded', collapsed ? 'false' : 'true');
      shelfToggle.setAttribute('aria-label', collapsed ? 'Expand module shelf' : 'Collapse module shelf');
      shelfToggle.setAttribute('data-tooltip', collapsed ? 'Expand shelf' : 'Collapse shelf');
      var glyph = shelfToggle.querySelector('.icon');
      if (glyph && window.L24Icon) {
        window.L24Icon.set(glyph, collapsed ? 'chevron_right' : 'menu_open');
      }
    }
    if (persist) {
      safeSet(STORAGE_SHELF, collapsed ? 'collapsed' : 'expanded');
    }
  }

  if (shelfToggle && shelf) {
    var savedCollapsed = safeGet(STORAGE_SHELF) === 'collapsed';
    setCollapsed(savedCollapsed, false);

    shelfToggle.addEventListener('click', function () {
      var nextCollapsed = !body.classList.contains('is-atlas-collapsed');
      setCollapsed(nextCollapsed, true);
    });
  }

  /* ---- 2. Domain Spine Switching + "All areas" Toggle ---- */

  var nav = document.querySelector('.atl-nav');
  var domainBtns = Array.prototype.slice.call(document.querySelectorAll('[data-atl-domain]'));
  var groups = Array.prototype.slice.call(document.querySelectorAll('[data-atl-group]'));
  var allToggle = document.querySelector('[data-atl-all-toggle]');

  if (domainBtns.length > 0 && groups.length > 0) {
    var initialAreaId = (nav && nav.getAttribute('data-atl-active-area')) ||
      domainBtns[0].getAttribute('data-atl-domain');
    var currentDomain = initialAreaId;
    var showAllAreas = false;

    function renderGroups() {
      groups.forEach(function (group) {
        var groupId = group.getAttribute('data-atl-group');
        if (showAllAreas) {
          group.hidden = (groupId === 'workspaces');
        } else {
          group.hidden = (groupId !== currentDomain);
        }
      });

      domainBtns.forEach(function (btn) {
        var id = btn.getAttribute('data-atl-domain');
        var active = !showAllAreas && id === currentDomain;
        btn.classList.toggle('is-active', active);
        btn.setAttribute('aria-pressed', active ? 'true' : 'false');
      });

      if (allToggle) {
        allToggle.classList.toggle('is-active', showAllAreas);
        allToggle.setAttribute('aria-pressed', showAllAreas ? 'true' : 'false');
      }
    }

    function activateDomain(domainId, expandIfCollapsed) {
      if (!domainId) {
        return;
      }
      currentDomain = domainId;
      showAllAreas = false;
      if (expandIfCollapsed && body.classList.contains('is-atlas-collapsed')) {
        setCollapsed(false, true);
      }
      renderGroups();
    }

    domainBtns.forEach(function (btn, index) {
      var domainId = btn.getAttribute('data-atl-domain');

      btn.addEventListener('click', function () {
        activateDomain(domainId, true);
      });

      btn.addEventListener('keydown', function (event) {
        var key = event.key;
        var nextIndex = -1;
        if (key === 'ArrowDown') {
          nextIndex = (index + 1) % domainBtns.length;
        } else if (key === 'ArrowUp') {
          nextIndex = (index - 1 + domainBtns.length) % domainBtns.length;
        } else if (key === 'Home') {
          nextIndex = 0;
        } else if (key === 'End') {
          nextIndex = domainBtns.length - 1;
        }
        if (nextIndex !== -1) {
          event.preventDefault();
          var targetBtn = domainBtns[nextIndex];
          targetBtn.focus();
          if (!body.classList.contains('is-atlas-collapsed')) {
            activateDomain(targetBtn.getAttribute('data-atl-domain'), false);
          }
        }
      });
    });

    if (allToggle) {
      allToggle.addEventListener('click', function () {
        showAllAreas = !showAllAreas;
        if (!showAllAreas && currentDomain === 'workspaces') {
          currentDomain = initialAreaId;
        }
        renderGroups();
      });
    }

    /* Initial progressive state: focus active domain (without JS all area groups remain visible). */
    renderGroups();
  }
})();
