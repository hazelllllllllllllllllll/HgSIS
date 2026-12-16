/* WebAuthn / FIDO2 passkey client for pre-auth sign-in, step-up 2FA, and /account/security enrollment.
   Strict CSP compatible, zero inline styles, zero innerHTML sinks, graceful no-JS degradation. */
(function () {
  'use strict';

  if (window.__hydrogenBound_passkeys) {
    if (typeof window.__hydrogenInit_passkeys === 'function') {
      window.__hydrogenInit_passkeys();
    }
    return;
  }
  window.__hydrogenBound_passkeys = true;

  var conditionalAbort = null;

  function abortConditionalMediation() {
    if (conditionalAbort) {
      conditionalAbort.abort();
      conditionalAbort = null;
    }
  }

  function b64urlToBytes(str) {
    var base64 = String(str || '').replace(/-/g, '+').replace(/_/g, '/');
    while (base64.length % 4 !== 0) {
      base64 += '=';
    }
    var binary = atob(base64);
    var out = new Uint8Array(binary.length);
    for (var i = 0; i < binary.length; i += 1) {
      out[i] = binary.charCodeAt(i);
    }
    return out;
  }

  function bytesToB64url(buffer) {
    var bytes = buffer instanceof Uint8Array ? buffer : new Uint8Array(buffer);
    var binary = '';
    for (var i = 0; i < bytes.length; i += 1) {
      binary += String.fromCharCode(bytes[i]);
    }
    return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  }

  function isSafeSameOriginPath(url) {
    return typeof url === 'string' && url.charAt(0) === '/' && url.indexOf('//') !== 0;
  }

  function prefersReducedMotion() {
    if (document.body && document.body.classList.contains('a11y-reduced-motion')) {
      return true;
    }
    return Boolean(window.matchMedia && window.matchMedia('(prefers-reduced-motion: reduce)').matches);
  }

  function postJson(url, csrfHeader, csrfToken, payload) {
    var headers = {
      'Accept': 'application/json',
      'Content-Type': 'application/json'
    };
    if (csrfHeader && csrfToken) {
      headers[csrfHeader] = csrfToken;
    }
    return fetch(url, {
      method: 'POST',
      credentials: 'same-origin',
      headers: headers,
      body: JSON.stringify(payload || {})
    }).then(function (res) {
      return res.json().catch(function () { return {}; }).then(function (data) {
        return { ok: res.ok, status: res.status, data: data || {} };
      });
    });
  }

  function parseAssertionOptions(opts) {
    var publicKey = {
      challenge: b64urlToBytes(opts.challenge),
      rpId: opts.rpId,
      timeout: opts.timeout || 300000,
      userVerification: opts.userVerification || 'preferred'
    };
    if (Array.isArray(opts.allowCredentials) && opts.allowCredentials.length > 0) {
      publicKey.allowCredentials = opts.allowCredentials.map(function (cred) {
        var entry = {
          type: cred.type || 'public-key',
          id: b64urlToBytes(cred.id)
        };
        if (Array.isArray(cred.transports) && cred.transports.length > 0) {
          entry.transports = cred.transports;
        }
        return entry;
      });
    }
    return publicKey;
  }

  function serializeAssertion(credential) {
    var resp = credential.response;
    return {
      id: credential.id,
      rawId: bytesToB64url(credential.rawId),
      type: credential.type || 'public-key',
      response: {
        clientDataJSON: bytesToB64url(resp.clientDataJSON),
        authenticatorData: bytesToB64url(resp.authenticatorData),
        signature: bytesToB64url(resp.signature),
        userHandle: resp.userHandle ? bytesToB64url(resp.userHandle) : null
      }
    };
  }

  /* ---- 1. Pre-auth sign-in & second-factor step-up ([data-passkey-box]) ---- */

  function initSignInBox() {
    var box = document.querySelector('[data-passkey-box]');
    if (!box) {
      abortConditionalMediation();
      return;
    }
    if (box.getAttribute('data-passkey-bound') === '1') {
      return;
    }
    abortConditionalMediation();
    if (typeof window.PublicKeyCredential !== 'function' || !navigator.credentials || typeof navigator.credentials.get !== 'function') {
      return;
    }
    box.setAttribute('data-passkey-bound', '1');

    var optionsUrl = box.dataset.passkeyOptionsUrl;
    var verifyUrl = box.dataset.passkeyVerifyUrl;
    var csrfHeader = box.dataset.passkeyCsrfHeader || 'X-CSRF-TOKEN';
    var csrfToken = box.dataset.passkeyCsrfToken || '';
    var mode = box.dataset.passkeyMode || 'primary';

    var button = box.querySelector('[data-passkey-signin]');
    var errorBox = box.querySelector('[data-passkey-error]');
    var errorText = box.querySelector('[data-passkey-error-text]');
    var loader = document.querySelector('[data-auth-loader]');

    function showError(message) {
      if (errorText) {
        errorText.textContent = message;
      }
      if (errorBox) {
        errorBox.hidden = false;
      }
    }

    function clearError() {
      if (errorBox) {
        errorBox.hidden = true;
      }
      if (errorText) {
        errorText.textContent = '';
      }
    }

    function setBusy(busy) {
      if (button) {
        button.disabled = busy;
      }
      if (loader && !prefersReducedMotion()) {
        loader.classList.toggle('is-active', busy);
      }
    }

    function finishAssertion(credential) {
      if (!credential) {
        showError('Passkey sign-in was cancelled or timed out. Try again, or use another sign-in option.');
        return Promise.resolve();
      }
      var payload = serializeAssertion(credential);
      return postJson(verifyUrl, csrfHeader, csrfToken, payload).then(function (res) {
        if (res.ok && isSafeSameOriginPath(res.data.redirectUrl)) {
          window.location.assign(res.data.redirectUrl);
          return;
        }
        showError(res.data.error || 'That passkey could not be verified. Try again, or choose another way to sign in.');
      });
    }

    box.hidden = false;

    if (mode !== 'step-up' && typeof window.PublicKeyCredential.isConditionalMediationAvailable === 'function') {
      window.PublicKeyCredential.isConditionalMediationAvailable().then(function (available) {
        if (!available || !box.isConnected) {
          return;
        }
        abortConditionalMediation();
        conditionalAbort = new AbortController();
        return postJson(optionsUrl, csrfHeader, csrfToken, {}).then(function (res) {
          if (!res.ok || !res.data.challenge) {
            return;
          }
          var publicKey = parseAssertionOptions(res.data);
          return navigator.credentials.get({
            publicKey: publicKey,
            mediation: 'conditional',
            signal: conditionalAbort.signal
          }).then(function (cred) {
            if (!cred) {
              return;
            }
            setBusy(true);
            clearError();
            return finishAssertion(cred).finally(function () {
              setBusy(false);
            });
          });
        });
      }).catch(function (err) {
        if (err && err.name === 'AbortError') {
          return;
        }
        /* Ignore background conditional-mediation cancellation cleanly. */
      });
    }

    if (button) {
      button.addEventListener('click', function () {
        if (conditionalAbort) {
          conditionalAbort.abort();
          conditionalAbort = null;
        }
        clearError();
        setBusy(true);

        postJson(optionsUrl, csrfHeader, csrfToken, {}).then(function (res) {
          if (!res.ok || !res.data.challenge) {
            showError(res.data.error || 'Could not start passkey sign-in. Try again.');
            return null;
          }
          var publicKey = parseAssertionOptions(res.data);
          return navigator.credentials.get({ publicKey: publicKey }).then(function (cred) {
            return finishAssertion(cred);
          });
        }).catch(function (err) {
          if (err && err.name === 'NotAllowedError') {
            showError('Passkey sign-in was cancelled or timed out. Try again, or use another sign-in option.');
          } else {
            showError('That passkey could not be verified. Try again, or choose another way to sign in.');
          }
        }).finally(function () {
          setBusy(false);
        });
      });
    }
  }

  /* ---- 2. Passkey registration on /account/security ([data-pk-register-box]) ---- */

  function initRegisterBox() {
    var box = document.querySelector('[data-pk-register-box]');
    var unsupported = document.querySelector('[data-pk-unsupported]');
    if (!box || box.getAttribute('data-pk-register-bound') === '1') {
      return;
    }
    box.setAttribute('data-pk-register-bound', '1');
    var supported = typeof window.PublicKeyCredential === 'function'
      && Boolean(navigator.credentials)
      && typeof navigator.credentials.create === 'function';

    if (!supported) {
      if (unsupported) {
        unsupported.hidden = false;
      }
      box.hidden = true;
      return;
    }

    box.hidden = false;

    var optionsUrl = box.dataset.pkOptionsUrl;
    var registerUrl = box.dataset.pkRegisterUrl;
    var csrfHeader = box.dataset.pkCsrfHeader || 'X-CSRF-TOKEN';
    var csrfToken = box.dataset.pkCsrfToken || '';

    var labelInput = box.querySelector('[data-pk-label-input]');
    var button = box.querySelector('[data-pk-register-btn]');
    var errorBox = box.querySelector('[data-pk-register-error]');
    var errorText = box.querySelector('[data-pk-register-error-text]');

    function showError(message) {
      if (errorText) {
        errorText.textContent = message;
      }
      if (errorBox) {
        errorBox.hidden = false;
      }
    }

    function clearError() {
      if (errorBox) {
        errorBox.hidden = true;
      }
      if (errorText) {
        errorText.textContent = '';
      }
    }

    if (!button) {
      return;
    }

    button.addEventListener('click', function () {
      clearError();
      button.disabled = true;

      postJson(optionsUrl, csrfHeader, csrfToken, {}).then(function (res) {
        if (!res.ok || !res.data.challenge) {
          showError(res.data.error || 'Could not start passkey registration.');
          return null;
        }
        var opts = res.data;
        var publicKey = {
          challenge: b64urlToBytes(opts.challenge),
          rp: opts.rp,
          user: {
            id: b64urlToBytes(opts.user.id),
            name: opts.user.name,
            displayName: opts.user.displayName
          },
          pubKeyCredParams: opts.pubKeyCredParams,
          timeout: opts.timeout || 300000,
          attestation: opts.attestation || 'none',
          authenticatorSelection: opts.authenticatorSelection
        };
        if (Array.isArray(opts.excludeCredentials) && opts.excludeCredentials.length > 0) {
          publicKey.excludeCredentials = opts.excludeCredentials.map(function (cred) {
            var entry = {
              type: cred.type || 'public-key',
              id: b64urlToBytes(cred.id)
            };
            if (Array.isArray(cred.transports) && cred.transports.length > 0) {
              entry.transports = cred.transports;
            }
            return entry;
          });
        }

        return navigator.credentials.create({ publicKey: publicKey }).then(function (cred) {
          if (!cred) {
            showError('Passkey setup was cancelled or timed out. Try again when ready.');
            return null;
          }
          var resp = cred.response;
          var transports = typeof resp.getTransports === 'function' ? resp.getTransports() : [];
          var label = labelInput ? String(labelInput.value || '').trim() : '';
          var payload = {
            label: label,
            id: cred.id,
            rawId: bytesToB64url(cred.rawId),
            type: cred.type || 'public-key',
            response: {
              clientDataJSON: bytesToB64url(resp.clientDataJSON),
              attestationObject: bytesToB64url(resp.attestationObject),
              transports: Array.isArray(transports) ? transports : []
            }
          };
          return postJson(registerUrl, csrfHeader, csrfToken, payload).then(function (regRes) {
            if (regRes.ok && isSafeSameOriginPath(regRes.data.redirectUrl)) {
              window.location.assign(regRes.data.redirectUrl);
              return;
            }
            showError(regRes.data.error || 'Could not save passkey. Try again.');
          });
        });
      }).catch(function (err) {
        if (err && err.name === 'InvalidStateError') {
          showError('This passkey or security key is already registered on your account.');
        } else if (err && err.name === 'NotAllowedError') {
          showError('Passkey setup was cancelled or timed out. Try again when ready.');
        } else {
          showError('Could not complete passkey setup. Try again.');
        }
      }).finally(function () {
        button.disabled = false;
      });
    });
  }

  function initPasskeys() {
    initSignInBox();
    initRegisterBox();
  }

  window.__hydrogenInit_passkeys = initPasskeys;
  document.addEventListener('hydrogen:load', initPasskeys);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initPasskeys);
  } else {
    initPasskeys();
  }
})();
