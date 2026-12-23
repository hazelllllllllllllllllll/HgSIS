@import org.hydrogen.domain.enrollment.Student
@import org.hydrogen.domain.sped.SpecialProgramsModels.PlanTransitionPlan
@import org.hydrogen.domain.sped.SpecialProgramsModels.SupportPlanSections
@param Student student
@param SupportPlanSections planSections
@param PlanTransitionPlan transitionPlan
@param int transitionMinAge
@param Integer studentAge
@param boolean transitionRecommended
@param String prevSection
@param String nextSection
@param String studioBase
@param String modeSuffix
@param String modeValue
@param String transitionAssessJoined
@param String agencyLinkagesJoined
<section class="sped-editor-panel" aria-labelledby="ed-trans-title">
    <div class="sped-editor-panel__head">
        <div>
            <h2 class="sped-editor-panel__title" id="ed-trans-title">7. Transition &amp; Extended School Year (ESY)</h2>
            <p class="sped-editor-panel__sub">
                ESY determination, specialized transportation, and Secondary Transition
                @if (studentAge != null) (Student age ${studentAge}; statutory threshold ${transitionMinAge}+)@endif.
            </p>
        </div>
        @if (transitionRecommended)
            <span class="b3c-chip b3c-chip--warn">Transition active</span>
        @endif
    </div>
    <form method="post" action="${studioBase}/sections" data-studio-form data-studio-ajax="true">
        @template.layout.csrf()
        <input type="hidden" name="section" value="transition">
        <input type="hidden" name="mode" value="${modeValue}">
        <input type="hidden" name="transitionFormPresent" value="1">
        <input type="hidden" name="esyRequiredPresent" value="1">
        <input type="hidden" name="specializedTransportationPresent" value="1">
        <input type="hidden" name="transitionRequiredPresent" value="1">

        <div class="sped-studio-fields">
            <label class="app-check">
                <input class="app-check__input" type="checkbox" name="esyRequired" value="true"
                       checked="${planSections.esyRequired()}"
                       data-iep-source="esyRequired" data-iep-true-text="Required" data-iep-false-text="Not required">
                <span>Extended School Year (ESY) required</span>
            </label>
            <label class="app-check">
                <input class="app-check__input" type="checkbox" name="specializedTransportationRequired" value="true"
                       checked="${planSections.specializedTransportationRequired()}"
                       data-iep-source="specializedTransport" data-iep-true-text="Required" data-iep-false-text="Standard transportation">
                <span>Specialized transportation required</span>
            </label>
            <div class="app-field sped-studio-fields__full">
                <label class="app-field__label" for="ed-esy-rat">ESY determination rationale</label>
                <textarea id="ed-esy-rat" class="app-field__input app-field__input--multiline" name="esyRationale" rows="2" maxlength="1000"
                          data-iep-source="esyRationale" data-iep-empty="Not specified">${planSections.esyRationale() != null ? planSections.esyRationale() : ""}</textarea>
            </div>
            <div class="sped-studio-fields__full">
                <label class="app-check">
                    <input class="app-check__input" type="checkbox" name="transitionRequired" value="true"
                           checked="${planSections.transitionRequired() || transitionRecommended}">
                    <span>Secondary Transition Plan active (Age ${transitionMinAge}+)</span>
                </label>
            </div>
            <div class="app-field sped-studio-fields__full">
                <label class="app-field__label" for="ed-tr-edu">Postsecondary education / training goal</label>
                <textarea id="ed-tr-edu" class="app-field__input app-field__input--multiline" name="postsecondaryEducationGoal" rows="2" maxlength="1000"
                          data-iep-source="postsecondaryEducationGoal" data-iep-empty="Not on file">${transitionPlan != null && transitionPlan.postsecondaryEducationGoal() != null ? transitionPlan.postsecondaryEducationGoal() : ""}</textarea>
            </div>
            <div class="app-field sped-studio-fields__full">
                <label class="app-field__label" for="ed-tr-emp">Postsecondary employment goal</label>
                <textarea id="ed-tr-emp" class="app-field__input app-field__input--multiline" name="postsecondaryEmploymentGoal" rows="2" maxlength="1000"
                          data-iep-source="postsecondaryEmploymentGoal" data-iep-empty="Not on file">${transitionPlan != null && transitionPlan.postsecondaryEmploymentGoal() != null ? transitionPlan.postsecondaryEmploymentGoal() : ""}</textarea>
            </div>
            <div class="app-field sped-studio-fields__full">
                <label class="app-field__label" for="ed-tr-liv">Independent living goal (as appropriate)</label>
                <textarea id="ed-tr-liv" class="app-field__input app-field__input--multiline" name="independentLivingGoal" rows="2" maxlength="1000"
                          data-iep-source="independentLivingGoal" data-iep-empty="Not on file">${transitionPlan != null && transitionPlan.independentLivingGoal() != null ? transitionPlan.independentLivingGoal() : ""}</textarea>
            </div>
            <div class="app-field sped-studio-fields__full">
                <label class="app-field__label" for="ed-tr-cos">Course of study summary</label>
                <textarea id="ed-tr-cos" class="app-field__input app-field__input--multiline" name="courseOfStudySummary" rows="2" maxlength="2000"
                          data-iep-source="courseOfStudySummary" data-iep-empty="Not on file">${transitionPlan != null && transitionPlan.courseOfStudySummary() != null ? transitionPlan.courseOfStudySummary() : ""}</textarea>
            </div>
            <div class="app-field">
                <label class="app-field__label" for="ed-tr-assess">Transition assessments (one per line)</label>
                <textarea id="ed-tr-assess" class="app-field__input app-field__input--multiline" name="transitionAssessmentsText" rows="2">${transitionAssessJoined}</textarea>
            </div>
            <div class="app-field">
                <label class="app-field__label" for="ed-tr-ag">Agency linkages (one per line)</label>
                <textarea id="ed-tr-ag" class="app-field__input app-field__input--multiline" name="agencyLinkagesText" rows="2">${agencyLinkagesJoined}</textarea>
            </div>
            <label class="app-check">
                <input class="app-check__input" type="checkbox" name="agencyInviteConsentObtained" value="true"
                       checked="${transitionPlan != null && transitionPlan.agencyInviteConsentObtained()}">
                <span>Parent/student consent for agency invitation</span>
            </label>
            <label class="app-check">
                <input class="app-check__input" type="checkbox" name="transferOfRightsAge17Notified" value="true"
                       checked="${transitionPlan != null && transitionPlan.transferOfRightsAge17Notified()}">
                <span>Age 17 Transfer of Rights notice provided</span>
            </label>
            <div class="app-field">
                <label class="app-field__label" for="ed-tor-17">Transfer of Rights notified date</label>
                <input id="ed-tor-17" class="app-field__input b3c-num" type="date" name="transferOfRightsNotifiedOn"
                       value="${transitionPlan != null && transitionPlan.transferOfRightsNotifiedOn() != null ? transitionPlan.transferOfRightsNotifiedOn().toString() : (planSections.transferOfRightsNotifiedOn() != null ? planSections.transferOfRightsNotifiedOn().toString() : "")}">
            </div>
            <div class="app-field">
                <label class="app-field__label" for="ed-tor-18">Rights transferred at Age 18 date</label>
                <input id="ed-tor-18" class="app-field__input b3c-num" type="date" name="rightsTransferredAt18On"
                       value="${transitionPlan != null && transitionPlan.rightsTransferredAt18On() != null ? transitionPlan.rightsTransferredAt18On().toString() : ""}">
            </div>
            <label class="app-check sped-studio-fields__full">
                <input class="app-check__input" type="checkbox" name="courtGuardianshipOnFile" value="true"
                       checked="${transitionPlan != null && transitionPlan.courtGuardianshipOnFile()}">
                <span>Court guardianship documentation on file</span>
            </label>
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
