/* Hydrogen B3-C shell behaviour. Everything here is an enhancement: the page works without it. */
(function () {
  'use strict';

  var COOKIE = 'hydrogen_privacy_blur';
  var BLURRED = 'is-privacy-blurred';

  /* ---- Quick Jump: Ctrl+K, Cmd+K, or "/" outside a text field focuses it ---- */

  var quickJump = document.querySelector('[data-quick-jump]');

  function inTextField(element) {
    if (!element) { return false; }
    var tag = element.tagName;
    return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || element.isContentEditable;
  }

  if (quickJump) {
    var hint = document.querySelector('[data-quick-jump-hint]');
    if (hint && /Mac|iPhone|iPad/.test(navigator.platform || navigator.userAgent || '')) {
      hint.textContent = '⌘K';
    }

    document.addEventListener('keydown', function (event) {
      var isChord = (event.ctrlKey || event.metaKey) && !event.altKey && !event.shiftKey &&
        (event.key === 'k' || event.key === 'K');
      var isSlash = event.key === '/' && !event.ctrlKey && !event.metaKey && !event.altKey &&
        !inTextField(event.target);
      if (isChord || isSlash) {
        event.preventDefault();
        quickJump.focus();
        quickJump.select();
      }
    });

    // Enter hands what was typed to the server, which decides: one clear match goes straight there, anything
    // else lands on the student list with the same search. The browser only encodes the text.
    quickJump.addEventListener('keydown', function (event) {
      if (event.key === 'Escape') {
        quickJump.blur();
      } else if (event.key === 'Enter') {
        var typed = quickJump.value.trim();
        if (typed.length > 0) {
          event.preventDefault();
          window.location.assign('/quick-jump?q=' + encodeURIComponent(typed));
        }
      }
    });
  }

  /* ---- Privacy Blur: flip the class and the cookie now; the form post does the same without script ---- */

  var blurForms = document.querySelectorAll('[data-privacy-blur-toggle]');
  var blurBadges = document.querySelectorAll('[data-privacy-blur-badge]');
  if (blurForms.length > 0) {
    Array.prototype.forEach.call(blurForms, function (form) {
      form.addEventListener('submit', function (event) {
        event.preventDefault();
        var turnOn = form.elements.blur.value === 'on';
        document.cookie = COOKIE + '=' + (turnOn ? '1; Path=/; SameSite=Lax' :
          '; Path=/; SameSite=Lax; Max-Age=0');
        Array.prototype.forEach.call(document.querySelectorAll('body, [data-b3c-shell]'), function (element) {
          element.classList.toggle(BLURRED, turnOn);
        });
        Array.prototype.forEach.call(blurBadges, function (badge) {
          badge.hidden = !turnOn;
        });
        Array.prototype.forEach.call(blurForms, function (syncForm) {
          var button = syncForm.querySelector('button');
          var state = syncForm.querySelector('[data-privacy-blur-state]');
          var glyph = button ? button.querySelector('.icon') : null;
          if (button) {
            button.setAttribute('aria-pressed', turnOn ? 'true' : 'false');
            button.setAttribute('aria-label', 'Privacy Blur: ' + (turnOn ? 'On' : 'Off'));
          }
          if (state) { state.textContent = turnOn ? 'On' : 'Off'; }
          if (glyph && window.L24Icon) { window.L24Icon.set(glyph, turnOn ? 'lock' : 'visibility'); }
          syncForm.elements.blur.value = turnOn ? 'off' : 'on';
        });
      });
    });
  }

  /* ---- Quick Jump on a phone: the bar's search button opens the field as a full-screen sheet; Escape or the
     close button puts it away. Without script the button is a link to the student list's own search. ---- */

  var quickOpen = document.querySelector('[data-quick-jump-open]');
  var quickClose = document.querySelector('[data-quick-jump-close]');

  function setQuickSheet(open) {
    document.body.classList.toggle('is-quick-open', open);
    if (open && quickJump) {
      quickJump.focus();
    } else if (!open && quickOpen) {
      quickOpen.focus();
    }
  }

  if (quickOpen && quickJump) {
    quickOpen.addEventListener('click', function (event) {
      event.preventDefault();
      setQuickSheet(true);
    });
    if (quickClose) {
      quickClose.addEventListener('click', function () { setQuickSheet(false); });
    }
    document.addEventListener('keydown', function (event) {
      if (event.key === 'Escape' && document.body.classList.contains('is-quick-open')) {
        setQuickSheet(false);
      }
    });
  }

  /* ---- The person's menu is a details element: a click outside it, or Escape, closes it ---- */

  var account = document.querySelector('[data-b3c-account]');
  if (account) {
    document.addEventListener('click', function (event) {
      if (account.open && !account.contains(event.target)) { account.open = false; }
    });
    document.addEventListener('keydown', function (event) {
      if (event.key === 'Escape' && account.open) {
        account.open = false;
        var summary = account.querySelector('summary');
        if (summary) { summary.focus(); }
      }
    });
  }

  /* ---- Family Portal child switcher: a click outside it, or Escape, closes it ---- */

  var portalSwitcher = document.querySelector('[data-pt-switcher]');
  if (portalSwitcher) {
    document.addEventListener('click', function (event) {
      if (portalSwitcher.open && !portalSwitcher.contains(event.target)) { portalSwitcher.open = false; }
    });
    document.addEventListener('keydown', function (event) {
      if (event.key === 'Escape' && portalSwitcher.open) {
        portalSwitcher.open = false;
        var trigger = portalSwitcher.querySelector('summary');
        if (trigger) { trigger.focus(); }
      }
    });
  }

  /* ---- Phone menu: the bar's menu button opens the module list over the page, and Escape closes it ---- */

  var menuButton = document.querySelector('[data-frame-menu-button]');
  var phoneMenu = document.getElementById('frame-phone-menu');

  function setPhoneMenu(open) {
    phoneMenu.hidden = !open;
    menuButton.setAttribute('aria-expanded', open ? 'true' : 'false');
    menuButton.setAttribute('aria-label', open ? 'Close menu' : 'Menu');
    document.body.classList.toggle('frame-phone-open', open);
  }

  if (menuButton && phoneMenu) {
    var phoneCloseTimer = null;
    function closePhoneMenuSmooth() {
      if (phoneMenu.hidden) { return; }
      if (isReducedMotion()) {
        setPhoneMenu(false);
        return;
      }
      phoneMenu.classList.add('motion-turnstile-out');
      menuButton.setAttribute('aria-expanded', 'false');
      menuButton.setAttribute('aria-label', 'Menu');
      document.body.classList.remove('frame-phone-open');
      if (phoneCloseTimer) { window.clearTimeout(phoneCloseTimer); }
      phoneCloseTimer = window.setTimeout(function () {
        phoneMenu.classList.remove('motion-turnstile-out');
        phoneMenu.hidden = true;
        phoneCloseTimer = null;
      }, 130);
    }

    menuButton.addEventListener('click', function () {
      if (phoneMenu.hidden) {
        if (phoneCloseTimer) { window.clearTimeout(phoneCloseTimer); phoneCloseTimer = null; }
        phoneMenu.classList.remove('motion-turnstile-out');
        setPhoneMenu(true);
      } else {
        closePhoneMenuSmooth();
      }
    });
    document.addEventListener('keydown', function (event) {
      if (event.key === 'Escape' && !phoneMenu.hidden) {
        closePhoneMenuSmooth();
        menuButton.focus();
      }
    });
  }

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

  /* Top-bar navigation progress indicator: instant visual confirmation within 1 frame of every click/submit. */
  var frameBar = document.querySelector('.frame-bar');
  if (frameBar) {
    var progressBar = document.createElement('div');
    progressBar.className = 'b3c-nav-progress';
    progressBar.setAttribute('aria-hidden', 'true');
    frameBar.appendChild(progressBar);

    var navTimer = null;
    function startNavFeedback() {
      if (isReducedMotion()) { return; }
      root.classList.add('is-navigating');
      if (navTimer) { window.clearTimeout(navTimer); }
      navTimer = window.setTimeout(function () {
        root.classList.remove('is-navigating');
      }, 6000);
    }

    document.addEventListener('click', function (event) {
      if (event.defaultPrevented || event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) {
        return;
      }
      var link = event.target && event.target.closest ? event.target.closest('a[href]') : null;
      if (!link) { return; }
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
      if (!form || form.target === '_blank' || form.hasAttribute('data-privacy-blur-toggle')) { return; }
      startNavFeedback();
    });

    window.addEventListener('pageshow', function () {
      root.classList.remove('is-navigating');
      if (navTimer) { window.clearTimeout(navTimer); navTimer = null; }
    });
  }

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
})();
