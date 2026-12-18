/* Hydrogen documentation portal behaviour (Hydrogen SIS + Hydrogen LMS Unified Suite). Plain script (no modules,
   no network), so the page works when opened straight from disk over file:// as well as from IIS or nginx. Without
   JavaScript every section still shows; this adds product-mode switching (SIS Only / Unified / LMS Only), search,
   persona filters, copy buttons, screenshots and navigation. */
(function () {
  'use strict';

  var doc = document;
  var searchInput = doc.getElementById('doc-search');
  var statusEl = doc.getElementById('search-status');
  var noResults = doc.getElementById('no-results');
  var modePill = doc.getElementById('mode-pill');
  var sections = Array.prototype.slice.call(doc.querySelectorAll('.doc-section'));
  var personaTabs = Array.prototype.slice.call(doc.querySelectorAll('.persona-tab'));
  var productButtons = Array.prototype.slice.call(doc.querySelectorAll('[data-product-switch]'));
  var treeLinks = Array.prototype.slice.call(doc.querySelectorAll('.tree a[href^="#"]'));
  var railList = doc.getElementById('rail-list');
  var PRODUCT_STORAGE_KEY = 'hydrogen_docs_product';
  var MODE_LABELS = {
    unified: 'Unified Suite: Hydrogen SIS + Hydrogen LMS',
    sis: 'SIS Only: Hydrogen SIS',
    lms: 'LMS Only: Standalone Hydrogen LMS'
  };
  var activeProduct = 'unified';
  var activePersona = 'all';
  var lastQuery = '';

  function onKeyIsTyping(target) {
    if (!target) return false;
    var tag = target.tagName;
    return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || target.isContentEditable;
  }

  /* ---- Keyboard: "/" or Ctrl+K / Cmd+K focuses search, Escape clears it ---- */
  doc.addEventListener('keydown', function (event) {
    var chord = (event.ctrlKey || event.metaKey) && !event.altKey && !event.shiftKey &&
      (event.key === 'k' || event.key === 'K');
    var slash = event.key === '/' && !event.ctrlKey && !event.metaKey && !event.altKey &&
      !onKeyIsTyping(event.target);
    if ((chord || slash) && searchInput) {
      event.preventDefault();
      searchInput.focus();
      searchInput.select();
    }
  });

  /* ---- Highlighting ---- */
  function clearMarks(root) {
    var marks = root.querySelectorAll('mark.hit');
    for (var i = 0; i < marks.length; i++) {
      var mark = marks[i];
      var parent = mark.parentNode;
      parent.replaceChild(doc.createTextNode(mark.textContent), mark);
      parent.normalize();
    }
  }

  function escapeRegExp(text) {
    return text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  }

  function highlight(root, terms) {
    if (!terms.length) return;
    var pattern = new RegExp('(' + terms.map(escapeRegExp).join('|') + ')', 'gi');
    var walker = doc.createTreeWalker(root, NodeFilter.SHOW_TEXT, {
      acceptNode: function (node) {
        if (!node.nodeValue.trim()) return NodeFilter.FILTER_REJECT;
        var p = node.parentNode;
        if (!p || p.closest('script, style, svg, button, .shot-placeholder')) return NodeFilter.FILTER_REJECT;
        return NodeFilter.FILTER_ACCEPT;
      }
    });
    var nodes = [];
    while (walker.nextNode()) nodes.push(walker.currentNode);
    nodes.forEach(function (node) {
      var text = node.nodeValue;
      pattern.lastIndex = 0;
      if (!pattern.test(text)) return;
      pattern.lastIndex = 0;
      var frag = doc.createDocumentFragment();
      var last = 0;
      text.replace(pattern, function (match, _group, offset) {
        if (offset > last) frag.appendChild(doc.createTextNode(text.slice(last, offset)));
        var mark = doc.createElement('mark');
        mark.className = 'hit';
        mark.textContent = match;
        frag.appendChild(mark);
        last = offset + match.length;
        return match;
      });
      if (last < text.length) frag.appendChild(doc.createTextNode(text.slice(last)));
      node.parentNode.replaceChild(frag, node);
    });
  }

  /* ---- Search + product mode + persona filter ---- */
  function normalizeProductMode(mode) {
    var clean = String(mode || '').trim().toLowerCase();
    return clean === 'sis' || clean === 'lms' || clean === 'unified' ? clean : 'unified';
  }

  function readInitialProductMode() {
    var match = /[?&]mode=([^&#]+)/i.exec(window.location.search || '');
    if (match) {
      try {
        var fromQuery = decodeURIComponent(match[1]).trim().toLowerCase();
        if (fromQuery === 'sis' || fromQuery === 'lms' || fromQuery === 'unified') return fromQuery;
      } catch (e) {
        // Ignore malformed query encoding and fall back to storage/default.
      }
    }
    try {
      var saved = window.localStorage && window.localStorage.getItem(PRODUCT_STORAGE_KEY);
      if (saved === 'sis' || saved === 'lms' || saved === 'unified') return saved;
    } catch (e) {
      // Ignore storage access errors in restricted file:// or private browsing contexts.
    }
    return 'unified';
  }

  function productMatches(el) {
    if (!el) return true;
    var attr = el.getAttribute('data-product');
    if (!attr) return true;
    var list = attr.trim().split(/\s+/);
    return list.indexOf(activeProduct) !== -1;
  }

  function personaMatches(el) {
    if (activePersona === 'all') return true;
    var list = (el.getAttribute('data-persona') || '').split(/\s+/);
    return list.indexOf(activePersona) !== -1;
  }

  function textMatches(el, terms) {
    if (!terms.length) return true;
    var text = (el.textContent || '').toLowerCase();
    for (var i = 0; i < terms.length; i++) {
      if (text.indexOf(terms[i]) === -1) return false;
    }
    return true;
  }

  function syncStandaloneProductNodes() {
    var nodes = doc.querySelectorAll('[data-product]');
    for (var i = 0; i < nodes.length; i++) {
      var el = nodes[i];
      if (el.classList.contains('doc-section') || el.classList.contains('sub')) continue;
      if (el.tagName === 'LI' && el.closest('#doc-tree')) continue;
      el.hidden = !productMatches(el);
    }
  }

  function setProductMode(mode, persist) {
    activeProduct = normalizeProductMode(mode);
    doc.documentElement.dataset.productMode = activeProduct;
    productButtons.forEach(function (btn) {
      var on = btn.getAttribute('data-product-switch') === activeProduct;
      btn.setAttribute('aria-pressed', on ? 'true' : 'false');
    });
    if (modePill) modePill.textContent = MODE_LABELS[activeProduct];
    if (persist !== false) {
      try {
        if (window.localStorage) window.localStorage.setItem(PRODUCT_STORAGE_KEY, activeProduct);
      } catch (e) {
        // Ignore storage write errors in restricted contexts.
      }
    }
    syncStandaloneProductNodes();
    applyFilters();
  }

  function applyFilters() {
    var query = searchInput ? searchInput.value.trim().toLowerCase() : '';
    var terms = query.split(/\s+/).filter(function (t) { return t.length > 0; });
    var shownSubs = 0;
    var shownSections = 0;

    sections.forEach(function (section) {
      clearMarks(section);
      var subs = Array.prototype.slice.call(section.querySelectorAll('.sub'));
      var sectionProduct = productMatches(section);
      section.hidden = !sectionProduct;
      if (!sectionProduct) {
        section.classList.remove('is-filtered-out');
        subs.forEach(function (sub) {
          sub.hidden = true;
          sub.classList.remove('is-filtered-out');
        });
        return;
      }

      var sectionPersona = personaMatches(section);
      var header = section.querySelector('header');
      var lede = section.querySelector('.lede');
      var headText = (header ? header.textContent : '') + ' ' + (lede ? lede.textContent : '');
      var headHit = terms.length > 0 && terms.every(function (t) { return headText.toLowerCase().indexOf(t) !== -1; });
      var anySub = false;
      var productSubs = 0;

      subs.forEach(function (sub) {
        var subProduct = productMatches(sub);
        sub.hidden = !subProduct;
        if (!subProduct) {
          sub.classList.remove('is-filtered-out');
          return;
        }
        productSubs++;
        var show = sectionPersona && personaMatches(sub) && (headHit || textMatches(sub, terms));
        sub.classList.toggle('is-filtered-out', !show);
        if (show) {
          anySub = true;
          shownSubs++;
        }
      });

      var showSection = sectionPersona && (anySub || (productSubs === 0 && textMatches(section, terms)) || headHit);
      section.classList.toggle('is-filtered-out', !showSection);
      if (showSection) {
        shownSections++;
        if (terms.length) highlight(section, terms);
      }
    });

    treeLinks.forEach(function (link) {
      var li = link.parentNode;
      var target = doc.getElementById(link.getAttribute('href').slice(1));
      var targetSection = target ? target.closest('.doc-section') : null;
      var hiddenByProduct = !productMatches(li) || !target || target.hidden ||
        (targetSection && targetSection.hidden);
      li.hidden = hiddenByProduct;
      var hiddenByFilter = !hiddenByProduct && (target.classList.contains('is-filtered-out') ||
        (targetSection && targetSection.classList.contains('is-filtered-out')));
      li.classList.toggle('is-filtered-out', hiddenByFilter);
    });

    if (noResults) noResults.hidden = shownSections > 0;
    if (statusEl) {
      if (!terms.length && activePersona === 'all') statusEl.textContent = '';
      else statusEl.textContent = shownSections + (shownSections === 1 ? ' section, ' : ' sections, ') +
        shownSubs + (shownSubs === 1 ? ' topic matches' : ' topics match');
    }
    if (query !== lastQuery && terms.length) {
      var firstHit = doc.querySelector('.doc-section:not([hidden]):not(.is-filtered-out) mark.hit');
      if (firstHit && firstHit.scrollIntoView) firstHit.scrollIntoView({ block: 'center' });
    }
    lastQuery = query;

    var current = currentSectionId ? doc.getElementById(currentSectionId) : null;
    if (!current || current.hidden || current.classList.contains('is-filtered-out')) {
      var firstVisible = doc.querySelector('.doc-section:not([hidden]):not(.is-filtered-out)');
      setActive(firstVisible ? firstVisible.id : null);
    } else {
      buildRail();
    }
  }

  var searchTimer = null;
  if (searchInput) {
    searchInput.addEventListener('input', function () {
      clearTimeout(searchTimer);
      searchTimer = setTimeout(applyFilters, 120);
    });
    searchInput.addEventListener('keydown', function (event) {
      if (event.key === 'Escape') {
        searchInput.value = '';
        applyFilters();
      } else if (event.key === 'Enter') {
        event.preventDefault();
        applyFilters();
        var first = doc.querySelector('.doc-section:not([hidden]):not(.is-filtered-out) .sub:not([hidden]):not(.is-filtered-out) h3, .doc-section:not([hidden]):not(.is-filtered-out) h2');
        if (first) {
          first.setAttribute('tabindex', '-1');
          first.focus();
        }
      }
    });
  }

  personaTabs.forEach(function (tab) {
    tab.addEventListener('click', function () {
      activePersona = tab.getAttribute('data-persona-filter') || 'all';
      personaTabs.forEach(function (t) { t.setAttribute('aria-pressed', t === tab ? 'true' : 'false'); });
      applyFilters();
    });
  });

  productButtons.forEach(function (btn) {
    btn.addEventListener('click', function () {
      setProductMode(btn.getAttribute('data-product-switch') || 'unified', true);
    });
  });

  /* ---- Mobile navigation toggle ---- */
  var navToggle = doc.getElementById('nav-toggle');
  var tree = doc.getElementById('doc-tree');
  function syncNavForWidth() {
    if (!navToggle || !tree) return;
    var narrow = window.matchMedia('(max-width: 860px)').matches;
    if (narrow && navToggle.getAttribute('aria-expanded') !== 'true') tree.classList.add('is-collapsed');
    if (!narrow) tree.classList.remove('is-collapsed');
  }
  if (navToggle && tree) {
    navToggle.addEventListener('click', function () {
      var open = navToggle.getAttribute('aria-expanded') === 'true';
      navToggle.setAttribute('aria-expanded', open ? 'false' : 'true');
      tree.classList.toggle('is-collapsed', open);
    });
    tree.addEventListener('click', function (event) {
      if (event.target.closest('a') && window.matchMedia('(max-width: 860px)').matches) {
        navToggle.setAttribute('aria-expanded', 'false');
        tree.classList.add('is-collapsed');
      }
    });
    window.addEventListener('resize', syncNavForWidth);
    syncNavForWidth();
  }

  /* ---- Active section tracking + "On this page" rail ---- */
  var currentSectionId = null;
  function buildRail() {
    if (!railList) return;
    var section = currentSectionId ? doc.getElementById(currentSectionId) :
      doc.querySelector('.doc-section:not([hidden]):not(.is-filtered-out)');
    railList.innerHTML = '';
    var railTitle = doc.getElementById('rail-section');
    if (!section || section.hidden || section.classList.contains('is-filtered-out')) {
      if (railTitle) railTitle.textContent = 'Current section';
      return;
    }
    var heads = section.querySelectorAll('.sub:not([hidden]):not(.is-filtered-out) > h3[id], .sub:not([hidden]):not(.is-filtered-out)[id] > h3');
    Array.prototype.forEach.call(heads, function (h) {
      var id = h.id || h.parentNode.id;
      var li = doc.createElement('li');
      var a = doc.createElement('a');
      a.href = '#' + id;
      a.textContent = h.textContent.replace(/\s+/g, ' ').trim();
      li.appendChild(a);
      railList.appendChild(li);
    });
    var h2 = section.querySelector('h2');
    if (railTitle && h2) railTitle.textContent = h2.textContent.replace(/\s+/g, ' ').trim();
  }

  function setActive(id) {
    if (id === currentSectionId) {
      buildRail();
      return;
    }
    currentSectionId = id;
    treeLinks.forEach(function (link) {
      var on = !!id && link.getAttribute('href') === '#' + id;
      link.classList.toggle('is-active', on);
      if (on) {
        link.setAttribute('aria-current', 'true');
        // Keep the active entry visible inside the scrolling tree without moving the page.
        var treeBox = tree && tree.getBoundingClientRect();
        var linkBox = link.getBoundingClientRect();
        if (treeBox && (linkBox.top < treeBox.top || linkBox.bottom > treeBox.bottom)) {
          tree.scrollTop += linkBox.top - treeBox.top - 40;
        }
      }
      else link.removeAttribute('aria-current');
    });
    buildRail();
  }

  if ('IntersectionObserver' in window) {
    var observer = new IntersectionObserver(function (entries) {
      var visible = entries.filter(function (e) {
        return e.isIntersecting && !e.target.hidden && !e.target.classList.contains('is-filtered-out');
      });
      if (visible.length) {
        visible.sort(function (a, b) { return a.boundingClientRect.top - b.boundingClientRect.top; });
        setActive(visible[0].target.id);
      }
    }, { rootMargin: '-110px 0px -60% 0px', threshold: 0 });
    sections.forEach(function (s) { observer.observe(s); });
  }

  /* ---- Copy buttons on every code block ---- */
  function copyText(text, done) {
    function fallback() {
      var area = doc.createElement('textarea');
      area.value = text;
      area.setAttribute('readonly', '');
      area.style.position = 'fixed';
      area.style.top = '-1000px';
      doc.body.appendChild(area);
      area.select();
      var ok = false;
      try { ok = doc.execCommand('copy'); } catch (e) { ok = false; }
      doc.body.removeChild(area);
      done(ok);
    }
    if (navigator.clipboard && window.isSecureContext) {
      navigator.clipboard.writeText(text).then(function () { done(true); }, fallback);
    } else {
      fallback();
    }
  }

  Array.prototype.forEach.call(doc.querySelectorAll('.codeblock'), function (block) {
    var pre = block.querySelector('pre');
    var head = block.querySelector('.codeblock-head');
    if (!pre || !head) return;
    var btn = doc.createElement('button');
    btn.type = 'button';
    btn.className = 'copy-btn';
    btn.textContent = 'Copy';
    var label = head.textContent.trim();
    btn.setAttribute('aria-label', 'Copy ' + (label || 'code'));
    btn.addEventListener('click', function () {
      copyText(pre.innerText.replace(/\n$/, ''), function (ok) {
        btn.textContent = ok ? 'Copied' : 'Press Ctrl+C';
        btn.classList.toggle('is-copied', ok);
        if (!ok) {
          var range = doc.createRange();
          range.selectNodeContents(pre);
          var sel = window.getSelection();
          sel.removeAllRanges();
          sel.addRange(range);
        }
        setTimeout(function () {
          btn.textContent = 'Copy';
          btn.classList.remove('is-copied');
        }, 1800);
      });
    });
    head.appendChild(btn);
  });

  /* ---- Screenshots: placeholder until the PNG really loads, then click to zoom ---- */
  var lightbox = doc.getElementById('lightbox');
  var lightboxImg = lightbox ? lightbox.querySelector('img') : null;
  var lightboxCaption = doc.getElementById('lightbox-caption');
  var lightboxClose = lightbox ? lightbox.querySelector('button') : null;
  var lastFocus = null;

  function openLightbox(img, caption) {
    if (!lightbox || !lightboxImg) return;
    lastFocus = doc.activeElement;
    lightboxImg.src = img.currentSrc || img.src;
    lightboxImg.alt = img.alt;
    if (lightboxCaption) lightboxCaption.textContent = caption;
    lightbox.hidden = false;
    if (lightboxClose) lightboxClose.focus();
  }

  function closeLightbox() {
    if (!lightbox || lightbox.hidden) return;
    lightbox.hidden = true;
    lightboxImg.removeAttribute('src');
    if (lastFocus && lastFocus.focus) lastFocus.focus();
  }

  if (lightbox) {
    lightbox.addEventListener('click', function (event) {
      if (event.target === lightbox || event.target === lightboxClose) closeLightbox();
    });
    doc.addEventListener('keydown', function (event) {
      if (event.key === 'Escape') closeLightbox();
      if (event.key === 'Tab' && !lightbox.hidden) {
        event.preventDefault();
        if (lightboxClose) lightboxClose.focus();
      }
    });
  }

  Array.prototype.forEach.call(doc.querySelectorAll('figure.doc-shot'), function (fig) {
    var img = fig.querySelector('img');
    if (!img) return;
    var caption = fig.querySelector('figcaption');
    function captured() {
      if (img.naturalWidth > 0) {
        fig.classList.add('is-captured');
        fig.classList.remove('is-missing');
        img.setAttribute('tabindex', '0');
        img.setAttribute('role', 'button');
        img.setAttribute('aria-label', img.alt + ' (open full size)');
      }
    }
    function missing() {
      fig.classList.add('is-missing');
    }
    img.addEventListener('load', captured);
    img.addEventListener('error', missing);
    if (img.complete) {
      if (img.naturalWidth > 0) captured();
      else if (img.getAttribute('src')) missing();
    }
    function zoom() {
      if (!fig.classList.contains('is-captured')) return;
      var parts = caption ? Array.prototype.map.call(caption.children, function (c) {
        return c.textContent.replace(/\s+/g, ' ').trim();
      }) : [];
      openLightbox(img, parts.join(' · '));
    }
    img.addEventListener('click', zoom);
    img.addEventListener('keydown', function (event) {
      if (event.key === 'Enter' || event.key === ' ') {
        event.preventDefault();
        zoom();
      }
    });
  });

  /* ---- Print / Export ---- */
  var printBtn = doc.getElementById('print-btn');
  if (printBtn) {
    printBtn.addEventListener('click', function () {
      window.print();
    });
  }

  /* ---- Deep link: auto-reveal targets hidden by mode, persona or search ---- */
  function revealHashTarget(hash, forceScroll) {
    var id = String(hash || '').replace(/^#/, '');
    if (!id) return;
    var target = doc.getElementById(id);
    if (!target) return;

    var hiddenByProduct = target.hidden || !!target.closest('[hidden]');
    var hiddenByFilter = target.classList.contains('is-filtered-out') || !!target.closest('.is-filtered-out');

    if (hiddenByProduct && activeProduct !== 'unified') {
      setProductMode('unified', false);
      hiddenByFilter = target.classList.contains('is-filtered-out') || !!target.closest('.is-filtered-out');
    }
    if (hiddenByFilter) {
      if (searchInput) searchInput.value = '';
      activePersona = 'all';
      personaTabs.forEach(function (t) {
        t.setAttribute('aria-pressed', t.getAttribute('data-persona-filter') === 'all' ? 'true' : 'false');
      });
      applyFilters();
    }
    if (hiddenByProduct || hiddenByFilter || forceScroll) {
      var parentSection = target.closest('.doc-section');
      if (parentSection) setActive(parentSection.id);
      if (target.scrollIntoView) {
        target.scrollIntoView({ block: 'start' });
      }
    }
  }

  window.addEventListener('hashchange', function () {
    revealHashTarget(location.hash, false);
  });

  doc.addEventListener('click', function (event) {
    var link = event.target.closest('a[href^="#"]');
    if (!link) return;
    var href = link.getAttribute('href');
    if (href && href.length > 1) revealHashTarget(href, false);
  });

  /* ---- Initialize active product mode and honor initial deep-link anchor ---- */
  setProductMode(readInitialProductMode(), false);
  if (location.hash) {
    revealHashTarget(location.hash, true);
    window.addEventListener('load', function () {
      revealHashTarget(location.hash, true);
    });
  }
}());
