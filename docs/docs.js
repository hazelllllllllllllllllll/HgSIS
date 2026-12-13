/* Hydrogen SIS documentation portal behaviour. Plain script (no modules, no network), so the page works
   when opened straight from disk over file:// as well as from IIS or nginx. Without JavaScript every
   section still shows; this adds search, persona filters, copy buttons, screenshots and navigation. */
(function () {
  'use strict';

  var doc = document;
  var searchInput = doc.getElementById('doc-search');
  var statusEl = doc.getElementById('search-status');
  var noResults = doc.getElementById('no-results');
  var sections = Array.prototype.slice.call(doc.querySelectorAll('.doc-section'));
  var personaTabs = Array.prototype.slice.call(doc.querySelectorAll('.persona-tab'));
  var treeLinks = Array.prototype.slice.call(doc.querySelectorAll('.tree a[href^="#"]'));
  var railList = doc.getElementById('rail-list');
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

  /* ---- Search + persona filter ---- */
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

  function applyFilters() {
    var query = searchInput ? searchInput.value.trim().toLowerCase() : '';
    var terms = query.split(/\s+/).filter(function (t) { return t.length > 0; });
    var shownSubs = 0;
    var shownSections = 0;

    sections.forEach(function (section) {
      clearMarks(section);
      var subs = Array.prototype.slice.call(section.querySelectorAll('.sub'));
      var sectionPersona = personaMatches(section);
      var header = section.querySelector('header');
      var lede = section.querySelector('.lede');
      var headText = (header ? header.textContent : '') + ' ' + (lede ? lede.textContent : '');
      var headHit = terms.length > 0 && terms.every(function (t) { return headText.toLowerCase().indexOf(t) !== -1; });
      var anySub = false;

      subs.forEach(function (sub) {
        var show = sectionPersona && personaMatches(sub) && (headHit || textMatches(sub, terms));
        sub.classList.toggle('is-filtered-out', !show);
        if (show) {
          anySub = true;
          shownSubs++;
        }
      });

      var showSection = sectionPersona && (anySub || (subs.length === 0 && textMatches(section, terms)) || headHit);
      section.classList.toggle('is-filtered-out', !showSection);
      if (showSection) {
        shownSections++;
        if (terms.length) highlight(section, terms);
      }
    });

    treeLinks.forEach(function (link) {
      var target = doc.getElementById(link.getAttribute('href').slice(1));
      var hidden = !target || target.classList.contains('is-filtered-out') ||
        (target.closest('.doc-section') && target.closest('.doc-section').classList.contains('is-filtered-out'));
      link.parentNode.classList.toggle('is-filtered-out', hidden);
    });

    if (noResults) noResults.hidden = shownSections > 0;
    if (statusEl) {
      if (!terms.length && activePersona === 'all') statusEl.textContent = '';
      else statusEl.textContent = shownSections + (shownSections === 1 ? ' section, ' : ' sections, ') +
        shownSubs + (shownSubs === 1 ? ' topic matches' : ' topics match');
    }
    if (query !== lastQuery && terms.length) {
      var firstHit = doc.querySelector('.doc-section:not(.is-filtered-out) mark.hit');
      if (firstHit && firstHit.scrollIntoView) firstHit.scrollIntoView({ block: 'center' });
    }
    lastQuery = query;
    buildRail();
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
        var first = doc.querySelector('.doc-section:not(.is-filtered-out) .sub:not(.is-filtered-out) h3, .doc-section:not(.is-filtered-out) h2');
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
    var section = currentSectionId ? doc.getElementById(currentSectionId) : sections[0];
    if (!section) return;
    railList.innerHTML = '';
    var heads = section.querySelectorAll('.sub:not(.is-filtered-out) > h3[id], .sub:not(.is-filtered-out)[id] > h3');
    Array.prototype.forEach.call(heads, function (h) {
      var id = h.id || h.parentNode.id;
      var li = doc.createElement('li');
      var a = doc.createElement('a');
      a.href = '#' + id;
      a.textContent = h.textContent.replace(/\s+/g, ' ').trim();
      li.appendChild(a);
      railList.appendChild(li);
    });
    var railTitle = doc.getElementById('rail-section');
    var h2 = section.querySelector('h2');
    if (railTitle && h2) railTitle.textContent = h2.textContent.replace(/\s+/g, ' ').trim();
  }

  function setActive(id) {
    if (id === currentSectionId) return;
    currentSectionId = id;
    treeLinks.forEach(function (link) {
      var on = link.getAttribute('href') === '#' + id;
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
      var visible = entries.filter(function (e) { return e.isIntersecting; });
      if (visible.length) {
        visible.sort(function (a, b) { return a.boundingClientRect.top - b.boundingClientRect.top; });
        setActive(visible[0].target.id);
      }
    }, { rootMargin: '-110px 0px -60% 0px', threshold: 0 });
    sections.forEach(function (s) { observer.observe(s); });
  }
  if (sections[0]) setActive(sections[0].id);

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

  /* ---- Deep link: open a filtered-out target if someone follows a link to it ---- */
  window.addEventListener('hashchange', function () {
    var target = doc.getElementById(location.hash.slice(1));
    if (target && (target.classList.contains('is-filtered-out') ||
        (target.closest('.is-filtered-out')))) {
      if (searchInput) searchInput.value = '';
      activePersona = 'all';
      personaTabs.forEach(function (t) {
        t.setAttribute('aria-pressed', t.getAttribute('data-persona-filter') === 'all' ? 'true' : 'false');
      });
      applyFilters();
      target.scrollIntoView();
    }
  });
}());
