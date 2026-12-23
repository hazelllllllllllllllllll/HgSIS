@import java.util.List
@import org.hydrogen.domain.enrollment.Student
@import org.hydrogen.domain.sped.SpecialProgramsModels.ConsentSignature
@import org.hydrogen.domain.sped.SpecialProgramsModels.PriorWrittenNotice
@import org.hydrogen.domain.sped.SpecialProgramsModels.ProceduralSafeguardsLog
@import org.hydrogen.domain.sped.SpecialProgramsModels.SpedMeeting
@import org.hydrogen.domain.sped.StudentSpedWorkspace
@import org.hydrogen.domain.sped.SupportPlan
@import org.hydrogen.web.sped.SpedLabels
@import org.hydrogen.web.sped.SpedWeb
@import org.hydrogen.web.sped.SpedStudioController.ReadinessItem
@param Student student
@param StudentSpedWorkspace workspace
@param SupportPlan plan
@param List<SpedMeeting> meetings
@param List<PriorWrittenNotice> pwns
@param List<ProceduralSafeguardsLog> safeguards
@param List<ConsentSignature> consents
@param String prevSection
@param List<ReadinessItem> readiness
@param boolean canManageNotices
@param String studioBase
@param String modeSuffix
@param String modeValue
@param String planBadge
@param String pwnAutoSummary
<section class="sped-editor-panel" aria-labelledby="ed-ready-title">
    <div class="sped-editor-panel__head">
        <div>
            <h2 class="sped-editor-panel__title" id="ed-ready-title">Compliance Readiness Checklist (Advisory)</h2>
            <p class="sped-editor-panel__sub">Review recommended items before activating the plan. Warnings are advisory and never lock your meeting draft.</p>
        </div>
    </div>
    <ul class="sped-readiness-list">
        @for (var item : readiness)
            <li class="sped-readiness-item ${item.complete() ? "sped-readiness-item--done" : "sped-readiness-item--missing"}">
                <span>
                    <strong>${item.complete() ? "✓" : "!"} ${item.label()}</strong>
                    <span class="sped-subline">${item.detail()}</span>
                </span>
                @if (!item.sectionKey().equals("wrapup"))
                    <a class="sped-readiness-item__link" href="${studioBase}?section=${item.sectionKey()}${modeSuffix}" data-studio-nav-link>Jump to section ›</a>
                @endif
            </li>
        @endfor
    </ul>
</section>

<section class="sped-editor-panel" aria-labelledby="ed-team-title">
    <div class="sped-editor-panel__head">
        <div>
            <h2 class="sped-editor-panel__title" id="ed-team-title">${planBadge} Team Attendance</h2>
            <p class="sped-editor-panel__sub">Participants present at the meeting for the plan signature ledger.</p>
        </div>
        <span class="b3c-chip b3c-num">${workspace.teamMembers().size()}</span>
    </div>

    @if (!workspace.teamMembers().isEmpty())
        <div class="sped-item-stack">
            @for (var member : workspace.teamMembers())
                <article class="sped-item-card">
                    <div class="sped-item-card__head">
                        <div>
                            <h3 class="sped-item-card__title">${member.memberName() != null ? member.memberName() : "Participant"}</h3>
                            <p class="sped-item-card__meta">${member.roleLabel()}@if (member.attendedOn() != null) · Attended <span class="b3c-num">${member.attendedOn().toString()}</span>@endif</p>
                        </div>
                        <form method="post" action="${studioBase}/team/${member.id()}/remove" class="sped-inline-form" data-studio-ajax="true">
                            @template.layout.csrf()
                            <input type="hidden" name="mode" value="${modeValue}">
                            <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "delete")Remove</button>
                        </form>
                    </div>
                    <details class="b3c-details">
                        <summary>Edit team member</summary>
                        <div class="b3c-details__body">
                            <form method="post" action="${studioBase}/team/${member.id()}/update" class="sped-studio-fields" data-studio-form data-studio-ajax="true">
                                @template.layout.csrf()
                                <input type="hidden" name="mode" value="${modeValue}">
                                <div class="app-field">
                                    <label class="app-field__label" for="tm-user-${member.id()}">Staff member (optional)</label>
                                    <select id="tm-user-${member.id()}" class="app-field__select" name="userId">
                                        <option value="">External participant</option>
                                        @for (var staff : workspace.staffOptions())
                                            <option value="${staff.userId()}" selected="${member.userId() != null && member.userId().longValue() == staff.userId()}">${staff.displayName()}</option>
                                        @endfor
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="tm-ext-${member.id()}">External / parent name</label>
                                    <input id="tm-ext-${member.id()}" class="app-field__input" type="text" name="externalName" maxlength="200" value="${member.userId() == null && member.memberName() != null ? member.memberName() : ""}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="tm-role-${member.id()}">Role</label>
                                    <input id="tm-role-${member.id()}" class="app-field__input" type="text" name="roleLabel" maxlength="100" value="${member.roleLabel()}" required>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="tm-date-${member.id()}">Attended on</label>
                                    <input id="tm-date-${member.id()}" class="app-field__input b3c-num" type="date" name="attendedOn" value="${member.attendedOn() != null ? member.attendedOn().toString() : ""}">
                                </div>
                                <div class="sped-studio-fields__full">
                                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "save")Update member</button>
                                </div>
                            </form>
                        </div>
                    </details>
                </article>
            @endfor
        </div>
    @endif

    <details class="b3c-details" open="${workspace.teamMembers().isEmpty()}">
        <summary>+ Add team member</summary>
        <div class="b3c-details__body">
            <form method="post" action="${studioBase}/team/add" class="sped-studio-fields" data-studio-form data-studio-ajax="true">
                @template.layout.csrf()
                <input type="hidden" name="mode" value="${modeValue}">
                <div class="app-field">
                    <label class="app-field__label" for="ntm-user">Staff member (optional)</label>
                    <select id="ntm-user" class="app-field__select" name="userId">
                        <option value="">External participant (enter name)</option>
                        @for (var staff : workspace.staffOptions())
                            <option value="${staff.userId()}">${staff.displayName()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ntm-ext">External / parent name</label>
                    <input id="ntm-ext" class="app-field__input" type="text" name="externalName" maxlength="200" placeholder="Parent / Guardian or Outside Specialist">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ntm-role">Role</label>
                    <input id="ntm-role" class="app-field__input" type="text" name="roleLabel" maxlength="100" placeholder="Parent/Guardian, General Ed Teacher, LEA Rep…" required>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ntm-date">Attended on</label>
                    <input id="ntm-date" class="app-field__input b3c-num" type="date" name="attendedOn">
                </div>
                <div class="sped-studio-fields__full">
                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "add")Add team member</button>
                </div>
            </form>
        </div>
    </details>
</section>

<section class="sped-editor-panel" aria-labelledby="ed-pwn-title">
    <div class="sped-editor-panel__head">
        <div>
            <h2 class="sped-editor-panel__title" id="ed-pwn-title">Prior Written Notice (PWN), Meetings &amp; Consent</h2>
            <p class="sped-editor-panel__sub">7-element IDEA/504 notices, scheduled meetings, procedural safeguards, and consent signatures.</p>
        </div>
    </div>

    @if (!pwns.isEmpty())
        <div class="sped-item-stack">
            @for (var pwn : pwns)
                <article class="sped-item-card">
                    <div class="sped-item-card__head">
                        <div>
                            <h3 class="sped-item-card__title">PWN-${pwn.id()} · ${SpedLabels.pwnCategory(pwn.noticeActionCategory())} (${SpedLabels.languageLabel(pwn.languageCode())})</h3>
                            <p class="sped-item-card__meta" data-pii-blur>${pwn.actionProposedOrRefused()}</p>
                        </div>
                        <div class="sped-item-card__actions">
                            <span class="b3c-chip ${pwn.isFinalized() ? "b3c-chip--ok" : "b3c-chip--warn"}">${pwn.isFinalized() ? "Finalized" : "Draft"}</span>
                            @if (!pwn.isFinalized() && canManageNotices)
                                <form method="post" action="/students/${student.id()}/sped/pwn/${pwn.id()}/finalize" class="sped-inline-form">
                                    @template.layout.csrf()
                                    <input type="hidden" name="supportPlanId" value="${plan.id()}">
                                    <input type="hidden" name="returnTo" value="studio">
                                    <input type="hidden" name="section" value="wrapup">
                                    <input type="hidden" name="mode" value="${modeValue}">
                                    <input type="hidden" name="deliveryMethod" value="portal">
                                    <input type="hidden" name="deliverToPortal" value="true">
                                    <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "lock")Finalize</button>
                                </form>
                            @endif
                            @if ("en".equalsIgnoreCase(pwn.languageCode()) || "es".equalsIgnoreCase(pwn.languageCode()))
                                <a class="app-button app-button--text" href="/students/${student.id()}/sped/pwn/${pwn.id()}/pdf">PDF</a>
                            @else
                                <a class="app-button app-button--text" href="/students/${student.id()}/sped/pwn/${pwn.id()}/print">Print</a>
                            @endif
                        </div>
                    </div>
                </article>
            @endfor
        </div>
    @endif

    @if (canManageNotices)
        <details class="b3c-details">
            <summary>+ Draft 7-element Prior Written Notice</summary>
            <div class="b3c-details__body">
                <form method="post" action="/students/${student.id()}/sped/pwn" class="sped-studio-fields">
                    @template.layout.csrf()
                    <input type="hidden" name="supportPlanId" value="${plan.id()}">
                    <input type="hidden" name="returnTo" value="studio">
                    <input type="hidden" name="section" value="wrapup">
                    <input type="hidden" name="mode" value="${modeValue}">
                    <div class="app-field">
                        <label class="app-field__label" for="st-pwn-cat">Notice action category</label>
                        <select id="st-pwn-cat" class="app-field__select" name="noticeActionCategory" required>
                            @if (plan.isIep())
                                <option value="annual_iep_revision">Annual IEP revision</option>
                                <option value="initial_iep_offer">Initial IEP offer (FAPE)</option>
                                <option value="placement_change">Placement / LRE change</option>
                                <option value="reevaluation">Re-evaluation</option>
                                <option value="exit_graduation">Exit / graduation</option>
                            @else
                                <option value="section_504_notice">Section 504 notice</option>
                            @endif
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="st-pwn-lang">Language</label>
                        <select id="st-pwn-lang" class="app-field__select" name="languageCode">
                            <option value="en">English (PDF + Print)</option>
                            <option value="es">Spanish (PDF + Print)</option>
                            <option value="ar">Arabic (RTL Print)</option>
                            <option value="bn">Bengali (UTF-8 Print)</option>
                        </select>
                    </div>
                    <div class="app-field sped-studio-fields__full">
                        <label class="app-field__label" for="st-pwn-1">1. Action proposed or refused</label>
                        <textarea id="st-pwn-1" class="app-field__input app-field__input--multiline" name="actionProposedOrRefused" rows="2" required></textarea>
                        <button type="button" class="app-button app-button--text"
                                data-pwn-prefill
                                data-pwn-prefill-target="st-pwn-1"
                                data-pwn-prefill-text="${pwnAutoSummary}">Prefill from current plan summary</button>
                    </div>
                    <div class="app-field sped-studio-fields__full">
                        <label class="app-field__label" for="st-pwn-2">2. Explanation why</label>
                        <textarea id="st-pwn-2" class="app-field__input app-field__input--multiline" name="explanationWhy" rows="2" required></textarea>
                    </div>
                    <div class="app-field sped-studio-fields__full">
                        <label class="app-field__label" for="st-pwn-3">3. Evaluation procedures, tests, or records used</label>
                        <textarea id="st-pwn-3" class="app-field__input app-field__input--multiline" name="evaluationBasis" rows="2" required></textarea>
                    </div>
                    <div class="app-field sped-studio-fields__full">
                        <label class="app-field__label" for="st-pwn-4">4. Other options considered and rejected</label>
                        <textarea id="st-pwn-4" class="app-field__input app-field__input--multiline" name="otherOptionsConsidered" rows="2" required></textarea>
                    </div>
                    <div class="app-field sped-studio-fields__full">
                        <label class="app-field__label" for="st-pwn-5">5. Other relevant factors</label>
                        <textarea id="st-pwn-5" class="app-field__input app-field__input--multiline" name="otherRelevantFactors" rows="2"></textarea>
                    </div>
                    <div class="app-field sped-studio-fields__full">
                        <label class="app-field__label" for="st-pwn-6">6. Procedural safeguards statement</label>
                        <textarea id="st-pwn-6" class="app-field__input app-field__input--multiline" name="safeguardsStatement" rows="2" required>Parents of a child with a disability have protection under IDEA procedural safeguards.</textarea>
                    </div>
                    <div class="app-field sped-studio-fields__full">
                        <label class="app-field__label" for="st-pwn-7">7. Sources for parents to contact for assistance</label>
                        <textarea id="st-pwn-7" class="app-field__input app-field__input--multiline" name="parentAssistanceContacts" rows="2" required>District Special Education Desk and Michigan Alliance for Families.</textarea>
                    </div>
                    <div class="sped-studio-fields__full">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "edit_note")Save PWN draft</button>
                    </div>
                </form>
            </div>
        </details>

        <details class="b3c-details">
            <summary>+ Schedule meeting · Log safeguards · Record wet-ink consent</summary>
            <div class="b3c-details__body">
                <div class="sped-item-stack">
                    <form method="post" action="/students/${student.id()}/sped/meetings" class="sped-studio-fields">
                        @template.layout.csrf()
                        <input type="hidden" name="supportPlanId" value="${plan.id()}">
                        <input type="hidden" name="returnTo" value="studio">
                        <input type="hidden" name="section" value="wrapup">
                        <input type="hidden" name="mode" value="${modeValue}">
                        <div class="app-field">
                            <label class="app-field__label" for="st-mtg-type">Meeting type</label>
                            <select id="st-mtg-type" class="app-field__select" name="meetingType" required>
                                <option value="annual_iep">Annual IEP review</option>
                                <option value="initial_iep">Initial IEP meeting</option>
                                <option value="iep_amendment">IEP amendment</option>
                                <option value="section_504_initial">Initial Section 504 meeting</option>
                                <option value="section_504_review">Section 504 review</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="st-mtg-start">Scheduled start (UTC)</label>
                            <input id="st-mtg-start" class="app-field__input" type="datetime-local" name="scheduledStartUtc" required>
                        </div>
                        <div class="app-field sped-studio-fields__full">
                            <label class="app-field__label" for="st-mtg-loc">Location or video link</label>
                            <input id="st-mtg-loc" class="app-field__input" type="text" name="locationOrMode" maxlength="200" required>
                        </div>
                        <div class="sped-studio-fields__full">
                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "calendar_month")Schedule meeting</button>
                        </div>
                    </form>

                    <form method="post" action="/students/${student.id()}/sped/safeguards" class="sped-studio-fields">
                        @template.layout.csrf()
                        <input type="hidden" name="supportPlanId" value="${plan.id()}">
                        <input type="hidden" name="returnTo" value="studio">
                        <input type="hidden" name="section" value="wrapup">
                        <input type="hidden" name="mode" value="${modeValue}">
                        <div class="app-field">
                            <label class="app-field__label" for="st-sg-trig">Safeguards trigger</label>
                            <select id="st-sg-trig" class="app-field__select" name="triggerEvent" required>
                                <option value="annual_notice">Annual notice</option>
                                <option value="initial_referral">Initial referral</option>
                                <option value="transfer_of_rights">Transfer of rights</option>
                                <option value="parent_request">Parent request</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="st-sg-meth">Delivery method</label>
                            <select id="st-sg-meth" class="app-field__select" name="deliveryMethod" required>
                                <option value="in_person_meeting">In-person meeting</option>
                                <option value="portal">Family portal</option>
                                <option value="postal_mail">Postal mail</option>
                                <option value="email">Email</option>
                            </select>
                        </div>
                        <div class="sped-studio-fields__full">
                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "assignment_turned_in")Log procedural safeguards</button>
                        </div>
                    </form>

                    <form method="post" action="/students/${student.id()}/sped/consents/wet-ink" class="sped-studio-fields">
                        @template.layout.csrf()
                        <input type="hidden" name="supportPlanId" value="${plan.id()}">
                        <input type="hidden" name="returnTo" value="studio">
                        <input type="hidden" name="section" value="wrapup">
                        <input type="hidden" name="mode" value="${modeValue}">
                        <div class="app-field">
                            <label class="app-field__label" for="st-wi-purp">Consent purpose</label>
                            <select id="st-wi-purp" class="app-field__select" name="consentPurpose" required>
                                <option value="initial_iep_services">Initial IEP services</option>
                                <option value="annual_iep_ack">Annual IEP acknowledgment</option>
                                <option value="section_504_plan">Section 504 plan</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="st-wi-dec">Decision</label>
                            <select id="st-wi-dec" class="app-field__select" name="decision" required>
                                <option value="consented">Consented</option>
                                <option value="partial_consent">Partial consent</option>
                                <option value="declined">Declined</option>
                                <option value="acknowledged">Acknowledged</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="st-wi-role">Signer role</label>
                            <select id="st-wi-role" class="app-field__select" name="signerRole" required>
                                <option value="guardian">Guardian</option>
                                <option value="adult_student">Adult student (18+)</option>
                                <option value="surrogate_parent">Surrogate parent</option>
                                <option value="court_guardian">Court guardian</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="st-wi-name">Signer full legal name</label>
                            <input id="st-wi-name" class="app-field__input" type="text" name="typedSignatureName" maxlength="200" required>
                        </div>
                        <div class="app-field sped-studio-fields__full">
                            <label class="app-field__label" for="st-wi-doc">Attestation text</label>
                            <textarea id="st-wi-doc" class="app-field__input app-field__input--multiline" name="documentText" rows="2" required>Signed written consent received on paper form.</textarea>
                        </div>
                        <div class="sped-studio-fields__full">
                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "verified")Record wet-ink consent</button>
                        </div>
                    </form>
                </div>
            </div>
        </details>
    @endif

    @if (!meetings.isEmpty() || !safeguards.isEmpty() || !consents.isEmpty())
        <div class="sped-item-stack">
            @if (!meetings.isEmpty())
                <p class="tier-label">Scheduled meetings (${meetings.size()})</p>
                <ul class="sped-ctx-list">
                    @for (var mtg : meetings)
                        <li><strong>${SpedLabels.meetingType(mtg.meetingType())}</strong> · <span class="b3c-num">${SpedWeb.formatUtcTimestamp(mtg.scheduledStartUtc())}</span> · ${mtg.locationOrMode()}</li>
                    @endfor
                </ul>
            @endif
            @if (!safeguards.isEmpty())
                <p class="tier-label">Procedural safeguards delivered (${safeguards.size()})</p>
                <ul class="sped-ctx-list">
                    @for (var sg : safeguards)
                        <li><strong>${SpedLabels.safeguardTrigger(sg.triggerEvent())}</strong> · ${SpedLabels.deliveryMethod(sg.deliveryMethod())} (${SpedLabels.languageLabel(sg.languageCode())}) · <span class="b3c-num">${sg.deliveredOn() != null ? sg.deliveredOn().toString() : "—"}</span></li>
                    @endfor
                </ul>
            @endif
            @if (!consents.isEmpty())
                <p class="tier-label">Consent signatures (${consents.size()})</p>
                <ul class="sped-ctx-list">
                    @for (var c : consents)
                        <li><strong>${SpedLabels.consentPurpose(c.consentPurpose())}</strong> — ${SpedLabels.consentDecision(c.decision())} · <span data-pii-blur>${c.typedSignatureName() != null ? c.typedSignatureName() : "Recorded"}</span> (${SpedLabels.deliveryMethod(c.captureChannel())})</li>
                    @endfor
                </ul>
            @endif
        </div>
    @endif

    <div class="sped-editor-footer">
        <div class="sped-editor-footer__group">
            @if (prevSection != null)
                <a class="app-button app-button--standard" href="${studioBase}?section=${prevSection}${modeSuffix}" data-studio-nav-link>‹ Prev</a>
            @endif
        </div>
        <a class="app-button app-button--main" href="/students/${student.id()}/sped/plans/${plan.id()}/pdf">
            @template.layout.icon(name = "download")Download ${planBadge} PDF Packet
        </a>
    </div>
</section>
