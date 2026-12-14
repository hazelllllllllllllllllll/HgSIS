/* Broadsheet (broadsheet) progressive chrome enhancement.
   Strict CSP hygiene: zero inline style mutations (classes, hidden, open, aria-*, tabindex only). */
(function () {
  'use strict';

  var body = document.body;
  if (!body || !body.classList.contains('skin--broadsheet')) {
    return;
  }

  /* ---- 1. Dual-Track Domain Switching (Track A tabs -> Track B module strips) ---- */

  var domainTabs = Array.prototype.slice.call(document.querySelectorAll('[data-brd-domain]'));
  var moduleGroups = Array.prototype.slice.call(document.querySelectorAll('[data-brd-group]'));

  function activateDomain(areaId) {
    if (!areaId) {
      return;
    }
    domainTabs.forEach(function (tab) {
      var match = tab.getAttribute('data-brd-domain') === areaId;
      tab.classList.toggle('is-active', match);
      tab.setAttribute('aria-selected', match ? 'true' : 'false');
      tab.setAttribute('tabindex', match ? '0' : '-1');
    });
    moduleGroups.forEach(function (group) {
      var match = group.getAttribute('data-brd-group') === areaId;
      group.hidden = !match;
    });
  }

  domainTabs.forEach(function (tab, index) {
    tab.addEventListener('click', function () {
      activateDomain(tab.getAttribute('data-brd-domain'));
    });

    tab.addEventListener('keydown', function (event) {
      var key = event.key;
      var nextIndex = -1;
      if (key === 'ArrowRight') {
        nextIndex = (index + 1) % domainTabs.length;
      } else if (key === 'ArrowLeft') {
        nextIndex = (index - 1 + domainTabs.length) % domainTabs.length;
      } else if (key === 'Home') {
        nextIndex = 0;
      } else if (key === 'End') {
        nextIndex = domainTabs.length - 1;
      }
      if (nextIndex !== -1) {
        event.preventDefault();
        var nextTab = domainTabs[nextIndex];
        activateDomain(nextTab.getAttribute('data-brd-domain'));
        nextTab.focus();
      }
    });
  });

  /* ---- 2. Mutual Exclusivity & Dismiss Choreography for Disclosures & Account Menu ---- */

  var sheetMenus = Array.prototype.slice.call(document.querySelectorAll('details.brd-sheet-menu'));
  var accountDetails = document.querySelector('[data-b3c-account]');
  var allDisclosures = accountDetails ? sheetMenus.concat([accountDetails]) : sheetMenus.slice();

  allDisclosures.forEach(function (disclosure) {
    disclosure.addEventListener('toggle', function () {
      if (!disclosure.open) {
        return;
      }
      allDisclosures.forEach(function (other) {
        if (other !== disclosure && other.open) {
          other.open = false;
        }
      });
    });
  });

  if (sheetMenus.length > 0) {
    document.addEventListener('click', function (event) {
      sheetMenus.forEach(function (menu) {
        if (menu.open && !menu.contains(event.target)) {
          menu.open = false;
        }
      });
    });

    document.addEventListener('keydown', function (event) {
      if (event.key !== 'Escape') {
        return;
      }
      sheetMenus.forEach(function (menu) {
        if (menu.open) {
          menu.open = false;
          var summary = menu.querySelector('summary');
          if (summary && typeof summary.focus === 'function') {
            summary.focus();
          }
        }
      });
    });
  }
})();
