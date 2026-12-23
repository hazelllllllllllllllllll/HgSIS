@import java.util.List
@import org.hydrogen.domain.enrollment.Student
@import org.hydrogen.domain.sped.SpecialProgramsModels.SpedBehaviorPlan
@import org.hydrogen.domain.sped.SpecialProgramsModels.SpedMdrReview
@import org.hydrogen.web.sped.SpedLabels
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param SpedMdrReview mdr
@param List<SpedBehaviorPlan> behaviorPlans
@param int clockElapsed
@param long daysRemaining
@param String notice
!{boolean completed = "completed".equalsIgnoreCase(mdr.status());
  String progressClass = completed ? "sped-progress--ok" : (daysRemaining <= 3 ? "sped-progress--danger" : "sped-progress--warn");}
<%-- IDEA 2-prong Manifestation Determination Review workspace, 10-day removal threshold banner,
     45-school-day IAES special-circumstance selector, and linked FBA/BIP behavior plans. --%>
@template.layout.b3c_shell(
    pageTitle = "Special Ed · Manifestation Determination",
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    stepper = @`
        <a class="b3c-step" href="/sped/mdr">‹ MDR &amp; Behavior</a>
        <a class="b3c-step" href="/students/${student.id()}/sped">‹ Student Plans</a>
    `,
    recordHeader = @`
        @template.layout.student_header(
            displayName = student.displayName(),
            generationCode = student.generationCode(),
            sisId = student.sisId(),
            stateId = student.stateStudentId(),
            gradeLevel = student.gradeLevel(),
            schoolName = student.schoolName(),
            status = student.status(),
            statusLabel = student.statusLabel(),
            preferredName = student.preferredFirstName(),
            compact = true,
            extraFlags = @`<span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "policy")MDR #${mdr.id()} · ${mdr.cumulativeRemovalDays().toPlainString()} removal days</span>`
        )
    `,
    pivots = @`@template.layout.student_pivots(studentId = student.id(), current = "plans")`,
    extraCss = "/css/students.css,/css/sped.css",
    main = @`
        <div class="tier-page">
            @if (notice != null && !notice.isBlank())
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            @if (completed && Boolean.TRUE.equals(mdr.isManifestation()))
                <div class="sped-banner sped-banner--warn" role="status">
                    <div>
                        <p class="sped-banner__title">Determination: Conduct IS a manifestation of the disability</p>
                        <p class="sped-banner__text">Return student to prior placement unless 45-school-day IAES special circumstances apply. Required FBA/BIP action: ${mdr.fbaBipActionRequired() != null ? SpedLabels.humanizeFallback(mdr.fbaBipActionRequired()) : "Review or conduct FBA/BIP"}.</p>
                    </div>
                </div>
            @elseif (completed && Boolean.FALSE.equals(mdr.isManifestation()))
                <div class="sped-banner" role="status">
                    <div>
                        <p class="sped-banner__title">Determination: Conduct is NOT a manifestation of the disability</p>
                        <p class="sped-banner__text">Standard disciplinary procedures apply while continuing FAPE educational services during removal and issuing Prior Written Notice.</p>
                    </div>
                </div>
            @else
                <div class="sped-banner sped-banner--danger" role="status">
                    <div>
                        <p class="sped-banner__title">10-day removal threshold active · IDEA MDR required within 10 school days</p>
                        <p class="sped-banner__text">Cumulative removal days: <span class="b3c-num">${mdr.cumulativeRemovalDays().toPlainString()}</span> · Hearing due by <span class="b3c-num">${mdr.mdrDueOn() != null ? mdr.mdrDueOn().toString() : "—"}</span>.</p>
                    </div>
                </div>
            @endif

            <section class="b3c-box" aria-labelledby="mdr-clock-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="mdr-clock-title">10-school-day MDR clock and discipline linkage</h2>
                    <span class="b3c-chip">${SpedLabels.deadlineStatus(mdr.status())}</span>
                </div>
                <dl class="sped-dl">
                    <div>
                        <dt>Trigger basis</dt>
                        <dd>${SpedLabels.humanizeFallback(mdr.triggerBasis())}</dd>
                    </div>
                    <div>
                        <dt>Cumulative removals (V014)</dt>
                        <dd class="b3c-num">${mdr.cumulativeRemovalDays().toPlainString()} days</dd>
                    </div>
                    <div>
                        <dt>Removal decision date</dt>
                        <dd class="b3c-num">${mdr.removalDecisionOn() != null ? mdr.removalDecisionOn().toString() : "—"}</dd>
                    </div>
                    <div>
                        <dt>MDR statutory due date</dt>
                        <dd class="b3c-num">${mdr.mdrDueOn() != null ? mdr.mdrDueOn().toString() : "—"}</dd>
                    </div>
                    <div>
                        <dt>MDR held date</dt>
                        <dd class="b3c-num">${mdr.mdrHeldOn() != null ? mdr.mdrHeldOn().toString() : "Pending"}</dd>
                    </div>
                    <div>
                        <dt>Special circumstance IAES</dt>
                        <dd>${mdr.specialCircumstanceIaes() != null ? SpedLabels.humanizeFallback(mdr.specialCircumstanceIaes()) : "None"}@if (mdr.iaesMaxSchoolDays() != null) (<span class="b3c-num">${mdr.iaesMaxSchoolDays()}</span> days)@endif</dd>
                    </div>
                </dl>
                <div class="sped-meter">
                    <progress class="sped-progress ${progressClass}" value="${clockElapsed}" max="10" aria-label="${clockElapsed} of 10 MDR school days elapsed"></progress>
                    <span class="b3c-quiet b3c-num">${clockElapsed} / 10 MDR school days elapsed</span>
                </div>
            </section>

            <section class="b3c-box" aria-labelledby="mdr-prongs-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="mdr-prongs-title">IDEA 2-prong Manifestation Determination checklist (34 CFR 300.530)</h2>
                    <span class="b3c-box__meta">Writes completion date back to Discipline V014</span>
                </div>
                <form method="post" action="/students/${student.id()}/sped/mdr/${mdr.id()}/determine">
                    @template.layout.csrf()
                    <div class="sped-prong">
                        <h3 class="sped-prong__title">Prong 1 · Relationship to disability</h3>
                        <p class="b3c-note">Was the conduct in question caused by, or did it have a direct and substantial relationship to, the student's disability?</p>
                        <fieldset>
                            <legend class="b3c-sr-only">Prong 1 determination</legend>
                            <label class="app-check">
                                <input class="app-check__input" type="radio" name="prong1CausedByDisability" value="true" checked="${Boolean.TRUE.equals(mdr.prong1CausedByDisability())}" required>
                                <span>Yes — direct and substantial relationship</span>
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="radio" name="prong1CausedByDisability" value="false" checked="${Boolean.FALSE.equals(mdr.prong1CausedByDisability())}" required>
                                <span>No — not directly related</span>
                            </label>
                        </fieldset>
                    </div>

                    <div class="sped-prong">
                        <h3 class="sped-prong__title">Prong 2 · IEP implementation</h3>
                        <p class="b3c-note">Was the conduct in question the direct result of the district's failure to implement the IEP?</p>
                        <fieldset>
                            <legend class="b3c-sr-only">Prong 2 determination</legend>
                            <label class="app-check">
                                <input class="app-check__input" type="radio" name="prong2FailureToImplement" value="true" checked="${Boolean.TRUE.equals(mdr.prong2FailureToImplement())}" required>
                                <span>Yes — failure to implement IEP</span>
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="radio" name="prong2FailureToImplement" value="false" checked="${Boolean.FALSE.equals(mdr.prong2FailureToImplement())}" required>
                                <span>No — IEP was implemented as written</span>
                            </label>
                        </fieldset>
                    </div>

                    <div class="sped-form-grid">
                        <div class="app-field">
                            <label class="app-field__label" for="mdr-held-on">MDR meeting held date</label>
                            <input id="mdr-held-on" class="app-field__input b3c-num" type="date" name="mdrHeldOn" value="${mdr.mdrHeldOn() != null ? mdr.mdrHeldOn().toString() : ""}">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="mdr-sg-date">Procedural safeguards provided date</label>
                            <input id="mdr-sg-date" class="app-field__input b3c-num" type="date" name="parentSafeguardsProvidedOn" value="${mdr.parentSafeguardsProvidedOn() != null ? mdr.parentSafeguardsProvidedOn().toString() : ""}">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="mdr-iaes-spec">IDEA 45-day IAES special circumstance</label>
                            <select id="mdr-iaes-spec" class="app-field__select" name="specialCircumstanceIaes">
                                <option value="none" selected="${mdr.specialCircumstanceIaes() == null}">None</option>
                                <option value="weapons" selected="${"weapons".equalsIgnoreCase(mdr.specialCircumstanceIaes())}">Weapons</option>
                                <option value="illegal_drugs" selected="${"illegal_drugs".equalsIgnoreCase(mdr.specialCircumstanceIaes())}">Illegal drugs / controlled substance</option>
                                <option value="serious_bodily_injury" selected="${"serious_bodily_injury".equalsIgnoreCase(mdr.specialCircumstanceIaes())}">Serious bodily injury</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="mdr-iaes-days">IAES max school days (1–45, special circumstances only)</label>
                            <input id="mdr-iaes-days" class="app-field__input b3c-num" type="number" min="1" max="45" name="iaesMaxSchoolDays" value="${mdr.iaesMaxSchoolDays() != null ? mdr.iaesMaxSchoolDays().toString() : ""}">
                        </div>
                        <div class="app-field sped-form-grid__full">
                            <label class="app-field__label" for="mdr-iaes-summary">IAES placement summary (if applicable)</label>
                            <input id="mdr-iaes-summary" class="app-field__input" type="text" name="iaesPlacementSummary" maxlength="1000" value="${mdr.iaesPlacementSummary() != null ? mdr.iaesPlacementSummary() : ""}">
                        </div>
                        <div class="app-field sped-form-grid__full">
                            <label class="app-field__label" for="mdr-rationale">Team evidence and determination rationale</label>
                            <textarea id="mdr-rationale" class="app-field__input app-field__input--multiline" name="determinationRationale" rows="3" maxlength="2000" required>${mdr.determinationRationale() != null ? mdr.determinationRationale() : ""}</textarea>
                        </div>
                    </div>

                    <div class="sped-actions-row">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "fact_check")Finalize MDR determination</button>
                    </div>
                </form>
            </section>

            @if (mdr.supportPlanId() != null)
                <section class="b3c-box" aria-labelledby="mdr-bip-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="mdr-bip-title">Linked FBA / BIP behavior supports</h2>
                        <span class="b3c-box__meta b3c-num">${behaviorPlans.size()} plan(s)</span>
                    </div>
                    @if (!behaviorPlans.isEmpty())
                        <ul class="sped-checklist">
                            @for (var bp : behaviorPlans)
                                <li>
                                    <span><strong>${SpedLabels.behaviorPlanKind(bp.planKind())}</strong> · <span data-pii-blur>${bp.hypothesizedFunction() != null ? bp.hypothesizedFunction() : "Active behavior plan"}</span></span>
                                    <span class="b3c-chip">${SpedLabels.planStatus(bp.status())}</span>
                                </li>
                            @endfor
                        </ul>
                    @endif
                    <form method="post" action="/students/${student.id()}/sped/plans/${mdr.supportPlanId()}/behavior-plans" class="sped-form-grid">
                        @template.layout.csrf()
                        <input type="hidden" name="returnToMdrId" value="${mdr.id()}">
                        <div class="app-field">
                            <label class="app-field__label" for="mbp-kind">Plan kind</label>
                            <select id="mbp-kind" class="app-field__select" name="planKind" required>
                                <option value="fba_bip">FBA &amp; BIP</option>
                                <option value="fba">FBA</option>
                                <option value="bip">BIP</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="mbp-status">Status</label>
                            <select id="mbp-status" class="app-field__select" name="status">
                                <option value="active">Active</option>
                                <option value="draft">Draft</option>
                            </select>
                        </div>
                        <div class="app-field sped-form-grid__full">
                            <label class="app-field__label" for="mbp-func">Hypothesized function</label>
                            <input id="mbp-func" class="app-field__input" type="text" name="hypothesizedFunction" maxlength="1000">
                        </div>
                        <div class="app-field sped-form-grid__full">
                            <label class="app-field__label" for="mbp-prev">Prevention and replacement strategies</label>
                            <textarea id="mbp-prev" class="app-field__input app-field__input--multiline" name="preventionStrategies" rows="2"></textarea>
                        </div>
                        <div class="sped-actions-row sped-form-grid__full">
                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "save")Save FBA / BIP</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
