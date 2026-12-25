@import java.util.List
@import org.hydrogen.domain.forms.DigitalFormModels.FeeCatalogOption
@import org.hydrogen.domain.forms.DigitalFormModels.FormTemplate
@import org.hydrogen.domain.forms.DigitalFormModels.FormsWorkspaceAccess
@import org.hydrogen.domain.forms.DigitalFormModels.LocalizedFormCopy
@import org.hydrogen.domain.forms.DigitalFormModels.SchoolOption
@import org.hydrogen.web.forms.StaffFormsController
@import org.hydrogen.web.forms.StaffFormsController.TemplatePreset
@import org.hydrogen.web.security.TemplateSecurity
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param Long selectedSchoolId
@param FormsWorkspaceAccess workspace
@param FormTemplate editingTemplate = null
@param List<TemplatePreset> starterPresets = List.of()
@param String activePresetKey = ""
@param String presetTemplateKey = ""
@param String presetCategory = "field_trip"
@param String presetAudience = "guardian"
@param List<FeeCatalogOption> feeOptions
@param String fieldsSchemaJson
@param String labelsJson
@param LocalizedFormCopy copyEn
@param LocalizedFormCopy copyEs
@param LocalizedFormCopy copyAr
@param LocalizedFormCopy copyBn
@param String notice = null
@param String error = null
!{boolean isEdit = editingTemplate != null;
  String headingText = isEdit ? "Edit Form Template" : "New Form Template";
  String selectedCategory = isEdit ? editingTemplate.category() : (presetCategory != null && !presetCategory.isBlank() ? presetCategory : "field_trip");
  String selectedAudience = isEdit ? editingTemplate.signerAudience() : (presetAudience != null && !presetAudience.isBlank() ? presetAudience : "guardian");
  Long selectedFeeId = isEdit ? editingTemplate.defaultFeeCatalogId() : null;
  boolean isActive = !isEdit || editingTemplate.active();}
@template.layout.b3c_shell(
    pageTitle = headingText,
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Digital Forms",
    heading = headingText,
    stepper = @`<span class="b3c-list-meta">@if (isEdit)<span class="df-code-key">${editingTemplate.templateKey()}</span> · v<b class="b3c-num">${editingTemplate.versionNumber()}</b>@else Reusable template with typed fields and en / es / ar / bn copy @endif</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/forms">Back to overview</a>`,
    pivots = @`
        @template.layout.pivot(label = "Overview", href = "/forms", current = false)
        @template.layout.pivot(label = isEdit ? "Edit Template" : "New Template", href = currentPath, current = true)
        @template.layout.pivot(label = "New Assignment", href = "/forms/assignments/new", current = false)
    `,
    extraCss = "/css/students.css,/css/forms.css",
    main = @`
        <div class="df-page">
            @if (notice != null && !notice.isBlank())
                <div class="df-banner df-banner--ok" role="status">
                    <div class="df-banner__body"><p class="df-banner__title">${notice}</p></div>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="df-banner df-banner--danger" role="alert">
                    <div class="df-banner__body"><p class="df-banner__title">${error}</p></div>
                </div>
            @endif

            @if (!isEdit && !starterPresets.isEmpty())
                <section class="b3c-box" aria-labelledby="df-presets-heading">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="df-presets-heading">Start from a district preset</h2>
                        <span class="b3c-box__meta">One click loads fields and Spanish copy — customize anything below and attach to Open Enrollment</span>
                    </div>
                    <div class="df-preset-bar">
                        @for (var p : starterPresets)
                            <a class="app-button ${p.key().equals(activePresetKey) ? "app-button--main" : "app-button--standard"}"
                               href="/forms/templates/new?preset=${p.key()}">${p.label()}</a>
                        @endfor
                        @if (activePresetKey != null && !activePresetKey.isBlank())
                            <a class="app-button app-button--text" href="/forms/templates/new">Start blank</a>
                        @endif
                    </div>
                </section>
            @endif

            <form method="post" action="/forms/templates" data-df-builder="true">
                @template.layout.csrf()
                @if (isEdit)
                    <input type="hidden" name="id" value="${editingTemplate.id()}">
                @endif

                <section class="b3c-box" aria-labelledby="df-tpl-meta-heading">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="df-tpl-meta-heading">Template settings</h2>
                        <span class="b3c-box__meta">Content edits automatically increment the template version</span>
                    </div>
                    <div class="df-form-grid df-form-grid--three">
                        <div class="app-field">
                            <label class="app-field__label" for="df-tpl-key">Template key</label>
                            @if (isEdit)
                                <input class="app-field__input df-code-key" id="df-tpl-key" type="text"
                                       name="templateKey" value="${editingTemplate.templateKey()}" readonly>
                            @else
                                <input class="app-field__input df-code-key" id="df-tpl-key" type="text"
                                       name="templateKey" required maxlength="80"
                                       value="${presetTemplateKey != null ? presetTemplateKey : ""}"
                                       placeholder="e.g. device_1to1_take_home">
                            @endif
                            <p class="df-hint">Unique key (2–80 letters, numbers, dots, hyphens, or underscores).</p>
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="df-tpl-category">Category</label>
                            <select class="app-field__select" id="df-tpl-category" name="category" required>
                                <option value="handbook" selected="${"handbook".equals(selectedCategory)}">Handbook</option>
                                <option value="aup" selected="${"aup".equals(selectedCategory)}">Acceptable Use (AUP)</option>
                                <option value="photo_release" selected="${"photo_release".equals(selectedCategory)}">Photo Release</option>
                                <option value="field_trip" selected="${"field_trip".equals(selectedCategory)}">Field Trip</option>
                                <option value="athletic" selected="${"athletic".equals(selectedCategory)}">Athletic</option>
                                <option value="general" selected="${"general".equals(selectedCategory)}">General</option>
                            </select>
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="df-tpl-audience">Required signer audience</label>
                            <select class="app-field__select" id="df-tpl-audience" name="signerAudience" required>
                                <option value="guardian" selected="${"guardian".equals(selectedAudience)}">Guardian</option>
                                <option value="student" selected="${"student".equals(selectedAudience)}">Student</option>
                                <option value="both" selected="${"both".equals(selectedAudience)}">Guardian + Student</option>
                            </select>
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="df-tpl-school">School scope</label>
                            @if (isEdit)
                                <input type="hidden" name="schoolId" value="${editingTemplate.schoolId() != null ? editingTemplate.schoolId().toString() : ""}">
                                <input class="app-field__input" id="df-tpl-school" type="text"
                                       value="${editingTemplate.schoolName() != null ? editingTemplate.schoolName() : "District-wide"}" readonly>
                            @else
                                <select class="app-field__select" id="df-tpl-school" name="schoolId">
                                    @if (workspace.districtWideManage())
                                        <option value="" selected="${selectedSchoolId == null}">District-wide (all schools)</option>
                                    @endif
                                    @for (var sc : schools)
                                        <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                                    @endfor
                                </select>
                            @endif
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="df-tpl-fee">Default linked fee catalog item (optional)</label>
                            <select class="app-field__select" id="df-tpl-fee" name="defaultFeeCatalogId">
                                <option value="">No default fee</option>
                                @for (var fee : feeOptions)
                                    <option value="${fee.id()}" selected="${selectedFeeId != null && selectedFeeId.longValue() == fee.id()}">${fee.title()} (${fee.itemCode()} · ${StaffFormsController.formatMoney(fee.defaultAmount())})</option>
                                @endfor
                            </select>
                            <p class="df-hint">Optional Fund 11 / Fund 29 item (e.g. field trip or athletic fee).</p>
                        </div>

                        @if (isEdit)
                            <div class="app-field">
                                <label class="app-field__label" for="df-tpl-active">Template availability</label>
                                <select class="app-field__select" id="df-tpl-active" name="active">
                                    <option value="true" selected="${isActive}">Active (available for new assignments)</option>
                                    <option value="false" selected="${!isActive}">Archived (hidden from new assignments)</option>
                                </select>
                            </div>
                        @endif
                    </div>
                </section>

                <section class="b3c-box" aria-labelledby="df-tpl-copy-heading">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="df-tpl-copy-heading">Multilingual form title &amp; body copy</h2>
                        <span class="b3c-box__meta">English is required · Spanish, Arabic (RTL), and Bengali are optional</span>
                    </div>

                    <div class="df-lang-tabs" role="tablist" aria-label="Template copy languages">
                        <button type="button" class="df-lang-tab" role="tab" aria-selected="true" data-df-lang-tab="en">English (en)</button>
                        <button type="button" class="df-lang-tab" role="tab" aria-selected="false" data-df-lang-tab="es">Spanish (es)</button>
                        <button type="button" class="df-lang-tab" role="tab" aria-selected="false" data-df-lang-tab="ar">Arabic (ar)</button>
                        <button type="button" class="df-lang-tab" role="tab" aria-selected="false" data-df-lang-tab="bn">Bengali (bn)</button>
                    </div>

                    <div class="df-lang-panel" data-df-lang-panel="en">
                        <div class="app-field">
                            <label class="app-field__label" for="df-title-en">English title (required)</label>
                            <input class="app-field__input" id="df-title-en" name="titleEn" type="text"
                                   maxlength="200" required value="${copyEn.title()}"
                                   placeholder="e.g. 5th Grade Science Museum Field Trip Permission Slip">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="df-body-en">English instructions &amp; consent text</label>
                            <textarea class="df-textarea" id="df-body-en" name="bodyEn" rows="4"
                                      placeholder="Explain trip itinerary, transportation, consent terms, or policy details...">${copyEn.body()}</textarea>
                        </div>
                    </div>

                    <div class="df-lang-panel" data-df-lang-panel="es" hidden>
                        <div class="app-field">
                            <label class="app-field__label" for="df-title-es">Spanish title (es)</label>
                            <input class="app-field__input" id="df-title-es" name="titleEs" type="text"
                                   maxlength="200" value="${copyEs.title()}"
                                   placeholder="Título en español">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="df-body-es">Spanish instructions &amp; consent text</label>
                            <textarea class="df-textarea" id="df-body-es" name="bodyEs" rows="4"
                                      placeholder="Texto en español...">${copyEs.body()}</textarea>
                        </div>
                    </div>

                    <div class="df-lang-panel df-lang-panel--rtl" dir="rtl" data-df-lang-panel="ar" hidden>
                        <div class="app-field">
                            <label class="app-field__label" for="df-title-ar">Arabic title (ar)</label>
                            <input class="app-field__input" id="df-title-ar" name="titleAr" type="text" dir="rtl"
                                   maxlength="200" value="${copyAr.title()}"
                                   placeholder="العنوان باللغة العربية">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="df-body-ar">Arabic instructions &amp; consent text</label>
                            <textarea class="df-textarea" id="df-body-ar" name="bodyAr" rows="4" dir="rtl"
                                      placeholder="النص باللغة العربية...">${copyAr.body()}</textarea>
                        </div>
                    </div>

                    <div class="df-lang-panel" data-df-lang-panel="bn" hidden>
                        <div class="app-field">
                            <label class="app-field__label" for="df-title-bn">Bengali title (bn)</label>
                            <input class="app-field__input" id="df-title-bn" name="titleBn" type="text"
                                   maxlength="200" value="${copyBn.title()}"
                                   placeholder="বাংলা শিরোনাম">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="df-body-bn">Bengali instructions &amp; consent text</label>
                            <textarea class="df-textarea" id="df-body-bn" name="bodyBn" rows="4"
                                      placeholder="বাংলা বিবরণ...">${copyBn.body()}</textarea>
                        </div>
                    </div>
                </section>

                <section class="b3c-box" aria-labelledby="df-tpl-fields-heading">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="df-tpl-fields-heading">Typed form fields</h2>
                        <span class="b3c-box__meta"><span class="b3c-num" id="df-fields-count">${isEdit ? editingTemplate.fields().size() : 1}</span> field(s)</span>
                    </div>

                    <div class="df-builder-toolbar">
                        <div class="df-builder-toolbar__group">
                            <label class="app-field__label" for="df-new-field-type">Add typed field</label>
                            <select class="app-field__select" id="df-new-field-type">
                                <option value="checkbox">Checkbox</option>
                                <option value="yes_no">Yes / No</option>
                                <option value="text">Text</option>
                                <option value="date">Date</option>
                                <option value="select">Select dropdown</option>
                                <option value="emergency_contact">Emergency contact</option>
                                <option value="attestation">Attestation</option>
                            </select>
                            <button type="button" class="app-button app-button--standard" data-df-add-field="true">Add field</button>
                        </div>
                        <p class="df-note" id="df-builder-status" role="status" aria-live="polite"></p>
                    </div>

                    <div class="df-fields-list" id="df-fields-list"></div>

                    <details class="df-disclosure">
                        <summary>Advanced JSON schema &amp; labels preview</summary>
                        <div class="df-disclosure__body df-form-grid">
                            <div class="app-field">
                                <label class="app-field__label" for="df-fields-schema-json">fields_schema_json</label>
                                <textarea class="df-textarea df-textarea--mono" id="df-fields-schema-json"
                                          name="fieldsSchemaJson" rows="8">${fieldsSchemaJson}</textarea>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="df-labels-json">labels_json</label>
                                <textarea class="df-textarea df-textarea--mono" id="df-labels-json"
                                          name="labelsJson" rows="8">${labelsJson}</textarea>
                            </div>
                            <div class="df-form-grid__full">
                                <button type="button" class="app-button app-button--standard" data-df-sync-from-json="true">Load JSON into visual builder</button>
                            </div>
                        </div>
                    </details>

                    <div class="df-form-actions">
                        <button type="submit" class="app-button app-button--main">${isEdit ? "Save template changes" : "Create template"}</button>
                        <a class="app-button app-button--standard" href="/forms">Cancel</a>
                    </div>
                </section>
            </form>
        </div>
        <script src="${org.hydrogen.web.ui.AssetManifest.url("/js/islands/forms_builder.js")}" defer nonce="${TemplateSecurity.cspNonce()}"></script>
    `
)
