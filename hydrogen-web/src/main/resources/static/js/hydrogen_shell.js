/* Hydrogen B3-C shell behaviour. Everything here is an enhancement: the page works without it. */
(function () {
  'use strict';

  if (window.__hydrogenBound_shell) {
    if (typeof window.__hydrogenInit_shell === 'function') {
      window.__hydrogenInit_shell();
    }
    return;
  }
  window.__hydrogenBound_shell = true;

  var COOKIE = 'hydrogen_privacy_blur';
  var BLURRED = 'is-privacy-blurred';
  var STORAGE_THEME = 'hydrogen_ui_theme';
  var STORAGE_AUTH_DARK = 'hydrogen.auth.darkMode';
  var STORAGE_AUTH_CONTRAST = 'hydrogen.auth.highContrast';
  var STORAGE_DENSITY = 'hydrogen_orbit_compressed';
  var DISMISSIBLE_DETAILS_SELECTOR = '[data-b3c-account], [data-pt-switcher], .b3c-pivots__more, [data-orbit-reports], [data-orbit-scope-picker]';

  function safeStorageGet(key) {
    try { return window.localStorage ? window.localStorage.getItem(key) : null; } catch (_err) { return null; }
  }

  function safeStorageSet(key, value) {
    try {
      if (!window.localStorage) { return; }
      if (value === null || value === undefined) {
        window.localStorage.removeItem(key);
      } else {
        window.localStorage.setItem(key, value);
      }
    } catch (_err) { /* ignore storage restrictions */ }
  }

  /* ---- Theme (light / dark / contrast) & Density (standard / compact) preferences ---- */

  function readSavedTheme() {
    var saved = safeStorageGet(STORAGE_THEME);
    if (saved === 'light' || saved === 'dark' || saved === 'contrast') {
      return saved;
    }
    if (safeStorageGet(STORAGE_AUTH_CONTRAST) === '1') { return 'contrast'; }
    if (safeStorageGet(STORAGE_AUTH_DARK) === '1') { return 'dark'; }
    return 'light';
  }

  function applyThemePreference(theme, persist) {
    var normalized = (theme === 'dark' || theme === 'contrast') ? theme : 'light';
    if (document.body) {
      document.body.classList.toggle('dark-mode', normalized === 'dark');
      document.body.classList.toggle('a11y-contrast', normalized === 'contrast');
    }
    Array.prototype.forEach.call(document.querySelectorAll('[data-ui-theme]'), function (btn) {
      var active = btn.getAttribute('data-ui-theme') === normalized;
      btn.setAttribute('aria-pressed', active ? 'true' : 'false');
      btn.classList.toggle('app-button--main', active);
      btn.classList.toggle('app-button--standard', !active);
    });
    if (persist) {
      safeStorageSet(STORAGE_THEME, normalized);
      safeStorageSet(STORAGE_AUTH_DARK, normalized === 'dark' ? '1' : null);
      safeStorageSet(STORAGE_AUTH_CONTRAST, normalized === 'contrast' ? '1' : null);
    }
  }

  function applyDensityPreference(density, persist) {
    var compact = density === 'compact';
    if (document.body) {
      document.body.classList.toggle('orbit-compressed', compact);
    }
    Array.prototype.forEach.call(document.querySelectorAll('[data-ui-density]'), function (btn) {
      var active = btn.getAttribute('data-ui-density') === (compact ? 'compact' : 'standard');
      btn.setAttribute('aria-pressed', active ? 'true' : 'false');
      btn.classList.toggle('app-button--main', active);
      btn.classList.toggle('app-button--standard', !active);
    });
    var compressBtn = document.querySelector('[data-orbit-compress]');
    if (compressBtn) {
      compressBtn.setAttribute('aria-pressed', compact ? 'true' : 'false');
    }
    if (persist) {
      safeStorageSet(STORAGE_DENSITY, compact ? '1' : '0');
    }
  }

  /* ---- Quick Jump: Ctrl+K, Cmd+K, or "/" outside a text field focuses it ---- */

  function getQuickJump() {
    return document.querySelector('[data-quick-jump]');
  }

  function inTextField(element) {
    if (!element) { return false; }
    var tag = element.tagName;
    return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || element.isContentEditable;
  }

  function syncQuickJumpHint() {
    var hint = document.querySelector('[data-quick-jump-hint]');
    if (hint && /Mac|iPhone|iPad/.test(navigator.platform || navigator.userAgent || '')) {
      hint.textContent = '⌘K';
    }
  }

  /* ---- Privacy Blur: flip the class and the cookie now; the form post does the same without script ---- */

  function syncPrivacyBlurUi(turnOn) {
    Array.prototype.forEach.call(document.querySelectorAll('body, [data-b3c-shell]'), function (element) {
      element.classList.toggle(BLURRED, turnOn);
    });
    Array.prototype.forEach.call(document.querySelectorAll('[data-privacy-blur-badge]'), function (badge) {
      badge.hidden = !turnOn;
    });
    Array.prototype.forEach.call(document.querySelectorAll('[data-privacy-blur-toggle]'), function (syncForm) {
      var button = syncForm.querySelector('button');
      var state = syncForm.querySelector('[data-privacy-blur-state]');
      var glyph = button ? button.querySelector('.icon') : null;
      if (button) {
        button.setAttribute('aria-pressed', turnOn ? 'true' : 'false');
        button.setAttribute('aria-label', 'Privacy Blur: ' + (turnOn ? 'On' : 'Off'));
      }
      if (state) { state.textContent = turnOn ? 'On' : 'Off'; }
      if (glyph && window.L24Icon) { window.L24Icon.set(glyph, turnOn ? 'lock' : 'visibility'); }
      if (syncForm.elements && syncForm.elements.blur) {
        syncForm.elements.blur.value = turnOn ? 'off' : 'on';
      }
    });
  }

  document.addEventListener('submit', function (event) {
    var form = event.target && event.target.closest ? event.target.closest('[data-privacy-blur-toggle]') : null;
    if (!form) { return; }
    event.preventDefault();
    var turnOn = form.elements && form.elements.blur ? form.elements.blur.value === 'on' : false;
    document.cookie = COOKIE + '=' + (turnOn ? '1; Path=/; SameSite=Lax' :
      '; Path=/; SameSite=Lax; Max-Age=0');
    syncPrivacyBlurUi(turnOn);
  });

  /* ---- Quick Jump on a phone: the bar's search button opens the field as a full-screen sheet; Escape or the
     close button puts it away. Without script the button is a link to the student list's own search. ---- */

  function setQuickSheet(open) {
    if (document.body) {
      document.body.classList.toggle('is-quick-open', open);
    }
    var quickJump = getQuickJump();
    var quickOpen = document.querySelector('[data-quick-jump-open]');
    if (open && quickJump) {
      quickJump.focus();
    } else if (!open && quickOpen) {
      quickOpen.focus();
    }
  }

  /* ---- Phone menu: the bar's menu button opens the module list over the page, and Escape closes it ---- */

  var phoneCloseTimer = null;

  function setPhoneMenu(open) {
    var phoneMenu = document.getElementById('frame-phone-menu');
    var menuButton = document.querySelector('[data-frame-menu-button]');
    if (phoneMenu) {
      phoneMenu.classList.remove('motion-turnstile-out');
      phoneMenu.hidden = !open;
    }
    if (menuButton) {
      menuButton.setAttribute('aria-expanded', open ? 'true' : 'false');
      menuButton.setAttribute('aria-label', open ? 'Close menu' : 'Menu');
    }
    if (document.body) {
      document.body.classList.toggle('frame-phone-open', open);
    }
  }

  function closePhoneMenuImmediate() {
    if (phoneCloseTimer) {
      window.clearTimeout(phoneCloseTimer);
      phoneCloseTimer = null;
    }
    setPhoneMenu(false);
  }

  function closePhoneMenuSmooth() {
    var phoneMenu = document.getElementById('frame-phone-menu');
    var menuButton = document.querySelector('[data-frame-menu-button]');
    if (!phoneMenu || phoneMenu.hidden) { return; }
    if (isReducedMotion()) {
      closePhoneMenuImmediate();
      return;
    }
    phoneMenu.classList.add('motion-turnstile-out');
    if (menuButton) {
      menuButton.setAttribute('aria-expanded', 'false');
      menuButton.setAttribute('aria-label', 'Menu');
    }
    if (document.body) {
      document.body.classList.remove('frame-phone-open');
    }
    if (phoneCloseTimer) { window.clearTimeout(phoneCloseTimer); }
    phoneCloseTimer = window.setTimeout(function () {
      var currentMenu = document.getElementById('frame-phone-menu');
      if (currentMenu) {
        currentMenu.classList.remove('motion-turnstile-out');
        currentMenu.hidden = true;
      }
      phoneCloseTimer = null;
    }, 130);
  }

  /* ---- One-time delegated click & keyboard handlers for shell chrome, menus & quick jump ---- */

  document.addEventListener('click', function (event) {
    var target = event.target;
    if (target && target.closest) {
      var themeBtn = target.closest('[data-ui-theme]');
      if (themeBtn) {
        applyThemePreference(themeBtn.getAttribute('data-ui-theme'), true);
        return;
      }

      var densityBtn = target.closest('[data-ui-density]');
      if (densityBtn) {
        applyDensityPreference(densityBtn.getAttribute('data-ui-density'), true);
        return;
      }

      var quickOpen = target.closest('[data-quick-jump-open]');
      if (quickOpen && getQuickJump()) {
        event.preventDefault();
        setQuickSheet(true);
        return;
      }

      var quickClose = target.closest('[data-quick-jump-close]');
      if (quickClose) {
        setQuickSheet(false);
        return;
      }

      var menuButton = target.closest('[data-frame-menu-button]');
      if (menuButton) {
        var phoneMenu = document.getElementById('frame-phone-menu');
        if (phoneMenu) {
          if (phoneMenu.hidden) {
            if (phoneCloseTimer) { window.clearTimeout(phoneCloseTimer); phoneCloseTimer = null; }
            phoneMenu.classList.remove('motion-turnstile-out');
            setPhoneMenu(true);
          } else {
            closePhoneMenuSmooth();
          }
        }
        return;
      }
    }

    Array.prototype.forEach.call(document.querySelectorAll(DISMISSIBLE_DETAILS_SELECTOR), function (menu) {
      if (menu.open && (!target || !menu.contains(target))) {
        menu.open = false;
      }
    });
  });

  document.addEventListener('keydown', function (event) {
    var target = event.target;
    var quickJump = getQuickJump();

    if (quickJump) {
      if (target === quickJump) {
        if (event.key === 'Escape') {
          quickJump.blur();
          if (document.body && document.body.classList.contains('is-quick-open')) {
            setQuickSheet(false);
          }
          return;
        }
        if (event.key === 'Enter') {
          var typed = quickJump.value.trim();
          if (typed.length > 0) {
            event.preventDefault();
            window.location.assign('/quick-jump?q=' + encodeURIComponent(typed));
          }
          return;
        }
      }

      var isChord = (event.ctrlKey || event.metaKey) && !event.altKey && !event.shiftKey &&
        (event.key === 'k' || event.key === 'K');
      var isSlash = event.key === '/' && !event.ctrlKey && !event.metaKey && !event.altKey &&
        !inTextField(target);
      if (isChord || isSlash) {
        event.preventDefault();
        quickJump.focus();
        quickJump.select();
        return;
      }
    }

    if (event.key === 'Escape') {
      if (document.body && document.body.classList.contains('is-quick-open')) {
        setQuickSheet(false);
      }
      var phoneMenu = document.getElementById('frame-phone-menu');
      if (phoneMenu && !phoneMenu.hidden) {
        closePhoneMenuSmooth();
        var menuButton = document.querySelector('[data-frame-menu-button]');
        if (menuButton) { menuButton.focus(); }
      }
      Array.prototype.forEach.call(document.querySelectorAll(DISMISSIBLE_DETAILS_SELECTOR), function (menu) {
        if (menu.open) {
          menu.open = false;
          var trigger = menu.querySelector('summary');
          if (trigger) { trigger.focus(); }
        }
      });
    }
  });

  /* ---- Motion lifecycle: cross-document View Transitions, staggered entrance & instant nav progress ---- */

  var root = document.documentElement;
  var reduceQuery = window.matchMedia ? window.matchMedia('(prefers-reduced-motion: reduce)') : null;

  function isReducedMotion() {
    return (reduceQuery && reduceQuery.matches) ||
      (document.body && document.body.classList.contains('a11y-reduced-motion'));
  }

  function clearEntranceClasses() {
    root.classList.remove('motion-entering', 'motion-changing', 'motion-back');
  }

  function triggerEntrance(isBack) {
    if (isReducedMotion() || !document.getElementById('page-content')) { return; }
    root.classList.toggle('motion-back', Boolean(isBack));
    root.classList.add('motion-entering');
    window.setTimeout(function () {
      root.classList.remove('motion-entering', 'motion-back');
    }, 420);
  }

  /* Cross-document View Transition hooks (Chrome / Edge / Safari 18.2+). */
  window.addEventListener('pageswap', function (event) {
    if (!event || !event.viewTransition || isReducedMotion()) { return; }
    root.classList.add('motion-changing');
    var navType = event.activation && event.activation.navigationType;
    if (navType === 'traverse') {
      root.classList.add('motion-back');
    }
    event.viewTransition.finished.finally(clearEntranceClasses);
  });

  window.addEventListener('pagereveal', function (event) {
    root.classList.remove('is-navigating');
    if (isReducedMotion()) {
      clearEntranceClasses();
      return;
    }
    if (event && event.viewTransition) {
      root.classList.add('motion-changing');
      var navType = window.navigation && window.navigation.activation && window.navigation.activation.navigationType;
      triggerEntrance(navType === 'traverse');
      event.viewTransition.finished.finally(clearEntranceClasses);
    } else {
      triggerEntrance(false);
    }
  });

  /* Fallback entrance for browsers without pagereveal. */
  if (!('onpagereveal' in window)) {
    triggerEntrance(false);
  }

  /* ---- Inline Table Editing: instant in-place row & attached-panel editing without page reload.
     Every trigger still has a server-rendered href fallback (or native form) when script is unavailable. ---- */

  function findInlineScope(el) {
    return (el && el.closest) ? (el.closest('table') || document) : document;
  }

  function escapeAttrValue(value) {
    if (window.CSS && typeof window.CSS.escape === 'function') {
      return window.CSS.escape(value);
    }
    return String(value).replace(/["\\]/g, '\\$&');
  }

  function getInlineElements(scope, key) {
    var safe = escapeAttrValue(key);
    var panel = scope.querySelector('[data-inline-panel="' + safe + '"]');
    var subrow = scope.querySelector('[data-inline-subrow="' + safe + '"]');
    var ownerKey = panel ? (panel.getAttribute('data-inline-owner') || key) : key;
    var row = scope.querySelector('[data-inline-row="' + escapeAttrValue(ownerKey) + '"]');
    if (!row && panel && panel.previousElementSibling && panel.previousElementSibling.tagName === 'TR') {
      row = panel.previousElementSibling;
    }
    var toggle = scope.querySelector('[data-inline-edit-toggle="' + safe + '"]');
    var form = scope.querySelector('[data-inline-form="' + safe + '"]') ||
      (panel ? panel.querySelector('form') : null);
    return { key: key, row: row, subrow: subrow, panel: panel, toggle: toggle, form: form };
  }

  function focusFirstControl(containers) {
    var selector = 'input:not([type="hidden"]):not([disabled]), select:not([disabled]), textarea:not([disabled])';
    for (var i = 0; i < containers.length; i++) {
      var container = containers[i];
      if (!container || container.hidden) { continue; }
      var fields = container.querySelectorAll(selector);
      for (var j = 0; j < fields.length; j++) {
        var field = fields[j];
        if (field.offsetParent === null) { continue; }
        field.focus();
        if (field.tagName === 'INPUT' && (field.type === 'text' || field.type === 'search' || field.type === 'email' || field.type === 'tel' || field.type === 'url')) {
          try { field.select(); } catch (_err) { /* ignore non-selectable input types */ }
        }
        return true;
      }
    }
    return false;
  }

  function closeInlineKey(scope, key, resetForm) {
    var els = getInlineElements(scope, key);
    if (resetForm && els.form && typeof els.form.reset === 'function') {
      els.form.reset();
    }
    if (els.panel) {
      els.panel.hidden = true;
    }
    if (els.subrow) {
      els.subrow.hidden = true;
    }
    if (els.row) {
      // Only remove is-inline-editing if no other sibling panel for this owner row remains open.
      var ownerKey = els.row.getAttribute('data-inline-row');
      var stillOpen = ownerKey && scope.querySelector('[data-inline-owner="' + escapeAttrValue(ownerKey) + '"]:not([hidden])');
      if (!stillOpen) {
        els.row.classList.remove('is-inline-editing');
        els.row.removeAttribute('data-inline-active-key');
      }
    }
    if (els.toggle) {
      els.toggle.setAttribute('aria-expanded', 'false');
    }
    return els;
  }

  function closeAllInlineInScope(scope) {
    var openPanels = scope.querySelectorAll('[data-inline-panel]:not([hidden])');
    Array.prototype.forEach.call(openPanels, function (panel) {
      var key = panel.getAttribute('data-inline-panel');
      if (key) { closeInlineKey(scope, key, true); }
    });
    var openRows = scope.querySelectorAll('[data-inline-row].is-inline-editing');
    Array.prototype.forEach.call(openRows, function (row) {
      var key = row.getAttribute('data-inline-active-key') || row.getAttribute('data-inline-row');
      if (key) { closeInlineKey(scope, key, true); }
    });
  }

  function isInlineKeyOpen(els) {
    if (els.panel) {
      return !els.panel.hidden;
    }
    return Boolean(els.row && els.row.classList.contains('is-inline-editing'));
  }

  function openInlineKey(scope, key) {
    var els = getInlineElements(scope, key);
    if (!els.row && !els.panel) { return false; }
    if (els.row) {
      els.row.classList.add('is-inline-editing');
      els.row.setAttribute('data-inline-active-key', key);
    }
    if (els.subrow) {
      els.subrow.hidden = false;
    }
    if (els.panel) {
      els.panel.hidden = false;
    }
    if (els.toggle) {
      els.toggle.setAttribute('aria-expanded', 'true');
    }
    if (els.panel) {
      focusFirstControl([els.panel]);
      if (typeof els.panel.scrollIntoView === 'function') {
        els.panel.scrollIntoView({ block: 'nearest' });
      }
    } else {
      focusFirstControl([els.row, els.subrow]);
      if (els.subrow && typeof els.subrow.scrollIntoView === 'function') {
        els.subrow.scrollIntoView({ block: 'nearest' });
      }
    }
    return true;
  }

  document.addEventListener('click', function (event) {
    if (event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) {
      return;
    }
    var target = event.target;
    if (!target || !target.closest) { return; }

    var toggle = target.closest('[data-inline-edit-toggle]');
    if (toggle) {
      var key = toggle.getAttribute('data-inline-edit-toggle');
      if (!key) { return; }
      var scope = findInlineScope(toggle);
      var els = getInlineElements(scope, key);
      if (!els.row && !els.panel) { return; }
      event.preventDefault();
      var wasOpen = isInlineKeyOpen(els);
      closeAllInlineInScope(scope);
      if (!wasOpen) {
        openInlineKey(scope, key);
      } else {
        toggle.focus();
      }
      return;
    }

    var cancel = target.closest('[data-inline-edit-cancel]');
    if (cancel) {
      var cancelKey = cancel.getAttribute('data-inline-edit-cancel');
      if (!cancelKey) { return; }
      var cancelScope = findInlineScope(cancel);
      var closed = closeInlineKey(cancelScope, cancelKey, true);
      event.preventDefault();
      if (closed.toggle) {
        closed.toggle.focus();
      }
    }
  });

  document.addEventListener('keydown', function (event) {
    if (event.key !== 'Escape') { return; }
    var target = event.target;
    if (!target || !target.closest) { return; }
    var panel = target.closest('[data-inline-panel]:not([hidden])');
    var subrow = target.closest('[data-inline-subrow]:not([hidden])');
    var activeRow = target.closest('[data-inline-row].is-inline-editing');
    var key = panel
      ? panel.getAttribute('data-inline-panel')
      : (subrow
          ? subrow.getAttribute('data-inline-subrow')
          : (activeRow ? (activeRow.getAttribute('data-inline-active-key') || activeRow.getAttribute('data-inline-row')) : null));
    if (!key) { return; }
    var scope = findInlineScope(target);
    var closed = closeInlineKey(scope, key, true);
    event.preventDefault();
    if (closed.toggle) {
      closed.toggle.focus();
    }
  });

  /* Top-bar navigation progress indicator: instant visual confirmation within 1 frame of every click/submit. */
  var navTimer = null;

  function ensureNavProgressBar() {
    var frameBar = document.querySelector('.frame-bar');
    if (frameBar && !frameBar.querySelector('.b3c-nav-progress')) {
      var progressBar = document.createElement('div');
      progressBar.className = 'b3c-nav-progress';
      progressBar.setAttribute('aria-hidden', 'true');
      frameBar.appendChild(progressBar);
    }
  }

  function clearNavFeedback() {
    root.classList.remove('is-navigating');
    if (navTimer) {
      window.clearTimeout(navTimer);
      navTimer = null;
    }
  }

  function startNavFeedback() {
    if (isReducedMotion() || !document.querySelector('.frame-bar')) { return; }
    root.classList.add('is-navigating');
    if (navTimer) { window.clearTimeout(navTimer); }
    navTimer = window.setTimeout(function () {
      root.classList.remove('is-navigating');
      navTimer = null;
    }, 6000);
  }

  document.addEventListener('click', function (event) {
    if (event.defaultPrevented || event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) {
      return;
    }
    var link = event.target && event.target.closest ? event.target.closest('a[href]') : null;
    if (!link) { return; }
    if (link.hasAttribute('data-quick-jump-open')) { return; }
    if (link.target && link.target !== '_self') { return; }
    if (link.hasAttribute('download')) { return; }
    var href = link.getAttribute('href') || '';
    if (!href || href.charAt(0) === '#' || href.indexOf('javascript:') === 0) { return; }
    if (link.origin && link.origin !== window.location.origin) { return; }
    if (link.pathname === window.location.pathname && link.search === window.location.search && link.hash) {
      return;
    }
    startNavFeedback();
  });

  document.addEventListener('submit', function (event) {
    if (event.defaultPrevented) { return; }
    var form = event.target;
    if (!form || form.target === '_blank' ||
        form.hasAttribute('data-privacy-blur-toggle') ||
        form.hasAttribute('data-orbit-fav-form') ||
        form.hasAttribute('data-orbit-fav-toggle') ||
        (form.classList && form.classList.contains('orbit-fav-toggle'))) {
      return;
    }
    startNavFeedback();
  });

  window.addEventListener('pageshow', clearNavFeedback);

  /* ---- Programmatic l24-ui icons (mirrors l24-ui/app/assets/javascripts/icons.js) ---- */

  var ICON_STACKS = ['person_add', 'person_remove'];

  function setIcon(span, name) {
    span.dataset.icon = name;
    if (ICON_STACKS.indexOf(name) !== -1) {
      span.dataset.stack = 'true';
    } else {
      delete span.dataset.stack;
    }
    return span;
  }

  function makeIcon(name, className) {
    var span = document.createElement('span');
    span.className = className ? 'icon ' + className : 'icon';
    span.setAttribute('aria-hidden', 'true');
    return setIcon(span, name);
  }

  window.L24Icon = { STACKS: ICON_STACKS, make: makeIcon, set: setIcon };

  /* ---- Soft-nav & initial shell controls sync ---- */

  function initShellControls(isSoftNav) {
    applyThemePreference(readSavedTheme(), false);
    applyDensityPreference(safeStorageGet(STORAGE_DENSITY) === '1' ? 'compact' : 'standard', false);
    syncQuickJumpHint();
    ensureNavProgressBar();
    if (isSoftNav) {
      clearNavFeedback();
      closePhoneMenuImmediate();
      if (document.body && document.body.classList.contains('is-quick-open')) {
        document.body.classList.remove('is-quick-open');
      }
      Array.prototype.forEach.call(document.querySelectorAll(DISMISSIBLE_DETAILS_SELECTOR), function (menu) {
        if (menu.open) { menu.open = false; }
      });
      if (document.body) {
        syncPrivacyBlurUi(document.body.classList.contains(BLURRED));
      }
    }
  }

  window.__hydrogenInit_shell = function () {
    initShellControls(true);
  };

  document.addEventListener('hydrogen:load', function () {
    initShellControls(true);
  });

  initShellControls(false);
})();
