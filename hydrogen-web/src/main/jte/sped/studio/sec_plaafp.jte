@import org.hydrogen.domain.enrollment.Student
@import org.hydrogen.domain.sped.SpecialProgramsModels.SupportPlanSections
@param Student student
@param SupportPlanSections planSections
@param String prevSection
@param String nextSection
@param String studioBase
@param String modeSuffix
@param String modeValue
<section class="sped-editor-panel" aria-labelledby="ed-plaafp-title">
    <div class="sped-editor-panel__head">
        <div>
            <h2 class="sped-editor-panel__title" id="ed-plaafp-title">2. Present Levels (PLAAFP) &amp; Parent Input</h2>
            <p class="sped-editor-panel__sub">Document academic achievement, functional performance, strengths, and family input live during the meeting.</p>
        </div>
    </div>
    <form method="post" action="${studioBase}/sections" data-studio-form data-studio-ajax="true">
        @template.layout.csrf()
        <input type="hidden" name="section" value="plaafp">
        <input type="hidden" name="mode" value="${modeValue}">
        <input type="hidden" name="plaafpFormPresent" value="1">
        <div class="sped-studio-fields">
            <div class="app-field sped-studio-fields__full">
                <label class="app-field__label" for="ed-plaafp-acad">Academic Present Levels</label>
                <textarea id="ed-plaafp-acad" class="app-field__input app-field__input--multiline sped-studio-textarea sped-studio-textarea--tall"
                          name="plaafpAcademic" rows="5"
                          data-iep-source="plaafpAcademic" data-iep-empty="Not on file">${planSections.plaafpAcademic() != null ? planSections.plaafpAcademic() : ""}</textarea>
            </div>
            <div class="app-field sped-studio-fields__full">
                <label class="app-field__label" for="ed-plaafp-func">Functional Performance &amp; Classroom Impact</label>
                <textarea id="ed-plaafp-func" class="app-field__input app-field__input--multiline sped-studio-textarea"
                          name="plaafpFunctional" rows="4"
                          data-iep-source="plaafpFunctional" data-iep-empty="Not on file">${planSections.plaafpFunctional() != null ? planSections.plaafpFunctional() : ""}</textarea>
            </div>
            <div class="app-field sped-studio-fields__full">
                <label class="app-field__label" for="ed-plaafp-strengths">Student Strengths &amp; Interests</label>
                <textarea id="ed-plaafp-strengths" class="app-field__input app-field__input--multiline sped-studio-textarea"
                          name="plaafpStudentStrengths" rows="3" maxlength="2000"
                          data-iep-source="plaafpStudentStrengths" data-iep-empty="Not on file">${planSections.plaafpStudentStrengths() != null ? planSections.plaafpStudentStrengths() : ""}</textarea>
            </div>
            <div class="app-field sped-studio-fields__full">
                <label class="app-field__label" for="ed-plaafp-parent">Parent / Guardian Concerns &amp; Input</label>
                <textarea id="ed-plaafp-parent" class="app-field__input app-field__input--multiline sped-studio-textarea"
                          name="plaafpParentInput" rows="3" maxlength="2000"
                          data-iep-source="plaafpParentInput" data-iep-empty="Not on file">${planSections.plaafpParentInput() != null ? planSections.plaafpParentInput() : ""}</textarea>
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
