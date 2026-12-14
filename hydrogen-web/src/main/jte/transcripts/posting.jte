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
<%-- The term marks posting desk: a school switch, the grading periods with their one main action per row, and the term
     marks with the controlled unlock. Every form, action value and field name is unchanged. --%>
@template.layout.b3c_shell(
    pageTitle = "Term Marks Posting & Unlock",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Gradebook",
    heading = "Term marks posting",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${periods.size()}</b> period(s) · <b class="b3c-num">${termMarks.size()}</b> mark(s)</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/students">Student search</a>`,
    pivots = @`
        @template.layout.pivot(label = "Term marks posting", href = "/transcripts/posting", current = true)
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/transcripts.css">
        <div class="tx-page">
            @if (notice != null && !notice.isBlank())
                <div class="sx-notice" role="status">${notice}</div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            @if (schools.size() > 1)
                <form class="b3c-filter" method="get" action="/transcripts/posting" role="search" aria-label="Switch school">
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

            <section class="b3c-box b3c-box--flush" aria-labelledby="periods-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="periods-title">Grading periods</h2><span class="b3c-box__meta b3c-num">${periods.size()} period(s)</span></div>
                @if (periods.isEmpty())
                    <p class="b3c-box__empty">No grading periods are configured for the selected school.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Grading periods and posting status</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Year / Period</th>
                                    <th scope="col">School</th>
                                    <th scope="col">Dates</th>
                                    <th scope="col" class="b3c-table-wide__num">Ready Marks</th>
                                    <th scope="col" class="b3c-table-wide__num">Posted Marks</th>
                                    <th scope="col">Status</th>
                                    <th scope="col"><span class="b3c-sr-only">Actions</span></th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var p : periods)
                                    <tr>
                                        <td class="admin-list__name">
                                            ${p.code()} <span class="b3c-quiet">· ${p.name()}</span>
                                            <span class="tx-hint">${p.schoolYearName()}</span>
                                        </td>
                                        <td>${p.schoolName()}</td>
                                        <td class="b3c-num">${p.startsOn() != null ? p.startsOn().toString() : "—"} – ${p.endsOn() != null ? p.endsOn().toString() : "—"}</td>
                                        <td class="b3c-table-wide__num b3c-num">${p.readyMarkCount()}</td>
                                        <td class="b3c-table-wide__num b3c-num">${p.postedMarkCount()}</td>
                                        <td>
                                            @if ("posted".equalsIgnoreCase(p.status()))
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")${p.status()}</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">${p.status()}</span>
                                            @endif
                                            @if (p.unlockReason() != null)
                                                <span class="tx-hint">Last unlock: ${p.unlockReason()}</span>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            @if (p.canWrite())
                                                <a class="sx-button sx-button-quiet" href="/transcripts/posting?schoolId=${p.schoolId()}&amp;gradingPeriodId=${p.gradingPeriodId()}">View Marks</a>
                                                <form class="sx-inline" method="post" action="/transcripts/posting">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="action" value="post">
                                                    <input type="hidden" name="schoolId" value="${p.schoolId()}">
                                                    <input type="hidden" name="gradingPeriodId" value="${p.gradingPeriodId()}">
                                                    <button type="submit" class="sx-button">@template.layout.icon(name = "check")Post Term Marks</button>
                                                </form>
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
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="marks-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="marks-title">Term marks</h2><span class="b3c-box__meta b3c-num">${termMarks.size()} mark(s)</span></div>
                @if (termMarks.isEmpty())
                    <p class="b3c-box__empty">No term marks found for the current selection.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Term marks for the selected grading period</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Course</th>
                                    <th scope="col">Period</th>
                                    <th scope="col" class="b3c-table-wide__num">Grade</th>
                                    <th scope="col" class="b3c-table-wide__num">Credits</th>
                                    <th scope="col">Status</th>
                                    @if (canWriteSelectedSchool)
                                        <th scope="col">Controlled Unlock</th>
                                    @endif
                                </tr>
                            </thead>
                            <tbody>
                                @for (var tm : termMarks)
                                    <tr>
                                        <td class="admin-list__name">
                                            <a class="sx-link" href="/students/${tm.studentId()}/transcript"><span data-pii-blur>${tm.studentName()}</span></a>
                                            <span class="tx-hint">ID <span class="b3c-num" data-pii-blur>${tm.sisId()}</span></span>
                                        </td>
                                        <td>${tm.courseCode()} <span class="b3c-quiet">· ${tm.courseTitle()}</span></td>
                                        <td>${tm.gradingPeriodName()}</td>
                                        <td class="b3c-table-wide__num b3c-num">
                                            <strong>${tm.letterGrade() != null ? tm.letterGrade() : "—"}</strong>
                                            @if (tm.percentage() != null)
                                                <span class="tx-hint">(${tm.percentage().toPlainString()}%)</span>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__num b3c-num">${tm.creditsAttempted().toPlainString()} / ${tm.creditsEarned().toPlainString()}</td>
                                        <td>
                                            @if ("posted".equalsIgnoreCase(tm.status()))
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "lock")${tm.status()}</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">${tm.status()}</span>
                                            @endif
                                            @if (tm.transcriptAmended())
                                                <span class="b3c-chip b3c-chip--warn">Amended</span>
                                            @endif
                                        </td>
                                        @if (canWriteSelectedSchool)
                                            <td>
                                                @if ("posted".equalsIgnoreCase(tm.status()))
                                                    <details class="sx-details tx-amend">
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
                                                    <span class="tx-hint">Ready to post</span>
                                                @endif
                                            </td>
                                        @endif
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
