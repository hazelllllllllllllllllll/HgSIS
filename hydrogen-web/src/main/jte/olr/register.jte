@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.olr.OlrModels.OlrCampaignFormView
@import org.hydrogen.domain.olr.OlrModels.OlrCampaignView
@import org.hydrogen.domain.olr.OlrModels.PublicOlrSchoolOption
@import org.hydrogen.domain.olr.OlrModels.PublicOlrSubmittedResult
@import org.hydrogen.web.olr.PublicOlrController
@import org.hydrogen.web.olr.PublicOlrController.ChooserCopy
@import org.hydrogen.web.olr.PublicOlrController.FormValues
@import org.hydrogen.web.olr.PublicOlrController.OlrCopy
@param String districtName
@param OlrCopy copy
@param ChooserCopy chooser = PublicOlrController.chooserCopyFor("en")
@param OlrCampaignView campaign
@param List<PublicOlrSchoolOption> schools
@param List<String> grades
@param FormValues form
@param PublicOlrSubmittedResult submitted
@param String error
@param boolean siblingPrefilled
@param List<OlrCampaignFormView> customForms = List.of()
@param Map<String, String> submittedFormParams = Map.of()
<!DOCTYPE html>
<html lang="${copy.lang()}" dir="${copy.rtl() ? "rtl" : "ltr"}">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="referrer" content="no-referrer">
    <title>${copy.portalTitle()} · ${districtName}</title>
    <link rel="preload" href="/css/fonts/l24-icons.woff2" as="font" type="font/woff2" crossorigin>
    <link rel="preload" href="/css/fonts/segoe-ui-symbol-icons.woff2" as="font" type="font/woff2" crossorigin>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/olr_public.css">
</head>
<body class="school-color--blue olr-body${copy.rtl() ? " olr-rtl" : ""}">
<a class="b3c-skip" href="#olr-main">${copy.pageHeading()}</a>
<header class="olr-header">
    <div class="olr-header__inner">
        <div class="olr-brand">
            <span class="olr-brand__eyebrow">${districtName}@if(campaign.schoolYearName() != null && !campaign.schoolYearName().isBlank()) · ${campaign.schoolYearName()}@endif</span>
            <p class="olr-brand__title">${copy.portalTitle()}</p>
        </div>
        <nav class="olr-header__nav" aria-label="Language and registration navigation">
            <div class="olr-lang-bar" role="group" aria-label="Language">
                <a class="olr-lang-link${"en".equals(copy.lang()) ? " olr-lang-link--active" : ""}" href="/register/new?lang=en" hreflang="en">English</a>
                <a class="olr-lang-link${"es".equals(copy.lang()) ? " olr-lang-link--active" : ""}" href="/register/new?lang=es" hreflang="es">Español</a>
                <a class="olr-lang-link${"ar".equals(copy.lang()) ? " olr-lang-link--active" : ""}" href="/register/new?lang=ar" hreflang="ar">العربية</a>
                <a class="olr-lang-link${"bn".equals(copy.lang()) ? " olr-lang-link--active" : ""}" href="/register/new?lang=bn" hreflang="bn">বাংলা</a>
            </div>
            <a class="olr-resume-link" href="/register/resume?lang=${copy.lang()}">@template.layout.icon(name = "search")<span>${copy.checkStatusNav()}</span></a>
        </nav>
    </div>
</header>

<main id="olr-main" class="olr-main">
    @if(!campaign.publicOlrEnabled())
        <section class="olr-closed-panel" aria-labelledby="olr-closed-heading">
            <h1 class="olr-closed-panel__title" id="olr-closed-heading">${copy.closedHeading()}</h1>
            <p class="olr-closed-panel__body">${copy.closedBody()}</p>
            <a class="app-button app-button--standard" href="/register/resume?lang=${copy.lang()}">@template.layout.icon(name = "search")<span>${copy.checkStatusButton()}</span></a>
        </section>
    @elseif(submitted != null)
        <section class="olr-card" aria-labelledby="olr-confirm-heading">
            <div class="olr-card__head">
                <h1 class="olr-card__title" id="olr-confirm-heading">${copy.confirmationHeading()}</h1>
                <span class="olr-badge olr-badge--submitted">${submitted.status()}</span>
            </div>
            <div class="olr-card__body">
                <p class="olr-intro__lead">${copy.confirmationLead()}</p>

                <div class="olr-token-box" role="region" aria-label="Registration receipt">
                    <div class="olr-token-box__grid">
                        <div>
                            <span class="olr-token-box__label">${copy.packetNumberLabel()}</span>
                            <code id="olr-confirmed-packet" class="olr-token-box__value">${submitted.packetNumber()}</code>
                        </div>
                        <div>
                            <span class="olr-token-box__label">${copy.resumeTokenLabel()}</span>
                            <code id="olr-confirmed-token" class="olr-token-box__value">${submitted.resumeToken()}</code>
                        </div>
                    </div>
                    <p class="olr-token-box__warn">${copy.tokenWarning()}</p>
                </div>

                <div class="olr-actions">
                    <div class="olr-actions__group">
                        <a class="app-button app-button--main" href="/register?siblingGroup=${submitted.siblingGroupKey()}&amp;lang=${copy.lang()}">@template.layout.icon(name = "add")<span>${copy.registerSiblingButton()}</span></a>
                        <a class="app-button app-button--standard" href="/register/resume?lang=${copy.lang()}&amp;packetNumber=${submitted.packetNumber()}">@template.layout.icon(name = "search")<span>${copy.checkStatusButton()}</span></a>
                    </div>
                </div>
            </div>
        </section>
    @else
        <section class="olr-intro" aria-labelledby="olr-page-heading">
            <h1 class="olr-intro__title" id="olr-page-heading">${copy.pageHeading()}</h1>
            <p class="olr-intro__lead">${copy.introLead()}</p>
            @if(campaign.welcomeMessage() != null && !campaign.welcomeMessage().isBlank())
                <p class="olr-intro__welcome">${campaign.welcomeMessage()}</p>
            @endif
        </section>

        <div class="olr-account-strip" role="region" aria-label="${chooser.existingTitle()}">
            <div class="olr-account-strip__copy">
                @template.layout.icon(name = "family_restroom")
                <span><strong>${chooser.formBannerText()}</strong> <a class="olr-account-strip__link" href="/sign-in?next=/portal/enroll">${chooser.formBannerLink()}</a></span>
            </div>
            <a class="olr-account-strip__back" href="/register?lang=${copy.lang()}">@template.layout.icon(name = "arrow_back")<span>${chooser.backToOptionsLink()}</span></a>
        </div>

        @if(siblingPrefilled)
            <div class="olr-banner olr-banner--ok" role="status">
                @template.layout.icon(name = "check_circle")
                <div class="olr-banner__body">
                    <p class="olr-banner__text">${copy.siblingNotice()}</p>
                </div>
            </div>
        @endif

        @if(error != null && !error.isBlank())
            <div class="olr-banner olr-banner--danger" role="alert">
                @template.layout.icon(name = "error")
                <div class="olr-banner__body">
                    <p class="olr-banner__text">${error}</p>
                </div>
            </div>
        @endif

        <ol class="olr-steps" aria-label="Registration steps">
            <li class="olr-step"><span class="olr-step__num">1</span><span class="olr-step__label">${copy.step1Title()}</span></li>
            <li class="olr-step"><span class="olr-step__num">2</span><span class="olr-step__label">${copy.step2Title()}</span></li>
            <li class="olr-step"><span class="olr-step__num">3</span><span class="olr-step__label">${copy.step3Title()}</span></li>
            <li class="olr-step"><span class="olr-step__num">4</span><span class="olr-step__label">${copy.step4Title()}</span></li>
        </ol>

        <form method="post" action="/register">
            @template.layout.csrf()
            <input type="hidden" name="lang" value="${copy.lang()}">
            @if(form.siblingGroupKey() != null && !form.siblingGroupKey().isBlank())
                <input type="hidden" name="siblingGroupKey" value="${form.siblingGroupKey()}">
            @endif

            <section class="olr-card" aria-labelledby="olr-sec-1">
                <div class="olr-card__head">
                    <h2 class="olr-card__title" id="olr-sec-1">${copy.step1Title()}</h2>
                    <span class="olr-card__step-tag">1 / 4</span>
                </div>
                <div class="olr-card__body olr-grid">
                    <div class="olr-field">
                        <label for="schoolId">${copy.schoolLabel()}</label>
                        <select id="schoolId" name="schoolId" required>
                            @for(var s : schools)
                                <option value="${s.id()}" selected="${String.valueOf(s.id()).equals(form.schoolId())}">${s.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="olr-field">
                        <label for="gradeLevel">${copy.gradeLabel()}</label>
                        <select id="gradeLevel" name="gradeLevel" required>
                            @for(var g : grades)
                                <option value="${g}" selected="${g.equals(form.gradeLevel())}">${g}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="olr-field">
                        <label for="studentFirstName">${copy.studentFirstLabel()}</label>
                        <input id="studentFirstName" name="studentFirstName" type="text" required maxlength="100" value="${form.studentFirstName()}">
                    </div>
                    <div class="olr-field">
                        <label for="studentLastName">${copy.studentLastLabel()}</label>
                        <input id="studentLastName" name="studentLastName" type="text" required maxlength="100" value="${form.studentLastName()}">
                    </div>
                    <div class="olr-field">
                        <label for="studentMiddleName">${copy.studentMiddleLabel()}</label>
                        <input id="studentMiddleName" name="studentMiddleName" type="text" maxlength="100" value="${form.studentMiddleName()}">
                    </div>
                    <div class="olr-field">
                        <label for="birthDate">${copy.birthDateLabel()}</label>
                        <input id="birthDate" name="birthDate" type="date" required value="${form.birthDate()}">
                    </div>
                    <div class="olr-field">
                        <label for="gender">${copy.genderLabel()}</label>
                        <select id="gender" name="gender">
                            <option value="" selected="${form.gender().isEmpty()}">--</option>
                            <option value="F" selected="${"F".equals(form.gender())}">Female</option>
                            <option value="M" selected="${"M".equals(form.gender())}">Male</option>
                            <option value="X" selected="${"X".equals(form.gender())}">Non-binary / X</option>
                        </select>
                    </div>
                    <div class="olr-field">
                        <label for="requestedEntryDate">${copy.entryDateLabel()}</label>
                        <input id="requestedEntryDate" name="requestedEntryDate" type="date" value="${form.requestedEntryDate()}">
                    </div>
                    <div class="olr-field olr-field--full">
                        <label for="priorSchoolName">${copy.priorSchoolLabel()}</label>
                        <input id="priorSchoolName" name="priorSchoolName" type="text" maxlength="200" value="${form.priorSchoolName()}">
                    </div>
                </div>
            </section>

            <section class="olr-card" aria-labelledby="olr-sec-2">
                <div class="olr-card__head">
                    <h2 class="olr-card__title" id="olr-sec-2">${copy.step2Title()}</h2>
                    <span class="olr-card__step-tag">2 / 4</span>
                </div>
                <div class="olr-card__body olr-grid">
                    <div class="olr-field olr-field--full">
                        <label for="streetLine1">${copy.street1Label()}</label>
                        <input id="streetLine1" name="streetLine1" type="text" maxlength="200" value="${form.streetLine1()}">
                    </div>
                    <div class="olr-field olr-field--full">
                        <label for="streetLine2">${copy.street2Label()}</label>
                        <input id="streetLine2" name="streetLine2" type="text" maxlength="200" value="${form.streetLine2()}">
                    </div>
                    <div class="olr-field">
                        <label for="city">${copy.cityLabel()}</label>
                        <input id="city" name="city" type="text" maxlength="100" value="${form.city()}">
                    </div>
                    <div class="olr-field">
                        <label for="stateCode">${copy.stateLabel()}</label>
                        <input id="stateCode" name="stateCode" type="text" maxlength="2" value="${form.stateCode()}">
                    </div>
                    <div class="olr-field">
                        <label for="postalCode">${copy.postalLabel()}</label>
                        <input id="postalCode" name="postalCode" type="text" maxlength="10" value="${form.postalCode()}">
                    </div>
                    <div class="olr-field">
                        <label for="homeLanguage">${copy.homeLanguageLabel()}</label>
                        <input id="homeLanguage" name="homeLanguage" type="text" maxlength="50" value="${form.homeLanguage()}">
                    </div>
                </div>
            </section>

            <section class="olr-card" aria-labelledby="olr-sec-3">
                <div class="olr-card__head">
                    <h2 class="olr-card__title" id="olr-sec-3">${copy.step3Title()}</h2>
                    <span class="olr-card__step-tag">3 / 4</span>
                </div>
                <div class="olr-card__body olr-grid">
                    <div class="olr-field">
                        <label for="guardianFirstName">${copy.guardianFirstLabel()}</label>
                        <input id="guardianFirstName" name="guardianFirstName" type="text" required maxlength="100" value="${form.guardianFirstName()}">
                    </div>
                    <div class="olr-field">
                        <label for="guardianLastName">${copy.guardianLastLabel()}</label>
                        <input id="guardianLastName" name="guardianLastName" type="text" required maxlength="100" value="${form.guardianLastName()}">
                    </div>
                    <div class="olr-field">
                        <label for="guardianRelationship">${copy.guardianRelationshipLabel()}</label>
                        <input id="guardianRelationship" name="guardianRelationship" type="text" maxlength="50" value="${form.guardianRelationship()}">
                    </div>
                    <div class="olr-field">
                        <label for="guardianPhone">${copy.guardianPhoneLabel()}</label>
                        <input id="guardianPhone" name="guardianPhone" type="tel" maxlength="30" value="${form.guardianPhone()}">
                    </div>
                    <div class="olr-field">
                        <label for="guardianEmail">${copy.guardianEmailLabel()}</label>
                        <input id="guardianEmail" name="guardianEmail" type="email" maxlength="320" value="${form.guardianEmail()}">
                    </div>
                    <div class="olr-field">
                        <label for="applicantEmail">${copy.applicantEmailLabel()}</label>
                        <input id="applicantEmail" name="applicantEmail" type="email" maxlength="320" value="${form.applicantEmail()}">
                    </div>
                    <div class="olr-field olr-field--full">
                        <label class="olr-check" for="interpreterNeeded">
                            <input id="interpreterNeeded" name="interpreterNeeded" type="checkbox" value="true" checked="${form.interpreterNeeded()}">
                            <span>${copy.interpreterLabel()}</span>
                        </label>
                    </div>
                </div>
            </section>

            @template.olr.custom_forms_section(
                customForms = customForms,
                lang = copy.lang(),
                submittedParams = submittedFormParams
            )

            <section class="olr-card" aria-labelledby="olr-sec-4">
                <div class="olr-card__head">
                    <h2 class="olr-card__title" id="olr-sec-4">${copy.step4Title()}</h2>
                    <span class="olr-card__step-tag">4 / 4</span>
                </div>
                <div class="olr-card__body">
                    <p class="olr-attestation">${copy.attestationText()}</p>
                    <div class="olr-grid">
                        <div class="olr-field olr-field--full">
                            <label for="eSignedName">${copy.eSignLabel()}</label>
                            <input id="eSignedName" name="eSignedName" type="text" required maxlength="160" value="${form.eSignedName()}">
                        </div>
                        <div class="olr-field olr-field--full">
                            <label class="olr-check" for="attestationAccepted">
                                <input id="attestationAccepted" name="attestationAccepted" type="checkbox" value="true" required>
                                <span>${copy.attestationCheckbox()}</span>
                            </label>
                        </div>
                    </div>
                </div>
            </section>

            <div class="olr-actions">
                <div class="olr-actions__group">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "check")<span>${copy.submitButton()}</span></button>
                    <a class="app-button app-button--standard" href="/register/resume?lang=${copy.lang()}">@template.layout.icon(name = "search")<span>${copy.checkStatusButton()}</span></a>
                </div>
            </div>
        </form>
    @endif
</main>

<footer class="olr-footer">
    <span>${districtName}</span>
    <span>${copy.portalTitle()}</span>
</footer>
</body>
</html>
