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

  var form = document.querySelector('[data-privacy-blur-toggle]');
  if (form) {
    form.addEventListener('submit', function (event) {
      event.preventDefault();
      var turnOn = form.elements.blur.value === 'on';
      document.cookie = COOKIE + '=' + (turnOn ? '1; Path=/; SameSite=Lax' :
        '; Path=/; SameSite=Lax; Max-Age=0');
      Array.prototype.forEach.call(document.querySelectorAll('body, [data-b3c-shell]'), function (element) {
        element.classList.toggle(BLURRED, turnOn);
      });
      var button = form.querySelector('button');
      var state = form.querySelector('[data-privacy-blur-state]');
      button.setAttribute('aria-pressed', turnOn ? 'true' : 'false');
      if (state) { state.textContent = turnOn ? 'On' : 'Off'; }
      form.elements.blur.value = turnOn ? 'off' : 'on';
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
    menuButton.addEventListener('click', function () {
      setPhoneMenu(phoneMenu.hidden);
    });
    document.addEventListener('keydown', function (event) {
      if (event.key === 'Escape' && !phoneMenu.hidden) {
        setPhoneMenu(false);
        menuButton.focus();
      }
    });
  }

  /* ---- Back and forward in the page header walk the browser's history; Back turns on when there is one ---- */

  var back = document.querySelector('[data-frame-history="back"]');
  if (back && window.history.length > 1) {
    back.disabled = false;
    back.addEventListener('click', function () { window.history.back(); });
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
