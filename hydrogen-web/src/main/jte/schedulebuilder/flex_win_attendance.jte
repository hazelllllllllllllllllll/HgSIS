@import java.util.List
@import org.hydrogen.domain.schedulebuilder.FlexWinModels.OfferingRosterDetail
@import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.StudentOption
@import org.hydrogen.web.security.TemplateSecurity
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param OfferingRosterDetail detail
@param List<StudentOption> schoolStudents
@param String notice = null
@param String error = null
!{
    var off = detail.offering();
    var roster = detail.roster();
    boolean cancelled = "cancelled".equalsIgnoreCase(off.status());
}
@template.layout.b3c_shell(
    pageTitle = "Flex/WIN Attendance · " + off.blockTitle(),
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Scheduling",
    stepper = @`<span class="fw-badge fw-badge--${off.status()}">${off.status()}</span>`,
    heading = off.blockTitle() + " · Roll-Call",
    headerActions = @`
        <a class="app-button app-button--standard" href="/scheduling/flex-win">All Flex/WIN sessions</a>
    `,
    pivots = @`
        @template.layout.pivot(label = "Flex/WIN", href = "/scheduling/flex-win", current = false)
        @template.layout.pivot(label = "Session roll-call", href = "/scheduling/flex-win/offerings/" + off.id() + "/attendance", current = true)
        @template.layout.pivot(label = "Scenarios", href = "/scheduling/builder", current = false)
    `,
    extraCss = "/css/master_grid.css",
    main = @`
        <div class="mg-page" data-fw-attendance="true">
            <div class="b3c-sr-only" role="status" aria-live="polite" data-fw-att-live></div>

            @if(notice != null && !notice.isBlank())
                <div class="mg-banner mg-banner--ok" role="status">
                    <div class="mg-banner__body"><p class="mg-banner__title">${notice}</p></div>
                </div>
            @endif
            @if(error != null && !error.isBlank())
                <div class="mg-banner mg-banner--danger" role="alert">
                    <div class="mg-banner__body"><p class="mg-banner__title">${error}</p></div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Session details">
                <div>
                    <dt>Session date</dt>
                    <dd class="b3c-num">${off.sessionDate().toString()}</dd>
                </div>
                <div>
                    <dt>Period &amp; room</dt>
                    <dd class="b3c-num">${off.periodCode()} · ${off.room() != null ? off.room() : "—"}</dd>
                </div>
                <div class="mg-fig--solver">
                    <dt>Seat load</dt>
                    <dd class="b3c-num">${off.enrolledCount()} / ${off.maxSeats()}</dd>
                </div>
                <div class="mg-fig--ok">
                    <dt>Host</dt>
                    <dd>${off.hostName()}</dd>
                </div>
            </dl>

            <form method="post" action="/scheduling/flex-win/offerings/${off.id()}/attendance">
                @template.layout.csrf()

                <div class="fw-att-bar" role="region" aria-label="Live roll-call summary">
                    <div class="fw-att-bar__metrics">
                        <div class="fw-metric">
                            <span class="fw-metric__label">Roster</span>
                            <span class="fw-metric__val" data-fw-count="total">${roster.size()}</span>
                        </div>
                        <div class="fw-metric fw-metric--present">
                            <span class="fw-metric__label">Present</span>
                            <span class="fw-metric__val" data-fw-count="present">${off.presentCount()}</span>
                        </div>
                        <div class="fw-metric fw-metric--absent">
                            <span class="fw-metric__label">Absent</span>
                            <span class="fw-metric__val" data-fw-count="absent">${off.absentCount()}</span>
                        </div>
                        <div class="fw-metric fw-metric--tardy">
                            <span class="fw-metric__label">Tardy</span>
                            <span class="fw-metric__val" data-fw-count="tardy">${off.tardyCount()}</span>
                        </div>
                        <div class="fw-metric">
                            <span class="fw-metric__label">Unmarked</span>
                            <span class="fw-metric__val" data-fw-count="unmarked">${off.unmarkedCount()}</span>
                        </div>
                    </div>

                    @if(!cancelled && !roster.isEmpty())
                        <div class="mg-toolbar__group">
                            <button type="button" class="app-button app-button--standard" data-fw-mark-all-present="true">
                                Mark all present
                            </button>
                            <button type="submit" class="app-button app-button--main">Save roll-call</button>
                        </div>
                    @endif
                </div>

                <section class="b3c-box b3c-box--flush" aria-labelledby="fw-roster-head">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="fw-roster-head">Session roster (<span class="b3c-num">${roster.size()}</span>)</h2>
                        <span class="b3c-box__meta">Single-click P / A / T or press P, A, T on a focused row</span>
                    </div>

                    @if(roster.isEmpty())
                        <p class="b3c-box__empty">No students are signed up for this Flex/WIN session yet.</p>
                    @else
                        <div class="fw-att-roster">
                            <div class="fw-att-head" aria-hidden="true">
                                <span>Student</span>
                                <span>Assignment source</span>
                                <span>Attendance (P / A / T)</span>
                            </div>

                            @for(var row : roster)
                                !{
                                    String sourceClass = "counselor_mandate".equals(row.assignmentSource())
                                            ? "fw-badge--mandate"
                                            : ("teacher_request".equals(row.assignmentSource())
                                                    ? "fw-badge--teacher"
                                                    : "fw-badge--choice");
                                    String sourceLabel = "counselor_mandate".equals(row.assignmentSource())
                                            ? "Counselor mandate"
                                            : ("teacher_request".equals(row.assignmentSource())
                                                    ? "Teacher request"
                                                    : "Student choice");
                                }
                                <div class="fw-att-row" data-fw-att-row="true" data-student-id="${row.studentId()}">
                                    <div class="fw-student">
                                        <span class="fw-student__name" data-pii-blur>${row.studentDisplayName()}</span>
                                        <span class="fw-student__meta" data-pii-blur>ID ${row.studentSisId()} · Grade ${row.gradeLevel()}</span>
                                    </div>

                                    <div>
                                        <span class="fw-badge ${sourceClass}">${sourceLabel}</span>
                                    </div>

                                    <div class="fw-chips" role="radiogroup" aria-label="Attendance status">
                                        <label class="fw-chip" data-fw-status="present">
                                            <input type="radio"
                                                   name="status[${row.studentId()}]"
                                                   value="present"
                                                   data-fw-att-radio="true"
                                                   checked="${"present".equalsIgnoreCase(row.attendanceStatus())}"
                                                   disabled="${cancelled}">
                                            <span class="fw-chip__face">P<span class="b3c-sr-only"> Present</span></span>
                                        </label>
                                        <label class="fw-chip" data-fw-status="absent">
                                            <input type="radio"
                                                   name="status[${row.studentId()}]"
                                                   value="absent"
                                                   data-fw-att-radio="true"
                                                   checked="${"absent".equalsIgnoreCase(row.attendanceStatus())}"
                                                   disabled="${cancelled}">
                                            <span class="fw-chip__face">A<span class="b3c-sr-only"> Absent</span></span>
                                        </label>
                                        <label class="fw-chip" data-fw-status="tardy">
                                            <input type="radio"
                                                   name="status[${row.studentId()}]"
                                                   value="tardy"
                                                   data-fw-att-radio="true"
                                                   checked="${"tardy".equalsIgnoreCase(row.attendanceStatus())}"
                                                   disabled="${cancelled}">
                                            <span class="fw-chip__face">T<span class="b3c-sr-only"> Tardy</span></span>
                                        </label>
                                    </div>
                                </div>
                            @endfor
                        </div>

                        @if(!cancelled)
                            <div class="fw-att-footer">
                                <span class="b3c-quiet">Every roll-call update is recorded with actor audit provenance.</span>
                                <button type="submit" class="app-button app-button--main">Save roll-call</button>
                            </div>
                        @endif
                    @endif
                </section>
            </form>

            @if(!cancelled && !schoolStudents.isEmpty())
                <section class="b3c-box" aria-labelledby="fw-quick-add-head">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="fw-quick-add-head">Assign or mandate additional student</h2>
                    </div>
                    <div class="b3c-box__body">
                        <form method="post" action="/scheduling/flex-win/offerings/${off.id()}/signup" class="mg-form-grid">
                            @template.layout.csrf()
                            <input type="hidden" name="returnTo" value="attendance">
                            <div class="mg-field">
                                <label for="fw-att-add-student">Student</label>
                                <select id="fw-att-add-student" name="studentId" data-pii-blur required>
                                    @for(var st : schoolStudents)
                                        <option value="${st.id()}">${st.displayName()} · Gr ${st.gradeLevel()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="mg-field">
                                <label for="fw-att-add-source">Priority</label>
                                <select id="fw-att-add-source" name="assignmentSource" required>
                                    <option value="student_choice">Student choice</option>
                                    <option value="teacher_request">Teacher request</option>
                                    <option value="counselor_mandate">Counselor mandate</option>
                                </select>
                            </div>
                            <div class="mg-field mg-field--end">
                                <button type="submit" class="app-button app-button--standard">Add to roster</button>
                            </div>
                        </form>
                    </div>
                </section>
            @endif
        </div>
        <script src="${org.hydrogen.web.ui.AssetManifest.url("/js/islands/master_grid.js")}" defer nonce="${TemplateSecurity.cspNonce()}"></script>
    `
)
