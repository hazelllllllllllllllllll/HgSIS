/* Identity Providers & K-12 SSO (District administration).
   Progressive enhancement only: every form and link on the page works without script.
   Listeners are delegated from the document, so they survive soft navigation, and the
   script binds once even if it is requested again. Text is written with textContent,
   state with attributes; there are no network calls and no markup strings. */
(function () {
  'use strict';

  if (window.__hydrogenBound_ssoProviders) {
    return;
  }
  window.__hydrogenBound_ssoProviders = true;

  var FLASH_MS = 1800;
  var PRESET_SELECTOR = '[data-sso-preset-provider]';
  var FORM_SELECTOR = '[data-sso-provider-form]';
  var CTA_DEFAULT = 'Use this preset';
  var CTA_APPLIED = 'Filled in below';

  /* Form field name -> preset attribute. A blank preset value clears the field, so the
     endpoints of one preset never linger after another is chosen. */
  var PRESET_FIELDS = [
    ['displayName', 'data-sso-preset-display-name'],
    ['authorizationUri', 'data-sso-preset-authorization-uri'],
    ['tokenUri', 'data-sso-preset-token-uri'],
    ['userinfoUri', 'data-sso-preset-userinfo-uri'],
    ['scopes', 'data-sso-preset-scopes'],
    ['sisIdClaim', 'data-sso-preset-sis-id-claim']
  ];

  var flashTimers = new WeakMap();
  var announceTimer = null;

  function closest(target, selector) {
    return target && target.closest ? target.closest(selector) : null;
  }

  function attr(el, name) {
    return (el && el.getAttribute(name)) || '';
  }

  function field(form, name) {
    return form && form.elements ? form.elements.namedItem(name) : null;
  }

  function setValue(input, value) {
    if (input && 'value' in input) {
      input.value = value;
    }
  }

  function prefersReducedMotion() {
    return Boolean(window.matchMedia && window.matchMedia('(prefers-reduced-motion: reduce)').matches);
  }

  function announce(message) {
    var live = document.querySelector('[data-sso-live]');
    if (!live) {
      return;
    }
    if (announceTimer) {
      window.clearTimeout(announceTimer);
    }
    live.textContent = '';
    announceTimer = window.setTimeout(function () {
      announceTimer = null;
      live.textContent = message;
    }, 60);
  }

  /* ---- Quick-start presets ---- */

  function findPreset(providerKey) {
    var presets = document.querySelectorAll(PRESET_SELECTOR);
    for (var i = 0; i < presets.length; i += 1) {
      if (attr(presets[i], 'data-sso-preset-provider') === providerKey) {
        return presets[i];
      }
    }
    return null;
  }

  function markPressed(active) {
    Array.prototype.forEach.call(document.querySelectorAll(PRESET_SELECTOR), function (button) {
      var pressed = button === active;
      button.setAttribute('aria-pressed', pressed ? 'true' : 'false');
      var cta = button.querySelector('[data-sso-preset-cta]');
      if (cta) {
        cta.textContent = pressed ? CTA_APPLIED : CTA_DEFAULT;
      }
    });
  }

  function placeholderToken(value) {
    var match = /<[^>]+>/.exec(value || '');
    return match ? { start: match.index, end: match.index + match[0].length, text: match[0] } : null;
  }

  function hintFor(preset) {
    var label = attr(preset, 'data-sso-preset-label');
    var summary = attr(preset, 'data-sso-preset-summary');
    var provider = attr(preset, 'data-sso-preset-provider');
    var token = placeholderToken(attr(preset, 'data-sso-preset-issuer'));
    var next;
    if (token) {
      next = 'Replace ' + token.text + ' in the Issuer URL, then enter the Client ID and Client Secret.';
    } else if (provider === 'generic') {
      next = 'Enter your Issuer URL, then the Client ID and Client Secret.';
    } else {
      next = 'Enter the Client ID and Client Secret from ' + label + ', then save.';
    }
    return label + ': ' + summary + ' ' + next;
  }

  function setHint(preset) {
    var hint = document.querySelector('[data-sso-preset-hint]');
    if (!hint) {
      return;
    }
    hint.textContent = preset ? hintFor(preset) : attr(hint, 'data-sso-hint-default');
  }

  function focusField(input, token) {
    if (!input || typeof input.focus !== 'function') {
      return;
    }
    try {
      input.focus({ preventScroll: true });
    } catch (_err) {
      input.focus();
    }
    if (token && typeof input.setSelectionRange === 'function') {
      try {
        input.setSelectionRange(token.start, token.end);
      } catch (_err2) { /* this input type has no text selection */ }
    }
  }

  function applyPreset(preset) {
    var form = document.querySelector(FORM_SELECTOR);
    if (!form) {
      return;
    }
    var provider = attr(preset, 'data-sso-preset-provider');
    var issuerValue = attr(preset, 'data-sso-preset-issuer');
    var token = placeholderToken(issuerValue);
    var issuer = field(form, 'issuerUri');

    setValue(field(form, 'provider'), provider);
    PRESET_FIELDS.forEach(function (pair) {
      setValue(field(form, pair[0]), attr(preset, pair[1]));
    });

    /* The generic preset carries an example address, which belongs in the placeholder. */
    if (issuer) {
      if (!issuer.hasAttribute('data-sso-placeholder-default')) {
        issuer.setAttribute('data-sso-placeholder-default', attr(issuer, 'placeholder'));
      }
      if (provider === 'generic') {
        issuer.value = '';
        issuer.setAttribute('placeholder', issuerValue);
      } else {
        issuer.value = issuerValue;
        issuer.setAttribute('placeholder', attr(issuer, 'data-sso-placeholder-default'));
      }
    }

    var hasCustomEndpoints = Boolean(
      attr(preset, 'data-sso-preset-authorization-uri') ||
      attr(preset, 'data-sso-preset-token-uri') ||
      attr(preset, 'data-sso-preset-userinfo-uri'));
    var advanced = form.querySelector('[data-sso-advanced]');
    if (advanced && hasCustomEndpoints) {
      advanced.open = true;
    }

    setHint(preset);
    markPressed(preset);

    var section = closest(form, '.sso-form-section') || form;
    if (typeof section.scrollIntoView === 'function') {
      section.scrollIntoView({ block: 'start', behavior: prefersReducedMotion() ? 'auto' : 'smooth' });
    }
    var needsIssuer = Boolean(token) || provider === 'generic' || provider === 'rapididentity';
    focusField(needsIssuer && issuer ? issuer : field(form, 'clientId'), needsIssuer ? token : null);

    announce(attr(preset, 'data-sso-preset-label') + ' preset filled in. ' +
      (needsIssuer ? 'Complete the Issuer URL.' : 'Enter the Client ID.'));
  }

  /* ---- Copyable IT setup URLs ---- */

  function flash(button, text, copied) {
    var label = button.querySelector('[data-copy-label]') || button;
    if (!button.hasAttribute('data-copy-label-default')) {
      button.setAttribute('data-copy-label-default', label.textContent);
    }
    var previous = flashTimers.get(button);
    if (previous) {
      window.clearTimeout(previous);
    }
    label.textContent = text;
    if (copied) {
      button.setAttribute('data-copied', 'true');
    } else {
      button.removeAttribute('data-copied');
    }
    flashTimers.set(button, window.setTimeout(function () {
      flashTimers.delete(button);
      label.textContent = attr(button, 'data-copy-label-default') || 'Copy';
      button.removeAttribute('data-copied');
    }, FLASH_MS));
  }

  function selectForManualCopy(button) {
    var row = closest(button, '[data-sso-url]');
    var code = row ? row.querySelector('code') : null;
    if (!code || !window.getSelection || !document.createRange) {
      return false;
    }
    var range = document.createRange();
    range.selectNodeContents(code);
    var selection = window.getSelection();
    selection.removeAllRanges();
    selection.addRange(range);
    return true;
  }

  function copyFromButton(button) {
    var text = attr(button, 'data-copy-text');
    var name = attr(button, 'data-copy-name') || 'URL';
    if (!text) {
      return;
    }

    function copied() {
      flash(button, 'Copied', true);
      announce(name + ' copied to clipboard.');
    }

    function unavailable() {
      if (selectForManualCopy(button)) {
        flash(button, 'Selected', false);
        announce(name + ' selected. Use your keyboard copy shortcut to copy it.');
      } else {
        flash(button, 'Copy failed', false);
        announce(name + ' could not be copied.');
      }
    }

    if (navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
      navigator.clipboard.writeText(text).then(copied, unavailable);
    } else {
      unavailable();
    }
  }

  /* ---- Delegated listeners ---- */

  document.addEventListener('click', function (event) {
    var copyButton = closest(event.target, '[data-copy-text]');
    if (copyButton) {
      event.preventDefault();
      copyFromButton(copyButton);
      return;
    }
    var preset = closest(event.target, PRESET_SELECTOR);
    if (preset) {
      event.preventDefault();
      applyPreset(preset);
    }
  });

  /* Choosing a provider by hand keeps the setup hint and the pressed preset in step,
     without overwriting anything already typed. */
  document.addEventListener('change', function (event) {
    var select = event.target;
    if (!select || select.name !== 'provider' || !closest(select, FORM_SELECTOR)) {
      return;
    }
    var preset = findPreset(select.value);
    setHint(preset);
    markPressed(preset);
  });

  /* Capture phase: the answer is known before the shell's own submit handlers run. */
  document.addEventListener('submit', function (event) {
    var form = event.target;
    if (!form || !form.matches || !form.matches('form[data-confirm-message]')) {
      return;
    }
    var message = attr(form, 'data-confirm-message');
    if (message && !window.confirm(message)) {
      event.preventDefault();
      event.stopPropagation();
    }
  }, true);
})();
