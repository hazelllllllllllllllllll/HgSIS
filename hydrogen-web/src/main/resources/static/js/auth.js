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

  /* ---- 5. Track launch: the other tiles swing off, the selected one holds while its school opens ----
     Beat one, at the press: the other tiles swing off and the selected tile holds where it is, with the
     loader running, while the form is sent in the background, once, with exactly what the button would
     have sent. The server sets the school and answers with its home. Beat two, when that answer is in
     and the others have had 170ms to clear: the selected tile swings off in 180ms and the page goes to
     the address the server gave. Should the background send come to nothing, the form goes the ordinary
     way and the tile holds until the browser has the next page.
     Classes only (ui/motion.css, .motion-flyout-*). With reduced motion nothing here runs and the button
     sends the form at once, as it does with JavaScript disabled. */

  var trackForm = document.querySelector('form.h-track-form');
  var trackGrid = trackForm ? trackForm.querySelector('.h-track-grid') : null;
  var TRACK_CARD = 'button.h-track-card[name="track"]';
  var TRACK_STAGE = 'motion-launching';
  var TRACK_SIBLING = 'motion-flyout-sibling';
  var TRACK_HOLDING = 'motion-flyout-holding';
  var TRACK_CHOSEN = 'motion-flyout-chosen';
  var TRACK_SWING = 'motion-tile-chosen-flyout'; /* the keyframes whose end sends the page on */
  var TRACK_PLACES = 12; /* motion-flyout-s0 to -s11, one --motion-flyout-step apart */
  var TRACK_PLACE_GAP = 4; /* neighbours sit four places apart until the list is too long for that */
  var TRACK_CLEAR_MS = 170; /* the others get this long to clear the list before the selected tile may go */
  var TRACK_SWING_MS = 220; /* the swing is 180ms; should its end never be heard, the page goes anyway */
  var TRACK_FAILSAFE_MS = 8000; /* still here: nothing opened, so give the tiles back */
  var trackPlaces = [];
  var trackLaunching = false;
  var trackRun = 0; /* which launch this is: an answer to an earlier one is let drop */
  var trackChosen = null;
  var trackStartedAt = 0;
  var trackTimer = null;
  var trackFailsafe = null;
  var trackRequest = null;
  var trackSwingEnd = null;
  var trackCarrier = null;

  for (var place = 0; place < TRACK_PLACES; place += 1) {
    trackPlaces.push('motion-flyout-s' + place);
  }

  function trackNow() {
    return window.performance && typeof window.performance.now === 'function' ? window.performance.now() : Date.now();
  }

  function clearTrackTimers() {
    if (trackTimer !== null) {
      window.clearTimeout(trackTimer);
      trackTimer = null;
    }
    if (trackFailsafe !== null) {
      window.clearTimeout(trackFailsafe);
      trackFailsafe = null;
    }
  }

  /* Eight seconds and the page is still this one: the tiles come back and the loader stops, so the list
     can be used again. A send still on its way is left to land. */
  function armTrackFailsafe() {
    if (trackFailsafe !== null) {
      window.clearTimeout(trackFailsafe);
    }
    trackFailsafe = window.setTimeout(function () {
      trackFailsafe = null;
      resetTrackLaunch();
      if (loader) {
        loader.classList.remove('is-active');
      }
    }, TRACK_FAILSAFE_MS);
  }

  /* Every tile back on the list and the list answering again. */
  function resetTrackLaunch() {
    clearTrackTimers();
    trackLaunching = false;
    if (trackChosen && trackSwingEnd) {
      trackChosen.removeEventListener('animationend', trackSwingEnd);
    }
    trackSwingEnd = null;
    trackChosen = null;
    if (trackCarrier && trackCarrier.parentNode) {
      trackCarrier.parentNode.removeChild(trackCarrier);
    }
    trackCarrier = null;
    if (!trackGrid) {
      return;
    }
    trackGrid.classList.remove(TRACK_STAGE);
    Array.prototype.forEach.call(trackGrid.querySelectorAll('.h-track-card'), function (card) {
      card.classList.remove(TRACK_SIBLING, TRACK_HOLDING, TRACK_CHOSEN);
      card.classList.remove.apply(card.classList, trackPlaces);
    });
  }

  function dropTrackRequest() {
    var request = trackRequest;
    trackRequest = null;
    if (request) {
      try {
        request.abort();
      } catch (_err) { /* ignore */ }
    }
  }

  /* The ordinary way: the browser sends exactly what the button would have (its own track value, the
     remember box and the token) and loads what comes back. The selected tile goes on holding until then. */
  function submitTrack(card) {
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

  /* The background send came to nothing (no answer, an error, an address that is not this site's): the
     form goes the ordinary way, with the count started over. A list already given back to the reader
     is left as it is, for the reader to press again. */
  function fallBackTrack(card) {
    if (!trackLaunching) {
      return;
    }
    armTrackFailsafe();
    submitTrack(card);
  }

  /* Where the server sent the browser once the school was set, when that is a page of this site that
     answered well; or nothing, and the form goes the ordinary way. */
  function trackLanding(resp) {
    if (!resp || !resp.ok || !resp.redirected || !resp.url) {
      return '';
    }
    try {
      var landed = new window.URL(resp.url, window.location.href);
      return landed.origin === window.location.origin ? landed.href : '';
    } catch (_err) {
      return '';
    }
  }

  /* Beat two: the selected tile swings off, and the page follows it out. */
  function swingTrack(url, run) {
    trackTimer = null;
    if (run !== trackRun) {
      return;
    }
    var chosen = trackChosen;
    var gone = false;
    function go() {
      if (gone) {
        return;
      }
      gone = true;
      if (trackTimer !== null) {
        window.clearTimeout(trackTimer);
        trackTimer = null;
      }
      if (run !== trackRun) {
        return;
      }
      /* The tiles stay off and the loader runs until the page is replaced; the count starts over. */
      if (trackLaunching) {
        armTrackFailsafe();
      }
      window.location.assign(url);
    }
    if (!trackLaunching || !chosen || prefersReducedMotion()) {
      go();
      return;
    }
    trackSwingEnd = function (event) {
      if (event.target === chosen && event.animationName === TRACK_SWING) {
        go();
      }
    };
    chosen.addEventListener('animationend', trackSwingEnd);
    chosen.classList.remove(TRACK_HOLDING);
    chosen.classList.add(TRACK_CHOSEN);
    trackTimer = window.setTimeout(go, TRACK_SWING_MS);
  }

  /* The school is open. A list given back to the reader meanwhile has no tile to swing, and just goes. */
  function openTrack(url, run) {
    var wait = trackLaunching ? TRACK_CLEAR_MS - (trackNow() - trackStartedAt) : 0;
    if (wait > 0) {
      trackTimer = window.setTimeout(function () {
        swingTrack(url, run);
      }, wait);
    } else {
      swingTrack(url, run);
    }
  }

  /* The form, sent once in the background while the selected tile holds. */
  function sendTrack(card, run) {
    var request = null;
    var options;
    try {
      var body = new window.URLSearchParams();
      new window.FormData(trackForm).forEach(function (value, key) {
        if (typeof value === 'string') {
          body.append(key, value);
        }
      });
      body.append(card.name, card.value);
      options = {
        method: 'POST',
        body: body,
        headers: { 'Accept': 'text/html' },
        credentials: 'same-origin',
        redirect: 'follow'
      };
      if (typeof window.AbortController === 'function') {
        request = new window.AbortController();
        options.signal = request.signal;
      }
      trackRequest = request;
      window.fetch(trackForm.getAttribute('action') || window.location.href, options).then(function (resp) {
        if (run !== trackRun) {
          return;
        }
        trackRequest = null;
        var landed = trackLanding(resp);
        /* Only the address is wanted: the page itself is loaded by the browser, next. */
        if (resp && resp.body && typeof resp.body.cancel === 'function') {
          resp.body.cancel().catch(function () { /* ignore */ });
        }
        if (landed) {
          openTrack(landed, run);
        } else {
          fallBackTrack(card);
        }
      }).catch(function () {
        if (run !== trackRun) {
          return;
        }
        trackRequest = null;
        fallBackTrack(card);
      });
    } catch (_err) {
      /* No fetch here, or the form could not be read: the ordinary way. */
      trackRequest = null;
      fallBackTrack(card);
    }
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
    /* An earlier send that never answered gives way to this one. */
    dropTrackRequest();
    trackRun += 1;
    trackLaunching = true;
    trackChosen = chosen;
    trackStartedAt = trackNow();
    trackGrid.classList.add(TRACK_STAGE);
    for (var j = 0; j < others.length; j += 1) {
      others[j].classList.add(TRACK_SIBLING, trackPlaces[Math.round(j * gap)]);
    }
    chosen.classList.add(TRACK_HOLDING);
    if (loader) {
      loader.classList.add('is-active');
    }
    armTrackFailsafe();
    sendTrack(chosen, trackRun);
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
     it is seen, so no tile is missing or still holding, stop the loader, and let go of a send that
     belonged to the visit before. A first showing has nothing to put back, and must not undo a launch
     started while the page was still loading. */
  window.addEventListener('pageshow', function (event) {
    var restored = Boolean(event && event.persisted);
    if (!restored && trackLaunching) {
      return;
    }
    if (restored) {
      trackRun += 1;
      dropTrackRequest();
    }
    resetTrackLaunch();
    if (loader && restored) {
      loader.classList.remove('is-active');
    }
  });
})();
