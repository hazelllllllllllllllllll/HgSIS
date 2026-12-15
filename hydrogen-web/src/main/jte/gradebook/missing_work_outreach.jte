@import java.math.BigDecimal
@import org.hydrogen.domain.grading.gradebook.GradebookCalculator
@import org.hydrogen.domain.grading.gradebook.GradebookModels.SectionGradebookView
@import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.MissingWorkOutreachPreview
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param SectionGradebookView view
@param MissingWorkOutreachPreview preview
@param BigDecimal belowPercent
@param boolean includeMissing
@param Long filterAssignmentId
@param String defaultSubject
@param String defaultTemplate
@param String notice
@param String error
!{var sec = view.section();}
!{var period = view.selectedPeriod();}
!{var periodQuery = period != null ? "?gradingPeriodId=" + period.id() : "";}
!{var periodIdParam = period != null ? Long.toString(period.id()) : "";}
@template.layout.b3c_shell(
    pageTitle = "Missing-Work Outreach · " + sec.courseCode() + " §" + sec.sectionNumber(),
    districtName = districtName,
    schoolName = sec.teachingBuildingName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Gradebook",
    heading = "Missing-work family outreach",
    stepper = @`
        <span class="b3c-list-meta">
            <b>${sec.courseCode()}</b> §${sec.sectionNumber()}
            @if (sec.periodCode() != null) · Period <b class="b3c-num">${sec.periodCode()}</b>@endif
            @if (period != null) · ${period.code()}@endif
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
                            <p class="gbs-banner__title">Unable to create outreach drafts</p>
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

            <form method="get" action="/gradebook/sections/${sec.sectionId()}/missing-work-outreach" class="b3c-filter">
                @if (period != null)
                    <input type="hidden" name="gradingPeriodId" value="${period.id()}">
                @endif
                <div class="app-field">
                    <label for="gbs-mw-threshold">Grade below (%)</label>
                    <input id="gbs-mw-threshold" name="belowPercent" type="number" step="0.01" min="0" max="100"
                           class="app-field__input b3c-num"
                           value="${belowPercent != null ? GradebookCalculator.formatCompact(belowPercent) : "70"}">
                </div>
                <div class="app-field">
                    <label for="gbs-mw-assignment">Assignment filter</label>
                    <select id="gbs-mw-assignment" name="assignmentId" class="app-field__select">
                        <option value="">All assignments in grading period</option>
                        @for (var asgn : view.assignments())
                            <option value="${asgn.id()}" selected="${filterAssignmentId != null && filterAssignmentId.longValue() == asgn.id()}">
                                ${asgn.title()}
                            </option>
                        @endfor
                    </select>
                </div>
                <div class="app-check">
                    <input type="hidden" name="includeMissing" value="false">
                    <input id="gbs-mw-include-missing" class="app-check__input" type="checkbox" name="includeMissing" value="true" checked="${includeMissing}">
                    <label for="gbs-mw-include-missing">Include students flagged Missing (M)</label>
                </div>
                <button type="submit" class="app-button app-button--standard">Refresh preview</button>
            </form>

            <dl class="b3c-figures">
                <div class="${preview.matchedStudentCount() > 0 ? "gbs-fig--warn" : "gbs-fig--ok"}">
                    <dt>Qualifying students</dt>
                    <dd class="b3c-num">${preview.matchedStudentCount()}</dd>
                </div>
                <div class="${preview.totalMissingItems() > 0 ? "gbs-fig--danger" : ""}">
                    <dt>Missing assignments</dt>
                    <dd class="b3c-num">${preview.totalMissingItems()}</dd>
                </div>
                <div class="gbs-fig--ok">
                    <dt>Reachable families</dt>
                    <dd class="b3c-num">${preview.reachableStudentsCount()}</dd>
                </div>
                <div class="${preview.noContactStudentsCount() > 0 ? "gbs-fig--danger" : ""}">
                    <dt>No eligible contact</dt>
                    <dd class="b3c-num">${preview.noContactStudentsCount()}</dd>
                </div>
            </dl>

            <section class="b3c-box b3c-box--flush" aria-labelledby="gbs-mw-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="gbs-mw-table-title">
                        @template.layout.icon(name = "family_restroom")Qualifying students
                    </h2>
                    <span class="b3c-box__meta">
                        <span class="b3c-num">${preview.totalEligibleGuardianEmails()}</span> eligible guardian emails
                        @if (preview.excludedRestrictedGuardians() > 0)
                            · <span class="b3c-num">${preview.excludedRestrictedGuardians()}</span> excluded by custody or opt-out
                        @endif
                    </span>
                </div>

                @if (preview.students().isEmpty())
                    <p class="b3c-box__empty">No students currently match the missing-work or grade-threshold filter.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Qualifying students for outreach">
                        <table class="b3c-table-wide gbs-stack">
                            <caption class="b3c-sr-only">Students matching missing-work outreach criteria</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col" class="b3c-table-wide__num">Current grade</th>
                                    <th scope="col" class="b3c-table-wide__num">Missing count</th>
                                    <th scope="col">Missing items</th>
                                    <th scope="col">Guardian delivery</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var item : preview.students())
                                    <tr>
                                        <th scope="row" data-label="Student">
                                            <span data-pii-blur>${item.displayName()}</span>
                                        </th>
                                        <td data-label="Current grade" class="b3c-table-wide__num b3c-num">
                                            @if (item.currentPercent() != null)
                                                ${GradebookCalculator.formatCompact(item.currentPercent())}%@if (item.currentLetter() != null) (${item.currentLetter()})@endif
                                            @else
                                                <span class="b3c-quiet">Not yet graded</span>
                                            @endif
                                        </td>
                                        <td data-label="Missing count" class="b3c-table-wide__num b3c-num">${item.missingCount()}</td>
                                        <td data-label="Missing items">
                                            @if (item.missingAssignmentTitles().isEmpty())
                                                <span class="b3c-quiet">Below grade threshold</span>
                                            @else
                                                ${String.join(", ", item.missingAssignmentTitles())}
                                            @endif
                                        </td>
                                        <td data-label="Guardian delivery">
                                            @if (item.eligibleGuardianEmails() > 0)
                                                <span class="b3c-chip b3c-chip--ok">
                                                    @template.layout.icon(name = "mail")Email ready (<span class="b3c-num">${item.eligibleGuardianEmails()}</span>)
                                                </span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">
                                                    @template.layout.icon(name = "warning")No eligible contact
                                                </span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box" aria-labelledby="gbs-mw-compose-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="gbs-mw-compose-title">
                        @template.layout.icon(name = "campaign")Create FERPA-isolated outreach drafts
                    </h2>
                </div>

                <div class="gbs-info-note">
                    @template.layout.icon(name = "info")
                    <span>Creates one separate draft broadcast per student in Family Outreach so each family receives only their own student's missing items. Custody-restricted and opted-out guardians are excluded automatically.</span>
                </div>

                <form method="post" action="/gradebook/sections/${sec.sectionId()}/missing-work-outreach" class="gbs-form-grid">
                    @template.layout.csrf()
                    <input type="hidden" name="gradingPeriodId" value="${periodIdParam}">
                    <input type="hidden" name="belowPercent" value="${belowPercent != null ? belowPercent.toPlainString() : "70.00"}">
                    <input type="hidden" name="includeMissing" value="${includeMissing ? "true" : "false"}">
                    @if (filterAssignmentId != null)
                        <input type="hidden" name="assignmentId" value="${filterAssignmentId}">
                    @endif

                    <div class="app-field gbs-form-grid__full">
                        <label for="gbs-mw-subject">Subject</label>
                        <input id="gbs-mw-subject" name="subject" type="text" class="app-field__input"
                               value="${defaultSubject}" maxlength="200" required>
                    </div>

                    <div class="app-field gbs-form-grid__full">
                        <label for="gbs-mw-template">Message template</label>
                        <textarea id="gbs-mw-template" name="messageTemplate" rows="5" class="app-field__input app-field__input--multiline">${defaultTemplate}</textarea>
                        <p class="gbs-field-hint">Supported tokens: <code class="app-code">{student_first_name}</code>, <code class="app-code">{missing_list}</code>, <code class="app-code">{current_grade}</code>, <code class="app-code">{course_title}</code>.</p>
                    </div>

                    <div class="gbs-form-actions">
                        <a class="app-button app-button--standard" href="/gradebook/sections/${sec.sectionId()}${periodQuery}">Back to gradebook</a>
                        <button type="submit" class="app-button app-button--main" disabled="${preview.reachableStudentsCount() == 0}">
                            @template.layout.icon(name = "send")Create outreach drafts (${preview.reachableStudentsCount()} ${preview.reachableStudentsCount() == 1 ? "family" : "families"})
                        </button>
                    </div>
                </form>
            </section>
        </div>
    `
)
