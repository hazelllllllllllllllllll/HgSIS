/* forms-builder.js: Strict-CSP Digital Form template builder and assignment targeting controller.
   Pure DOM construction only, same-origin only. */
(function () {
    'use strict';

    var FIELD_TYPES = [
        { value: 'checkbox', label: 'Checkbox (consent / check)' },
        { value: 'yes_no', label: 'Yes / No choice' },
        { value: 'text', label: 'Short or long text' },
        { value: 'date', label: 'Date picker' },
        { value: 'select', label: 'Dropdown select' },
        { value: 'emergency_contact', label: 'Emergency contact details' },
        { value: 'attestation', label: 'Attestation statement' }
    ];

    var LANGUAGES = [
        { code: 'en', label: 'English (en)', rtl: false },
        { code: 'es', label: 'Spanish (es)', rtl: false },
        { code: 'ar', label: 'Arabic (ar)', rtl: true },
        { code: 'bn', label: 'Bengali (bn)', rtl: false }
    ];

    function el(tag, className, text) {
        var node = document.createElement(tag);
        if (className) {
            node.className = className;
        }
        if (typeof text === 'string') {
            node.textContent = text;
        }
        return node;
    }

    function safeJsonParse(raw, fallback) {
        if (!raw || !raw.trim()) {
            return fallback;
        }
        try {
            var parsed = JSON.parse(raw);
            return parsed !== null && typeof parsed === 'object' ? parsed : fallback;
        } catch (_err) {
            return fallback;
        }
    }

    function normalizeKey(raw, index) {
        var cleaned = String(raw || '')
            .trim()
            .toLowerCase()
            .replace(/[^a-z0-9_.-]+/g, '_')
            .replace(/^[^a-z0-9]+/, '')
            .slice(0, 64);
        if (!cleaned) {
            return 'field_' + (index + 1);
        }
        return cleaned;
    }

    function initTemplateBuilder() {
        var root = document.querySelector('[data-df-builder]');
        if (!root || root.getAttribute('data-df-bound') === '1') {
            return;
        }
        root.setAttribute('data-df-bound', '1');

        var form = root.closest('form');
        var fieldsJsonEl = document.getElementById('df-fields-schema-json');
        var labelsJsonEl = document.getElementById('df-labels-json');
        var listEl = document.getElementById('df-fields-list');
        var countEl = document.getElementById('df-fields-count');
        var addTypeEl = document.getElementById('df-new-field-type');
        var addBtn = root.querySelector('[data-df-add-field]');
        var syncJsonBtn = root.querySelector('[data-df-sync-from-json]');
        var statusEl = document.getElementById('df-builder-status');

        if (!fieldsJsonEl || !labelsJsonEl || !listEl) {
            return;
        }

        var rawOverride = false;
        var state = {
            fields: [],
            labels: {
                en: { title: '', body: '', fields: {} },
                es: { title: '', body: '', fields: {} },
                ar: { title: '', body: '', fields: {} },
                bn: { title: '', body: '', fields: {} }
            }
        };

        function readLocalizedInputs() {
            LANGUAGES.forEach(function (lang) {
                var titleInput = document.getElementById('df-title-' + lang.code);
                var bodyInput = document.getElementById('df-body-' + lang.code);
                if (!state.labels[lang.code]) {
                    state.labels[lang.code] = { title: '', body: '', fields: {} };
                }
                if (titleInput) {
                    state.labels[lang.code].title = titleInput.value || '';
                }
                if (bodyInput) {
                    state.labels[lang.code].body = bodyInput.value || '';
                }
            });
        }

        function writeLocalizedInputs() {
            LANGUAGES.forEach(function (lang) {
                var entry = state.labels[lang.code] || { title: '', body: '', fields: {} };
                var titleInput = document.getElementById('df-title-' + lang.code);
                var bodyInput = document.getElementById('df-body-' + lang.code);
                if (titleInput) {
                    titleInput.value = entry.title || '';
                }
                if (bodyInput) {
                    bodyInput.value = entry.body || '';
                }
            });
        }

        function loadFromTextareas() {
            var parsedFields = safeJsonParse(fieldsJsonEl.value, []);
            if (!Array.isArray(parsedFields)) {
                parsedFields = [];
            }
            var parsedLabels = safeJsonParse(labelsJsonEl.value, {});

            LANGUAGES.forEach(function (lang) {
                var src = parsedLabels[lang.code] || {};
                var fieldLabels = (src.fields && typeof src.fields === 'object') ? src.fields : {};
                state.labels[lang.code] = {
                    title: typeof src.title === 'string' ? src.title : '',
                    body: typeof src.body === 'string' ? src.body : '',
                    fields: {}
                };
                Object.keys(fieldLabels).forEach(function (k) {
                    if (typeof fieldLabels[k] === 'string') {
                        state.labels[lang.code].fields[k] = fieldLabels[k];
                    }
                });
            });

            state.fields = parsedFields.map(function (item, idx) {
                var key = normalizeKey(item && item.key ? item.key : 'field_' + (idx + 1), idx);
                var type = item && typeof item.type === 'string' ? item.type : 'text';
                var validType = FIELD_TYPES.some(function (t) { return t.value === type; }) ? type : 'text';
                var opts = Array.isArray(item && item.options) ? item.options.map(String) : [];
                var defVal = item && typeof item.defaultValue === 'string' ? item.defaultValue : '';
                var langLabels = {};
                LANGUAGES.forEach(function (lang) {
                    var map = state.labels[lang.code].fields || {};
                    langLabels[lang.code] = typeof map[key] === 'string' ? map[key] : '';
                });
                return {
                    key: key,
                    type: validType,
                    required: Boolean(item && item.required),
                    optionsText: opts.join(', '),
                    defaultValue: defVal,
                    labels: langLabels
                };
            });

            if (state.fields.length === 0) {
                state.fields.push({
                    key: 'guardian_consent',
                    type: 'attestation',
                    required: true,
                    optionsText: '',
                    defaultValue: '',
                    labels: {
                        en: 'I have read and agree to this form.',
                        es: '',
                        ar: '',
                        bn: ''
                    }
                });
            }

            writeLocalizedInputs();
            rawOverride = false;
            renderFields();
            syncToTextareas();
        }

        function syncToTextareas() {
            readLocalizedInputs();

            var serializedFields = [];
            var labelsOut = {};
            LANGUAGES.forEach(function (lang) {
                var entry = state.labels[lang.code] || { title: '', body: '', fields: {} };
                var fieldMap = {};
                state.fields.forEach(function (f, idx) {
                    var cleanKey = normalizeKey(f.key, idx);
                    var textVal = f.labels && typeof f.labels[lang.code] === 'string'
                        ? f.labels[lang.code].trim()
                        : '';
                    if (textVal) {
                        fieldMap[cleanKey] = textVal;
                    }
                });
                var hasAnyContent = (entry.title && entry.title.trim())
                    || (entry.body && entry.body.trim())
                    || Object.keys(fieldMap).length > 0;
                if (lang.code === 'en' || hasAnyContent) {
                    labelsOut[lang.code] = {
                        title: (entry.title || '').trim(),
                        body: (entry.body || '').trim(),
                        fields: fieldMap
                    };
                }
            });

            state.fields.forEach(function (f, idx) {
                var cleanKey = normalizeKey(f.key, idx);
                var obj = {
                    key: cleanKey,
                    type: f.type,
                    required: Boolean(f.required)
                };
                if (f.type === 'select') {
                    obj.options = String(f.optionsText || '')
                        .split(',')
                        .map(function (s) { return s.trim(); })
                        .filter(function (s) { return s.length > 0; });
                }
                if (f.defaultValue && f.defaultValue.trim()) {
                    obj.defaultValue = f.defaultValue.trim();
                }
                serializedFields.push(obj);
            });

            fieldsJsonEl.value = JSON.stringify(serializedFields, null, 2);
            labelsJsonEl.value = JSON.stringify(labelsOut, null, 2);
            if (countEl) {
                countEl.textContent = String(state.fields.length);
            }
        }

        function updateStatus(message) {
            if (statusEl) {
                statusEl.textContent = message;
            }
        }

        function renderFields() {
            listEl.replaceChildren();
            if (countEl) {
                countEl.textContent = String(state.fields.length);
            }

            if (state.fields.length === 0) {
                var empty = el('div', 'df-empty-box', 'No fields yet. Choose a field type above and click Add field.');
                listEl.appendChild(empty);
                return;
            }

            state.fields.forEach(function (field, index) {
                var card = el('div', 'df-field-card');
                card.setAttribute('data-df-field-index', String(index));

                // Header
                var head = el('div', 'df-field-card__head');
                var titleWrap = el('div', 'df-field-card__title');
                titleWrap.appendChild(el('span', 'df-pill df-pill--accent', 'Field ' + (index + 1)));
                var keyPreview = el('span', 'df-code-key', field.key);
                titleWrap.appendChild(keyPreview);
                head.appendChild(titleWrap);

                var controls = el('div', 'df-field-card__controls');
                var upBtn = el('button', 'app-button app-button--standard', 'Move up');
                upBtn.type = 'button';
                upBtn.disabled = index === 0;
                upBtn.addEventListener('click', function () {
                    if (index > 0) {
                        var moved = state.fields.splice(index, 1)[0];
                        state.fields.splice(index - 1, 0, moved);
                        rawOverride = false;
                        renderFields();
                        syncToTextareas();
                    }
                });

                var downBtn = el('button', 'app-button app-button--standard', 'Move down');
                downBtn.type = 'button';
                downBtn.disabled = index === state.fields.length - 1;
                downBtn.addEventListener('click', function () {
                    if (index < state.fields.length - 1) {
                        var moved = state.fields.splice(index, 1)[0];
                        state.fields.splice(index + 1, 0, moved);
                        rawOverride = false;
                        renderFields();
                        syncToTextareas();
                    }
                });

                var removeBtn = el('button', 'app-button app-button--standard', 'Remove');
                removeBtn.type = 'button';
                removeBtn.disabled = state.fields.length <= 1;
                removeBtn.addEventListener('click', function () {
                    if (state.fields.length > 1) {
                        state.fields.splice(index, 1);
                        rawOverride = false;
                        renderFields();
                        syncToTextareas();
                    }
                });

                controls.appendChild(upBtn);
                controls.appendChild(downBtn);
                controls.appendChild(removeBtn);
                head.appendChild(controls);
                card.appendChild(head);

                // Body
                var body = el('div', 'df-field-card__body');
                var grid = el('div', 'df-field-card__grid');

                // Key input
                var keyField = el('div', 'app-field');
                var keyId = 'df-fld-key-' + index;
                var keyLabel = el('label', 'app-field__label', 'Field key');
                keyLabel.setAttribute('for', keyId);
                var keyInput = el('input', 'app-field__input df-code-key');
                keyInput.type = 'text';
                keyInput.id = keyId;
                keyInput.value = field.key;
                keyInput.maxLength = 64;
                keyInput.required = true;
                keyInput.placeholder = 'e.g. emergency_phone';
                keyInput.addEventListener('input', function () {
                    field.key = keyInput.value;
                    keyPreview.textContent = normalizeKey(field.key, index);
                    rawOverride = false;
                    syncToTextareas();
                });
                keyField.appendChild(keyLabel);
                keyField.appendChild(keyInput);
                grid.appendChild(keyField);

                // Type select
                var typeField = el('div', 'app-field');
                var typeId = 'df-fld-type-' + index;
                var typeLabel = el('label', 'app-field__label', 'Field type');
                typeLabel.setAttribute('for', typeId);
                var typeSelect = el('select', 'app-field__select');
                typeSelect.id = typeId;
                FIELD_TYPES.forEach(function (t) {
                    var opt = document.createElement('option');
                    opt.value = t.value;
                    opt.textContent = t.label;
                    if (t.value === field.type) {
                        opt.selected = true;
                    }
                    typeSelect.appendChild(opt);
                });
                typeField.appendChild(typeLabel);
                typeField.appendChild(typeSelect);
                grid.appendChild(typeField);

                // Default value + required
                var defField = el('div', 'app-field');
                var defId = 'df-fld-def-' + index;
                var defLabel = el('label', 'app-field__label', 'Default value (optional)');
                defLabel.setAttribute('for', defId);
                var defInput = el('input', 'app-field__input');
                defInput.type = 'text';
                defInput.id = defId;
                defInput.value = field.defaultValue || '';
                defInput.maxLength = 200;
                defInput.addEventListener('input', function () {
                    field.defaultValue = defInput.value;
                    rawOverride = false;
                    syncToTextareas();
                });
                defField.appendChild(defLabel);
                defField.appendChild(defInput);
                grid.appendChild(defField);

                body.appendChild(grid);

                // Required checkbox
                var reqWrap = el('label', 'app-check');
                var reqInput = document.createElement('input');
                reqInput.type = 'checkbox';
                reqInput.checked = Boolean(field.required);
                reqInput.addEventListener('change', function () {
                    field.required = reqInput.checked;
                    rawOverride = false;
                    syncToTextareas();
                });
                reqWrap.appendChild(reqInput);
                reqWrap.appendChild(el('span', null, 'Required before signature can be submitted'));
                body.appendChild(reqWrap);

                // Select options (visible only when type === 'select')
                var optsWrap = el('div', 'app-field df-field-card__options');
                optsWrap.hidden = field.type !== 'select';
                var optsId = 'df-fld-opts-' + index;
                var optsLabel = el('label', 'app-field__label', 'Dropdown options (comma-separated, required for Select)');
                optsLabel.setAttribute('for', optsId);
                var optsInput = el('input', 'app-field__input');
                optsInput.type = 'text';
                optsInput.id = optsId;
                optsInput.value = field.optionsText || '';
                optsInput.placeholder = 'e.g. School Bus, Parent Pickup, Walk Home';
                optsInput.addEventListener('input', function () {
                    field.optionsText = optsInput.value;
                    rawOverride = false;
                    syncToTextareas();
                });
                optsWrap.appendChild(optsLabel);
                optsWrap.appendChild(optsInput);
                body.appendChild(optsWrap);

                typeSelect.addEventListener('change', function () {
                    field.type = typeSelect.value;
                    optsWrap.hidden = field.type !== 'select';
                    rawOverride = false;
                    syncToTextareas();
                });

                // Multilingual field labels
                var langsGrid = el('div', 'df-field-card__langs');
                LANGUAGES.forEach(function (lang) {
                    var lf = el('div', 'app-field');
                    var lfId = 'df-fld-lbl-' + index + '-' + lang.code;
                    var lfLabel = el('label', 'app-field__label', 'Prompt label · ' + lang.label);
                    lfLabel.setAttribute('for', lfId);
                    var lfInput = el('input', 'app-field__input');
                    lfInput.type = 'text';
                    lfInput.id = lfId;
                    lfInput.maxLength = 240;
                    lfInput.value = (field.labels && field.labels[lang.code]) || '';
                    if (lang.rtl) {
                        lfInput.setAttribute('dir', 'rtl');
                    }
                    if (lang.code === 'en') {
                        lfInput.placeholder = 'Question or prompt shown to families';
                    }
                    lfInput.addEventListener('input', function () {
                        if (!field.labels) {
                            field.labels = {};
                        }
                        field.labels[lang.code] = lfInput.value;
                        rawOverride = false;
                        syncToTextareas();
                    });
                    lf.appendChild(lfLabel);
                    lf.appendChild(lfInput);
                    langsGrid.appendChild(lf);
                });
                body.appendChild(langsGrid);

                card.appendChild(body);
                listEl.appendChild(card);
            });
        }

        // Language tabs for template title & body copy
        var langTabs = root.querySelectorAll('[data-df-lang-tab]');
        var langPanels = root.querySelectorAll('[data-df-lang-panel]');
        langTabs.forEach(function (tab) {
            tab.addEventListener('click', function () {
                var target = tab.getAttribute('data-df-lang-tab');
                langTabs.forEach(function (t) {
                    t.setAttribute('aria-selected', t.getAttribute('data-df-lang-tab') === target ? 'true' : 'false');
                });
                langPanels.forEach(function (panel) {
                    panel.hidden = panel.getAttribute('data-df-lang-panel') !== target;
                });
            });
        });

        LANGUAGES.forEach(function (lang) {
            var titleInput = document.getElementById('df-title-' + lang.code);
            var bodyInput = document.getElementById('df-body-' + lang.code);
            if (titleInput) {
                titleInput.addEventListener('input', function () {
                    rawOverride = false;
                    syncToTextareas();
                });
            }
            if (bodyInput) {
                bodyInput.addEventListener('input', function () {
                    rawOverride = false;
                    syncToTextareas();
                });
            }
        });

        if (addBtn) {
            addBtn.addEventListener('click', function () {
                var chosenType = addTypeEl ? addTypeEl.value : 'text';
                var nextIdx = state.fields.length + 1;
                var defaultKey = chosenType + '_' + nextIdx;
                state.fields.push({
                    key: defaultKey,
                    type: chosenType,
                    required: chosenType === 'attestation' || chosenType === 'checkbox',
                    optionsText: chosenType === 'select' ? 'Option 1, Option 2' : '',
                    defaultValue: '',
                    labels: { en: '', es: '', ar: '', bn: '' }
                });
                rawOverride = false;
                renderFields();
                syncToTextareas();
                updateStatus('Added ' + chosenType + ' field (' + defaultKey + ').');
            });
        }

        fieldsJsonEl.addEventListener('input', function () {
            rawOverride = true;
        });
        labelsJsonEl.addEventListener('input', function () {
            rawOverride = true;
        });

        if (syncJsonBtn) {
            syncJsonBtn.addEventListener('click', function () {
                loadFromTextareas();
                updateStatus('Loaded field definitions and labels from JSON.');
            });
        }

        if (form) {
            form.addEventListener('submit', function () {
                if (!rawOverride) {
                    syncToTextareas();
                }
            });
        }

        loadFromTextareas();
    }

    function initAssignmentForm() {
        var form = document.querySelector('[data-df-assignment-form]');
        if (!form || form.getAttribute('data-df-bound') === '1') {
            return;
        }
        form.setAttribute('data-df-bound', '1');

        var scopeSelect = document.getElementById('df-target-scope');
        var scopePanels = form.querySelectorAll('[data-df-scope-panel]');
        var templateSelect = document.getElementById('df-template-select');
        var titleInput = document.getElementById('df-assignment-title');
        var feeSelect = document.getElementById('df-fee-catalog-id');
        var autoAssess = document.getElementById('df-auto-assess-fee');

        function syncScopePanels() {
            var scope = scopeSelect ? scopeSelect.value : 'school';
            scopePanels.forEach(function (panel) {
                var kinds = (panel.getAttribute('data-df-scope-panel') || '').split(',');
                panel.hidden = kinds.indexOf(scope) === -1;
            });
        }

        function syncFeeToggle() {
            if (!feeSelect || !autoAssess) {
                return;
            }
            var hasFee = Boolean(feeSelect.value && feeSelect.value.trim());
            autoAssess.disabled = !hasFee;
            if (!hasFee) {
                autoAssess.checked = false;
            }
        }

        if (scopeSelect) {
            scopeSelect.addEventListener('change', syncScopePanels);
            syncScopePanels();
        }

        if (templateSelect) {
            templateSelect.addEventListener('change', function () {
                var selected = templateSelect.options[templateSelect.selectedIndex];
                if (!selected) {
                    return;
                }
                var defaultTitle = selected.getAttribute('data-default-title') || '';
                var defaultFeeId = selected.getAttribute('data-default-fee-id') || '';
                if (titleInput && !titleInput.value.trim() && defaultTitle) {
                    titleInput.value = defaultTitle;
                }
                if (feeSelect && !feeSelect.value && defaultFeeId) {
                    feeSelect.value = defaultFeeId;
                    syncFeeToggle();
                }
            });
        }

        if (feeSelect) {
            feeSelect.addEventListener('change', syncFeeToggle);
            syncFeeToggle();
        }
    }

    function initAll() {
        initTemplateBuilder();
        initAssignmentForm();
    }

    if (window.__hydrogenBound_formsBuilder) {
        if (typeof window.__hydrogenInit_formsBuilder === 'function') {
            window.__hydrogenInit_formsBuilder();
        }
        return;
    }
    window.__hydrogenBound_formsBuilder = true;
    window.__hydrogenInit_formsBuilder = initAll;

    document.addEventListener('hydrogen:load', initAll);
    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', initAll);
    } else {
        initAll();
    }
})();
