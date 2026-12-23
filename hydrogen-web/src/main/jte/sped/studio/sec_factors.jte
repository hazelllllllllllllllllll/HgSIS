@import java.util.List
@import org.hydrogen.domain.enrollment.Student
@import org.hydrogen.domain.sped.SpecialProgramsModels.SpedBehaviorPlan
@import org.hydrogen.domain.sped.SpecialProgramsModels.SupportPlanSections
@import org.hydrogen.domain.sped.SupportPlan
@import org.hydrogen.domain.sped.SupportPlanService.SpecialFactorsPayload
@import org.hydrogen.web.sped.SpedLabels
@param Student student
@param SupportPlan plan
@param SupportPlanSections planSections
@param SpecialFactorsPayload specialFactors
@param List<String> supplementaryAids
@param List<SpedBehaviorPlan> behaviorPlans
@param String prevSection
@param String nextSection
@param String studioBase
@param String modeSuffix
@param String modeValue
@param String suppAidsJoined
<section class="sped-editor-panel" aria-labelledby="ed-factors-title">
    <div class="sped-editor-panel__head">
        <div>
            <h2 class="sped-editor-panel__title" id="ed-factors-title">3. IDEA Special Factors, Assessment &amp; Supplementary Aids</h2>
            <p class="sped-editor-panel__sub">34 CFR 300.324(a)(2) considerations, state assessment pathway, and supplementary aids.</p>
        </div>
    </div>
    <form method="post" action="${studioBase}/sections" data-studio-form data-studio-ajax="true">
        @template.layout.csrf()
        <input type="hidden" name="section" value="factors">
        <input type="hidden" name="mode" value="${modeValue}">
        <input type="hidden" name="factorsFormPresent" value="1">

        <div class="sped-factors-list">
            <div class="sped-factor-row" data-special-factor-row data-special-factor-label="Behavior impedes learning">
                <label class="sped-factor-row__check">
                    <input type="checkbox" name="sfBehavior" value="true" checked="${specialFactors.behavior()}">
                    <span>Behavior impedes learning of self or others</span>
                </label>
                <input class="app-field__input" type="text" name="sfBehaviorNotes" maxlength="400"
                       placeholder="Brief rationale or positive behavior supports considered…"
                       value="${specialFactors.behaviorNotes()}">
            </div>
            <div class="sped-factor-row" data-special-factor-row data-special-factor-label="Limited English proficiency">
                <label class="sped-factor-row__check">
                    <input type="checkbox" name="sfLimitedEnglish" value="true" checked="${specialFactors.limitedEnglish()}">
                    <span>Limited English proficiency (English Learner language needs)</span>
                </label>
                <input class="app-field__input" type="text" name="sfLimitedEnglishNotes" maxlength="400"
                       placeholder="Language needs as related to IEP goals (check Student Context for WIDA)…"
                       value="${specialFactors.limitedEnglishNotes()}">
            </div>
            <div class="sped-factor-row" data-special-factor-row data-special-factor-label="Blind or visual impairment">
                <label class="sped-factor-row__check">
                    <input type="checkbox" name="sfBlindVisual" value="true" checked="${specialFactors.blindVisual()}">
                    <span>Blind or visual impairment (Braille / accessible media consideration)</span>
                </label>
                <input class="app-field__input" type="text" name="sfBlindVisualNotes" maxlength="400"
                       placeholder="Braille instruction or visual media determination…"
                       value="${specialFactors.blindVisualNotes()}">
            </div>
            <div class="sped-factor-row" data-special-factor-row data-special-factor-label="Communication needs">
                <label class="sped-factor-row__check">
                    <input type="checkbox" name="sfCommunication" value="true" checked="${specialFactors.communication()}">
                    <span>Communication needs</span>
                </label>
                <input class="app-field__input" type="text" name="sfCommunicationNotes" maxlength="400"
                       placeholder="Expressive/receptive or AAC communication needs…"
                       value="${specialFactors.communicationNotes()}">
            </div>
            <div class="sped-factor-row" data-special-factor-row data-special-factor-label="Deaf or hard of hearing">
                <label class="sped-factor-row__check">
                    <input type="checkbox" name="sfDeafHardOfHearing" value="true" checked="${specialFactors.deafHardOfHearing()}">
                    <span>Deaf or hard of hearing</span>
                </label>
                <input class="app-field__input" type="text" name="sfDeafHardOfHearingNotes" maxlength="400"
                       placeholder="Direct communication and language access considerations…"
                       value="${specialFactors.deafHardOfHearingNotes()}">
            </div>
            <div class="sped-factor-row" data-special-factor-row data-special-factor-label="Assistive technology">
                <label class="sped-factor-row__check">
                    <input type="checkbox" name="sfAssistiveTech" value="true" checked="${specialFactors.assistiveTech()}">
                    <span>Assistive technology devices and services</span>
                </label>
                <input class="app-field__input" type="text" name="sfAssistiveTechNotes" maxlength="400"
                       placeholder="Devices, software, or AT evaluation required…"
                       value="${specialFactors.assistiveTechNotes()}">
            </div>
        </div>

        <div class="sped-studio-fields">
            <div class="app-field sped-studio-fields__full">
                <label class="app-field__label" for="ed-assess-path">State assessment pathway</label>
                <select id="ed-assess-path" class="app-field__select" name="stateAssessmentPathway"
                        data-iep-source="stateAssessmentPathway" data-iep-empty="Not specified">
                    <option value="">Select assessment pathway…</option>
                    <option value="standard_without_accomm" selected="${"standard_without_accomm".equals(planSections.stateAssessmentPathway())}">Standard without accommodations</option>
                    <option value="standard_with_accomm" selected="${"standard_with_accomm".equals(planSections.stateAssessmentPathway())}">Standard with accommodations</option>
                    <option value="mi_access_functional" selected="${"mi_access_functional".equals(planSections.stateAssessmentPathway())}">MI-Access Functional Independence</option>
                    <option value="mi_access_supported" selected="${"mi_access_supported".equals(planSections.stateAssessmentPathway())}">MI-Access Supported Independence</option>
                    <option value="mi_access_participation" selected="${"mi_access_participation".equals(planSections.stateAssessmentPathway())}">MI-Access Participation</option>
                    <option value="exempt_not_tested_grade" selected="${"exempt_not_tested_grade".equals(planSections.stateAssessmentPathway())}">Exempt (non-tested grade)</option>
                </select>
            </div>
            <div class="app-field sped-studio-fields__full">
                <label class="app-field__label" for="ed-supp-aids">Supplementary aids &amp; services (one per line)</label>
                <textarea id="ed-supp-aids" class="app-field__input app-field__input--multiline sped-studio-textarea"
                          name="supplementaryAidsText" rows="3"
                          placeholder="Paraprofessional check-in during transitions&#10;Visual schedule and sensory supports"
                          data-iep-source="supplementaryAids" data-iep-empty="None specified">${suppAidsJoined}</textarea>
            </div>
        </div>

        <div class="sped-editor-footer">
            <div class="sped-editor-footer__group">
                @if (prevSection != null)
                    <a class="app-button app-button--standard" href="${studioBase}?section=${prevSection}${modeSuffix}" data-studio-nav-link>‹ Prev</a>
                @endif
            </div>
            <div class="sped-editor-footer__group">
                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save section</button>
                @if (nextSection != null)
                    <a class="app-button app-button--standard" href="${studioBase}?section=${nextSection}${modeSuffix}" data-studio-nav-link>Next ›</a>
                @endif
            </div>
        </div>
    </form>
</section>

<section class="sped-editor-panel" aria-labelledby="ed-bip-title">
    <div class="sped-editor-panel__head">
        <div>
            <h2 class="sped-editor-panel__title" id="ed-bip-title">Behavior Support Plan (FBA / BIP)</h2>
            <p class="sped-editor-panel__sub">Author or revise positive behavior intervention plans directly during the IEP meeting.</p>
        </div>
    </div>
    @if (!behaviorPlans.isEmpty())
        <div class="sped-item-stack">
            @for (var bp : behaviorPlans)
                <article class="sped-item-card">
                    <div class="sped-item-card__head">
                        <div>
                            <h3 class="sped-item-card__title">${SpedLabels.behaviorPlanKind(bp.planKind())}</h3>
                            <p class="sped-item-card__meta" data-pii-blur>${bp.hypothesizedFunction() != null ? bp.hypothesizedFunction() : "Positive behavior intervention plan"}</p>
                        </div>
                        <span class="b3c-chip">${SpedLabels.humanizeFallback(bp.status())}</span>
                    </div>
                    <details class="b3c-details">
                        <summary>Edit behavior plan</summary>
                        <div class="b3c-details__body">
                            <form method="post" action="/students/${student.id()}/sped/plans/${plan.id()}/behavior-plans" class="sped-studio-fields">
                                @template.layout.csrf()
                                <input type="hidden" name="id" value="${bp.id()}">
                                <input type="hidden" name="returnTo" value="studio">
                                <input type="hidden" name="section" value="factors">
                                <input type="hidden" name="mode" value="${modeValue}">
                                <div class="app-field">
                                    <label class="app-field__label" for="bp-kind-${bp.id()}">Plan kind</label>
                                    <select id="bp-kind-${bp.id()}" class="app-field__select" name="planKind">
                                        <option value="fba_bip" selected="${"fba_bip".equalsIgnoreCase(bp.planKind())}">FBA &amp; BIP</option>
                                        <option value="fba" selected="${"fba".equalsIgnoreCase(bp.planKind())}">FBA only</option>
                                        <option value="bip" selected="${"bip".equalsIgnoreCase(bp.planKind())}">BIP only</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="bp-status-${bp.id()}">Status</label>
                                    <select id="bp-status-${bp.id()}" class="app-field__select" name="status">
                                        <option value="active" selected="${"active".equalsIgnoreCase(bp.status())}">Active</option>
                                        <option value="draft" selected="${"draft".equalsIgnoreCase(bp.status())}">Draft</option>
                                        <option value="revised" selected="${"revised".equalsIgnoreCase(bp.status())}">Revised</option>
                                    </select>
                                </div>
                                <div class="app-field sped-studio-fields__full">
                                    <label class="app-field__label" for="bp-func-${bp.id()}">Hypothesized function</label>
                                    <input id="bp-func-${bp.id()}" class="app-field__input" type="text" name="hypothesizedFunction" maxlength="1000" value="${bp.hypothesizedFunction() != null ? bp.hypothesizedFunction() : ""}">
                                </div>
                                <div class="app-field sped-studio-fields__full">
                                    <label class="app-field__label" for="bp-prev-${bp.id()}">Prevention strategies</label>
                                    <textarea id="bp-prev-${bp.id()}" class="app-field__input app-field__input--multiline" name="preventionStrategies" rows="2">${bp.preventionStrategies() != null ? bp.preventionStrategies() : ""}</textarea>
                                </div>
                                <div class="app-field sped-studio-fields__full">
                                    <label class="app-field__label" for="bp-repl-${bp.id()}">Replacement behaviors</label>
                                    <textarea id="bp-repl-${bp.id()}" class="app-field__input app-field__input--multiline" name="replacementBehaviors" rows="2">${bp.replacementBehaviors() != null ? bp.replacementBehaviors() : ""}</textarea>
                                </div>
                                <div class="sped-studio-fields__full">
                                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "save")Update behavior plan</button>
                                </div>
                            </form>
                        </div>
                    </details>
                </article>
            @endfor
        </div>
    @endif

    <details class="b3c-details" open="${behaviorPlans.isEmpty() && specialFactors.behavior()}">
        <summary>+ Add FBA / BIP behavior plan</summary>
        <div class="b3c-details__body">
            <form method="post" action="/students/${student.id()}/sped/plans/${plan.id()}/behavior-plans" class="sped-studio-fields">
                @template.layout.csrf()
                <input type="hidden" name="returnTo" value="studio">
                <input type="hidden" name="section" value="factors">
                <input type="hidden" name="mode" value="${modeValue}">
                <div class="app-field">
                    <label class="app-field__label" for="new-bp-kind">Plan kind</label>
                    <select id="new-bp-kind" class="app-field__select" name="planKind" required>
                        <option value="fba_bip">FBA &amp; BIP</option>
                        <option value="fba">FBA only</option>
                        <option value="bip">BIP only</option>
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="new-bp-status">Status</label>
                    <select id="new-bp-status" class="app-field__select" name="status">
                        <option value="active">Active</option>
                        <option value="draft">Draft</option>
                    </select>
                </div>
                <div class="app-field sped-studio-fields__full">
                    <label class="app-field__label" for="new-bp-func">Hypothesized function</label>
                    <input id="new-bp-func" class="app-field__input" type="text" name="hypothesizedFunction" maxlength="1000">
                </div>
                <div class="app-field sped-studio-fields__full">
                    <label class="app-field__label" for="new-bp-prev">Prevention strategies</label>
                    <textarea id="new-bp-prev" class="app-field__input app-field__input--multiline" name="preventionStrategies" rows="2"></textarea>
                </div>
                <div class="app-field sped-studio-fields__full">
                    <label class="app-field__label" for="new-bp-repl">Replacement behaviors</label>
                    <textarea id="new-bp-repl" class="app-field__input app-field__input--multiline" name="replacementBehaviors" rows="2"></textarea>
                </div>
                <div class="sped-studio-fields__full">
                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "add")Save behavior plan</button>
                </div>
            </form>
        </div>
    </details>
</section>
