/* Hydrogen Zero-Reload Navigation Engine, In-Place Form Enhancement & Debounced Live Filters.
   Progressive enhancement: every link and form still works natively without script.
   Strict CSP hygiene: zero inline CSS mutations (classes, hidden, aria-*, and data-* only),
   zero dynamic code execution, same-origin requests only. */
(function () {
  'use strict';

  if (window.HydrogenNav) {
    return;
  }
  if (typeof window.fetch !== 'function' ||
      typeof window.DOMParser !== 'function' ||
      typeof window.URL !== 'function' ||
      typeof window.URLSearchParams !== 'function' ||
      !window.history ||
      typeof window.history.pushState !== 'function') {
    return;
  }
  if (!document.querySelector('[data-b3c-shell]') || !document.querySelector('main#main-content')) {
    return;
  }

  var PROGRESS_DELAY_MS = 120;
  var PROGRESS_DONE_MS = 240;
  var CSS_LOAD_TIMEOUT_MS = 1200;
  var SCRIPT_LOAD_TIMEOUT_MS = 4000;
  var PREFETCH_HOVER_MS = 65;
  var PREFETCH_TTL_MS = 10000;
  var PREFETCH_MAX_ENTRIES = 8;
  var LIVE_FILTER_DEBOUNCE_MS = 280;

  var CLIENT_BODY_CLASSES = [
    'dark-mode',
    'a11y-contrast',
    'orbit-compressed',
    'orbit-docked',
    'a11y-reduced-motion'
  ];

  var CORE_SCRIPTS = {
    '/js/hydrogen_shell.js': true,
    '/js/hydrogen_nav.js': true,
    '/js/skins/orbit.js': true,
    '/js/skins/hydrogen.js': true
  };

  var BINARY_EXTENSIONS = [
    '.pdf', '.csv', '.xml', '.sql', '.ps1', '.zip', '.json', '.txt',
    '.png', '.jpg', '.jpeg', '.svg'
  ];

  var LINK_BYPASS_FRAGMENTS = [
    '/pdf', '/print', '/preview', '/export', '/download', '/attachments/',
    '/handoff', '/sign-out', '/sign-in', '/oauth/', '/_conformance/', '/portal/activate',
    '/sub/pass', '/cafeteria/pos', '/assets/scan', '/dismissal'
  ];

  var FORM_BYPASS_FRAGMENTS = [
    '/sign-out', '/sign-in', '/oauth/', '/_conformance/', '/ui/skin', '/ui/shell',
    '/ui/privacy-blur', '/ui/scope-school', '/printing/', '/pdf', '/print',
    '/preview', '/export', '/download', '/scripts/', '/templates/'
  ];

  /* FERPA safety: never prefetch routes that touch student PII or trigger student access audits. */
  var PREFETCH_DENY_FRAGMENTS = [
    '/students/',
    '/sped/',
    '/special-programs/',
    '/health/',
    '/counseling/',
    '/discipline/',
    '/portal/',
    '/printing/',
    '/attendance/sections/',
    '/gradebook/sections/',
    '/transcripts/',
    '/report-cards/',
    '/cafeteria/eligibility',
    '/fees/waivers',
    '/export',
    '/pdf',
    '/print',
    '/preview',
    '/download',
    '/attachments/',
    '/scripts/',
    '/templates/',
    '/sign-out',
    '/sign-in',
    '/oauth/',
    '/_conformance/',
    '/handoff',
    '/sub/pass',
    '/cafeteria/pos',
    '/assets/scan',
    '/dismissal'
  ];

  var PREFETCH_DENY_EXACT = {
    '/students': true,
    '/sped': true,
    '/special-programs': true,
    '/health': true,
    '/counseling': true,
    '/discipline': true,
    '/portal': true,
    '/transcripts': true,
    '/report-cards': true
  };

  var PREFETCH_ALLOW_PREFIXES = [
    '/home',
    '/district',
    '/consortium',
    '/calendar',
    '/portals',
    '/printing',
    '/integrations',
    '/data',
    '/reports',
    '/ai',
    '/account',
    '/ui/appearance',
    '/scheduling',
    '/attendance/clerk',
    '/attendance/excuses',
    '/attendance/bulk',
    '/attendance/truancy',
    '/cafeteria',
    '/fees',
    '/transportation',
    '/substitutes',
    '/assets',
    '/visitors',
    '/outreach'
  ];

  var navSeq = 0;
  var activeController = null;
  var progressShowTimer = null;
  var progressDoneTimer = null;
  var hoverTimer = null;
  var hoverLink = null;
  var liveFilterTimer = null;

  var ASSET_FINGERPRINT_RE = /^\/assets\/[0-9a-f]{12}(?=\/)/;
  var prefetchCache = new Map();
  var loadedScripts = Object.create(null);
  var cleanupCallbacks = [];

  Array.prototype.forEach.call(document.querySelectorAll('script[src]'), function (el) {
    var path = logicalAssetPath(normalizePathname(el.getAttribute('src')));
    if (path) {
      loadedScripts[path] = true;
    }
  });
  Object.keys(CORE_SCRIPTS).forEach(function (path) {
    loadedScripts[path] = true;
  });

  function parseSameOriginUrl(rawUrl) {
    if (!rawUrl) {
      return null;
    }
    try {
      var parsed = new window.URL(rawUrl, window.location.href);
      if (parsed.origin !== window.location.origin) {
        return null;
      }
      if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
        return null;
      }
      return parsed;
    } catch (_err) {
      return null;
    }
  }

  function normalizePathname(rawUrl) {
    var parsed = parseSameOriginUrl(rawUrl);
    return parsed ? parsed.pathname : '';
  }

  function logicalAssetPath(pathname) {
    if (!pathname) {
      return '';
    }
    return pathname.replace(ASSET_FINGERPRINT_RE, '');
  }

  function endsWithAny(text, suffixes) {
    for (var i = 0; i < suffixes.length; i++) {
      var suffix = suffixes[i];
      if (text.length >= suffix.length && text.slice(text.length - suffix.length) === suffix) {
        return true;
      }
    }
    return false;
  }

  function containsAny(text, fragments) {
    for (var i = 0; i < fragments.length; i++) {
      if (text.indexOf(fragments[i]) !== -1) {
        return true;
      }
    }
    return false;
  }

  function isBypassedLinkPath(pathname) {
    var lower = (pathname || '').toLowerCase();
    return endsWithAny(lower, BINARY_EXTENSIONS) || containsAny(lower, LINK_BYPASS_FRAGMENTS);
  }

  function isBypassedFormPath(pathname) {
    var lower = (pathname || '').toLowerCase();
    return endsWithAny(lower, BINARY_EXTENSIONS) || containsAny(lower, FORM_BYPASS_FRAGMENTS);
  }

  function isCoreStylesheet(rawHref) {
    var path = logicalAssetPath(normalizePathname(rawHref));
    return path === '/css/b3c.css' || path.indexOf('/css/skins/') === 0;
  }

  function isCoreScriptPath(path) {
    var logical = logicalAssetPath(path);
    return Boolean(CORE_SCRIPTS[logical]) || logical.indexOf('/js/skins/') === 0;
  }

  function findSkinStylesheetLink() {
    var links = document.head ? document.head.querySelectorAll('link[rel="stylesheet"][href]') : [];
    for (var i = 0; i < links.length; i++) {
      var logical = logicalAssetPath(normalizePathname(links[i].getAttribute('href')));
      if (logical.indexOf('/css/skins/') === 0) {
        return links[i];
      }
    }
    return null;
  }

  function onCleanup(fn) {
    if (typeof fn === 'function') {
      cleanupCallbacks.push(fn);
    }
  }

  function runBeforeSwapCleanup(detail) {
    var pending = cleanupCallbacks.splice(0, cleanupCallbacks.length);
    for (var i = 0; i < pending.length; i++) {
      try {
        pending[i](detail);
      } catch (_err) { /* isolate per-page cleanup failures from navigation */ }
    }
    document.dispatchEvent(new window.CustomEvent('hydrogen:before-swap', { detail: detail }));
  }

  /* ---- Top Progress Bar (.hn-progress, class-only) ---- */

  function getProgressBar() {
    return document.querySelector('[data-hn-progress]');
  }

  function clearShellNavFlag() {
    if (document.documentElement) {
      document.documentElement.classList.remove('is-navigating');
    }
  }

  function startProgress() {
    clearShellNavFlag();
    var bar = getProgressBar();
    if (!bar) {
      return;
    }
    if (progressShowTimer) {
      window.clearTimeout(progressShowTimer);
      progressShowTimer = null;
    }
    if (progressDoneTimer) {
      window.clearTimeout(progressDoneTimer);
      progressDoneTimer = null;
    }
    bar.classList.remove('is-done');
    progressShowTimer = window.setTimeout(function () {
      progressShowTimer = null;
      bar.classList.add('is-loading');
    }, PROGRESS_DELAY_MS);
  }

  function finishProgress() {
    clearShellNavFlag();
    var bar = getProgressBar();
    if (!bar) {
      return;
    }
    if (progressShowTimer) {
      window.clearTimeout(progressShowTimer);
      progressShowTimer = null;
    }
    if (bar.classList.contains('is-loading')) {
      bar.classList.remove('is-loading');
      bar.classList.add('is-done');
      if (progressDoneTimer) {
        window.clearTimeout(progressDoneTimer);
      }
      progressDoneTimer = window.setTimeout(function () {
        progressDoneTimer = null;
        bar.classList.remove('is-done');
      }, PROGRESS_DONE_MS);
    } else {
      bar.classList.remove('is-loading', 'is-done');
    }
  }

  /* ---- FERPA-Safe Prefetching ---- */

  function isSafeToPrefetch(urlInput) {
    var parsed = parseSameOriginUrl(urlInput);
    if (!parsed) {
      return false;
    }
    if (parsed.pathname === window.location.pathname && parsed.search === window.location.search) {
      return false;
    }
    var pathLower = parsed.pathname.toLowerCase();
    var searchLower = (parsed.search || '').toLowerCase();

    if (PREFETCH_DENY_EXACT[pathLower]) {
      return false;
    }
    if (endsWithAny(pathLower, BINARY_EXTENSIONS)) {
      return false;
    }
    if (containsAny(pathLower, PREFETCH_DENY_FRAGMENTS)) {
      return false;
    }
    if (searchLower.indexOf('studentid=') !== -1 || searchLower.indexOf('student_id=') !== -1) {
      return false;
    }

    for (var i = 0; i < PREFETCH_ALLOW_PREFIXES.length; i++) {
      var prefix = PREFETCH_ALLOW_PREFIXES[i];
      if (pathLower === prefix || pathLower.indexOf(prefix + '/') === 0) {
        return true;
      }
    }
    return false;
  }

  function prunePrefetchCache() {
    var now = Date.now();
    prefetchCache.forEach(function (entry, key) {
      if (now - entry.ts >= PREFETCH_TTL_MS) {
        prefetchCache.delete(key);
      }
    });
    while (prefetchCache.size >= PREFETCH_MAX_ENTRIES) {
      var oldestKey = prefetchCache.keys().next().value;
      if (oldestKey === undefined) {
        break;
      }
      prefetchCache.delete(oldestKey);
    }
  }

  function prefetch(urlInput) {
    if (navigator.connection && navigator.connection.saveData) {
      return null;
    }
    if (!isSafeToPrefetch(urlInput)) {
      return null;
    }
    var parsed = parseSameOriginUrl(urlInput);
    if (!parsed) {
      return null;
    }
    var key = parsed.href;
    var existing = prefetchCache.get(key);
    if (existing && (Date.now() - existing.ts < PREFETCH_TTL_MS)) {
      return existing.promise;
    }
    prunePrefetchCache();

    var promise = window.fetch(key, {
      method: 'GET',
      headers: {
        'X-Hydrogen-Nav': '1',
        'X-Hydrogen-Prefetch': '1',
        'Accept': 'text/html'
      },
      credentials: 'same-origin',
      redirect: 'follow'
    }).then(function (resp) {
      var contentType = (resp.headers && resp.headers.get('content-type')) || '';
      if (!resp.ok || contentType.toLowerCase().indexOf('text/html') === -1) {
        prefetchCache.delete(key);
        return null;
      }
      return resp.text().then(function (html) {
        return {
          url: resp.url || key,
          contentType: contentType,
          html: html
        };
      });
    }).catch(function () {
      prefetchCache.delete(key);
      return null;
    });

    prefetchCache.set(key, { promise: promise, ts: Date.now() });
    return promise;
  }

  function consumePrefetch(urlHref) {
    var entry = prefetchCache.get(urlHref);
    if (!entry) {
      return null;
    }
    prefetchCache.delete(urlHref);
    if (Date.now() - entry.ts >= PREFETCH_TTL_MS) {
      return null;
    }
    return entry.promise;
  }

  /* ---- Stylesheet & Script Synchronization (Zero FOUC, CSP-Safe) ---- */

  function syncNewStylesheets(doc) {
    var desiredLinks = Array.prototype.slice.call(doc.head ? doc.head.querySelectorAll('link[rel="stylesheet"][href]') : []);
    var currentPaths = Object.create(null);
    Array.prototype.forEach.call(document.head.querySelectorAll('link[rel="stylesheet"][href]'), function (el) {
      var path = normalizePathname(el.getAttribute('href'));
      if (path) {
        currentPaths[path] = true;
      }
    });

    var skinLink = findSkinStylesheetLink();
    var pendingLoads = [];
    var desiredPaths = Object.create(null);

    desiredLinks.forEach(function (incomingLink) {
      var rawHref = incomingLink.getAttribute('href');
      var path = normalizePathname(rawHref);
      if (!path) {
        return;
      }
      desiredPaths[path] = true;
      if (isCoreStylesheet(rawHref) || currentPaths[path]) {
        return;
      }
      currentPaths[path] = true;
      var newLink = document.createElement('link');
      newLink.rel = 'stylesheet';
      newLink.href = rawHref;
      var loadPromise = new Promise(function (resolve) {
        var settled = false;
        function done() {
          if (!settled) {
            settled = true;
            resolve();
          }
        }
        newLink.addEventListener('load', done, { once: true });
        newLink.addEventListener('error', done, { once: true });
      });
      if (skinLink && skinLink.parentNode === document.head) {
        document.head.insertBefore(newLink, skinLink);
      } else {
        document.head.appendChild(newLink);
      }
      pendingLoads.push(loadPromise);
    });

    if (pendingLoads.length === 0) {
      return Promise.resolve(desiredPaths);
    }
    var timeoutPromise = new Promise(function (resolve) {
      window.setTimeout(resolve, CSS_LOAD_TIMEOUT_MS);
    });
    return Promise.race([Promise.all(pendingLoads), timeoutPromise]).then(function () {
      return desiredPaths;
    });
  }

  function removeStaleStylesheets(desiredPaths) {
    var currentLinks = Array.prototype.slice.call(document.head.querySelectorAll('link[rel="stylesheet"][href]'));
    currentLinks.forEach(function (el) {
      var rawHref = el.getAttribute('href');
      if (isCoreStylesheet(rawHref)) {
        return;
      }
      var path = normalizePathname(rawHref);
      if (path && !desiredPaths[path] && el.parentNode) {
        el.parentNode.removeChild(el);
      }
    });
  }

  function getCspNonce() {
    var nonceScript = document.querySelector('script[nonce]');
    if (!nonceScript) {
      return '';
    }
    return nonceScript.nonce || nonceScript.getAttribute('nonce') || '';
  }

  function collectIncomingScripts(doc) {
    var scripts = Array.prototype.slice.call(doc.querySelectorAll('script[src]'));
    var needed = [];
    var seen = Object.create(null);
    scripts.forEach(function (el) {
      var rawSrc = el.getAttribute('src');
      var path = logicalAssetPath(normalizePathname(rawSrc));
      if (!path || path.indexOf('/js/') !== 0) {
        return;
      }
      if (isCoreScriptPath(path) || loadedScripts[path] || seen[path]) {
        return;
      }
      seen[path] = true;
      needed.push({ src: rawSrc, path: path });
    });
    return needed;
  }

  function loadMissingScripts(scriptsToLoad) {
    if (!scriptsToLoad || scriptsToLoad.length === 0) {
      return Promise.resolve();
    }
    var nonce = getCspNonce();
    return scriptsToLoad.reduce(function (chain, item) {
      return chain.then(function () {
        if (loadedScripts[item.path]) {
          return;
        }
        return new Promise(function (resolve) {
          var settled = false;
          var timer = null;
          function done() {
            if (!settled) {
              settled = true;
              if (timer) {
                window.clearTimeout(timer);
                timer = null;
              }
              resolve();
            }
          }
          var script = document.createElement('script');
          script.src = item.src;
          script.defer = true;
          if (nonce) {
            script.nonce = nonce;
            script.setAttribute('nonce', nonce);
          }
          script.addEventListener('load', function () {
            loadedScripts[item.path] = true;
            done();
          }, { once: true });
          script.addEventListener('error', done, { once: true });
          timer = window.setTimeout(done, SCRIPT_LOAD_TIMEOUT_MS);
          document.body.appendChild(script);
        });
      });
    }, Promise.resolve());
  }

  /* ---- Chrome & Workspace Synchronization ---- */

  function canSwapDocument(doc) {
    if (!doc || !doc.body || !document.body) {
      return false;
    }
    var newShell = doc.querySelector('[data-b3c-shell]');
    var newMain = doc.querySelector('main#main-content');
    var curMain = document.querySelector('main#main-content');
    if (!newShell || !newMain || !curMain) {
      return false;
    }
    if (doc.body.getAttribute('data-ui-shell') !== document.body.getAttribute('data-ui-shell')) {
      return false;
    }
    if (doc.body.classList.contains('frame--focus') !== document.body.classList.contains('frame--focus')) {
      return false;
    }
    if (newMain.querySelector('script:not([src])')) {
      return false;
    }
    return true;
  }

  function closeOpenOverlays() {
    Array.prototype.forEach.call(document.querySelectorAll('[data-orbit-popover]'), function (panel) {
      panel.classList.remove('is-open');
      panel.hidden = true;
    });
    Array.prototype.forEach.call(document.querySelectorAll('[data-orbit-popover-trigger]'), function (btn) {
      btn.setAttribute('aria-expanded', 'false');
    });
    Array.prototype.forEach.call(
      document.querySelectorAll('header details[open], [data-b3c-account][open], [data-orbit-reports][open], [data-orbit-scope-picker][open]'),
      function (detailsEl) {
        detailsEl.open = false;
      }
    );
    var phoneMenu = document.getElementById('frame-phone-menu');
    if (phoneMenu) {
      phoneMenu.hidden = true;
      phoneMenu.classList.remove('motion-turnstile-out');
    }
    var menuButton = document.querySelector('[data-frame-menu-button]');
    if (menuButton) {
      menuButton.setAttribute('aria-expanded', 'false');
      menuButton.setAttribute('aria-label', 'Menu');
    }
    var appBar = document.querySelector('[data-app-bar].is-open');
    if (appBar) {
      appBar.classList.remove('is-open');
    }
  }

  function replaceChildrenFrom(targetEl, sourceEl) {
    if (!targetEl || !sourceEl) {
      return;
    }
    var frag = document.createDocumentFragment();
    Array.prototype.forEach.call(sourceEl.childNodes, function (node) {
      frag.appendChild(document.importNode(node, true));
    });
    while (targetEl.firstChild) {
      targetEl.removeChild(targetEl.firstChild);
    }
    targetEl.appendChild(frag);
  }

  function syncAttributes(targetEl, sourceEl, attrNames) {
    if (!targetEl || !sourceEl) {
      return;
    }
    attrNames.forEach(function (name) {
      if (sourceEl.hasAttribute(name)) {
        targetEl.setAttribute(name, sourceEl.getAttribute(name));
      } else {
        targetEl.removeAttribute(name);
      }
    });
  }

  function syncOrbitDeck2(doc) {
    var curDeck2 = document.querySelector('.orbit-deck2');
    var newDeck2 = doc.querySelector('.orbit-deck2');
    if (!curDeck2 || !newDeck2) {
      return;
    }

    var curCrumb = curDeck2.querySelector('.orbit-crumb-btn');
    var newCrumb = newDeck2.querySelector('.orbit-crumb-btn');
    if (curCrumb && newCrumb) {
      syncAttributes(curCrumb, newCrumb, ['data-orbit-open-area', 'title', 'aria-label']);
      curCrumb.textContent = newCrumb.textContent;
    }

    var curFavForm = curDeck2.querySelector('[data-orbit-fav-form], form.orbit-fav-toggle');
    var newFavForm = newDeck2.querySelector('[data-orbit-fav-form], form.orbit-fav-toggle');
    if (curFavForm && newFavForm) {
      Array.prototype.forEach.call(newFavForm.querySelectorAll('input[type="hidden"][name]'), function (newInput) {
        var name = newInput.getAttribute('name');
        var curInput = curFavForm.querySelector('input[type="hidden"][name="' + name + '"]');
        if (curInput) {
          curInput.value = newInput.value;
        }
      });
      var curStar = curFavForm.querySelector('.orbit-fav-star, button[type="submit"]');
      var newStar = newFavForm.querySelector('.orbit-fav-star, button[type="submit"]');
      if (curStar && newStar) {
        curStar.className = newStar.className;
        syncAttributes(curStar, newStar, ['aria-pressed', 'aria-label', 'title']);
      }
    } else if (!curFavForm && newFavForm) {
      var curIdentity = curDeck2.querySelector('.orbit-deck2__identity');
      if (curIdentity) {
        curIdentity.appendChild(document.importNode(newFavForm, true));
      }
    } else if (curFavForm && !newFavForm && curFavForm.parentNode) {
      curFavForm.parentNode.removeChild(curFavForm);
    }

    var curReports = curDeck2.querySelector('[data-orbit-reports]');
    var newReports = newDeck2.querySelector('[data-orbit-reports]');
    if (curReports && newReports) {
      curReports.open = false;
      var curPanel = curReports.querySelector('.orbit-reports__panel');
      var newPanel = newReports.querySelector('.orbit-reports__panel');
      if (curPanel && newPanel && curPanel.parentNode) {
        curPanel.parentNode.replaceChild(document.importNode(newPanel, true), curPanel);
      }
    } else if (!curReports && newReports) {
      var curUtils = curDeck2.querySelector('.orbit-deck2__utils');
      if (curUtils) {
        curUtils.insertBefore(document.importNode(newReports, true), curUtils.firstChild);
      }
    } else if (curReports && !newReports && curReports.parentNode) {
      curReports.parentNode.removeChild(curReports);
    }

    var curPopout = curDeck2.querySelector('[data-orbit-popout]');
    var newPopout = newDeck2.querySelector('[data-orbit-popout]');
    if (curPopout && newPopout) {
      syncAttributes(curPopout, newPopout, ['data-orbit-popout', 'title']);
    }
  }

  function syncOrbitChrome(doc) {
    syncOrbitDeck2(doc);

    var curMega = document.getElementById('orbit-megamenu');
    var newMega = doc.getElementById('orbit-megamenu');
    if (curMega && newMega) {
      var activeArea = newMega.getAttribute('data-orbit-active-area');
      if (activeArea) {
        curMega.setAttribute('data-orbit-active-area', activeArea);
        Array.prototype.forEach.call(curMega.querySelectorAll('[data-orbit-area-tab]'), function (tab) {
          var match = tab.getAttribute('data-orbit-area-tab') === activeArea;
          tab.classList.toggle('is-active', match);
          tab.setAttribute('aria-selected', match ? 'true' : 'false');
        });
        Array.prototype.forEach.call(curMega.querySelectorAll('[data-orbit-area-pane]'), function (pane) {
          var match = pane.getAttribute('data-orbit-area-pane') === activeArea;
          pane.hidden = !match;
        });
      }
    }

    var curFavPop = document.getElementById('orbit-favorites-popover');
    var newFavPop = doc.getElementById('orbit-favorites-popover');
    if (curFavPop && newFavPop) {
      replaceChildrenFrom(curFavPop, newFavPop);
    }

    var curWsPop = document.getElementById('orbit-workspaces-popover');
    var newWsPop = doc.getElementById('orbit-workspaces-popover');
    if (curWsPop && newWsPop) {
      replaceChildrenFrom(curWsPop, newWsPop);
    }

    var curRail = document.querySelector('[data-orbit-rail]');
    var newRail = doc.querySelector('[data-orbit-rail]');
    if (curRail && newRail) {
      var activeHrefs = Object.create(null);
      Array.prototype.forEach.call(newRail.querySelectorAll('.orbit-rail__item.is-active, [aria-current="page"]'), function (el) {
        var href = el.getAttribute('href') || el.getAttribute('data-orbit-area-tab') || '';
        if (href) {
          activeHrefs[href] = true;
        }
      });
      Array.prototype.forEach.call(curRail.querySelectorAll('.orbit-rail__item'), function (item) {
        var key = item.getAttribute('href') || item.getAttribute('data-orbit-area-tab') || '';
        var isActive = Boolean(key && activeHrefs[key]);
        item.classList.toggle('is-active', isActive);
        if (isActive) {
          item.setAttribute('aria-current', 'page');
        } else {
          item.removeAttribute('aria-current');
        }
      });
    }
  }

  function syncSharedNavigation(doc) {
    var curTabstrip = document.querySelector('[data-b3c-tabstrip]');
    var newTabstrip = doc.querySelector('[data-b3c-tabstrip]');
    if (curTabstrip && newTabstrip) {
      replaceChildrenFrom(curTabstrip, newTabstrip);
    }

    var curB3cNav = document.querySelector('.b3c-nav');
    var newB3cNav = doc.querySelector('.b3c-nav');
    if (curB3cNav && newB3cNav) {
      var activeMap = Object.create(null);
      Array.prototype.forEach.call(newB3cNav.querySelectorAll('a.is-active, a[aria-current="page"]'), function (link) {
        var href = link.getAttribute('href');
        if (href) {
          activeMap[href] = true;
        }
      });
      Array.prototype.forEach.call(curB3cNav.querySelectorAll('a[href]'), function (link) {
        var isActive = Boolean(activeMap[link.getAttribute('href')]);
        link.classList.toggle('is-active', isActive);
        if (isActive) {
          link.setAttribute('aria-current', 'page');
        } else {
          link.removeAttribute('aria-current');
        }
      });
    }

    var curPhoneMenu = document.getElementById('frame-phone-menu');
    var newPhoneMenu = doc.getElementById('frame-phone-menu');
    if (curPhoneMenu && newPhoneMenu) {
      replaceChildrenFrom(curPhoneMenu, newPhoneMenu);
      curPhoneMenu.hidden = true;
    }
  }

  function syncBodyAndShellClasses(doc) {
    var preserved = {};
    CLIENT_BODY_CLASSES.forEach(function (cls) {
      preserved[cls] = document.body.classList.contains(cls);
    });

    document.body.className = doc.body.className;
    CLIENT_BODY_CLASSES.forEach(function (cls) {
      if (preserved[cls]) {
        document.body.classList.add(cls);
      }
    });

    var curShell = document.querySelector('[data-b3c-shell]');
    var newShell = doc.querySelector('[data-b3c-shell]');
    if (curShell && newShell) {
      curShell.className = newShell.className;
    }
  }

  /* ---- WCAG 4.1.3 Route Announcer (created once, updated after every soft-nav swap) ---- */

  function ensureRouteAnnouncer() {
    var existing = document.getElementById('hn-route-announcer');
    if (existing) {
      return existing;
    }
    if (!document.body) {
      return null;
    }
    var announcer = document.createElement('div');
    announcer.id = 'hn-route-announcer';
    announcer.className = 'b3c-sr-only';
    announcer.setAttribute('aria-live', 'polite');
    announcer.setAttribute('aria-atomic', 'true');
    document.body.appendChild(announcer);
    return announcer;
  }

  function announceRouteChange() {
    var announcer = ensureRouteAnnouncer();
    if (!announcer) {
      return;
    }
    var h1 = document.querySelector('main#main-content h1, h1');
    var headingText = h1 && h1.textContent ? h1.textContent.trim() : '';
    var announcement = (document.title || '').trim() || headingText;
    if (!announcement) {
      return;
    }
    announcer.textContent = '';
    window.setTimeout(function () {
      var live = document.getElementById('hn-route-announcer');
      if (live) {
        live.textContent = announcement;
      }
    }, 30);
  }

  function focusElementWithoutScroll(el) {
    if (!el || typeof el.focus !== 'function') {
      return;
    }
    if (!el.hasAttribute('tabindex') && el.tagName !== 'INPUT' && el.tagName !== 'SELECT' &&
        el.tagName !== 'TEXTAREA' && el.tagName !== 'BUTTON' && el.tagName !== 'A') {
      el.setAttribute('tabindex', '-1');
    }
    try {
      el.focus({ preventScroll: true });
    } catch (_err) {
      el.focus();
    }
  }

  function restoreScrollAndFocus(targetUrl, opts) {
    var hashTarget = null;
    if (opts && opts.preserveScroll) {
      window.scrollTo(opts.savedScrollX || 0, opts.savedScrollY || 0);
    } else {
      var parsed = parseSameOriginUrl(targetUrl);
      if (parsed && parsed.hash && parsed.hash.length > 1) {
        try {
          hashTarget = document.getElementById(decodeURIComponent(parsed.hash.slice(1)));
        } catch (_err) {
          hashTarget = null;
        }
      }
      if (hashTarget && typeof hashTarget.scrollIntoView === 'function') {
        hashTarget.scrollIntoView();
      } else {
        window.scrollTo(0, 0);
      }
    }

    if (opts && opts.restoreFocusName) {
      var main = document.querySelector('main#main-content');
      if (main) {
        var escaped = (window.CSS && typeof window.CSS.escape === 'function')
          ? window.CSS.escape(opts.restoreFocusName)
          : String(opts.restoreFocusName).replace(/["\\]/g, '\\$&');
        var field = main.querySelector('form.b3c-filter input[name="' + escaped + '"]') ||
          main.querySelector('input[name="' + escaped + '"]');
        if (field && typeof field.focus === 'function') {
          try {
            field.focus({ preventScroll: true });
          } catch (_err) {
            field.focus();
          }
          if (typeof field.setSelectionRange === 'function') {
            try {
              var len = (field.value || '').length;
              field.setSelectionRange(len, len);
            } catch (_err2) { /* ignore non-text input types */ }
          }
          return;
        }
      }
    }

    if (hashTarget) {
      focusElementWithoutScroll(hashTarget);
      return;
    }

    var mainEl = document.querySelector('main#main-content');
    if (mainEl) {
      focusElementWithoutScroll(mainEl);
    }
  }

  /* ---- Tile launch (hydrogen_shell.js, window.HydrogenTileLaunch) ----
     A pressed tile sends the rest of its board off and holds where it is while its page loads. This
     file is what knows when the page has loaded: it takes the launch as its own at the press, fetches
     the page once as it always does, and has the tile swing off just before the new <main> goes in. A
     navigation that takes the place of the one a tile is holding for calls the launch off. */

  function tileLaunch() {
    var launch = window.HydrogenTileLaunch;
    return launch && typeof launch.isActive === 'function' ? launch : null;
  }

  /* True when the press on this link is the one holding a tile: the navigation it starts owns the launch. */
  function claimTileLaunch(link) {
    var launch = tileLaunch();
    try {
      return Boolean(launch && launch.isActive() && typeof launch.claim === 'function' && launch.claim(link));
    } catch (_err) {
      return false;
    }
  }

  function cancelTileLaunch() {
    var launch = tileLaunch();
    try {
      if (launch && launch.isActive()) {
        launch.cancel();
      }
    } catch (_err) { /* ignore */ }
  }

  /* The navigation that owns a launch came to nothing (a failed fetch, an answer that is no page): the
     tiles go back. A navigation that has been overtaken leaves the launch alone, since the one that
     overtook it has already dealt with it and may by now own a launch of its own. */
  function dropTileLaunch(opts, seq) {
    if (opts && opts.tileLaunch && seq === navSeq) {
      cancelTileLaunch();
    }
  }

  /* The page is fetched, parsed and styled: let the held tile swing off. Settles when it has gone, at
     once when this navigation holds no tile, and never fails. */
  function finishTileLaunch(opts, seq) {
    var launch = tileLaunch();
    if (!opts || !opts.tileLaunch || seq !== navSeq || !launch) {
      return Promise.resolve();
    }
    try {
      if (!launch.isActive()) {
        return Promise.resolve();
      }
      return Promise.resolve(launch.finish()).catch(function () { /* the page goes in all the same */ });
    } catch (_err) {
      return Promise.resolve();
    }
  }

  function applyDocument(doc, targetUrl, opts, seq) {
    if (!canSwapDocument(doc)) {
      /* The browser loads this page in full. A held tile goes on holding: this page stays on screen
         until that one answers, and hydrogen_shell.js gives the tiles back should it never come. */
      finishProgress();
      window.location.assign(targetUrl);
      return Promise.resolve(false);
    }

    var incomingScripts = collectIncomingScripts(doc);

    return syncNewStylesheets(doc).then(function (desiredPaths) {
      return finishTileLaunch(opts, seq).then(function () {
        return desiredPaths;
      });
    }).then(function (desiredPaths) {
      if (seq !== navSeq) {
        return false;
      }

      closeOpenOverlays();

      document.title = doc.title;
      syncBodyAndShellClasses(doc);

      var curMain = document.querySelector('main#main-content');
      var newMain = doc.querySelector('main#main-content');
      runBeforeSwapCleanup({
        fromUrl: window.location.href,
        toUrl: targetUrl,
        main: curMain,
        isSoftNav: true
      });
      var importedMain = document.importNode(newMain, true);
      Array.prototype.forEach.call(importedMain.querySelectorAll('script'), function (inertScript) {
        if (inertScript.parentNode) {
          inertScript.parentNode.removeChild(inertScript);
        }
      });
      curMain.parentNode.replaceChild(importedMain, curMain);

      removeStaleStylesheets(desiredPaths);

      var shellId = document.body.getAttribute('data-ui-shell');
      if (shellId === 'orbit') {
        syncOrbitChrome(doc);
      }
      syncSharedNavigation(doc);

      if (opts && opts.pushState && targetUrl !== window.location.href) {
        try {
          window.history.pushState({ hydrogenNav: true, url: targetUrl }, '', targetUrl);
        } catch (_err) { /* ignore */ }
      } else if (opts && opts.replaceState && targetUrl !== window.location.href) {
        try {
          window.history.replaceState({ hydrogenNav: true, url: targetUrl }, '', targetUrl);
        } catch (_err2) { /* ignore */ }
      }

      return loadMissingScripts(incomingScripts).then(function () {
        if (seq !== navSeq) {
          return false;
        }
        restoreScrollAndFocus(targetUrl, opts);
        announceRouteChange();
        finishProgress();
        document.dispatchEvent(new window.CustomEvent('hydrogen:load', {
          detail: {
            url: targetUrl,
            isSoftNav: true,
            isPostMutation: Boolean(opts && opts.isPostMutation)
          }
        }));
        return true;
      });
    });
  }

  /* ---- Navigation & Form Submission ---- */

  function navigate(urlInput, opts) {
    var parsed = parseSameOriginUrl(urlInput);
    if (!parsed) {
      if (urlInput) {
        window.location.assign(urlInput);
      }
      return Promise.resolve(false);
    }
    var targetUrl = parsed.href;
    var options = opts || {};

    if (activeController) {
      try {
        activeController.abort();
      } catch (_err) { /* ignore */ }
      activeController = null;
    }

    navSeq += 1;
    var seq = navSeq;
    var savedScrollX = typeof options.savedScrollX === 'number' ? options.savedScrollX : window.scrollX;
    var savedScrollY = typeof options.savedScrollY === 'number' ? options.savedScrollY : window.scrollY;
    var effectiveOpts = {
      pushState: options.pushState !== false && !options.replaceState,
      replaceState: Boolean(options.replaceState),
      preserveScroll: Boolean(options.preserveScroll),
      savedScrollX: savedScrollX,
      savedScrollY: savedScrollY,
      restoreFocusName: options.restoreFocusName || '',
      isPostMutation: Boolean(options.isPostMutation),
      tileLaunch: Boolean(options.tileLaunch)
    };

    /* Back, a filter, some other link: this page takes the place of the one a tile was holding for. */
    if (!effectiveOpts.tileLaunch) {
      cancelTileLaunch();
    }

    startProgress();

    var prefetched = consumePrefetch(targetUrl);
    var responsePromise;
    if (prefetched) {
      responsePromise = prefetched.then(function (cached) {
        if (cached && cached.html) {
          return cached;
        }
        return fetchHtmlDocument(targetUrl, seq);
      });
    } else {
      responsePromise = fetchHtmlDocument(targetUrl, seq);
    }

    return responsePromise.then(function (result) {
      if (seq !== navSeq || !result) {
        return false;
      }
      var finalUrl = result.url || targetUrl;
      if (parsed.hash && finalUrl.indexOf('#') === -1) {
        finalUrl = finalUrl + parsed.hash;
      }
      if ((result.contentType || '').toLowerCase().indexOf('text/html') === -1) {
        /* A file, not a page: this page stays, so its tiles come back. */
        dropTileLaunch(effectiveOpts, seq);
        finishProgress();
        window.location.assign(finalUrl);
        return false;
      }
      var doc = new window.DOMParser().parseFromString(result.html, 'text/html');
      return applyDocument(doc, finalUrl, effectiveOpts, seq);
    }).catch(function (err) {
      dropTileLaunch(effectiveOpts, seq);
      if (err && err.name === 'AbortError') {
        return false;
      }
      if (seq === navSeq) {
        finishProgress();
        window.location.assign(targetUrl);
      }
      return false;
    });
  }

  function fetchHtmlDocument(targetUrl, seq) {
    var controller = typeof window.AbortController === 'function' ? new window.AbortController() : null;
    activeController = controller;
    var fetchOpts = {
      method: 'GET',
      headers: {
        'X-Hydrogen-Nav': '1',
        'Accept': 'text/html'
      },
      credentials: 'same-origin',
      redirect: 'follow'
    };
    if (controller) {
      fetchOpts.signal = controller.signal;
    }
    return window.fetch(targetUrl, fetchOpts).then(function (resp) {
      if (seq !== navSeq) {
        return null;
      }
      var contentType = (resp.headers && resp.headers.get('content-type')) || '';
      var finalUrl = resp.url || targetUrl;
      if (contentType.toLowerCase().indexOf('text/html') === -1) {
        return { url: finalUrl, contentType: contentType, html: '' };
      }
      return resp.text().then(function (html) {
        return { url: finalUrl, contentType: contentType, html: html };
      });
    });
  }

  function serializeForm(form, submitter) {
    var params = new window.URLSearchParams();
    var fd;
    var usedSubmitterArg = false;
    if (submitter && typeof window.FormData === 'function') {
      try {
        fd = new window.FormData(form, submitter);
        usedSubmitterArg = true;
      } catch (_err) {
        fd = new window.FormData(form);
      }
    } else {
      fd = new window.FormData(form);
    }
    fd.forEach(function (val, key) {
      if (typeof val === 'string') {
        params.append(key, val);
      }
    });
    if (!usedSubmitterArg && submitter && submitter.name && !submitter.disabled) {
      params.append(submitter.name, submitter.value || '');
    }
    return params;
  }

  function submitForm(form, submitter, extraOpts) {
    if (!form || form.tagName !== 'FORM') {
      return Promise.resolve(false);
    }
    var method = ((submitter && submitter.getAttribute && submitter.getAttribute('formmethod')) ||
      form.getAttribute('method') || 'GET').toUpperCase();
    var rawAction = (submitter && submitter.getAttribute && submitter.getAttribute('formaction')) ||
      form.getAttribute('action') || window.location.href;
    var actionUrl = parseSameOriginUrl(rawAction);
    if (!actionUrl) {
      form.submit();
      return Promise.resolve(false);
    }

    var params = serializeForm(form, submitter);

    if (method === 'GET') {
      var target = new window.URL(actionUrl.href);
      target.search = params.toString();
      var getOpts = Object.assign({ pushState: true, preserveScroll: false }, extraOpts || {});
      return navigate(target.href, getOpts);
    }

    if (method !== 'POST') {
      form.submit();
      return Promise.resolve(false);
    }

    prefetchCache.clear();
    cancelTileLaunch();

    if (activeController) {
      try {
        activeController.abort();
      } catch (_err) { /* ignore */ }
      activeController = null;
    }

    navSeq += 1;
    var seq = navSeq;
    var prevPathname = window.location.pathname;
    var savedScrollX = window.scrollX;
    var savedScrollY = window.scrollY;
    var controller = typeof window.AbortController === 'function' ? new window.AbortController() : null;
    activeController = controller;

    startProgress();

    var postOpts = {
      method: 'POST',
      body: params.toString(),
      headers: {
        'Content-Type': 'application/x-www-form-urlencoded; charset=UTF-8',
        'X-Hydrogen-Nav': '1',
        'Accept': 'text/html'
      },
      credentials: 'same-origin',
      redirect: 'follow'
    };
    if (controller) {
      postOpts.signal = controller.signal;
    }

    return window.fetch(actionUrl.href, postOpts).then(function (resp) {
      if (seq !== navSeq) {
        return false;
      }
      var contentType = (resp.headers && resp.headers.get('content-type')) || '';
      var finalUrl = resp.url || actionUrl.href;
      if (contentType.toLowerCase().indexOf('text/html') === -1) {
        finishProgress();
        if (finalUrl && finalUrl !== actionUrl.href) {
          window.location.href = finalUrl;
        } else {
          window.location.reload();
        }
        return false;
      }
      return resp.text().then(function (html) {
        if (seq !== navSeq) {
          return false;
        }
        var doc = new window.DOMParser().parseFromString(html, 'text/html');
        if (!canSwapDocument(doc)) {
          finishProgress();
          if (finalUrl && finalUrl !== actionUrl.href) {
            window.location.href = finalUrl;
          } else {
            window.location.reload();
          }
          return false;
        }
        var finalParsed = parseSameOriginUrl(finalUrl);
        var samePath = Boolean(finalParsed && finalParsed.pathname === prevPathname);
        return applyDocument(doc, finalUrl, {
          pushState: !samePath,
          replaceState: samePath,
          preserveScroll: samePath,
          savedScrollX: savedScrollX,
          savedScrollY: savedScrollY,
          isPostMutation: true
        }, seq);
      });
    }).catch(function (err) {
      if (err && err.name === 'AbortError') {
        return false;
      }
      if (seq === navSeq) {
        finishProgress();
        // Never GET a POST-only action URL (causes HTTP 405); fall back to native form submit or current page.
        try {
          form.submit();
        } catch (_submitErr) {
          window.location.reload();
        }
      }
      return false;
    });
  }

  /* ---- Event Wiring ---- */

  function shouldBypassLink(link) {
    if (!link) {
      return true;
    }
    if (link.hasAttribute('download')) {
      return true;
    }
    if (link.target && link.target !== '_self') {
      return true;
    }
    if (link.hasAttribute('data-no-boost') || (link.closest && link.closest('[data-no-boost]'))) {
      return true;
    }
    if (link.hasAttribute('data-inline-edit-toggle') || link.hasAttribute('data-orbit-open-area')) {
      return true;
    }
    var rawHref = (link.getAttribute('href') || '').trim();
    if (!rawHref || rawHref.charAt(0) === '#') {
      return true;
    }
    var lowerHref = rawHref.toLowerCase();
    if (lowerHref.indexOf('mailto:') === 0 ||
        lowerHref.indexOf('tel:') === 0 ||
        lowerHref.indexOf('javascript:') === 0 ||
        lowerHref.indexOf('blob:') === 0 ||
        lowerHref.indexOf('data:') === 0) {
      return true;
    }
    var parsed = parseSameOriginUrl(link.href);
    if (!parsed) {
      return true;
    }
    if (parsed.pathname === window.location.pathname &&
        parsed.search === window.location.search &&
        parsed.hash) {
      return true;
    }
    return isBypassedLinkPath(parsed.pathname);
  }

  function shouldBypassForm(form, submitter) {
    if (!form || form.tagName !== 'FORM') {
      return true;
    }
    if (form.target && form.target !== '_self') {
      return true;
    }
    var subTarget = submitter && submitter.getAttribute ? submitter.getAttribute('formtarget') : '';
    if (subTarget && subTarget !== '_self') {
      return true;
    }
    if (form.hasAttribute('data-no-boost') || (form.closest && form.closest('[data-no-boost]'))) {
      return true;
    }
    if (form.hasAttribute('data-orbit-fav-toggle') ||
        form.hasAttribute('data-orbit-fav-form') ||
        form.classList.contains('orbit-fav-toggle') ||
        form.hasAttribute('data-privacy-blur-toggle') ||
        form.hasAttribute('data-quick-jump-form')) {
      return true;
    }
    var enctype = ((submitter && submitter.getAttribute && submitter.getAttribute('formenctype')) ||
      form.getAttribute('enctype') || form.enctype || '').toLowerCase();
    if (enctype === 'multipart/form-data') {
      return true;
    }
    var method = ((submitter && submitter.getAttribute && submitter.getAttribute('formmethod')) ||
      form.getAttribute('method') || 'GET').toUpperCase();
    if (method !== 'GET' && method !== 'POST') {
      return true;
    }
    var rawAction = (submitter && submitter.getAttribute && submitter.getAttribute('formaction')) ||
      form.getAttribute('action') || window.location.href;
    var actionUrl = parseSameOriginUrl(rawAction);
    if (!actionUrl) {
      return true;
    }
    return isBypassedFormPath(actionUrl.pathname);
  }

  document.addEventListener('click', function (event) {
    if (event.defaultPrevented || event.button !== 0 ||
        event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) {
      return;
    }
    var target = event.target;
    var link = target && target.closest ? target.closest('a[href]') : null;
    if (!link || shouldBypassLink(link)) {
      return;
    }
    var parsed = parseSameOriginUrl(link.href);
    if (!parsed) {
      return;
    }
    event.preventDefault();
    navigate(parsed.href, { pushState: true, preserveScroll: false, tileLaunch: claimTileLaunch(link) });
  });

  document.addEventListener('submit', function (event) {
    if (event.defaultPrevented) {
      return;
    }
    var form = event.target;
    var submitter = event.submitter || null;
    if (shouldBypassForm(form, submitter)) {
      return;
    }
    event.preventDefault();
    submitForm(form, submitter);
  });

  /* FERPA-safe hover (65ms debounce) & pointerdown prefetching */
  document.addEventListener('mouseover', function (event) {
    var target = event.target;
    var link = target && target.closest ? target.closest('a[href]') : null;
    if (!link || link === hoverLink) {
      return;
    }
    if (hoverTimer) {
      window.clearTimeout(hoverTimer);
      hoverTimer = null;
    }
    hoverLink = link;
    if (shouldBypassLink(link) || !isSafeToPrefetch(link.href)) {
      return;
    }
    var href = link.href;
    hoverTimer = window.setTimeout(function () {
      hoverTimer = null;
      prefetch(href);
    }, PREFETCH_HOVER_MS);
  });

  document.addEventListener('mouseout', function (event) {
    if (!hoverLink) {
      return;
    }
    var related = event.relatedTarget;
    if (related && hoverLink.contains(related)) {
      return;
    }
    if (hoverTimer) {
      window.clearTimeout(hoverTimer);
      hoverTimer = null;
    }
    hoverLink = null;
  });

  document.addEventListener('pointerdown', function (event) {
    if (event.button !== 0) {
      return;
    }
    var target = event.target;
    var link = target && target.closest ? target.closest('a[href]') : null;
    if (!link || shouldBypassLink(link) || !isSafeToPrefetch(link.href)) {
      return;
    }
    prefetch(link.href);
  });

  /* Debounced live filter search inside GET .b3c-filter forms */
  document.addEventListener('input', function (event) {
    var input = event.target;
    if (!input || input.tagName !== 'INPUT') {
      return;
    }
    if (input.type !== 'search' && input.name !== 'q') {
      return;
    }
    if (input.hasAttribute('data-student-picker-search') || input.hasAttribute('data-quick-jump')) {
      return;
    }
    var form = input.form || (input.closest ? input.closest('form') : null);
    if (!form || !form.classList.contains('b3c-filter')) {
      return;
    }
    var method = (form.getAttribute('method') || 'GET').toUpperCase();
    if (method !== 'GET') {
      return;
    }
    if (form.hasAttribute('data-no-live-filter') ||
        form.hasAttribute('data-no-boost') ||
        (form.closest && form.closest('[data-no-boost]'))) {
      return;
    }
    if (shouldBypassForm(form, null)) {
      return;
    }

    if (liveFilterTimer) {
      window.clearTimeout(liveFilterTimer);
    }
    var focusName = input.name || '';
    liveFilterTimer = window.setTimeout(function () {
      liveFilterTimer = null;
      submitForm(form, null, {
        pushState: false,
        replaceState: true,
        preserveScroll: true,
        savedScrollX: window.scrollX,
        savedScrollY: window.scrollY,
        restoreFocusName: focusName
      });
    }, LIVE_FILTER_DEBOUNCE_MS);
  });

  /* Register the polite route-announcer live region up front so assistive tech observes updates. */
  ensureRouteAnnouncer();

  /* Browser Back / Forward history support */
  try {
    window.history.replaceState({ hydrogenNav: true, url: window.location.href }, '', window.location.href);
  } catch (_err) { /* ignore */ }

  window.addEventListener('popstate', function () {
    navigate(window.location.href, { pushState: false, replaceState: false, preserveScroll: false });
  });

  window.HydrogenNav = {
    navigate: navigate,
    submitForm: submitForm,
    prefetch: prefetch,
    onCleanup: onCleanup
  };
})();
