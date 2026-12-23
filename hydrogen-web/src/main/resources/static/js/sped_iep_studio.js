/* Hydrogen SIS Split-Screen IEP / Section 504 Writing Studio (T2-10).
   Progressive enhancement: every link, section switch, and POST form works natively without script.
   Strict CSP hygiene: DOM textContent, classList, hidden, and attribute updates only. */
(function () {
  'use strict';

  if (window.__hydrogenBound_spedIepStudio) {
    if (typeof window.__hydrogenInit_spedIepStudio === 'function') {
      window.__hydrogenInit_spedIepStudio();
    }
    return;
  }
  window.__hydrogenBound_spedIepStudio = true;

  function setSaveState(studio, state, text) {
    var indicator = studio.querySelector('[data-studio-save-state]');
    if (!indicator) {
      return;
    }
    indicator.classList.remove(
      'sped-studio-save--saved',
      'sped-studio-save--dirty',
      'sped-studio-save--saving',
      'sped-studio-save--error'
    );
    if (state === 'saved') {
      indicator.classList.add('sped-studio-save--saved');
    } else if (state === 'dirty') {
      indicator.classList.add('sped-studio-save--dirty');
    } else if (state === 'saving') {
      indicator.classList.add('sped-studio-save--saving');
    } else if (state === 'error') {
      indicator.classList.add('sped-studio-save--error');
    }
    var label = indicator.querySelector('[data-studio-save-text]');
    if (label) {
      label.textContent = text;
    } else {
      indicator.textContent = text;
    }
  }

  function showLiveBanner(studio, kind, message) {
    var banner = studio.querySelector('[data-studio-live-banner]');
    if (!banner) {
      return;
    }
    if (!message) {
      banner.hidden = true;
      banner.textContent = '';
      return;
    }
    banner.classList.remove('sped-studio-alert--ok', 'sped-studio-alert--error');
    if (kind === 'error') {
      banner.classList.add('sped-studio-alert--error');
    } else if (kind === 'ok') {
      banner.classList.add('sped-studio-alert--ok');
    }
    banner.textContent = message;
    banner.hidden = false;
  }

  function formatFieldValue(el) {
    if (!el) {
      return '';
    }
    var tag = el.tagName ? el.tagName.toUpperCase() : '';
    if (tag === 'SELECT') {
      var opt = el.options && el.selectedIndex >= 0 ? el.options[el.selectedIndex] : null;
      if (!opt || !opt.value) {
        return el.getAttribute('data-iep-empty') || 'Not specified';
      }
      return (opt.textContent || opt.value).trim();
    }
    if (el.type === 'checkbox') {
      var trueText = el.getAttribute('data-iep-true-text') || 'Yes';
      var falseText = el.getAttribute('data-iep-false-text') || 'No';
      return el.checked ? trueText : falseText;
    }
    var val = (el.value || '').trim();
    if (!val) {
      return el.getAttribute('data-iep-empty') || 'Not on file';
    }
    var suffix = el.getAttribute('data-iep-suffix') || '';
    return val + suffix;
  }

  function syncSingleBinding(studio, el) {
    var key = el.getAttribute('data-iep-source');
    if (!key) {
      return;
    }
    var formatted = formatFieldValue(el);
    var targets = studio.querySelectorAll('[data-iep-bind="' + key + '"]');
    for (var i = 0; i < targets.length; i++) {
      targets[i].textContent = formatted;
    }
  }

  function syncGroupBinding(studio, groupKey) {
    if (!groupKey) {
      return;
    }
    var boxes = studio.querySelectorAll('input[type="checkbox"][data-iep-group="' + groupKey + '"]');
    var labels = [];
    for (var i = 0; i < boxes.length; i++) {
      if (boxes[i].checked) {
        var lbl = boxes[i].getAttribute('data-iep-label') || boxes[i].value || '';
        if (lbl) {
          labels.push(lbl.trim());
        }
      }
    }
    var targets = studio.querySelectorAll('[data-iep-bind="' + groupKey + '"]');
    var text = labels.length > 0 ? labels.join(', ') : 'None specified';
    for (var j = 0; j < targets.length; j++) {
      targets[j].textContent = text;
    }
  }

  function syncSpecialFactors(studio) {
    var rows = studio.querySelectorAll('[data-special-factor-row]');
    if (!rows.length) {
      return;
    }
    var activeItems = [];
    for (var i = 0; i < rows.length; i++) {
      var box = rows[i].querySelector('input[type="checkbox"]');
      var label = rows[i].getAttribute('data-special-factor-label') || '';
      var noteEl = rows[i].querySelector('input[type="text"], textarea');
      if (box && box.checked && label) {
        var note = noteEl ? (noteEl.value || '').trim() : '';
        activeItems.push(note ? label + ': ' + note : label);
      }
    }
    var targets = studio.querySelectorAll('[data-iep-bind="specialFactorsSummary"]');
    var text = activeItems.length > 0 ? activeItems.join(' · ') : 'None flagged';
    for (var j = 0; j < targets.length; j++) {
      targets[j].textContent = text;
    }
  }

  function switchRightTab(studio, tabName) {
    var tabs = studio.querySelectorAll('[data-studio-right-tab]');
    var panels = studio.querySelectorAll('[data-studio-right-panel]');
    for (var i = 0; i < tabs.length; i++) {
      var active = tabs[i].getAttribute('data-studio-right-tab') === tabName;
      tabs[i].setAttribute('aria-selected', active ? 'true' : 'false');
    }
    for (var j = 0; j < panels.length; j++) {
      var show = panels[j].getAttribute('data-studio-right-panel') === tabName;
      panels[j].hidden = !show;
    }
  }

  function switchMobilePane(studio, pane) {
    studio.setAttribute('data-mobile-pane', pane);
    var btns = studio.querySelectorAll('[data-studio-mobile-tab]');
    for (var i = 0; i < btns.length; i++) {
      var active = btns[i].getAttribute('data-studio-mobile-tab') === pane;
      btns[i].setAttribute('aria-selected', active ? 'true' : 'false');
    }
    if (pane === 'doc') {
      switchRightTab(studio, 'doc');
    } else if (pane === 'context') {
      switchRightTab(studio, 'context');
    }
  }

  function initStudio(studio) {
    if (!studio || studio.getAttribute('data-studio-bound') === '1') {
      return;
    }
    studio.setAttribute('data-studio-bound', '1');

    var isDirty = false;
    var activeSection = studio.getAttribute('data-active-section') || '';

    function markDirty() {
      if (!isDirty) {
        isDirty = true;
        setSaveState(studio, 'dirty', 'Unsaved changes');
      }
    }

    function markSaved(message) {
      isDirty = false;
      setSaveState(studio, 'saved', 'All changes saved');
      if (message) {
        showLiveBanner(studio, 'ok', message);
      }
    }

    /* Scroll active Live IEP Document section into view inside right pane on initial load. */
    if (activeSection) {
      var activeDocSection = studio.querySelector('[data-doc-section="' + activeSection + '"]');
      if (activeDocSection && typeof activeDocSection.scrollIntoView === 'function') {
        try {
          activeDocSection.scrollIntoView({ block: 'nearest', behavior: 'auto' });
        } catch (_ignored) {
          activeDocSection.scrollIntoView();
        }
      }
    }

    /* Right-pane tab switching (Live IEP Document / Student Context). */
    studio.addEventListener('click', function (event) {
      var rightTab = event.target && event.target.closest ? event.target.closest('[data-studio-right-tab]') : null;
      if (rightTab) {
        event.preventDefault();
        switchRightTab(studio, rightTab.getAttribute('data-studio-right-tab') || 'doc');
        return;
      }

      var mobileTab = event.target && event.target.closest ? event.target.closest('[data-studio-mobile-tab]') : null;
      if (mobileTab) {
        event.preventDefault();
        switchMobilePane(studio, mobileTab.getAttribute('data-studio-mobile-tab') || 'edit');
        return;
      }

      /* Quick-pick accommodation preset fills the Add Accommodation form. */
      var presetBtn = event.target && event.target.closest ? event.target.closest('[data-accomm-preset]') : null;
      if (presetBtn) {
        event.preventDefault();
        var cat = presetBtn.getAttribute('data-preset-category') || 'instructional';
        var scope = presetBtn.getAttribute('data-preset-scope') || 'classroom';
        var desc = presetBtn.getAttribute('data-preset-description') || '';
        var form = studio.querySelector('[data-accomm-add-form]');
        if (form) {
          var catEl = form.querySelector('[name="category"]');
          var scopeEl = form.querySelector('[name="accommodationScope"]');
          var descEl = form.querySelector('[name="description"]');
          if (catEl) { catEl.value = cat; }
          if (scopeEl) { scopeEl.value = scope; }
          if (descEl) {
            descEl.value = desc;
            descEl.focus();
          }
          markDirty();
        }
        return;
      }

      /* PWN Element 1 helper button. */
      var prefillBtn = event.target && event.target.closest ? event.target.closest('[data-pwn-prefill]') : null;
      if (prefillBtn) {
        event.preventDefault();
        var targetId = prefillBtn.getAttribute('data-pwn-prefill-target') || '';
        var prefillText = prefillBtn.getAttribute('data-pwn-prefill-text') || '';
        var targetEl = targetId ? document.getElementById(targetId) : null;
        if (targetEl && prefillText) {
          targetEl.value = prefillText;
          targetEl.focus();
          markDirty();
        }
        return;
      }

      /* Unsaved-change guard on section-navigation links. */
      var navLink = event.target && event.target.closest ? event.target.closest('[data-studio-nav-link]') : null;
      if (navLink && isDirty) {
        var proceed = window.confirm('You have unsaved changes in this section. Leave without saving?');
        if (!proceed) {
          event.preventDefault();
        } else {
          isDirty = false;
        }
      }
    });

    /* Meeting Mode section picker auto-navigation. */
    var meetingSelect = studio.querySelector('[data-meeting-section-select]');
    if (meetingSelect) {
      meetingSelect.addEventListener('change', function () {
        if (isDirty) {
          var ok = window.confirm('You have unsaved changes in this section. Switch sections without saving?');
          if (!ok) {
            meetingSelect.value = activeSection;
            return;
          }
          isDirty = false;
        }
        var selectForm = meetingSelect.form;
        if (selectForm) {
          selectForm.submit();
        }
      });
    }

    /* Live input/change sync from active editor controls to [data-iep-bind] elements. */
    function handleFieldEvent(event) {
      var el = event.target;
      if (!el || !el.closest) {
        return;
      }
      var form = el.closest('[data-studio-form]');
      if (form) {
        markDirty();
      }
      if (el.hasAttribute('data-iep-source')) {
        syncSingleBinding(studio, el);
      }
      if (el.hasAttribute('data-iep-group')) {
        syncGroupBinding(studio, el.getAttribute('data-iep-group'));
      }
      if (el.closest('[data-special-factor-row]')) {
        syncSpecialFactors(studio);
      }
    }

    studio.addEventListener('input', handleFieldEvent);
    studio.addEventListener('change', handleFieldEvent);

    /* Progressive AJAX saves for [data-studio-ajax="true"] forms. */
    studio.addEventListener('submit', function (event) {
      var form = event.target && event.target.closest ? event.target.closest('form[data-studio-ajax="true"]') : null;
      if (!form) {
        /* Standard navigation or full-post form: clear dirty flag so beforeunload does not prompt. */
        isDirty = false;
        return;
      }
      if (typeof window.fetch !== 'function' || typeof window.FormData !== 'function') {
        isDirty = false;
        return;
      }

      event.preventDefault();
      var formData = new FormData(form);
      if (event.submitter && event.submitter.name) {
        formData.append(event.submitter.name, event.submitter.value || '');
      }

      var params = new URLSearchParams();
      formData.forEach(function (val, key) {
        if (typeof val === 'string') {
          params.append(key, val);
        }
      });

      var headers = {
        'Accept': 'application/json',
        'X-Requested-With': 'XMLHttpRequest',
        'Content-Type': 'application/x-www-form-urlencoded;charset=UTF-8'
      };
      var csrfInput = form.querySelector('input[name="_csrf"]');
      if (csrfInput && csrfInput.value) {
        headers['X-CSRF-TOKEN'] = csrfInput.value;
      }

      setSaveState(studio, 'saving', 'Saving...');
      showLiveBanner(studio, '', '');

      window.fetch(form.action, {
        method: 'POST',
        credentials: 'same-origin',
        headers: headers,
        body: params.toString()
      }).then(function (resp) {
        var ct = (resp.headers.get('Content-Type') || '').toLowerCase();
        if (ct.indexOf('application/json') !== -1) {
          return resp.json().then(function (data) {
            return { ok: resp.ok, status: resp.status, data: data };
          });
        }
        return { ok: resp.ok, status: resp.status, data: null };
      }).then(function (result) {
        if (result.ok && result.data && result.data.ok !== false) {
          var msg = result.data.message || 'Changes saved.';
          markSaved(msg);
          if (result.data.reload) {
            var nextUrl = result.data.redirectUrl || window.location.href;
            window.location.assign(nextUrl);
          }
        } else {
          var errMsg = (result.data && result.data.error)
            ? result.data.error
            : ('Save failed (HTTP ' + result.status + ').');
          setSaveState(studio, 'error', 'Save failed');
          showLiveBanner(studio, 'error', errMsg);
        }
      }).catch(function () {
        setSaveState(studio, 'error', 'Network error');
        showLiveBanner(studio, 'error', 'Could not reach server. Please try saving again.');
      });
    });

    window.addEventListener('beforeunload', function (event) {
      if (isDirty) {
        event.preventDefault();
        event.returnValue = '';
      }
    });
  }

  function boot() {
    var studios = document.querySelectorAll('[data-sped-studio]');
    for (var i = 0; i < studios.length; i++) {
      initStudio(studios[i]);
    }
  }

  window.__hydrogenInit_spedIepStudio = boot;
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', boot);
  } else {
    boot();
  }
})();
