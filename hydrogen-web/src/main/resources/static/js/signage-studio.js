/* 3-Pane Visual Slide Studio for Hallway TV Signage.
   Pure DOM creation (createElement + textContent), discrete CSS grid/theme classes,
   and strict CSP-safe soft-navigation lifecycle. */
(function () {
  'use strict';

  if (window.__sgStudioBound) {
    if (typeof window.__sgStudioBoot === 'function') {
      window.__sgStudioBoot();
    }
    return;
  }
  window.__sgStudioBound = true;

  var BG_PRESET_MAP = {
    '#111827': 'sg-bg-charcoal',
    '#1B365D': 'sg-bg-navy',
    '#0072C6': 'sg-bg-blue',
    '#1A5C38': 'sg-bg-green',
    '#4A2474': 'sg-bg-purple',
    '#262626': 'sg-bg-slate',
    '#FFFFFF': 'sg-bg-white',
    '#F4F4F4': 'sg-bg-paper'
  };

  var ALL_BG_CLASSES = [
    'sg-bg-charcoal', 'sg-bg-navy', 'sg-bg-blue', 'sg-bg-green',
    'sg-bg-purple', 'sg-bg-slate', 'sg-bg-white', 'sg-bg-paper'
  ];

  var ACCENT_PRESET_MAP = {
    '#0072C6': 'sg-accent-blue',
    '#1B365D': 'sg-accent-navy',
    '#2B579A': 'sg-accent-indigo',
    '#107C10': 'sg-accent-green',
    '#9A5B00': 'sg-accent-amber',
    '#C50F1F': 'sg-accent-red',
    '#5C2D91': 'sg-accent-purple',
    '#647687': 'sg-accent-slate'
  };

  var ELEMENT_DEFAULTS = {
    heading: { w: 10, h: 2, title: 'Schoolwide Headline', body: 'Subtitle or event date and time', align: 'left', accentColor: '#0072C6' },
    text: { w: 6, h: 3, title: 'Information Card', body: 'Add details for students, families, and visitors.', align: 'left', accentColor: '#1B365D' },
    image: { w: 6, h: 4, title: 'Campus Photo', body: '', align: 'center', accentColor: null, imageUrl: '' },
    qr: { w: 3, h: 4, title: 'Scan for Info', body: 'Open on your phone', align: 'center', accentColor: '#0072C6', qrUrl: '/sign-in' },
    countdown: { w: 4, h: 3, title: 'Upcoming Event', body: 'Countdown to campus milestone', align: 'center', accentColor: '#5C2D91', targetIsoDate: '' },
    widget_bell_schedule: { w: 6, h: 4, title: 'Bell Schedule & Countdown', body: '', align: 'left', accentColor: '#0072C6' },
    widget_announcements: { w: 6, h: 4, title: 'Campus Announcements', body: '', align: 'left', accentColor: '#1B365D' },
    widget_cafeteria_menu: { w: 6, h: 4, title: "Today's Cafeteria Menu", body: '', align: 'left', accentColor: '#9A5B00' },
    widget_pbis_points: { w: 6, h: 4, title: 'School Spirit & PBIS Points', body: '', align: 'left', accentColor: '#0072C6' },
    widget_honor_roll: { w: 6, h: 4, title: 'Honor Roll Spotlight', body: '', align: 'left', accentColor: '#107C10' },
    widget_athletics: { w: 6, h: 4, title: 'Athletics Programs', body: '', align: 'left', accentColor: '#2B579A' },
    widget_bus_dismissal: { w: 6, h: 4, title: 'Bus & Dismissal Routes', body: '', align: 'left', accentColor: '#9A5B00' },
    widget_attendance_stat: { w: 6, h: 4, title: 'Daily Attendance Goal', body: '', align: 'left', accentColor: '#107C10' }
  };

  var TEMPLATE_LABELS = {
    dashboard_2x2: 'Today on Campus',
    hero_poster: 'Campus Spotlight',
    split_live: 'PBIS & Honor Roll',
    full_photo: 'Photo Feature',
    canvas: 'New Slide'
  };

  var activeCleanup = null;

  function parseJsonSafe(raw, fallback) {
    if (!raw) {
      return fallback;
    }
    try {
      return JSON.parse(raw);
    } catch (_err) {
      return fallback;
    }
  }

  function clearChildren(node) {
    while (node.firstChild) {
      node.removeChild(node.firstChild);
    }
  }

  function el(tag, className, text) {
    var node = document.createElement(tag);
    if (className) {
      node.className = className;
    }
    if (text !== undefined && text !== null) {
      node.textContent = String(text);
    }
    return node;
  }

  function clamp(val, min, max) {
    var num = parseInt(val, 10);
    if (isNaN(num)) {
      return min;
    }
    return Math.max(min, Math.min(max, num));
  }

  function bgClassFor(hex) {
    if (!hex) {
      return 'sg-bg-charcoal';
    }
    var key = String(hex).trim().toUpperCase();
    return BG_PRESET_MAP[key] || 'sg-bg-charcoal';
  }

  function accentClassFor(hex) {
    if (!hex) {
      return 'sg-accent-none';
    }
    var key = String(hex).trim().toUpperCase();
    return ACCENT_PRESET_MAP[key] || 'sg-accent-blue';
  }

  function pctStepClass(current, goal) {
    var safeGoal = goal > 0 ? goal : 100;
    var raw = Math.max(0, Math.min(100, Math.round((current / safeGoal) * 100)));
    var step = Math.round(raw / 10) * 10;
    return 'sg-pct-' + String(step);
  }

  function formatNow12h() {
    var now = new Date();
    var hours = now.getHours();
    var mins = now.getMinutes();
    var suffix = hours >= 12 ? 'PM' : 'AM';
    var h12 = hours % 12;
    if (h12 === 0) {
      h12 = 12;
    }
    return String(h12) + ':' + (mins < 10 ? '0' : '') + String(mins) + ' ' + suffix;
  }

  function computeCountdownParts(isoDate) {
    if (!isoDate || !/^\d{4}-\d{2}-\d{2}$/.test(isoDate)) {
      return null;
    }
    var parts = isoDate.split('-');
    var target = new Date(parseInt(parts[0], 10), parseInt(parts[1], 10) - 1, parseInt(parts[2], 10), 8, 0, 0);
    var diffMs = target.getTime() - Date.now();
    if (diffMs <= 0) {
      return { days: 0, hours: 0, passed: true };
    }
    var totalHours = Math.floor(diffMs / 3600000);
    var days = Math.floor(totalHours / 24);
    var hours = totalHours % 24;
    return { days: days, hours: hours, passed: false };
  }

  function isSlideScheduled(slide, todayIso) {
    if (!slide || !slide.enabled) {
      return 'Off';
    }
    if (slide.publishStartOn && todayIso && slide.publishStartOn > todayIso) {
      return 'Scheduled';
    }
    if (slide.publishEndOn && todayIso && slide.publishEndOn < todayIso) {
      return 'Ended';
    }
    return 'Live';
  }

  function normalizeSlide(raw) {
    var elements = Array.isArray(raw.elements) ? raw.elements.map(normalizeElement) : [];
    return {
      id: Number(raw.id),
      deckId: Number(raw.deckId),
      title: raw.title || 'Untitled Slide',
      layoutTemplate: raw.layoutTemplate || 'canvas',
      backgroundColor: raw.backgroundColor || '#111827',
      textTheme: raw.textTheme === 'dark' ? 'dark' : 'light',
      durationSeconds: clamp(raw.durationSeconds || 15, 5, 180),
      sortOrder: Number(raw.sortOrder || 0),
      enabled: raw.enabled !== false,
      publishStartOn: raw.publishStartOn || '',
      publishEndOn: raw.publishEndOn || '',
      elements: elements
    };
  }

  function normalizeTextSize(val) {
    return (val === 'sm' || val === 'lg' || val === 'xl') ? val : 'md';
  }

  function sizeBadgeLabel(val) {
    switch (normalizeTextSize(val)) {
      case 'sm': return 'S';
      case 'lg': return 'L';
      case 'xl': return 'XL';
      default: return 'M';
    }
  }

  function normalizeElement(raw, idx) {
    var x = clamp(raw.x, 0, 10);
    var y = clamp(raw.y, 0, 7);
    var w = clamp(raw.w || 4, 2, 12 - x);
    var h = clamp(raw.h || 2, 1, 8 - y);
    return {
      id: raw.id || ('el-' + String((idx || 0) + 1)),
      kind: raw.kind || 'text',
      x: x,
      y: y,
      w: w,
      h: h,
      title: raw.title || '',
      body: raw.body || '',
      align: raw.align === 'center' || raw.align === 'right' ? raw.align : 'left',
      textSize: normalizeTextSize(raw.textSize),
      accentColor: raw.accentColor || '',
      imageUrl: raw.imageUrl || '',
      qrUrl: raw.qrUrl || '',
      targetIsoDate: raw.targetIsoDate || ''
    };
  }

  function buildQrVisualGrid() {
    var grid = el('div', 'sg-qr-matrix');
    grid.setAttribute('aria-hidden', 'true');
    var pattern = [
      1, 1, 1, 0, 1, 1, 1,
      1, 0, 1, 1, 1, 0, 1,
      1, 1, 1, 0, 1, 1, 1,
      0, 1, 0, 1, 0, 1, 0,
      1, 1, 1, 1, 0, 1, 1,
      1, 0, 1, 0, 1, 0, 1,
      1, 1, 1, 0, 1, 1, 0
    ];
    for (var i = 0; i < pattern.length; i++) {
      grid.appendChild(el('span', pattern[i] ? 'sg-qr-cell is-on' : 'sg-qr-cell'));
    }
    return grid;
  }

  function renderBlockBody(container, block, liveData) {
    var kind = block.kind;
    if (kind === 'heading') {
      container.appendChild(el('h3', 'sg-blk-heading', block.title || 'Headline'));
      if (block.body) {
        container.appendChild(el('p', 'sg-blk-sub', block.body));
      }
      return;
    }

    if (kind === 'text') {
      if (block.title) {
        container.appendChild(el('h3', 'sg-blk-title', block.title));
      }
      container.appendChild(el('p', 'sg-blk-copy', block.body || 'Click to edit text block content.'));
      return;
    }

    if (kind === 'image') {
      var mediaWrap = el('div', 'sg-blk-media');
      var safeSrc = block.imageUrl ? String(block.imageUrl).trim() : '';
      if (safeSrc && ((safeSrc.indexOf('/') === 0 && safeSrc.indexOf('//') !== 0) || safeSrc.indexOf('data:image/') === 0)) {
        var img = document.createElement('img');
        img.className = 'sg-blk-img';
        img.alt = block.title || 'Slide image';
        img.src = safeSrc;
        mediaWrap.appendChild(img);
      } else {
        var placeholder = el('div', 'sg-blk-img-placeholder');
        placeholder.appendChild(el('strong', '', block.title || 'Image Block'));
        placeholder.appendChild(el('span', '', safeSrc ? 'Image URL configured' : 'Set an Image URL in the Inspector'));
        mediaWrap.appendChild(placeholder);
      }
      container.appendChild(mediaWrap);
      return;
    }

    if (kind === 'qr') {
      var qrRow = el('div', 'sg-blk-qr');
      qrRow.appendChild(buildQrVisualGrid());
      var qrMeta = el('div', 'sg-blk-qr__meta');
      qrMeta.appendChild(el('strong', 'sg-blk-title', block.title || 'Scan QR Code'));
      if (block.body) {
        qrMeta.appendChild(el('p', 'sg-blk-small', block.body));
      }
      qrMeta.appendChild(el('code', 'sg-blk-url', block.qrUrl || '/sign-in'));
      qrRow.appendChild(qrMeta);
      container.appendChild(qrRow);
      return;
    }

    if (kind === 'countdown') {
      container.appendChild(el('h3', 'sg-blk-title', block.title || 'Countdown'));
      var cd = computeCountdownParts(block.targetIsoDate);
      if (!cd) {
        container.appendChild(el('p', 'sg-blk-small', 'Choose a target date in the Inspector'));
      } else if (cd.passed) {
        container.appendChild(el('div', 'sg-blk-big b3c-num', 'Today!'));
      } else {
        var cdRow = el('div', 'sg-cd-row');
        var dBox = el('div', 'sg-cd-box');
        dBox.appendChild(el('span', 'sg-cd-num b3c-num', cd.days));
        dBox.appendChild(el('span', 'sg-cd-lbl', 'Days'));
        var hBox = el('div', 'sg-cd-box');
        hBox.appendChild(el('span', 'sg-cd-num b3c-num', cd.hours));
        hBox.appendChild(el('span', 'sg-cd-lbl', 'Hours'));
        cdRow.appendChild(dBox);
        cdRow.appendChild(hBox);
        container.appendChild(cdRow);
      }
      if (block.body) {
        container.appendChild(el('p', 'sg-blk-small', block.body));
      }
      return;
    }

    if (kind === 'widget_bell_schedule') {
      var bell = liveData && liveData.bellSchedule ? liveData.bellSchedule : null;
      var head = el('div', 'sg-w-head');
      head.appendChild(el('h3', 'sg-blk-title', block.title || 'Bell Schedule'));
      head.appendChild(el('span', 'sg-w-tag', bell && bell.scheduleName ? bell.scheduleName : 'Regular'));
      container.appendChild(head);
      if (bell && bell.currentPeriodName) {
        var nowLine = el('div', 'sg-w-highlight');
        nowLine.appendChild(el('strong', '', 'Now: ' + bell.currentPeriodName));
        if (bell.minutesRemaining !== null && bell.minutesRemaining !== undefined) {
          nowLine.appendChild(el('span', 'b3c-num', String(bell.minutesRemaining) + ' min left'));
        }
        container.appendChild(nowLine);
      } else if (bell && bell.nextPeriodName) {
        var nextLine = el('div', 'sg-w-highlight');
        nextLine.appendChild(el('strong', '', 'Next: ' + bell.nextPeriodName));
        if (bell.nextStartsAt) {
          nextLine.appendChild(el('span', 'b3c-num', bell.nextStartsAt));
        }
        container.appendChild(nextLine);
      }
      var periods = bell && Array.isArray(bell.periods) ? bell.periods : [];
      if (periods.length > 0) {
        var list = el('ul', 'sg-w-list');
        var limit = Math.min(periods.length, 5);
        for (var p = 0; p < limit; p++) {
          var slot = periods[p];
          var li = el('li', slot.current ? 'sg-w-row is-current' : 'sg-w-row');
          li.appendChild(el('span', 'sg-w-row__main', slot.name || ('Period ' + slot.periodNumber)));
          li.appendChild(el('span', 'sg-w-row__meta b3c-num', (slot.startsAt || '') + ' – ' + (slot.endsAt || '')));
          list.appendChild(li);
        }
        container.appendChild(list);
      } else {
        container.appendChild(el('p', 'sg-blk-small', 'No active bell schedule periods configured yet.'));
      }
      return;
    }

    if (kind === 'widget_announcements') {
      var anns = liveData && Array.isArray(liveData.announcements) ? liveData.announcements : [];
      container.appendChild(el('h3', 'sg-blk-title', block.title || 'Campus Announcements'));
      if (anns.length === 0) {
        container.appendChild(el('p', 'sg-blk-small', 'Published school broadcasts appear here automatically.'));
      } else {
        var aList = el('ul', 'sg-w-list');
        var aLim = Math.min(anns.length, 3);
        for (var a = 0; a < aLim; a++) {
          var item = anns[a];
          var aLi = el('li', 'sg-w-card');
          aLi.appendChild(el('strong', 'sg-w-card__title', item.title || 'Announcement'));
          if (item.body) {
            aLi.appendChild(el('p', 'sg-w-card__body', item.body));
          }
          aList.appendChild(aLi);
        }
        container.appendChild(aList);
      }
      return;
    }

    if (kind === 'widget_cafeteria_menu') {
      var menu = liveData && liveData.cafeteriaMenu ? liveData.cafeteriaMenu : null;
      var mHead = el('div', 'sg-w-head');
      mHead.appendChild(el('h3', 'sg-blk-title', block.title || "Today's Cafeteria Menu"));
      if (menu && menu.serviceDate) {
        mHead.appendChild(el('span', 'sg-w-tag b3c-num', menu.serviceDate));
      }
      container.appendChild(mHead);
      var mItems = menu && Array.isArray(menu.items) ? menu.items : [];
      if (mItems.length === 0) {
        container.appendChild(el('p', 'sg-blk-small', 'Cafeteria menu items will populate from the daily cycle.'));
      } else {
        var mList = el('ul', 'sg-w-list');
        var mLim = Math.min(mItems.length, 5);
        for (var m = 0; m < mLim; m++) {
          var mi = mItems[m];
          var mLi = el('li', 'sg-w-row');
          mLi.appendChild(el('span', 'sg-w-row__main', mi.name || 'Menu option'));
          mLi.appendChild(el('span', 'sg-w-tag', mi.mealPeriod || 'Lunch'));
          mList.appendChild(mLi);
        }
        container.appendChild(mList);
      }
      return;
    }

    if (kind === 'widget_pbis_points') {
      var pbis = liveData && liveData.pbis ? liveData.pbis : null;
      var totalPts = pbis ? (pbis.schoolTotalPoints || 0) : 0;
      var goalPts = pbis ? (pbis.schoolGoalPoints || 500) : 500;
      container.appendChild(el('h3', 'sg-blk-title', block.title || 'PBIS Points Standings'));
      var pBig = el('div', 'sg-w-stat-row');
      pBig.appendChild(el('span', 'sg-blk-big b3c-num', String(totalPts)));
      pBig.appendChild(el('span', 'sg-blk-small b3c-num', '/ ' + String(goalPts) + ' goal'));
      container.appendChild(pBig);

      var track = el('div', 'sg-progress-track');
      track.appendChild(el('div', 'sg-progress-fill ' + pctStepClass(totalPts, goalPts)));
      container.appendChild(track);

      var grades = pbis && Array.isArray(pbis.byGrade) ? pbis.byGrade : [];
      if (grades.length > 0) {
        var gList = el('ul', 'sg-w-list');
        var gLim = Math.min(grades.length, 4);
        for (var g = 0; g < gLim; g++) {
          var gr = grades[g];
          var gLi = el('li', 'sg-w-row');
          gLi.appendChild(el('span', 'sg-w-row__main', 'Grade ' + (gr.gradeLevel || 'All')));
          gLi.appendChild(el('span', 'sg-w-row__meta b3c-num', String(gr.totalPoints || 0) + ' pts'));
          gList.appendChild(gLi);
        }
        container.appendChild(gList);
      }
      return;
    }

    if (kind === 'widget_honor_roll') {
      var hr = liveData && liveData.honorRoll ? liveData.honorRoll : null;
      var hrHead = el('div', 'sg-w-head');
      hrHead.appendChild(el('h3', 'sg-blk-title', block.title || 'Honor Roll Spotlight'));
      hrHead.appendChild(el('span', 'sg-w-tag', 'FERPA Safe'));
      container.appendChild(hrHead);
      var entries = hr && Array.isArray(hr.entries) ? hr.entries : [];
      if (entries.length === 0) {
        container.appendChild(el('p', 'sg-blk-small', 'Eligible students (excluding directory opt-outs) appear here.'));
      } else {
        var chips = el('div', 'sg-hr-grid');
        var hLim = Math.min(entries.length, 8);
        for (var h = 0; h < hLim; h++) {
          var en = entries[h];
          var chip = el('span', 'sg-hr-chip');
          chip.appendChild(el('strong', '', en.displayName || 'Student'));
          if (en.gradeLevel) {
            chip.appendChild(el('span', 'sg-hr-grade', 'Gr ' + en.gradeLevel));
          }
          chips.appendChild(chip);
        }
        container.appendChild(chips);
      }
      if (hr && hr.suppressedOptOutCount > 0) {
        container.appendChild(el('p', 'sg-blk-micro', String(hr.suppressedOptOutCount) + ' opt-out / protected student(s) excluded'));
      }
      return;
    }

    if (kind === 'widget_athletics') {
      var ath = liveData && Array.isArray(liveData.athletics) ? liveData.athletics : [];
      container.appendChild(el('h3', 'sg-blk-title', block.title || 'Athletics Programs'));
      if (ath.length === 0) {
        container.appendChild(el('p', 'sg-blk-small', 'Active athletic seasons and teams appear here.'));
      } else {
        var athList = el('ul', 'sg-w-list');
        var athLim = Math.min(ath.length, 5);
        for (var ai = 0; ai < athLim; ai++) {
          var prog = ath[ai];
          var athLi = el('li', 'sg-w-row');
          athLi.appendChild(el('span', 'sg-w-row__main', prog.programName || 'Sport'));
          athLi.appendChild(el('span', 'sg-w-row__meta', (prog.levelLabel || '') + (prog.seasonName ? ' · ' + prog.seasonName : '')));
          athList.appendChild(athLi);
        }
        container.appendChild(athList);
      }
      return;
    }

    if (kind === 'widget_bus_dismissal') {
      var buses = liveData && Array.isArray(liveData.buses) ? liveData.buses : [];
      container.appendChild(el('h3', 'sg-blk-title', block.title || 'Bus & Dismissal Routes'));
      if (buses.length === 0) {
        container.appendChild(el('p', 'sg-blk-small', 'Active PM and AM bus routes appear here.'));
      } else {
        var bList = el('ul', 'sg-w-list');
        var bLim = Math.min(buses.length, 6);
        for (var bi = 0; bi < bLim; bi++) {
          var bus = buses[bi];
          var bLi = el('li', 'sg-w-row');
          bLi.appendChild(el('span', 'sg-w-tag b3c-num', 'Bus ' + (bus.busNumber || bus.routeCode || '')));
          bLi.appendChild(el('span', 'sg-w-row__main', bus.routeName || bus.routeCode || 'Route'));
          bList.appendChild(bLi);
        }
        container.appendChild(bList);
      }
      return;
    }

    if (kind === 'widget_attendance_stat') {
      var att = liveData && liveData.attendance ? liveData.attendance : null;
      container.appendChild(el('h3', 'sg-blk-title', block.title || 'Daily Attendance Goal'));
      var pctText = att && att.presentPercent !== undefined && att.presentPercent !== null
        ? String(att.presentPercent) + '%'
        : '96.0%';
      var goalText = att && att.goalPercent !== undefined && att.goalPercent !== null
        ? String(att.goalPercent) + '%'
        : '95.0%';
      var statRow = el('div', 'sg-w-stat-row');
      statRow.appendChild(el('span', 'sg-blk-big b3c-num', pctText));
      statRow.appendChild(el('span', att && att.metGoal ? 'sg-w-tag sg-w-tag--ok' : 'sg-w-tag', att && att.metGoal ? 'Goal Met' : 'Goal ' + goalText));
      container.appendChild(statRow);
      var attNum = att && att.presentPercent ? Number(att.presentPercent) : 96;
      var attTrack = el('div', 'sg-progress-track');
      attTrack.appendChild(el('div', 'sg-progress-fill ' + pctStepClass(attNum, 100)));
      container.appendChild(attTrack);
      container.appendChild(el('p', 'sg-blk-small', 'Target: ' + goalText + (att && att.asOfDate ? ' · As of ' + att.asOfDate : '')));
      return;
    }

    container.appendChild(el('h3', 'sg-blk-title', block.title || 'Slide Block'));
    if (block.body) {
      container.appendChild(el('p', 'sg-blk-copy', block.body));
    }
  }

  function initStudio(root) {
    var deckId = Number(root.getAttribute('data-deck-id') || 0);
    var todayIso = root.getAttribute('data-today') || '';
    var csrfToken = root.getAttribute('data-csrf-token') || '';
    var csrfHeader = root.getAttribute('data-csrf-header') || 'X-CSRF-TOKEN';
    var csrfParam = root.getAttribute('data-csrf-param') || '_csrf';

    var slidesRaw = parseJsonSafe(root.getAttribute('data-slides-json'), []);
    var branding = parseJsonSafe(root.getAttribute('data-branding-json'), {});
    var liveData = parseJsonSafe(root.getAttribute('data-live-json'), {});

    var state = {
      slides: Array.isArray(slidesRaw) ? slidesRaw.map(normalizeSlide) : [],
      activeSlideId: Number(root.getAttribute('data-active-slide-id') || 0),
      selectedElId: null,
      dirty: false,
      saving: false,
      showGrid: true,
      presentMode: false,
      presentAutoPlay: false
    };

    if (!state.slides.some(function (s) { return s.id === state.activeSlideId; })) {
      state.activeSlideId = state.slides.length > 0 ? state.slides[0].id : 0;
    }

    var filmstripList = root.querySelector('[data-sg-filmstrip-list]');
    var stageEl = root.querySelector('[data-sg-stage]');
    var stageBodyEl = root.querySelector('[data-sg-stage-body]');
    var canvasEl = root.querySelector('[data-sg-canvas]');
    var gridGuidesEl = root.querySelector('[data-sg-grid-guides]');
    var stageTitleEl = root.querySelector('[data-sg-stage-title]');
    var slideCountEl = document.querySelector('[data-sg-slide-count]');
    var dirtyBadgeEl = root.querySelector('[data-sg-dirty-badge]');
    var statusBannerEl = root.querySelector('[data-sg-status-banner]');
    var statusTextEl = root.querySelector('[data-sg-status-text]');
    var saveBtn = root.querySelector('[data-sg-save]');
    var gridToggleBtn = root.querySelector('[data-sg-grid-toggle]');
    var presentToggleBtn = root.querySelector('[data-sg-present-toggle]');
    var presentBarEl = root.querySelector('[data-sg-present-bar]');
    var presentLabelEl = root.querySelector('[data-sg-present-label]');
    var presentPlayBtn = root.querySelector('[data-sg-present-play]');
    var hudClockEl = root.querySelector('[data-sg-hud-clock]');
    var hudPeriodEl = root.querySelector('[data-sg-hud-period]');
    var newSlideDetails = root.querySelector('[data-sg-new-slide-details]');

    var blockEmptyEl = root.querySelector('[data-sg-block-empty]');
    var blockFieldsEl = root.querySelector('[data-sg-block-fields]');
    var removeBlockBtn = root.querySelector('[data-sg-remove-block]');
    var slideFormEl = root.querySelector('[data-sg-slide-form]');
    var slideElementsInput = root.querySelector('[data-sg-slide-elements]');

    var wrapImage = root.querySelector('[data-sg-wrap-image]');
    var wrapQr = root.querySelector('[data-sg-wrap-qr]');
    var wrapCountdown = root.querySelector('[data-sg-wrap-countdown]');

    var clockTimerId = null;
    var presentTimerId = null;
    var dragSession = null;

    // Build 12x8 faint snap-grid guide cells once
    if (gridGuidesEl) {
      clearChildren(gridGuidesEl);
      for (var cellIdx = 0; cellIdx < 96; cellIdx++) {
        gridGuidesEl.appendChild(el('span', 'sg-grid-cell'));
      }
    }

    function activeSlide() {
      for (var i = 0; i < state.slides.length; i++) {
        if (state.slides[i].id === state.activeSlideId) {
          return state.slides[i];
        }
      }
      return null;
    }

    function selectedElement() {
      var slide = activeSlide();
      if (!slide || !state.selectedElId) {
        return null;
      }
      for (var i = 0; i < slide.elements.length; i++) {
        if (slide.elements[i].id === state.selectedElId) {
          return slide.elements[i];
        }
      }
      return null;
    }

    function showStatus(message, isError) {
      if (!statusBannerEl || !statusTextEl) {
        return;
      }
      statusBannerEl.hidden = false;
      statusBannerEl.classList.toggle('sg-banner--error', Boolean(isError));
      statusBannerEl.classList.toggle('sg-banner--ok', !isError);
      statusTextEl.textContent = message;
    }

    function setDirty(isDirty) {
      state.dirty = Boolean(isDirty);
      if (dirtyBadgeEl) {
        dirtyBadgeEl.textContent = state.dirty ? 'Unsaved changes' : 'Saved';
        dirtyBadgeEl.classList.toggle('is-dirty', state.dirty);
      }
      if (saveBtn) {
        saveBtn.classList.toggle('is-dirty', state.dirty);
      }
    }

    function updateHud() {
      if (hudClockEl && branding.showClockCorner !== false) {
        hudClockEl.textContent = formatNow12h();
      }
      if (hudPeriodEl && branding.showPeriodCorner !== false) {
        var bell = liveData && liveData.bellSchedule ? liveData.bellSchedule : null;
        if (bell && bell.currentPeriodName) {
          var rem = bell.minutesRemaining !== null && bell.minutesRemaining !== undefined
            ? ' · ' + String(bell.minutesRemaining) + 'm left'
            : '';
          hudPeriodEl.textContent = bell.currentPeriodName + rem;
          hudPeriodEl.hidden = false;
        } else if (bell && bell.nextPeriodName) {
          hudPeriodEl.textContent = 'Next: ' + bell.nextPeriodName + (bell.nextStartsAt ? ' (' + bell.nextStartsAt + ')' : '');
          hudPeriodEl.hidden = false;
        } else {
          hudPeriodEl.textContent = 'Live Schedule';
          hudPeriodEl.hidden = false;
        }
      }
    }

    function postForm(url, paramsObj) {
      var body = new URLSearchParams();
      if (csrfToken && csrfParam) {
        body.set(csrfParam, csrfToken);
      }
      var keys = Object.keys(paramsObj || {});
      for (var i = 0; i < keys.length; i++) {
        var k = keys[i];
        if (paramsObj[k] !== undefined && paramsObj[k] !== null) {
          body.set(k, String(paramsObj[k]));
        }
      }
      var headers = {
        'Accept': 'application/json',
        'Content-Type': 'application/x-www-form-urlencoded;charset=UTF-8'
      };
      if (csrfToken && csrfHeader) {
        headers[csrfHeader] = csrfToken;
      }
      return window.fetch(url, {
        method: 'POST',
        credentials: 'same-origin',
        headers: headers,
        body: body.toString()
      }).then(function (resp) {
        return resp.json().catch(function () {
          return { ok: false, error: 'Server returned status ' + String(resp.status) };
        }).then(function (json) {
          if (!resp.ok || json.ok === false) {
            throw new Error(json.error || ('Request failed (' + String(resp.status) + ')'));
          }
          return json;
        });
      });
    }

    function applyGridClasses(node, block) {
      var cls = node.className.split(/\s+/).filter(function (c) {
        return c && !/^sg-(x|y|w|h)-\d+$/.test(c) && !/^sg-accent-/.test(c) && !/^sg-align-/.test(c) && !/^sg-size-/.test(c);
      });
      cls.push('sg-x-' + String(block.x));
      cls.push('sg-y-' + String(block.y));
      cls.push('sg-w-' + String(block.w));
      cls.push('sg-h-' + String(block.h));
      cls.push(accentClassFor(block.accentColor));
      cls.push('sg-align-' + (block.align || 'left'));
      cls.push('sg-size-' + normalizeTextSize(block.textSize));
      node.className = cls.join(' ');
    }

    function renderFilmstrip() {
      if (!filmstripList) {
        return;
      }
      clearChildren(filmstripList);
      if (slideCountEl) {
        slideCountEl.textContent = String(state.slides.length);
      }
      if (state.slides.length === 0) {
        filmstripList.appendChild(el('p', 'sg-inspector-empty', 'No slides yet. Click + New Slide above to start.'));
        return;
      }

      for (var i = 0; i < state.slides.length; i++) {
        (function (slide, index) {
          var card = el('div', 'sg-thumb' + (slide.id === state.activeSlideId ? ' is-active' : ''));
          card.setAttribute('data-sg-thumb-id', String(slide.id));

          var selectBtn = el('button', 'sg-thumb__select');
          selectBtn.type = 'button';
          selectBtn.setAttribute('aria-current', slide.id === state.activeSlideId ? 'true' : 'false');

          var headerRow = el('div', 'sg-thumb__top');
          headerRow.appendChild(el('span', 'sg-thumb__num b3c-num', index + 1));
          headerRow.appendChild(el('span', 'sg-thumb__title', slide.title));
          selectBtn.appendChild(headerRow);

          // Miniature 16:9 canvas preview
          var mini = el('div', 'sg-thumb__mini ' + bgClassFor(slide.backgroundColor) + ' sg-theme-' + slide.textTheme);
          for (var eIdx = 0; eIdx < slide.elements.length; eIdx++) {
            var blk = slide.elements[eIdx];
            var mBlk = el('span', 'sg-mini-blk');
            applyGridClasses(mBlk, blk);
            mini.appendChild(mBlk);
          }
          selectBtn.appendChild(mini);

          selectBtn.addEventListener('click', function () {
            selectSlide(slide.id);
          });
          card.appendChild(selectBtn);

          var metaRow = el('div', 'sg-thumb__meta');
          var badges = el('span', 'sg-thumb__badges');
          badges.appendChild(el('span', 'sg-mini-pill b3c-num', String(slide.durationSeconds) + 's'));
          var schedStatus = isSlideScheduled(slide, todayIso);
          badges.appendChild(el('span', 'sg-mini-pill' + (schedStatus === 'Live' ? ' is-live' : ''), schedStatus));
          metaRow.appendChild(badges);

          var actions = el('div', 'sg-thumb__actions');

          var upBtn = el('button', 'sg-icon-btn', '↑');
          upBtn.type = 'button';
          upBtn.title = 'Move slide up';
          upBtn.setAttribute('aria-label', 'Move slide up');
          upBtn.disabled = index === 0;
          upBtn.addEventListener('click', function (ev) {
            ev.stopPropagation();
            moveSlide(index, index - 1);
          });

          var downBtn = el('button', 'sg-icon-btn', '↓');
          downBtn.type = 'button';
          downBtn.title = 'Move slide down';
          downBtn.setAttribute('aria-label', 'Move slide down');
          downBtn.disabled = index === state.slides.length - 1;
          downBtn.addEventListener('click', function (ev) {
            ev.stopPropagation();
            moveSlide(index, index + 1);
          });

          var dupBtn = el('button', 'sg-icon-btn', 'Dup');
          dupBtn.type = 'button';
          dupBtn.title = 'Duplicate slide';
          dupBtn.setAttribute('aria-label', 'Duplicate slide');
          dupBtn.addEventListener('click', function (ev) {
            ev.stopPropagation();
            duplicateSlideById(slide.id);
          });

          var delBtn = el('button', 'sg-icon-btn sg-icon-btn--danger', '×');
          delBtn.type = 'button';
          delBtn.title = 'Delete slide';
          delBtn.setAttribute('aria-label', 'Delete slide');
          delBtn.addEventListener('click', function (ev) {
            ev.stopPropagation();
            deleteSlideById(slide.id);
          });

          actions.appendChild(upBtn);
          actions.appendChild(downBtn);
          actions.appendChild(dupBtn);
          actions.appendChild(delBtn);
          metaRow.appendChild(actions);

          card.appendChild(metaRow);
          filmstripList.appendChild(card);
        })(state.slides[i], i);
      }
    }

    function renderStage() {
      var slide = activeSlide();
      if (!stageEl || !canvasEl) {
        return;
      }

      for (var b = 0; b < ALL_BG_CLASSES.length; b++) {
        stageEl.classList.remove(ALL_BG_CLASSES[b]);
      }
      stageEl.classList.remove('sg-theme-light', 'sg-theme-dark');
      stageEl.classList.toggle('sg-show-grid', state.showGrid && !state.presentMode);

      clearChildren(canvasEl);

      if (!slide) {
        stageEl.classList.add('sg-bg-charcoal', 'sg-theme-light');
        if (stageTitleEl) {
          stageTitleEl.textContent = 'No slides in this deck';
        }
        canvasEl.appendChild(el('div', 'sg-canvas-empty', 'Click + New Slide in the left filmstrip to add your first slide.'));
        return;
      }

      stageEl.classList.add(bgClassFor(slide.backgroundColor));
      stageEl.classList.add(slide.textTheme === 'dark' ? 'sg-theme-dark' : 'sg-theme-light');

      if (stageTitleEl) {
        stageTitleEl.textContent = slide.title;
      }
      if (presentLabelEl) {
        var idx = state.slides.findIndex(function (s) { return s.id === slide.id; });
        presentLabelEl.textContent = slide.title + ' (' + String(idx + 1) + ' / ' + String(state.slides.length) + ')';
      }

      for (var i = 0; i < slide.elements.length; i++) {
        (function (block) {
          var isSelected = !state.presentMode && block.id === state.selectedElId;
          var node = el('article', 'sg-block' + (isSelected ? ' is-selected' : ''));
          node.setAttribute('data-sg-block-id', block.id);
          node.setAttribute('tabindex', state.presentMode ? '-1' : '0');
          applyGridClasses(node, block);

          var inner = el('div', 'sg-block__content');
          renderBlockBody(inner, block, liveData);
          node.appendChild(inner);

          if (!state.presentMode) {
            var coords = el('span', 'sg-block__coords b3c-num',
              String(block.x) + ',' + String(block.y) + ' · ' + String(block.w) + '×' + String(block.h) + ' · ' + sizeBadgeLabel(block.textSize));
            node.appendChild(coords);

            var handle = el('span', 'sg-resize-handle');
            handle.setAttribute('data-sg-resize-handle', 'true');
            handle.setAttribute('title', 'Drag to resize block');
            handle.setAttribute('aria-hidden', 'true');
            node.appendChild(handle);

            node.addEventListener('pointerdown', function (ev) {
              if (ev.button !== 0 || state.presentMode) {
                return;
              }
              ev.stopPropagation();
              selectBlock(block.id);
              var isResize = ev.target && ev.target.getAttribute && ev.target.getAttribute('data-sg-resize-handle') === 'true';
              startPointerOp(ev, block, node, isResize ? 'resize' : 'move');
            });
          }

          canvasEl.appendChild(node);
        })(slide.elements[i]);
      }

      syncHiddenFormJson();
    }

    function startPointerOp(ev, block, node, mode) {
      var rect = canvasEl.getBoundingClientRect();
      if (rect.width <= 0 || rect.height <= 0) {
        return;
      }
      dragSession = {
        mode: mode,
        block: block,
        node: node,
        pointerId: ev.pointerId,
        startX: ev.clientX,
        startY: ev.clientY,
        origX: block.x,
        origY: block.y,
        origW: block.w,
        origH: block.h,
        cellW: rect.width / 12,
        cellH: rect.height / 8,
        moved: false
      };
      node.classList.add('is-dragging');
      if (typeof node.setPointerCapture === 'function') {
        try {
          node.setPointerCapture(ev.pointerId);
        } catch (_err) {
          // Ignore capture errors on synthetic events
        }
      }
    }

    function onPointerMove(ev) {
      if (!dragSession || ev.pointerId !== dragSession.pointerId) {
        return;
      }
      var dCols = Math.round((ev.clientX - dragSession.startX) / dragSession.cellW);
      var dRows = Math.round((ev.clientY - dragSession.startY) / dragSession.cellH);
      var blk = dragSession.block;
      var changed = false;

      if (dragSession.mode === 'move') {
        var nextX = clamp(dragSession.origX + dCols, 0, 12 - blk.w);
        var nextY = clamp(dragSession.origY + dRows, 0, 8 - blk.h);
        if (nextX !== blk.x || nextY !== blk.y) {
          blk.x = nextX;
          blk.y = nextY;
          changed = true;
        }
      } else {
        var nextW = clamp(dragSession.origW + dCols, 2, 12 - blk.x);
        var nextH = clamp(dragSession.origH + dRows, 1, 8 - blk.y);
        if (nextW !== blk.w || nextH !== blk.h) {
          blk.w = nextW;
          blk.h = nextH;
          changed = true;
        }
      }

      if (changed) {
        dragSession.moved = true;
        applyGridClasses(dragSession.node, blk);
        var coordBadge = dragSession.node.querySelector('.sg-block__coords');
        if (coordBadge) {
          coordBadge.textContent = String(blk.x) + ',' + String(blk.y) + ' · ' + String(blk.w) + '×' + String(blk.h) + ' · ' + sizeBadgeLabel(blk.textSize);
        }
        renderBlockInspectorNumbers(blk);
        setDirty(true);
      }
    }

    function onPointerUp(ev) {
      if (!dragSession || ev.pointerId !== dragSession.pointerId) {
        return;
      }
      var session = dragSession;
      dragSession = null;
      session.node.classList.remove('is-dragging');
      if (typeof session.node.releasePointerCapture === 'function') {
        try {
          session.node.releasePointerCapture(ev.pointerId);
        } catch (_err) {
          // Ignore
        }
      }
      if (session.moved) {
        renderFilmstrip();
        syncHiddenFormJson();
      }
    }

    function renderBlockInspectorNumbers(block) {
      var numInputs = root.querySelectorAll('[data-sg-el-num]');
      for (var i = 0; i < numInputs.length; i++) {
        var key = numInputs[i].getAttribute('data-sg-el-num');
        if (key && block[key] !== undefined) {
          numInputs[i].value = String(block[key]);
        }
      }
    }

    function renderBlockInspector() {
      var block = selectedElement();
      if (!block) {
        if (blockEmptyEl) { blockEmptyEl.hidden = false; }
        if (blockFieldsEl) { blockFieldsEl.hidden = true; }
        if (removeBlockBtn) { removeBlockBtn.hidden = true; }
        return;
      }
      if (blockEmptyEl) { blockEmptyEl.hidden = true; }
      if (blockFieldsEl) { blockFieldsEl.hidden = false; }
      if (removeBlockBtn) { removeBlockBtn.hidden = false; }

      var fields = root.querySelectorAll('[data-sg-el-field]');
      for (var i = 0; i < fields.length; i++) {
        var key = fields[i].getAttribute('data-sg-el-field');
        fields[i].value = block[key] || '';
      }
      renderBlockInspectorNumbers(block);

      if (wrapImage) { wrapImage.hidden = block.kind !== 'image'; }
      if (wrapQr) { wrapQr.hidden = block.kind !== 'qr'; }
      if (wrapCountdown) { wrapCountdown.hidden = block.kind !== 'countdown'; }

      var alignBtns = root.querySelectorAll('[data-sg-align]');
      for (var a = 0; a < alignBtns.length; a++) {
        var isCur = alignBtns[a].getAttribute('data-sg-align') === (block.align || 'left');
        alignBtns[a].classList.toggle('is-active', isCur);
        alignBtns[a].setAttribute('aria-pressed', isCur ? 'true' : 'false');
      }

      var curSize = normalizeTextSize(block.textSize);
      var sizeBtns = root.querySelectorAll('[data-sg-size]');
      for (var sz = 0; sz < sizeBtns.length; sz++) {
        var isCurSize = sizeBtns[sz].getAttribute('data-sg-size') === curSize;
        sizeBtns[sz].classList.toggle('is-active', isCurSize);
        sizeBtns[sz].setAttribute('aria-pressed', isCurSize ? 'true' : 'false');
      }

      var curAccent = (block.accentColor || '').toUpperCase();
      var accentBtns = root.querySelectorAll('[data-sg-accent-val]');
      for (var s = 0; s < accentBtns.length; s++) {
        var val = (accentBtns[s].getAttribute('data-sg-accent-val') || '').toUpperCase();
        accentBtns[s].classList.toggle('is-selected', val === curAccent);
      }
    }

    function renderSlideInspector() {
      var slide = activeSlide();
      if (!slideFormEl) {
        return;
      }
      var disabled = !slide;
      if (slide) {
        slideFormEl.action = '/signage/decks/' + String(deckId) + '/slides/' + String(slide.id) + '/save';
      }
      var fields = slideFormEl.querySelectorAll('[data-sg-slide-field]');
      for (var i = 0; i < fields.length; i++) {
        var inp = fields[i];
        var key = inp.getAttribute('data-sg-slide-field');
        inp.disabled = disabled;
        if (!slide) {
          continue;
        }
        if (inp.type === 'checkbox') {
          inp.checked = Boolean(slide[key]);
        } else {
          inp.value = slide[key] !== undefined && slide[key] !== null ? String(slide[key]) : '';
        }
      }
      var curBg = slide ? String(slide.backgroundColor || '#111827').toUpperCase() : '';
      var bgBtns = root.querySelectorAll('[data-sg-bg-val]');
      for (var b = 0; b < bgBtns.length; b++) {
        var v = String(bgBtns[b].getAttribute('data-sg-bg-val') || '').toUpperCase();
        bgBtns[b].classList.toggle('is-selected', v === curBg);
      }
      syncHiddenFormJson();
    }

    function syncHiddenFormJson() {
      var slide = activeSlide();
      if (slideElementsInput) {
        slideElementsInput.value = JSON.stringify(slide ? slide.elements : []);
      }
    }

    function renderAll() {
      renderFilmstrip();
      renderStage();
      renderBlockInspector();
      renderSlideInspector();
    }

    function selectSlide(slideId) {
      state.activeSlideId = Number(slideId);
      state.selectedElId = null;
      renderAll();
    }

    function selectBlock(blockId) {
      state.selectedElId = blockId;
      var nodes = canvasEl ? canvasEl.querySelectorAll('.sg-block') : [];
      for (var i = 0; i < nodes.length; i++) {
        nodes[i].classList.toggle('is-selected', nodes[i].getAttribute('data-sg-block-id') === blockId);
      }
      renderBlockInspector();
    }

    function addBlockOfKind(kind) {
      var slide = activeSlide();
      if (!slide) {
        showStatus('Create a slide first before inserting blocks.', true);
        return;
      }
      if (slide.elements.length >= 16) {
        showStatus('A slide can hold up to 16 blocks.', true);
        return;
      }
      var def = ELEMENT_DEFAULTS[kind] || ELEMENT_DEFAULTS.text;
      var offset = (slide.elements.length % 4);
      var w = def.w;
      var h = def.h;
      var x = clamp(offset, 0, 12 - w);
      var y = clamp(offset, 0, 8 - h);
      var newId = 'el-' + String(Date.now()).slice(-6) + '-' + String(slide.elements.length + 1);
      var created = normalizeElement({
        id: newId,
        kind: kind,
        x: x,
        y: y,
        w: w,
        h: h,
        title: def.title,
        body: def.body || '',
        align: def.align || 'left',
        textSize: def.textSize || 'md',
        accentColor: def.accentColor || '',
        imageUrl: def.imageUrl || '',
        qrUrl: def.qrUrl || '',
        targetIsoDate: def.targetIsoDate || ''
      }, slide.elements.length);

      slide.elements.push(created);
      state.selectedElId = created.id;
      setDirty(true);
      renderAll();
    }

    function removeSelectedBlock() {
      var slide = activeSlide();
      if (!slide || !state.selectedElId) {
        return;
      }
      slide.elements = slide.elements.filter(function (item) {
        return item.id !== state.selectedElId;
      });
      state.selectedElId = null;
      setDirty(true);
      renderAll();
    }

    function saveCurrentSlide() {
      var slide = activeSlide();
      if (!slide || state.saving) {
        return;
      }
      state.saving = true;
      if (saveBtn) {
        saveBtn.disabled = true;
      }
      var url = '/signage/decks/' + String(deckId) + '/slides/' + String(slide.id) + '/save';
      postForm(url, {
        title: slide.title || 'Untitled Slide',
        layoutTemplate: slide.layoutTemplate || 'canvas',
        backgroundColor: slide.backgroundColor || '#111827',
        textTheme: slide.textTheme || 'light',
        durationSeconds: slide.durationSeconds,
        enabled: slide.enabled ? 'true' : 'false',
        publishStartOn: slide.publishStartOn || '',
        publishEndOn: slide.publishEndOn || '',
        elementsJson: JSON.stringify(slide.elements)
      }).then(function (data) {
        if (Array.isArray(data.slides)) {
          state.slides = data.slides.map(normalizeSlide);
        }
        setDirty(false);
        showStatus('Saved slide "' + slide.title + '".', false);
        renderAll();
      }).catch(function (err) {
        showStatus(err.message || 'Could not save slide.', true);
      }).finally(function () {
        state.saving = false;
        if (saveBtn) {
          saveBtn.disabled = false;
        }
      });
    }

    function createSlideFromTemplate(layout) {
      var title = TEMPLATE_LABELS[layout] || 'New Slide';
      if (newSlideDetails) {
        newSlideDetails.open = false;
      }
      postForm('/signage/decks/' + String(deckId) + '/slides', {
        title: title,
        layoutTemplate: layout
      }).then(function (data) {
        if (Array.isArray(data.slides)) {
          state.slides = data.slides.map(normalizeSlide);
        }
        if (data.slide && data.slide.id) {
          state.activeSlideId = Number(data.slide.id);
        }
        state.selectedElId = null;
        setDirty(false);
        showStatus('Added slide "' + (data.slide ? data.slide.title : title) + '".', false);
        renderAll();
      }).catch(function (err) {
        showStatus(err.message || 'Could not create slide.', true);
      });
    }

    function duplicateSlideById(slideId) {
      postForm('/signage/decks/' + String(deckId) + '/slides/' + String(slideId) + '/duplicate', {})
        .then(function (data) {
          if (Array.isArray(data.slides)) {
            state.slides = data.slides.map(normalizeSlide);
          }
          if (data.slide && data.slide.id) {
            state.activeSlideId = Number(data.slide.id);
          }
          state.selectedElId = null;
          setDirty(false);
          showStatus('Duplicated slide.', false);
          renderAll();
        })
        .catch(function (err) {
          showStatus(err.message || 'Could not duplicate slide.', true);
        });
    }

    function deleteSlideById(slideId) {
      postForm('/signage/decks/' + String(deckId) + '/slides/' + String(slideId) + '/delete', {})
        .then(function (data) {
          if (Array.isArray(data.slides)) {
            state.slides = data.slides.map(normalizeSlide);
          } else {
            state.slides = state.slides.filter(function (s) { return s.id !== slideId; });
          }
          if (state.activeSlideId === slideId) {
            state.activeSlideId = state.slides.length > 0 ? state.slides[0].id : 0;
            state.selectedElId = null;
          }
          setDirty(false);
          showStatus('Deleted slide.', false);
          renderAll();
        })
        .catch(function (err) {
          showStatus(err.message || 'Could not delete slide.', true);
        });
    }

    function moveSlide(fromIndex, toIndex) {
      if (toIndex < 0 || toIndex >= state.slides.length || fromIndex === toIndex) {
        return;
      }
      var copy = state.slides.slice();
      var moved = copy.splice(fromIndex, 1)[0];
      copy.splice(toIndex, 0, moved);
      state.slides = copy;
      renderFilmstrip();

      var csv = state.slides.map(function (s) { return String(s.id); }).join(',');
      postForm('/signage/decks/' + String(deckId) + '/reorder', { slideIds: csv })
        .then(function (data) {
          if (Array.isArray(data.slides)) {
            var orderById = {};
            data.slides.forEach(function (srv) {
              orderById[Number(srv.id)] = Number(srv.sortOrder || 0);
            });
            state.slides.forEach(function (localSlide) {
              if (orderById[localSlide.id] !== undefined) {
                localSlide.sortOrder = orderById[localSlide.id];
              }
            });
          }
          renderFilmstrip();
          showStatus('Slide order saved.', false);
        })
        .catch(function (err) {
          showStatus(err.message || 'Could not reorder slides.', true);
        });
    }

    function stopPresentAutoPlay() {
      if (presentTimerId !== null) {
        window.clearTimeout(presentTimerId);
        presentTimerId = null;
      }
      state.presentAutoPlay = false;
      if (presentPlayBtn) {
        presentPlayBtn.setAttribute('aria-pressed', 'false');
        presentPlayBtn.textContent = 'Auto-play';
      }
    }

    function scheduleNextPresentSlide() {
      if (presentTimerId !== null) {
        window.clearTimeout(presentTimerId);
        presentTimerId = null;
      }
      if (!state.presentMode || !state.presentAutoPlay || state.slides.length < 2) {
        return;
      }
      var cur = activeSlide();
      var ms = Math.max(5, cur ? cur.durationSeconds : 15) * 1000;
      presentTimerId = window.setTimeout(function () {
        stepPresentSlide(1);
        scheduleNextPresentSlide();
      }, ms);
    }

    function stepPresentSlide(delta) {
      if (state.slides.length === 0) {
        return;
      }
      var idx = state.slides.findIndex(function (s) { return s.id === state.activeSlideId; });
      if (idx < 0) {
        idx = 0;
      }
      var next = (idx + delta + state.slides.length) % state.slides.length;
      state.activeSlideId = state.slides[next].id;
      renderStage();
      renderFilmstrip();
    }

    function setPresentMode(enabled) {
      state.presentMode = Boolean(enabled);
      if (!state.presentMode) {
        stopPresentAutoPlay();
      } else {
        state.selectedElId = null;
      }
      root.classList.toggle('sg-is-presenting', state.presentMode);
      if (presentBarEl) {
        presentBarEl.hidden = !state.presentMode;
      }
      if (presentToggleBtn) {
        presentToggleBtn.setAttribute('aria-pressed', state.presentMode ? 'true' : 'false');
      }
      renderStage();
      renderBlockInspector();
    }

    function onKeyDown(ev) {
      var tag = ev.target && ev.target.tagName ? ev.target.tagName.toUpperCase() : '';
      var inField = tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT';

      if ((ev.ctrlKey || ev.metaKey) && ev.key.toLowerCase() === 's') {
        ev.preventDefault();
        saveCurrentSlide();
        return;
      }

      if (ev.key === 'Escape') {
        if (state.presentMode) {
          setPresentMode(false);
        } else if (state.selectedElId) {
          selectBlock(null);
        }
        return;
      }

      if (inField) {
        return;
      }

      if (state.presentMode) {
        if (ev.key === 'ArrowRight' || ev.key === ' ') {
          ev.preventDefault();
          stepPresentSlide(1);
        } else if (ev.key === 'ArrowLeft') {
          ev.preventDefault();
          stepPresentSlide(-1);
        }
        return;
      }

      var block = selectedElement();
      if (!block) {
        return;
      }

      if (ev.key === 'Delete' || ev.key === 'Backspace') {
        ev.preventDefault();
        removeSelectedBlock();
        return;
      }

      var moved = false;
      if (ev.shiftKey) {
        if (ev.key === 'ArrowRight') { block.w = clamp(block.w + 1, 2, 12 - block.x); moved = true; }
        if (ev.key === 'ArrowLeft') { block.w = clamp(block.w - 1, 2, 12 - block.x); moved = true; }
        if (ev.key === 'ArrowDown') { block.h = clamp(block.h + 1, 1, 8 - block.y); moved = true; }
        if (ev.key === 'ArrowUp') { block.h = clamp(block.h - 1, 1, 8 - block.y); moved = true; }
      } else {
        if (ev.key === 'ArrowRight') { block.x = clamp(block.x + 1, 0, 12 - block.w); moved = true; }
        if (ev.key === 'ArrowLeft') { block.x = clamp(block.x - 1, 0, 12 - block.w); moved = true; }
        if (ev.key === 'ArrowDown') { block.y = clamp(block.y + 1, 0, 8 - block.h); moved = true; }
        if (ev.key === 'ArrowUp') { block.y = clamp(block.y - 1, 0, 8 - block.h); moved = true; }
      }

      if (moved) {
        ev.preventDefault();
        setDirty(true);
        renderAll();
      }
    }

    // ---- Wire toolbar & palette events ----
    var paletteBtns = root.querySelectorAll('[data-sg-add-kind]');
    for (var p = 0; p < paletteBtns.length; p++) {
      paletteBtns[p].addEventListener('click', function () {
        addBlockOfKind(this.getAttribute('data-sg-add-kind'));
      });
    }

    var templateBtns = root.querySelectorAll('[data-sg-template]');
    for (var t = 0; t < templateBtns.length; t++) {
      templateBtns[t].addEventListener('click', function (ev) {
        ev.preventDefault();
        createSlideFromTemplate(this.getAttribute('data-sg-template'));
      });
    }

    if (saveBtn) {
      saveBtn.addEventListener('click', saveCurrentSlide);
    }

    if (gridToggleBtn) {
      gridToggleBtn.addEventListener('click', function () {
        state.showGrid = !state.showGrid;
        gridToggleBtn.setAttribute('aria-pressed', state.showGrid ? 'true' : 'false');
        if (stageEl) {
          stageEl.classList.toggle('sg-show-grid', state.showGrid && !state.presentMode);
        }
      });
    }

    if (presentToggleBtn) {
      presentToggleBtn.addEventListener('click', function () {
        setPresentMode(!state.presentMode);
      });
    }

    var presentPrevBtn = root.querySelector('[data-sg-present-prev]');
    var presentNextBtn = root.querySelector('[data-sg-present-next]');
    var presentExitBtn = root.querySelector('[data-sg-present-exit]');
    if (presentPrevBtn) {
      presentPrevBtn.addEventListener('click', function () { stepPresentSlide(-1); });
    }
    if (presentNextBtn) {
      presentNextBtn.addEventListener('click', function () { stepPresentSlide(1); });
    }
    if (presentExitBtn) {
      presentExitBtn.addEventListener('click', function () { setPresentMode(false); });
    }
    if (presentPlayBtn) {
      presentPlayBtn.addEventListener('click', function () {
        if (state.presentAutoPlay) {
          stopPresentAutoPlay();
        } else {
          state.presentAutoPlay = true;
          presentPlayBtn.setAttribute('aria-pressed', 'true');
          presentPlayBtn.textContent = 'Pause';
          scheduleNextPresentSlide();
        }
      });
    }

    if (stageEl) {
      stageEl.addEventListener('pointerdown', function (ev) {
        if (ev.target === stageEl || ev.target === stageBodyEl || ev.target === canvasEl || ev.target === gridGuidesEl) {
          selectBlock(null);
        }
      });
    }

    if (removeBlockBtn) {
      removeBlockBtn.addEventListener('click', removeSelectedBlock);
    }

    // ---- Wire Block Inspector inputs ----
    var elFields = root.querySelectorAll('[data-sg-el-field]');
    for (var f = 0; f < elFields.length; f++) {
      var evtName = elFields[f].tagName === 'SELECT' ? 'change' : 'input';
      elFields[f].addEventListener(evtName, function () {
        var blk = selectedElement();
        if (!blk) {
          return;
        }
        var key = this.getAttribute('data-sg-el-field');
        blk[key] = this.value;
        if (key === 'kind') {
          renderBlockInspector();
        }
        setDirty(true);
        renderStage();
      });
    }

    var elNumFields = root.querySelectorAll('[data-sg-el-num]');
    for (var n = 0; n < elNumFields.length; n++) {
      elNumFields[n].addEventListener('input', function () {
        var blk = selectedElement();
        if (!blk) {
          return;
        }
        var key = this.getAttribute('data-sg-el-num');
        var val = parseInt(this.value, 10);
        if (isNaN(val)) {
          return;
        }
        if (key === 'x') {
          blk.x = clamp(val, 0, 11);
          blk.w = clamp(blk.w, 2, 12 - blk.x);
        } else if (key === 'y') {
          blk.y = clamp(val, 0, 7);
          blk.h = clamp(blk.h, 1, 8 - blk.y);
        } else if (key === 'w') {
          blk.w = clamp(val, 2, 12 - blk.x);
        } else if (key === 'h') {
          blk.h = clamp(val, 1, 8 - blk.y);
        }
        setDirty(true);
        renderStage();
        renderFilmstrip();
      });
    }

    var alignBtns = root.querySelectorAll('[data-sg-align]');
    for (var ab = 0; ab < alignBtns.length; ab++) {
      alignBtns[ab].addEventListener('click', function () {
        var blk = selectedElement();
        if (!blk) {
          return;
        }
        blk.align = this.getAttribute('data-sg-align') || 'left';
        setDirty(true);
        renderBlockInspector();
        renderStage();
      });
    }

    var sizeBtns = root.querySelectorAll('[data-sg-size]');
    for (var sb = 0; sb < sizeBtns.length; sb++) {
      sizeBtns[sb].addEventListener('click', function () {
        var blk = selectedElement();
        if (!blk) {
          return;
        }
        blk.textSize = normalizeTextSize(this.getAttribute('data-sg-size'));
        setDirty(true);
        renderBlockInspector();
        renderStage();
      });
    }

    var accentBtns = root.querySelectorAll('[data-sg-accent-val]');
    for (var ac = 0; ac < accentBtns.length; ac++) {
      accentBtns[ac].addEventListener('click', function () {
        var blk = selectedElement();
        if (!blk) {
          return;
        }
        blk.accentColor = this.getAttribute('data-sg-accent-val') || '';
        setDirty(true);
        renderBlockInspector();
        renderStage();
        renderFilmstrip();
      });
    }

    // ---- Wire Slide Inspector inputs ----
    if (slideFormEl) {
      slideFormEl.addEventListener('submit', function (ev) {
        ev.preventDefault();
        saveCurrentSlide();
      });

      var slFields = slideFormEl.querySelectorAll('[data-sg-slide-field]');
      for (var sf = 0; sf < slFields.length; sf++) {
        var sfEvt = (slFields[sf].type === 'checkbox' || slFields[sf].tagName === 'SELECT' || slFields[sf].type === 'date')
          ? 'change'
          : 'input';
        slFields[sf].addEventListener(sfEvt, function () {
          var slide = activeSlide();
          if (!slide) {
            return;
          }
          var key = this.getAttribute('data-sg-slide-field');
          if (this.type === 'checkbox') {
            slide[key] = this.checked;
          } else if (key === 'durationSeconds') {
            slide.durationSeconds = clamp(this.value, 5, 180);
          } else {
            slide[key] = this.value;
          }
          setDirty(true);
          renderFilmstrip();
          renderStage();
        });
      }
    }

    var bgBtns = root.querySelectorAll('[data-sg-bg-val]');
    for (var bg = 0; bg < bgBtns.length; bg++) {
      bgBtns[bg].addEventListener('click', function () {
        var slide = activeSlide();
        if (!slide) {
          return;
        }
        slide.backgroundColor = this.getAttribute('data-sg-bg-val') || '#111827';
        var suggestedTheme = this.getAttribute('data-sg-bg-theme');
        if (suggestedTheme === 'light' || suggestedTheme === 'dark') {
          slide.textTheme = suggestedTheme;
        }
        setDirty(true);
        renderAll();
      });
    }

    document.addEventListener('pointermove', onPointerMove);
    document.addEventListener('pointerup', onPointerUp);
    document.addEventListener('pointercancel', onPointerUp);
    document.addEventListener('keydown', onKeyDown);

    updateHud();
    clockTimerId = window.setInterval(updateHud, 15000);
    renderAll();

    return function cleanup() {
      if (clockTimerId !== null) {
        window.clearInterval(clockTimerId);
        clockTimerId = null;
      }
      stopPresentAutoPlay();
      document.removeEventListener('pointermove', onPointerMove);
      document.removeEventListener('pointerup', onPointerUp);
      document.removeEventListener('pointercancel', onPointerUp);
      document.removeEventListener('keydown', onKeyDown);
    };
  }

  function teardown() {
    if (typeof activeCleanup === 'function') {
      activeCleanup();
      activeCleanup = null;
    }
  }

  function boot() {
    teardown();
    var root = document.querySelector('[data-sg-studio]');
    if (!root) {
      return;
    }
    activeCleanup = initStudio(root);
    if (window.HydrogenNav && typeof window.HydrogenNav.onCleanup === 'function') {
      window.HydrogenNav.onCleanup(teardown);
    }
  }

  window.__sgStudioBoot = boot;
  document.addEventListener('hydrogen:before-swap', teardown);
  document.addEventListener('hydrogen:load', boot);

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', boot);
  } else {
    boot();
  }
})();
