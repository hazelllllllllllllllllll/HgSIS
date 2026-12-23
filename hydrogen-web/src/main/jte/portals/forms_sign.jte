@import java.util.List
@import org.hydrogen.domain.forms.DigitalFormModels.FormAssignment
@import org.hydrogen.domain.forms.DigitalFormModels.FormTemplate
@import org.hydrogen.domain.forms.DigitalFormModels.PortalSigningContext
@import org.hydrogen.domain.portals.PortalAccessService.StudentPortalView
@import org.hydrogen.domain.portals.PortalAccessService.ViewerRole
@import org.hydrogen.web.forms.PortalFormsController.FormFieldView
@import org.hydrogen.web.forms.PortalFormsController.LanguageOption
@import org.hydrogen.web.forms.PortalFormsController.LocalizedUiStrings
@import org.hydrogen.web.forms.PortalFormsController.SignedSummaryView
@import org.hydrogen.web.forms.PortalFormsController.SubmittedAnswerView
@import org.hydrogen.web.portals.PortalChromeModel
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param StudentPortalView view
@param PortalChromeModel portalChrome = null
@param PortalSigningContext ctx
@param FormAssignment assignment
@param FormTemplate template
@param String activeLang = "en"
@param boolean isRtl = false
@param List<LanguageOption> languageOptions
@param LocalizedUiStrings ui
@param String displayTitle
@param String categoryLabel
@param String dueOnLabel
@param List<String> bodyParagraphs
@param List<FormFieldView> fields
@param SignedSummaryView signedSummary = null
@param boolean feeAttached = false
@param String feeTitle = ""
@param String feeAmountLabel = ""
@param String feeStatusLabel = ""
@param String feePillClass = "df-pill df-pill--neutral"
@param String signAction
@param String listHref
@param String householdHref
@param String notice = null
@param String error = null
@template.layout.portal_shell(
    pageTitle = (view.access().viewerRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal") + " · Review & Sign Form",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = view.access().viewerRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal",
    studentViewer = view.access().viewerRole() == ViewerRole.STUDENT,
    extraCss = "/css/forms.css",
    main = @`
        @template.portals.nav(
            studentId = view.studentId(),
            studentDisplayName = view.studentDisplayName(),
            gradeLevel = view.gradeLevel(),
            schoolName = view.schoolName(),
            sisId = view.sisId(),
            activeTab = "overview",
            portalChrome = portalChrome
        )

        <div class="df-page${isRtl ? " df-lang-panel--rtl" : ""}" dir="${isRtl ? "rtl" : "ltr"}" lang="${activeLang}">
            <div class="pt-quick-links">
                <a class="app-button app-button--text" href="${listHref}">@template.layout.icon(name = "arrow_back")${ui.backToFormsLabel()}</a>
            </div>

            @if (notice != null && !notice.isBlank())
                <div class="b3c-banner b3c-banner--ok" role="status" data-toast>
                    @template.layout.icon(name = "check_circle")
                    <span>${notice}</span>
                </div>
            @endif

            @if (error != null && !error.isBlank())
                <div class="b3c-banner b3c-banner--danger" role="alert">
                    @template.layout.icon(name = "error")
                    <span>${error}</span>
                </div>
            @endif

            @if (ctx.adultStudent() && "student".equals(ctx.viewerSignerRole()))
                <div class="b3c-banner b3c-banner--info" role="note">
                    @template.layout.icon(name = "verified")
                    <span>FERPA Age-18 rights apply: as an adult student, your direct electronic signature completes this form.</span>
                </div>
            @endif

            <section class="b3c-box" aria-labelledby="df-sign-doc-title">
                <div class="b3c-box__head">
                    <div>
                        <h2 class="b3c-box__title" id="df-sign-doc-title">${displayTitle}</h2>
                        <p class="b3c-quiet">
                            <span class="df-pill df-pill--neutral">${categoryLabel}</span>
                            · Version <span class="b3c-num">${assignment.templateVersion()}</span>
                            · Due <span class="b3c-num">${dueOnLabel}</span>
                        </p>
                    </div>
                    <nav class="df-lang-tabs" role="tablist" aria-label="Form language">
                        @for (LanguageOption langOpt : languageOptions)
                            <a class="df-lang-tab"
                               role="tab"
                               href="${langOpt.href()}"
                               lang="${langOpt.code()}"
                               dir="${langOpt.rtl() ? "rtl" : "ltr"}"
                               aria-selected="${langOpt.selected() ? "true" : "false"}"
                               aria-current="${langOpt.selected() ? "page" : null}">${langOpt.label()}</a>
                        @endfor
                    </nav>
                </div>

                @if (!bodyParagraphs.isEmpty())
                    <div class="df-lang-panel${isRtl ? " df-lang-panel--rtl" : ""}">
                        @for (String paragraph : bodyParagraphs)
                            <p class="b3c-note">${paragraph}</p>
                        @endfor
                    </div>
                @endif
            </section>

            @if (feeAttached)
                <section class="b3c-box" aria-labelledby="df-fee-card-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="df-fee-card-title">@template.layout.icon(name = "payments")${ui.feeSectionHeading()}</h2>
                        @if (!feeStatusLabel.isBlank())
                            <span class="${feePillClass}">${feeStatusLabel}</span>
                        @endif
                    </div>
                    <div class="df-fee-box">
                        <div>
                            <strong>${feeTitle}</strong>
                            @if (!feeAmountLabel.isBlank())
                                <p class="b3c-note">Fee amount: <strong class="b3c-num">${feeAmountLabel}</strong></p>
                            @endif
                            @if (assignment.autoAssessFee() && signedSummary == null)
                                <p class="df-hint">Submitting consent will post this fee to the student household account so you can review or pay online.</p>
                            @endif
                        </div>
                        <div class="df-action-stack">
                            <a class="app-button app-button--standard" href="${householdHref}">@template.layout.icon(name = "payments")${ui.feeCtaLabel()}</a>
                        </div>
                    </div>
                </section>
            @endif

            @if (signedSummary != null)
                <section class="b3c-box" aria-labelledby="df-signed-proof-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="df-signed-proof-title">@template.layout.icon(name = "verified")${ui.signedBannerTitle()}</h2>
                        <span class="df-pill df-pill--ok">Immutable record</span>
                    </div>

                    <dl class="pt-dl">
                        <div>
                            <dt>Signed by</dt>
                            <dd data-pii-blur>${signedSummary.signedName()}</dd>
                        </div>
                        <div>
                            <dt>Signer role</dt>
                            <dd>${signedSummary.signerRoleLabel()}</dd>
                        </div>
                        <div>
                            <dt>Signed at (UTC)</dt>
                            <dd class="b3c-num">${signedSummary.signedAtUtcLabel()}</dd>
                        </div>
                        <div>
                            <dt>Language</dt>
                            <dd>${signedSummary.signedLanguageLabel()}</dd>
                        </div>
                        <div>
                            <dt>Client IP</dt>
                            <dd class="b3c-num">${signedSummary.signerIp()}</dd>
                        </div>
                        <div>
                            <dt>Verification SHA-256</dt>
                            <dd class="df-code-key">${signedSummary.contentSha256()}</dd>
                        </div>
                    </dl>

                    @if (!signedSummary.answers().isEmpty())
                        <div class="b3c-box__scroll">
                            <table class="b3c-table-wide pt-stack">
                                <caption class="b3c-sr-only">Submitted form responses</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Field</th>
                                        <th scope="col">Recorded answer</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (SubmittedAnswerView ans : signedSummary.answers())
                                        <tr>
                                            <td data-label="Field">${ans.label()}</td>
                                            <td data-label="Recorded answer">${ans.value()}</td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif

                    <div class="pt-card-actions">
                        <a class="app-button app-button--main" href="${signedSummary.pdfHref()}">@template.layout.icon(name = "download")${ui.downloadPdfLabel()}</a>
                        @if (feeAttached)
                            <a class="app-button app-button--standard" href="${householdHref}">@template.layout.icon(name = "payments")${ui.feeCtaLabel()}</a>
                        @endif
                    </div>
                </section>
            @elseif (!ctx.canSignNow())
                <section class="b3c-box" aria-labelledby="df-sign-blocked-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="df-sign-blocked-title">@template.layout.icon(name = "lock")Signature not available</h2>
                        <span class="df-pill df-pill--warn">Restricted</span>
                    </div>
                    <p class="b3c-note">${ctx.blockedReason() != null && !ctx.blockedReason().isBlank() ? ctx.blockedReason() : "This form cannot currently be signed with your account."}</p>
                </section>
            @else
                <section class="b3c-box" aria-labelledby="df-sign-form-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="df-sign-form-title">@template.layout.icon(name = "edit")${ui.fieldsHeading()}</h2>
                        <span class="b3c-box__meta">Signing for <strong data-pii-blur>${ctx.studentDisplayName()}</strong></span>
                    </div>

                    <form method="post" action="${signAction}" class="df-form-grid">
                        @template.layout.csrf()
                        <input type="hidden" name="signedLanguage" value="${activeLang}">
                        <input type="hidden" name="legalAttestationPresent" value="1">

                        @for (FormFieldView field : fields)
                            @if ("checkbox".equals(field.type()) || "attestation".equals(field.type()))
                                <label class="app-check df-form-grid__full" for="${field.inputId()}">
                                    <input id="${field.inputId()}"
                                           class="app-check__input"
                                           type="checkbox"
                                           name="${field.inputName()}"
                                           value="true"
                                           required="${field.required()}">
                                    <span>${field.label()}@if (field.required()) <span class="b3c-quiet">(required)</span>@endif</span>
                                </label>
                            @elseif ("yes_no".equals(field.type()))
                                <div class="app-field">
                                    <label class="app-field__label" for="${field.inputId()}">${field.label()}@if (field.required()) *@endif</label>
                                    <select id="${field.inputId()}" class="app-field__select" name="${field.inputName()}" required="${field.required()}">
                                        <option value="">${ui.selectPrompt()}</option>
                                        <option value="yes" selected="${"yes".equalsIgnoreCase(field.defaultValue())}">${ui.yesLabel()}</option>
                                        <option value="no" selected="${"no".equalsIgnoreCase(field.defaultValue())}">${ui.noLabel()}</option>
                                    </select>
                                </div>
                            @elseif ("select".equals(field.type()))
                                <div class="app-field">
                                    <label class="app-field__label" for="${field.inputId()}">${field.label()}@if (field.required()) *@endif</label>
                                    <select id="${field.inputId()}" class="app-field__select" name="${field.inputName()}" required="${field.required()}">
                                        <option value="">${ui.selectPrompt()}</option>
                                        @for (String opt : field.options())
                                            <option value="${opt}" selected="${opt.equals(field.defaultValue())}">${opt}</option>
                                        @endfor
                                    </select>
                                </div>
                            @elseif ("date".equals(field.type()))
                                <div class="app-field">
                                    <label class="app-field__label" for="${field.inputId()}">${field.label()}@if (field.required()) *@endif</label>
                                    <input id="${field.inputId()}"
                                           class="app-field__input b3c-num"
                                           type="date"
                                           name="${field.inputName()}"
                                           value="${field.defaultValue()}"
                                           required="${field.required()}">
                                </div>
                            @elseif ("emergency_contact".equals(field.type()))
                                <div class="app-field df-form-grid__full">
                                    <label class="app-field__label" for="${field.inputId()}">${field.label()}@if (field.required()) *@endif</label>
                                    <input id="${field.inputId()}"
                                           class="app-field__input"
                                           type="text"
                                           name="${field.inputName()}"
                                           value="${field.defaultValue()}"
                                           maxlength="1000"
                                           required="${field.required()}"
                                           placeholder="Name, relationship, and phone number">
                                </div>
                            @else
                                <div class="app-field df-form-grid__full">
                                    <label class="app-field__label" for="${field.inputId()}">${field.label()}@if (field.required()) *@endif</label>
                                    <textarea id="${field.inputId()}"
                                              class="df-textarea"
                                              name="${field.inputName()}"
                                              maxlength="1000"
                                              rows="3"
                                              required="${field.required()}">${field.defaultValue()}</textarea>
                                </div>
                            @endif
                        @endfor

                        <div class="df-form-grid__full df-scope-box">
                            <h3 class="b3c-box__title">${ui.signatureHeading()}</h3>
                            <label class="app-check" for="df-legal-attestation">
                                <input id="df-legal-attestation"
                                       class="app-check__input"
                                       type="checkbox"
                                       name="legalAttestation"
                                       value="true"
                                       required>
                                <span>${ui.attestationText()}</span>
                            </label>
                            <div class="app-field">
                                <label class="app-field__label" for="df-signed-name">${ui.typedSignatureLabel()} *</label>
                                <input id="df-signed-name"
                                       class="app-field__input"
                                       type="text"
                                       name="signedName"
                                       maxlength="160"
                                       required
                                       autocomplete="name"
                                       placeholder="${ui.typedSignaturePlaceholder()}">
                            </div>
                        </div>

                        <div class="df-form-actions">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "verified")${ui.submitButtonLabel()}</button>
                            <a class="app-button app-button--text" href="${listHref}">${ui.backToFormsLabel()}</a>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
