@import java.util.List
@import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.CourseOption
@import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.PeriodOption
@import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.ScenarioDetail
@import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.TeacherOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param ScenarioDetail detail
@param List<CourseOption> courses
@param List<PeriodOption> periods
@param List<TeacherOption> teachers
@param String defaultStartDate
@param String notice
@param String error
!{var s = detail.summary();}
!{var report = detail.conflictReport();}
!{boolean isDraft = "draft".equals(s.status());}
@template.layout.b3c_shell(
    pageTitle = "Schedule Scenario · " + s.name(),
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Scheduling",
    stepper = @`<span class="sb-badge sb-badge--${s.status()}">${s.status()}</span>`,
    heading = s.name(),
    headerActions = @`
        <a class="app-button app-button--standard" href="/scheduling/builder">All scenarios</a>
        @if(detail.canEdit() && isDraft)
            <form method="post" action="/scheduling/builder/scenarios/${s.id()}/load" class="sb-inline-form">
                @template.layout.csrf()
                <button type="submit" class="app-button app-button--main">Run auto-loader</button>
            </form>
        @endif
    `,
    pivots = @`
        @template.layout.pivot(label = "Scenarios", href = "/scheduling/builder", current = true)
        @template.layout.pivot(label = "Course requests", href = "/scheduling/builder/requests", current = false)
        @template.layout.pivot(label = "Live sections", href = "/scheduling", current = false)
    `,
    main = @`
        <link rel="stylesheet" href="/css/schedulebuilder.css">
        @if(notice != null && !notice.isBlank())
            <div class="sb-banner sb-banner--ok" role="status">${notice}</div>
        @endif
        @if(error != null && !error.isBlank())
            <div class="sb-banner sb-banner--danger" role="alert">${error}</div>
        @endif

        <dl class="b3c-figures" aria-label="Scenario metrics">
            <div>
                <dt>Draft sections</dt>
                <dd class="b3c-num">${detail.sections().size()}</dd>
            </div>
            <div class="sb-fig--ok">
                <dt>Placement rate</dt>
                <dd class="b3c-num">${s.placementRatePct() != null ? s.placementRatePct().toPlainString() + "%" : "—"}</dd>
            </div>
            <div class="sb-fig--warn">
                <dt>Singletons / Doubletons</dt>
                <dd class="b3c-num">${report.singletonCount()} / ${report.doubletonCount()}</dd>
            </div>
            <div class="${report.resourceCollisions().isEmpty() ? "sb-fig--ok" : "sb-fig--danger"}">
                <dt>Collisions</dt>
                <dd class="b3c-num">${report.resourceCollisions().size()}</dd>
            </div>
        </dl>

        @if(!report.resourceCollisions().isEmpty())
            <div class="sb-banner sb-banner--danger" role="alert">
                <strong>Schedule collisions detected (<span class="b3c-num">${report.resourceCollisions().size()}</span>):</strong>
                <ul class="sb-banner__list">
                    @for(var col : report.resourceCollisions())
                        <li><strong>[${col.kind()}]</strong> ${col.detail()}</li>
                    @endfor
                </ul>
            </div>
        @endif

        @if(detail.canEdit() && isDraft)
            <div class="sb-grid-2">
                <section class="b3c-box" aria-labelledby="sb-add-sec">
                    <div class="b3c-box__head"><h2 class="b3c-box__title" id="sb-add-sec">Add draft section</h2></div>
                    <div class="b3c-box__body">
                        <form method="post" action="/scheduling/builder/scenarios/${s.id()}/sections" class="sb-form-grid">
                            @template.layout.csrf()
                            <div class="sb-field">
                                <label for="sec-course">Course</label>
                                <select id="sec-course" name="courseId" required>
                                    @for(var c : courses)
                                        <option value="${c.id()}">${c.courseCode()} · ${c.title()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="sb-field">
                                <label for="sec-num">Section #</label>
                                <input id="sec-num" name="sectionNumber" type="text" required maxlength="24" placeholder="01">
                            </div>
                            <div class="sb-field">
                                <label for="sec-period">Bell period</label>
                                <select id="sec-period" name="bellPeriodId" required>
                                    @for(var p : periods)
                                        <option value="${p.id()}">${p.code()} · ${p.name()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="sb-field">
                                <label for="sec-day">Rotation day</label>
                                <select id="sec-day" name="rotationDayCode">
                                    <option value="">Daily</option>
                                    <option value="A">Day A</option>
                                    <option value="B">Day B</option>
                                </select>
                            </div>
                            <div class="sb-field">
                                <label for="sec-teacher">Teacher</label>
                                <select id="sec-teacher" name="teacherUserId">
                                    <option value="">Unassigned</option>
                                    @for(var t : teachers)
                                        <option value="${t.id()}">${t.displayName()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="sb-field">
                                <label for="sec-room">Room</label>
                                <input id="sec-room" name="room" type="text" maxlength="40" placeholder="204">
                            </div>
                            <div class="sb-field">
                                <label for="sec-seats">Max seats</label>
                                <input id="sec-seats" name="maxSeats" type="number" min="1" max="200" value="28" required>
                            </div>
                            <div class="sb-field sb-field--end">
                                <button type="submit" class="app-button app-button--main">Add section</button>
                            </div>
                        </form>
                    </div>
                </section>

                <section class="b3c-box" aria-labelledby="sb-publish-head">
                    <div class="b3c-box__head"><h2 class="b3c-box__title" id="sb-publish-head">Publish to live master schedule</h2></div>
                    <div class="b3c-box__body">
                        <p class="b3c-note">Publishing atomically promotes all draft sections, teacher assignments, and loaded student seats into the live master schedule and locks this scenario.</p>
                        <form method="post" action="/scheduling/builder/scenarios/${s.id()}/publish" class="sb-actions sb-actions--end">
                            @template.layout.csrf()
                            <div class="sb-field">
                                <label for="pub-start">Effective start date</label>
                                <input id="pub-start" name="startDate" type="date" value="${defaultStartDate}" required>
                            </div>
                            <button type="submit" class="app-button app-button--main">Publish scenario</button>
                        </form>
                    </div>
                </section>
            </div>
        @endif

        <section class="b3c-box b3c-box--flush" aria-labelledby="sb-sec-table">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="sb-sec-table">Draft sections (<span class="b3c-num">${detail.sections().size()}</span>)</h2>
                <span class="b3c-box__meta">${s.schoolName()} · <span class="b3c-num">${s.schoolYearName()}</span></span>
            </div>
            @if(detail.sections().isEmpty())
                <p class="b3c-box__empty">No draft sections yet. Add sections above to build this scenario.</p>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Draft sections in this scenario</caption>
                        <thead>
                            <tr>
                                <th scope="col">Period</th>
                                <th scope="col">Days</th>
                                <th scope="col">Course</th>
                                <th scope="col">Section</th>
                                <th scope="col">Teacher</th>
                                <th scope="col">Room</th>
                                <th scope="col" class="b3c-table-wide__num">Seat load</th>
                                @if(detail.canEdit() && isDraft)<th scope="col" class="b3c-table-wide__actions">Action</th>@endif
                            </tr>
                        </thead>
                        <tbody>
                            @for(var sec : detail.sections())
                                <tr>
                                    <td class="b3c-num">${sec.periodCode()}</td>
                                    <td>${sec.dayDisplay()}</td>
                                    <td class="admin-list__name">${sec.courseCode()} <span class="b3c-quiet">· ${sec.courseTitle()}</span></td>
                                    <td class="b3c-num">${sec.sectionNumber()}</td>
                                    <td>${sec.teacherName() != null ? sec.teacherName() : "Unassigned"}</td>
                                    <td>${sec.room() != null ? sec.room() : "—"}</td>
                                    <td class="b3c-table-wide__num b3c-num">${sec.placedSeats()} / ${sec.maxSeats()}</td>
                                    @if(detail.canEdit() && isDraft)
                                        <td class="b3c-table-wide__actions">
                                            <form method="post" action="/scheduling/builder/scenarios/${s.id()}/sections/${sec.id()}/delete" class="sb-inline-form">
                                                @template.layout.csrf()
                                                <button type="submit" class="app-button app-button--danger app-button--text">Remove</button>
                                            </form>
                                        </td>
                                    @endif
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>

        <div class="sb-grid-2">
            <section class="b3c-box b3c-box--flush" aria-labelledby="sb-demand-head">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="sb-demand-head">Course demand &amp; singleton analysis</h2></div>
                @if(report.courseDemand().isEmpty())
                    <p class="b3c-box__empty">No course demand data yet. Add student course requests to analyze section needs.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Course demand and singleton analysis</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Course</th>
                                    <th scope="col" class="b3c-table-wide__num">Requests</th>
                                    <th scope="col" class="b3c-table-wide__num">Sections</th>
                                    <th scope="col" class="b3c-table-wide__num">Seats</th>
                                    <th scope="col">Class</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for(var d : report.courseDemand())
                                    <tr>
                                        <td class="admin-list__name">${d.courseCode()} <span class="b3c-quiet">· ${d.courseTitle()}</span></td>
                                        <td class="b3c-table-wide__num b3c-num">${d.primaryRequests()}@if(d.alternateRequests() > 0) (+${d.alternateRequests()} alt)@endif</td>
                                        <td class="b3c-table-wide__num b3c-num">${d.draftSectionCount()}</td>
                                        <td class="b3c-table-wide__num b3c-num">${d.totalSeats()}</td>
                                        <td><span class="sb-badge sb-badge--${d.offeringClass()}">${d.offeringClass()}</span></td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="sb-matrix-head">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="sb-matrix-head">Pairwise conflict matrix</h2></div>
                @if(report.conflicts().isEmpty())
                    <p class="b3c-box__empty">No multi-course student overlaps yet.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Pairwise conflict matrix</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Course A</th>
                                    <th scope="col">Course B</th>
                                    <th scope="col" class="b3c-table-wide__num">Shared students</th>
                                    <th scope="col">Flag</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for(var pair : report.conflicts())
                                    <tr>
                                        <td><strong>${pair.courseACode()}</strong> (${pair.courseAClass()})</td>
                                        <td><strong>${pair.courseBCode()}</strong> (${pair.courseBClass()})</td>
                                        <td class="b3c-table-wide__num b3c-num">${pair.sharedStudentCount()}</td>
                                        <td>
                                            @if(pair.hardSingletonCollision())
                                                <span class="sb-badge sb-badge--singleton">Singleton collision</span>
                                            @else
                                                <span class="sb-badge">Monitor</span>
                                            @endif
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
