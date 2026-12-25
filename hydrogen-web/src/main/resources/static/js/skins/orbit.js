/* Administrative Suite (orbit) progressive chrome enhancement.
   Strict CSP hygiene: zero inline style mutations (classes, hidden, aria-*, and data-* only). */
(function () {
  'use strict';

  var body = document.body;
  if (!body || !body.classList.contains('skin--orbit')) {
    return;
  }

  if (window.__hydrogenBound_orbit) {
    if (typeof window.__hydrogenInit_orbit === 'function') {
      window.__hydrogenInit_orbit();
    }
    return;
  }
  window.__hydrogenBound_orbit = true;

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

  var activePopoverName = null;
  var lastTriggerEl = null;

  function getTriggers() {
    return Array.prototype.slice.call(document.querySelectorAll('[data-orbit-popover-trigger]'));
  }

  function getPopoverMap() {
    var map = {};
    Array.prototype.forEach.call(document.querySelectorAll('[data-orbit-popover]'), function (el) {
      map[el.getAttribute('data-orbit-popover')] = el;
    });
    return map;
  }

  function getPopover(name) {
    return name ? document.querySelector('[data-orbit-popover="' + name + '"]') : null;
  }

  function getHeaderDetails() {
    return Array.prototype.slice.call(
      document.querySelectorAll('[data-b3c-account], [data-orbit-reports], [data-orbit-scope-picker]')
    );
  }

  function setTriggerExpanded(name, expanded) {
    getTriggers().forEach(function (btn) {
      if (btn.getAttribute('data-orbit-popover-trigger') === name) {
        btn.setAttribute('aria-expanded', expanded ? 'true' : 'false');
      }
    });
  }

  function resetMegaMenuFilter() {
    var megaMenu = getMegaMenu();
    if (!megaMenu) { return; }
    var filterInput = megaMenu.querySelector('[data-orbit-mm-filter]');
    var resultsBox = megaMenu.querySelector('[data-orbit-mm-results]');
    var grid = megaMenu.querySelector('[data-orbit-mm-grid]');
    if (filterInput && filterInput.value) {
      filterInput.value = '';
    }
    if (resultsBox) {
      resultsBox.hidden = true;
      while (resultsBox.firstChild) {
        resultsBox.removeChild(resultsBox.firstChild);
      }
    }
    if (grid) {
      grid.hidden = false;
    }
  }

  function closeAllPopovers(restoreFocus) {
    resetMegaMenuFilter();
    var popovers = getPopoverMap();
    Object.keys(popovers).forEach(function (name) {
      var panel = popovers[name];
      panel.classList.remove('is-open');
      panel.hidden = true;
      setTriggerExpanded(name, false);
    });
    getHeaderDetails().forEach(function (detailsEl) {
      if (detailsEl && detailsEl.open) {
        detailsEl.open = false;
      }
    });
    var triggerToFocus = restoreFocus ? lastTriggerEl : null;
    activePopoverName = null;
    lastTriggerEl = null;
    if (triggerToFocus && triggerToFocus.isConnected && typeof triggerToFocus.focus === 'function') {
      triggerToFocus.focus();
    }
  }

  function openPopover(name, triggerEl) {
    var panel = getPopover(name);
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

  function bindHeaderDetails() {
    getHeaderDetails().forEach(function (detailsEl) {
      if (detailsEl.getAttribute('data-orbit-details-bound') === '1') { return; }
      detailsEl.setAttribute('data-orbit-details-bound', '1');
      detailsEl.addEventListener('toggle', function () {
        if (!detailsEl.open) { return; }
        getHeaderDetails().forEach(function (other) {
          if (other !== detailsEl && other.open) { other.open = false; }
        });
        if (activePopoverName) {
          var popovers = getPopoverMap();
          Object.keys(popovers).forEach(function (name) {
            popovers[name].classList.remove('is-open');
            popovers[name].hidden = true;
            setTriggerExpanded(name, false);
          });
          activePopoverName = null;
          lastTriggerEl = null;
        }
      });
    });
  }

  /* ---- 2. 3-Column Mega-Menu: 55ms hover-intent, breadcrumb jump & arrow-key choreography ---- */

  var hoverTimer = null;
  var phoneViewportQuery = window.matchMedia ? window.matchMedia('(max-width: 599px)') : null;

  function getMegaMenu() {
    return getPopover('megamenu');
  }

  function getAreaTabs(megaMenu) {
    return megaMenu ? Array.prototype.slice.call(megaMenu.querySelectorAll('[data-orbit-area-tab]')) : [];
  }

  function getAreaPanes(megaMenu) {
    return megaMenu ? Array.prototype.slice.call(megaMenu.querySelectorAll('[data-orbit-area-pane]')) : [];
  }

  function activateArea(areaId) {
    var megaMenu = getMegaMenu();
    if (!megaMenu || !areaId) { return; }
    var areaTabs = getAreaTabs(megaMenu);
    var areaPanes = getAreaPanes(megaMenu);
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
    var megaMenu = getMegaMenu();
    if (!megaMenu) { return; }
    var areaTabs = getAreaTabs(megaMenu);
    var currentId = megaMenu.getAttribute('data-orbit-active-area');
    var activeTab = areaTabs.filter(function (t) { return t.getAttribute('data-orbit-area-tab') === currentId; })[0] || areaTabs[0];
    if (activeTab) { activeTab.focus(); }
  }

  function bindMegaMenuFilter(megaMenu) {
    var filterInput = megaMenu.querySelector('[data-orbit-mm-filter]');
    var resultsBox = megaMenu.querySelector('[data-orbit-mm-results]');
    var grid = megaMenu.querySelector('[data-orbit-mm-grid]');
    if (!filterInput || !resultsBox || !grid) { return; }

    function renderMatches() {
      var q = filterInput.value.trim().toLowerCase();
      while (resultsBox.firstChild) {
        resultsBox.removeChild(resultsBox.firstChild);
      }
      if (!q) {
        resultsBox.hidden = true;
        grid.hidden = false;
        return;
      }
      grid.hidden = true;
      resultsBox.hidden = false;

      var areaLabels = {};
      getAreaTabs(megaMenu).forEach(function (tab) {
        var id = tab.getAttribute('data-orbit-area-tab');
        var lbl = tab.querySelector('.orbit-mm-area__label');
        areaLabels[id] = lbl ? lbl.textContent.trim() : id;
      });

      var seen = {};
      var matches = [];
      getAreaPanes(megaMenu).forEach(function (pane) {
        var areaId = pane.getAttribute('data-orbit-area-pane');
        var areaName = areaLabels[areaId] || areaId || '';
        Array.prototype.forEach.call(pane.querySelectorAll('.orbit-mm-link'), function (a) {
          var href = a.getAttribute('href') || '';
          var label = a.textContent.trim();
          var sectionEl = a.closest('.orbit-mm-section');
          var headingEl = sectionEl ? sectionEl.querySelector('.orbit-mm-heading') : null;
          var sectionName = headingEl ? headingEl.textContent.trim() : '';
          var hay = (label + ' ' + sectionName + ' ' + areaName).toLowerCase();
          if (hay.indexOf(q) !== -1 && !seen[href + '|' + label]) {
            seen[href + '|' + label] = true;
            matches.push({ href: href, label: label, area: areaName });
          }
        });
      });

      if (matches.length === 0) {
        var empty = document.createElement('p');
        empty.className = 'orbit-mm-results__empty';
        empty.textContent = 'No menu items match "' + filterInput.value.trim() + '".';
        resultsBox.appendChild(empty);
        return;
      }

      var list = document.createElement('ul');
      list.className = 'orbit-mm-results__list';
      matches.forEach(function (item) {
        var li = document.createElement('li');
        var link = document.createElement('a');
        link.className = 'orbit-mm-result-link';
        link.setAttribute('href', item.href);
        var labelSpan = document.createElement('span');
        labelSpan.textContent = item.label;
        var areaSpan = document.createElement('span');
        areaSpan.className = 'orbit-mm-result-area';
        areaSpan.textContent = item.area;
        link.appendChild(labelSpan);
        link.appendChild(areaSpan);
        li.appendChild(link);
        list.appendChild(li);
      });
      resultsBox.appendChild(list);
    }

    filterInput.addEventListener('input', renderMatches);
    filterInput.addEventListener('keydown', function (event) {
      if (event.key === 'Escape' && filterInput.value) {
        event.preventDefault();
        event.stopPropagation();
        resetMegaMenuFilter();
      } else if (event.key === 'ArrowDown') {
        var first = resultsBox.querySelector('.orbit-mm-result-link');
        if (first) {
          event.preventDefault();
          first.focus();
        }
      }
    });
  }

  function initMegaMenu() {
    var megaMenu = getMegaMenu();
    if (!megaMenu || megaMenu.getAttribute('data-orbit-mm-bound') === '1') { return; }
    megaMenu.setAttribute('data-orbit-mm-bound', '1');
    bindMegaMenuFilter(megaMenu);

    var areaTabs = getAreaTabs(megaMenu);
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

    megaMenu.addEventListener('keydown', function (event) {
      var key = event.key;
      if (key !== 'ArrowDown' && key !== 'ArrowUp' && key !== 'ArrowRight' && key !== 'ArrowLeft') {
        return;
      }
      var target = event.target;
      var tabs = getAreaTabs(megaMenu);
      var panes = getAreaPanes(megaMenu);
      var activePane = panes.filter(function (p) { return !p.hidden; })[0];
      var col2Links = activePane ? Array.prototype.slice.call(activePane.querySelectorAll('.orbit-mm-col2 .orbit-mm-link')) : [];
      var col3Links = activePane ? Array.prototype.slice.call(activePane.querySelectorAll('.orbit-mm-col3 .orbit-mm-link')) : [];

      var col1Index = tabs.indexOf(target);
      var col2Index = col2Links.indexOf(target);
      var col3Index = col3Links.indexOf(target);

      if (col1Index !== -1) {
        if (key === 'ArrowDown' || key === 'ArrowUp') {
          event.preventDefault();
          var next1 = (col1Index + (key === 'ArrowDown' ? 1 : -1) + tabs.length) % tabs.length;
          activateArea(tabs[next1].getAttribute('data-orbit-area-tab'));
          tabs[next1].focus();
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

  function applyToggle(className, button, active) {
    body.classList.toggle(className, active);
    if (button) {
      button.setAttribute('aria-pressed', active ? 'true' : 'false');
    }
  }

  function syncDensityControls(compact) {
    Array.prototype.forEach.call(document.querySelectorAll('[data-ui-density]'), function (btn) {
      var active = btn.getAttribute('data-ui-density') === (compact ? 'compact' : 'standard');
      btn.setAttribute('aria-pressed', active ? 'true' : 'false');
      btn.classList.toggle('app-button--main', active);
      btn.classList.toggle('app-button--standard', !active);
    });
  }

  function syncDeck2Controls() {
    var compressBtn = document.querySelector('[data-orbit-compress]');
    var savedCompress = safeGet(window.localStorage, STORAGE_COMPRESS) === '1';
    if (compressBtn) {
      applyToggle('orbit-compressed', compressBtn, savedCompress);
      syncDensityControls(savedCompress);
    }

    var dockBtn = document.querySelector('[data-orbit-dock]');
    var savedDock = safeGet(window.localStorage, STORAGE_DOCK) === '1';
    if (dockBtn) {
      applyToggle('orbit-docked', dockBtn, savedDock);
    }
  }

  /* ---- 4. Print Screen & Pop Out Window ---- */

  function openPopoutWindow(url, offsetIndex) {
    var w = Math.min(1220, Math.max(960, Math.round(window.screen.availWidth * 0.78)));
    var h = Math.min(860, Math.max(680, Math.round(window.screen.availHeight * 0.84)));
    var shift = (offsetIndex || 0) * 28;
    var left = Math.max(20, Math.round((window.screen.availWidth - w) / 2) + shift);
    var top = Math.max(20, Math.round((window.screen.availHeight - h) / 2) + shift);
    var features = 'popup=yes,noopener,resizable=yes,scrollbars=yes,width=' + w + ',height=' + h + ',left=' + left + ',top=' + top;
    window.open(url, '_blank', features);
  }

  /* ---- One-time document-level delegation for Deck 2 controls, Popovers, Favorites & Keyboard ---- */

  document.addEventListener('click', function (event) {
    var target = event.target;
    if (!target || !target.closest) {
      if (activePopoverName) { closeAllPopovers(false); }
      return;
    }

    var triggerBtn = target.closest('[data-orbit-popover-trigger]');
    if (triggerBtn) {
      event.stopPropagation();
      var name = triggerBtn.getAttribute('data-orbit-popover-trigger');
      var wasOpen = activePopoverName === name;
      openPopover(name, triggerBtn);
      if (!wasOpen && name === 'megamenu') {
        focusActiveAreaTab();
      }
      return;
    }

    var closeBtn = target.closest('[data-orbit-popover-close]');
    if (closeBtn) {
      closeAllPopovers(true);
      return;
    }

    var crumbBtn = target.closest('.orbit-crumb-btn, [data-orbit-open-area]');
    if (crumbBtn) {
      event.stopPropagation();
      if (phoneViewportQuery && phoneViewportQuery.matches) {
        var phoneMenuBtn = document.querySelector('[data-frame-menu-button]');
        var phoneMenu = document.getElementById('frame-phone-menu');
        if (phoneMenuBtn && phoneMenu) {
          closeAllPopovers(false);
          phoneMenuBtn.click();
          return;
        }
        if (phoneMenu) {
          closeAllPopovers(false);
          var opening = phoneMenu.hidden;
          phoneMenu.hidden = !opening;
          body.classList.toggle('frame-phone-open', opening);
          return;
        }
      }
      if (!getMegaMenu()) { return; }
      var areaId = crumbBtn.getAttribute('data-orbit-open-area');
      activateArea(areaId);
      openPopover('megamenu', crumbBtn);
      focusActiveAreaTab();
      return;
    }

    var compressBtn = target.closest('[data-orbit-compress]');
    if (compressBtn) {
      if (activePopoverName) { closeAllPopovers(false); }
      var nextCompress = !body.classList.contains('orbit-compressed');
      applyToggle('orbit-compressed', compressBtn, nextCompress);
      syncDensityControls(nextCompress);
      safeSet(window.localStorage, STORAGE_COMPRESS, nextCompress ? '1' : '0');
      return;
    }

    var dockBtn = target.closest('[data-orbit-dock]');
    if (dockBtn) {
      if (activePopoverName) { closeAllPopovers(false); }
      var nextDock = !body.classList.contains('orbit-docked');
      applyToggle('orbit-docked', dockBtn, nextDock);
      safeSet(window.localStorage, STORAGE_DOCK, nextDock ? '1' : '0');
      return;
    }

    var printBtn = target.closest('[data-orbit-print]');
    if (printBtn) {
      if (activePopoverName) { closeAllPopovers(false); }
      window.print();
      return;
    }

    var popoutBtn = target.closest('[data-orbit-popout]');
    if (popoutBtn) {
      if (activePopoverName) { closeAllPopovers(false); }
      var popTarget = window.location.href || popoutBtn.getAttribute('data-orbit-popout') || '/home';
      openPopoutWindow(popTarget, 0);
      return;
    }

    if (activePopoverName) {
      var panel = getPopover(activePopoverName);
      if (panel && panel.contains(target)) { return; }
      closeAllPopovers(false);
    }
  });

  /* ---- 4b. Progressive Favorites toggle via fetch() with form-POST fallback ---- */

  if (typeof window.fetch === 'function' &&
      typeof window.FormData === 'function' && typeof window.URLSearchParams === 'function') {
    document.addEventListener('submit', function (event) {
      var form = event.target && event.target.closest
        ? event.target.closest('[data-orbit-fav-form], [data-orbit-fav-toggle], form.orbit-fav-toggle')
        : null;
      if (!form) { return; }
      event.preventDefault();
      if (form.getAttribute('data-orbit-fav-busy') === '1') { return; }
      form.setAttribute('data-orbit-fav-busy', '1');
      var payload = new window.URLSearchParams(new window.FormData(form)).toString();
      window.fetch(form.getAttribute('action') || '/ui/favorites/toggle', {
        method: (form.getAttribute('method') || 'POST').toUpperCase(),
        credentials: 'same-origin',
        headers: {
          'Content-Type': 'application/x-www-form-urlencoded; charset=UTF-8',
          'X-Requested-With': 'fetch',
          'Accept': 'application/json, text/html'
        },
        body: payload
      }).then(function (resp) {
        if (!resp.ok) {
          throw new Error('Favorite toggle failed: ' + resp.status);
        }
        var ct = (resp.headers && resp.headers.get('content-type')) || '';
        if (ct.indexOf('application/json') !== -1) {
          return resp.json().then(function (data) {
            return data && typeof data.pinned === 'boolean' ? data.pinned : null;
          });
        }
        return null;
      }).then(function (serverPinned) {
        var btn = form.querySelector('.orbit-fav-star, button[type="submit"], button');
        if (btn) {
          var wasPinned = btn.getAttribute('aria-pressed') === 'true' || btn.classList.contains('is-pinned');
          var nextPinned = typeof serverPinned === 'boolean' ? serverPinned : !wasPinned;
          btn.setAttribute('aria-pressed', nextPinned ? 'true' : 'false');
          btn.classList.toggle('is-pinned', nextPinned);
          btn.setAttribute('aria-label', nextPinned ? 'Unpin favorite' : 'Pin favorite');
          btn.setAttribute('title', nextPinned ? 'Remove from Favorites' : 'Pin to Favorites');
        }
        form.removeAttribute('data-orbit-fav-busy');
      }).catch(function () {
        form.removeAttribute('data-orbit-fav-busy');
        form.submit();
      });
    });
  }

  document.addEventListener('keydown', function (event) {
    if (event.key === 'Escape' && activePopoverName) {
      event.preventDefault();
      closeAllPopovers(true);
      return;
    }
    if (event.altKey && !event.ctrlKey && !event.metaKey && !event.shiftKey &&
        (event.key === 'm' || event.key === 'M')) {
      var mm = getMegaMenu();
      if (!mm) { return; }
      event.preventDefault();
      var menuTrigger = document.querySelector('[data-orbit-popover-trigger="megamenu"]');
      if (activePopoverName === 'megamenu') {
        closeAllPopovers(true);
      } else {
        openPopover('megamenu', menuTrigger);
        focusActiveAreaTab();
      }
      return;
    }
    if (event.key === 'Escape' && !activePopoverName && getSelectedRows().length > 0) {
      event.preventDefault();
      clearAllSelections();
    }
  });

  /* ---- 5. Dense data table row selection checkboxes & authentic bottom App Bar (l24-ui command bar) ---- */

  var INTERACTIVE_SELECTOR = 'a, button, input, select, textarea, label, summary, [contenteditable="true"]';
  var TABLE_SELECTOR = '#page-content .admin-list__table, #page-content .b3c-table-wide, #page-content .b3c-table';

  function getTables() {
    return document.querySelectorAll(TABLE_SELECTOR);
  }

  function isSelectableRow(el) {
    if (!el || el.tagName !== 'TR' || el.hidden) { return false; }
    if (el.classList.contains('b3c-inline-panel') || el.classList.contains('b3c-inline-subrow')) { return false; }
    if (el.cells && el.cells.length === 1 && el.cells[0].colSpan > 1) { return false; }
    return true;
  }

  function selectableRows(tbody) {
    return Array.prototype.slice.call(tbody.children).filter(isSelectableRow);
  }

  function rowPrimaryLink(row) {
    if (!row) { return null; }
    var firstCellLink = row.querySelector(
      'th:not(.orbit-tick-col) a[href]:not([data-inline-edit-toggle]), td:not(.orbit-tick-col) a[href]:not([data-inline-edit-toggle])'
    );
    if (firstCellLink) { return firstCellLink; }
    return row.querySelector('a[href]:not([data-inline-edit-toggle])');
  }

  function rowInlineEditToggle(row) {
    return row ? row.querySelector('[data-inline-edit-toggle]') : null;
  }

  function rowPrimaryLabel(row) {
    if (!row) { return ''; }
    var link = rowPrimaryLink(row);
    if (link && link.textContent && link.textContent.trim()) {
      return link.textContent.trim();
    }
    var headCell = row.querySelector('th:not(.orbit-tick-col), td:not(.orbit-tick-col)');
    return headCell && headCell.textContent ? headCell.textContent.trim().replace(/\s+/g, ' ') : 'Row';
  }

  function rowEditSummary(row) {
    return row ? row.querySelector('details > summary') : null;
  }

  function rowCheckbox(row) {
    return row ? row.querySelector(':scope > td.orbit-tick-col > input.orbit-tick__input') : null;
  }

  function setRowSelected(row, selected, makeFocusable) {
    row.classList.toggle('is-row-selected', selected);
    row.setAttribute('aria-selected', selected ? 'true' : 'false');
    if (typeof makeFocusable === 'boolean') {
      row.setAttribute('tabindex', makeFocusable ? '0' : '-1');
    }
    var cb = rowCheckbox(row);
    if (cb) {
      cb.checked = selected;
    }
  }

  function syncMasterCheckbox(tbody) {
    if (!tbody) { return; }
    var table = tbody.closest('table');
    if (!table) { return; }
    var master = table.querySelector('thead th.orbit-tick-col > input.orbit-tick__input');
    if (!master) { return; }
    var rows = selectableRows(tbody);
    var count = rows.filter(function (r) { return r.classList.contains('is-row-selected'); }).length;
    master.checked = rows.length > 0 && count === rows.length;
    master.indeterminate = count > 0 && count < rows.length;
  }

  function syncAllMasterCheckboxes() {
    Array.prototype.forEach.call(getTables(), function (tbl) {
      var tb = tbl.querySelector('tbody');
      if (tb) { syncMasterCheckbox(tb); }
    });
  }

  function isRowSelectionDisabled(table) {
    if (!table || table.hasAttribute('data-no-row-select')) { return true; }
    if (table.querySelector('[role="radiogroup"], [data-attendance-row], [data-no-row-select]')) {
      return true;
    }
    return false;
  }

  function canInjectTickColumn(table, tbody) {
    if (isRowSelectionDisabled(table)) { return false; }
    if (table.querySelector('thead th.orbit-tick-col')) { return false; }
    if (table.querySelector('thead input[type="checkbox"], tbody tr > td:first-child input[type="checkbox"], tbody tr > th:first-child input[type="checkbox"]')) {
      return false;
    }
    var thead = table.querySelector('thead');
    if (!thead) { return false; }
    var headRows = thead.querySelectorAll(':scope > tr');
    if (headRows.length !== 1) { return false; }
    if (headRows[0].querySelector('th[colspan], td[colspan]')) { return false; }
    return selectableRows(tbody).length > 0;
  }

  function injectTickColumn(table, tbody) {
    if (!canInjectTickColumn(table, tbody)) { return; }
    var headRow = table.querySelector('thead > tr');
    var th = document.createElement('th');
    th.scope = 'col';
    th.className = 'orbit-tick-col';
    var master = document.createElement('input');
    master.type = 'checkbox';
    master.className = 'app-check__input orbit-tick__input';
    master.setAttribute('aria-label', 'Select all rows');
    master.addEventListener('change', function () {
      if (activeTableTbody && activeTableTbody !== tbody) {
        clearAllSelections();
      }
      var rows = selectableRows(tbody);
      var selectAll = master.checked;
      activeTableTbody = selectAll ? tbody : null;
      lastAnchorRow = selectAll && rows.length > 0 ? rows[0] : null;
      rows.forEach(function (r, idx) {
        setRowSelected(r, selectAll, selectAll && idx === 0);
      });
      syncAppBar();
    });
    th.appendChild(master);
    headRow.insertBefore(th, headRow.firstChild);

    Array.prototype.slice.call(tbody.children).forEach(function (tr) {
      if (tr.tagName !== 'TR') { return; }
      if (!isSelectableRow(tr)) {
        if (tr.cells && tr.cells.length === 1 && tr.cells[0].colSpan > 1) {
          tr.cells[0].colSpan = tr.cells[0].colSpan + 1;
        }
        return;
      }
      var td = document.createElement('td');
      td.className = 'orbit-tick-col';
      var cb = document.createElement('input');
      cb.type = 'checkbox';
      cb.className = 'app-check__input orbit-tick__input';
      cb.setAttribute('aria-label', 'Select ' + rowPrimaryLabel(tr));
      cb.addEventListener('click', function (event) {
        event.stopPropagation();
        if (activeTableTbody && activeTableTbody !== tbody) {
          clearAllSelections();
        }
        var rows = selectableRows(tbody);
        if (event.shiftKey && activeTableTbody === tbody && lastAnchorRow) {
          var a = rows.indexOf(lastAnchorRow);
          var b = rows.indexOf(tr);
          if (a !== -1 && b !== -1) {
            var lo = Math.min(a, b);
            var hi = Math.max(a, b);
            var targetState = cb.checked;
            rows.forEach(function (r, idx) {
              if (idx >= lo && idx <= hi) {
                setRowSelected(r, targetState, r === tr);
              }
            });
            syncAppBar();
            return;
          }
        }
        activeTableTbody = tbody;
        lastAnchorRow = tr;
        setRowSelected(tr, cb.checked, cb.checked);
        if (getSelectedRows().length === 0) {
          activeTableTbody = null;
          lastAnchorRow = null;
        }
        syncAppBar();
      });
      td.appendChild(cb);
      tr.insertBefore(td, tr.firstChild);
    });

    var tfoot = table.querySelector('tfoot');
    if (tfoot) {
      Array.prototype.slice.call(tfoot.children).forEach(function (tr) {
        if (tr.tagName !== 'TR') { return; }
        if (tr.cells && tr.cells.length > 0 && tr.cells[0].colSpan > 1) {
          tr.cells[0].colSpan = tr.cells[0].colSpan + 1;
        } else {
          var emptyTd = document.createElement('td');
          emptyTd.className = 'orbit-tick-col';
          tr.insertBefore(emptyTd, tr.firstChild);
        }
      });
    }
  }

  /* Create singleton bottom App Bar matching l24-ui's circular-icon command bar */
  var activeTableTbody = null;
  var lastAnchorRow = null;
  var appBar = null;
  var barCountEl = null;
  var barSubEl = null;
  var barOpenBtn = null;
  var barOpenLabelEl = null;
  var barNewTabBtn = null;
  var barSelectAllBtn = null;
  var barClearBtn = null;

  function makeCommandButton(iconName, labelText) {
    var btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'app-bar__command';
    var ring = document.createElement('span');
    ring.className = 'app-bar__ring';
    ring.setAttribute('aria-hidden', 'true');
    var icon = document.createElement('span');
    icon.className = 'icon';
    icon.setAttribute('data-icon', iconName);
    ring.appendChild(icon);
    var lbl = document.createElement('span');
    lbl.className = 'app-bar__label';
    lbl.textContent = labelText;
    btn.appendChild(ring);
    btn.appendChild(lbl);
    return { button: btn, icon: icon, label: lbl };
  }

  function ensureAppBar() {
    if (appBar && document.body.contains(appBar)) { return appBar; }
    appBar = document.createElement('div');
    appBar.className = 'app-bar';
    appBar.setAttribute('role', 'toolbar');
    appBar.setAttribute('aria-label', 'Actions for selected rows');
    appBar.setAttribute('data-app-bar', '');

    var note = document.createElement('div');
    note.className = 'app-bar__note';
    barCountEl = document.createElement('span');
    barCountEl.className = 'app-bar__count';
    barSubEl = document.createElement('span');
    barSubEl.className = 'app-bar__sub';
    note.appendChild(barCountEl);
    note.appendChild(barSubEl);
    appBar.appendChild(note);

    var cmds = document.createElement('div');
    cmds.className = 'app-bar__commands';

    var openCmd = makeCommandButton('edit', 'Open');
    barOpenBtn = openCmd.button;
    barOpenLabelEl = openCmd.label;
    barOpenBtn.addEventListener('click', function () {
      var selected = getSelectedRows();
      if (selected.length !== 1) { return; }
      var link = rowPrimaryLink(selected[0]);
      if (link) {
        window.location.assign(link.href);
        return;
      }
      var inlineToggle = rowInlineEditToggle(selected[0]);
      if (inlineToggle) {
        inlineToggle.click();
        return;
      }
      var summary = rowEditSummary(selected[0]);
      if (summary) {
        var details = summary.closest('details');
        if (details) { details.open = !details.open; }
        summary.scrollIntoView({ block: 'center', behavior: 'smooth' });
      }
    });
    cmds.appendChild(barOpenBtn);

    var tabCmd = makeCommandButton('open_in_new', 'Pop out');
    barNewTabBtn = tabCmd.button;
    barNewTabBtn.addEventListener('click', function () {
      var selected = getSelectedRows();
      var links = selected.map(rowPrimaryLink).filter(Boolean);
      if (links.length === 0 || links.length > 5) { return; }
      links.forEach(function (link, idx) {
        openPopoutWindow(link.href, idx);
      });
    });
    cmds.appendChild(barNewTabBtn);
    appBar.appendChild(cmds);

    var endGroup = document.createElement('div');
    endGroup.className = 'app-bar__end';

    var allCmd = makeCommandButton('check', 'Select all');
    barSelectAllBtn = allCmd.button;
    barSelectAllBtn.addEventListener('click', function () {
      if (!activeTableTbody || !activeTableTbody.isConnected) { return; }
      var rows = selectableRows(activeTableTbody);
      rows.forEach(function (r, idx) {
        setRowSelected(r, true, idx === 0);
      });
      syncAppBar();
    });
    endGroup.appendChild(barSelectAllBtn);

    var clearCmd = makeCommandButton('clear', 'Clear');
    barClearBtn = clearCmd.button;
    barClearBtn.addEventListener('click', function () {
      clearAllSelections();
    });
    endGroup.appendChild(barClearBtn);

    appBar.appendChild(endGroup);
    document.body.appendChild(appBar);
    return appBar;
  }

  function getSelectedRows() {
    if (!activeTableTbody || !activeTableTbody.isConnected) { return []; }
    return selectableRows(activeTableTbody).filter(function (r) {
      return r.classList.contains('is-row-selected');
    });
  }

  function clearAllSelections() {
    Array.prototype.forEach.call(getTables(), function (tbl) {
      var tb = tbl.querySelector('tbody');
      if (!tb) { return; }
      selectableRows(tb).forEach(function (r) {
        setRowSelected(r, false, false);
      });
    });
    activeTableTbody = null;
    lastAnchorRow = null;
    syncAppBar();
  }

  function syncAppBar() {
    syncAllMasterCheckboxes();
    var selected = getSelectedRows();
    if (selected.length === 0) {
      if (appBar) { appBar.classList.remove('is-open'); }
      body.classList.remove('app-bar-up');
      return;
    }

    ensureAppBar();
    var allRows = activeTableTbody && activeTableTbody.isConnected ? selectableRows(activeTableTbody) : selected;
    if (selected.length === 1) {
      barCountEl.textContent = rowPrimaryLabel(selected[0]);
      barSubEl.textContent = '1 of ' + allRows.length + ' selected · Enter to open · Esc to clear';
    } else {
      barCountEl.textContent = selected.length + ' selected';
      barSubEl.textContent = 'of ' + allRows.length + ' rows · Click checkboxes to adjust';
    }

    var single = selected.length === 1 ? selected[0] : null;
    var singleLink = single ? rowPrimaryLink(single) : null;
    var singleInlineToggle = single ? rowInlineEditToggle(single) : null;
    var singleSummary = single ? rowEditSummary(single) : null;
    var canOpen = Boolean(singleLink || singleInlineToggle || singleSummary);
    barOpenBtn.disabled = !canOpen;
    barOpenBtn.title = canOpen ? '' : (selected.length > 1 ? 'Select a single row to open' : 'No detail view for this row');
    barOpenLabelEl.textContent = singleLink ? 'Open' : ((singleInlineToggle || singleSummary) ? 'Edit' : 'Open');

    var links = selected.map(rowPrimaryLink).filter(Boolean);
    var canNewTab = links.length >= 1 && links.length <= 5;
    barNewTabBtn.disabled = !canNewTab;
    barNewTabBtn.title = canNewTab ? '' : (links.length > 5 ? 'Select up to 5 rows to pop out' : 'No links on selected rows');

    barSelectAllBtn.disabled = allRows.length <= selected.length;
    appBar.classList.add('is-open');
    body.classList.add('app-bar-up');
  }

  function applySingleSelection(tbody, row, moveFocus) {
    if (activeTableTbody && activeTableTbody !== tbody) {
      clearAllSelections();
    }
    var rows = selectableRows(tbody);
    var alreadyOnlySelected = row.classList.contains('is-row-selected') &&
      rows.filter(function (r) { return r.classList.contains('is-row-selected'); }).length === 1;
    if (alreadyOnlySelected && !moveFocus) {
      clearAllSelections();
      return;
    }
    activeTableTbody = tbody;
    lastAnchorRow = row;
    rows.forEach(function (other) {
      var isTarget = other === row;
      setRowSelected(other, isTarget, isTarget);
    });
    if (moveFocus && typeof row.focus === 'function') {
      row.focus();
    }
    syncAppBar();
  }

  function initSelectableTables() {
    Array.prototype.forEach.call(getTables(), function (table) {
      if (table.getAttribute('data-orbit-sel-bound') === '1') { return; }
      if (isRowSelectionDisabled(table)) { return; }
      var tbody = table.querySelector('tbody');
      if (!tbody) { return; }
      table.setAttribute('data-orbit-sel-bound', '1');
      injectTickColumn(table, tbody);
      tbody.addEventListener('click', function (event) {
        var row = event.target && event.target.closest ? event.target.closest('tr') : null;
        if (!row || row.parentElement !== tbody || !isSelectableRow(row)) {
          return;
        }
        var tickCell = event.target.closest('td.orbit-tick-col');
        if (tickCell && row.contains(tickCell)) {
          var cb = rowCheckbox(row);
          if (cb && event.target !== cb) {
            cb.click();
          }
          return;
        }
        var interactive = event.target.closest(INTERACTIVE_SELECTOR);
        if (interactive && row.contains(interactive)) {
          return;
        }
        var rows = selectableRows(tbody);
        if (event.shiftKey && activeTableTbody === tbody && lastAnchorRow) {
          var a = rows.indexOf(lastAnchorRow);
          var b = rows.indexOf(row);
          if (a !== -1 && b !== -1) {
            var lo = Math.min(a, b);
            var hi = Math.max(a, b);
            rows.forEach(function (r, idx) {
              var inRange = idx >= lo && idx <= hi;
              setRowSelected(r, inRange, r === row);
            });
            syncAppBar();
            return;
          }
        }
        if (event.ctrlKey || event.metaKey) {
          if (activeTableTbody && activeTableTbody !== tbody) {
            clearAllSelections();
          }
          activeTableTbody = tbody;
          lastAnchorRow = row;
          var nextState = !row.classList.contains('is-row-selected');
          setRowSelected(row, nextState, nextState);
          if (getSelectedRows().length === 0) {
            activeTableTbody = null;
            lastAnchorRow = null;
          }
          syncAppBar();
          return;
        }
        applySingleSelection(tbody, row, false);
      });
      tbody.addEventListener('keydown', function (event) {
        if (event.target && event.target.closest && event.target.closest('input, select, textarea')) {
          return;
        }
        var row = event.target && event.target.closest ? event.target.closest('tr') : null;
        if (!row || row.parentElement !== tbody || !isSelectableRow(row)) { return; }
        if (event.key === 'Enter') {
          var link = rowPrimaryLink(row);
          if (link) {
            event.preventDefault();
            window.location.assign(link.href);
            return;
          }
          var inlineToggle = rowInlineEditToggle(row);
          if (inlineToggle) {
            event.preventDefault();
            inlineToggle.click();
          }
          return;
        }
        if (event.key !== 'ArrowDown' && event.key !== 'ArrowUp') { return; }
        var rows = selectableRows(tbody);
        var idx = rows.indexOf(row);
        if (idx === -1) { return; }
        var nextIdx = idx + (event.key === 'ArrowDown' ? 1 : -1);
        if (nextIdx >= 0 && nextIdx < rows.length) {
          event.preventDefault();
          applySingleSelection(tbody, rows[nextIdx], true);
        }
      });
    });
  }

  /* ---- 6. Floating Toast Notifications (lifts inline status confirmation strips) ---- */

  var TOAST_SELECTORS = [
    '[role="status"].sx-notice',
    '[role="status"].app-notice--success',
    '[role="status"].cal-banner--ok',
    '[role="status"].ds-banner--ok',
    '[role="status"].abt-banner--ok',
    '[role="status"].ast-banner--ok',
    '[role="status"].caf-banner--ok',
    '[role="status"].cms-banner--ok',
    '[role="status"].cns-banner--ok',
    '[role="status"].fee-banner--ok',
    '[role="status"].gbs-banner--ok',
    '[role="status"].hlth-banner--ok',
    '[role="status"].pe-banner--ok',
    '[role="status"].sb-banner--ok',
    '[role="status"].sbg-banner--ok',
    '[role="status"].spo-banner--ok',
    '[role="status"].std-banner--ok',
    '[role="status"].stf-banner--ok',
    '[role="status"].sub-banner--green',
    '[role="status"].trn-banner--ok',
    '[role="status"].pk-banner--ok',
    '[role="status"].pk-banner--info',
    '[role="status"].int-banner--ok',
    '[role="status"].int-banner--info',
    '[role="status"].ui-appearance__banner--ok',
    '[role="status"].ui-appearance__banner--info',
    '[role="status"][data-toast]'
  ].join(', ');

  var TOAST_DURATION_MS = 5500;
  var toastStack = null;

  function ensureToastStack() {
    if (toastStack && document.body.contains(toastStack)) {
      return toastStack;
    }
    var existing = document.querySelector('[data-orbit-toast-stack]');
    if (existing) {
      toastStack = existing;
      return toastStack;
    }
    toastStack = document.createElement('div');
    toastStack.className = 'orbit-toast-stack';
    toastStack.setAttribute('data-orbit-toast-stack', '');
    document.body.appendChild(toastStack);
    return toastStack;
  }

  function promoteStatusBannerToToast(el) {
    if (!el || el.hasAttribute('data-no-toast') || el.closest('.orbit-toast-stack')) {
      return;
    }
    if (el.querySelector('form, input, select, textarea')) {
      return;
    }
    var text = (el.textContent || '').replace(/\s+/g, ' ').trim();
    if (!text) {
      return;
    }

    var isInfo = el.classList.contains('pk-banner--info') ||
      el.classList.contains('int-banner--info') ||
      el.classList.contains('ui-appearance__banner--info') ||
      el.getAttribute('data-toast-tone') === 'info';

    var toast = document.createElement('div');
    toast.className = 'orbit-toast' + (isInfo ? ' orbit-toast--info' : '');
    toast.setAttribute('role', 'status');
    toast.setAttribute('aria-live', 'polite');

    var icon = document.createElement('span');
    icon.className = 'icon orbit-toast__icon';
    icon.setAttribute('data-icon', isInfo ? 'info' : 'check_circle');
    icon.setAttribute('aria-hidden', 'true');
    toast.appendChild(icon);

    var content = document.createElement('div');
    content.className = 'orbit-toast__content';
    while (el.firstChild) {
      content.appendChild(el.firstChild);
    }
    toast.appendChild(content);

    var closeBtn = document.createElement('button');
    closeBtn.type = 'button';
    closeBtn.className = 'orbit-toast__close';
    closeBtn.setAttribute('aria-label', 'Dismiss notification');
    var closeIcon = document.createElement('span');
    closeIcon.className = 'icon';
    closeIcon.setAttribute('data-icon', 'close');
    closeIcon.setAttribute('aria-hidden', 'true');
    closeBtn.appendChild(closeIcon);
    toast.appendChild(closeBtn);

    if (el.parentNode) {
      el.parentNode.removeChild(el);
    }

    var stack = ensureToastStack();
    stack.appendChild(toast);

    var dismissTimer = null;
    var dismissed = false;

    function dismissToast() {
      if (dismissed) { return; }
      dismissed = true;
      if (dismissTimer) {
        clearTimeout(dismissTimer);
        dismissTimer = null;
      }
      toast.classList.add('is-dismissing');
      window.setTimeout(function () {
        if (toast.parentNode) {
          toast.parentNode.removeChild(toast);
        }
        if (toastStack && toastStack.children.length === 0 && toastStack.parentNode) {
          toastStack.parentNode.removeChild(toastStack);
          toastStack = null;
        }
      }, 170);
    }

    function scheduleDismiss() {
      if (dismissTimer) { clearTimeout(dismissTimer); }
      dismissTimer = window.setTimeout(dismissToast, TOAST_DURATION_MS);
    }

    closeBtn.addEventListener('click', dismissToast);
    toast.addEventListener('mouseenter', function () {
      if (dismissTimer) { clearTimeout(dismissTimer); dismissTimer = null; }
    });
    toast.addEventListener('mouseleave', scheduleDismiss);
    toast.addEventListener('focusin', function () {
      if (dismissTimer) { clearTimeout(dismissTimer); dismissTimer = null; }
    });
    toast.addEventListener('focusout', scheduleDismiss);
    scheduleDismiss();
  }

  function promoteStatusBannersToToasts() {
    var statusRoot = document.getElementById('main-content') || document.body;
    if (statusRoot) {
      Array.prototype.slice.call(statusRoot.querySelectorAll(TOAST_SELECTORS)).forEach(promoteStatusBannerToToast);
    }
  }

  /* ---- 7. Dynamic Deck 2 & page content lifecycle (initial load + hydrogen:load soft-nav) ---- */

  function initDynamicPageContent(isSoftNav) {
    if (isSoftNav) {
      closeAllPopovers(false);
      clearAllSelections();
    }
    bindHeaderDetails();
    initMegaMenu();
    if (isSoftNav) {
      var crumb = document.querySelector('.orbit-deck2 [data-orbit-open-area]');
      var areaId = crumb ? crumb.getAttribute('data-orbit-open-area') : null;
      if (areaId) {
        activateArea(areaId);
      }
    }
    syncDeck2Controls();
    initSelectableTables();
    promoteStatusBannersToToasts();
  }

  window.__hydrogenInit_orbit = function () {
    initDynamicPageContent(true);
  };

  document.addEventListener('hydrogen:load', function () {
    initDynamicPageContent(true);
  });

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', function () {
      initDynamicPageContent(false);
    });
  } else {
    initDynamicPageContent(false);
  }
})();
