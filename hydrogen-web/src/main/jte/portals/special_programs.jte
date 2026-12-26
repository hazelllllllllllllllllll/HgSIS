@import java.util.List
@import org.hydrogen.domain.forms.DigitalFormModels.FormFieldDefinition
@import org.hydrogen.domain.sped.SpecialProgramsModels.PortalSpecialProgramsSummary
@import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.PublishedProgressReportSummary
@import org.hydrogen.domain.sped.SpedCustomFormService.SpedPlanFormView
@import org.hydrogen.web.portals.PortalChromeModel
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param PortalSpecialProgramsSummary summary
@param boolean isStudentViewer
@param String notice = null
@param PortalChromeModel portalChrome = null
@param String gradeLevel = null
@param String schoolName = null
@param String sisId = null
@param List<PublishedProgressReportSummary> publishedProgressReports = null
@param List<SpedPlanFormView> customForms = List.of()
@template.layout.portal_shell(
    pageTitle = (isStudentViewer ? "Student Portal" : "Family Portal") + " · Special Programs",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = isStudentViewer ? "Student Portal" : "Family Portal",
    studentViewer = isStudentViewer,
    extraCss = "/css/sped.css",
    main = @`
        @template.portals.nav(
            studentId = summary.studentId(),
            studentDisplayName = summary.studentDisplayName(),
            gradeLevel = gradeLevel,
            schoolName = schoolName,
            sisId = sisId,
            activeTab = "support",
            portalChrome = portalChrome
        )

        <nav class="pt-subtabs" aria-label="Health and support sections">
            <a class="app-button app-button--standard" href="/portal/students/${summary.studentId()}/support">
                @template.layout.icon(name = "assignment_ind")Health &amp; Support
            </a>
            <a class="app-button app-button--main" href="/portal/students/${summary.studentId()}/special-programs" aria-current="page">
                @template.layout.icon(name = "accessibility_new")Special Programs
            </a>
        </nav>

        @if (notice != null && !notice.isBlank())
            <p class="sx-notice" role="status">${notice}</p>
        @endif

        @if (summary.age18RightsTransferred())
            <div class="sped-banner" role="status">
                <div>
                    @if (isStudentViewer)
                        <p class="sped-banner__title">Adult student rights active (IDEA and FERPA Age 18)</p>
                        <p class="sped-banner__text">Educational decision-making rights under IDEA and FERPA have transferred to you. You review and sign consents for your own plan.</p>
                    @else
                        <p class="sped-banner__title">Age-18 Transfer of Rights active (34 CFR 300.520)</p>
                        <p class="sped-banner__text">Educational decision-making and consent signature authority have transferred to the adult student.</p>
                    @endif
                </div>
            </div>
        @endif

        <section class="b3c-box" aria-labelledby="pt-plans-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="pt-plans-title">Active support plans</h2>
                <span class="b3c-box__meta b3c-num">${summary.activePlans().size()} active</span>
            </div>
            @if (summary.activePlans().isEmpty())
                <p class="b3c-note">No active IEP or Section 504 plan is currently on file.</p>
            @else
                @for (var plan : summary.activePlans())
                    <dl class="sped-dl">
                        <div>
                            <dt>Program</dt>
                            <dd>${plan.planTypeLabel()}</dd>
                        </div>
                        <div>
                            <dt>Case manager</dt>
                            <dd>${plan.caseManagerName() != null ? plan.caseManagerName() : "Assigned through school"}</dd>
                        </div>
                        <div>
                            <dt>Effective date</dt>
                            <dd class="b3c-num">${plan.effectiveOn() != null ? plan.effectiveOn().toString() : "Not on file"}</dd>
                        </div>
                        <div>
                            <dt>Next annual review</dt>
                            <dd class="b3c-num">${plan.annualReviewDueOn() != null ? plan.annualReviewDueOn().toString() : "Not on file"}</dd>
                        </div>
                        <div>
                            <dt>Accommodations &amp; goals</dt>
                            <dd class="b3c-num">${plan.activeAccommodationCount()} accommodation(s) · ${plan.activeGoalCount()} goal(s)</dd>
                        </div>
                        <div>
                            <dt>Consent status</dt>
                            <dd>${plan.parentConsentStatus()}</dd>
                        </div>
                    </dl>
                @endfor
            @endif
        </section>

        <section class="b3c-box b3c-box--flush" aria-labelledby="pt-progress-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="pt-progress-title">Goal progress reports</h2>
                <span class="b3c-box__meta b3c-num">${publishedProgressReports != null ? publishedProgressReports.size() : 0} report(s)</span>
            </div>
            @if (publishedProgressReports == null || publishedProgressReports.isEmpty())
                <p class="b3c-box__empty">No goal progress reports have been released yet this school year.</p>
            @else
                <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="pt-progress-title">
                    <table class="b3c-table-wide sped-stack">
                        <caption class="b3c-sr-only">Published goal progress reports</caption>
                        <thead>
                            <tr>
                                <th scope="col">Grading period</th>
                                <th scope="col">Program</th>
                                <th scope="col">Goals reported</th>
                                <th scope="col">Published</th>
                                <th scope="col">Download</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var pr : publishedProgressReports)
                                <tr>
                                    <td data-label="Grading period">
                                        <strong>${pr.gradingPeriodName() != null && !pr.gradingPeriodName().isBlank() ? pr.gradingPeriodName() : pr.gradingPeriodCode()}</strong>
                                        <span class="sped-subline b3c-num">${pr.gradingPeriodCode()}</span>
                                    </td>
                                    <td data-label="Program"><span class="b3c-chip">${pr.planTypeLabel()}</span></td>
                                    <td class="b3c-num" data-label="Goals reported">${pr.goalCount()} goal(s)</td>
                                    <td class="b3c-num" data-label="Published">${pr.publishedAt() != null ? pr.publishedAt().toString().substring(0, 10) : "Published"}</td>
                                    <td class="b3c-table-wide__actions" data-label="Download">
                                        <a class="app-button app-button--text" href="/portal/students/${summary.studentId()}/special-programs/progress/${pr.reportId()}/pdf?lang=en">@template.layout.icon(name = "picture_as_pdf")PDF (EN)</a>
                                        <a class="app-button app-button--text" href="/portal/students/${summary.studentId()}/special-programs/progress/${pr.reportId()}/pdf?lang=es">@template.layout.icon(name = "language")PDF (ES)</a>
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        <section class="b3c-box b3c-box--flush" aria-labelledby="pt-pwns-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="pt-pwns-title">Prior Written Notices</h2>
                <span class="b3c-box__meta b3c-num">${summary.finalizedPwns().size()} notice(s)</span>
            </div>
            @if (summary.finalizedPwns().isEmpty())
                <p class="b3c-box__empty">No finalized Prior Written Notices have been delivered to the portal yet.</p>
            @else
                <div class="b3c-box__scroll" tabindex="0" role="region" aria-labelledby="pt-pwns-title">
                    <table class="b3c-table-wide sped-stack">
                        <caption class="b3c-sr-only">Delivered Prior Written Notices</caption>
                        <thead>
                            <tr>
                                <th scope="col">Notice</th>
                                <th scope="col">Language</th>
                                <th scope="col">Summary</th>
                                <th scope="col">Action</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var pwn : summary.finalizedPwns())
                                <tr>
                                    <td class="b3c-num" data-label="Notice">PWN-${pwn.id()}</td>
                                    <td data-label="Language"><span class="b3c-chip">${pwn.languageCode()}</span></td>
                                    <td data-label="Summary"><span data-pii-blur>${pwn.actionProposedOrRefused()}</span></td>
                                    <td class="b3c-table-wide__actions" data-label="Action">
                                        <a class="app-button app-button--text" href="/portal/students/${summary.studentId()}/special-programs/pwn/${pwn.id()}/print">@template.layout.icon(name = "description")View notice</a>
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        <section class="b3c-box" aria-labelledby="pt-meetings-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="pt-meetings-title">Upcoming meetings &amp; procedural safeguards</h2>
                <span class="b3c-box__meta b3c-num">${summary.upcomingMeetings().size()} meeting(s) · ${summary.safeguardsLogs().size()} safeguards log(s)</span>
            </div>
            @if (summary.upcomingMeetings().isEmpty())
                <p class="b3c-note">No upcoming IEP or Section 504 meetings are scheduled.</p>
            @else
                <ul class="sped-checklist">
                    @for (var mtg : summary.upcomingMeetings())
                        <li>
                            <span><strong>${mtg.meetingType()}</strong> · ${mtg.locationOrMode()}</span>
                            <span class="b3c-num">${mtg.scheduledStartUtc() != null ? mtg.scheduledStartUtc().toString() : "TBD"}</span>
                        </li>
                    @endfor
                </ul>
            @endif
        </section>

        <section id="portal-custom-forms" class="b3c-box sped-touch" aria-labelledby="pt-custom-forms-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="pt-custom-forms-title">Shared IEP + 504 custom forms</h2>
                <span class="b3c-box__meta b3c-num">${customForms != null ? customForms.size() : 0} form(s)</span>
            </div>
            @if (customForms == null || customForms.isEmpty())
                <p class="b3c-note">No custom IEP or Section 504 forms have been shared with you yet.</p>
            @else
                <div class="sped-session-list">
                    @for (SpedPlanFormView f : customForms)
                        <article class="sped-session-card">
                            <div class="sped-session-card__head">
                                <strong>${f.title()}</strong>
                                @if (f.isSigned())
                                    <span class="b3c-chip b3c-chip--ok">${f.statusLabel()}</span>
                                @elseif ("awaiting_family".equals(f.status()))
                                    <span class="b3c-chip b3c-chip--warn">${f.statusLabel()}</span>
                                @else
                                    <span class="b3c-chip">${f.statusLabel()}</span>
                                @endif
                            </div>

                            @if (f.body() != null && !f.body().isBlank())
                                <p class="b3c-note">${f.body()}</p>
                            @endif

                            @if (f.isSigned())
                                <p class="b3c-note">
                                    Signed by <span data-pii-blur>${f.signedByName()}</span> (${f.signerRole()})@if (f.signedAt() != null) · <span class="b3c-num">${f.signedAt().toString().substring(0, 10)}</span>@endif
                                </p>
                                @if (!f.answers().isEmpty())
                                    <dl class="sped-dl">
                                        @for (var ans : f.answers())
                                            <div>
                                                <dt>${ans.label()}</dt>
                                                <dd>${ans.value()}</dd>
                                            </div>
                                        @endfor
                                    </dl>
                                @endif
                            @elseif (summary.viewerCanSignConsent())
                                <form method="post" action="/portal/students/${summary.studentId()}/special-programs/forms/${f.id()}/sign" class="sped-form-grid">
                                    @template.layout.csrf()
                                    @for (FormFieldDefinition field : f.fields())
                                        @if ("yes_no".equalsIgnoreCase(field.type()))
                                            <div class="app-field">
                                                <label class="app-field__label" for="pf-${f.id()}-${field.key()}">${f.fieldLabel(field.key())}@if (field.required()) *@endif</label>
                                                <select id="pf-${f.id()}-${field.key()}" class="app-field__select" name="field_${field.key()}" required="${field.required()}">
                                                    <option value="">Select an option</option>
                                                    <option value="yes" selected="${"yes".equalsIgnoreCase(field.defaultValue())}">Yes</option>
                                                    <option value="no" selected="${"no".equalsIgnoreCase(field.defaultValue())}">No</option>
                                                </select>
                                            </div>
                                        @elseif ("select".equalsIgnoreCase(field.type()))
                                            <div class="app-field">
                                                <label class="app-field__label" for="pf-${f.id()}-${field.key()}">${f.fieldLabel(field.key())}@if (field.required()) *@endif</label>
                                                <select id="pf-${f.id()}-${field.key()}" class="app-field__select" name="field_${field.key()}" required="${field.required()}">
                                                    <option value="">Select an option</option>
                                                    @for (String opt : field.options())
                                                        <option value="${opt}" selected="${opt.equals(field.defaultValue())}">${opt}</option>
                                                    @endfor
                                                </select>
                                            </div>
                                        @elseif ("date".equalsIgnoreCase(field.type()))
                                            <div class="app-field">
                                                <label class="app-field__label" for="pf-${f.id()}-${field.key()}">${f.fieldLabel(field.key())}@if (field.required()) *@endif</label>
                                                <input id="pf-${f.id()}-${field.key()}" class="app-field__input b3c-num" type="date" name="field_${field.key()}" value="${field.defaultValue() != null ? field.defaultValue() : ""}" required="${field.required()}">
                                            </div>
                                        @elseif ("attestation".equalsIgnoreCase(field.type()) || "checkbox".equalsIgnoreCase(field.type()))
                                            <label class="app-check sped-form-grid__full" for="pf-${f.id()}-${field.key()}">
                                                <input id="pf-${f.id()}-${field.key()}" class="app-check__input" type="checkbox" name="field_${field.key()}" value="true" required="${field.required()}">
                                                <span>${f.fieldLabel(field.key())}</span>
                                            </label>
                                        @else
                                            <div class="app-field sped-form-grid__full">
                                                <label class="app-field__label" for="pf-${f.id()}-${field.key()}">${f.fieldLabel(field.key())}@if (field.required()) *@endif</label>
                                                <input id="pf-${f.id()}-${field.key()}" class="app-field__input" type="text" name="field_${field.key()}" value="${field.defaultValue() != null ? field.defaultValue() : ""}" maxlength="2000" required="${field.required()}">
                                            </div>
                                        @endif
                                    @endfor

                                    <div class="app-field sped-form-grid__full">
                                        <label class="app-field__label" for="pf-sig-${f.id()}">Type your full legal name to sign</label>
                                        <input id="pf-sig-${f.id()}" class="app-field__input" type="text" name="typedSignatureName" maxlength="200" required>
                                    </div>
                                    <div class="sped-actions-row sped-form-grid__full">
                                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "verified")Submit &amp; Sign Form</button>
                                    </div>
                                </form>
                            @else
                                <p class="b3c-note">Electronic signing is not available on this portal account.</p>
                            @endif
                        </article>
                    @endfor
                </div>
            @endif
        </section>

        <section id="portal-consents" class="b3c-box sped-touch" aria-labelledby="pt-consent-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="pt-consent-title">Electronic consent signature</h2>
                <span class="b3c-box__meta b3c-num">${summary.consentSignatures().size()} signature(s) on file</span>
            </div>

            @if (summary.viewerCanSignConsent())
                <form method="post" action="/portal/students/${summary.studentId()}/special-programs/consents/sign" class="sped-form-grid">
                    @template.layout.csrf()
                    @if (!summary.activePlans().isEmpty())
                        <input type="hidden" name="supportPlanId" value="${summary.activePlans().getFirst().planId()}">
                    @endif
                    <div class="app-field">
                        <label class="app-field__label" for="pc-purpose">Consent purpose</label>
                        <select id="pc-purpose" class="app-field__select" name="consentPurpose" required>
                            <option value="initial_iep_services">Initial IEP placement and services</option>
                            <option value="annual_iep_ack">Annual IEP review acknowledgment</option>
                            <option value="section_504_plan">Section 504 plan</option>
                            <option value="initial_evaluation">Initial evaluation consent</option>
                            <option value="reevaluation">Re-evaluation consent</option>
                            <option value="safeguards_receipt">Procedural safeguards receipt</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="pc-lang">Language</label>
                        <select id="pc-lang" class="app-field__select" name="languageCode">
                            <option value="en">English</option>
                            <option value="es">Español</option>
                            <option value="ar">العربية</option>
                            <option value="bn">বাংলা</option>
                        </select>
                    </div>
                    <fieldset class="sped-form-grid__full">
                        <legend>Your decision</legend>
                        <label class="app-check">
                            <input class="app-check__input" type="radio" name="decision" value="consented" checked required>
                            <span>I give consent</span>
                        </label>
                        <label class="app-check">
                            <input class="app-check__input" type="radio" name="decision" value="declined" required>
                            <span>I do not give consent</span>
                        </label>
                        <label class="app-check">
                            <input class="app-check__input" type="radio" name="decision" value="acknowledged" required>
                            <span>I acknowledge receipt</span>
                        </label>
                    </fieldset>
                    <div class="app-field sped-form-grid__full">
                        <label class="app-field__label" for="pc-name">Type your full legal name to sign</label>
                        <input id="pc-name" class="app-field__input" type="text" name="typedSignatureName" maxlength="200" required>
                    </div>
                    <div class="app-field sped-form-grid__full">
                        <label class="app-field__label" for="pc-doc">Consent statement</label>
                        <textarea id="pc-doc" class="app-field__input app-field__input--multiline" name="documentText" rows="2" required>I understand this electronic signature carries the same legal effect as a handwritten signature.</textarea>
                    </div>
                    <div class="sped-actions-row sped-form-grid__full">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "verified")Submit signed decision</button>
                    </div>
                </form>
            @else
                <p class="b3c-note">
                    @if (!summary.portalEsignatureEnabled())
                        Electronic consent signatures are currently disabled by district policy. Contact the school Special Education Desk for paper forms.
                    @elseif (summary.age18RightsTransferred())
                        Educational decision-making rights have transferred to the adult student at age 18. Only the adult student may submit electronic consent signatures unless court guardianship is on file.
                    @else
                        Electronic consent signing is not available on this portal account.
                    @endif
                </p>
            @endif

            @if (!summary.consentSignatures().isEmpty())
                <ul class="sped-checklist">
                    @for (var sig : summary.consentSignatures())
                        <li>
                            <span>
                                <strong>${sig.consentPurpose()}</strong> · ${sig.decision()} · Signed by <span data-pii-blur>${sig.typedSignatureName()}</span> (${sig.signerRole()})
                            </span>
                            <span class="b3c-chip b3c-chip--ok b3c-num">@template.layout.icon(name = "verified")${sig.signedAt() != null ? sig.signedAt().toString() : "Recorded"}</span>
                        </li>
                    @endfor
                </ul>
            @endif
        </section>
    `
)
