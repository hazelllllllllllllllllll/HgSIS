@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.sped.SpecialProgramsModels.PlanGoalBenchmark
@import org.hydrogen.domain.sped.SupportPlanService.DetailedPlanGoal
@import org.hydrogen.web.sped.SpedLabels
@param List<DetailedPlanGoal> detailedGoals
@param Map<Long, List<PlanGoalBenchmark>> goalBenchmarks
@param String prevSection
@param String nextSection
@param String studioBase
@param String modeSuffix
@param String modeValue
<section class="sped-editor-panel" aria-labelledby="ed-goals-title">
    <div class="sped-editor-panel__head">
        <div>
            <h2 class="sped-editor-panel__title" id="ed-goals-title">4. Annual Goals &amp; Short-Term Benchmarks</h2>
            <p class="sped-editor-panel__sub">Edit, deactivate, or add measurable annual goals and nested benchmarks per goal.</p>
        </div>
        <span class="b3c-chip b3c-num">${detailedGoals.size()} active</span>
    </div>

    @if (detailedGoals.isEmpty())
        <p class="tier-empty">No active annual goals on this IEP yet. Add the first goal below.</p>
    @else
        <div class="sped-item-stack">
            @for (var g : detailedGoals)
                !{final List<PlanGoalBenchmark> benches = goalBenchmarks.getOrDefault(g.id(), List.of());}
                <article class="sped-item-card">
                    <div class="sped-item-card__head">
                        <div>
                            <h3 class="sped-item-card__title">${g.domain()} · <span class="b3c-chip">${SpedLabels.goalProgressStatus(g.progressStatus())}</span></h3>
                            <p class="sped-item-card__meta" data-pii-blur>${g.goalText()}</p>
                            <p class="sped-item-card__meta">
                                Baseline: <span data-pii-blur>${g.baseline() != null ? g.baseline() : "—"}</span>
                                · Criteria: <span data-pii-blur>${g.targetCriteria() != null ? g.targetCriteria() : "—"}</span>
                                @if (g.targetDate() != null) · Target: <span class="b3c-num">${g.targetDate().toString()}</span>@endif
                            </p>
                        </div>
                        <div class="sped-item-card__actions">
                            <form method="post" action="${studioBase}/goals/${g.id()}/deactivate" class="sped-inline-form" data-studio-ajax="true">
                                @template.layout.csrf()
                                <input type="hidden" name="mode" value="${modeValue}">
                                <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "delete")Remove</button>
                            </form>
                        </div>
                    </div>

                    <details class="b3c-details">
                        <summary>Edit annual goal</summary>
                        <div class="b3c-details__body">
                            <form method="post" action="${studioBase}/goals/${g.id()}/update" class="sped-studio-fields" data-studio-form data-studio-ajax="true">
                                @template.layout.csrf()
                                <input type="hidden" name="mode" value="${modeValue}">
                                <div class="app-field">
                                    <label class="app-field__label" for="g-dom-${g.id()}">Domain</label>
                                    <input id="g-dom-${g.id()}" class="app-field__input" type="text" name="domain" maxlength="80" value="${g.domain()}" required>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="g-status-${g.id()}">Progress status</label>
                                    <select id="g-status-${g.id()}" class="app-field__select" name="progressStatus">
                                        <option value="in_progress" selected="${"in_progress".equalsIgnoreCase(g.progressStatus())}">In progress</option>
                                        <option value="on_track" selected="${"on_track".equalsIgnoreCase(g.progressStatus())}">On track</option>
                                        <option value="emerging" selected="${"emerging".equalsIgnoreCase(g.progressStatus())}">Emerging</option>
                                        <option value="mastered" selected="${"mastered".equalsIgnoreCase(g.progressStatus())}">Mastered</option>
                                        <option value="regression" selected="${"regression".equalsIgnoreCase(g.progressStatus())}">Regression</option>
                                        <option value="not_started" selected="${"not_started".equalsIgnoreCase(g.progressStatus())}">Not started</option>
                                    </select>
                                </div>
                                <div class="app-field sped-studio-fields__full">
                                    <label class="app-field__label" for="g-text-${g.id()}">Measurable annual goal statement</label>
                                    <textarea id="g-text-${g.id()}" class="app-field__input app-field__input--multiline" name="goalText" rows="3" maxlength="2000" required>${g.goalText()}</textarea>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="g-base-${g.id()}">Baseline</label>
                                    <input id="g-base-${g.id()}" class="app-field__input" type="text" name="baseline" maxlength="1000" value="${g.baseline() != null ? g.baseline() : ""}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="g-crit-${g.id()}">Target criteria</label>
                                    <input id="g-crit-${g.id()}" class="app-field__input" type="text" name="targetCriteria" maxlength="1000" value="${g.targetCriteria() != null ? g.targetCriteria() : ""}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="g-eval-${g.id()}">Evaluation method</label>
                                    <input id="g-eval-${g.id()}" class="app-field__input" type="text" name="evaluationMethod" maxlength="300" value="${g.evaluationMethod() != null ? g.evaluationMethod() : ""}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="g-sched-${g.id()}">Progress schedule</label>
                                    <select id="g-sched-${g.id()}" class="app-field__select" name="progressReportingSchedule">
                                        <option value="each_grading_period" selected="${"each_grading_period".equalsIgnoreCase(g.progressReportingSchedule())}">Each grading period</option>
                                        <option value="quarterly" selected="${"quarterly".equalsIgnoreCase(g.progressReportingSchedule())}">Quarterly</option>
                                        <option value="trimester" selected="${"trimester".equalsIgnoreCase(g.progressReportingSchedule())}">Trimester</option>
                                        <option value="semester" selected="${"semester".equalsIgnoreCase(g.progressReportingSchedule())}">Semester</option>
                                        <option value="monthly" selected="${"monthly".equalsIgnoreCase(g.progressReportingSchedule())}">Monthly</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="g-date-${g.id()}">Target date</label>
                                    <input id="g-date-${g.id()}" class="app-field__input b3c-num" type="date" name="targetDate" value="${g.targetDate() != null ? g.targetDate().toString() : ""}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="g-role-${g.id()}">Responsible role</label>
                                    <input id="g-role-${g.id()}" class="app-field__input" type="text" name="responsibleRole" maxlength="100" value="${g.responsibleRole() != null ? g.responsibleRole() : ""}">
                                </div>
                                <div class="sped-studio-fields__full">
                                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save goal</button>
                                </div>
                            </form>
                        </div>
                    </details>

                    <div class="sped-bench-list">
                        <p class="tier-label">Short-term benchmarks (${benches.size()})</p>
                        @for (var b : benches)
                            <div class="sped-bench-row">
                                <div class="sped-bench-row__head">
                                    <span><strong class="b3c-num">#${b.sequenceNumber()}</strong> <span data-pii-blur>${b.benchmarkText()}</span></span>
                                    <div class="sped-item-card__actions">
                                        <span class="b3c-chip">${SpedLabels.benchmarkStatus(b.status())}</span>
                                        <form method="post" action="${studioBase}/goals/${g.id()}/benchmarks/${b.id()}/delete" class="sped-inline-form" data-studio-ajax="true">
                                            @template.layout.csrf()
                                            <input type="hidden" name="mode" value="${modeValue}">
                                            <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "delete")Remove</button>
                                        </form>
                                    </div>
                                </div>
                                <details class="b3c-details">
                                    <summary>Edit benchmark #${b.sequenceNumber()}</summary>
                                    <div class="b3c-details__body">
                                        <form method="post" action="${studioBase}/goals/${g.id()}/benchmarks/${b.id()}/update" class="sped-studio-fields" data-studio-form data-studio-ajax="true">
                                            @template.layout.csrf()
                                            <input type="hidden" name="mode" value="${modeValue}">
                                            <div class="app-field">
                                                <label class="app-field__label" for="b-seq-${b.id()}">Sequence #</label>
                                                <input id="b-seq-${b.id()}" class="app-field__input b3c-num" type="number" min="1" name="sequenceNumber" value="${b.sequenceNumber()}" required>
                                            </div>
                                            <div class="app-field">
                                                <label class="app-field__label" for="b-st-${b.id()}">Status</label>
                                                <select id="b-st-${b.id()}" class="app-field__select" name="status">
                                                    <option value="not_started" selected="${"not_started".equalsIgnoreCase(b.status())}">Not started</option>
                                                    <option value="in_progress" selected="${"in_progress".equalsIgnoreCase(b.status())}">In progress</option>
                                                    <option value="met" selected="${"met".equalsIgnoreCase(b.status())}">Met</option>
                                                    <option value="discontinued" selected="${"discontinued".equalsIgnoreCase(b.status())}">Discontinued</option>
                                                </select>
                                            </div>
                                            <div class="app-field sped-studio-fields__full">
                                                <label class="app-field__label" for="b-txt-${b.id()}">Benchmark objective</label>
                                                <textarea id="b-txt-${b.id()}" class="app-field__input app-field__input--multiline" name="benchmarkText" rows="2" maxlength="1000" required>${b.benchmarkText()}</textarea>
                                            </div>
                                            <div class="app-field">
                                                <label class="app-field__label" for="b-crit-${b.id()}">Target criteria</label>
                                                <input id="b-crit-${b.id()}" class="app-field__input" type="text" name="targetCriteria" maxlength="500" value="${b.targetCriteria() != null ? b.targetCriteria() : ""}">
                                            </div>
                                            <div class="app-field">
                                                <label class="app-field__label" for="b-dt-${b.id()}">Target date</label>
                                                <input id="b-dt-${b.id()}" class="app-field__input b3c-num" type="date" name="targetDate" value="${b.targetDate() != null ? b.targetDate().toString() : ""}">
                                            </div>
                                            <div class="sped-studio-fields__full">
                                                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "save")Save benchmark</button>
                                            </div>
                                        </form>
                                    </div>
                                </details>
                            </div>
                        @endfor

                        <details class="b3c-details">
                            <summary>+ Add benchmark to this goal</summary>
                            <div class="b3c-details__body">
                                <form method="post" action="${studioBase}/goals/${g.id()}/benchmarks/add" class="sped-studio-fields" data-studio-form data-studio-ajax="true">
                                    @template.layout.csrf()
                                    <input type="hidden" name="mode" value="${modeValue}">
                                    <div class="app-field">
                                        <label class="app-field__label" for="nb-seq-${g.id()}">Sequence #</label>
                                        <input id="nb-seq-${g.id()}" class="app-field__input b3c-num" type="number" min="1" name="sequenceNumber" value="${benches.size() + 1}" required>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="nb-dt-${g.id()}">Target date</label>
                                        <input id="nb-dt-${g.id()}" class="app-field__input b3c-num" type="date" name="targetDate">
                                    </div>
                                    <div class="app-field sped-studio-fields__full">
                                        <label class="app-field__label" for="nb-txt-${g.id()}">Benchmark objective</label>
                                        <textarea id="nb-txt-${g.id()}" class="app-field__input app-field__input--multiline" name="benchmarkText" rows="2" maxlength="1000" required></textarea>
                                    </div>
                                    <div class="app-field sped-studio-fields__full">
                                        <label class="app-field__label" for="nb-crit-${g.id()}">Target criteria</label>
                                        <input id="nb-crit-${g.id()}" class="app-field__input" type="text" name="targetCriteria" maxlength="500">
                                    </div>
                                    <div class="sped-studio-fields__full">
                                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "add")Add benchmark</button>
                                    </div>
                                </form>
                            </div>
                        </details>
                    </div>
                </article>
            @endfor
        </div>
    @endif

    <details class="b3c-details" open="${detailedGoals.isEmpty()}">
        <summary>+ Add annual goal</summary>
        <div class="b3c-details__body">
            <form method="post" action="${studioBase}/goals/add" class="sped-studio-fields" data-studio-form data-studio-ajax="true">
                @template.layout.csrf()
                <input type="hidden" name="mode" value="${modeValue}">
                <div class="app-field">
                    <label class="app-field__label" for="ng-dom">Domain</label>
                    <input id="ng-dom" class="app-field__input" type="text" name="domain" maxlength="80" placeholder="Reading Comprehension, Math, Written Expression…" required>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ng-status">Initial status</label>
                    <select id="ng-status" class="app-field__select" name="progressStatus">
                        <option value="on_track">On track</option>
                        <option value="in_progress">In progress</option>
                        <option value="emerging">Emerging</option>
                        <option value="not_started">Not started</option>
                    </select>
                </div>
                <div class="app-field sped-studio-fields__full">
                    <label class="app-field__label" for="ng-text">Measurable annual goal statement</label>
                    <textarea id="ng-text" class="app-field__input app-field__input--multiline" name="goalText" rows="3" maxlength="2000" required></textarea>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ng-base">Baseline</label>
                    <input id="ng-base" class="app-field__input" type="text" name="baseline" maxlength="1000">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ng-crit">Target criteria</label>
                    <input id="ng-crit" class="app-field__input" type="text" name="targetCriteria" maxlength="1000">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ng-eval">Evaluation method</label>
                    <input id="ng-eval" class="app-field__input" type="text" name="evaluationMethod" maxlength="300" placeholder="Curriculum-based probes, work samples…">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ng-sched">Progress reporting schedule</label>
                    <select id="ng-sched" class="app-field__select" name="progressReportingSchedule">
                        <option value="each_grading_period">Each grading period</option>
                        <option value="quarterly">Quarterly</option>
                        <option value="trimester">Trimester</option>
                        <option value="semester">Semester</option>
                        <option value="monthly">Monthly</option>
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ng-date">Target date</label>
                    <input id="ng-date" class="app-field__input b3c-num" type="date" name="targetDate">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ng-role">Responsible role</label>
                    <input id="ng-role" class="app-field__input" type="text" name="responsibleRole" maxlength="100" placeholder="Special Education Teacher">
                </div>
                <div class="sped-studio-fields__full">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Add annual goal</button>
                </div>
            </form>
        </div>
    </details>

    <div class="sped-editor-footer">
        <div class="sped-editor-footer__group">
            @if (prevSection != null)
                <a class="app-button app-button--standard" href="${studioBase}?section=${prevSection}${modeSuffix}" data-studio-nav-link>‹ Prev</a>
            @endif
        </div>
        <div class="sped-editor-footer__group">
            @if (nextSection != null)
                <a class="app-button app-button--standard" href="${studioBase}?section=${nextSection}${modeSuffix}" data-studio-nav-link>Next ›</a>
            @endif
        </div>
    </div>
</section>
