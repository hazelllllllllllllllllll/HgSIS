@import java.util.Map
@import org.hydrogen.domain.academics.AcademicsModels.PortalCourseCatalogItem
@import org.hydrogen.domain.academics.AcademicsModels.PortalCourseRequestView
@import org.hydrogen.domain.academics.AcademicsModels.StudentCourseRequestRow
@import org.hydrogen.domain.assessments.AssessmentModels.AssessmentScoreRow
@import org.hydrogen.domain.assessments.AssessmentModels.StudentAssessmentProfile
@import org.hydrogen.domain.counseling.CounselingModels.PortalEdpSummary
@import org.hydrogen.domain.portals.PortalAccessService.StudentPortalView
@import org.hydrogen.domain.portals.PortalAccessService.ViewerRole
@import org.hydrogen.domain.standards.StandardsPhase2Models.PortalReportCardsWorkspace
@import org.hydrogen.domain.standards.StandardsPhase2Models.PortalStandardsProgressView
@import org.hydrogen.web.assessments.AssessmentsController
@import org.hydrogen.web.portals.PortalChromeModel
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param StudentPortalView view
@param Map<String, String> hypotheticalInputs = null
@param String errorMessage = null
@param String subTab = "classes"
@param PortalChromeModel portalChrome = null
@param PortalEdpSummary edpSummary = null
@param PortalReportCardsWorkspace portalReportCards = null
@param PortalStandardsProgressView portalStandardsProgress = null
@param StudentAssessmentProfile assessmentProfile = null
@param PortalCourseRequestView courseRequestView = null
@param boolean scheduleGated = false
@param String notice = null
@param String error = null
@template.layout.portal_shell(
    pageTitle = (view.access().viewerRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal") + " · Academics",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = view.access().viewerRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal",
    studentViewer = view.access().viewerRole() == ViewerRole.STUDENT,
    main = @`
        !{boolean isStudent = view.access().viewerRole() == ViewerRole.STUDENT;
          boolean edpVisible = edpSummary != null && edpSummary.moduleEnabled() && edpSummary.edpRequiredForGrade();
          boolean showingEdp = "edp".equalsIgnoreCase(subTab) && edpVisible;
          var selectedCourseOpt = view.selectedCourse();}
        @template.portals.nav(
            studentId = view.studentId(),
            studentDisplayName = view.studentDisplayName(),
            gradeLevel = view.gradeLevel(),
            schoolName = view.schoolName(),
            sisId = view.sisId(),
            activeTab = "academics",
            portalChrome = portalChrome
        )

        <nav class="pt-subtabs" aria-label="Academic sections">
            <a class="app-button ${!showingEdp ? "app-button--main" : "app-button--standard"}"
               href="/portal/students/${view.studentId()}/academics"
               aria-current="${!showingEdp ? "page" : null}">
                @template.layout.icon(name = "grading")Classes &amp; What-If
            </a>
            @if (portalReportCards != null)
                <a class="app-button app-button--standard" href="/portal/students/${view.studentId()}/report-cards">
                    @template.layout.icon(name = "description")Report Cards
                </a>
            @endif
            @if (portalStandardsProgress != null && portalStandardsProgress.moduleEnabled() && portalStandardsProgress.k5Student())
                <a class="app-button app-button--standard" href="/portal/students/${view.studentId()}/standards">
                    @template.layout.icon(name = "insights")Standards (K-5)
                </a>
            @endif
            @if (edpVisible)
                <a class="app-button ${showingEdp ? "app-button--main" : "app-button--standard"}"
                   href="/portal/students/${view.studentId()}/academics?sub=edp"
                   aria-current="${showingEdp ? "page" : null}">
                    @template.layout.icon(name = "school")Career Plan (EDP)
                </a>
            @endif
        </nav>

        @if (notice != null && !notice.isBlank())
            <div class="b3c-banner b3c-banner--ok" role="status" data-toast>
                @template.layout.icon(name = "check_circle")
                <span>${notice}</span>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="b3c-banner b3c-banner--danger" role="alert">
                @template.layout.icon(name = "error")
                <span>${error}</span>
            </div>
        @endif

        @if (errorMessage != null && !errorMessage.isBlank())
            <div class="sx-problems" role="alert">${errorMessage}</div>
        @endif

        @if (showingEdp)
            <section class="b3c-box" aria-labelledby="edp-summary-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="edp-summary-title">Educational Development Plan (EDP)</h2>
                    <span class="b3c-box__meta">${edpSummary.schoolYearName()} · ${edpSummary.status()}</span>
                </div>
                <dl class="pt-dl">
                    <div>
                        <dt>Primary pathway</dt>
                        <dd>${edpSummary.primaryPathwayLabel() != null && !edpSummary.primaryPathwayLabel().isBlank() ? edpSummary.primaryPathwayLabel() : "Not selected yet"}</dd>
                    </div>
                    <div>
                        <dt>Postsecondary goal</dt>
                        <dd>${edpSummary.postsecondaryGoalLabel() != null && !edpSummary.postsecondaryGoalLabel().isBlank() ? edpSummary.postsecondaryGoalLabel() : "Not selected yet"}</dd>
                    </div>
                    <div>
                        <dt>Annual review</dt>
                        <dd class="b3c-num">${edpSummary.reviewedOn() != null ? edpSummary.reviewedOn().toString() : "Pending annual review"}</dd>
                    </div>
                    @if (edpSummary.assignedCounselorName() != null && !edpSummary.assignedCounselorName().isBlank())
                        <div>
                            <dt>School counselor</dt>
                            <dd>${edpSummary.assignedCounselorName()}</dd>
                        </div>
                    @endif
                </dl>
                @if (edpSummary.allowPortalAck())
                    <form method="post" action="/portal/students/${view.studentId()}/edp/acknowledge" class="pt-card-actions">
                        @template.layout.csrf()
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "verified")Acknowledge annual EDP review</button>
                    </form>
                @endif
            </section>
        @elseif (scheduleGated)
            <section class="b3c-box" aria-labelledby="academics-schedule-gate-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="academics-schedule-gate-title">@template.layout.icon(name = "lock")This year's schedule</h2>
                    <span class="b3c-chip b3c-chip--warn">Confirmation required</span>
                </div>
                <p class="b3c-note">Complete your annual data confirmation to view this year's schedule. Once we receive your family's confirmation, classes and posted grades unlock right away.</p>
                <div class="pt-card-actions">
                    <a class="app-button app-button--main" href="/portal/confirm?studentId=${view.studentId()}">@template.layout.icon(name = "verified")Complete annual data confirmation</a>
                </div>
            </section>
        @elseif (view.access().canViewGrades())
            @if (view.courses().isEmpty())
                <section class="b3c-box">
                    <p class="b3c-note">No active classes scheduled.</p>
                </section>
            @else
                <nav class="pt-course-pills" aria-label="Choose a class">
                    @for (var course : view.courses())
                        !{boolean activeCourse = selectedCourseOpt.isPresent() && selectedCourseOpt.get().sectionId() == course.sectionId();}
                        <a class="app-button ${activeCourse ? "app-button--main" : "app-button--standard"}"
                           href="/portal/students/${view.studentId()}/academics?sectionId=${course.sectionId()}"
                           aria-current="${activeCourse ? "page" : null}">
                            ${course.courseCode()} · ${course.courseTitle()}
                            @if (course.displayCurrentPercentage() != null)
                                (<span class="b3c-num">${course.displayCurrentPercentage().toPlainString()}%</span>)
                            @endif
                        </a>
                    @endfor
                </nav>

                @if (selectedCourseOpt.isPresent())
                    !{var selected = selectedCourseOpt.get();
                      var proj = selected.projection();}
                    <p class="pt-band" role="note"><strong>What-if preview — nothing is saved or sent to teachers.</strong> Official grades never change.</p>

                    <section class="b3c-box" aria-labelledby="whatif-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="whatif-title">${selected.courseTitle()} · ${selected.courseCode()}</h2>
                            <span class="b3c-box__meta">${selected.teacherNames()} · ${selected.gradingPeriodName() != null ? selected.gradingPeriodName() : "Current"}</span>
                        </div>
                        <dl class="pt-compare">
                            <div>
                                <dt>Current grade</dt>
                                <dd class="b3c-num">${proj.current().letterGrade() != null ? proj.current().letterGrade() : "—"} <small class="b3c-num">${proj.current().percentage() != null ? proj.current().percentage().toPlainString() + "%" : "—"} · ${proj.current().pointsEarned().toPlainString()} / ${proj.current().pointsPossible().toPlainString()} pts</small></dd>
                            </div>
                            <div class="is-whatif" data-what-if-projected>
                                <dt>What-if preview</dt>
                                <dd class="b3c-num">${proj.projected().letterGrade() != null ? proj.projected().letterGrade() : "—"} <small class="b3c-num">${proj.projected().percentage() != null ? proj.projected().percentage().toPlainString() + "%" : "—"} · ${proj.projected().pointsEarned().toPlainString()} / ${proj.projected().pointsPossible().toPlainString()} pts</small></dd>
                            </div>
                            <div>
                                <dt>Change</dt>
                                <dd class="b3c-num">
                                    @if (proj.deltaPercentage() != null)
                                        ${proj.deltaPercentage().signum() >= 0 ? "+" : ""}${proj.deltaPercentage().toPlainString()}%
                                    @else
                                        —
                                    @endif
                                </dd>
                            </div>
                        </dl>

                        @if (!proj.projected().categories().isEmpty())
                            <details class="pt-disclosure">
                                <summary>Category weights (<span class="b3c-num">${proj.projected().categories().size()}</span>)</summary>
                                <div class="b3c-box__scroll">
                                    <table class="b3c-table-wide pt-stack">
                                        <caption class="b3c-sr-only">Projected category standing</caption>
                                        <thead>
                                            <tr>
                                                <th scope="col">Category</th>
                                                <th scope="col" class="b3c-table-wide__num">Weight</th>
                                                <th scope="col" class="b3c-table-wide__num">Points</th>
                                                <th scope="col" class="b3c-table-wide__num">Category %</th>
                                            </tr>
                                        </thead>
                                        <tbody>
                                            @for (var cat : proj.projected().categories())
                                                <tr>
                                                    <td class="admin-list__name" data-label="Category">${cat.name()}</td>
                                                    <td class="b3c-table-wide__num b3c-num" data-label="Weight">${cat.weightPercent().toPlainString()}%</td>
                                                    <td class="b3c-table-wide__num b3c-num" data-label="Points">${cat.pointsEarned().toPlainString()} / ${cat.pointsPossible().toPlainString()}</td>
                                                    <td class="b3c-table-wide__num b3c-num" data-label="Category %">${cat.percentage() != null ? cat.percentage().toPlainString() + "%" : "—"}</td>
                                                </tr>
                                            @endfor
                                        </tbody>
                                    </table>
                                </div>
                            </details>
                        @endif
                    </section>

                    <form method="post" action="/portal/students/${view.studentId()}/what-if" data-what-if-form>
                        @template.layout.csrf()
                        <input type="hidden" name="sectionId" value="${selected.sectionId()}">
                        <section class="b3c-box b3c-box--flush" aria-labelledby="assignments-title">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="assignments-title">Posted assignments</h2>
                                <span class="b3c-box__meta">Type a score to test how it changes the grade</span>
                            </div>
                            @if (proj.assignments().isEmpty())
                                <p class="b3c-box__empty">Your teacher hasn't posted any assignments in this class yet.</p>
                            @else
                                <div class="b3c-box__scroll">
                                    <table class="b3c-table-wide pt-stack">
                                        <caption class="b3c-sr-only">Posted assignments and what-if scores</caption>
                                        <thead>
                                            <tr>
                                                <th scope="col">Assignment</th>
                                                <th scope="col">Category</th>
                                                <th scope="col">Due</th>
                                                <th scope="col" class="b3c-table-wide__num">Score</th>
                                                <th scope="col">Status</th>
                                                <th scope="col" class="b3c-table-wide__num">What-If Score</th>
                                            </tr>
                                        </thead>
                                        <tbody>
                                            @for (var item : proj.assignments())
                                                !{var a = item.assignment();
                                                  var inputKey = Long.toString(a.assignmentId());
                                                  var inputVal = hypotheticalInputs != null && hypotheticalInputs.containsKey(inputKey) ? hypotheticalInputs.get(inputKey) : "";}
                                                <tr>
                                                    <td class="admin-list__name" data-label="Assignment">
                                                        ${a.title()}
                                                        @if (a.extraCredit()) <span class="b3c-chip">Extra Credit</span>@endif
                                                        @if (item.dropped()) <span class="b3c-chip">Dropped Lowest</span>@endif
                                                    </td>
                                                    <td data-label="Category">${a.categoryName() != null ? a.categoryName() : "Uncategorized"}</td>
                                                    <td class="b3c-num" data-label="Due">${a.dueDate() != null ? a.dueDate().toString() : "—"}</td>
                                                    <td class="b3c-table-wide__num b3c-num" data-label="Score">
                                                        ${a.actualScore() != null ? a.actualScore().toPlainString() : "—"} / ${a.pointsPossible().toPlainString()}
                                                    </td>
                                                    <td data-label="Status">
                                                        <span class="b3c-chip${"missing".equals(a.statusCode()) ? " b3c-chip--warn" : ""}">${a.statusCode()}</span>
                                                        @if (item.hypothetical()) <span class="b3c-chip b3c-chip--warn">What-If: ${item.effectiveScore().toPlainString()}</span>@endif
                                                    </td>
                                                    <td class="b3c-table-wide__num" data-label="What-If Score">
                                                        <label class="visually-hidden" for="hypothetical_${a.assignmentId()}">What-if points for ${a.title()}</label>
                                                        <input id="hypothetical_${a.assignmentId()}"
                                                               class="pt-whatif-input"
                                                               name="hypothetical_${a.assignmentId()}"
                                                               type="text"
                                                               inputmode="decimal"
                                                               value="${inputVal}"
                                                               placeholder="${a.actualScore() != null ? a.actualScore().toPlainString() : "0.00"}">
                                                    </td>
                                                </tr>
                                            @endfor
                                        </tbody>
                                    </table>
                                </div>
                                <p class="pt-actions">
                                    <a class="app-button app-button--standard" href="/portal/students/${view.studentId()}/academics?sectionId=${selected.sectionId()}">Reset Sandbox</a>
                                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "play_arrow")Calculate What-If Projection</button>
                                </p>
                            @endif
                        </section>
                    </form>
                @endif
            @endif
        @else
            <section class="b3c-box">
                <p class="b3c-note">Grade visibility is not enabled on this portal link.</p>
            </section>
        @endif

        @if (!showingEdp && assessmentProfile != null && assessmentProfile.scores() != null && !assessmentProfile.scores().isEmpty())
            <section class="b3c-box b3c-box--flush" aria-labelledby="pt-assessments-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pt-assessments-title">@template.layout.icon(name = "insights")State &amp; Benchmark Assessments</h2>
                    <span class="b3c-box__meta b3c-num">${assessmentProfile.scores().size()} longitudinal ${assessmentProfile.scores().size() == 1 ? "result" : "results"}</span>
                </div>
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide pt-stack" data-no-row-select data-pii-blur>
                        <caption class="b3c-sr-only">State and district benchmark assessment results</caption>
                        <thead>
                            <tr>
                                <th scope="col">Date</th>
                                <th scope="col">Assessment</th>
                                <th scope="col">Subject</th>
                                <th scope="col">Session</th>
                                <th scope="col" class="b3c-table-wide__num">Grade</th>
                                <th scope="col" class="b3c-table-wide__num">Score</th>
                                <th scope="col" class="b3c-table-wide__num">Percentile</th>
                                <th scope="col">Proficiency</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (AssessmentScoreRow score : assessmentProfile.scores())
                                <tr>
                                    <th scope="row" class="b3c-num" data-label="Date">${score.administeredOn() != null ? score.administeredOn().toString() : "—"}</th>
                                    <td data-label="Assessment">${score.familyLabel()}</td>
                                    <td data-label="Subject">${score.subjectArea()}</td>
                                    <td data-label="Session">${AssessmentsController.windowLabel(score.administrationWindow())}</td>
                                    <td class="b3c-table-wide__num b3c-num" data-label="Grade">${score.gradeTested()}</td>
                                    <td class="b3c-table-wide__num b3c-num" data-label="Score">${AssessmentsController.formatScore(score.scaleScore())}</td>
                                    <td class="b3c-table-wide__num b3c-num" data-label="Percentile">${score.percentile() != null ? score.percentile() + "%" : "—"}</td>
                                    <td data-label="Proficiency">
                                        <span class="b3c-chip ${AssessmentsController.proficiencyChipClass(score.proficiencyLevel())}">${score.proficiencyLabel()}</span>
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            </section>
        @endif

        @if (!showingEdp && courseRequestView != null && courseRequestView.windowOpen() && courseRequestView.activeWindow() != null)
            !{var reqPeriod = courseRequestView.activeWindow();
              int activeReqCount = courseRequestView.studentRequests() != null ? courseRequestView.studentRequests().size() : 0;}
            <section class="b3c-box" aria-labelledby="pt-course-requests-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pt-course-requests-title">@template.layout.icon(name = "library_add")Next-Year Course Requests</h2>
                    <span class="b3c-box__meta b3c-num">${reqPeriod.targetSchoolYearName()} · Open through ${reqPeriod.closesOn().toString()} · ${activeReqCount} of ${reqPeriod.minRequests()}–${reqPeriod.maxRequests()} requested</span>
                </div>

                @if (reqPeriod.instructions() != null && !reqPeriod.instructions().isBlank())
                    <p class="b3c-note">${reqPeriod.instructions()}</p>
                @else
                    <p class="b3c-note">Select preferred primary and alternate courses for ${reqPeriod.targetSchoolYearName()}. Counselors review all submitted requests before finalizing schedules.</p>
                @endif

                @if (courseRequestView.availableCourses() != null && !courseRequestView.availableCourses().isEmpty())
                    <form method="post" action="/portal/students/${view.studentId()}/course-requests" class="b3c-inline-grid">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="pt-cr-course">Course</label>
                            <select id="pt-cr-course" class="app-field__select" name="courseId" required>
                                <option value="">Choose a course to request</option>
                                @for (PortalCourseCatalogItem item : courseRequestView.availableCourses())
                                    @if (!item.alreadyRequested())
                                        <option value="${item.courseId()}">${item.courseCode()} · ${item.title()}@if (item.credits() != null) (${item.credits().toPlainString()} cr)@endif</option>
                                    @endif
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="pt-cr-priority">Priority</label>
                            <select id="pt-cr-priority" class="app-field__select" name="priority">
                                <option value="primary">Primary Choice</option>
                                <option value="alternate">Alternate Choice</option>
                            </select>
                        </div>
                        <div class="app-field b3c-inline-grid__full">
                            <label class="app-field__label" for="pt-cr-notes">Notes for counselor (optional)</label>
                            <input id="pt-cr-notes" class="app-field__input" type="text" name="notes" maxlength="400" placeholder="e.g., Interested in AP or dual enrollment track">
                        </div>
                        <div class="b3c-inline-grid__full pt-card-actions">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Add Course Request</button>
                        </div>
                    </form>
                @endif

                @if (courseRequestView.studentRequests() != null && !courseRequestView.studentRequests().isEmpty())
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide pt-stack" data-no-row-select>
                            <caption class="b3c-sr-only">Submitted next-year course requests</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Course</th>
                                    <th scope="col">Priority</th>
                                    <th scope="col">Notes</th>
                                    <th scope="col" class="b3c-table-wide__actions">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (StudentCourseRequestRow req : courseRequestView.studentRequests())
                                    <tr>
                                        <th scope="row" data-label="Course">${req.courseCode()} · ${req.courseTitle()}</th>
                                        <td data-label="Priority">
                                            <span class="b3c-chip ${"alternate".equalsIgnoreCase(req.priority()) ? "b3c-chip--warn" : "b3c-chip--info"}">${"alternate".equalsIgnoreCase(req.priority()) ? "Alternate" : "Primary"}</span>
                                        </td>
                                        <td data-label="Notes">${req.notes() != null && !req.notes().isBlank() ? req.notes() : "—"}</td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            <form method="post" action="/portal/students/${view.studentId()}/course-requests/${req.id()}/withdraw">
                                                @template.layout.csrf()
                                                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "delete")Remove</button>
                                            </form>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>
        @endif
    `
)
