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
  String headingText = isEdit ? "Edit Form" : "Form Designer";
  String selectedCategory = isEdit ? editingTemplate.category() : (presetCategory != null && !presetCategory.isBlank() ? presetCategory : "general");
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
    stepper = @`<span class="b3c-list-meta">@if (isEdit)<span class="df-code-key">${editingTemplate.templateKey()}</span> · v<b class="b3c-num">${editingTemplate.versionNumber()}</b>@else Drag components onto the form canvas, customize labels, and save @endif</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/forms">Back to forms</a>`,
    pivots = @`
        @template.layout.pivot(label = "Overview", href = "/forms", current = false)
        @template.layout.pivot(label = isEdit ? "Edit Form" : "Form Designer", href = currentPath, current = true)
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
                <section class="df-presets-strip" aria-labelledby="df-presets-heading">
                    <div class="df-presets-strip__label" id="df-presets-heading">Quick start:</div>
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

                <div class="df-topbar-settings">
                    <div class="df-topbar-settings__fields">
                        <label class="df-compact-field">
                            <span class="df-compact-field__label">Category</span>
                            <select class="app-field__select" id="df-tpl-category" name="category" required>
                                <option value="handbook" selected="${"handbook".equals(selectedCategory)}">Handbook</option>
                                <option value="aup" selected="${"aup".equals(selectedCategory)}">Technology / 1:1 / AUP</option>
                                <option value="photo_release" selected="${"photo_release".equals(selectedCategory)}">Photo Release</option>
                                <option value="field_trip" selected="${"field_trip".equals(selectedCategory)}">Field Trip</option>
                                <option value="athletic" selected="${"athletic".equals(selectedCategory)}">Athletic</option>
                                <option value="general" selected="${"general".equals(selectedCategory)}">General / Program</option>
                            </select>
                        </label>

                        <label class="df-compact-field">
                            <span class="df-compact-field__label">Who signs</span>
                            <select class="app-field__select" id="df-tpl-audience" name="signerAudience" required>
                                <option value="guardian" selected="${"guardian".equals(selectedAudience)}">Parent / Guardian</option>
                                <option value="student" selected="${"student".equals(selectedAudience)}">Student</option>
                                <option value="both" selected="${"both".equals(selectedAudience)}">Parent + Student</option>
                            </select>
                        </label>

                        <label class="df-compact-field">
                            <span class="df-compact-field__label">School</span>
                            @if (isEdit)
                                <input type="hidden" name="schoolId" value="${editingTemplate.schoolId() != null ? editingTemplate.schoolId().toString() : ""}">
                                <input class="app-field__input" id="df-tpl-school" type="text"
                                       value="${editingTemplate.schoolName() != null ? editingTemplate.schoolName() : "All schools"}" readonly>
                            @else
                                <select class="app-field__select" id="df-tpl-school" name="schoolId">
                                    @if (workspace.districtWideManage())
                                        <option value="" selected="${selectedSchoolId == null}">All schools (district-wide)</option>
                                    @endif
                                    @for (var sc : schools)
                                        <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                                    @endfor
                                </select>
                            @endif
                        </label>

                        <label class="df-compact-field">
                            <span class="df-compact-field__label">Optional fee</span>
                            <select class="app-field__select" id="df-tpl-fee" name="defaultFeeCatalogId">
                                <option value="">None</option>
                                @for (var fee : feeOptions)
                                    <option value="${fee.id()}" selected="${selectedFeeId != null && selectedFeeId.longValue() == fee.id()}">${fee.title()} (${StaffFormsController.formatMoney(fee.defaultAmount())})</option>
                                @endfor
                            </select>
                        </label>

                        @if (isEdit)
                            <label class="df-compact-field">
                                <span class="df-compact-field__label">Status</span>
                                <select class="app-field__select" id="df-tpl-active" name="active">
                                    <option value="true" selected="${isActive}">Active</option>
                                    <option value="false" selected="${!isActive}">Archived</option>
                                </select>
                            </label>
                        @endif
                    </div>

                    <div class="df-topbar-settings__save">
                        <button type="submit" class="app-button app-button--main">
                            @template.layout.icon(name = "save")<span>${isEdit ? "Save changes" : "Save form"}</span>
                        </button>
                    </div>
                </div>

                <p class="df-note" id="df-builder-status" role="status" aria-live="polite"></p>

                <div id="df-visual-studio" data-df-is-edit="${isEdit ? "true" : "false"}">
                    <div class="df-empty-box">Loading visual form designer…</div>
                </div>

                <details class="df-disclosure df-advanced-drawer">
                    <summary>Advanced settings (internal template key &amp; JSON)</summary>
                    <div class="df-disclosure__body df-form-grid">
                        <div class="app-field">
                            <label class="app-field__label" for="df-tpl-key">Internal template key (auto-generated from title)</label>
                            @if (isEdit)
                                <input class="app-field__input df-code-key" id="df-tpl-key" type="text"
                                       name="templateKey" value="${editingTemplate.templateKey()}" readonly>
                            @else
                                <input class="app-field__input df-code-key" id="df-tpl-key" type="text"
                                       name="templateKey" required maxlength="80"
                                       value="${presetTemplateKey != null ? presetTemplateKey : ""}"
                                       placeholder="auto_generated_from_title">
                            @endif
                        </div>
                        <div class="df-form-grid__full df-hidden-copy">
                            <input type="hidden" id="df-title-en" name="titleEn" value="${copyEn.title()}">
                            <textarea hidden id="df-body-en" name="bodyEn">${copyEn.body()}</textarea>
                            <input type="hidden" id="df-title-es" name="titleEs" value="${copyEs.title()}">
                            <textarea hidden id="df-body-es" name="bodyEs">${copyEs.body()}</textarea>
                            <input type="hidden" id="df-title-ar" name="titleAr" value="${copyAr.title()}">
                            <textarea hidden id="df-body-ar" name="bodyAr">${copyAr.body()}</textarea>
                            <input type="hidden" id="df-title-bn" name="titleBn" value="${copyBn.title()}">
                            <textarea hidden id="df-body-bn" name="bodyBn">${copyBn.body()}</textarea>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="df-fields-schema-json">fields_schema_json</label>
                            <textarea class="df-textarea df-textarea--mono" id="df-fields-schema-json"
                                      name="fieldsSchemaJson" rows="6">${fieldsSchemaJson}</textarea>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="df-labels-json">labels_json</label>
                            <textarea class="df-textarea df-textarea--mono" id="df-labels-json"
                                      name="labelsJson" rows="6">${labelsJson}</textarea>
                        </div>
                    </div>
                </details>
            </form>
        </div>
        <script src="${org.hydrogen.web.ui.AssetManifest.url("/js/islands/forms_builder.js")}" defer nonce="${TemplateSecurity.cspNonce()}"></script>
    `
)
