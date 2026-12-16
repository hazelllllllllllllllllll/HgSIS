/* Unified global search dropdown, rich student picker upgrade, and CSP-safe photo fallback binding.
   Zero inline styles, zero raw HTML injection, zero inline event handlers. Safe across hydrogen:load soft nav. */
(function () {
  'use strict';

  if (window.__hydrogenBound_unifiedSearch) {
    if (typeof window.__hydrogenInit_unifiedSearch === 'function') {
      window.__hydrogenInit_unifiedSearch();
    }
    return;
  }
  window.__hydrogenBound_unifiedSearch = true;

  var DEBOUNCE_MS = 150;
  var GLOBAL_LIMIT = 8;
  var PICKER_LIMIT = 12;
  var activePopovers = [];
  var uidSeq = 0;

  function nextId(prefix) {
    uidSeq += 1;
    return prefix + '-' + uidSeq;
  }

  function safeLocalHref(raw) {
    if (typeof raw !== 'string') {
      return null;
    }
    var trimmed = raw.trim();
    if (!trimmed || trimmed.charAt(0) !== '/' || trimmed.indexOf('//') === 0) {
      return null;
    }
    return trimmed;
  }

  function navigateTo(href) {
    var safe = safeLocalHref(href);
    if (!safe) {
      return;
    }
    if (window.HydrogenNav && typeof window.HydrogenNav.navigate === 'function') {
      window.HydrogenNav.navigate(safe);
    } else {
      window.location.assign(safe);
    }
  }

  function normalizeTone(rawTone) {
    var num = typeof rawTone === 'number' && isFinite(rawTone) ? Math.floor(rawTone) : 0;
    return ((num % 6) + 6) % 6;
  }

  function computeInitials(name, fallbackInitials) {
    if (typeof fallbackInitials === 'string' && fallbackInitials.trim()) {
      return fallbackInitials.trim().slice(0, 2).toUpperCase();
    }
    if (typeof name !== 'string' || !name.trim()) {
      return '?';
    }
    var parts = name.trim().replace(/,/g, ' ').split(/\s+/);
    if (parts.length === 1) {
      return parts[0].slice(0, 2).toUpperCase();
    }
    return (parts[0].charAt(0) + parts[parts.length - 1].charAt(0)).toUpperCase();
  }

  function buildAvatar(hit) {
    var avatar = document.createElement('span');
    avatar.className = 'us-avatar us-tone-' + normalizeTone(hit.avatarTone);
    avatar.setAttribute('data-pii-blur', '');
    avatar.setAttribute('aria-hidden', 'true');

    var initials = document.createElement('span');
    initials.className = 'us-avatar__initials';
    initials.textContent = computeInitials(hit.displayName, hit.initials);
    avatar.appendChild(initials);

    var photoUrl = hit.hasPhoto ? safeLocalHref(hit.photoUrl || ('/students/' + hit.studentId + '/photo')) : null;
    if (photoUrl) {
      var img = document.createElement('img');
      img.className = 'us-avatar__img';
      img.src = photoUrl;
      img.alt = '';
      img.setAttribute('data-pii-blur', '');
      img.addEventListener('error', function () {
        img.classList.add('is-missing');
      });
      img.addEventListener('load', function () {
        if (img.naturalWidth === 0) {
          img.classList.add('is-missing');
        }
      });
      avatar.appendChild(img);
    }
    return avatar;
  }

  function appendMetaPiece(container, text, options) {
    if (!text) {
      return;
    }
    var span = document.createElement('span');
    span.className = options && options.num ? 'us-item__meta-part b3c-num' : 'us-item__meta-part';
    if (options && options.pii) {
      span.setAttribute('data-pii-blur', '');
    }
    span.textContent = text;
    container.appendChild(span);
  }

  function buildStudentRowContent(row, hit) {
    row.appendChild(buildAvatar(hit));

    var main = document.createElement('span');
    main.className = 'us-item__main';

    var title = document.createElement('span');
    title.className = 'us-item__title';

    var nameEl = document.createElement('strong');
    nameEl.className = 'us-item__name';
    nameEl.setAttribute('data-pii-blur', '');
    nameEl.textContent = hit.displayName || 'Student';
    title.appendChild(nameEl);

    if (hit.preferredName) {
      var alias = document.createElement('span');
      alias.className = 'us-item__alias';
      alias.setAttribute('data-pii-blur', '');
      alias.textContent = '(goes by ' + hit.preferredName + ')';
      title.appendChild(alias);
    }

    if (hit.gradeLevel) {
      var gradePill = document.createElement('span');
      gradePill.className = 'us-item__pill';
      gradePill.textContent = 'Gr ' + hit.gradeLevel;
      title.appendChild(gradePill);
    }

    if (hit.enrollmentStatus && String(hit.enrollmentStatus).toLowerCase() !== 'active') {
      var statusPill = document.createElement('span');
      statusPill.className = 'us-item__pill us-item__pill--warn';
      statusPill.textContent = hit.enrollmentStatus;
      title.appendChild(statusPill);
    }

    main.appendChild(title);

    var meta = document.createElement('span');
    meta.className = 'us-item__meta';
    if (hit.dateOfBirth) {
      appendMetaPiece(meta, 'DOB: ' + hit.dateOfBirth, { pii: true, num: true });
    }
    if (hit.localId) {
      appendMetaPiece(meta, hit.localId, { pii: true, num: true });
    }
    if (hit.stateId) {
      appendMetaPiece(meta, hit.stateId, { pii: true, num: true });
    }
    if (hit.schoolName) {
      appendMetaPiece(meta, hit.schoolName, { pii: false, num: false });
    }
    if (hit.homeroom) {
      appendMetaPiece(meta, 'HR ' + hit.homeroom, { pii: false, num: false });
    }
    if (meta.childNodes.length > 0) {
      main.appendChild(meta);
    }

    row.appendChild(main);
  }

  function buildClassRowContent(row, hit) {
    var main = document.createElement('span');
    main.className = 'us-item__main';

    var title = document.createElement('span');
    title.className = 'us-item__title';

    var nameEl = document.createElement('strong');
    nameEl.className = 'us-item__name';
    nameEl.textContent = hit.courseTitle || hit.courseCode || 'Class';
    title.appendChild(nameEl);

    var codeLabel = hit.courseCode || '';
    if (hit.sectionNumber) {
      codeLabel = codeLabel ? (codeLabel + ' \u00A7' + hit.sectionNumber) : ('\u00A7' + hit.sectionNumber);
    }
    if (codeLabel) {
      var codePill = document.createElement('span');
      codePill.className = 'us-item__pill b3c-num';
      codePill.textContent = codeLabel;
      title.appendChild(codePill);
    }
    main.appendChild(title);

    var meta = document.createElement('span');
    meta.className = 'us-item__meta';
    if (hit.periodLabel) {
      appendMetaPiece(meta, hit.periodLabel, { num: false });
    }
    if (hit.room) {
      appendMetaPiece(meta, 'Room ' + hit.room, { num: false });
    }
    if (hit.schoolName) {
      appendMetaPiece(meta, hit.schoolName, { num: false });
    }
    if (hit.teacherName) {
      appendMetaPiece(meta, hit.teacherName, { num: false });
    }
    if (typeof hit.enrolledCount === 'number') {
      appendMetaPiece(meta, hit.enrolledCount + (hit.enrolledCount === 1 ? ' student' : ' students'), { num: true });
    }
    if (meta.childNodes.length > 0) {
      main.appendChild(meta);
    }

    row.appendChild(main);
  }

  function buildScreenRowContent(row, hit) {
    var main = document.createElement('span');
    main.className = 'us-item__main';

    var title = document.createElement('span');
    title.className = 'us-item__title';

    var nameEl = document.createElement('strong');
    nameEl.className = 'us-item__name';
    nameEl.textContent = hit.label || 'Page';
    title.appendChild(nameEl);

    if (hit.area) {
      var areaPill = document.createElement('span');
      areaPill.className = 'us-item__pill';
      areaPill.textContent = hit.area;
      title.appendChild(areaPill);
    }
    main.appendChild(title);
    row.appendChild(main);
  }

  function clearChildren(el) {
    while (el.firstChild) {
      el.removeChild(el.firstChild);
    }
  }

  function registerPopover(entry) {
    activePopovers.push(entry);
  }

  function closeAllPopovers(exceptContainer) {
    for (var i = activePopovers.length - 1; i >= 0; i--) {
      var entry = activePopovers[i];
      if (!entry.popover || !entry.popover.isConnected) {
        if (entry.abort) {
          entry.abort();
        }
        activePopovers.splice(i, 1);
        continue;
      }
      if (!exceptContainer || entry.container !== exceptContainer) {
        entry.close();
      }
    }
  }

  /* ---- 1. Global Unified Search Dropdown on Deck 1 Quick Jump ([data-quick-jump]) ---- */

  function bindGlobalQuickJump() {
    var input = document.querySelector('[data-quick-jump]');
    if (!input || input.getAttribute('data-us-quick-bound') === '1') {
      return;
    }
    var container = input.closest('.b3c-quick') || input.parentElement;
    if (!container) {
      return;
    }
    input.setAttribute('data-us-quick-bound', '1');

    var popoverId = nextId('us-global-popover');
    var popover = document.createElement('div');
    popover.id = popoverId;
    popover.className = 'us-popover us-popover--global';
    popover.setAttribute('role', 'listbox');
    popover.setAttribute('aria-label', 'Unified search results');
    popover.hidden = true;
    container.appendChild(popover);

    input.setAttribute('role', 'combobox');
    input.setAttribute('aria-autocomplete', 'list');
    input.setAttribute('aria-expanded', 'false');
    input.setAttribute('aria-controls', popoverId);

    var debounceTimer = null;
    var controller = null;
    var activeIndex = -1;
    var lastQuery = '';
    var hasRendered = false;

    function abortInFlight() {
      if (debounceTimer) {
        window.clearTimeout(debounceTimer);
        debounceTimer = null;
      }
      if (controller) {
        try { controller.abort(); } catch (_err) { /* ignore */ }
        controller = null;
      }
    }

    function getItems() {
      return Array.prototype.slice.call(popover.querySelectorAll('.us-item'));
    }

    function setActive(index) {
      var items = getItems();
      if (items.length === 0) {
        activeIndex = -1;
        input.removeAttribute('aria-activedescendant');
        return;
      }
      if (index < -1) {
        index = items.length - 1;
      } else if (index >= items.length) {
        index = 0;
      }
      activeIndex = index;
      for (var i = 0; i < items.length; i++) {
        var isCurrent = i === activeIndex;
        items[i].classList.toggle('is-active', isCurrent);
        items[i].setAttribute('aria-selected', isCurrent ? 'true' : 'false');
        if (isCurrent) {
          input.setAttribute('aria-activedescendant', items[i].id);
          if (typeof items[i].scrollIntoView === 'function') {
            items[i].scrollIntoView({ block: 'nearest' });
          }
        }
      }
      if (activeIndex === -1) {
        input.removeAttribute('aria-activedescendant');
      }
    }

    function openPopover() {
      popover.hidden = false;
      input.setAttribute('aria-expanded', 'true');
    }

    function closePopover() {
      abortInFlight();
      popover.hidden = true;
      input.setAttribute('aria-expanded', 'false');
      input.removeAttribute('aria-activedescendant');
      activeIndex = -1;
    }

    function renderResponse(query, data) {
      clearChildren(popover);
      activeIndex = -1;
      input.removeAttribute('aria-activedescendant');

      var students = Array.isArray(data && data.students) ? data.students : [];
      var classes = Array.isArray(data && data.classes) ? data.classes : [];
      var screens = Array.isArray(data && data.screens) ? data.screens : [];

      if (students.length > 0) {
        var sLabel = document.createElement('div');
        sLabel.className = 'us-group-label';
        sLabel.textContent = 'Students';
        popover.appendChild(sLabel);

        for (var i = 0; i < students.length; i++) {
          var sHit = students[i];
          var sHref = safeLocalHref(sHit.studentHref || ('/students/' + sHit.studentId + '/record'));
          if (!sHref) { continue; }
          var sRow = document.createElement('a');
          sRow.id = nextId('us-opt');
          sRow.className = 'us-item us-item--student';
          sRow.href = sHref;
          sRow.setAttribute('role', 'option');
          sRow.setAttribute('aria-selected', 'false');
          buildStudentRowContent(sRow, sHit);
          sRow.addEventListener('click', function () {
            closePopover();
          });
          popover.appendChild(sRow);
        }
      }

      if (classes.length > 0) {
        var cLabel = document.createElement('div');
        cLabel.className = 'us-group-label';
        cLabel.textContent = 'Classes';
        popover.appendChild(cLabel);

        for (var j = 0; j < classes.length; j++) {
          var cHit = classes[j];
          var cHref = safeLocalHref(cHit.classHref || ('/classes/' + cHit.sectionId));
          if (!cHref) { continue; }
          var cRow = document.createElement('a');
          cRow.id = nextId('us-opt');
          cRow.className = 'us-item us-item--class';
          cRow.href = cHref;
          cRow.setAttribute('role', 'option');
          cRow.setAttribute('aria-selected', 'false');
          buildClassRowContent(cRow, cHit);
          cRow.addEventListener('click', function () {
            closePopover();
          });
          popover.appendChild(cRow);
        }
      }

      if (screens.length > 0) {
        var pLabel = document.createElement('div');
        pLabel.className = 'us-group-label';
        pLabel.textContent = 'Pages & Tools';
        popover.appendChild(pLabel);

        for (var k = 0; k < screens.length; k++) {
          var pHit = screens[k];
          var pHref = safeLocalHref(pHit.href);
          if (!pHref) { continue; }
          var pRow = document.createElement('a');
          pRow.id = nextId('us-opt');
          pRow.className = 'us-item us-item--screen';
          pRow.href = pHref;
          pRow.setAttribute('role', 'option');
          pRow.setAttribute('aria-selected', 'false');
          buildScreenRowContent(pRow, pHit);
          pRow.addEventListener('click', function () {
            closePopover();
          });
          popover.appendChild(pRow);
        }
      }

      if (students.length === 0 && classes.length === 0 && screens.length === 0) {
        var empty = document.createElement('div');
        empty.className = 'us-empty';
        empty.textContent = 'No matching students, classes, or pages.';
        popover.appendChild(empty);
      }

      var footer = document.createElement('div');
      footer.className = 'us-footer';

      var hint = document.createElement('span');
      hint.className = 'us-footer__hint';
      hint.textContent = '\u2191\u2193 navigate \u00B7 Enter open \u00B7 Esc close';
      footer.appendChild(hint);

      var allLink = document.createElement('a');
      allLink.className = 'us-footer__all';
      allLink.href = '/students?q=' + encodeURIComponent(query);
      allLink.textContent = 'View all matching students \u2192';
      allLink.addEventListener('click', function () {
        closePopover();
      });
      footer.appendChild(allLink);

      popover.appendChild(footer);
      hasRendered = true;
      openPopover();
    }

    function runSearch(query) {
      if (!query) {
        lastQuery = '';
        hasRendered = false;
        closePopover();
        return;
      }
      if (controller) {
        try { controller.abort(); } catch (_err) { /* ignore */ }
      }
      var activeController = typeof window.AbortController === 'function' ? new window.AbortController() : null;
      controller = activeController;
      lastQuery = query;

      var url = '/search/suggest?q=' + encodeURIComponent(query) + '&scope=all&limit=' + GLOBAL_LIMIT;
      var fetchOpts = {
        credentials: 'same-origin',
        headers: { 'Accept': 'application/json' }
      };
      if (activeController) {
        fetchOpts.signal = activeController.signal;
      }

      window.fetch(url, fetchOpts)
        .then(function (resp) {
          if (!resp.ok) {
            return null;
          }
          return resp.json();
        })
        .then(function (data) {
          if (activeController && controller !== activeController) {
            return;
          }
          controller = null;
          if (!data || !input.isConnected) {
            return;
          }
          if ((input.value || '').trim() !== query) {
            return;
          }
          renderResponse(query, data);
        })
        .catch(function () {
          if (activeController && controller === activeController) {
            controller = null;
          }
        });
    }

    function scheduleSearch() {
      var query = (input.value || '').trim();
      if (debounceTimer) {
        window.clearTimeout(debounceTimer);
        debounceTimer = null;
      }
      if (!query) {
        lastQuery = '';
        hasRendered = false;
        closePopover();
        return;
      }
      debounceTimer = window.setTimeout(function () {
        debounceTimer = null;
        runSearch(query);
      }, DEBOUNCE_MS);
    }

    input.addEventListener('input', scheduleSearch);

    input.addEventListener('focus', function () {
      var query = (input.value || '').trim();
      if (!query) {
        return;
      }
      if (hasRendered && lastQuery === query) {
        openPopover();
      } else {
        runSearch(query);
      }
    });

    input.addEventListener('keydown', function (event) {
      if (popover.hidden) {
        if (event.key === 'ArrowDown' && (input.value || '').trim().length > 0) {
          event.preventDefault();
          runSearch((input.value || '').trim());
        }
        return;
      }
      if (event.key === 'ArrowDown') {
        event.preventDefault();
        setActive(activeIndex + 1);
      } else if (event.key === 'ArrowUp') {
        event.preventDefault();
        setActive(activeIndex <= 0 ? getItems().length - 1 : activeIndex - 1);
      } else if (event.key === 'Escape') {
        event.preventDefault();
        event.stopPropagation();
        closePopover();
      } else if (event.key === 'Enter') {
        var items = getItems();
        if (activeIndex >= 0 && activeIndex < items.length) {
          var chosen = items[activeIndex];
          var href = chosen.getAttribute('href');
          if (href) {
            event.preventDefault();
            event.stopPropagation();
            closePopover();
            navigateTo(href);
          }
        }
      }
    });

    registerPopover({
      container: container,
      popover: popover,
      close: closePopover,
      abort: abortInFlight
    });
  }

  /* ---- 2. Universal Rich Student Picker Upgrade ([data-student-picker]) ---- */

  function upgradeStudentPicker(container) {
    if (!container || container.getAttribute('data-us-picker-bound') === '1') {
      return;
    }
    var select = container.querySelector('select');
    if (!select) {
      return;
    }
    container.setAttribute('data-us-picker-bound', '1');

    var existingInput = container.querySelector('.sp-search, [data-student-picker-search], .us-picker-input');
    var createdOwnInput = false;
    var input = existingInput;

    if (!input) {
      createdOwnInput = true;
      var labelEl = container.querySelector('label');
      var labelText = labelEl ? (labelEl.textContent || '').replace(/\(required\)/i, '').trim() : 'Student';
      var placeholder = container.getAttribute('data-picker-placeholder') || 'Search by student name, DOB, or ID';

      input = document.createElement('input');
      input.type = 'search';
      input.autocomplete = 'off';
      input.placeholder = placeholder;
      input.setAttribute('aria-label', 'Search ' + labelText);
      input.setAttribute('data-student-picker-search', 'true');
      input.className = (select.classList.contains('app-field__select') || container.classList.contains('app-field'))
        ? 'app-field__input us-picker-input'
        : 'us-picker-input';
      if (select.hasAttribute('data-pii-blur')) {
        input.setAttribute('data-pii-blur', 'true');
      }
      select.parentNode.insertBefore(input, select);
      container.setAttribute('data-student-picker-ready', 'true');
    } else {
      input.classList.add('us-picker-input');
    }

    /* Wrap the input in .us-picker-wrap so the rich dropdown anchors cleanly beneath it. */
    var wrap = input.parentElement && input.parentElement.classList.contains('us-picker-wrap')
      ? input.parentElement
      : document.createElement('div');
    if (!wrap.classList.contains('us-picker-wrap')) {
      wrap.className = 'us-picker-wrap';
      input.parentNode.insertBefore(wrap, input);
      wrap.appendChild(input);
    }

    var popoverId = nextId('us-picker-popover');
    var popover = document.createElement('div');
    popover.id = popoverId;
    popover.className = 'us-popover us-picker-popover';
    popover.setAttribute('role', 'listbox');
    popover.setAttribute('aria-label', 'Matching students');
    popover.hidden = true;
    wrap.appendChild(popover);

    input.setAttribute('role', 'combobox');
    input.setAttribute('aria-autocomplete', 'list');
    input.setAttribute('aria-expanded', 'false');
    input.setAttribute('aria-controls', popoverId);

    var selectedCard = document.createElement('div');
    selectedCard.className = 'us-selected-card';
    selectedCard.hidden = true;
    if (wrap.nextSibling) {
      wrap.parentNode.insertBefore(selectedCard, wrap.nextSibling);
    } else {
      wrap.parentNode.appendChild(selectedCard);
    }

    var schoolFilterSelector = container.getAttribute('data-school-filter');
    var schoolSelect = schoolFilterSelector ? document.querySelector(schoolFilterSelector) : null;
    var staticSchoolId = (container.getAttribute('data-school-id') || '').trim();
    var siblingsUrl = container.getAttribute('data-siblings-url') || '';
    var initialSelectedId = (container.getAttribute('data-selected-student-id') || '').trim();

    var debounceTimer = null;
    var controller = null;
    var activeIndex = -1;
    var hitsById = Object.create(null);

    function activeSchoolId() {
      if (schoolSelect) {
        return (schoolSelect.value || '').trim();
      }
      return staticSchoolId;
    }

    function abortInFlight() {
      if (debounceTimer) {
        window.clearTimeout(debounceTimer);
        debounceTimer = null;
      }
      if (controller) {
        try { controller.abort(); } catch (_err) { /* ignore */ }
        controller = null;
      }
    }

    function getItems() {
      return Array.prototype.slice.call(popover.querySelectorAll('.us-item'));
    }

    function setActive(index) {
      var items = getItems();
      if (items.length === 0) {
        activeIndex = -1;
        input.removeAttribute('aria-activedescendant');
        return;
      }
      if (index < -1) {
        index = items.length - 1;
      } else if (index >= items.length) {
        index = 0;
      }
      activeIndex = index;
      for (var i = 0; i < items.length; i++) {
        var isCurrent = i === activeIndex;
        items[i].classList.toggle('is-active', isCurrent);
        items[i].setAttribute('aria-selected', isCurrent ? 'true' : 'false');
        if (isCurrent) {
          input.setAttribute('aria-activedescendant', items[i].id);
          if (typeof items[i].scrollIntoView === 'function') {
            items[i].scrollIntoView({ block: 'nearest' });
          }
        }
      }
      if (activeIndex === -1) {
        input.removeAttribute('aria-activedescendant');
      }
    }

    function openPopover() {
      popover.hidden = false;
      input.setAttribute('aria-expanded', 'true');
    }

    function closePopover() {
      abortInFlight();
      popover.hidden = true;
      input.setAttribute('aria-expanded', 'false');
      input.removeAttribute('aria-activedescendant');
      activeIndex = -1;
    }

    function findOptionByValue(val) {
      for (var i = 0; i < select.options.length; i++) {
        if (select.options[i].value === val) {
          return select.options[i];
        }
      }
      return null;
    }

    function formatOptionText(hit) {
      var parts = [hit.displayName || ('Student #' + hit.studentId)];
      if (hit.localId) {
        parts.push(hit.localId);
      }
      if (hit.gradeLevel) {
        parts.push('Gr ' + hit.gradeLevel);
      }
      return parts.join(' \u00B7 ');
    }

    function renderSelectedCard(hit) {
      clearChildren(selectedCard);
      if (!hit) {
        selectedCard.hidden = true;
        return;
      }
      selectedCard.appendChild(buildAvatar(hit));

      var info = document.createElement('div');
      info.className = 'us-selected-card__info';

      var title = document.createElement('div');
      title.className = 'us-selected-card__name';
      title.setAttribute('data-pii-blur', '');
      title.textContent = hit.displayName || 'Selected student';
      info.appendChild(title);

      var meta = document.createElement('div');
      meta.className = 'us-selected-card__meta';
      if (hit.dateOfBirth) {
        appendMetaPiece(meta, 'DOB: ' + hit.dateOfBirth, { pii: true, num: true });
      }
      if (hit.localId) {
        appendMetaPiece(meta, hit.localId, { pii: true, num: true });
      }
      if (hit.gradeLevel) {
        appendMetaPiece(meta, 'Gr ' + hit.gradeLevel, { pii: false, num: false });
      }
      if (hit.schoolName) {
        appendMetaPiece(meta, hit.schoolName, { pii: false, num: false });
      }
      if (meta.childNodes.length > 0) {
        info.appendChild(meta);
      }
      selectedCard.appendChild(info);

      var clearBtn = document.createElement('button');
      clearBtn.type = 'button';
      clearBtn.className = 'us-selected-clear';
      clearBtn.setAttribute('aria-label', 'Clear selected student');
      clearBtn.textContent = '\u00D7 Clear';
      clearBtn.addEventListener('click', function () {
        select.value = '';
        select.dispatchEvent(new Event('change', { bubbles: true }));
        input.value = '';
        renderSelectedCard(null);
        closePopover();
        input.focus();
      });
      selectedCard.appendChild(clearBtn);
      selectedCard.hidden = false;
    }

    function syncSelectedCardFromSelect() {
      var val = (select.value || '').trim();
      if (!val) {
        renderSelectedCard(null);
        return;
      }
      if (hitsById[val]) {
        renderSelectedCard(hitsById[val]);
        return;
      }
      var opt = findOptionByValue(val);
      if (!opt || !opt.textContent) {
        renderSelectedCard(null);
        return;
      }
      var rawText = opt.textContent.trim();
      var segments = rawText.split('\u00B7').map(function (s) { return s.trim(); });
      var parsedName = segments[0] || rawText;
      var parsedLocalId = segments.length > 1 ? segments[1] : '';
      var parsedGrade = '';
      if (segments.length > 2 && segments[2].indexOf('Gr ') === 0) {
        parsedGrade = segments[2].slice(3).trim();
      }
      var numericId = parseInt(val, 10);
      renderSelectedCard({
        studentId: isNaN(numericId) ? 0 : numericId,
        displayName: parsedName,
        localId: parsedLocalId,
        gradeLevel: parsedGrade,
        hasPhoto: !isNaN(numericId) && numericId > 0,
        photoUrl: (!isNaN(numericId) && numericId > 0) ? ('/students/' + numericId + '/photo') : null,
        avatarTone: isNaN(numericId) ? 0 : (numericId % 6),
        initials: computeInitials(parsedName, '')
      });
    }

    function chooseHit(hit) {
      var idStr = String(hit.studentId);
      hitsById[idStr] = hit;
      var opt = findOptionByValue(idStr);
      if (!opt) {
        opt = document.createElement('option');
        opt.value = idStr;
        opt.textContent = formatOptionText(hit);
        if (hit.schoolId) {
          opt.setAttribute('data-school-id', String(hit.schoolId));
        }
        select.appendChild(opt);
      }
      select.value = idStr;
      renderSelectedCard(hit);
      closePopover();
      select.dispatchEvent(new Event('change', { bubbles: true }));
    }

    function renderHits(hits) {
      clearChildren(popover);
      activeIndex = -1;
      input.removeAttribute('aria-activedescendant');

      var schoolId = activeSchoolId();
      var filtered = [];
      for (var i = 0; i < hits.length; i++) {
        var h = hits[i];
        if (schoolId && h.schoolId && String(h.schoolId) !== schoolId) {
          continue;
        }
        filtered.push(h);
      }

      if (filtered.length === 0) {
        var empty = document.createElement('div');
        empty.className = 'us-empty';
        empty.textContent = 'No matching students.';
        popover.appendChild(empty);
        openPopover();
        return;
      }

      for (var j = 0; j < filtered.length; j++) {
        (function (hit) {
          var btn = document.createElement('button');
          btn.type = 'button';
          btn.id = nextId('us-pick-opt');
          btn.className = 'us-item us-item--student us-item--button';
          btn.setAttribute('role', 'option');
          btn.setAttribute('aria-selected', 'false');
          buildStudentRowContent(btn, hit);
          btn.addEventListener('click', function () {
            chooseHit(hit);
          });
          popover.appendChild(btn);
        })(filtered[j]);
      }

      openPopover();
    }

    function runPickerSearch(query) {
      if (!query) {
        closePopover();
        return;
      }
      if (controller) {
        try { controller.abort(); } catch (_err) { /* ignore */ }
      }
      var activeController = typeof window.AbortController === 'function' ? new window.AbortController() : null;
      controller = activeController;

      var params = ['scope=students', 'q=' + encodeURIComponent(query), 'limit=' + PICKER_LIMIT];
      var schoolId = activeSchoolId();
      if (schoolId) {
        params.push('schoolId=' + encodeURIComponent(schoolId));
      }
      var fetchOpts = {
        credentials: 'same-origin',
        headers: { 'Accept': 'application/json' }
      };
      if (activeController) {
        fetchOpts.signal = activeController.signal;
      }

      window.fetch('/search/suggest?' + params.join('&'), fetchOpts)
        .then(function (resp) {
          if (!resp.ok) {
            return null;
          }
          return resp.json();
        })
        .then(function (data) {
          if (activeController && controller !== activeController) {
            return;
          }
          controller = null;
          if (!data || !input.isConnected) {
            return;
          }
          if ((input.value || '').trim() !== query) {
            return;
          }
          renderHits(Array.isArray(data.students) ? data.students : []);
        })
        .catch(function () {
          if (activeController && controller === activeController) {
            controller = null;
          }
        });
    }

    function schedulePickerSearch() {
      var query = (input.value || '').trim();
      if (debounceTimer) {
        window.clearTimeout(debounceTimer);
        debounceTimer = null;
      }
      if (!query) {
        closePopover();
        return;
      }
      debounceTimer = window.setTimeout(function () {
        debounceTimer = null;
        runPickerSearch(query);
      }, DEBOUNCE_MS);
    }

    input.addEventListener('input', schedulePickerSearch);
    input.addEventListener('focus', function () {
      var query = (input.value || '').trim();
      if (query) {
        runPickerSearch(query);
      }
    });

    input.addEventListener('keydown', function (event) {
      if (popover.hidden) {
        return;
      }
      if (event.key === 'ArrowDown') {
        event.preventDefault();
        setActive(activeIndex + 1);
      } else if (event.key === 'ArrowUp') {
        event.preventDefault();
        setActive(activeIndex <= 0 ? getItems().length - 1 : activeIndex - 1);
      } else if (event.key === 'Escape') {
        event.preventDefault();
        event.stopPropagation();
        closePopover();
      } else if (event.key === 'Enter') {
        var items = getItems();
        if (activeIndex >= 0 && activeIndex < items.length) {
          event.preventDefault();
          event.stopPropagation();
          items[activeIndex].click();
        }
      }
    });

    select.addEventListener('change', function () {
      syncSelectedCardFromSelect();
      if (createdOwnInput && siblingsUrl && select.value && select.value !== initialSelectedId &&
          container.getAttribute('data-student-picker-bound') !== '1') {
        var params = ['studentId=' + encodeURIComponent(select.value)];
        var sId = activeSchoolId();
        var statusFilter = (container.getAttribute('data-status-filter') || '').trim();
        if (sId) {
          params.push('schoolId=' + encodeURIComponent(sId));
        }
        if (statusFilter) {
          params.push('status=' + encodeURIComponent(statusFilter));
        }
        navigateTo(siblingsUrl + '?' + params.join('&'));
      }
    });

    if (schoolSelect) {
      schoolSelect.addEventListener('change', function () {
        closePopover();
        var query = (input.value || '').trim();
        if (query && document.activeElement === input) {
          runPickerSearch(query);
        }
      });
    }

    syncSelectedCardFromSelect();

    registerPopover({
      container: wrap,
      popover: popover,
      close: closePopover,
      abort: abortInFlight
    });
  }

  function bindAllStudentPickers() {
    var containers = document.querySelectorAll('[data-student-picker]');
    for (var i = 0; i < containers.length; i++) {
      upgradeStudentPicker(containers[i]);
    }
  }

  /* ---- 3. CSP-Safe Photo Fallback Binding ([data-photo-fallback]) ---- */

  function bindPhotoFallbacks() {
    var images = document.querySelectorAll('img[data-photo-fallback]');
    for (var i = 0; i < images.length; i++) {
      (function (img) {
        if (img.getAttribute('data-photo-fallback-bound') === '1') {
          return;
        }
        img.setAttribute('data-photo-fallback-bound', '1');
        img.addEventListener('error', function () {
          img.classList.add('is-missing');
        });
        img.addEventListener('load', function () {
          img.classList.toggle('is-missing', img.naturalWidth === 0);
        });
        if (img.complete && img.naturalWidth === 0) {
          img.classList.add('is-missing');
        }
      })(images[i]);
    }
  }

  /* ---- Shared outside-click & Escape dismissal ---- */

  document.addEventListener('click', function (event) {
    var target = event.target;
    for (var i = activePopovers.length - 1; i >= 0; i--) {
      var entry = activePopovers[i];
      if (!entry.popover || !entry.popover.isConnected) {
        if (entry.abort) { entry.abort(); }
        activePopovers.splice(i, 1);
        continue;
      }
      if (!entry.popover.hidden && (!target || !entry.container.contains(target))) {
        entry.close();
      }
    }

    var photoEditors = document.querySelectorAll('.b3c-photo-edit[open]');
    for (var j = 0; j < photoEditors.length; j++) {
      if (!target || !photoEditors[j].contains(target)) {
        photoEditors[j].open = false;
      }
    }
  });

  document.addEventListener('keydown', function (event) {
    if (event.key !== 'Escape') {
      return;
    }
    var photoEditors = document.querySelectorAll('.b3c-photo-edit[open]');
    for (var i = 0; i < photoEditors.length; i++) {
      photoEditors[i].open = false;
      var summary = photoEditors[i].querySelector('summary');
      if (summary) {
        summary.focus();
      }
    }
  });

  function initUnifiedSearch() {
    closeAllPopovers(null);
    bindGlobalQuickJump();
    bindAllStudentPickers();
    bindPhotoFallbacks();
  }

  window.__hydrogenInit_unifiedSearch = initUnifiedSearch;
  document.addEventListener('hydrogen:load', initUnifiedSearch);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initUnifiedSearch);
  } else {
    initUnifiedSearch();
  }
})();
