@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.assessments.AssessmentModels.AssessmentFamily
@import org.hydrogen.domain.assessments.AssessmentModels.AssessmentScoreRow
@import org.hydrogen.domain.assessments.AssessmentModels.ProficiencyLevel
@import org.hydrogen.domain.assessments.AssessmentModels.StudentAssessmentProfile
@import org.hydrogen.web.assessments.AssessmentsController
@import org.hydrogen.web.students.StudentFrame
@param StudentFrame frame
@param StudentAssessmentProfile profile
@param AssessmentFamily[] families
@param ProficiencyLevel[] proficiencyLevels
@param String error = null
@param String todayDate = ""
!{
    int totalScores = profile.scores() != null ? profile.scores().size() : 0;
    int familyCount = profile.scoresByFamily() != null ? profile.scoresByFamily().size() : 0;
    Long firstOpenRbg3AssessmentId = null;
    if (profile.scores() != null) {
        for (AssessmentScoreRow sc : profile.scores()) {
            if (sc.rbg3Flagged() && sc.linkedIripPlanId() == null) {
                firstOpenRbg3AssessmentId = sc.id();
                break;
            }
        }
    }
    final Long openRbg3Id = firstOpenRbg3AssessmentId;
}
@template.students.frame(
    frame = frame,
    extraCss = "/css/students.css,/css/academics.css",
    main = @`
    <div class="ac-page">
        @if (error != null && !error.isBlank())
            <div class="ac-banner ac-banner--danger" role="alert">
                <div class="ac-banner__body">
                    @template.layout.icon(name = "error")
                    <span>${error}</span>
                </div>
            </div>
        @endif

        @if (profile.hasOpenRbg3Alert())
            <div class="ac-banner ac-banner--warn" role="alert">
                <div class="ac-banner__body">
                    @template.layout.icon(name = "warning")
                    <div>
                        <p class="ac-banner__title">Read by Grade Three (RBG3) Alert Active</p>
                        <p class="ac-banner__text">This student has a flagged K–3 reading assessment under MCL 380.1280f without an active Individual Reading Improvement Plan (IRIP).</p>
                    </div>
                </div>
                @if (profile.canManage() && openRbg3Id != null)
                    <form method="post" action="/assessments/${openRbg3Id}/create-irip">
                        @template.layout.csrf()
                        <input type="hidden" name="returnStudentId" value="${profile.studentId()}">
                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "library_add")Create IRIP Plan</button>
                    </form>
                @endif
            </div>
        @elseif (profile.hasActiveIrip())
            <div class="ac-banner ac-banner--info">
                <div class="ac-banner__body">
                    @template.layout.icon(name = "check_circle")
                    <div>
                        <p class="ac-banner__title">Active Reading IRIP on File</p>
                        <p class="ac-banner__text">An Individual Reading Improvement Plan is currently active in MTSS for this student.</p>
                    </div>
                </div>
                <a class="app-button app-button--standard" href="/counseling/interventions">@template.layout.icon(name = "open_in_new")Open MTSS Plans</a>
            </div>
        @endif

        <section class="b3c-box" aria-labelledby="student-family-cards-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="student-family-cards-title">@template.layout.icon(name = "insights")Assessment Family Summary</h2>
                <span class="b3c-box__meta b3c-num">${totalScores} longitudinal ${totalScores == 1 ? "score" : "scores"} across ${familyCount} ${familyCount == 1 ? "family" : "families"}</span>
            </div>
            @if (profile.scoresByFamily() == null || profile.scoresByFamily().isEmpty())
                <p class="b3c-note">No state or benchmark assessments have been recorded for this student yet.</p>
            @else
                <dl class="b3c-figures" aria-label="Latest assessment score by family">
                    @for (Map.Entry<String, List<AssessmentScoreRow>> entry : profile.scoresByFamily().entrySet())
                        !{List<AssessmentScoreRow> famScores = entry.getValue();
                          AssessmentScoreRow latest = famScores != null && !famScores.isEmpty() ? famScores.getFirst() : null;
                          String tileClass = latest == null ? "ac-fig--neutral"
                                  : ("advanced".equalsIgnoreCase(latest.proficiencyLevel()) ? "ac-fig--ok"
                                  : ("proficient".equalsIgnoreCase(latest.proficiencyLevel()) ? "ac-fig--accent"
                                  : ("partially_proficient".equalsIgnoreCase(latest.proficiencyLevel()) ? "ac-fig--warn"
                                  : "ac-fig--danger")));}
                        @if (latest != null)
                            <div class="${tileClass}">
                                <dt>${latest.familyLabel()}</dt>
                                <dd class="b3c-num">
                                    ${AssessmentsController.formatScore(latest.scaleScore())}
                                    <small>${latest.proficiencyLabel()} · ${latest.subjectArea()} · ${famScores.size()} ${famScores.size() == 1 ? "result" : "results"}</small>
                                </dd>
                            </div>
                        @endif
                    @endfor
                </dl>
            @endif
        </section>

        <section class="b3c-box b3c-box--flush" aria-labelledby="student-scores-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="student-scores-title">@template.layout.icon(name = "trending_up")Chronological Assessment History</h2>
                <a class="app-button app-button--standard" href="/assessments">@template.layout.icon(name = "insights")District Repository</a>
            </div>
            @if (profile.scores() == null || profile.scores().isEmpty())
                <p class="b3c-box__empty">No assessment scores are on file for this student.</p>
            @else
                <div class="ac-table-scroll">
                    <table class="b3c-table-wide" data-no-row-select data-pii-blur>
                        <caption class="b3c-sr-only">Student chronological state and benchmark assessment scores</caption>
                        <thead>
                            <tr>
                                <th scope="col">Date</th>
                                <th scope="col">Assessment</th>
                                <th scope="col">Subject</th>
                                <th scope="col">Session</th>
                                <th scope="col" class="b3c-table-wide__num">Gr</th>
                                <th scope="col" class="b3c-table-wide__num">Scale Score</th>
                                <th scope="col" class="b3c-table-wide__num">Percentile</th>
                                <th scope="col" class="b3c-table-wide__num">Growth</th>
                                <th scope="col" class="b3c-table-wide__num">Lexile</th>
                                <th scope="col">Proficiency &amp; Flags</th>
                                <th scope="col">Notes</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (AssessmentScoreRow row : profile.scores())
                                <tr>
                                    <th scope="row" class="b3c-num">${row.administeredOn() != null ? row.administeredOn().toString() : "—"}</th>
                                    <td>${row.familyLabel()}</td>
                                    <td>${row.subjectArea()}</td>
                                    <td>${AssessmentsController.windowLabel(row.administrationWindow())}</td>
                                    <td class="b3c-table-wide__num b3c-num">${row.gradeTested()}</td>
                                    <td class="b3c-table-wide__num b3c-num">${AssessmentsController.formatScore(row.scaleScore())}</td>
                                    <td class="b3c-table-wide__num b3c-num">${row.percentile() != null ? row.percentile() + "%" : "—"}</td>
                                    <td class="b3c-table-wide__num b3c-num">${row.growthPercentile() != null ? row.growthPercentile() + "%" : "—"}</td>
                                    <td class="b3c-table-wide__num b3c-num">${row.lexileScore() != null ? row.lexileScore() + "L" : "—"}</td>
                                    <td>
                                        <span class="b3c-chip ${AssessmentsController.proficiencyChipClass(row.proficiencyLevel())}">${row.proficiencyLabel()}</span>
                                        @if (row.rbg3Flagged())
                                            <span class="b3c-chip b3c-chip--alert">RBG3 Flagged</span>
                                        @endif
                                        @if (row.linkedIripPlanId() != null)
                                            <a class="b3c-chip b3c-chip--ok" href="/counseling/interventions">IRIP Linked</a>
                                        @endif
                                    </td>
                                    <td>${row.notes() != null && !row.notes().isBlank() ? row.notes() : "—"}</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        @if (profile.canManage())
            <details class="ac-drawer">
                <summary class="ac-drawer__summary">
                    <span class="ac-drawer__title">@template.layout.icon(name = "add")Add Assessment Score</span>
                    <span class="ac-drawer__meta">Record a new score directly onto this student's longitudinal profile</span>
                </summary>
                <div class="ac-drawer__body">
                    <form method="post" action="/assessments/entry" class="ac-form-grid ac-form-grid--3">
                        @template.layout.csrf()
                        <input type="hidden" name="studentId" value="${profile.studentId()}">
                        <input type="hidden" name="returnTo" value="student">
                        <div class="ac-field">
                            <label class="ac-field__label" for="stu-entry-family">Assessment Family</label>
                            <select id="stu-entry-family" class="ac-select" name="assessmentFamily" required>
                                @for (AssessmentFamily fam : families)
                                    <option value="${fam.dbValue()}">${fam.displayLabel()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="ac-field">
                            <label class="ac-field__label" for="stu-entry-subject">Subject Area</label>
                            <input id="stu-entry-subject" class="ac-input" type="text" name="subjectArea" maxlength="64" required placeholder="e.g., Reading, ELA, Mathematics">
                        </div>
                        <div class="ac-field">
                            <label class="ac-field__label" for="stu-entry-proficiency">Proficiency Level</label>
                            <select id="stu-entry-proficiency" class="ac-select" name="proficiencyLevel" required>
                                @for (ProficiencyLevel level : proficiencyLevels)
                                    <option value="${level.dbValue()}">${level.displayLabel()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="ac-field">
                            <label class="ac-field__label" for="stu-entry-session">Testing Session</label>
                            <select id="stu-entry-session" class="ac-select" name="administrationWindow" required>
                                <option value="fall">Fall</option>
                                <option value="winter">Winter</option>
                                <option value="spring">Spring</option>
                                <option value="summative">Summative</option>
                            </select>
                        </div>
                        <div class="ac-field">
                            <label class="ac-field__label" for="stu-entry-date">Administered On</label>
                            <input id="stu-entry-date" class="ac-input b3c-num" type="date" name="administeredOn" value="${todayDate}" required>
                        </div>
                        <div class="ac-field">
                            <label class="ac-field__label" for="stu-entry-grade">Grade Tested</label>
                            <input id="stu-entry-grade" class="ac-input b3c-num" type="text" name="gradeTested" value="${profile.gradeLevel() != null ? profile.gradeLevel() : ""}" maxlength="10">
                        </div>
                        <div class="ac-field">
                            <label class="ac-field__label" for="stu-entry-scale">Scale Score</label>
                            <input id="stu-entry-scale" class="ac-input b3c-num" type="text" inputmode="decimal" name="scaleScore" placeholder="e.g., 1485">
                        </div>
                        <div class="ac-field">
                            <label class="ac-field__label" for="stu-entry-pct">Percentile (1–99)</label>
                            <input id="stu-entry-pct" class="ac-input b3c-num" type="number" name="percentile" min="1" max="99" placeholder="e.g., 64">
                        </div>
                        <div class="ac-field">
                            <label class="ac-field__label" for="stu-entry-growth">Growth Percentile (1–99)</label>
                            <input id="stu-entry-growth" class="ac-input b3c-num" type="number" name="growthPercentile" min="1" max="99" placeholder="e.g., 58">
                        </div>
                        <div class="ac-field">
                            <label class="ac-field__label" for="stu-entry-lexile">Lexile Score</label>
                            <input id="stu-entry-lexile" class="ac-input b3c-num" type="number" name="lexileScore" placeholder="e.g., 890">
                        </div>
                        <div class="ac-field ac-form-grid__full">
                            <label class="ac-field__label" for="stu-entry-notes">Notes</label>
                            <input id="stu-entry-notes" class="ac-input" type="text" name="notes" maxlength="500" placeholder="Optional assessment note">
                        </div>
                        <div class="ac-form-grid__full ac-form-actions">
                            <span class="ac-field__hint">Scores are audited and immediately reflected in the district repository and parent portal.</span>
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save Assessment Score</button>
                        </div>
                    </form>
                </div>
            </details>
        @endif
    </div>
    `
)
