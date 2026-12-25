/* Progressive enhancement for the fast Behavior Referral intake screen (/discipline/new).
   Strict CSP safe: external script only, DOM textContent/classList/hidden/disabled toggles only.
   Every form control still submits natively if script is unavailable. */
(function () {
  'use strict';

  if (window.__hydrogenBound_disciplineIntake) {
    if (typeof window.__hydrogenInit_disciplineIntake === 'function') {
      window.__hydrogenInit_disciplineIntake();
    }
    return;
  }
  window.__hydrogenBound_disciplineIntake = true;

  function initIntakeForm(form) {
    if (!form || form.getAttribute('data-disc-intake-bound') === '1') {
      return;
    }
    form.setAttribute('data-disc-intake-bound', '1');

    var studentFilter = form.querySelector('[data-disc-student-filter]');
    var studentSelect = form.querySelector('[data-disc-student-select]');
    var studentStatus = form.querySelector('[data-disc-student-status]');
    var schoolInput = form.querySelector('[data-disc-school-input]');

    var dateInput = form.querySelector('[data-disc-date-input]');
    var timeInput = form.querySelector('[data-disc-time-input]');
    var timeLabel = form.querySelector('[data-disc-time-label]');

    var severityRadios = Array.prototype.slice.call(form.querySelectorAll('[data-disc-severity-radio]'));
    var locationRadios = Array.prototype.slice.call(form.querySelectorAll('[data-disc-location-radio]'));

    var behaviorInput = form.querySelector('[data-disc-behavior-input]');
    var behaviorSelect = form.querySelector('[data-disc-behavior-select]');
    var behaviorReadout = form.querySelector('[data-disc-behavior-readout]');
    var behaviorChips = Array.prototype.slice.call(form.querySelectorAll('[data-disc-behavior-chip]'));
    var showAllBtn = form.querySelector('[data-disc-show-all-chips]');

    var triggerSections = Array.prototype.slice.call(form.querySelectorAll('[data-disc-trigger-form]'));
    var triggerLive = form.querySelector('[data-disc-trigger-live]');
    var liveSummary = form.querySelector('[data-disc-live-summary]');

    var showAllChips = false;
    var lastRevealedKey = null;

    /* ---- 1. Type-to-filter student select ---- */
    if (studentFilter && studentSelect) {
      var allStudents = Array.prototype.slice.call(studentSelect.options).map(function (opt) {
        return {
          value: opt.value,
          text: opt.textContent || '',
          searchText: (opt.textContent || '').toLowerCase(),
          schoolId: opt.getAttribute('data-school-id') || ''
        };
      });

      var applyStudentFilter = function () {
        var rawQuery = (studentFilter.value || '').trim().toLowerCase();
        var tokens = rawQuery ? rawQuery.split(/\s+/) : [];
        var previousValue = studentSelect.value;

        var matches = [];
        for (var i = 0; i < allStudents.length; i++) {
          var item = allStudents[i];
          var ok = true;
          for (var t = 0; t < tokens.length; t++) {
            if (item.searchText.indexOf(tokens[t]) === -1) {
              ok = false;
              break;
            }
          }
          if (ok) {
            matches.push(item);
          }
        }

        while (studentSelect.firstChild) {
          studentSelect.removeChild(studentSelect.firstChild);
        }

        var hasPrevious = false;
        for (var m = 0; m < matches.length; m++) {
          var entry = matches[m];
          var optEl = document.createElement('option');
          optEl.value = entry.value;
          optEl.textContent = entry.text;
          if (entry.schoolId) {
            optEl.setAttribute('data-school-id', entry.schoolId);
          }
          if (entry.value === previousValue) {
            hasPrevious = true;
          }
          studentSelect.appendChild(optEl);
        }

        if (hasPrevious) {
          studentSelect.value = previousValue;
        } else if (matches.length > 0) {
          studentSelect.value = matches[0].value;
        }

        if (studentStatus) {
          if (!rawQuery) {
            studentStatus.hidden = true;
            studentStatus.textContent = '';
          } else {
            studentStatus.hidden = false;
            studentStatus.textContent = matches.length === 0
              ? 'No matching students'
              : (matches.length === 1 ? '1 matching student' : matches.length + ' matching students');
          }
        }
      };

      studentFilter.addEventListener('input', applyStudentFilter);
    }

    /* ---- 2. Progressive date & time summary ---- */
    function syncTimeSummary() {
      if (!timeLabel || !dateInput) {
        return;
      }
      var todayIso = dateInput.getAttribute('data-today-iso') || '';
      var chosenDate = (dateInput.value || '').trim();
      var chosenTime = timeInput ? (timeInput.value || '').trim() : '';

      if ((!chosenDate || chosenDate === todayIso) && !chosenTime) {
        timeLabel.textContent = 'Happened today';
      } else if (!chosenDate || chosenDate === todayIso) {
        timeLabel.textContent = 'Today · ' + chosenTime;
      } else if (chosenTime) {
        timeLabel.textContent = chosenDate + ' · ' + chosenTime;
      } else {
        timeLabel.textContent = 'Occurred on ' + chosenDate;
      }
    }

    if (dateInput) {
      dateInput.addEventListener('change', syncTimeSummary);
      dateInput.addEventListener('input', syncTimeSummary);
    }
    if (timeInput) {
      timeInput.addEventListener('input', syncTimeSummary);
    }

    /* ---- 3. State helpers ---- */
    function currentSeverity() {
      for (var i = 0; i < severityRadios.length; i++) {
        if (severityRadios[i].checked) {
          return severityRadios[i].value || 'minor';
        }
      }
      return 'minor';
    }

    function currentSeverityLabel() {
      for (var i = 0; i < severityRadios.length; i++) {
        if (severityRadios[i].checked) {
          return severityRadios[i].getAttribute('data-severity-short') || severityRadios[i].value;
        }
      }
      return 'Minor';
    }

    function currentLocationCode() {
      for (var i = 0; i < locationRadios.length; i++) {
        if (locationRadios[i].checked) {
          return locationRadios[i].value || '';
        }
      }
      return '';
    }

    function currentLocationLabel() {
      for (var i = 0; i < locationRadios.length; i++) {
        if (locationRadios[i].checked) {
          return locationRadios[i].getAttribute('data-location-label') || locationRadios[i].value;
        }
      }
      return '';
    }

    function currentBehaviorCode() {
      return behaviorInput ? (behaviorInput.value || '') : '';
    }

    function currentSchoolId() {
      return schoolInput ? (schoolInput.value || '').trim() : '';
    }

    function activeChipElement() {
      for (var i = 0; i < behaviorChips.length; i++) {
        if (behaviorChips[i].classList.contains('is-selected')) {
          return behaviorChips[i];
        }
      }
      return null;
    }

    function msdsLabelForCode(code) {
      if (behaviorSelect) {
        for (var i = 0; i < behaviorSelect.options.length; i++) {
          if (behaviorSelect.options[i].value === code) {
            return behaviorSelect.options[i].textContent || code;
          }
        }
      }
      for (var c = 0; c < behaviorChips.length; c++) {
        if ((behaviorChips[c].getAttribute('data-chip-code') || '') === code) {
          return behaviorChips[c].getAttribute('data-chip-msds-label') || code;
        }
      }
      return code;
    }

    function setBehaviorReadout(code) {
      if (behaviorReadout) {
        behaviorReadout.textContent = 'State category: ' + msdsLabelForCode(code);
      }
    }

    function selectChip(chip) {
      if (!chip) {
        return;
      }
      var code = chip.getAttribute('data-chip-code') || '';
      for (var i = 0; i < behaviorChips.length; i++) {
        var isTarget = behaviorChips[i] === chip;
        behaviorChips[i].classList.toggle('is-selected', isTarget);
        behaviorChips[i].setAttribute('aria-pressed', isTarget ? 'true' : 'false');
      }
      if (behaviorInput && code) {
        behaviorInput.value = code;
      }
      if (behaviorSelect && code) {
        behaviorSelect.value = code;
      }
      setBehaviorReadout(code);
    }

    function syncBehaviorChipVisibility(allowAutoSelect) {
      var sev = currentSeverity();
      var hasMatchingTier = false;
      for (var i = 0; i < behaviorChips.length; i++) {
        if ((behaviorChips[i].getAttribute('data-chip-tier') || '') === sev) {
          hasMatchingTier = true;
          break;
        }
      }

      var firstVisible = null;
      for (var j = 0; j < behaviorChips.length; j++) {
        var chip = behaviorChips[j];
        var visible = showAllChips || !hasMatchingTier || (chip.getAttribute('data-chip-tier') || '') === sev;
        chip.hidden = !visible;
        if (visible && !firstVisible) {
          firstVisible = chip;
        }
      }

      if (allowAutoSelect) {
        var current = activeChipElement();
        if ((!current || current.hidden) && firstVisible) {
          selectChip(firstVisible);
        }
      }
    }

    /* ---- 4. Conditional Visual Form Designer Drawer ---- */
    function evaluateTriggeredForms(announce) {
      var sev = currentSeverity().toLowerCase();
      var beh = currentBehaviorCode().toLowerCase();
      var loc = currentLocationCode().toLowerCase();
      var schoolId = currentSchoolId();

      var seenTemplates = Object.create(null);
      var visibleTitles = [];

      for (var i = 0; i < triggerSections.length; i++) {
        var sec = triggerSections[i];
        var kind = (sec.getAttribute('data-disc-trigger-kind') || '').toLowerCase();
        var expected = (sec.getAttribute('data-disc-trigger-value') || '').toLowerCase();
        var tplId = sec.getAttribute('data-disc-template-id') || '';
        var ruleSchool = sec.getAttribute('data-disc-trigger-school') || '';

        var schoolMatch = !ruleSchool || !schoolId || ruleSchool === schoolId;
        var matched = false;
        if (kind === 'behavior') {
          matched = expected !== '' && expected === beh;
        } else if (kind === 'location') {
          matched = expected !== '' && expected === loc;
        } else if (kind === 'severity') {
          matched = expected !== '' && expected === sev;
        }

        var show = schoolMatch && matched && (!tplId || !seenTemplates[tplId]);
        if (show && tplId) {
          seenTemplates[tplId] = true;
        }

        sec.hidden = !show;

        var controls = sec.querySelectorAll('[data-disc-tf-control]');
        for (var c = 0; c < controls.length; c++) {
          var ctrl = controls[c];
          var isReq = ctrl.getAttribute('data-disc-tf-req') === '1';
          ctrl.disabled = !show;
          ctrl.required = show && isReq;
        }

        if (show) {
          var titleEl = sec.querySelector('.b3c-box__title');
          visibleTitles.push(titleEl ? (titleEl.textContent || '').trim() : 'Supplemental form');
        }
      }

      var revealedKey = visibleTitles.join('|');
      if (announce && triggerLive && revealedKey !== lastRevealedKey) {
        triggerLive.textContent = visibleTitles.length > 0
          ? 'Additional form opened: ' + visibleTitles.join(', ')
          : 'No additional forms required for current selection.';
      }
      lastRevealedKey = revealedKey;
      return visibleTitles.length;
    }

    function syncLiveSummary(openFormCount) {
      if (!liveSummary) {
        return;
      }
      var chip = activeChipElement();
      var behDisplay = chip
        ? (chip.getAttribute('data-chip-label') || msdsLabelForCode(currentBehaviorCode()))
        : msdsLabelForCode(currentBehaviorCode());
      var parts = [currentSeverityLabel(), behDisplay, currentLocationLabel()].filter(Boolean);
      if (openFormCount > 0) {
        parts.push(openFormCount === 1 ? '1 additional form' : openFormCount + ' additional forms');
      }
      liveSummary.textContent = parts.join(' · ');
    }

    function refreshAll(announce) {
      var openForms = evaluateTriggeredForms(announce);
      syncLiveSummary(openForms);
    }

    /* ---- 5. Event wiring ---- */
    behaviorChips.forEach(function (chip) {
      chip.addEventListener('click', function () {
        selectChip(chip);
        refreshAll(true);
      });
    });

    if (showAllBtn) {
      showAllBtn.addEventListener('click', function () {
        showAllChips = !showAllChips;
        showAllBtn.setAttribute('aria-pressed', showAllChips ? 'true' : 'false');
        showAllBtn.textContent = showAllChips ? 'Show level quick-chips only' : 'Show all quick-chips';
        syncBehaviorChipVisibility(false);
      });
    }

    if (behaviorSelect) {
      behaviorSelect.addEventListener('change', function () {
        var code = behaviorSelect.value || '';
        if (behaviorInput) {
          behaviorInput.value = code;
        }
        var matchedChip = null;
        for (var i = 0; i < behaviorChips.length; i++) {
          if (!behaviorChips[i].hidden && (behaviorChips[i].getAttribute('data-chip-code') || '') === code) {
            matchedChip = behaviorChips[i];
            break;
          }
        }
        for (var j = 0; j < behaviorChips.length; j++) {
          var isSelected = matchedChip !== null && behaviorChips[j] === matchedChip;
          behaviorChips[j].classList.toggle('is-selected', isSelected);
          behaviorChips[j].setAttribute('aria-pressed', isSelected ? 'true' : 'false');
        }
        setBehaviorReadout(code);
        refreshAll(true);
      });
    }

    severityRadios.forEach(function (radio) {
      radio.addEventListener('change', function () {
        syncBehaviorChipVisibility(true);
        refreshAll(true);
      });
    });

    locationRadios.forEach(function (radio) {
      radio.addEventListener('change', function () {
        refreshAll(true);
      });
    });

    if (schoolInput && schoolInput.tagName === 'SELECT') {
      schoolInput.addEventListener('change', function () {
        refreshAll(true);
      });
    }

    /* Initial sync without announcing on first render */
    syncTimeSummary();
    syncBehaviorChipVisibility(true);
    refreshAll(false);
  }

  function initAll() {
    var forms = document.querySelectorAll('[data-disc-intake-form]');
    for (var i = 0; i < forms.length; i++) {
      initIntakeForm(forms[i]);
    }
  }

  window.__hydrogenInit_disciplineIntake = initAll;
  document.addEventListener('hydrogen:load', initAll);
  document.addEventListener('hydrogen:nav', initAll);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initAll);
  } else {
    initAll();
  }
})();
