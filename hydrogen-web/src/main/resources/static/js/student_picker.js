/* Progressive enhancement for searchable student pickers ([data-student-picker]).
   Works 100% server-rendered when script is disabled. Zero inline styles; CSP-safe. */
(function () {
  'use strict';

  if (window.__hydrogenBound_studentPicker) {
    if (typeof window.__hydrogenInit_studentPicker === 'function') {
      window.__hydrogenInit_studentPicker();
    }
    return;
  }
  window.__hydrogenBound_studentPicker = true;

  function enhancePicker(container) {
    if (!container ||
        container.getAttribute('data-student-picker-ready') === 'true' ||
        container.getAttribute('data-student-picker-bound') === '1' ||
        container.querySelector('[data-student-picker-search]')) {
      return;
    }
    var select = container.querySelector('select');
    if (!select) {
      return;
    }
    container.setAttribute('data-student-picker-ready', 'true');
    container.setAttribute('data-student-picker-bound', '1');

    var allOptions = Array.prototype.slice.call(select.options).map(function (opt) {
      return {
        value: opt.value,
        text: opt.textContent || '',
        searchText: (opt.textContent || '').toLowerCase(),
        schoolId: opt.getAttribute('data-school-id') || '',
        isPlaceholder: opt.value === '',
        selected: opt.selected
      };
    });

    var labelEl = container.querySelector('label');
    var labelText = labelEl ? (labelEl.textContent || '').replace(/\(required\)/i, '').trim() : 'Student';
    var placeholder = container.getAttribute('data-picker-placeholder') || 'Type student name or Local ID';

    var searchInput = document.createElement('input');
    searchInput.type = 'search';
    searchInput.autocomplete = 'off';
    searchInput.placeholder = placeholder;
    searchInput.setAttribute('aria-label', 'Filter ' + labelText);
    searchInput.setAttribute('data-student-picker-search', 'true');
    if (select.classList.contains('app-field__select') || container.classList.contains('app-field')) {
      searchInput.className = 'app-field__input';
    }
    if (select.hasAttribute('data-pii-blur')) {
      searchInput.setAttribute('data-pii-blur', 'true');
    }

    var statusEl = document.createElement('small');
    statusEl.className = 'sx-hint';
    statusEl.setAttribute('data-student-picker-status', 'true');
    statusEl.setAttribute('aria-live', 'polite');
    statusEl.hidden = true;

    select.parentNode.insertBefore(searchInput, select);
    if (select.nextSibling) {
      select.parentNode.insertBefore(statusEl, select.nextSibling);
    } else {
      select.parentNode.appendChild(statusEl);
    }

    var schoolFilterSelector = container.getAttribute('data-school-filter');
    var schoolSelect = schoolFilterSelector ? document.querySelector(schoolFilterSelector) : null;
    var siblingsUrl = container.getAttribute('data-siblings-url') || '';
    var initialSelectedId = container.getAttribute('data-selected-student-id') || '';

    function activeSchoolId() {
      if (!schoolSelect) {
        return '';
      }
      return (schoolSelect.value || '').trim();
    }

    function navigateToSiblings(studentId) {
      if (!siblingsUrl || !studentId || studentId === initialSelectedId) {
        return;
      }
      var params = ['studentId=' + encodeURIComponent(studentId)];
      var schoolId = (container.getAttribute('data-school-id') || '').trim();
      var statusFilter = (container.getAttribute('data-status-filter') || '').trim();
      if (schoolId) {
        params.push('schoolId=' + encodeURIComponent(schoolId));
      }
      if (statusFilter) {
        params.push('status=' + encodeURIComponent(statusFilter));
      }
      window.location.assign(siblingsUrl + '?' + params.join('&'));
    }

    function applyFilter() {
      if (!container.isConnected) {
        return;
      }
      var rawQuery = (searchInput.value || '').trim().toLowerCase();
      var tokens = rawQuery ? rawQuery.split(/\s+/) : [];
      var schoolId = activeSchoolId();
      var previousValue = select.value;

      var placeholderOpt = null;
      var matches = [];
      for (var i = 0; i < allOptions.length; i++) {
        var opt = allOptions[i];
        if (opt.isPlaceholder) {
          placeholderOpt = opt;
          continue;
        }
        if (schoolId && opt.schoolId && opt.schoolId !== schoolId) {
          continue;
        }
        var ok = true;
        for (var t = 0; t < tokens.length; t++) {
          if (opt.searchText.indexOf(tokens[t]) === -1) {
            ok = false;
            break;
          }
        }
        if (ok) {
          matches.push(opt);
        }
      }

      while (select.firstChild) {
        select.removeChild(select.firstChild);
      }

      if (placeholderOpt) {
        var phEl = document.createElement('option');
        phEl.value = '';
        phEl.textContent = placeholderOpt.text;
        select.appendChild(phEl);
      }

      var hasPrevious = false;
      for (var m = 0; m < matches.length; m++) {
        var item = matches[m];
        var el = document.createElement('option');
        el.value = item.value;
        el.textContent = item.text;
        if (item.schoolId) {
          el.setAttribute('data-school-id', item.schoolId);
        }
        if (item.value === previousValue) {
          hasPrevious = true;
        }
        select.appendChild(el);
      }

      if (hasPrevious && previousValue !== '') {
        select.value = previousValue;
      } else if (tokens.length > 0 && matches.length === 1) {
        select.value = matches[0].value;
      } else if (placeholderOpt) {
        select.value = '';
      } else if (matches.length > 0) {
        select.value = matches[0].value;
      }

      if (tokens.length > 0) {
        statusEl.textContent = matches.length === 0
          ? 'No matching students'
          : (matches.length === 1 ? '1 matching student' : matches.length + ' matching students');
        statusEl.hidden = false;
      } else if (schoolId && matches.length === 0) {
        statusEl.textContent = 'No students in selected school';
        statusEl.hidden = false;
      } else {
        statusEl.textContent = '';
        statusEl.hidden = true;
      }
    }

    searchInput.addEventListener('input', applyFilter);

    searchInput.addEventListener('keydown', function (event) {
      if (event.key === 'Escape') {
        if (searchInput.value) {
          searchInput.value = '';
          applyFilter();
          event.preventDefault();
        }
      } else if (event.key === 'Enter') {
        if (siblingsUrl && select.value) {
          event.preventDefault();
          navigateToSiblings(select.value);
        } else if (!select.value) {
          event.preventDefault();
        }
      }
    });

    if (siblingsUrl) {
      select.addEventListener('change', function () {
        if (select.value) {
          navigateToSiblings(select.value);
        }
      });
    }

    if (schoolSelect) {
      schoolSelect.addEventListener('change', applyFilter);
      applyFilter();
    }
  }

  function initStudentPickers() {
    var containers = document.querySelectorAll('[data-student-picker]');
    for (var i = 0; i < containers.length; i++) {
      enhancePicker(containers[i]);
    }
  }

  window.__hydrogenInit_studentPicker = initStudentPickers;
  document.addEventListener('hydrogen:load', initStudentPickers);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initStudentPickers);
  } else {
    initStudentPickers();
  }
})();
