@import org.hydrogen.domain.grading.gradebook.GradebookCalculator
@import org.hydrogen.domain.grading.gradebook.GradebookModels.SectionGradebookView
@import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.LatePenaltyPolicy
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param SectionGradebookView view
@param LatePenaltyPolicy policy
@param String workedExample
@param boolean canEdit
@param String notice
@param String error
!{var sec = view.section();}
!{var period = view.selectedPeriod();}
!{var periodQuery = period != null ? "?gradingPeriodId=" + period.id() : "";}
!{var periodIdParam = period != null ? Long.toString(period.id()) : "";}
@template.layout.b3c_shell(
    pageTitle = "Late Penalty Policy · " + sec.courseCode() + " §" + sec.sectionNumber(),
    districtName = districtName,
    schoolName = sec.teachingBuildingName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Gradebook",
    heading = "Late penalty policy",
    stepper = @`
        <span class="b3c-list-meta">
            <b>${sec.courseCode()}</b> §${sec.sectionNumber()}
            @if (sec.periodCode() != null) · Period <b class="b3c-num">${sec.periodCode()}</b>@endif
        </span>
    `,
    headerActions = @`
        <a class="app-button app-button--standard" href="/gradebook/sections/${sec.sectionId()}${periodQuery}">
            @template.layout.icon(name = "arrow_back")Back to gradebook
        </a>
    `,
    extraCss = "/css/students.css,/css/gradebook.css,/css/gradebook_seating.css",
    main = @`
        <div class="gbs-page">
            @if (error != null)
                <div class="gbs-banner gbs-banner--danger" role="alert">
                    <div class="gbs-banner__body">
                        @template.layout.icon(name = "error")
                        <div>
                            <p class="gbs-banner__title">Unable to save late penalty policy</p>
                            <p class="gbs-banner__text">${error}</p>
                        </div>
                    </div>
                </div>
            @elseif (notice != null)
                <div class="gbs-banner gbs-banner--ok" role="status">
                    <div class="gbs-banner__body">
                        @template.layout.icon(name = "check_circle")
                        <div>
                            <p class="gbs-banner__title">${notice}</p>
                        </div>
                    </div>
                </div>
            @endif

            <section class="b3c-box" aria-labelledby="gbs-late-policy-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="gbs-late-policy-title">
                        @template.layout.icon(name = "rule")Section late-work rules
                    </h2>
                    @if (policy.enabled())
                        <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check_circle")Enabled</span>
                    @else
                        <span class="b3c-chip">Off</span>
                    @endif
                </div>

                <form method="post" action="/gradebook/sections/${sec.sectionId()}/late-policy" class="gbs-form-grid">
                    @template.layout.csrf()
                    <input type="hidden" name="gradingPeriodId" value="${periodIdParam}">

                    <div class="app-check gbs-form-grid__full">
                        <input id="gbs-lp-enabled" class="app-check__input" type="checkbox" name="enabled" value="true" checked="${policy.enabled()}" disabled="${!canEdit}">
                        <label for="gbs-lp-enabled">Enable late-submission penalty rule for this section</label>
                    </div>

                    <div class="app-field">
                        <label for="gbs-lp-per-day">Deduction per late day (%)</label>
                        <input id="gbs-lp-per-day" name="penaltyPctPerDay" type="number" step="0.01" min="0" max="100"
                               class="app-field__input b3c-num"
                               value="${GradebookCalculator.formatCompact(policy.penaltyPctPerDay())}"
                               required disabled="${!canEdit}">
                        <p class="gbs-field-hint">Percentage of points possible deducted for each late day after the grace period.</p>
                    </div>

                    <div class="app-field">
                        <label for="gbs-lp-max">Maximum penalty cap (%)</label>
                        <input id="gbs-lp-max" name="maxPenaltyPct" type="number" step="0.01" min="0" max="100"
                               class="app-field__input b3c-num"
                               value="${GradebookCalculator.formatCompact(policy.maxPenaltyPct())}"
                               required disabled="${!canEdit}">
                        <p class="gbs-field-hint">Total late deduction will never exceed this percentage cap.</p>
                    </div>

                    <div class="app-field">
                        <label for="gbs-lp-grace">Grace period (days)</label>
                        <input id="gbs-lp-grace" name="graceDays" type="number" step="1" min="0" max="30"
                               class="app-field__input b3c-num"
                               value="${policy.graceDays()}"
                               required disabled="${!canEdit}">
                        <p class="gbs-field-hint">Number of days past the due date before penalties begin.</p>
                    </div>

                    <div class="app-field">
                        <label for="gbs-lp-floor">Minimum floor for missing work (%, optional)</label>
                        <input id="gbs-lp-floor" name="missingFloorPct" type="number" step="0.01" min="0" max="100"
                               class="app-field__input b3c-num"
                               value="${policy.missingFloorPct() != null ? GradebookCalculator.formatCompact(policy.missingFloorPct()) : ""}"
                               placeholder="No floor" disabled="${!canEdit}">
                        <p class="gbs-field-hint">Optional reference floor percentage for school grading policies.</p>
                    </div>

                    <div class="gbs-example-box gbs-form-grid__full">
                        @template.layout.icon(name = "schedule")
                        <span>${workedExample}</span>
                    </div>

                    <div class="gbs-form-actions">
                        <a class="app-button app-button--standard" href="/gradebook/sections/${sec.sectionId()}${periodQuery}">Cancel</a>
                        @if (canEdit)
                            <button type="submit" class="app-button app-button--main">
                                @template.layout.icon(name = "save")Save late penalty policy
                            </button>
                        @endif
                    </div>
                </form>
            </section>
        </div>
    `
)
