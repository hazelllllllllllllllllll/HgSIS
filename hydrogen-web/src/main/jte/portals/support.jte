@import org.hydrogen.domain.counseling.CounselingPhase2Models.PortalIripCardView
@import org.hydrogen.domain.health.HealthNoticeService.PortalHealthComplianceSummary
@import org.hydrogen.domain.portals.PortalAccessService.StudentPortalView
@import org.hydrogen.domain.portals.PortalAccessService.ViewerRole
@import org.hydrogen.domain.sped.SpecialProgramsModels.PortalSpecialProgramsSummary
@import org.hydrogen.web.portals.PortalChromeModel
@import org.hydrogen.web.portals.PortalController
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param StudentPortalView view
@param PortalChromeModel portalChrome = null
@param PortalHealthComplianceSummary healthCompliance = null
@param PortalIripCardView iripCard = null
@param PortalSpecialProgramsSummary specialProgramsSummary = null
@template.layout.portal_shell(
    pageTitle = (view.access().viewerRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal") + " · Health & Support",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = view.access().viewerRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal",
    studentViewer = view.access().viewerRole() == ViewerRole.STUDENT,
    extraCss = (iripCard != null && iripCard.moduleEnabled() && !iripCard.items().isEmpty()) ? "/css/counseling.css" : null,
    main = @`
        !{boolean isStudent = view.access().viewerRole() == ViewerRole.STUDENT;
          boolean hasHealth = healthCompliance != null && healthCompliance.moduleEnabled();
          boolean hasHealthAlert = hasHealth && (!healthCompliance.missingVaccineGroups().isEmpty()
                  || (healthCompliance.kindergartenScreeningRequired() && !healthCompliance.missingScreenings().isEmpty()));
          boolean hasIrip = iripCard != null && iripCard.moduleEnabled() && !iripCard.items().isEmpty();
          boolean hasSped = PortalController.hasSpecialProgramsContent(specialProgramsSummary);
          boolean showAllClear = !hasHealthAlert && !hasIrip && !hasSped;}
        @template.portals.nav(
            studentId = view.studentId(),
            studentDisplayName = view.studentDisplayName(),
            gradeLevel = view.gradeLevel(),
            schoolName = view.schoolName(),
            sisId = view.sisId(),
            activeTab = "support",
            portalChrome = portalChrome
        )

        @if (showAllClear)
            <section class="b3c-box" aria-labelledby="pt-all-clear-title">
                <div class="pt-all-clear">
                    @template.layout.icon(name = "check_circle")
                    <div>
                        <h2 id="pt-all-clear-title">Health &amp; support records are up to date</h2>
                        <p>Immunizations are complete and no active support plans require your attention.</p>
                    </div>
                </div>
            </section>
        @endif

        @if (hasHealth)
            <section id="pt-health" class="b3c-box" aria-labelledby="health-compliance-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="health-compliance-title">Immunizations &amp; health screenings</h2>
                    @if (hasHealthAlert)
                        <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "warning")Action needed</span>
                    @else
                        <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Complete</span>
                    @endif
                </div>

                @if (hasHealthAlert)
                    <dl class="pt-dl">
                        @if (!healthCompliance.missingVaccineGroups().isEmpty())
                            <div>
                                <dt>Vaccines needed</dt>
                                <dd>${String.join(", ", healthCompliance.missingVaccineGroups())}</dd>
                            </div>
                        @endif
                        @if (healthCompliance.kindergartenScreeningRequired() && !healthCompliance.missingScreenings().isEmpty())
                            <div>
                                <dt>Kindergarten screenings needed</dt>
                                <dd>${String.join(", ", healthCompliance.missingScreenings())}</dd>
                            </div>
                        @endif
                        <div>
                            <dt>State registry (MCIR)</dt>
                            <dd>${healthCompliance.mcirStatus()}</dd>
                        </div>
                    </dl>
                    <p class="b3c-note">Contact your school nurse or Front Desk to share updated records.</p>
                @else
                    <dl class="pt-dl">
                        <div>
                            <dt>Immunization status</dt>
                            <dd>Complete <span class="b3c-quiet">· State registry (MCIR)</span></dd>
                        </div>
                        @if (healthCompliance.hasActiveWaiver())
                            <div>
                                <dt>Waiver on file</dt>
                                <dd>Active certified waiver</dd>
                            </div>
                        @endif
                    </dl>
                @endif
            </section>
        @endif

        @if (hasIrip)
            @template.counseling.portal_irip_card(iripCard = iripCard)
        @endif

        @if (hasSped)
            <section class="b3c-box" aria-labelledby="portal-sped-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="portal-sped-title">@template.layout.icon(name = "accessibility_new")Special programs &amp; support plan</h2>
                    @if (specialProgramsSummary.viewerCanSignConsent())
                        <span class="b3c-chip b3c-chip--warn">Notices &amp; consent available</span>
                    @else
                        <span class="b3c-box__meta b3c-num">${specialProgramsSummary.activePlans().size()} active plan(s)</span>
                    @endif
                </div>
                @if (!specialProgramsSummary.activePlans().isEmpty())
                    !{var primaryPlan = specialProgramsSummary.activePlans().getFirst();}
                    <dl class="pt-dl">
                        <div>
                            <dt>Program</dt>
                            <dd>${primaryPlan.planTypeLabel()}</dd>
                        </div>
                        @if (primaryPlan.annualReviewDueOn() != null)
                            <div>
                                <dt>Next annual review</dt>
                                <dd class="b3c-num">${primaryPlan.annualReviewDueOn().toString()}</dd>
                            </div>
                        @endif
                        @if (primaryPlan.caseManagerName() != null)
                            <div>
                                <dt>Case manager</dt>
                                <dd>${primaryPlan.caseManagerName()}</dd>
                            </div>
                        @endif
                    </dl>
                @else
                    <p class="b3c-note">View notices, meeting invitations, procedural safeguards, and consent records.</p>
                @endif
                <div class="pt-card-actions">
                    <a class="app-button app-button--standard" href="/portal/students/${view.studentId()}/special-programs">Open special programs</a>
                </div>
            </section>
        @endif

        @if (isStudent && !view.guardianConsents().isEmpty())
            @if (view.access().adultStudent())
                <section id="pt-ferpa" class="b3c-box b3c-box--flush" aria-labelledby="consent-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="consent-title">FERPA age-18 guardian sharing</h2>
                        <span class="b3c-box__meta">Adult student rights active — manage guardian portal consent</span>
                    </div>
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide pt-stack">
                            <caption class="b3c-sr-only">Guardian consent for this adult student</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Guardian</th>
                                    <th scope="col">Relationship</th>
                                    <th scope="col">Contact</th>
                                    <th scope="col">Adult Consent</th>
                                    <th scope="col"><span class="b3c-sr-only">Action</span></th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var gc : view.guardianConsents())
                                    <tr>
                                        <td class="admin-list__name" data-label="Guardian"><span data-pii-blur>${gc.displayName()}</span></td>
                                        <td data-label="Relationship">${gc.relationship() != null ? gc.relationship() : "Guardian"}</td>
                                        <td data-label="Contact">
                                            @if (gc.custodyRestricted())
                                                <span class="b3c-quiet">Restricted</span>
                                            @elseif (gc.safeEmail() != null)
                                                <span data-pii-blur>${gc.safeEmail()}</span>
                                            @else
                                                Not on file
                                            @endif
                                        </td>
                                        <td data-label="Adult Consent">
                                            @if (gc.adultConsentGranted())
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Consent Granted</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">No Adult Waiver</span>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            <form method="post" action="/portal/students/${view.studentId()}/ferpa-consent" class="pt-inline-form">
                                                @template.layout.csrf()
                                                <input type="hidden" name="guardianId" value="${gc.guardianId()}">
                                                <input type="hidden" name="decision" value="${gc.adultConsentGranted() ? "revoke" : "grant"}">
                                                <button type="submit" class="${gc.adultConsentGranted() ? "app-button app-button--standard app-button--danger" : "app-button app-button--main"}">
                                                    ${gc.adultConsentGranted() ? "Revoke Consent" : "Grant Adult Consent"}
                                                </button>
                                            </form>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                </section>
            @else
                <section id="pt-ferpa" class="b3c-box" aria-labelledby="consent-minor-title">
                    <details class="pt-disclosure">
                        <summary id="consent-minor-title">Family access (automatic until age 18)</summary>
                        <p class="b3c-note">At age 18, educational record rights transfer to you under FERPA and you can grant or revoke guardian portal access here.</p>
                    </details>
                </section>
            @endif
        @endif
    `
)
