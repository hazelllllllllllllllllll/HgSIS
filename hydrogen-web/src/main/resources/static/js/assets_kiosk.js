/* Hydrogen SIS Barcode Scan Kiosk: pure vanilla JS, zero external dependencies, strict CSP-nonce safe.
   Handles sub-2-second focus-locked keyboard-wedge scanner loops for Checkout, Collection ([1]-[6] hotkeys),
   1-tx Loaner Swap, and Shelf Audit, plus Web Audio feedback tones, elapsed-ms result banner, and Ctrl+Z undo. */
(function () {
  'use strict';

  var damageForm = document.querySelector('[data-ast-damage-form]');
  if (damageForm) {
    var covSel = damageForm.querySelector('[data-ast-coverage]');
    var policeWrap = damageForm.querySelector('[data-ast-police-wrap]');
    var assessedInp = damageForm.querySelector('[data-ast-assessed]');
    var waivedInp = damageForm.querySelector('[data-ast-waived]');
    var billableOut = damageForm.querySelector('[data-ast-billable]');

    function syncDamageUi() {
      var cov = covSel ? covSel.value : '';
      if (policeWrap) {
        policeWrap.hidden = cov !== 'police_report_waived';
      }
      var assessed = parseFloat((assessedInp ? assessedInp.value : '0').replace(/[^0-9.]/g, '')) || 0;
      var waived = parseFloat((waivedInp ? waivedInp.value : '0').replace(/[^0-9.]/g, '')) || 0;
      if (cov === 'manufacturer_warranty' || cov === 'normal_wear_waived' || cov === 'police_report_waived') {
        waived = assessed;
      }
      var billable = Math.max(0, assessed - waived);
      if (billableOut) {
        billableOut.textContent = '$' + billable.toFixed(2);
      }
    }

    if (covSel) { covSel.addEventListener('change', syncDamageUi); }
    if (assessedInp) { assessedInp.addEventListener('input', syncDamageUi); }
    if (waivedInp) { waivedInp.addEventListener('input', syncDamageUi); }
    syncDamageUi();
  }

  var root = document.querySelector('[data-ast-kiosk]');
  if (!root) {
    return;
  }

  var mode = root.getAttribute('data-ast-mode') || 'checkout';
  var resultBanner = document.querySelector('[data-ast-result]');
  var resultTitle = document.querySelector('[data-ast-result-title]');
  var resultText = document.querySelector('[data-ast-result-text]');
  var resultActions = document.querySelector('[data-ast-result-actions]');
  var recentList = document.querySelector('[data-ast-recent-list]');
  var undoBtn = document.querySelector('[data-ast-undo]');
  var rapidCheck = document.getElementById('ast-rapid-fire');
  var soundCheck = document.getElementById('ast-sound');
  var sessionSelect = document.getElementById('ast-session-select');

  var tallyCo = document.querySelector('[data-ast-tally="checked_out"]');
  var tallyRet = document.querySelector('[data-ast-tally="returned"]');
  var tallyDmg = document.querySelector('[data-ast-tally="damage"]');
  var tallyErr = document.querySelector('[data-ast-tally="errors"]');

  var lastAssignmentId = null;
  var audioCtx = null;

  function csrfToken() {
    var input = root.querySelector('input[name="_csrf"]');
    return input ? input.value : '';
  }

  function playTone(ok) {
    if (soundCheck && !soundCheck.checked) {
      return;
    }
    var Ctx = globalThis.AudioContext || globalThis.webkitAudioContext;
    if (!Ctx) {
      return;
    }
    try {
      if (!audioCtx) {
        audioCtx = new Ctx();
      }
      var osc = audioCtx.createOscillator();
      var gain = audioCtx.createGain();
      osc.type = ok ? 'sine' : 'square';
      osc.frequency.setValueAtTime(ok ? 880 : 440, audioCtx.currentTime);
      if (!ok) {
        osc.frequency.setValueAtTime(220, audioCtx.currentTime + 0.08);
      }
      gain.gain.setValueAtTime(0.08, audioCtx.currentTime);
      gain.gain.exponentialRampToValueAtTime(0.001, audioCtx.currentTime + (ok ? 0.12 : 0.22));
      osc.connect(gain);
      gain.connect(audioCtx.destination);
      osc.start();
      osc.stop(audioCtx.currentTime + (ok ? 0.13 : 0.23));
    } catch (_err) {
      // Audio playback blocked by browser autoplay policy; visual banner still communicates state.
    }
  }

  function formatElapsed(ms) {
    if (!ms || ms < 1000) {
      return (ms || 1) + ' ms';
    }
    return (ms / 1000).toFixed(2) + ' s';
  }

  function bumpTally(el) {
    if (!el) {
      return;
    }
    var n = parseInt(el.textContent || '0', 10);
    if (!isNaN(n)) {
      el.textContent = String(n + 1);
    }
  }

  function clearChildren(el) {
    while (el && el.firstChild) {
      el.removeChild(el.firstChild);
    }
  }

  function showResult(tone, headline, detail, elapsedMs, actionSpec) {
    if (!resultBanner || !resultTitle || !resultText) {
      return;
    }
    resultBanner.hidden = false;
    resultBanner.className = 'ast-banner ' + (tone === 'ok'
      ? 'ast-banner--ok'
      : tone === 'warn' ? 'ast-banner--warn' : 'ast-banner--danger');
    resultBanner.setAttribute('aria-live', tone === 'danger' ? 'assertive' : 'polite');
    resultTitle.textContent = headline || '';
    clearChildren(resultText);
    if (detail) {
      resultText.appendChild(document.createTextNode(detail));
    }
    if (typeof elapsedMs === 'number' && elapsedMs > 0) {
      if (detail) {
        resultText.appendChild(document.createTextNode(' · '));
      }
      var span = document.createElement('span');
      span.className = 'b3c-num';
      span.textContent = formatElapsed(elapsedMs);
      resultText.appendChild(span);
    }
    if (resultActions) {
      clearChildren(resultActions);
      if (actionSpec && actionSpec.label && typeof actionSpec.onClick === 'function') {
        var btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'app-button app-button--standard';
        btn.textContent = actionSpec.label;
        btn.addEventListener('click', actionSpec.onClick);
        resultActions.appendChild(btn);
      }
    }
  }

  function prependRecentScan(tag, directionWord, personName, modelDisplay, tone, chipText) {
    if (!recentList) {
      return;
    }
    var emptyNotice = document.querySelector('[data-ast-recent-empty]');
    if (emptyNotice) {
      emptyNotice.hidden = true;
    }
    var li = document.createElement('li');
    var head = document.createElement('div');
    head.className = 'ast-scans__head';

    var now = new Date();
    var ts = document.createElement('span');
    ts.className = 'b3c-num';
    ts.textContent = now.toTimeString().slice(0, 8);
    head.appendChild(ts);

    var tagSpan = document.createElement('strong');
    tagSpan.className = 'b3c-num';
    tagSpan.textContent = tag || '';
    head.appendChild(tagSpan);

    if (personName) {
      var dirSpan = document.createElement('span');
      dirSpan.textContent = directionWord + ' ';
      head.appendChild(dirSpan);

      var nameSpan = document.createElement('span');
      nameSpan.setAttribute('data-pii-blur', 'true');
      nameSpan.textContent = personName;
      head.appendChild(nameSpan);
    }

    var chip = document.createElement('span');
    chip.className = 'b3c-chip ' + (tone === 'warn'
      ? 'b3c-chip--warn'
      : tone === 'danger' ? 'b3c-chip--alert' : 'b3c-chip--ok');
    chip.textContent = chipText;
    head.appendChild(chip);

    var meta = document.createElement('p');
    meta.className = 'ast-scans__meta';
    meta.textContent = modelDisplay || '';

    li.appendChild(head);
    li.appendChild(meta);
    recentList.insertBefore(li, recentList.firstChild);

    while (recentList.children.length > 25) {
      recentList.removeChild(recentList.lastChild);
    }
  }

  function postJson(url, payload) {
    var headers = {
      'Content-Type': 'application/json',
      'Accept': 'application/json'
    };
    var token = csrfToken();
    if (token) {
      headers['X-CSRF-TOKEN'] = token;
    }
    return fetch(url, {
      method: 'POST',
      credentials: 'same-origin',
      headers: headers,
      body: JSON.stringify(payload)
    }).then(function (resp) {
      return resp.json().then(function (data) {
        return { status: resp.status, data: data };
      });
    });
  }

  // ---- Checkout mode ----------------------------------------------------------------------------------

  if (mode === 'checkout') {
    var form = document.getElementById('ast-checkout-form');
    var studentInput = document.getElementById('ast-student-barcode');
    var studentIdField = document.getElementById('ast-student-id');
    var matchBox = document.querySelector('[data-ast-borrower-match]');
    var assetInput = document.getElementById('ast-asset-barcode');
    var chargerBox = document.getElementById('ast-charger-issued');
    var caseBox = document.getElementById('ast-case-issued');
    var multiItemBox = document.getElementById('ast-multi-item');

    function selectedKind() {
      var checked = form ? form.querySelector('input[name="assignmentKind"]:checked') : null;
      return checked ? checked.value : 'primary_1to1';
    }

    function clearBorrower() {
      if (studentIdField) { studentIdField.value = ''; }
      if (studentInput) { studentInput.value = ''; }
      if (assetInput) { assetInput.value = ''; }
      if (matchBox) {
        clearChildren(matchBox);
        matchBox.hidden = true;
      }
      if (studentInput) { studentInput.focus(); }
    }

    function renderBorrowerMatch(b) {
      if (!matchBox) {
        return;
      }
      clearChildren(matchBox);
      matchBox.hidden = false;
      var nameEl = document.createElement('strong');
      nameEl.setAttribute('data-pii-blur', 'true');
      nameEl.textContent = (b.preferredFirstName || b.firstName) + ' ' + b.lastName;
      matchBox.appendChild(nameEl);

      var meta = document.createElement('span');
      meta.className = 'b3c-quiet';
      meta.textContent = ' · Grade ' + (b.gradeLevel || '-') + ' · ' + (b.schoolName || '');
      matchBox.appendChild(meta);

      var agr = document.createElement('span');
      var signed = b.agreementStatus === 'signed_portal' || b.agreementStatus === 'signed_paper';
      agr.className = 'b3c-chip ' + (signed ? 'b3c-chip--ok' : 'b3c-chip--warn');
      agr.textContent = signed
        ? (b.adpEnrolled ? 'Agreement signed · ADP active' : 'Agreement signed')
        : 'Agreement pending';
      matchBox.appendChild(agr);

      var openChip = document.createElement('span');
      openChip.className = 'b3c-chip ' + (b.overdueLoanerCount > 0 ? 'b3c-chip--alert' : '');
      openChip.textContent = b.openAssetCount + ' item(s) out';
      matchBox.appendChild(openChip);
    }

    function lookupBorrowerAndAdvance() {
      var q = studentInput ? studentInput.value.trim() : '';
      if (!q) {
        return;
      }
      fetch('/assets/api/lookup-borrower?q=' + encodeURIComponent(q), {
        credentials: 'same-origin',
        headers: { 'Accept': 'application/json' }
      }).then(function (r) { return r.json(); }).then(function (list) {
        if (!Array.isArray(list) || list.length === 0) {
          playTone(false);
          bumpTally(tallyErr);
          showResult('danger', 'No student matched ' + q, 'Check the student ID barcode or school scope.', 0);
          if (studentInput) { studentInput.select(); studentInput.focus(); }
          return;
        }
        var b = list[0];
        if (studentIdField) { studentIdField.value = String(b.studentId); }
        renderBorrowerMatch(b);
        if (assetInput) { assetInput.focus(); assetInput.select(); }
      }).catch(function () {
        playTone(false);
        showResult('danger', 'Unable to look up student', 'Retry or submit the form directly.', 0);
      });
    }

    function submitCheckout(forceReassign) {
      var sid = studentIdField ? parseInt(studentIdField.value, 10) : 0;
      var barcode = assetInput ? assetInput.value.trim() : '';
      if (!sid || isNaN(sid)) {
        playTone(false);
        showResult('danger', 'Scan a student ID first', '', 0);
        if (studentInput) { studentInput.focus(); }
        return;
      }
      if (!barcode) {
        if (assetInput) { assetInput.focus(); }
        return;
      }
      var sessId = sessionSelect && sessionSelect.value ? parseInt(sessionSelect.value, 10) : null;
      postJson('/assets/api/kiosk/checkout', {
        studentId: sid,
        assetBarcode: barcode,
        assignmentKind: selectedKind(),
        chargerIssued: chargerBox ? chargerBox.checked : false,
        caseIssued: caseBox ? caseBox.checked : false,
        sessionId: sessId && !isNaN(sessId) ? sessId : null,
        forceReassign: !!forceReassign
      }).then(function (res) {
        var d = res.data;
        if (d.ok) {
          lastAssignmentId = d.assignmentId || null;
          if (undoBtn) { undoBtn.disabled = !lastAssignmentId; }
          playTone(true);
          bumpTally(tallyCo);
          showResult('ok', d.headline, d.detail, d.elapsedMs);
          prependRecentScan(d.assetTag, 'to', d.studentName, d.modelDisplay, 'ok', 'Checked out');
          if (assetInput) { assetInput.value = ''; }
          if (multiItemBox && multiItemBox.checked) {
            if (assetInput) { assetInput.focus(); }
          } else if (!rapidCheck || rapidCheck.checked) {
            clearBorrower();
          } else if (assetInput) {
            assetInput.focus();
          }
        } else if (d.conflictAlreadyCheckedOut) {
          playTone(false);
          bumpTally(tallyErr);
          showResult('danger', d.headline, d.detail, d.elapsedMs, {
            label: 'Check in and reassign',
            onClick: function () { submitCheckout(true); }
          });
          if (assetInput) { assetInput.focus(); assetInput.select(); }
        } else {
          playTone(false);
          bumpTally(tallyErr);
          showResult('danger', d.headline || 'Checkout failed', d.detail || '', d.elapsedMs);
          if (assetInput) { assetInput.focus(); assetInput.select(); }
        }
      }).catch(function () {
        playTone(false);
        bumpTally(tallyErr);
        showResult('danger', 'Checkout request failed', 'Check your connection and retry.', 0);
      });
    }

    if (studentInput) {
      studentInput.addEventListener('keydown', function (ev) {
        if (ev.key === 'Enter') {
          ev.preventDefault();
          lookupBorrowerAndAdvance();
        }
      });
    }
    if (assetInput) {
      assetInput.addEventListener('keydown', function (ev) {
        if (ev.key === 'Enter') {
          ev.preventDefault();
          submitCheckout(false);
        }
      });
    }
    if (form) {
      form.addEventListener('submit', function (ev) {
        ev.preventDefault();
        if (!studentIdField || !studentIdField.value) {
          lookupBorrowerAndAdvance();
        } else {
          submitCheckout(false);
        }
      });
    }
    var clearBtn = document.querySelector('[data-ast-clear-borrower]');
    if (clearBtn) {
      clearBtn.addEventListener('click', clearBorrower);
    }
  }

  // ---- Collection mode ([1]-[6] condition hotkeys) ----------------------------------------------------

  if (mode === 'collection') {
    var colForm = document.getElementById('ast-collection-form');
    var colInput = document.getElementById('ast-collect-barcode');
    var hotkeyInput = document.getElementById('ast-condition-hotkey');
    var hotkeyButtons = Array.prototype.slice.call(document.querySelectorAll('[data-ast-hotkey]'));

    function selectHotkey(num) {
      var clamped = num >= 1 && num <= 6 ? num : 1;
      if (hotkeyInput) { hotkeyInput.value = String(clamped); }
      hotkeyButtons.forEach(function (btn) {
        var val = parseInt(btn.getAttribute('data-ast-hotkey'), 10);
        var active = val === clamped;
        btn.classList.toggle('app-button--main', active);
        btn.classList.toggle('app-button--standard', !active);
        btn.setAttribute('aria-pressed', active ? 'true' : 'false');
      });
      if (colInput) { colInput.focus(); }
    }

    hotkeyButtons.forEach(function (btn) {
      btn.addEventListener('click', function () {
        selectHotkey(parseInt(btn.getAttribute('data-ast-hotkey'), 10));
      });
    });

    document.addEventListener('keydown', function (ev) {
      if (ev.ctrlKey || ev.metaKey || ev.altKey) {
        return;
      }
      if (ev.key >= '1' && ev.key <= '6') {
        var active = document.activeElement;
        var emptyScan = active === colInput && colInput.value.trim() === '';
        var outsideText = !active || (active.tagName !== 'INPUT' && active.tagName !== 'TEXTAREA' && active.tagName !== 'SELECT');
        if (emptyScan || outsideText) {
          ev.preventDefault();
          selectHotkey(parseInt(ev.key, 10));
        }
      }
    });

    function submitCollect() {
      var barcode = colInput ? colInput.value.trim() : '';
      if (!barcode) {
        return;
      }
      var hk = hotkeyInput ? parseInt(hotkeyInput.value, 10) : 1;
      postJson('/assets/api/kiosk/collect', {
        assetBarcode: barcode,
        conditionHotkey: isNaN(hk) ? 1 : hk,
        chargerReturned: hk !== 2,
        caseReturned: true
      }).then(function (res) {
        var d = res.data;
        if (d.ok) {
          playTone(true);
          bumpTally(tallyRet);
          if (d.damageFlagged) { bumpTally(tallyDmg); }
          var tone = d.withdrawalCleared ? 'ok' : (d.damageFlagged ? 'warn' : 'ok');
          showResult(tone, d.headline, d.detail, d.elapsedMs);
          prependRecentScan(d.assetTag, 'from', d.studentName, d.modelDisplay, tone,
            d.withdrawalCleared ? 'Cleared' : (d.damageFlagged ? 'Damage' : 'Returned'));
          if (colInput) { colInput.value = ''; colInput.focus(); }
          if (!rapidCheck || rapidCheck.checked) {
            selectHotkey(1);
          }
        } else {
          playTone(false);
          bumpTally(tallyErr);
          showResult('danger', d.headline || 'Return failed', d.detail || '', d.elapsedMs);
          if (colInput) { colInput.focus(); colInput.select(); }
        }
      }).catch(function () {
        playTone(false);
        bumpTally(tallyErr);
        showResult('danger', 'Collection scan failed', 'Check your connection and retry.', 0);
      });
    }

    if (colInput) {
      colInput.addEventListener('keydown', function (ev) {
        if (ev.key === 'Enter') {
          ev.preventDefault();
          submitCollect();
        }
      });
    }
    if (colForm) {
      colForm.addEventListener('submit', function (ev) {
        ev.preventDefault();
        submitCollect();
      });
    }
  }

  // ---- Loaner Swap & Swap-Back mode (1-transaction atomic swap) ---------------------------------------

  if (mode === 'loaner_swap') {
    var swapForm = document.getElementById('ast-swap-form');
    var swapBackForm = document.getElementById('ast-swap-back-form');
    var brokenInput = document.getElementById('ast-broken-barcode');
    var loanerInput = document.getElementById('ast-loaner-barcode');
    var damageSelect = document.getElementById('ast-swap-damage');
    var sbPrimaryInput = document.getElementById('ast-sb-primary');
    var sbLoanerInput = document.getElementById('ast-sb-loaner');
    var sbNotesInput = document.getElementById('ast-sb-notes');
    var dirRadios = Array.prototype.slice.call(document.querySelectorAll('[data-ast-swap-dir]'));
    var damageHotkeys = Array.prototype.slice.call(document.querySelectorAll('[data-ast-swap-damage]'));

    function setSwapDirection(dir) {
      var isBack = dir === 'back';
      if (swapForm) { swapForm.hidden = isBack; }
      if (swapBackForm) { swapBackForm.hidden = !isBack; }
      if (isBack && sbPrimaryInput) {
        sbPrimaryInput.focus();
      } else if (!isBack && brokenInput) {
        brokenInput.focus();
      }
    }

    dirRadios.forEach(function (radio) {
      radio.addEventListener('change', function () {
        if (radio.checked) {
          setSwapDirection(radio.getAttribute('data-ast-swap-dir'));
        }
      });
    });
    setSwapDirection('out');

    function selectSwapDamage(code) {
      if (damageSelect) { damageSelect.value = code; }
      damageHotkeys.forEach(function (btn) {
        var active = btn.getAttribute('data-ast-swap-damage') === code;
        btn.classList.toggle('app-button--main', active);
        btn.classList.toggle('app-button--standard', !active);
        btn.setAttribute('aria-pressed', active ? 'true' : 'false');
      });
    }

    damageHotkeys.forEach(function (btn) {
      btn.addEventListener('click', function () {
        selectSwapDamage(btn.getAttribute('data-ast-swap-damage'));
        if (loanerInput) { loanerInput.focus(); }
      });
    });

    if (brokenInput) {
      brokenInput.addEventListener('keydown', function (ev) {
        if (ev.key === 'Enter' && brokenInput.value.trim() !== '') {
          ev.preventDefault();
          if (loanerInput) { loanerInput.focus(); }
        }
      });
    }

    function submitSwap() {
      var brokenCode = brokenInput ? brokenInput.value.trim() : '';
      var loanerCode = loanerInput ? loanerInput.value.trim() : '';
      if (!brokenCode || !loanerCode) {
        return;
      }
      postJson('/assets/api/kiosk/loaner-swap', {
        brokenAssetBarcode: brokenCode,
        loanerAssetBarcode: loanerCode,
        damageCode: damageSelect ? damageSelect.value : 'cracked_screen',
        severity: 'moderate'
      }).then(function (res) {
        var d = res.data;
        if (d.ok) {
          playTone(true);
          bumpTally(tallyCo);
          bumpTally(tallyDmg);
          showResult('ok', d.headline, d.detail, d.elapsedMs);
          prependRecentScan(d.swapLoanerTag, 'to', d.studentName, 'Swap for ' + d.assetTag, 'warn', 'Loaner swap');
          if (brokenInput) { brokenInput.value = ''; brokenInput.focus(); }
          if (loanerInput) { loanerInput.value = ''; }
        } else {
          playTone(false);
          bumpTally(tallyErr);
          showResult('danger', d.headline || 'Loaner swap failed', d.detail || '', d.elapsedMs);
          if (brokenInput) { brokenInput.focus(); }
        }
      }).catch(function () {
        playTone(false);
        bumpTally(tallyErr);
        showResult('danger', 'Loaner swap request failed', 'Retry or submit directly.', 0);
      });
    }

    if (loanerInput) {
      loanerInput.addEventListener('keydown', function (ev) {
        if (ev.key === 'Enter') {
          ev.preventDefault();
          submitSwap();
        }
      });
    }
    if (swapForm) {
      swapForm.addEventListener('submit', function (ev) {
        ev.preventDefault();
        submitSwap();
      });
    }

    if (sbPrimaryInput) {
      sbPrimaryInput.addEventListener('keydown', function (ev) {
        if (ev.key === 'Enter' && sbPrimaryInput.value.trim() !== '') {
          ev.preventDefault();
          if (sbLoanerInput) { sbLoanerInput.focus(); }
        }
      });
    }

    function submitSwapBack() {
      var primaryCode = sbPrimaryInput ? sbPrimaryInput.value.trim() : '';
      var loanerCode = sbLoanerInput ? sbLoanerInput.value.trim() : '';
      if (!primaryCode && !loanerCode) {
        return;
      }
      postJson('/assets/api/kiosk/swap-back', {
        primaryAssetBarcode: primaryCode || null,
        loanerAssetBarcode: loanerCode || null,
        resolutionNotes: sbNotesInput ? sbNotesInput.value.trim() : null
      }).then(function (res) {
        var d = res.data;
        if (d.ok) {
          playTone(true);
          bumpTally(tallyRet);
          showResult('ok', d.headline, d.detail, d.elapsedMs);
          prependRecentScan(d.primaryAssetTag, 'to', d.studentName, 'Swap-back (' + d.loanerAssetTag + ' returned)', 'ok', 'Swap-back');
          if (sbPrimaryInput) { sbPrimaryInput.value = ''; sbPrimaryInput.focus(); }
          if (sbLoanerInput) { sbLoanerInput.value = ''; }
          if (sbNotesInput) { sbNotesInput.value = ''; }
        } else {
          playTone(false);
          bumpTally(tallyErr);
          showResult('danger', d.headline || 'Swap-back failed', d.detail || '', d.elapsedMs);
          if (sbPrimaryInput) { sbPrimaryInput.focus(); }
        }
      }).catch(function () {
        playTone(false);
        bumpTally(tallyErr);
        showResult('danger', 'Swap-back request failed', 'Retry or submit directly.', 0);
      });
    }

    if (sbLoanerInput) {
      sbLoanerInput.addEventListener('keydown', function (ev) {
        if (ev.key === 'Enter') {
          ev.preventDefault();
          submitSwapBack();
        }
      });
    }
    if (swapBackForm) {
      swapBackForm.addEventListener('submit', function (ev) {
        ev.preventDefault();
        submitSwapBack();
      });
    }
  }

  // ---- Audit mode -------------------------------------------------------------------------------------

  if (mode === 'audit') {
    var auditForm = document.getElementById('ast-audit-form');
    var auditInput = document.getElementById('ast-audit-barcode');
    var auditSchool = document.getElementById('ast-audit-school');
    var auditLocation = document.getElementById('ast-audit-location');

    function submitAudit() {
      var barcode = auditInput ? auditInput.value.trim() : '';
      if (!barcode) {
        return;
      }
      var schoolVal = auditSchool ? parseInt(auditSchool.value, 10) : 0;
      postJson('/assets/api/kiosk/audit', {
        assetBarcode: barcode,
        schoolId: schoolVal,
        storageLocation: auditLocation ? auditLocation.value.trim() : ''
      }).then(function (res) {
        var d = res.data;
        if (d.ok) {
          playTone(true);
          showResult('ok', d.headline, d.detail, d.elapsedMs);
          prependRecentScan(d.assetTag, '', '', d.detail, 'ok', 'Verified');
          if (auditInput) { auditInput.value = ''; auditInput.focus(); }
        } else {
          playTone(false);
          bumpTally(tallyErr);
          showResult('danger', d.headline || 'Audit scan failed', d.detail || '', d.elapsedMs);
          if (auditInput) { auditInput.focus(); auditInput.select(); }
        }
      }).catch(function () {
        playTone(false);
        bumpTally(tallyErr);
        showResult('danger', 'Audit request failed', '', 0);
      });
    }

    if (auditInput) {
      auditInput.addEventListener('keydown', function (ev) {
        if (ev.key === 'Enter') {
          ev.preventDefault();
          submitAudit();
        }
      });
    }
    if (auditForm) {
      auditForm.addEventListener('submit', function (ev) {
        ev.preventDefault();
        submitAudit();
      });
    }
  }

  // ---- Global Kiosk shortcuts: Esc clears, Ctrl+Z undoes last checkout --------------------------------

  function runUndo() {
    if (!lastAssignmentId) {
      return;
    }
    var targetId = lastAssignmentId;
    postJson('/assets/api/kiosk/undo', { assignmentId: targetId }).then(function (res) {
      var d = res.data;
      if (d.ok) {
        lastAssignmentId = null;
        if (undoBtn) { undoBtn.disabled = true; }
        playTone(true);
        showResult('warn', d.headline, d.detail, d.elapsedMs);
        prependRecentScan(d.assetTag, 'from', d.studentName, 'Checkout undone', 'warn', 'Undone');
      } else {
        playTone(false);
        showResult('danger', d.headline || 'Unable to undo', d.detail || '', d.elapsedMs);
      }
    });
  }

  if (undoBtn) {
    undoBtn.addEventListener('click', runUndo);
  }

  document.addEventListener('keydown', function (ev) {
    if (ev.key === 'Escape') {
      var inputs = root.querySelectorAll('.ast-scan-input');
      Array.prototype.forEach.call(inputs, function (inp) { inp.value = ''; });
      if (inputs.length > 0) { inputs[0].focus(); }
    } else if ((ev.ctrlKey || ev.metaKey) && !ev.shiftKey && !ev.altKey && (ev.key === 'z' || ev.key === 'Z')) {
      if (lastAssignmentId) {
        ev.preventDefault();
        runUndo();
      }
    }
  });
})();
