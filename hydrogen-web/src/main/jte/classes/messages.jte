@import org.hydrogen.domain.classes.ClassWorkspaceModels.ClassHeaderContext
@import org.hydrogen.domain.classes.ClassWorkspaceModels.ClassMessagingView
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param ClassHeaderContext header
@param ClassMessagingView messaging
<%-- Messages & Reports Tab (/classes/{sectionId}/messages):
     1-click family messaging launchers into /outreach + printable class sheets (roster and blank weekly roll). --%>
@template.layout.b3c_shell(
    pageTitle = "Messages & Reports · " + header.courseCode() + " §" + header.sectionNumber(),
    districtName = districtName,
    schoolName = header.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Classes",
    linkModuleCrumb = false,
    heading = null,
    stepper = @`
        <span class="b3c-list-meta">
            <b class="b3c-num">${messaging.familiesWithEmail()}</b> of <b class="b3c-num">${messaging.totalEnrolled()}</b> families reachable by email
        </span>
    `,
    recordHeader = @`
        @template.classes.class_header(
            header = header,
            activeTab = "messages"
        )
    `,
    pivots = @`
        @template.classes.class_pivots(
            header = header,
            activeTab = "messages"
        )
    `,
    extraCss = "/css/class_workspace.css",
    main = @`
        <div class="cls-page" data-cls-messages>
            <section class="cls-kpi-grid" aria-label="Class communication summary">
                <div class="cls-kpi">
                    <span class="cls-kpi__value b3c-num">${messaging.totalEnrolled()}</span>
                    <span class="cls-kpi__label">Enrolled Students</span>
                </div>
                <div class="cls-kpi cls-kpi--ok">
                    <span class="cls-kpi__value b3c-num">${messaging.familiesWithEmail()}</span>
                    <span class="cls-kpi__label">Families with Email</span>
                </div>
                <div class="cls-kpi cls-kpi--warn">
                    <span class="cls-kpi__value b3c-num">${messaging.missingWorkStudentCount()}</span>
                    <span class="cls-kpi__label">Students with Missing Work</span>
                </div>
                <div class="cls-kpi cls-kpi--alert">
                    <span class="cls-kpi__value b3c-num">${messaging.below70StudentCount()}</span>
                    <span class="cls-kpi__label">Students Below 70%</span>
                </div>
            </section>

            <div class="cls-two-col">
                <section class="b3c-box" aria-labelledby="cls-msg-actions-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="cls-msg-actions-title">
                            @template.layout.icon(name = "campaign")Family Messaging
                        </h2>
                        <span class="b3c-box__meta">Opens Family Outreach with class context</span>
                    </div>

                    <div class="cls-action-cards">
                        <div class="cls-action-card">
                            <div class="cls-action-card__body">
                                <h3 class="cls-action-card__title">Message All Class Families</h3>
                                <p class="cls-action-card__desc">Send a routine update, syllabus reminder, or upcoming project notice to guardians of all <span class="b3c-num">${messaging.totalEnrolled()}</span> enrolled students.</p>
                            </div>
                            <a class="app-button app-button--main" href="/outreach/new?schoolId=${header.schoolId()}&amp;sectionId=${header.sectionId()}">
                                @template.layout.icon(name = "send")Compose Message
                            </a>
                        </div>

                        <div class="cls-action-card">
                            <div class="cls-action-card__body">
                                <h3 class="cls-action-card__title">Missing Work Check-In</h3>
                                <p class="cls-action-card__desc">Reach families of the <span class="b3c-num">${messaging.missingWorkStudentCount()}</span> ${messaging.missingWorkStudentCount() == 1 ? "student" : "students"} currently flagged with missing gradebook assignments.</p>
                            </div>
                            <a class="app-button app-button--standard" href="/outreach/new?schoolId=${header.schoolId()}&amp;sectionId=${header.sectionId()}&amp;audience=missing_work">
                                @template.layout.icon(name = "mail")Start Missing-Work Outreach
                            </a>
                        </div>

                        <div class="cls-action-card">
                            <div class="cls-action-card__body">
                                <h3 class="cls-action-card__title">Outreach Console &amp; Delivery Log</h3>
                                <p class="cls-action-card__desc">Review past broadcasts, guardian language preferences, and opt-out compliance status.</p>
                            </div>
                            <a class="app-button app-button--standard" href="/outreach?schoolId=${header.schoolId()}">
                                @template.layout.icon(name = "open_in_new")Open Outreach
                            </a>
                        </div>
                    </div>
                </section>

                <section class="b3c-box" aria-labelledby="cls-print-sheets-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="cls-print-sheets-title">
                            @template.layout.icon(name = "article")Printable Class Sheets
                        </h2>
                        <span class="b3c-box__meta">Clean print sheets without confidential flags</span>
                    </div>

                    <div class="cls-action-cards">
                        <div class="cls-action-card">
                            <div class="cls-action-card__body">
                                <h3 class="cls-action-card__title">Class Roster</h3>
                                <p class="cls-action-card__desc">Printable roster with Local ID, State ID, Grade, Seat, and primary guardian contact for clipboard or field-trip use.</p>
                            </div>
                            <a class="app-button app-button--standard" href="/classes/${header.sectionId()}/print/roster">
                                @template.layout.icon(name = "article")Open Class Roster
                            </a>
                        </div>

                        <div class="cls-action-card">
                            <div class="cls-action-card__body">
                                <h3 class="cls-action-card__title">Blank Weekly Roll Sheet</h3>
                                <p class="cls-action-card__desc">Five-day Monday through Friday blank attendance and check-off grid ready for substitute binders or clipboard tracking.</p>
                            </div>
                            <a class="app-button app-button--standard" href="/classes/${header.sectionId()}/print/blank-roll">
                                @template.layout.icon(name = "table_rows")Open Blank Roll Sheet
                            </a>
                        </div>
                    </div>
                </section>
            </div>

            <section class="b3c-box b3c-box--flush" aria-labelledby="cls-missing-list-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cls-missing-list-title">
                        @template.layout.icon(name = "assignment")Students with Missing Assignments
                    </h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${messaging.missingWorkStudentCount()}</span> flagged</span>
                </div>

                @if (messaging.missingWorkStudents().isEmpty())
                    <p class="b3c-box__empty">No students currently have missing assignments in this class.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide cls-table">
                            <caption class="b3c-sr-only">Students with missing assignments in ${header.courseTitle()}</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Local ID</th>
                                    <th scope="col">Current Grade</th>
                                    <th scope="col">Primary Guardian</th>
                                    <th scope="col" class="b3c-table-wide__actions">Record</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var s : messaging.missingWorkStudents())
                                    <tr>
                                        <th scope="row" data-label="Student">
                                            <a class="cls-student-link" href="/students/${s.studentId()}/record" data-pii-blur>${s.displayName()}</a>
                                        </th>
                                        <td class="b3c-num" data-label="Local ID">
                                            <span data-pii-blur>${s.localId() != null ? s.localId() : "—"}</span>
                                        </td>
                                        <td class="b3c-num" data-label="Current Grade">
                                            @if (s.currentPercent() != null || s.currentLetter() != null)
                                                <strong>@if (s.currentLetter() != null)${s.currentLetter()} @endif@if (s.currentPercent() != null)${s.currentPercent()}%@endif</strong>
                                            @else
                                                <span class="cls-quiet">—</span>
                                            @endif
                                        </td>
                                        <td data-label="Primary Guardian">
                                            @if (s.guardianSummary() != null && !s.guardianSummary().isBlank())
                                                <span data-pii-blur>${s.guardianSummary()}</span>
                                            @else
                                                <span class="cls-quiet">Not on file</span>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions" data-label="Record">
                                            <a class="app-button app-button--standard" href="/students/${s.studentId()}/record">Profile</a>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>
        </div>
    `
)
