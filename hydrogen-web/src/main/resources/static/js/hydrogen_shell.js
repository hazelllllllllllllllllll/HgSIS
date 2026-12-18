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

  /* ---- Quick Jump: Ctrl+K or Cmd+K focuses it (WCAG 2.1.4: bare '/' single-key shortcut removed) ---- */

  function getQuickJump() {
    return document.querySelector('[data-quick-jump]');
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
      if (isChord) {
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

  /* motion-entering stays on until the twelfth tile of a cascade has landed (ui/motion.css: eleven steps
     of 35ms, then 240ms to rise), so no tile is cut off part-way. One timer, so a second arrival never
     ends the first one's entrance early. */
  var ENTRANCE_MS = 720;
  var entranceTimer = null;

  function endEntrance() {
    entranceTimer = null;
    root.classList.remove('motion-entering', 'motion-back');
  }

  function clearEntranceClasses() {
    if (entranceTimer) {
      window.clearTimeout(entranceTimer);
      entranceTimer = null;
    }
    root.classList.remove('motion-entering', 'motion-changing', 'motion-back');
  }

  /* The old page's picture is gone; the new page's pieces and tiles are still arriving. */
  function endPageChange() {
    root.classList.remove('motion-changing');
  }

  function triggerEntrance(isBack) {
    if (isReducedMotion() || !document.getElementById('page-content')) { return; }
    root.classList.toggle('motion-back', Boolean(isBack));
    root.classList.add('motion-entering');
    if (entranceTimer) { window.clearTimeout(entranceTimer); }
    entranceTimer = window.setTimeout(endEntrance, ENTRANCE_MS);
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
      event.viewTransition.finished.finally(endPageChange);
    } else {
      triggerEntrance(false);
    }
  });

  /* Fallback entrance for browsers without pagereveal. */
  if (!('onpagereveal' in window)) {
    triggerEntrance(false);
  }

  /* A page changed without a reload arrives the same way. hydrogen_nav.js puts the new <main> in the old
     one's place; the observer hears of it before the next paint, so the new page never shows at rest
     first. The same page drawn again (a filter, a sort, a saved form) stays still, and Back or Forward
     brings the page in from the other side. */
  var BACK_WINDOW_MS = 10000;
  var entrancePath = window.location.pathname;
  var backAt = 0;
  var mainObserver = null;
  var mainParent = null;

  window.addEventListener('popstate', function () {
    backAt = Date.now();
  });

  function onMainSwapped(records) {
    var swapped = false;
    for (var i = 0; i < records.length && !swapped; i++) {
      var added = records[i].addedNodes;
      for (var j = 0; j < added.length; j++) {
        if (added[j].id === 'main-content') {
          swapped = true;
          break;
        }
      }
    }
    if (!swapped) { return; }
    var path = window.location.pathname;
    var samePage = path === entrancePath;
    var isBack = backAt !== 0 && (Date.now() - backAt) < BACK_WINDOW_MS;
    entrancePath = path;
    backAt = 0;
    if (!samePage) {
      triggerEntrance(isBack);
    }
  }

  function watchMainSwaps() {
    if (typeof window.MutationObserver !== 'function') { return; }
    var main = document.getElementById('main-content');
    var parent = main ? main.parentNode : null;
    if (!parent || parent === mainParent) { return; }
    if (mainObserver) {
      mainObserver.disconnect();
    } else {
      mainObserver = new window.MutationObserver(onMainSwapped);
    }
    mainParent = parent;
    mainObserver.observe(parent, { childList: true });
  }

  /* ---- Tile press: a pressed tile tips toward the corner under the pointer, and goes straight down in
     its middle (ui/motion.css, .motion-press-*). One class goes on at pointerdown and comes off at
     pointerup, pointercancel or pointerleave; nothing is written to a style attribute. One listener of
     each kind serves every tile, and no handler makes a function or a list as it runs. Reduced motion,
     from the system setting or the reading tool, turns it off before anything is measured. ---- */

  var PRESS_TILES = '.ht-tile, .sis-today-stat--link, .b3c-kpi, .b3c-tile, .h-track-card, .sis-hero-btn, [data-motion-tile]';
  var PRESS_ACTIONS = 'a[href], button, [role="button"], [role="link"], summary';
  var PRESS_OWN_CONTROLS = 'button, input, select, textarea, summary, label';
  var PRESS_RELEASE = 'motion-press-release';
  var PRESS_RELEASE_MS = 220;
  var PRESS_LISTEN = { capture: true, passive: true };
  var pressedTile = null;
  var pressedClass = '';
  var releasingTile = null;
  var releaseTimer = null;

  /* The middle two fifths each way are the centre; everything else belongs to its nearest corner. */
  function pressZone(tile, x, y) {
    var box = tile.getBoundingClientRect();
    if (!(box.width > 0) || !(box.height > 0)) { return 'motion-press-c'; }
    var across = (x - box.left) / box.width;
    var down = (y - box.top) / box.height;
    if (across > 0.3 && across < 0.7 && down > 0.3 && down < 0.7) { return 'motion-press-c'; }
    if (down < 0.5) { return across < 0.5 ? 'motion-press-tl' : 'motion-press-tr'; }
    return across < 0.5 ? 'motion-press-bl' : 'motion-press-br';
  }

  /* The tile to press for something pressed inside it, or null. A tile tips only when the press will do
     something: it is a link or a button, or the press landed on one. A button or a field of the tile's
     own (a pin, a size control) answers for itself and leaves the tile level. */
  function pressTileFor(target) {
    if (!target || !target.closest) { return null; }
    if (launchTimer) { return null; } /* a board that is leaving doesn't tip: the press would hold a tile flat */
    var tile = target.closest(PRESS_TILES);
    if (!tile || tile.disabled || tile.getAttribute('aria-disabled') === 'true') { return null; }
    var own = target.closest(PRESS_OWN_CONTROLS);
    if (own && own !== tile && tile.contains(own)) { return null; }
    if (!tile.hasAttribute('data-motion-tile') && !target.closest(PRESS_ACTIONS)) { return null; }
    return tile;
  }

  function settleRelease() {
    if (releaseTimer) {
      window.clearTimeout(releaseTimer);
      releaseTimer = null;
    }
    if (releasingTile) {
      releasingTile.classList.remove(PRESS_RELEASE);
      releasingTile = null;
    }
  }

  function endPress() {
    var tile = pressedTile;
    if (!tile) { return; }
    tile.removeEventListener('pointerleave', endPress);
    tile.classList.remove(pressedClass);
    pressedTile = null;
    pressedClass = '';
    settleRelease();
    /* The release class carries the slower, springy way back up until the tile is level. */
    releasingTile = tile;
    tile.classList.add(PRESS_RELEASE);
    releaseTimer = window.setTimeout(settleRelease, PRESS_RELEASE_MS);
  }

  function startPress(tile, zoneClass) {
    endPress();
    settleRelease();
    pressedTile = tile;
    pressedClass = zoneClass;
    tile.classList.add(zoneClass);
    tile.addEventListener('pointerleave', endPress);
  }

  function onPressDown(event) {
    if (event.isPrimary === false || (event.pointerType === 'mouse' && event.button !== 0)) { return; }
    if (isReducedMotion()) { return; }
    var tile = pressTileFor(event.target);
    if (tile) {
      startPress(tile, pressZone(tile, event.clientX, event.clientY));
    }
  }

  /* Enter, or Space on a button, presses the tile's middle, so the keyboard feels it too. */
  function onPressKeyDown(event) {
    if (event.repeat || (event.key !== 'Enter' && event.key !== ' ')) { return; }
    if (isReducedMotion()) { return; }
    var target = event.target;
    if (event.key === ' ' && !(target && target.matches && target.matches('button, [role="button"]'))) { return; }
    var tile = pressTileFor(target);
    if (tile) {
      startPress(tile, 'motion-press-c');
    }
  }

  if (window.PointerEvent) {
    document.addEventListener('pointerdown', onPressDown, PRESS_LISTEN);
    document.addEventListener('pointerup', endPress, PRESS_LISTEN);
    document.addEventListener('pointercancel', endPress, PRESS_LISTEN);
    document.addEventListener('dragstart', endPress, PRESS_LISTEN);
    document.addEventListener('keydown', onPressKeyDown, PRESS_LISTEN);
    document.addEventListener('keyup', endPress, PRESS_LISTEN);
    window.addEventListener('blur', endPress);
  }

  /* ---- Tile launch: a tile that opens a page takes its board with it (ui/motion.css, .motion-flyout-*).
     Every other tile swings off on its left edge, a few milliseconds apart from the top of the board down;
     the chosen tile lifts, waits and swings off last; then the link is followed, 310ms after the press.
     The press itself is held back and the same link is pressed again when the board has gone, so whatever
     would have opened the page still does: hydrogen_nav.js changes the page without a reload, a link
     marked data-no-boost loads in full, and the progress bar starts at the first press either way.
     Classes only, and one listener for every board. Reduced motion, a modifier key, a new tab, a download,
     a link to this same page (a filter, a sort) and a tile's own buttons all leave the press alone. ---- */

  var LAUNCH_BOARDS = '.ht-grid, .sis-today-stats, .b3c-figures, .sis-hub-links, .cls-card-grid, [data-motion-launch]';
  var LAUNCH_OWN_CONTROLS = 'button, input, select, textarea, summary, label, [role="button"]';
  var LAUNCH_SCRIPTED = '[data-quick-jump-open], [data-inline-edit-toggle], [data-orbit-open-area]';
  var LAUNCH_ELSEWHERE = 'a[href], button, summary, input, select, textarea, label, [role="button"], [role="link"]';
  var LAUNCH_BOARD = 'motion-launching';
  var LAUNCH_SIBLING = 'motion-flyout-sibling';
  var LAUNCH_CHOSEN = 'motion-flyout-chosen';
  var LAUNCH_MARKED = '.motion-launching, .motion-flyout-sibling, .motion-flyout-chosen';
  var LAUNCH_PLACES = 12; /* motion-flyout-s0 to -s11, one --motion-flyout-step apart */
  var LAUNCH_PLACE_GAP = 4; /* neighbours sit four places apart until the board is too big for that */
  var LAUNCH_ROW = 16; /* tiles whose tops are this close share a row of the wave */
  var LAUNCH_MS = 310; /* the chosen tile is nearly off its hinge: follow the link */
  var LAUNCH_RECOVER_MS = 4000; /* still here: the link opened nothing, so give the tiles back */
  var launchPlaces = [];
  var launchTimer = null;
  var launchRecover = null;
  var launchLink = null;
  var launchReplaying = false;

  for (var launchPlace = 0; launchPlace < LAUNCH_PLACES; launchPlace++) {
    launchPlaces.push('motion-flyout-s' + launchPlace);
  }

  /* Every tile back on its board and every board answering again. */
  function resetLaunch() {
    if (launchTimer) {
      window.clearTimeout(launchTimer);
      launchTimer = null;
    }
    if (launchRecover) {
      window.clearTimeout(launchRecover);
      launchRecover = null;
    }
    launchLink = null;
    var marked = document.querySelectorAll(LAUNCH_MARKED);
    for (var i = 0; i < marked.length; i++) {
      marked[i].classList.remove(LAUNCH_BOARD, LAUNCH_SIBLING, LAUNCH_CHOSEN);
      marked[i].classList.remove.apply(marked[i].classList, launchPlaces);
    }
  }

  /* The link a press would follow off this page, when it sits in a tile on a board; or null. */
  function launchLinkFor(event) {
    var target = event.target;
    var link = target && target.closest ? target.closest('a[href]') : null;
    var board = link ? link.closest(LAUNCH_BOARDS) : null;
    if (!board) { return null; }
    var own = target.closest(LAUNCH_OWN_CONTROLS);
    if (own && board.contains(own)) { return null; }
    if (link.hasAttribute('download') || (link.target && link.target !== '_self')) { return null; }
    if (link.getAttribute('aria-disabled') === 'true' || link.matches(LAUNCH_SCRIPTED)) { return null; }
    var href = (link.getAttribute('href') || '').trim();
    if (!href || href.charAt(0) === '#') { return null; }
    if (link.protocol !== 'http:' && link.protocol !== 'https:') { return null; }
    /* The same page drawn again keeps its tiles: they would only fly off and come straight back. */
    if (link.origin === window.location.origin && link.pathname === window.location.pathname) { return null; }
    return link;
  }

  /* The board's own child that holds the link: the tile. */
  function launchTileFor(link) {
    var board = link.closest(LAUNCH_BOARDS);
    var tile = link;
    while (tile && tile.parentNode !== board) { tile = tile.parentNode; }
    return tile;
  }

  function byLaunchOrder(a, b) {
    return (a.row - b.row) || (a.left - b.left);
  }

  /* Every board on the page leaves as one. All the measuring is done before the first class goes on,
     so the page is laid out once. Tiles on screen take their places in the wave by row, then from the
     left; tiles out of sight go with the first, and anything not drawn is left alone. */
  function startLaunch(link, chosen) {
    var boards = document.querySelectorAll(LAUNCH_BOARDS);
    var viewHeight = window.innerHeight || root.clientHeight;
    var seen = [];
    var unseen = [];
    var i;
    for (i = 0; i < boards.length; i++) {
      var tiles = boards[i].children;
      for (var j = 0; j < tiles.length; j++) {
        var tile = tiles[j];
        if (tile === chosen || tile.contains(chosen) || chosen.contains(tile)) { continue; }
        var box = tile.getBoundingClientRect();
        if (!(box.width > 0) || !(box.height > 0)) { continue; }
        if (box.bottom > 0 && box.top < viewHeight) {
          seen.push({ tile: tile, row: Math.round(box.top / LAUNCH_ROW), left: box.left });
        } else {
          unseen.push(tile);
        }
      }
    }
    seen.sort(byLaunchOrder);

    /* A press class is !important and would hold the chosen tile flat through its swing. */
    endPress();
    settleRelease();

    var gap = seen.length > 1 ? Math.min(LAUNCH_PLACE_GAP, (LAUNCH_PLACES - 1) / (seen.length - 1)) : 0;
    for (i = 0; i < boards.length; i++) {
      boards[i].classList.add(LAUNCH_BOARD);
    }
    for (i = 0; i < seen.length; i++) {
      seen[i].tile.classList.add(LAUNCH_SIBLING, launchPlaces[Math.round(i * gap)]);
    }
    for (i = 0; i < unseen.length; i++) {
      unseen[i].classList.add(LAUNCH_SIBLING, launchPlaces[0]);
    }
    chosen.classList.add(LAUNCH_CHOSEN);

    launchLink = link;
    launchTimer = window.setTimeout(finishLaunch, LAUNCH_MS);
    startNavFeedback();
  }

  /* The board has gone: press the link again, and this time let the press through. Should nothing open
     (a script kept the press for itself, or the answer was a file to save), the tiles come back. A link
     that has left the page meanwhile belonged to a page already replaced, and is not followed. */
  function finishLaunch() {
    var link = launchLink;
    launchTimer = null;
    launchLink = null;
    if (!link || !link.isConnected) {
      resetLaunch();
      return;
    }
    launchRecover = window.setTimeout(resetLaunch, LAUNCH_RECOVER_MS);
    launchReplaying = true;
    try {
      link.click();
    } finally {
      launchReplaying = false;
    }
  }

  function onLaunchClick(event) {
    if (launchReplaying) { return; }
    var target = event.target;
    if (launchTimer || launchRecover) {
      /* One launch at a time. A press on a board that is leaving, or has left, changes nothing. */
      if (target && target.closest && target.closest('.' + LAUNCH_BOARD)) {
        event.preventDefault();
        event.stopImmediatePropagation();
        return;
      }
      if (launchTimer) {
        /* A press on some other control before the link is followed is a change of mind: the launch is
           called off and that press goes ahead. A press on nothing at all is let pass. */
        if (target && target.closest && target.closest(LAUNCH_ELSEWHERE)) {
          resetLaunch();
          clearNavFeedback();
        }
        return;
      }
    }
    if (event.defaultPrevented || event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) {
      return;
    }
    if (isReducedMotion()) { return; }
    var link = launchLinkFor(event);
    var chosen = link ? launchTileFor(link) : null;
    if (!chosen) { return; }
    event.preventDefault();
    event.stopImmediatePropagation();
    startLaunch(link, chosen);
  }

  /* Capture, at the document: ahead of hydrogen_nav.js and of the progress bar below, which both listen
     as the press comes back up, so neither sees a press that is being held. */
  document.addEventListener('click', onLaunchClick, true);

  /* Back or Forward while a board is leaving: the launch is off. */
  window.addEventListener('popstate', resetLaunch);

  /* A page brought back by Back or Forward is the one that was left: take every launch class off before
     it is seen, so no tile is missing. A first showing has nothing to put back, and must not undo a
     launch started while the page was still loading. */
  window.addEventListener('pageshow', function (event) {
    if ((event && event.persisted) || (!launchTimer && !launchRecover)) {
      resetLaunch();
    }
  });

  /* ---- Pin pop: the star swells as a pin lands and dips as one comes off, and the Favorites square
     answers (skins/orbit.css, .is-just-pinned and .is-just-unpinned). The skin's script changes the star
     when the server answers; this watches that one star from the moment its form is sent, so the pop
     marks a pin that really landed and a page that loads already pinned stays still. ---- */

  var PIN_FORMS = '[data-orbit-fav-form], [data-orbit-fav-toggle], form.orbit-fav-toggle';
  var PIN_FLASH_MS = 460;
  var PIN_GIVE_UP_MS = 8000;
  var pinObserver = null;
  var pinStar = null;
  var pinWas = false;
  var pinGiveUp = null;

  function isPinned(star) {
    return star.classList.contains('is-pinned') || star.getAttribute('aria-pressed') === 'true';
  }

  function flashClass(element, className, ms) {
    element.classList.remove(className);
    void element.offsetWidth; /* a class that was still on starts its animation over */
    element.classList.add(className);
    window.setTimeout(function () {
      element.classList.remove(className);
    }, ms);
  }

  function stopPinWatch() {
    if (pinObserver) { pinObserver.disconnect(); }
    if (pinGiveUp) {
      window.clearTimeout(pinGiveUp);
      pinGiveUp = null;
    }
    pinStar = null;
  }

  function onPinChanged() {
    var star = pinStar;
    if (!star) { return; }
    var pinned = isPinned(star);
    if (pinned === pinWas) { return; }
    stopPinWatch();
    star.classList.remove('is-just-pinned', 'is-just-unpinned'); /* a pin taken straight back off shows only the dip */
    if (isReducedMotion()) { return; }
    flashClass(star, pinned ? 'is-just-pinned' : 'is-just-unpinned', PIN_FLASH_MS);
    if (pinned) {
      var square = document.querySelector('[data-orbit-popover-trigger="favorites"]');
      if (square) { flashClass(square, 'is-just-pinned', PIN_FLASH_MS); }
    }
  }

  document.addEventListener('submit', function (event) {
    if (typeof window.MutationObserver !== 'function') { return; }
    var form = event.target && event.target.closest ? event.target.closest(PIN_FORMS) : null;
    var star = form ? form.querySelector('.orbit-fav-star, button[type="submit"], button') : null;
    if (!star) { return; }
    stopPinWatch();
    if (!pinObserver) { pinObserver = new window.MutationObserver(onPinChanged); }
    pinStar = star;
    pinWas = isPinned(star);
    pinObserver.observe(star, { attributes: true, attributeFilter: ['class', 'aria-pressed'] });
    pinGiveUp = window.setTimeout(stopPinWatch, PIN_GIVE_UP_MS);
  }, true);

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
    backAt = 0; /* a click starts a page going forward, whatever Back did a moment ago */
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
    watchMainSwaps();
    if (isSoftNav) {
      /* The page a board left for has arrived. A launch still waiting on its timer is some other board's,
         started after this page was asked for, and is left to finish. */
      if (!launchTimer) { resetLaunch(); }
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
