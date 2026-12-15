@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.grading.gradebook.GradebookCalculator
@import org.hydrogen.domain.grading.gradebook.GradebookModels.AccessibleSection
@import org.hydrogen.domain.grading.gradebook.GradebookModels.SectionGradebookView
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param SectionGradebookView view
@param List<AccessibleSection> targetSections
@param Map<Long, Integer> attachmentCounts
@param String notice
@param String error
!{var sec = view.section();}
!{var period = view.selectedPeriod();}
!{var periodQuery = period != null ? "?gradingPeriodId=" + period.id() : "";}
!{var periodIdParam = period != null ? Long.toString(period.id()) : "";}
@template.layout.b3c_shell(
    pageTitle = "Copy Assignments · " + sec.courseCode() + " §" + sec.sectionNumber(),
    districtName = districtName,
    schoolName = sec.teachingBuildingName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Gradebook",
    heading = "Copy assignments to sections",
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
                            <p class="gbs-banner__title">Unable to copy assignments</p>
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

            @if (view.assignments().isEmpty())
                <section class="b3c-box">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title">No assignments in this grading period</h2>
                    </div>
                    <p class="b3c-note">Add assignments to ${sec.courseCode()} §${sec.sectionNumber()} before copying them to other sections.</p>
                </section>
            @elseif (targetSections.isEmpty())
                <section class="b3c-box">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title">No other editable sections found</h2>
                    </div>
                    <p class="b3c-note">You do not currently have another active section with gradebook edit access to receive copied assignments.</p>
                </section>
            @else
                <form method="post" action="/gradebook/sections/${sec.sectionId()}/copy-assignments" class="gbs-page">
                    @template.layout.csrf()
                    <input type="hidden" name="gradingPeriodId" value="${periodIdParam}">

                    <div class="b3c-forms">
                        <section class="b3c-box" aria-labelledby="gbs-copy-source-title">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="gbs-copy-source-title">1. Choose assignments to copy</h2>
                                <span class="b3c-box__meta"><span class="b3c-num">${view.assignments().size()}</span> available</span>
                            </div>
                            <ul class="gbs-check-list">
                                @for (var asgn : view.assignments())
                                    !{var cat = view.categoryFor(asgn.categoryId());}
                                    !{var attCount = attachmentCounts.getOrDefault(asgn.id(), 0);}
                                    <li>
                                        <div class="app-check">
                                            <input id="gbs-asgn-${asgn.id()}" class="app-check__input" type="checkbox" name="assignmentIds" value="${asgn.id()}">
                                            <label for="gbs-asgn-${asgn.id()}" class="gbs-check-list__body">
                                                <span class="gbs-check-list__title">${asgn.title()}</span>
                                                <span class="gbs-check-list__meta">
                                                    @if (cat != null)<span class="b3c-chip">${cat.name()}</span> @endif
                                                    <span class="b3c-num">${GradebookCalculator.formatCompact(asgn.pointsPossible())}</span> pts
                                                    @if (asgn.dueDate() != null) · Due <span class="b3c-num">${asgn.dueDate().toString()}</span>@endif
                                                    @if (attCount > 0) · <span class="b3c-num">${attCount}</span> ${attCount == 1 ? "attachment" : "attachments"}@endif
                                                </span>
                                            </label>
                                        </div>
                                    </li>
                                @endfor
                            </ul>
                        </section>

                        <section class="b3c-box" aria-labelledby="gbs-copy-targets-title">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="gbs-copy-targets-title">2. Choose target sections</h2>
                                <span class="b3c-box__meta"><span class="b3c-num">${targetSections.size()}</span> editable</span>
                            </div>

                            <ul class="gbs-check-list">
                                @for (var target : targetSections)
                                    !{var tsec = target.section();}
                                    <li>
                                        <div class="app-check">
                                            <input id="gbs-target-${tsec.sectionId()}" class="app-check__input" type="checkbox" name="targetSectionIds" value="${tsec.sectionId()}">
                                            <label for="gbs-target-${tsec.sectionId()}" class="gbs-check-list__body">
                                                <span class="gbs-check-list__title">${tsec.courseCode()} §${tsec.sectionNumber()} · ${tsec.courseTitle()}</span>
                                                <span class="gbs-check-list__meta">
                                                    @if (tsec.periodCode() != null)Period <span class="b3c-num">${tsec.periodCode()}</span> · @endif
                                                    ${tsec.teachingBuildingName()}
                                                </span>
                                            </label>
                                        </div>
                                    </li>
                                @endfor
                            </ul>

                            <div class="gbs-form-grid">
                                <div class="app-field">
                                    <label for="gbs-target-period">Target grading period</label>
                                    <select id="gbs-target-period" name="targetGradingPeriodId" class="app-field__select">
                                        <option value="">Match source grading period code automatically</option>
                                        @for (var gp : view.gradingPeriods())
                                            <option value="${gp.id()}" selected="${period != null && period.id() == gp.id()}">
                                                ${gp.code()} · ${gp.name()}
                                            </option>
                                        @endfor
                                    </select>
                                </div>

                                <div class="app-field">
                                    <label for="gbs-due-date-rule">Due dates</label>
                                    <select id="gbs-due-date-rule" name="dueDateRule" class="app-field__select">
                                        <option value="keep">Keep original due dates</option>
                                        <option value="clear">Clear due dates in target sections</option>
                                    </select>
                                </div>

                                <div class="app-check gbs-form-grid__full">
                                    <input id="gbs-copy-published" class="app-check__input" type="checkbox" name="copyPublishedState" value="true">
                                    <label for="gbs-copy-published">Preserve portal publish state (leave unchecked to create unpublished drafts)</label>
                                </div>

                                <div class="gbs-info-note gbs-form-grid__full">
                                    @template.layout.icon(name = "info")
                                    <span>Missing matching categories are created automatically in each target section with the same weight and drop-lowest settings.</span>
                                </div>

                                <div class="gbs-form-actions">
                                    <a class="app-button app-button--standard" href="/gradebook/sections/${sec.sectionId()}${periodQuery}">Cancel</a>
                                    <button type="submit" class="app-button app-button--main">
                                        @template.layout.icon(name = "content_copy")Copy selected assignments
                                    </button>
                                </div>
                            </div>
                        </section>
                    </div>
                </form>
            @endif
        </div>
    `
)
