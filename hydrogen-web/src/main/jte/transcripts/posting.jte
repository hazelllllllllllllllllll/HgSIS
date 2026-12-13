@import java.util.List
@import org.hydrogen.domain.grading.transcript.GradingPeriodPostingRow
@import org.hydrogen.domain.grading.transcript.TermMarkPostingRow
@import org.hydrogen.domain.roles.SchoolRef
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolRef> schools
@param Long selectedSchoolId
@param Long selectedGradingPeriodId
@param List<GradingPeriodPostingRow> periods
@param List<TermMarkPostingRow> termMarks
@param boolean canWriteSelectedSchool
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Term Marks Posting & Unlock",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Gradebook",
    heading = "Term Marks Posting & Controlled Unlock",
    stepper = @`<a class="b3c-step" href="/students">Students</a>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item is-active" href="/transcripts/posting" aria-current="page">Term Marks Posting</a></li>
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
            @if (notice != null && !notice.isBlank())
                <div class="sx-notice" role="status">${notice}</div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            @if (schools.size() > 1)
                <form class="sx-search" method="get" action="/transcripts/posting">
                    <div class="sx-field">
                        <label for="posting-school">School</label>
                        <select id="posting-school" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <button type="submit" class="sx-button sx-button-quiet">Switch School</button>
                </form>
            @endif

            <div class="b3c-sec-head">
                <span>Grading Periods</span>
                <span class="b3c-sec-meta">${periods.size()} period(s)</span>
            </div>
            @if (periods.isEmpty())
                <p class="b3c-note">No grading periods are configured for the selected school.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <thead>
                            <tr>
                                <th scope="col">Year / Period</th>
                                <th scope="col">School</th>
                                <th scope="col">Dates</th>
                                <th scope="col">Ready Marks</th>
                                <th scope="col">Posted Marks</th>
                                <th scope="col">Status</th>
                                <th scope="col">Actions</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var p : periods)
                                <tr>
                                    <td>
                                        <strong>${p.code()}</strong> · ${p.name()}
                                        <div class="sx-hint">${p.schoolYearName()}</div>
                                    </td>
                                    <td>${p.schoolName()}</td>
                                    <td class="b3c-num">${p.startsOn() != null ? p.startsOn().toString() : "—"} – ${p.endsOn() != null ? p.endsOn().toString() : "—"}</td>
                                    <td class="b3c-num">${p.readyMarkCount()}</td>
                                    <td class="b3c-num">${p.postedMarkCount()}</td>
                                    <td>
                                        <span class="b3c-flag@if (!"posted".equalsIgnoreCase(p.status())) b3c-flag-warn@endif">${p.status()}</span>
                                        @if (p.unlockReason() != null)
                                            <div class="sx-hint">Last unlock: ${p.unlockReason()}</div>
                                        @endif
                                    </td>
                                    <td>
                                        @if (p.canWrite())
                                            <form class="sx-inline" method="post" action="/transcripts/posting">
                                                @template.layout.csrf()
                                                <input type="hidden" name="action" value="post">
                                                <input type="hidden" name="schoolId" value="${p.schoolId()}">
                                                <input type="hidden" name="gradingPeriodId" value="${p.gradingPeriodId()}">
                                                <button type="submit" class="sx-button">@template.layout.icon(name = "assignment_turned_in")Post Term Marks</button>
                                            </form>
                                            <a class="sx-button sx-button-quiet" href="/transcripts/posting?schoolId=${p.schoolId()}&amp;gradingPeriodId=${p.gradingPeriodId()}">View Marks</a>
                                        @else
                                            <a class="sx-button sx-button-quiet" href="/transcripts/posting?schoolId=${p.schoolId()}&amp;gradingPeriodId=${p.gradingPeriodId()}">Inspect</a>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif

            <div class="b3c-sec-head">
                <span>Term Marks</span>
                <span class="b3c-sec-meta">${termMarks.size()} mark(s)</span>
            </div>
            @if (termMarks.isEmpty())
                <p class="b3c-note">No term marks found for the current selection.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">Course</th>
                                <th scope="col">Period</th>
                                <th scope="col">Grade</th>
                                <th scope="col">Credits</th>
                                <th scope="col">Status</th>
                                @if (canWriteSelectedSchool)
                                    <th scope="col">Controlled Unlock</th>
                                @endif
                            </tr>
                        </thead>
                        <tbody>
                            @for (var tm : termMarks)
                                <tr>
                                    <td>
                                        <a class="sx-link" href="/students/${tm.studentId()}/transcript"><span data-pii-blur>${tm.studentName()}</span></a>
                                        <div class="sx-hint">ID <span class="b3c-num" data-pii-blur>${tm.sisId()}</span></div>
                                    </td>
                                    <td><strong>${tm.courseCode()}</strong> · ${tm.courseTitle()}</td>
                                    <td>${tm.gradingPeriodName()}</td>
                                    <td class="b3c-num">
                                        <strong>${tm.letterGrade() != null ? tm.letterGrade() : "—"}</strong>
                                        @if (tm.percentage() != null)
                                            <span class="sx-hint">(${tm.percentage().toPlainString()}%)</span>
                                        @endif
                                    </td>
                                    <td class="b3c-num">${tm.creditsAttempted().toPlainString()} / ${tm.creditsEarned().toPlainString()}</td>
                                    <td>
                                        <span class="b3c-flag@if (!"posted".equalsIgnoreCase(tm.status())) b3c-flag-warn@endif">${tm.status()}</span>
                                        @if (tm.transcriptAmended())
                                            <span class="b3c-flag b3c-flag-warn">Amended</span>
                                        @endif
                                    </td>
                                    @if (canWriteSelectedSchool)
                                        <td>
                                            @if ("posted".equalsIgnoreCase(tm.status()))
                                                <details class="sx-details">
                                                    <summary>@template.layout.icon(name = "lock")Unlock</summary>
                                                    <form class="sx-form" method="post" action="/transcripts/posting">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="action" value="unlock">
                                                        <input type="hidden" name="schoolId" value="${tm.schoolId()}">
                                                        <input type="hidden" name="gradingPeriodId" value="${tm.gradingPeriodId()}">
                                                        <input type="hidden" name="termMarkId" value="${tm.id()}">
                                                        <div class="sx-field sx-span">
                                                            <label for="unlock-reason-${tm.id()}">Unlock Reason <span class="sx-req">(required)</span></label>
                                                            <input id="unlock-reason-${tm.id()}" type="text" name="reason" maxlength="500" required placeholder="Document why this posted mark is being unlocked">
                                                        </div>
                                                        <div class="sx-actions">
                                                            <button type="submit" class="sx-button">Confirm Unlock</button>
                                                        </div>
                                                    </form>
                                                </details>
                                            @else
                                                <span class="sx-hint">Ready to post</span>
                                            @endif
                                        </td>
                                    @endif
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </div>
    `,
    rail = @`
        <a class="b3c-primary sx-rail-primary" href="/students">Student Search</a>
        <h2 class="b3c-act-head">Posting Controls</h2>
        <ul class="b3c-act-list">
            <li><a class="b3c-act-link" href="/transcripts/posting">@template.layout.icon(name = "replay")Refresh Posting Queue</a></li>
        </ul>
    `
)
