/* Progressive enhancement for the two-plane sign-in and second-factor screens.
   Zero inline styles, strict CSP compatible, 100% functional with JavaScript disabled. */
(function () {
  'use strict';

  var DARK_KEY = 'hydrogen.auth.darkMode';
  var CONTRAST_KEY = 'hydrogen.auth.highContrast';

  function readPref(key) {
    try {
      return window.localStorage.getItem(key) === '1';
    } catch (_err) {
      return false;
    }
  }

  function writePref(key, enabled) {
    try {
      if (enabled) {
        window.localStorage.setItem(key, '1');
      } else {
        window.localStorage.removeItem(key);
      }
    } catch (_err) {
      /* Storage may be unavailable in private browsing modes. */
    }
  }

  function prefersReducedMotion() {
    if (document.body.classList.contains('a11y-reduced-motion')) {
      return true;
    }
    return Boolean(window.matchMedia && window.matchMedia('(prefers-reduced-motion: reduce)').matches);
  }

  /* ---- 1. Pre-auth Dark mode / High contrast utility toggles ---- */

  var footer = document.querySelector('[data-auth-footer]');
  var darkToggle = document.querySelector('[data-auth-toggle="dark"]');
  var contrastToggle = document.querySelector('[data-auth-toggle="contrast"]');

  function syncThemeClasses() {
    var darkOn = document.body.classList.contains('dark-mode');
    var contrastOn = document.body.classList.contains('a11y-contrast');
    if (darkToggle) {
      darkToggle.setAttribute('aria-pressed', darkOn ? 'true' : 'false');
    }
    if (contrastToggle) {
      contrastToggle.setAttribute('aria-pressed', contrastOn ? 'true' : 'false');
    }
  }

  if (readPref(DARK_KEY)) {
    document.body.classList.add('dark-mode');
  }
  if (readPref(CONTRAST_KEY)) {
    document.body.classList.add('a11y-contrast');
  }
  syncThemeClasses();

  if (footer) {
    footer.hidden = false;
  }

  if (darkToggle) {
    darkToggle.addEventListener('click', function () {
      var next = !document.body.classList.contains('dark-mode');
      document.body.classList.toggle('dark-mode', next);
      writePref(DARK_KEY, next);
      syncThemeClasses();
    });
  }

  if (contrastToggle) {
    contrastToggle.addEventListener('click', function () {
      var next = !document.body.classList.contains('a11y-contrast');
      document.body.classList.toggle('a11y-contrast', next);
      writePref(CONTRAST_KEY, next);
      syncThemeClasses();
    });
  }

  /* ---- 2. Parent Portal rail row focuses & highlights #emailInput ---- */

  var parentPortalLink = document.querySelector('[data-auth-parent-portal]');
  var emailInput = document.getElementById('emailInput');
  var highlightTimer = null;

  if (parentPortalLink && emailInput) {
    parentPortalLink.addEventListener('click', function (event) {
      event.preventDefault();
      emailInput.focus();
      emailInput.select();
      emailInput.classList.add('is-portal-highlight');
      if (highlightTimer !== null) {
        window.clearTimeout(highlightTimer);
      }
      highlightTimer = window.setTimeout(function () {
        emailInput.classList.remove('is-portal-highlight');
        highlightTimer = null;
      }, 1400);
    });
  }

  /* ---- 3. Optional 6-cell digit entry enhancement for numeric OTP inputs ---- */

  var otpInput = document.querySelector('[data-auth-otp]');
  if (otpInput && otpInput.parentNode) {
    var grid = document.createElement('div');
    grid.className = 'h-auth-otp-grid';
    grid.setAttribute('role', 'group');
    grid.setAttribute('aria-label', 'Six-digit code');

    var cells = [];

    function syncHiddenOtp() {
      var value = '';
      for (var i = 0; i < cells.length; i += 1) {
        value += cells[i].value;
      }
      otpInput.value = value;
    }

    function fillFrom(startIndex, rawText) {
      var digits = String(rawText || '').replace(/\D+/g, '');
      if (!digits) {
        return;
      }
      var cursor = startIndex;
      for (var d = 0; d < digits.length && cursor < cells.length; d += 1) {
        cells[cursor].value = digits.charAt(d);
        cursor += 1;
      }
      syncHiddenOtp();
      if (cursor < cells.length) {
        cells[cursor].focus();
      } else {
        cells[cells.length - 1].focus();
      }
    }

    for (var idx = 0; idx < 6; idx += 1) {
      (function (index) {
        var cell = document.createElement('input');
        cell.type = 'text';
        cell.inputMode = 'numeric';
        cell.maxLength = 1;
        cell.pattern = '[0-9]';
        cell.required = true;
        cell.autocomplete = index === 0 ? 'one-time-code' : 'off';
        cell.className = 'h-auth-otp-cell';
        cell.setAttribute('aria-label', 'Digit ' + (index + 1) + ' of 6');

        cell.addEventListener('input', function () {
          var digits = cell.value.replace(/\D+/g, '');
          if (digits.length > 1) {
            fillFrom(index, digits);
            return;
          }
          cell.value = digits;
          syncHiddenOtp();
          if (digits && index < 5) {
            cells[index + 1].focus();
          }
        });

        cell.addEventListener('keydown', function (event) {
          if (event.key === 'Backspace' && !cell.value && index > 0) {
            cells[index - 1].focus();
            cells[index - 1].value = '';
            syncHiddenOtp();
          } else if (event.key === 'ArrowLeft' && index > 0) {
            event.preventDefault();
            cells[index - 1].focus();
          } else if (event.key === 'ArrowRight' && index < 5) {
            event.preventDefault();
            cells[index + 1].focus();
          }
        });

        cell.addEventListener('paste', function (event) {
          var clipboard = event.clipboardData || window.clipboardData;
          if (!clipboard) {
            return;
          }
          var pasted = clipboard.getData('text');
          if (pasted) {
            event.preventDefault();
            fillFrom(index, pasted);
          }
        });

        cells.push(cell);
        grid.appendChild(cell);
      })(idx);
    }

    otpInput.required = false;
    otpInput.tabIndex = -1;
    otpInput.classList.add('h-auth-otp-hidden');
    otpInput.parentNode.insertBefore(grid, otpInput.nextSibling);

    if (otpInput.value) {
      fillFrom(0, otpInput.value);
    } else if (document.activeElement === otpInput || otpInput.hasAttribute('autofocus')) {
      cells[0].focus();
    }
  }

  /* ---- 4. Indeterminate 5-square submit loader (respecting reduced motion) ---- */

  var loader = document.querySelector('[data-auth-loader]');
  var forms = document.querySelectorAll('[data-auth-form]');
  if (loader && forms.length > 0) {
    Array.prototype.forEach.call(forms, function (form) {
      form.addEventListener('submit', function () {
        if (!prefersReducedMotion()) {
          loader.classList.add('is-active');
        }
      });
    });
  }

  /* ---- 5. Track launch: the other tiles swing off first, then the selected one, then the form goes ----
     Classes only (ui/motion.css, .motion-flyout-*). With reduced motion nothing here runs and the button
     sends the form at once, as it does with JavaScript disabled. */

  var trackForm = document.querySelector('form.h-track-form');
  var trackGrid = trackForm ? trackForm.querySelector('.h-track-grid') : null;
  var TRACK_CARD = 'button.h-track-card[name="track"]';
  var TRACK_STAGE = 'motion-launching';
  var TRACK_SIBLING = 'motion-flyout-sibling';
  var TRACK_CHOSEN = 'motion-flyout-chosen';
  var TRACK_PLACES = 12; /* motion-flyout-s0 to -s11, one --motion-flyout-step apart */
  var TRACK_PLACE_GAP = 4; /* neighbours sit four places apart until the list is too long for that */
  var TRACK_LAUNCH_MS = 310; /* the selected tile is nearly off its hinge: send the form */
  var TRACK_RECOVER_MS = 6000; /* still here: the form never went, so give the tiles back */
  var trackPlaces = [];
  var trackLaunching = false;
  var trackTimer = null;
  var trackRecover = null;
  var trackCarrier = null;

  for (var place = 0; place < TRACK_PLACES; place += 1) {
    trackPlaces.push('motion-flyout-s' + place);
  }

  function clearTrackTimers() {
    if (trackTimer !== null) {
      window.clearTimeout(trackTimer);
      trackTimer = null;
    }
    if (trackRecover !== null) {
      window.clearTimeout(trackRecover);
      trackRecover = null;
    }
  }

  /* Every tile back on the list and the list answering again. */
  function resetTrackLaunch() {
    clearTrackTimers();
    trackLaunching = false;
    if (trackCarrier && trackCarrier.parentNode) {
      trackCarrier.parentNode.removeChild(trackCarrier);
    }
    trackCarrier = null;
    if (!trackGrid) {
      return;
    }
    trackGrid.classList.remove(TRACK_STAGE);
    Array.prototype.forEach.call(trackGrid.querySelectorAll('.h-track-card'), function (card) {
      card.classList.remove(TRACK_SIBLING, TRACK_CHOSEN);
      card.classList.remove.apply(card.classList, trackPlaces);
    });
  }

  /* Sends exactly what the button would have: its own track value, the remember box and the token. */
  function submitTrack(card) {
    trackTimer = null;
    trackRecover = window.setTimeout(function () {
      trackRecover = null;
      resetTrackLaunch();
      if (loader) {
        loader.classList.remove('is-active');
      }
    }, TRACK_RECOVER_MS);
    if (typeof trackForm.requestSubmit === 'function') {
      try {
        trackForm.requestSubmit(card);
        return;
      } catch (_err) {
        /* Fall through to the hidden field. */
      }
    }
    trackCarrier = document.createElement('input');
    trackCarrier.type = 'hidden';
    trackCarrier.name = card.name;
    trackCarrier.value = card.value;
    trackForm.appendChild(trackCarrier);
    window.HTMLFormElement.prototype.submit.call(trackForm);
  }

  function launchTrack(chosen) {
    var cards = trackGrid.querySelectorAll('.h-track-card');
    var others = [];
    for (var i = 0; i < cards.length; i += 1) {
      if (cards[i] !== chosen) {
        others.push(cards[i]);
      }
    }
    /* The list is one column, so the order on the page is the order of the wave. */
    var gap = others.length > 1 ? Math.min(TRACK_PLACE_GAP, (TRACK_PLACES - 1) / (others.length - 1)) : 0;
    trackLaunching = true;
    trackGrid.classList.add(TRACK_STAGE);
    for (var j = 0; j < others.length; j += 1) {
      others[j].classList.add(TRACK_SIBLING, trackPlaces[Math.round(j * gap)]);
    }
    chosen.classList.add(TRACK_CHOSEN);
    if (loader) {
      loader.classList.add('is-active');
    }
    trackTimer = window.setTimeout(function () {
      submitTrack(chosen);
    }, TRACK_LAUNCH_MS);
  }

  if (trackForm && trackGrid) {
    trackForm.addEventListener('click', function (event) {
      var target = event.target;
      var card = target && target.closest ? target.closest(TRACK_CARD) : null;
      if (!card || !trackGrid.contains(card)) {
        return;
      }
      if (trackLaunching) {
        /* One launch at a time: a second press, or Enter held down, changes nothing. */
        event.preventDefault();
        return;
      }
      if (event.defaultPrevented || card.disabled) {
        return;
      }
      /* A press with a modifier key belongs to the browser (a new tab, a new view). */
      if (event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) {
        return;
      }
      if (prefersReducedMotion()) {
        return;
      }
      event.preventDefault();
      launchTrack(card);
    });
  }

  /* A page brought back by Back or Forward is the one that was left: take every launch class off before
     it is seen, so no tile is missing, and stop the loader. A first showing has nothing to put back, and
     must not undo a launch started while the page was still loading. */
  window.addEventListener('pageshow', function (event) {
    if (!(event && event.persisted) && trackLaunching) {
      return;
    }
    resetTrackLaunch();
    if (loader && event && event.persisted) {
      loader.classList.remove('is-active');
    }
  });
})();
