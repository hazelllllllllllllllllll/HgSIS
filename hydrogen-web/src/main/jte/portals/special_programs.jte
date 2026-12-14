@import org.hydrogen.domain.sped.SpecialProgramsModels.PortalSpecialProgramsSummary
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param PortalSpecialProgramsSummary summary
@param boolean isStudentViewer
@param String notice
!{String portalLabel = isStudentViewer ? "Student Portal" : "Family Portal";}
<%-- Plain-language Family / Adult-Student Portal Special Programs screen. Zero Tier-3 clinical notes, zero raw
     disability codes, and strict FERPA custody / no_contact / Age-18 Transfer of Rights gating. --%>
@template.layout.b3c_shell(
    pageTitle = portalLabel + " · Special Programs",
    districtName = districtName,
    schoolName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Home",
    stepper = @`<a class="b3c-step" href="/portal/students/${summary.studentId()}">‹ Student overview</a>`,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/portals.css">
        <link rel="stylesheet" href="/css/sped.css">
        <div class="pt-page">
            <h1 class="pt-title" data-pii-blur>${summary.studentDisplayName()}</h1>
            <p class="pt-ids">Special programs, notices, meetings, and consent records</p>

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
                                            <a class="app-button app-button--text" href="/portal/students/${summary.studentId()}/special-programs/pwn/${pwn.id()}/print">@template.layout.icon(name = "article")View notice</a>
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
        </div>
    `
)
