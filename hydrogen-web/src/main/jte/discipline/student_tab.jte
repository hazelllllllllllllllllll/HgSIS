@import org.hydrogen.domain.discipline.DisciplineModels.StudentDisciplineSummary
@import org.hydrogen.domain.enrollment.Student
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param StudentDisciplineSummary summary
@param boolean canManage
@template.layout.b3c_shell(
    pageTitle = "Student record · Discipline",
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    extraCss = "/css/students.css,/css/discipline.css",
    stepper = @`<a class="b3c-step" href="/students/${student.id()}/record">‹ Student Record</a>`,
    recordHeader = @`
        @template.layout.student_header(
            displayName = student.displayName(),
            generationCode = student.generationCode(),
            sisId = student.sisId(),
            stateId = student.stateStudentId(),
            gradeLevel = student.gradeLevel(),
            schoolName = student.schoolName(),
            status = student.status(),
            statusLabel = student.statusLabel(),
            preferredName = student.preferredFirstName(),
            compact = true,
            actions = @`
                @if (canManage)
                    <a class="app-button app-button--main" href="/discipline/new?studentId=${student.id()}">@template.layout.icon(name = "add")Log incident</a>
                @endif
            `
        )
    `,
    pivots = @`@template.layout.student_pivots(studentId = student.id(), current = "discipline")`,
    main = @`
        <div class="disc-page">
            @if (summary.ideaMdrThresholdReached())
                <div class="disc-alert" role="alert">
                    <p class="disc-alert__title">IDEA 10-day removal threshold reached (<span class="b3c-num">${summary.cumulativeRemovalDaysYtd().toPlainString()}</span> days YTD)</p>
                    <p>This student has an active ${summary.activePlanType().toUpperCase()} plan. A Manifestation Determination Review is required under 34 CFR 300.530.</p>
                </div>
            @elseif (summary.approachingMdrThreshold())
                <div class="disc-alert disc-alert--warn" role="status">
                    <p class="disc-alert__title">Approaching IDEA 10-day threshold (<span class="b3c-num">${summary.cumulativeRemovalDaysYtd().toPlainString()} / 10.00</span> days YTD)</p>
                    <p>This student has an active ${summary.activePlanType().toUpperCase()} plan. Coordinate early behavioral interventions with the IEP/504 team.</p>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Student discipline summary">
                <div><dt>Incidents</dt><dd class="b3c-num">${summary.incidents().size()}</dd></div>
                <div><dt>Removal days (${summary.schoolYearName()})</dt><dd class="b3c-num">${summary.cumulativeRemovalDaysYtd().toPlainString()}</dd></div>
                <div>
                    <dt>Support plan</dt>
                    <dd>
                        @if (summary.hasActiveSupportPlan())
                            <span class="b3c-chip b3c-chip--plan">Active ${summary.activePlanType().toUpperCase()}</span>
                        @else
                            <span class="b3c-quiet">None</span>
                        @endif
                    </dd>
                </div>
                <div class="${summary.openMdrCount() > 0 ? "disc-fig--danger" : "disc-fig--ok"}"><dt>Open IDEA MDRs</dt><dd class="b3c-num">${summary.openMdrCount()}</dd></div>
            </dl>

            @if (summary.hasActiveSupportPlan())
                <section class="b3c-box" aria-label="IDEA 10-day cumulative removal tracker">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title">IDEA 10-day removal tracker</h2>
                        <span class="b3c-box__meta b3c-num">${summary.cumulativeRemovalDaysYtd().toPlainString()} / 10.00 days</span>
                    </div>
                    <progress class="disc-meter${summary.ideaMdrThresholdReached() ? " disc-meter--alert" : (summary.approachingMdrThreshold() ? " disc-meter--warn" : "")}"
                              max="10" value="${Math.min(summary.cumulativeRemovalDaysYtd().doubleValue(), 10.0)}"
                              aria-label="Cumulative removal days out of 10"></progress>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="stu-disc-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="stu-disc-title">Discipline history</h2>
                    <span class="b3c-box__meta b3c-num">${summary.incidents().size()} ${summary.incidents().size() == 1 ? "incident" : "incidents"}</span>
                </div>
                @if (summary.incidents().isEmpty())
                    <p class="b3c-box__empty">No discipline incidents recorded for this student.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Student discipline history">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Student discipline history</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Incident</th>
                                    <th scope="col">Date</th>
                                    <th scope="col">Behavior / Location</th>
                                    <th scope="col">Role</th>
                                    <th scope="col">Actions</th>
                                    <th scope="col">Status</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var entry : summary.incidents())
                                    <tr>
                                        <td class="admin-list__name b3c-num"><a href="/discipline/${entry.incidentId()}">${entry.incidentNumber()}</a></td>
                                        <td class="b3c-num">${entry.occurredOn().toString()}</td>
                                        <td>
                                            <strong>${entry.behaviorLabel()}</strong>
                                            <span class="b3c-quiet"> · ${entry.locationLabel()}</span>
                                        </td>
                                        <td><span class="b3c-chip">${entry.roleLabel()}</span></td>
                                        <td>
                                            @if (entry.actions().isEmpty())
                                                <span class="b3c-quiet">None recorded</span>
                                            @else
                                                @for (var a : entry.actions())
                                                    <div>${a.actionTypeLabel()}@if (a.removalDays().signum() > 0) (<span class="b3c-num">${a.removalDays().toPlainString()} d</span>)@endif</div>
                                                @endfor
                                            @endif
                                        </td>
                                        <td>
                                            <span class="b3c-chip">${entry.statusLabel()}</span>
                                            @if (entry.parentNotified())
                                                <span class="b3c-chip b3c-chip--ok">Family notified</span>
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
