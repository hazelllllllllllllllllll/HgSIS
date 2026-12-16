/* Progressive enhancement for Central Integration Hub filtering.
   All routes work without JavaScript; this script toggles the HTML hidden attribute only
   with zero external network calls, zero inline style mutations, and zero eval. */
(function () {
  'use strict';

  if (window.__hydrogenBound_integrations) {
    if (typeof window.__hydrogenInit_integrations === 'function') {
      window.__hydrogenInit_integrations();
    }
    return;
  }
  window.__hydrogenBound_integrations = true;

  function initIntegrationsFilter() {
    var form = document.querySelector('[data-int-filter]');
    if (!form || form.getAttribute('data-int-filter-bound') === '1') {
      return;
    }

    var qInput = form.querySelector('[data-int-filter-q]');
    var catSelect = form.querySelector('[data-int-filter-cat]');
    var statusSelect = form.querySelector('[data-int-filter-status]');
    var cards = Array.prototype.slice.call(document.querySelectorAll('[data-int-card]'));
    var emptyNote = document.querySelector('[data-int-filter-empty]');
    var sections = Array.prototype.slice.call(document.querySelectorAll('[data-int-section]'));

    if (cards.length === 0) {
      return;
    }
    form.setAttribute('data-int-filter-bound', '1');

  function applyFilter() {
    var query = qInput ? qInput.value.trim().toLowerCase() : '';
    var cat = catSelect ? catSelect.value.trim().toUpperCase() : '';
    var status = statusSelect ? statusSelect.value.trim().toLowerCase() : '';
    var visibleCount = 0;

    cards.forEach(function (card) {
      var search = (card.getAttribute('data-int-search') || '').toLowerCase();
      var cardCat = (card.getAttribute('data-int-category') || '').toUpperCase();
      var cardStatus = (card.getAttribute('data-int-status') || '').toLowerCase();

      var matchQ = !query || search.indexOf(query) !== -1;
      var matchCat = !cat || cardCat === cat;
      var matchStatus = !status || cardStatus === status;
      var show = matchQ && matchCat && matchStatus;

      card.hidden = !show;
      if (show) {
        visibleCount += 1;
      }
    });

    sections.forEach(function (sec) {
      var sectionCards = sec.querySelectorAll('[data-int-card]:not([hidden])');
      sec.hidden = sectionCards.length === 0;
    });

    if (emptyNote) {
      emptyNote.hidden = visibleCount > 0;
    }
  }

  if (qInput) {
    qInput.addEventListener('input', applyFilter);
  }
  if (catSelect) {
    catSelect.addEventListener('change', applyFilter);
  }
  if (statusSelect) {
    statusSelect.addEventListener('change', applyFilter);
  }
  }

  window.__hydrogenInit_integrations = initIntegrationsFilter;
  document.addEventListener('hydrogen:load', initIntegrationsFilter);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initIntegrationsFilter);
  } else {
    initIntegrationsFilter();
  }
})();
