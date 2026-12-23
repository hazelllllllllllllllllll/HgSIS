@import java.util.List
@import org.hydrogen.domain.sped.SpecialProgramsModels.SupportPlanSections
@import org.hydrogen.domain.sped.StudentSpedWorkspace
@import org.hydrogen.domain.sped.SupportPlan
@import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.DisabilityCategorySpec
@import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.LreSettingSpec
@import org.hydrogen.web.sped.SpedLabels
@param StudentSpedWorkspace workspace
@param SupportPlan plan
@param SupportPlanSections planSections
@param List<String> majorLifeActivities
@param List<DisabilityCategorySpec> disabilityCategories
@param List<LreSettingSpec> lreSettings
@param String nextSection
@param String studioBase
@param String modeSuffix
@param String modeValue
@if (plan.isIep())
    <section class="sped-editor-panel" aria-labelledby="ed-elig-title">
        <div class="sped-editor-panel__head">
            <div>
                <h2 class="sped-editor-panel__title" id="ed-elig-title">1. Profile, Dates &amp; Eligibility</h2>
                <p class="sped-editor-panel__sub">Statutory review dates, case manager, disability category, and LRE placement.</p>
            </div>
        </div>
        <form method="post" action="${studioBase}/sections" data-studio-form data-studio-ajax="true">
            @template.layout.csrf()
            <input type="hidden" name="section" value="eligibility">
            <input type="hidden" name="mode" value="${modeValue}">
            <input type="hidden" name="metadataFormPresent" value="1">
            <input type="hidden" name="eligibilityFormPresent" value="1">

            <div class="sped-studio-fields">
                <div class="app-field">
                    <label class="app-field__label" for="ed-effective-on">Effective date</label>
                    <input id="ed-effective-on" class="app-field__input b3c-num" type="date" name="effectiveOn"
                           value="${plan.effectiveOn() != null ? plan.effectiveOn().toString() : ""}"
                           data-iep-source="effectiveOn">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ed-annual-due">Annual review due</label>
                    <input id="ed-annual-due" class="app-field__input b3c-num" type="date" name="annualReviewDueOn"
                           value="${plan.annualReviewDueOn() != null ? plan.annualReviewDueOn().toString() : ""}"
                           data-iep-source="annualReviewDueOn">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ed-reeval-due">3-year re-evaluation due</label>
                    <input id="ed-reeval-due" class="app-field__input b3c-num" type="date" name="reevalDueOn"
                           value="${plan.reevalDueOn() != null ? plan.reevalDueOn().toString() : ""}"
                           data-iep-source="reevalDueOn">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ed-meeting-held">IEP meeting date</label>
                    <input id="ed-meeting-held" class="app-field__input b3c-num" type="date" name="meetingHeldOn"
                           value="${planSections.meetingHeldOn() != null ? planSections.meetingHeldOn().toString() : ""}"
                           data-iep-source="meetingHeldOn">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ed-initial-iep">Initial IEP date</label>
                    <input id="ed-initial-iep" class="app-field__input b3c-num" type="date" name="initialIepDate"
                           value="${planSections.initialIepDate() != null ? planSections.initialIepDate().toString() : ""}">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ed-case-mgr">Case manager</label>
                    <select id="ed-case-mgr" class="app-field__select" name="caseManagerUserId" data-iep-source="caseManagerName" data-iep-empty="Unassigned">
                        <option value="">Unassigned</option>
                        @for (var staff : workspace.staffOptions())
                            <option value="${staff.userId()}" selected="${plan.caseManagerUserId() != null && plan.caseManagerUserId().longValue() == staff.userId()}">${staff.displayName()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field sped-studio-fields__full">
                    <label class="app-field__label" for="ed-primary-dis">Primary disability category</label>
                    <select id="ed-primary-dis" class="app-field__select" name="primaryDisabilityCode" data-iep-source="primaryDisability" data-iep-empty="Not specified">
                        <option value="">Select primary disability…</option>
                        @for (var cat : disabilityCategories)
                            <option value="${cat.code()}" selected="${cat.code().equalsIgnoreCase(planSections.primaryDisabilityCode())}">${cat.code()} — ${cat.label()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field sped-studio-fields__full">
                    <span class="app-field__label">Secondary disabilities</span>
                    <div class="sped-studio-checkgrid">
                        @for (var cat : disabilityCategories)
                            !{final boolean secChecked = planSections.secondaryDisabilityCodes().stream().anyMatch(c -> c.equalsIgnoreCase(cat.code()));}
                            <label class="sped-studio-checkcard">
                                <input type="checkbox" name="secondaryDisabilityCodes" value="${cat.code()}"
                                       checked="${secChecked}"
                                       data-iep-group="secondaryDisabilities"
                                       data-iep-label="${cat.code()} — ${cat.label()}">
                                <span>${cat.code()} · ${cat.label()}</span>
                            </label>
                        @endfor
                    </div>
                </div>
                <div class="app-field sped-studio-fields__full">
                    <label class="app-field__label" for="ed-lre-code">Least Restrictive Environment (LRE)</label>
                    <select id="ed-lre-code" class="app-field__select" name="lreCode" data-iep-source="lreSetting" data-iep-empty="Not specified">
                        <option value="">Select LRE setting…</option>
                        @for (var lre : lreSettings)
                            <option value="${lre.code()}" selected="${lre.code().equalsIgnoreCase(planSections.lreCode())}">${lre.label()} (${lre.code()})</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ed-lre-pct">Time in general education (%)</label>
                    <input id="ed-lre-pct" class="app-field__input b3c-num" type="number" step="0.01" min="0" max="100"
                           name="lreGenEdPct"
                           value="${planSections.lreGenEdPct() != null ? planSections.lreGenEdPct().toPlainString() : ""}"
                           data-iep-source="lreGenEdPct" data-iep-suffix="%" data-iep-empty="—">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ed-prog-code">Primary program / service code</label>
                    <input id="ed-prog-code" class="app-field__input" type="text" maxlength="20"
                           name="primaryProgramServiceCode"
                           value="${planSections.primaryProgramServiceCode() != null ? planSections.primaryProgramServiceCode() : ""}">
                </div>
            </div>

            <div class="sped-editor-footer">
                <span class="sped-studio-meta">Changes sync to the live IEP sheet on the right.</span>
                <div class="sped-editor-footer__group">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save section</button>
                    @if (nextSection != null)
                        <a class="app-button app-button--standard" href="${studioBase}?section=${nextSection}${modeSuffix}" data-studio-nav-link>Next ›</a>
                    @endif
                </div>
            </div>
        </form>
    </section>
@else
    <section class="sped-editor-panel" aria-labelledby="ed-504-dates-title">
        <div class="sped-editor-panel__head">
            <div>
                <h2 class="sped-editor-panel__title" id="ed-504-dates-title">1. Plan Dates &amp; Case Manager</h2>
                <p class="sped-editor-panel__sub">Effective dates, review cycle, and Section 504 coordinator.</p>
            </div>
        </div>
        <form method="post" action="${studioBase}/metadata" data-studio-form data-studio-ajax="true">
            @template.layout.csrf()
            <input type="hidden" name="section" value="eligibility">
            <input type="hidden" name="mode" value="${modeValue}">
            <div class="sped-studio-fields">
                <div class="app-field">
                    <label class="app-field__label" for="ed-504-eff">Effective date</label>
                    <input id="ed-504-eff" class="app-field__input b3c-num" type="date" name="effectiveOn"
                           value="${plan.effectiveOn() != null ? plan.effectiveOn().toString() : ""}"
                           data-iep-source="effectiveOn">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ed-504-ann">Annual review due</label>
                    <input id="ed-504-ann" class="app-field__input b3c-num" type="date" name="annualReviewDueOn"
                           value="${plan.annualReviewDueOn() != null ? plan.annualReviewDueOn().toString() : ""}"
                           data-iep-source="annualReviewDueOn">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ed-504-reeval">Re-evaluation due</label>
                    <input id="ed-504-reeval" class="app-field__input b3c-num" type="date" name="reevalDueOn"
                           value="${plan.reevalDueOn() != null ? plan.reevalDueOn().toString() : ""}"
                           data-iep-source="reevalDueOn">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ed-504-cm">Section 504 coordinator</label>
                    <select id="ed-504-cm" class="app-field__select" name="caseManagerUserId" data-iep-source="caseManagerName" data-iep-empty="Unassigned">
                        <option value="">Unassigned</option>
                        @for (var staff : workspace.staffOptions())
                            <option value="${staff.userId()}" selected="${plan.caseManagerUserId() != null && plan.caseManagerUserId().longValue() == staff.userId()}">${staff.displayName()}</option>
                        @endfor
                    </select>
                </div>
            </div>
            <div class="sped-editor-footer">
                <span></span>
                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save dates</button>
            </div>
        </form>
    </section>

    <section class="sped-editor-panel" aria-labelledby="ed-504-mla-title">
        <div class="sped-editor-panel__head">
            <div>
                <h2 class="sped-editor-panel__title" id="ed-504-mla-title">Substantially Limited Major Life Activities (34 CFR 104.3(j))</h2>
                <p class="sped-editor-panel__sub">Select all major life activities substantially limited by the qualifying impairment.</p>
            </div>
        </div>
        <form method="post" action="${studioBase}/major-life-activities" data-studio-form data-studio-ajax="true">
            @template.layout.csrf()
            <input type="hidden" name="section" value="eligibility">
            <input type="hidden" name="mode" value="${modeValue}">
            <div class="sped-studio-checkgrid">
                @for (var mla : SpedLabels.majorLifeActivityOptions())
                    !{final boolean mlaChecked = majorLifeActivities.stream().anyMatch(x -> x.equalsIgnoreCase(mla));}
                    <label class="sped-studio-checkcard">
                        <input type="checkbox" name="majorLifeActivities" value="${mla}"
                               checked="${mlaChecked}"
                               data-iep-group="majorLifeActivities"
                               data-iep-label="${mla}">
                        <span>${mla}</span>
                    </label>
                @endfor
            </div>
            <div class="app-field">
                <label class="app-field__label" for="ed-504-custom-mla">Additional major life activity (optional, comma-separated)</label>
                <input id="ed-504-custom-mla" class="app-field__input" type="text" name="customMajorLifeActivity" maxlength="200" placeholder="Example: Sleeping, Endocrine function">
            </div>
            <div class="sped-editor-footer">
                <span></span>
                <div class="sped-editor-footer__group">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save activities</button>
                    @if (nextSection != null)
                        <a class="app-button app-button--standard" href="${studioBase}?section=${nextSection}${modeSuffix}" data-studio-nav-link>Next ›</a>
                    @endif
                </div>
            </div>
        </form>
    </section>
@endif
