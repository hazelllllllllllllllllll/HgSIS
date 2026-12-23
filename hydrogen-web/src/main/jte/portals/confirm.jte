@import java.util.List
@import org.hydrogen.domain.olr.AnnualDataConfirmationService
@import org.hydrogen.domain.olr.OlrModels.ConfirmationStudentDraft
@import org.hydrogen.domain.olr.OlrModels.OlrCampaignView
@import org.hydrogen.web.portals.PortalChromeModel
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param PortalChromeModel portalChrome = null
@param OlrCampaignView campaign
@param List<ConfirmationStudentDraft> students
@param ConfirmationStudentDraft selectedStudent
@param int totalCount = 0
@param int completedCount = 0
@param int confirmedCount = 0
@param int residencyReviewCount = 0
@param int pendingCount = 0
@param String notice = null
@param String error = null
@template.layout.portal_shell(
    pageTitle = "Annual Data Confirmation",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = "Family Portal",
    studentViewer = false,
    main = @`
        !{String schoolYearLabel = campaign != null && campaign.schoolYearName() != null && !campaign.schoolYearName().isBlank()
                ? campaign.schoolYearName()
                : "this school year";
          String selectedStatus = selectedStudent.status() == null
                ? AnnualDataConfirmationService.STATUS_PENDING
                : selectedStudent.status();
          boolean selectedConfirmed = AnnualDataConfirmationService.STATUS_CONFIRMED.equalsIgnoreCase(selectedStatus);
          boolean selectedResidencyReview = AnnualDataConfirmationService.STATUS_RESIDENCY_REVIEW.equalsIgnoreCase(selectedStatus);
          String stateValue = selectedStudent.stateCode() != null && !selectedStudent.stateCode().isBlank()
                ? selectedStudent.stateCode()
                : "MI";
          String homeLanguageValue = selectedStudent.homeLanguage() != null && !selectedStudent.homeLanguage().isBlank()
                ? selectedStudent.homeLanguage()
                : "English";}
        <div class="pt-context">
            <div class="pt-context__identity">
                <h1 class="pt-title">Annual data confirmation</h1>
                <p class="pt-ids">
                    School year <b class="b3c-num">${schoolYearLabel}</b>
                    · <b class="b3c-num">${completedCount}</b> of <b class="b3c-num">${totalCount}</b>
                    ${totalCount == 1 ? "child" : "children"} submitted
                </p>
            </div>
            <a class="app-button app-button--text" href="/portal">@template.layout.icon(name = "arrow_back")Back to Family Portal</a>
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

        @if (campaign != null && campaign.welcomeMessage() != null && !campaign.welcomeMessage().isBlank())
            <div class="b3c-banner b3c-banner--info" role="note">
                @template.layout.icon(name = "notifications")
                <span>${campaign.welcomeMessage()}</span>
            </div>
        @elseif (campaign != null && !campaign.dataConfirmationEnabled())
            <div class="b3c-banner b3c-banner--info" role="note">
                @template.layout.icon(name = "notifications")
                <span>We have not opened the district confirmation reminder yet, and you can still review or update your family details below.</span>
            </div>
        @endif

        <section class="b3c-box" aria-labelledby="confirm-progress-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="confirm-progress-title">Your family checklist</h2>
                <span class="b3c-box__meta b3c-num">
                    ${confirmedCount} confirmed · ${residencyReviewCount} residency review · ${pendingCount} remaining
                </span>
            </div>
            <p class="b3c-note">We ask a parent or guardian to review each child's information once a year so we can keep emergency contacts, pickup permissions, and household records accurate.</p>
            <ul class="pt-child-grid" aria-label="Students eligible for annual data confirmation">
                @for (ConfirmationStudentDraft draft : students)
                    !{String status = draft.status() == null ? AnnualDataConfirmationService.STATUS_PENDING : draft.status();
                      boolean isConfirmed = AnnualDataConfirmationService.STATUS_CONFIRMED.equalsIgnoreCase(status);
                      boolean isResidency = AnnualDataConfirmationService.STATUS_RESIDENCY_REVIEW.equalsIgnoreCase(status);
                      boolean isSelected = draft.studentId() == selectedStudent.studentId();}
                    <li class="pt-child-card">
                        <div class="pt-child-card__head">
                            <div>
                                <h3 class="pt-child-card__name" data-pii-blur>${draft.firstName()} ${draft.lastName()}</h3>
                                <p class="pt-child-card__meta">
                                    Grade <b class="b3c-num">${draft.gradeLevel() != null && !draft.gradeLevel().isBlank() ? draft.gradeLevel() : "—"}</b>
                                </p>
                                @if (draft.eSignedName() != null && !draft.eSignedName().isBlank())
                                    <p class="pt-child-card__meta">
                                        Signed by <b data-pii-blur>${draft.eSignedName()}</b>
                                    </p>
                                @endif
                            </div>
                            @if (isConfirmed)
                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Confirmed</span>
                            @elseif (isResidency)
                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "warning")Residency review</span>
                            @else
                                <span class="b3c-chip b3c-chip--info">@template.layout.icon(name = "notifications")Needs confirmation</span>
                            @endif
                        </div>
                        <div class="pt-child-card__actions">
                            @if (isSelected)
                                <span class="b3c-chip">@template.layout.icon(name = "verified")Selected below</span>
                            @else
                                <a class="app-button app-button--standard" href="/portal/confirm?studentId=${draft.studentId()}">Review this child</a>
                            @endif
                            <a class="app-button app-button--text" href="/portal/students/${draft.studentId()}">Open portal</a>
                        </div>
                    </li>
                @endfor
            </ul>
        </section>

        <form method="post" action="/portal/confirm/${selectedStudent.studentId()}" class="pt-page">
            @template.layout.csrf()

            <section class="b3c-box" aria-labelledby="confirm-step-1-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="confirm-step-1-title">Step 1 · Student information &amp; home language</h2>
                    @if (selectedConfirmed)
                        <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Confirmed</span>
                    @elseif (selectedResidencyReview)
                        <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "warning")Residency review</span>
                    @else
                        <span class="b3c-chip b3c-chip--info">@template.layout.icon(name = "notifications")Needs confirmation</span>
                    @endif
                </div>
                <dl class="pt-dl">
                    <div>
                        <dt>Student on file</dt>
                        <dd data-pii-blur>${selectedStudent.firstName()} ${selectedStudent.lastName()}</dd>
                    </div>
                    <div>
                        <dt>Grade level</dt>
                        <dd class="b3c-num">${selectedStudent.gradeLevel() != null && !selectedStudent.gradeLevel().isBlank() ? selectedStudent.gradeLevel() : "—"}</dd>
                    </div>
                    <div>
                        <dt>Submitting guardian</dt>
                        <dd data-pii-blur>${selectedStudent.guardianName() != null && !selectedStudent.guardianName().isBlank() ? selectedStudent.guardianName() : "Parent or Guardian"}</dd>
                    </div>
                </dl>
                <div class="b3c-inline-grid pt-card-actions">
                    <div class="app-field">
                        <label class="app-field__label" for="confirm-preferred-first">Preferred first name</label>
                        <input id="confirm-preferred-first"
                               class="app-field__input"
                               type="text"
                               name="preferredFirstName"
                               maxlength="100"
                               value="${selectedStudent.firstName() != null ? selectedStudent.firstName() : ""}"
                               data-pii-blur>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="confirm-home-language">Primary home language</label>
                        <input id="confirm-home-language"
                               class="app-field__input"
                               type="text"
                               name="homeLanguage"
                               maxlength="50"
                               value="${homeLanguageValue}"
                               placeholder="e.g., English, Spanish, Arabic">
                    </div>
                </div>
            </section>

            <section class="b3c-box" aria-labelledby="confirm-step-2-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="confirm-step-2-title">Step 2 · Residential address &amp; guardian contact</h2>
                    <span class="b3c-box__meta">Address changes route to residency proof review</span>
                </div>
                <p class="b3c-note">If your residential address has not changed, keep the verified address below. If you moved, enter your new street address and we will queue a residency proof review while keeping your current verified address on file until our registrar approves it.</p>
                <div class="b3c-inline-grid">
                    <div class="app-field b3c-inline-grid__full">
                        <label class="app-field__label" for="confirm-street1">Street address</label>
                        <input id="confirm-street1"
                               class="app-field__input"
                               type="text"
                               name="streetLine1"
                               maxlength="200"
                               value="${selectedStudent.streetLine1() != null ? selectedStudent.streetLine1() : ""}"
                               autocomplete="street-address"
                               data-pii-blur>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="confirm-street2">Apt, suite, or unit (optional)</label>
                        <input id="confirm-street2"
                               class="app-field__input"
                               type="text"
                               name="streetLine2"
                               maxlength="200"
                               placeholder="e.g., Apt 2B">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="confirm-city">City</label>
                        <input id="confirm-city"
                               class="app-field__input"
                               type="text"
                               name="city"
                               maxlength="100"
                               value="${selectedStudent.city() != null ? selectedStudent.city() : ""}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="confirm-state">State</label>
                        <input id="confirm-state"
                               class="app-field__input"
                               type="text"
                               name="stateCode"
                               maxlength="2"
                               value="${stateValue}">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="confirm-zip">ZIP code</label>
                        <input id="confirm-zip"
                               class="app-field__input b3c-num"
                               type="text"
                               name="postalCode"
                               maxlength="10"
                               value="${selectedStudent.postalCode() != null ? selectedStudent.postalCode() : ""}"
                               autocomplete="postal-code">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="confirm-guardian-phone">Guardian mobile phone</label>
                        <input id="confirm-guardian-phone"
                               class="app-field__input b3c-num"
                               type="tel"
                               name="guardianPhoneMobile"
                               maxlength="30"
                               value="${selectedStudent.guardianPhone() != null ? selectedStudent.guardianPhone() : ""}"
                               autocomplete="tel"
                               data-pii-blur>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="confirm-guardian-email">Guardian email</label>
                        <input id="confirm-guardian-email"
                               class="app-field__input"
                               type="email"
                               name="guardianEmail"
                               maxlength="320"
                               value="${selectedStudent.guardianEmail() != null ? selectedStudent.guardianEmail() : ""}"
                               autocomplete="email"
                               data-pii-blur>
                    </div>
                </div>
            </section>

            <section class="b3c-box" aria-labelledby="confirm-step-3-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="confirm-step-3-title">Step 3 · Emergency contact &amp; authorized pickup</h2>
                    <span class="b3c-box__meta">Used if we cannot reach a parent or guardian</span>
                </div>
                <p class="b3c-note">List a trusted adult we can call or release your child to in an emergency or unexpected early dismissal.</p>
                <div class="b3c-inline-grid">
                    <div class="app-field">
                        <label class="app-field__label" for="confirm-emergency-name">Emergency &amp; pickup contact name</label>
                        <input id="confirm-emergency-name"
                               class="app-field__input"
                               type="text"
                               name="emergencyContactName"
                               maxlength="160"
                               placeholder="e.g., Jordan Rivera (Aunt)">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="confirm-emergency-phone">Emergency contact phone</label>
                        <input id="confirm-emergency-phone"
                               class="app-field__input b3c-num"
                               type="tel"
                               name="emergencyContactPhone"
                               maxlength="30"
                               placeholder="e.g., 734-555-0199">
                    </div>
                </div>
            </section>

            <section class="b3c-box" aria-labelledby="confirm-step-4-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="confirm-step-4-title">Step 4 · Annual permissions &amp; electronic signature</h2>
                    <span class="b3c-box__meta">Required to complete confirmation</span>
                </div>
                <div class="b3c-inline-grid">
                    <label class="app-check b3c-inline-grid__full">
                        <input class="app-check__input" type="checkbox" name="directoryOptOut" value="true">
                        <span>Opt out of FERPA directory information sharing (yearbook, honor roll, and school directories).</span>
                    </label>
                    <label class="app-check b3c-inline-grid__full">
                        <input class="app-check__input" type="checkbox" name="handbookAcknowledged" value="true" required>
                        <span>I have reviewed and acknowledge this year's family handbook, attendance expectations, and technology acceptable-use guidelines.</span>
                    </label>
                    <div class="app-field b3c-inline-grid__full">
                        <label class="app-field__label" for="confirm-esign-name">Typed electronic signature (full legal name)</label>
                        <input id="confirm-esign-name"
                               class="app-field__input"
                               type="text"
                               name="eSignedName"
                               maxlength="160"
                               required
                               value="${selectedStudent.eSignedName() != null ? selectedStudent.eSignedName() : ""}"
                               placeholder="${selectedStudent.guardianName() != null && !selectedStudent.guardianName().isBlank() ? selectedStudent.guardianName() : "Type your full legal name"}"
                               data-pii-blur>
                    </div>
                </div>
                <div class="pt-card-actions">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "verified")Submit annual data confirmation</button>
                    <a class="app-button app-button--standard" href="/portal">Cancel</a>
                </div>
            </section>
        </form>
    `
)
