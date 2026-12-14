@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.substitute.SubstitutePhase2Models.FeedbackDashboardView
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param Long selectedSchoolId = null
@param String fromIso
@param String toIso
@param boolean flaggedOnly
@param boolean unreadOnly
@param FeedbackDashboardView dashboard
@param boolean canDesk
@param boolean canImport
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Substitute classroom feedback",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Substitutes",
    heading = "Substitute classroom feedback",
    stepper = @`<span class="b3c-list-meta">End-of-day notes and non-disciplinary heads-up handoffs from covering substitutes</span>`,
    pivots = @`
        @if (canDesk)@template.layout.pivot(label = "today", href = "/substitutes")@endif
        @template.layout.pivot(label = "feedback", href = "/substitutes/feedback", current = true)
        @if (canDesk)@template.layout.pivot(label = "payroll", href = "/substitutes/payroll")@endif
        @if (canImport)@template.layout.pivot(label = "import", href = "/substitutes/import")@endif
        @if (canImport)@template.layout.pivot(label = "webhooks", href = "/substitutes/webhooks")@endif
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/substitute.css">
        <div class="sub-page sub-touch">
            <nav class="sub-subnav" aria-label="Feedback filter tabs">
                <a class="app-button ${flaggedOnly ? "app-button--main" : "app-button--standard"}"
                   href="/substitutes/feedback?flaggedOnly=true@if (selectedSchoolId != null)&schoolId=${selectedSchoolId}@endif">
                    Admin heads-up (<span class="b3c-num">${dashboard.flaggedForAdminCount()}</span>)
                </a>
                <a class="app-button ${unreadOnly && !flaggedOnly ? "app-button--main" : "app-button--standard"}"
                   href="/substitutes/feedback?unreadOnly=true@if (selectedSchoolId != null)&schoolId=${selectedSchoolId}@endif">
                    Unread (<span class="b3c-num">${dashboard.unreadCount()}</span>)
                </a>
                <a class="app-button ${!flaggedOnly && !unreadOnly ? "app-button--main" : "app-button--standard"}"
                   href="/substitutes/feedback@if (selectedSchoolId != null)?schoolId=${selectedSchoolId}@endif">
                    All notes (<span class="b3c-num">${dashboard.totalNotes()}</span>)
                </a>
            </nav>

            @if (notice != null && !notice.isBlank())
                <div class="sx-notice" role="status">${notice}</div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            <dl class="b3c-figures" aria-label="Feedback summary">
                <div>
                    <dt>Unread notes</dt>
                    <dd class="b3c-num">${dashboard.unreadCount()}</dd>
                </div>
                <div class="${dashboard.flaggedForAdminCount() > 0 ? "sub-fig--danger" : "sub-fig--ok"}">
                    <dt>Admin heads-up flagged</dt>
                    <dd class="b3c-num">${dashboard.flaggedForAdminCount()}</dd>
                </div>
                <div class="sub-fig--ok">
                    <dt>Smooth periods</dt>
                    <dd class="b3c-num">${dashboard.smoothCount()}</dd>
                </div>
                <div>
                    <dt>Total notes</dt>
                    <dd class="b3c-num">${dashboard.totalNotes()}</dd>
                </div>
            </dl>

            <form method="get" action="/substitutes/feedback" class="b3c-filter">
                <div class="app-field sub-filter-field">
                    <label class="app-field__label" for="fb-from">From</label>
                    <input class="app-field__input b3c-num" id="fb-from" type="date" name="from" value="${fromIso}">
                </div>
                <div class="app-field sub-filter-field">
                    <label class="app-field__label" for="fb-to">To</label>
                    <input class="app-field__input b3c-num" id="fb-to" type="date" name="to" value="${toIso}">
                </div>
                @if (dashboard.adminView() && schools.size() > 1)
                    <div class="app-field sub-filter-field">
                        <label class="app-field__label" for="fb-school">School</label>
                        <select class="app-field__select" id="fb-school" name="schoolId">
                            <option value="">All schools</option>
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${selectedSchoolId != null && sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @endif
                <button type="submit" class="app-button app-button--standard">Apply</button>
            </form>

            @if (dashboard.notes().isEmpty())
                <section class="b3c-box">
                    <p class="b3c-box__empty">No substitute end-of-day notes match this filter.</p>
                </section>
            @else
                <div class="sub-note-list">
                    @for (var note : dashboard.notes())
                        <article class="b3c-box">
                            <div class="sub-note-card__head">
                                <div>
                                    <span class="b3c-num"><strong>${note.noteDateLabel()}</strong></span>
                                    <span> · ${note.sectionLabel()}</span>
                                    <div class="b3c-quiet">
                                        Teacher: <span data-pii-blur="true">${note.absentTeacherName()}</span>
                                        · Covered by: <span data-pii-blur="true">${note.submittedByName()}</span>
                                        · ${note.schoolName()}
                                    </div>
                                </div>
                                <div class="sub-row-actions">
                                    @if ("smooth".equals(note.overallRating()))
                                        <span class="b3c-chip b3c-chip--ok">${note.ratingLabel()}</span>
                                    @elseif ("minor_issues".equals(note.overallRating()))
                                        <span class="b3c-chip b3c-chip--warn">${note.ratingLabel()}</span>
                                    @else
                                        <span class="b3c-chip b3c-chip--alert">${note.ratingLabel()}</span>
                                    @endif
                                    @if (note.flagForAdmin())
                                        <span class="b3c-chip b3c-chip--alert">Admin heads-up</span>
                                    @endif
                                </div>
                            </div>

                            @if (note.workCompleted() != null && !note.workCompleted().isBlank())
                                <p class="sub-note-card__body"><strong>Work completed:</strong> ${note.workCompleted()}</p>
                            @endif
                            @if (note.shoutOuts() != null && !note.shoutOuts().isBlank())
                                <p class="sub-note-card__body"><strong>Shout-outs:</strong> ${note.shoutOuts()}</p>
                            @endif

                            @if (note.flagForAdmin())
                                <div class="sub-headsup-box">
                                    <strong>Admin heads-up (classroom handoff only)</strong>
                                    @if (note.adminHeadsUpNote() != null)
                                        <p class="sub-note-card__body">${note.adminHeadsUpNote()}</p>
                                    @endif
                                    @if (!note.flaggedStudentNames().isEmpty())
                                        <div class="b3c-quiet">
                                            Students mentioned:
                                            @for (var sName : note.flaggedStudentNames())
                                                <span class="b3c-chip" data-pii-blur="true">${sName}</span>
                                            @endfor
                                        </div>
                                    @endif
                                </div>
                            @endif

                            <div class="sub-note-card__actions">
                                @if (note.unreadForCurrentActor())
                                    <form method="post" action="/substitutes/feedback/${note.id()}/acknowledge" class="sub-inline-form">
                                        @template.layout.csrf()
                                        @if (selectedSchoolId != null)
                                            <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                        @endif
                                        @if (flaggedOnly)
                                            <input type="hidden" name="flaggedOnly" value="true">
                                        @endif
                                        @if (unreadOnly)
                                            <input type="hidden" name="unreadOnly" value="true">
                                        @endif
                                        <button type="submit" class="app-button app-button--main">Acknowledge</button>
                                    </form>
                                @else
                                    <span class="b3c-chip b3c-chip--ok">Reviewed</span>
                                @endif
                                @if (note.teacherReviewedByName() != null)
                                    <span class="b3c-quiet">Teacher reviewed: <span data-pii-blur="true">${note.teacherReviewedByName()}</span></span>
                                @endif
                                @if (note.adminReviewedByName() != null)
                                    <span class="b3c-quiet">Admin reviewed: <span data-pii-blur="true">${note.adminReviewedByName()}</span></span>
                                @endif
                            </div>
                        </article>
                    @endfor
                </div>
            @endif
        </div>
    `
)
