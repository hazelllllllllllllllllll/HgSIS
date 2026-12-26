/*
 * Hallway TV signage: the central pairing screen (data-tv-page="pair") and the 16:9 player
 * (data-tv-page="player"). Builds every node with createElement/textContent; no markup strings,
 * no inline styles. Runtime colors go into one constructed stylesheet built from validated hex values.
 */
(function () {
    'use strict';

    var CACHE_KEY = 'tvSignage.payload.v1';
    var RESUME_KEY = 'tvSignage.resumeBaseUrl.v1';
    var PAIR_SESSION_KEY = 'tvSignage.pairSession.v1';
    var HEX = /^#[0-9a-fA-F]{6}$/;
    var TOKEN = /^[a-z0-9_]{1,32}$/;
    var BASE_URL = /^https?:\/\/[^\/\s?#]+$/i;
    var PAIR_POLL_MS = 3000;
    var DEFAULT_REFRESH_SECONDS = 30;
    var EMERGENCY_REFRESH_SECONDS = 10;

    // ---- small DOM + storage helpers ------------------------------------------------------------------

    function q(selector, root) {
        return (root || document).querySelector(selector);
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

    function clear(node) {
        while (node && node.firstChild) {
            node.removeChild(node.firstChild);
        }
    }

    function setText(node, text) {
        if (node) {
            node.textContent = text === undefined || text === null ? '' : String(text);
        }
    }

    function show(node, visible) {
        if (!node) {
            return;
        }
        if (visible) {
            node.removeAttribute('hidden');
        } else {
            node.setAttribute('hidden', '');
        }
    }

    function storeGet(store, key) {
        try {
            return store.getItem(key);
        } catch (e) {
            return null;
        }
    }

    function storeSet(store, key, value) {
        try {
            store.setItem(key, value);
        } catch (e) {
            // Storage full or disabled: the player still works, just without an offline copy.
        }
    }

    function storeRemove(store, key) {
        try {
            store.removeItem(key);
        } catch (e) {
            // ignore
        }
    }

    function jsonRequest(url, method, body) {
        var init = {
            method: method,
            credentials: 'same-origin',
            cache: 'no-store',
            headers: { 'Accept': 'application/json' }
        };
        if (body !== undefined) {
            init.headers['Content-Type'] = 'application/json';
            init.body = JSON.stringify(body);
        }
        return fetch(url, init).then(function (response) {
            return response.json().catch(function () {
                return null;
            }).then(function (data) {
                return { status: response.status, data: data };
            });
        });
    }

    function parseInstant(value) {
        if (value === null || value === undefined) {
            return NaN;
        }
        if (typeof value === 'number') {
            // Seconds (with fraction) or epoch millis.
            return value < 100000000000 ? value * 1000 : value;
        }
        return Date.parse(value);
    }

    function clockText(date) {
        return date.toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
    }

    // =====================================================================================================
    // Central pairing screen
    // =====================================================================================================

    function initPair() {
        var body = document.body;
        var codeEl = q('[data-tv-pair-code]');
        var expiresEl = q('[data-tv-pair-expires]');
        var statusEl = q('[data-tv-pair-status]');
        var session = null;
        var pollTimer = null;
        var handingOff = false;

        function setStatus(text, kind) {
            setText(statusEl, text);
            if (statusEl) {
                statusEl.className = 'tv-pair__status' + (kind ? ' tv-pair__status--' + kind : '');
            }
        }

        function platformHint() {
            var ua = (navigator.userAgent || '').toLowerCase();
            if (ua.indexOf('tizen') >= 0) { return 'tizen'; }
            if (ua.indexOf('webos') >= 0 || ua.indexOf('web0s') >= 0) { return 'webos'; }
            if (ua.indexOf('aft') >= 0 && ua.indexOf('android') >= 0) { return 'fire_tv'; }
            if (ua.indexOf('crkey') >= 0) { return 'chromecast'; }
            if (ua.indexOf('android') >= 0 && ua.indexOf(' tv') >= 0) { return 'android_tv'; }
            if (ua.indexOf('cros') >= 0) { return 'chromeos'; }
            return 'browser';
        }

        function renderSession() {
            if (!session) {
                return;
            }
            setText(codeEl, session.formattedCode || '------');
            var expires = parseInstant(session.expiresAt);
            if (!isNaN(expires)) {
                setText(expiresEl, 'This code works until ' + clockText(new Date(expires)) + '.');
            } else {
                setText(expiresEl, '');
            }
        }

        function schedulePoll(delay) {
            if (pollTimer) {
                clearTimeout(pollTimer);
            }
            pollTimer = setTimeout(poll, delay);
        }

        function startPairing() {
            session = null;
            storeRemove(sessionStorage, PAIR_SESSION_KEY);
            setText(codeEl, '------');
            setText(expiresEl, 'Getting a code\u2026');
            jsonRequest('/api/v1/tv/pair/start', 'POST', { devicePlatform: platformHint() })
                .then(function (res) {
                    if (res.status !== 200 || !res.data || !res.data.pollSecret) {
                        setStatus('We could not get a pairing code. Trying again shortly.', 'error');
                        setTimeout(startPairing, 15000);
                        return;
                    }
                    session = {
                        formattedCode: res.data.formattedCode,
                        pollSecret: res.data.pollSecret,
                        expiresAt: res.data.expiresAt
                    };
                    storeSet(sessionStorage, PAIR_SESSION_KEY, JSON.stringify(session));
                    renderSession();
                    setStatus('Waiting for an administrator to enter this code.');
                    schedulePoll(PAIR_POLL_MS);
                })
                .catch(function () {
                    setStatus('No network connection. Trying again shortly.', 'error');
                    setTimeout(startPairing, 10000);
                });
        }

        function poll() {
            if (!session || handingOff) {
                return;
            }
            var expires = parseInstant(session.expiresAt);
            if (!isNaN(expires) && Date.now() >= expires) {
                startPairing();
                return;
            }
            jsonRequest('/api/v1/tv/pair/poll', 'POST', { pollSecret: session.pollSecret })
                .then(function (res) {
                    var data = res.data || {};
                    if (res.status === 200 && data.status === 'claimed' && data.deviceToken) {
                        handOff(data);
                    } else if (res.status === 200 && data.status === 'pending') {
                        schedulePoll(PAIR_POLL_MS);
                    } else if (res.status === 200 && data.status === 'expired') {
                        startPairing();
                    } else {
                        schedulePoll(PAIR_POLL_MS * 3);
                    }
                })
                .catch(function () {
                    setStatus('Reconnecting\u2026', 'error');
                    schedulePoll(PAIR_POLL_MS * 2);
                });
        }

        function parseSafeOrigin(raw) {
            if (!raw || typeof raw !== 'string') {
                return null;
            }
            var trimmed = raw.trim();
            if (!trimmed || trimmed.indexOf('\\') >= 0 || trimmed.indexOf('@') >= 0) {
                return null;
            }
            try {
                var u = new URL(trimmed);
                var protoOk = u.protocol === 'https:' || (u.protocol === 'http:' && window.location.protocol !== 'https:');
                if (!protoOk || u.username !== '' || u.password !== '' || u.pathname !== '/' || u.search !== '' || u.hash !== '') {
                    return null;
                }
                return u.origin;
            } catch (e) {
                return null;
            }
        }

        function handOff(result) {
            handingOff = true;
            var base = parseSafeOrigin(String(result.districtBaseUrl || window.location.origin).replace(/\/+$/, ''));
            if (!base) {
                handingOff = false;
                setStatus('This TV was paired, but the school address looks wrong. Ask the administrator to try again.', 'error');
                setTimeout(startPairing, 15000);
                return;
            }
            storeRemove(sessionStorage, PAIR_SESSION_KEY);
            storeSet(localStorage, RESUME_KEY, base);
            setStatus('Paired with ' + (result.schoolName || 'your school') + '. Starting signage\u2026', 'ok');
            setText(expiresEl, '');

            // A top-level form post: the district sets its own HttpOnly device cookie, then sends us to the player.
            var form = el('form');
            form.method = 'post';
            form.action = base + '/kiosk/signage/accept-handoff';
            form.setAttribute('hidden', '');
            var input = el('input');
            input.type = 'hidden';
            input.name = 'deviceToken';
            input.value = result.deviceToken;
            form.appendChild(input);
            body.appendChild(form);
            form.submit();
        }

        // Start-up: honour ?fresh=1, resume a paired TV after a reboot, or resume a code after a reload.
        if (body.getAttribute('data-tv-fresh') === '1') {
            storeRemove(localStorage, RESUME_KEY);
            storeRemove(sessionStorage, PAIR_SESSION_KEY);
        } else {
            var resume = parseSafeOrigin(storeGet(localStorage, RESUME_KEY));
            if (resume && resume !== window.location.origin) {
                setStatus('This TV is already paired. Reconnecting to its school\u2026', 'ok');
                setTimeout(function () {
                    window.location.assign(resume + '/kiosk/signage');
                }, 2500);
                return;
            }
            var saved = storeGet(sessionStorage, PAIR_SESSION_KEY);
            if (saved) {
                try {
                    var parsed = JSON.parse(saved);
                    var exp = parseInstant(parsed && parsed.expiresAt);
                    if (parsed && parsed.pollSecret && !isNaN(exp) && exp - Date.now() > 30000) {
                        session = parsed;
                        renderSession();
                        schedulePoll(250);
                        return;
                    }
                } catch (e) {
                    // fall through to a new code
                }
            }
        }
        startPairing();
    }

    // =====================================================================================================
    // 16:9 player
    // =====================================================================================================

    function initPlayer() {
        var body = document.body;
        var stage = q('#tv-stage');
        if (!stage) {
            return;
        }
        var deckUrl = stage.getAttribute('data-deck-url') || '/kiosk/signage/deck';
        var slidesHost = q('[data-tv-slides]', stage);
        var progress = q('[data-tv-progress]', stage);
        var offlineEl = q('[data-tv-offline]', stage);
        var pausedEl = q('[data-tv-paused]', stage);
        var tickerEl = q('[data-tv-ticker]', stage);
        var tickerTrack = q('[data-tv-ticker-track]', stage);
        var emergencyEl = q('[data-tv-emergency]', stage);
        var periodEl = q('[data-tv-period]', stage);

        var payload = null;
        var slideNodes = [];
        var slideIds = [];
        var slideDurations = [];
        var index = 0;
        var slideStartedAt = Date.now();
        var refreshTimer = null;
        var dynamicSheet = null;
        var lastSlidesSignature = null;

        // ---- runtime colors -------------------------------------------------------------------------

        function applyRules(rules) {
            try {
                if (typeof CSSStyleSheet === 'undefined' || !('adoptedStyleSheets' in document)) {
                    return;
                }
                if (!dynamicSheet) {
                    dynamicSheet = new CSSStyleSheet();
                    document.adoptedStyleSheets = document.adoptedStyleSheets.concat([dynamicSheet]);
                }
                dynamicSheet.replaceSync(rules.join('\n'));
            } catch (e) {
                // Older TV browsers keep the default palette.
            }
        }

        function safeHex(value, fallback) {
            return typeof value === 'string' && HEX.test(value) ? value : fallback;
        }

        function safeToken(value, fallback) {
            var v = typeof value === 'string' ? value.toLowerCase() : '';
            return TOKEN.test(v) ? v : fallback;
        }

        function safeImageUrl(value) {
            if (typeof value !== 'string' || !value) {
                return null;
            }
            if (/^\/(?!\/)/.test(value) || /^https?:\/\//i.test(value) || /^data:image\/(png|jpeg|gif|webp);/i.test(value)) {
                return value;
            }
            return null;
        }

        // ---- bell schedule math (runs on the TV's own clock) ----------------------------------------

        function minutesOfDay(text) {
            var m = /^\s*(\d{1,2}):(\d{2})\s*([AaPp])[Mm]\s*$/.exec(text || '');
            if (!m) {
                return null;
            }
            var h = parseInt(m[1], 10) % 12;
            if (m[3].toLowerCase() === 'p') {
                h += 12;
            }
            return h * 60 + parseInt(m[2], 10);
        }

        function periodStatus(bell) {
            var result = { currentIndex: -1, current: null, minutesLeft: null, next: null };
            if (!bell || !bell.periods || !bell.periods.length) {
                return result;
            }
            var now = new Date();
            var nowMin = now.getHours() * 60 + now.getMinutes() + now.getSeconds() / 60;
            for (var i = 0; i < bell.periods.length; i++) {
                var p = bell.periods[i];
                var start = minutesOfDay(p.startsAt);
                var end = minutesOfDay(p.endsAt);
                if (start === null || end === null) {
                    continue;
                }
                if (nowMin >= start && nowMin < end) {
                    result.currentIndex = i;
                    result.current = p;
                    result.minutesLeft = Math.max(0, Math.ceil(end - nowMin));
                    result.next = bell.periods[i + 1] || null;
                    return result;
                }
                if (!result.next && nowMin < start) {
                    result.next = p;
                }
            }
            return result;
        }

        // ---- block + widget builders ----------------------------------------------------------------

        function widgetTitle(text, hint) {
            var h = el('h3', 'tv-widget__title', text);
            if (hint) {
                h.appendChild(el('span', 'tv-widget__hint', hint));
            }
            return h;
        }

        function listRow(main, side, current) {
            var li = el('li', 'tv-list__row' + (current ? ' is-current' : ''));
            li.appendChild(el('span', 'tv-list__main', main));
            if (side) {
                li.appendChild(el('span', 'tv-list__side', side));
            }
            return li;
        }

        function emptyNote(text) {
            return el('p', 'tv-widget__empty', text);
        }

        function buildBell(block, data, element) {
            var bell = data.bellSchedule;
            block.appendChild(widgetTitle(element.title || 'Bell Schedule', bell ? bell.scheduleName : ''));
            if (!bell || !bell.periods || !bell.periods.length) {
                block.appendChild(emptyNote('No bell schedule is set for today.'));
                return;
            }
            var status = periodStatus(bell);
            var ul = el('ul', 'tv-list');
            bell.periods.forEach(function (p, i) {
                ul.appendChild(listRow(p.name || p.code || ('Period ' + p.periodNumber),
                        (p.startsAt || '') + ' \u2013 ' + (p.endsAt || ''), i === status.currentIndex));
            });
            block.appendChild(ul);
        }

        function buildAnnouncements(block, data, element) {
            block.appendChild(widgetTitle(element.title || 'Announcements'));
            var items = (data.announcements || []).slice(0, 4);
            if (!items.length) {
                block.appendChild(emptyNote('No announcements right now.'));
                return;
            }
            items.forEach(function (a) {
                var item = el('div', 'tv-announce');
                item.appendChild(el('p', 'tv-announce__title', a.title));
                if (a.body) {
                    item.appendChild(el('p', 'tv-announce__body', a.body));
                }
                block.appendChild(item);
            });
        }

        function buildMenu(block, data, element) {
            var menu = data.cafeteriaMenu;
            block.appendChild(widgetTitle(element.title || 'Today\u2019s Menu'));
            if (!menu || !menu.items || !menu.items.length) {
                block.appendChild(emptyNote('The menu will be posted soon.'));
                return;
            }
            var ul = el('ul', 'tv-list');
            menu.items.slice(0, 8).forEach(function (item) {
                ul.appendChild(listRow(item.name, item.mealPeriod ? capitalize(item.mealPeriod) : ''));
            });
            block.appendChild(ul);
        }

        function buildPbis(block, data, element) {
            var pbis = data.pbis || { schoolTotalPoints: 0, schoolGoalPoints: 500, byGrade: [] };
            block.appendChild(widgetTitle(element.title || 'PBIS Points'));
            block.appendChild(el('p', 'tv-figure', formatInt(pbis.schoolTotalPoints)));
            block.appendChild(el('p', 'tv-figure__caption', 'of ' + formatInt(pbis.schoolGoalPoints) + ' goal points'));
            var meter = el('progress', 'tv-meter');
            meter.max = Math.max(1, pbis.schoolGoalPoints || 1);
            meter.value = Math.min(meter.max, Math.max(0, pbis.schoolTotalPoints || 0));
            meter.setAttribute('aria-label', 'Progress toward the school points goal');
            block.appendChild(meter);
            var ul = el('ul', 'tv-list');
            (pbis.byGrade || []).slice(0, 4).forEach(function (row) {
                var grade = row.gradeLevel && row.gradeLevel !== 'All' ? 'Grade ' + row.gradeLevel : 'All grades';
                ul.appendChild(listRow(grade, formatInt(row.totalPoints) + ' pts'));
            });
            block.appendChild(ul);
        }

        function buildHonorRoll(block, data, element) {
            var honor = data.honorRoll;
            var entries = honor && honor.entries ? honor.entries : [];
            var tier = entries.length && entries[0].tierName ? entries[0].tierName : 'Honor Roll';
            block.appendChild(widgetTitle(element.title || tier, honor ? honor.termLabel : ''));
            if (!entries.length) {
                block.appendChild(emptyNote('Congratulations to all of our hard-working students!'));
                return;
            }
            var ul = el('ul', 'tv-honor');
            entries.forEach(function (entry) {
                var li = el('li', 'tv-honor__name', entry.displayName);
                if (entry.gradeLevel) {
                    li.appendChild(el('span', 'tv-honor__grade', 'Grade ' + entry.gradeLevel));
                }
                ul.appendChild(li);
            });
            block.appendChild(ul);
        }

        function buildAthletics(block, data, element) {
            block.appendChild(widgetTitle(element.title || 'Athletics'));
            var items = data.athletics || [];
            if (!items.length) {
                block.appendChild(emptyNote('Check back for this season\u2019s teams.'));
                return;
            }
            var ul = el('ul', 'tv-list');
            items.slice(0, 6).forEach(function (a) {
                var side = [a.seasonName, a.levelLabel].filter(Boolean).join(' \u00b7 ');
                ul.appendChild(listRow(a.programName, side));
            });
            block.appendChild(ul);
        }

        function buildBuses(block, data, element) {
            block.appendChild(widgetTitle(element.title || 'Buses'));
            var items = data.buses || [];
            if (!items.length) {
                block.appendChild(emptyNote('No bus routes are listed.'));
                return;
            }
            var ul = el('ul', 'tv-list');
            items.slice(0, 8).forEach(function (b) {
                var main = 'Bus ' + (b.busNumber || b.routeCode) + (b.routeName ? ' \u00b7 ' + b.routeName : '');
                ul.appendChild(listRow(main, b.legType ? String(b.legType).toUpperCase() : ''));
            });
            block.appendChild(ul);
        }

        function buildAttendance(block, data, element) {
            var att = data.attendance;
            block.appendChild(widgetTitle(element.title || 'Attendance'));
            if (!att || att.presentPercent === null || att.presentPercent === undefined) {
                block.appendChild(emptyNote('Attendance will appear after first period.'));
                return;
            }
            block.appendChild(el('p', 'tv-figure' + (att.metGoal ? ' tv-figure--good' : ''),
                    formatPercent(att.presentPercent)));
            block.appendChild(el('p', 'tv-figure__caption',
                    'present \u00b7 goal ' + formatPercent(att.goalPercent) + (att.metGoal ? ' \u00b7 goal met!' : '')));
        }

        var WIDGETS = {
            widget_bell_schedule: buildBell,
            widget_announcements: buildAnnouncements,
            widget_cafeteria_menu: buildMenu,
            widget_pbis_points: buildPbis,
            widget_honor_roll: buildHonorRoll,
            widget_athletics: buildAthletics,
            widget_bus_dismissal: buildBuses,
            widget_attendance_stat: buildAttendance
        };

        function buildElement(element, data) {
            var kind = safeToken(element.kind, 'text');
            var block = el('div', 'tv-block tv-block--' + kind.replace(/_/g, '-'));
            if (WIDGETS[kind]) {
                block.className += ' tv-block--panel';
                WIDGETS[kind](block, data, element);
                return block;
            }
            if (kind === 'heading') {
                block.appendChild(el('h2', 'tv-heading', element.title || element.body || ''));
                if (element.title && element.body) {
                    block.appendChild(el('p', 'tv-heading__sub', element.body));
                }
            } else if (kind === 'image') {
                var src = safeImageUrl(element.imageUrl);
                if (!src) {
                    return null;
                }
                var img = el('img', 'tv-image');
                img.alt = element.title || '';
                img.addEventListener('error', function () {
                    if (img.parentNode) {
                        img.parentNode.removeChild(img);
                    }
                });
                img.src = src;
                block.appendChild(img);
            } else if (kind === 'qr') {
                block.className += ' tv-block--panel';
                block.appendChild(el('p', 'tv-qr__title', element.title || 'Learn more'));
                if (element.qrUrl) {
                    block.appendChild(el('p', 'tv-qr__url', String(element.qrUrl).replace(/^https?:\/\//i, '')));
                }
                if (element.body) {
                    block.appendChild(el('p', 'tv-text', element.body));
                }
            } else if (kind === 'countdown') {
                block.className += ' tv-block--panel';
                var days = daysUntil(element.targetIsoDate);
                if (days === null) {
                    return null;
                }
                block.appendChild(el('p', 'tv-countdown__value', days > 0 ? String(days) : 'Today'));
                var label = element.title || 'the big day';
                block.appendChild(el('p', 'tv-countdown__unit',
                        days > 0 ? (days === 1 ? 'day until ' : 'days until ') + label : label));
            } else {
                if (element.title) {
                    block.className += ' tv-block--panel';
                    block.appendChild(el('p', 'tv-text__title', element.title));
                }
                block.appendChild(el('p', 'tv-text', element.body || ''));
            }
            return block;
        }

        function clampInt(value, min, max, fallback) {
            var n = parseInt(value, 10);
            if (isNaN(n)) {
                n = fallback;
            }
            return Math.max(min, Math.min(max, n));
        }

        function placeBlock(block, element) {
            var x = clampInt(element.x, 0, 11, 0);
            var y = clampInt(element.y, 0, 7, 0);
            var w = clampInt(element.w, 1, 12 - x, 12 - x);
            var h = clampInt(element.h, 1, 8 - y, 8 - y);
            block.classList.add('tv-x' + x, 'tv-y' + y, 'tv-w' + w, 'tv-h' + h);
            var align = safeToken(element.align, 'left');
            if (align === 'center' || align === 'right') {
                block.classList.add('tv-align--' + align);
            }
            var textSize = safeToken(element.textSize, 'md');
            if (textSize !== 'sm' && textSize !== 'md' && textSize !== 'lg' && textSize !== 'xl') {
                textSize = 'md';
            }
            block.classList.add('tv-size--' + textSize);
        }

        function slideElements(slide) {
            if (slide.elements && slide.elements.length) {
                return slide.elements;
            }
            try {
                var parsed = JSON.parse(slide.elementsJson || '[]');
                return Array.isArray(parsed) ? parsed : [];
            } catch (e) {
                return [];
            }
        }

        function buildSlide(slide, i, data, rules) {
            var textTheme = slide.textTheme === 'dark' ? 'dark' : 'light';
            var section = el('section', 'tv-slide tv-slide--layout-' + safeToken(slide.layoutTemplate, 'canvas').replace(/_/g, '-')
                    + ' tv-slide--text-' + textTheme);
            section.setAttribute('data-tv-slide', String(i));
            section.setAttribute('aria-label', slide.title || ('Slide ' + (i + 1)));
            var bg = safeHex(slide.backgroundColor, null);
            if (bg) {
                rules.push('.tv-slide[data-tv-slide="' + i + '"] { background-color: ' + bg + '; }');
            }
            var canvas = el('div', 'tv-canvas');
            slideElements(slide).forEach(function (element, j) {
                if (!element) {
                    return;
                }
                var block = buildElement(element, data);
                if (!block) {
                    return;
                }
                placeBlock(block, element);
                var accent = safeHex(element.accentColor, null);
                if (accent) {
                    var key = i + '-' + j;
                    block.setAttribute('data-tv-el', key);
                    rules.push('[data-tv-el="' + key + '"] { --tv-accent: ' + accent + '; }');
                }
                canvas.appendChild(block);
            });
            section.appendChild(canvas);
            return section;
        }

        // ---- applying a payload ---------------------------------------------------------------------

        function applyBranding(p, rules) {
            var b = p.branding || {};
            var primary = safeHex(b.primaryColor, '#1B365D');
            var accent = safeHex(b.accentColor, '#0072C6');
            rules.push(':root { --tv-primary: ' + primary + '; --tv-accent: ' + accent + '; }');

            var theme = safeToken(b.bgTheme, 'dark');
            if (theme !== 'light' && theme !== 'school_brand') {
                theme = 'dark';
            }
            body.classList.remove('tv-theme--dark', 'tv-theme--light', 'tv-theme--school_brand');
            body.classList.add('tv-theme--' + theme);
            body.classList.toggle('tv-body--clock-off', b.showClockCorner === false);
            body.classList.toggle('tv-body--period-off', b.showPeriodCorner === false);

            setText(q('[data-tv-school]', stage), p.schoolName || b.schoolName || '');
            var stationBits = [p.stationName, p.roomLabel ? 'Room ' + p.roomLabel : null].filter(Boolean);
            setText(q('[data-tv-station]', stage), stationBits.join(' \u00b7 '));
            if (p.schoolName) {
                document.title = p.schoolName;
            }

            var mark = q('[data-tv-brand-mark]', stage);
            if (mark) {
                clear(mark);
                var logo = safeImageUrl(b.logoUrl);
                var initials = initialsOf(b.logoText || p.schoolName || '');
                if (logo) {
                    var img = el('img', 'tv-brand__logo');
                    img.alt = '';
                    img.addEventListener('error', function () {
                        clear(mark);
                        setText(mark, initials);
                    });
                    img.src = logo;
                    mark.appendChild(img);
                } else {
                    setText(mark, initials);
                }
            }

            var items = [];
            if (b.tickerEnabled !== false && b.tickerText) {
                items.push(b.tickerText);
            }
            ((p.liveData && p.liveData.announcements) || []).slice(0, 5).forEach(function (a) {
                if (a && a.title) {
                    items.push(a.title);
                }
            });
            var tickerText = items.join('     \u2022     ');
            if (tickerTrack && tickerTrack.textContent !== tickerText) {
                setText(tickerTrack, tickerText);
            }
            show(tickerEl, b.tickerEnabled !== false && tickerText.length > 0);
        }

        function applyEmergency(p) {
            var e = p.emergencyOverride;
            var active = !!(e && e.active);
            body.classList.toggle('is-emergency', active);
            show(emergencyEl, active);
            if (!active) {
                return;
            }
            var level = safeToken(e.alertLevel, 'info');
            emergencyEl.className = 'tv-emergency tv-emergency--' + level;
            setText(q('[data-tv-emergency-level]', emergencyEl), alertLabel(level));
            setText(q('[data-tv-emergency-headline]', emergencyEl), e.headline || 'Emergency');
            setText(q('[data-tv-emergency-instructions]', emergencyEl), e.instructions || '');
            var when = parseInstant(e.activatedAt);
            setText(q('[data-tv-emergency-meta]', emergencyEl),
                    (e.schoolName || p.schoolName || '') + (isNaN(when) ? '' : ' \u00b7 since ' + clockText(new Date(when))));
        }

        function applySlides(p, rules) {
            var slides = p.activeSlides || [];
            var data = p.liveData || {};
            var deckSeconds = p.deck && p.deck.defaultSlideSeconds ? p.deck.defaultSlideSeconds : 15;
            var currentId = slideIds.length ? slideIds[index] : null;

            clear(slidesHost);
            slideNodes = [];
            slideIds = [];
            slideDurations = [];
            if (!slides.length) {
                var empty = el('section', 'tv-slide tv-slide--empty is-active');
                empty.appendChild(el('p', 'tv-empty', 'No slides are scheduled for today.'));
                slidesHost.appendChild(empty);
                index = 0;
                return;
            }
            slides.forEach(function (slide, i) {
                var node = buildSlide(slide, i, data, rules);
                slidesHost.appendChild(node);
                slideNodes.push(node);
                slideIds.push(slide.id);
                slideDurations.push(clampInt(slide.durationSeconds || deckSeconds, 5, 180, 15) * 1000);
            });
            var keep = currentId === null ? -1 : slideIds.indexOf(currentId);
            if (keep >= 0) {
                index = keep;
            } else {
                index = 0;
                slideStartedAt = Date.now();
            }
            slideNodes[index].classList.add('is-active');
        }

        function applyPayload(p) {
            if (!p || typeof p !== 'object') {
                return;
            }
            payload = p;
            var rules = [];
            applyBranding(p, rules);
            applyEmergency(p);
            var signature = JSON.stringify([p.activeSlides, p.liveData, p.deck && p.deck.defaultSlideSeconds]);
            if (signature !== lastSlidesSignature || !slideNodes.length) {
                lastSlidesSignature = signature;
                applySlides(p, rules);
                applyRules(rules);
            } else {
                // Keep the slide rules from the last render; only branding colors may have changed.
                applySlidesRulesOnly(p, rules);
            }
            tickCorner();
        }

        function applySlidesRulesOnly(p, rules) {
            (p.activeSlides || []).forEach(function (slide, i) {
                var bg = safeHex(slide.backgroundColor, null);
                if (bg) {
                    rules.push('.tv-slide[data-tv-slide="' + i + '"] { background-color: ' + bg + '; }');
                }
                slideElements(slide).forEach(function (element, j) {
                    var accent = element ? safeHex(element.accentColor, null) : null;
                    if (accent) {
                        rules.push('[data-tv-el="' + i + '-' + j + '"] { --tv-accent: ' + accent + '; }');
                    }
                });
            });
            applyRules(rules);
        }

        // ---- clock, period corner, rotation ---------------------------------------------------------

        function tickCorner() {
            var now = new Date();
            setText(q('[data-tv-clock]', stage), clockText(now));
            setText(q('[data-tv-date]', stage), now.toLocaleDateString([], { weekday: 'long', month: 'long', day: 'numeric' }));
            var bell = payload && payload.liveData ? payload.liveData.bellSchedule : null;
            var status = periodStatus(bell);
            if (status.current) {
                setText(q('[data-tv-period-name]', periodEl), status.current.name || status.current.code || 'Class');
                setText(q('[data-tv-period-left]', periodEl),
                        status.minutesLeft + (status.minutesLeft === 1 ? ' minute left' : ' minutes left'));
                show(periodEl, true);
            } else if (status.next) {
                setText(q('[data-tv-period-name]', periodEl), 'Next: ' + (status.next.name || status.next.code || 'Class'));
                setText(q('[data-tv-period-left]', periodEl), 'starts at ' + (status.next.startsAt || ''));
                show(periodEl, true);
            } else {
                show(periodEl, false);
            }
        }

        function tickRotation() {
            if (!slideNodes.length) {
                if (progress) {
                    progress.value = 0;
                }
                return;
            }
            var duration = slideDurations[index] || 15000;
            var elapsed = Date.now() - slideStartedAt;
            if (elapsed >= duration) {
                if (slideNodes.length > 1) {
                    slideNodes[index].classList.remove('is-active');
                    index = (index + 1) % slideNodes.length;
                    slideNodes[index].classList.add('is-active');
                }
                slideStartedAt = Date.now();
                elapsed = 0;
            }
            if (progress) {
                progress.value = Math.min(1000, Math.round((elapsed / duration) * 1000));
            }
        }

        // ---- refresh + offline cache ----------------------------------------------------------------

        function saveCache(p) {
            storeSet(localStorage, CACHE_KEY, JSON.stringify({ savedAt: Date.now(), payload: p }));
        }

        function loadCache() {
            var raw = storeGet(localStorage, CACHE_KEY);
            if (!raw) {
                return null;
            }
            try {
                var parsed = JSON.parse(raw);
                return parsed && parsed.payload ? parsed.payload : null;
            } catch (e) {
                return null;
            }
        }

        function refreshSeconds() {
            if (payload && payload.emergencyOverride && payload.emergencyOverride.active) {
                return EMERGENCY_REFRESH_SECONDS;
            }
            var fromServer = payload && payload.meta ? parseInt(payload.meta.pollSeconds, 10) : NaN;
            return isNaN(fromServer) ? DEFAULT_REFRESH_SECONDS : Math.max(10, Math.min(DEFAULT_REFRESH_SECONDS, fromServer));
        }

        function scheduleRefresh() {
            if (refreshTimer) {
                clearTimeout(refreshTimer);
            }
            refreshTimer = setTimeout(refresh, refreshSeconds() * 1000);
        }

        function refresh() {
            jsonRequest(deckUrl, 'GET')
                .then(function (res) {
                    if (res.status === 401) {
                        storeRemove(localStorage, CACHE_KEY);
                        window.location.replace('/tv/pair?fresh=1');
                        return;
                    }
                    if (res.status === 423) {
                        storeRemove(localStorage, CACHE_KEY);
                        show(pausedEl, true);
                        show(offlineEl, false);
                        return;
                    }
                    if (res.status === 200 && res.data) {
                        show(pausedEl, false);
                        show(offlineEl, false);
                        saveCache(res.data);
                        applyPayload(res.data);
                        return;
                    }
                    show(offlineEl, true);
                })
                .catch(function () {
                    show(offlineEl, true);
                })
                .then(scheduleRefresh, scheduleRefresh);
        }

        // ---- start-up -------------------------------------------------------------------------------

        var initial = null;
        var rawInitial = stage.getAttribute('data-initial-payload');
        if (rawInitial) {
            try {
                initial = JSON.parse(rawInitial);
            } catch (e) {
                initial = null;
            }
        }
        if (initial) {
            saveCache(initial);
            applyPayload(initial);
            scheduleRefresh();
        } else {
            var cached = loadCache();
            if (cached) {
                applyPayload(cached);
                show(offlineEl, true);
            }
            refresh();
        }

        tickCorner();
        setInterval(tickCorner, 1000);
        setInterval(tickRotation, 200);

        // Keep the panel awake where the browser allows it.
        if (navigator.wakeLock && typeof navigator.wakeLock.request === 'function') {
            var requestWake = function () {
                navigator.wakeLock.request('screen').catch(function () { /* not granted */ });
            };
            requestWake();
            document.addEventListener('visibilitychange', function () {
                if (document.visibilityState === 'visible') {
                    requestWake();
                }
            });
        }

        // A long-running TV picks up new player code and frees memory twice a day, only when online.
        setTimeout(function () {
            if (navigator.onLine !== false) {
                window.location.reload();
            }
        }, 12 * 60 * 60 * 1000);
    }

    // ---- formatting helpers -------------------------------------------------------------------------

    function capitalize(text) {
        var s = String(text || '').replace(/_/g, ' ');
        return s ? s.charAt(0).toUpperCase() + s.slice(1) : s;
    }

    function formatInt(value) {
        var n = Number(value);
        return isNaN(n) ? '0' : Math.round(n).toLocaleString();
    }

    function formatPercent(value) {
        var n = Number(value);
        return isNaN(n) ? '--' : n.toFixed(1) + '%';
    }

    function initialsOf(text) {
        var words = String(text || '').trim().split(/\s+/).filter(Boolean);
        if (!words.length) {
            return '';
        }
        if (words.length === 1) {
            return words[0].slice(0, 3).toUpperCase();
        }
        return words.slice(0, 3).map(function (w) { return w.charAt(0); }).join('').toUpperCase();
    }

    function daysUntil(isoDate) {
        var m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(isoDate || '');
        if (!m) {
            return null;
        }
        var target = new Date(parseInt(m[1], 10), parseInt(m[2], 10) - 1, parseInt(m[3], 10));
        var now = new Date();
        var today = new Date(now.getFullYear(), now.getMonth(), now.getDate());
        var diff = Math.round((target.getTime() - today.getTime()) / 86400000);
        return diff < 0 ? null : diff;
    }

    function alertLabel(level) {
        switch (level) {
            case 'lockdown': return 'LOCKDOWN';
            case 'secure': return 'SECURE';
            case 'hold': return 'HOLD';
            case 'evacuate': return 'EVACUATE';
            case 'shelter': return 'SHELTER';
            case 'weather': return 'WEATHER ALERT';
            case 'dismissal': return 'DISMISSAL';
            default: return 'ALERT';
        }
    }

    // ---- entry --------------------------------------------------------------------------------------

    function boot() {
        var page = document.body ? document.body.getAttribute('data-tv-page') : null;
        if (page === 'pair') {
            initPair();
        } else if (page === 'player') {
            initPlayer();
        }
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', boot);
    } else {
        boot();
    }
}());
