/* Progressive enhancement for the Unified Communications Hub composer (/comms/new).
   Pure vanilla JS using createElement, textContent, classList, and hidden properties only.
   Supports both full page load and soft-nav (hydrogen:load). */
(function () {
  'use strict';

  function setSectionActive(section, active) {
    if (!section) {
      return;
    }
    section.hidden = !active;
    var controls = section.querySelectorAll('input, select, textarea, button');
    for (var i = 0; i < controls.length; i++) {
      var ctrl = controls[i];
      if (ctrl.hasAttribute('data-cm-always-enabled')) {
        continue;
      }
      ctrl.disabled = !active;
    }
  }

  function createField(labelText, inputEl, id) {
    var wrap = document.createElement('div');
    wrap.className = 'cm-field';
    var label = document.createElement('label');
    label.className = 'cm-field__label';
    label.setAttribute('for', id);
    label.textContent = labelText;
    inputEl.id = id;
    wrap.appendChild(label);
    wrap.appendChild(inputEl);
    return wrap;
  }

  function buildSignupRow(index) {
    var row = document.createElement('div');
    row.className = 'cm-item-row';
    row.setAttribute('data-cm-item-row', 'signup');

    var kindSelect = document.createElement('select');
    kindSelect.className = 'cm-select';
    kindSelect.name = 'itemKind';

    var optVol = document.createElement('option');
    optVol.value = 'volunteer_slot';
    optVol.textContent = 'Volunteer slot';
    kindSelect.appendChild(optVol);

    var optSup = document.createElement('option');
    optSup.value = 'supply_item';
    optSup.textContent = 'Supply item';
    kindSelect.appendChild(optSup);

    var labelInput = document.createElement('input');
    labelInput.type = 'text';
    labelInput.name = 'itemLabel';
    labelInput.className = 'cm-input';
    labelInput.maxLength = 160;
    labelInput.placeholder = 'e.g. Chaperone (9:00-11:30 AM) or Glue sticks';

    var detailInput = document.createElement('input');
    detailInput.type = 'text';
    detailInput.name = 'itemDetail';
    detailInput.className = 'cm-input';
    detailInput.maxLength = 300;
    detailInput.placeholder = 'Optional notes (room, drop-off time)';

    var qtyInput = document.createElement('input');
    qtyInput.type = 'number';
    qtyInput.name = 'itemQty';
    qtyInput.className = 'cm-input b3c-num';
    qtyInput.min = '1';
    qtyInput.max = '500';
    qtyInput.value = '2';

    var removeBtn = document.createElement('button');
    removeBtn.type = 'button';
    removeBtn.className = 'app-button app-button--standard';
    removeBtn.setAttribute('data-cm-remove-row', 'true');
    removeBtn.textContent = 'Remove';

    row.appendChild(createField('Slot type', kindSelect, 'cm-signup-kind-' + index));
    row.appendChild(createField('Slot or supply label', labelInput, 'cm-signup-label-' + index));
    row.appendChild(createField('Details (optional)', detailInput, 'cm-signup-detail-' + index));
    row.appendChild(createField('Qty needed', qtyInput, 'cm-signup-qty-' + index));
    row.appendChild(removeBtn);
    return row;
  }

  function buildPollRow(index) {
    var row = document.createElement('div');
    row.className = 'cm-item-row cm-item-row--poll';
    row.setAttribute('data-cm-item-row', 'poll');

    var kindHidden = document.createElement('input');
    kindHidden.type = 'hidden';
    kindHidden.name = 'itemKind';
    kindHidden.value = 'poll_option';

    var qtyHidden = document.createElement('input');
    qtyHidden.type = 'hidden';
    qtyHidden.name = 'itemQty';
    qtyHidden.value = '1';

    var labelInput = document.createElement('input');
    labelInput.type = 'text';
    labelInput.name = 'itemLabel';
    labelInput.className = 'cm-input';
    labelInput.maxLength = 160;
    labelInput.placeholder = 'Poll choice #' + index;

    var detailInput = document.createElement('input');
    detailInput.type = 'text';
    detailInput.name = 'itemDetail';
    detailInput.className = 'cm-input';
    detailInput.maxLength = 300;
    detailInput.placeholder = 'Optional description';

    var removeBtn = document.createElement('button');
    removeBtn.type = 'button';
    removeBtn.className = 'app-button app-button--standard';
    removeBtn.setAttribute('data-cm-remove-row', 'true');
    removeBtn.textContent = 'Remove';

    row.appendChild(kindHidden);
    row.appendChild(qtyHidden);
    row.appendChild(createField('Poll choice', labelInput, 'cm-poll-label-' + index));
    row.appendChild(createField('Extra detail (optional)', detailInput, 'cm-poll-detail-' + index));
    row.appendChild(removeBtn);
    return row;
  }

  function bindComposer(form) {
    if (!form || form.getAttribute('data-cm-bound') === 'true') {
      return;
    }
    form.setAttribute('data-cm-bound', 'true');

    var postKindSelect = form.querySelector('[data-cm-post-kind]');
    var audienceKindSelect = form.querySelector('[data-cm-audience-kind]');
    var deliveryModeSelect = form.querySelector('[data-cm-delivery-mode]');

    var rsvpPanel = form.querySelector('[data-cm-panel="rsvp"]');
    var signupPanel = form.querySelector('[data-cm-panel="signup"]');
    var pollPanel = form.querySelector('[data-cm-panel="poll"]');
    var formNoticePanel = form.querySelector('[data-cm-panel="form_notice"]');
    var duePanel = form.querySelector('[data-cm-panel="response_due"]');
    var urgentPanel = form.querySelector('[data-cm-panel="urgent"]');

    var schoolField = form.querySelector('[data-cm-audience-field="school"]');
    var gradeField = form.querySelector('[data-cm-audience-field="grade"]');
    var sectionField = form.querySelector('[data-cm-audience-field="section"]');
    var groupField = form.querySelector('[data-cm-audience-field="group"]');

    var signupContainer = form.querySelector('[data-cm-rows="signup"]');
    var pollContainer = form.querySelector('[data-cm-rows="poll"]');
    var addSignupBtn = form.querySelector('[data-cm-add-row="signup"]');
    var addPollBtn = form.querySelector('[data-cm-add-row="poll"]');

    var rowSeq = 100;

    function syncPostKind() {
      var kind = postKindSelect ? postKindSelect.value : 'announcement';
      var isRsvp = kind === 'rsvp';
      var isSignup = kind === 'signup';
      var isPoll = kind === 'poll';
      var isFormNotice = kind === 'form_notice';
      var isUrgent = kind === 'urgent';
      var needsDue = isRsvp || isSignup || isPoll || isFormNotice;

      setSectionActive(rsvpPanel, isRsvp);
      setSectionActive(signupPanel, isSignup);
      setSectionActive(pollPanel, isPoll);
      setSectionActive(formNoticePanel, isFormNotice);
      setSectionActive(duePanel, needsDue);

      if (isUrgent && deliveryModeSelect) {
        var urgentOpt = deliveryModeSelect.querySelector('option[value="urgent_override"]');
        if (urgentOpt && !urgentOpt.disabled) {
          deliveryModeSelect.value = 'urgent_override';
        }
      }

      var deliveryMode = deliveryModeSelect ? deliveryModeSelect.value : 'smart_digest';
      var showUrgent = isUrgent || deliveryMode === 'urgent_override';
      setSectionActive(urgentPanel, showUrgent);
    }

    function syncAudienceKind() {
      var audience = audienceKindSelect ? audienceKindSelect.value : 'school';
      setSectionActive(schoolField, audience === 'school' || audience === 'grade');
      setSectionActive(gradeField, audience === 'grade');
      setSectionActive(sectionField, audience === 'section');
      setSectionActive(groupField, audience === 'group');
    }

    if (postKindSelect) {
      postKindSelect.addEventListener('change', syncPostKind);
    }
    if (deliveryModeSelect) {
      deliveryModeSelect.addEventListener('change', syncPostKind);
    }
    if (audienceKindSelect) {
      audienceKindSelect.addEventListener('change', syncAudienceKind);
    }

    if (addSignupBtn && signupContainer) {
      addSignupBtn.addEventListener('click', function () {
        rowSeq += 1;
        var row = buildSignupRow(rowSeq);
        signupContainer.appendChild(row);
        var focusTarget = row.querySelector('input[name="itemLabel"]');
        if (focusTarget) {
          focusTarget.focus();
        }
      });
    }

    if (addPollBtn && pollContainer) {
      addPollBtn.addEventListener('click', function () {
        rowSeq += 1;
        var row = buildPollRow(rowSeq);
        pollContainer.appendChild(row);
        var focusTarget = row.querySelector('input[name="itemLabel"]');
        if (focusTarget) {
          focusTarget.focus();
        }
      });
    }

    form.addEventListener('click', function (event) {
      var btn = event.target && event.target.closest ? event.target.closest('[data-cm-remove-row]') : null;
      if (!btn) {
        return;
      }
      var row = btn.closest('[data-cm-item-row]');
      if (!row || !row.parentElement) {
        return;
      }
      var siblings = row.parentElement.querySelectorAll('[data-cm-item-row]');
      if (siblings.length <= 1) {
        var inputs = row.querySelectorAll('input[type="text"]');
        for (var i = 0; i < inputs.length; i++) {
          inputs[i].value = '';
        }
        return;
      }
      row.parentElement.removeChild(row);
    });

    syncPostKind();
    syncAudienceKind();
  }

  function initCommsHub() {
    var forms = document.querySelectorAll('[data-comms-composer]');
    for (var i = 0; i < forms.length; i++) {
      bindComposer(forms[i]);
    }
  }

  if (window.__hydrogenBound_commsHub) {
    initCommsHub();
    return;
  }
  window.__hydrogenBound_commsHub = true;

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', initCommsHub);
  } else {
    initCommsHub();
  }
  document.addEventListener('hydrogen:load', initCommsHub);
})();
