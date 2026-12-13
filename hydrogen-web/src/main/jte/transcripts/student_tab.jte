@import java.util.List
@import org.hydrogen.domain.enrollment.Student
@import org.hydrogen.domain.grading.transcript.TranscriptAmendmentRecord
@import org.hydrogen.domain.grading.transcript.TranscriptEntryRecord
@import org.hydrogen.domain.grading.transcript.TranscriptSummary
@import org.hydrogen.spi.grading.GraduationAudit
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param TranscriptSummary summary
@param boolean canAmend
@param boolean canDownloadOfficial
@param boolean canViewPosting
@param String notice = null
@param String error = null
@param Long failedAmendEntryId = null
@template.layout.b3c_shell(
    pageTitle = "Transcript · " + student.displayName(),
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    stepper = @`<a class="b3c-step" href="/students/${student.id()}/record">‹ Student Record</a>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item" href="/students/${student.id()}/record">General / Summary</a></li>
            <li><a class="b3c-tree-item" href="/students/${student.id()}/guardians">Family &amp; Contacts</a></li>
            <li><a class="b3c-tree-item" href="/students/${student.id()}/enrollments">Enrollment &amp; FTE</a></li>
            <li><a class="b3c-tree-item" href="/students/${student.id()}/schedule">Schedule</a></li>
            <li><a class="b3c-tree-item" href="/students/${student.id()}/attendance">Attendance</a></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Current Grades</span></li>
            <li><a class="b3c-tree-item is-active" href="/students/${student.id()}/transcript" aria-current="page">Transcript</a></li>
            <li><span class="b3c-tree-item" aria-disabled="true">IEP / 504 Plan</span></li>
            <li><span class="b3c-tree-item" aria-disabled="true">Outreach Log</span></li>
            <li><a class="b3c-tree-item" href="/students/${student.id()}/history">Change History</a></li>
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
            @template.layout.student_header(
                displayName = student.displayName(),
                generationCode = student.generationCode(),
                sisId = student.sisId(),
                stateId = student.stateStudentId(),
                gradeLevel = student.gradeLevel(),
                schoolName = student.schoolName(),
                status = student.status(),
                statusLabel = student.statusLabel()
            )

            @if (notice != null && !notice.isBlank())
                <div class="sx-notice" role="status">${notice}</div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            <div class="b3c-sec-head">
                <span>Cumulative GPA &amp; Credit Summary</span>
                <span class="b3c-sec-meta">Exact decimal calculation · ${summary.gpa().entryCount()} recorded HS course(s)</span>
            </div>
            <div class="sx-table-wrap">
                <table class="b3c-table">
                    <thead>
                        <tr>
                            <th scope="col">Unweighted GPA</th>
                            <th scope="col">Weighted GPA</th>
                            <th scope="col">Credits Attempted</th>
                            <th scope="col">Credits Earned</th>
                            <th scope="col">MMC Status</th>
                        </tr>
                    </thead>
                    <tbody>
                        <tr>
                            <td class="b3c-num"><strong>@if (summary.gpa().unweightedGpa() != null)${summary.gpa().unweightedGpa().toPlainString()}@else N/A@endif</strong></td>
                            <td class="b3c-num"><strong>@if (summary.gpa().weightedGpa() != null)${summary.gpa().weightedGpa().toPlainString()}@else N/A@endif</strong></td>
                            <td class="b3c-num">${summary.gpa().creditsAttempted().toPlainString()}</td>
                            <td class="b3c-num">${summary.gpa().creditsEarned().toPlainString()}</td>
                            <td>
                                <span class="b3c-flag@if (GraduationAudit.Status.ACTION_NEEDED.equals(summary.mmcAudit().status()) || GraduationAudit.Status.BEHIND.equals(summary.mmcAudit().status())) b3c-flag-warn@endif">
                                    ${summary.mmcStatusLabel()} (${summary.mmcAudit().totalEarned().toPlainString()} / ${summary.mmcAudit().totalRequired().toPlainString()})
                                </span>
                            </td>
                        </tr>
                    </tbody>
                </table>
            </div>

            <div class="b3c-sec-head">
                <span>Michigan Merit Curriculum (8-Area Progress)</span>
                <span class="b3c-sec-meta">${summary.mmcAudit().totalEarned().toPlainString()} of ${summary.mmcAudit().totalRequired().toPlainString()} credits earned</span>
            </div>
            @if (!summary.mmcAudit().failedCourses().isEmpty())
                <div class="sx-warn" role="status">
                    Unrecovered failures: ${summary.mmcAudit().failedCourses().size()} course(s) need credit recovery.
                </div>
            @endif
            <div class="sx-table-wrap">
                <table class="b3c-table">
                    <thead>
                        <tr>
                            <th scope="col">Subject Area</th>
                            <th scope="col">Earned</th>
                            <th scope="col">Required</th>
                            <th scope="col">Remaining</th>
                            <th scope="col">Status</th>
                        </tr>
                    </thead>
                    <tbody>
                        @for (var area : summary.mmcAudit().areas())
                            <tr>
                                <td>${area.label()}</td>
                                <td class="b3c-num">${area.earned().toPlainString()}</td>
                                <td class="b3c-num">${area.required().toPlainString()}</td>
                                <td class="b3c-num">${area.remaining().toPlainString()}</td>
                                <td>
                                    <span class="b3c-flag@if (!area.met()) b3c-flag-warn@endif">
                                        @if (area.met())Met@else In Progress@endif
                                    </span>
                                </td>
                            </tr>
                        @endfor
                    </tbody>
                </table>
            </div>

            <div class="b3c-sec-head">
                <span>Academic Transcript Entries</span>
                <span class="b3c-sec-meta">${summary.entries().size()} chronological entry(ies)</span>
            </div>
            @if (summary.entries().isEmpty())
                <p class="b3c-note">No transcript entries have been posted for this student yet.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <thead>
                            <tr>
                                <th scope="col">Year / Term</th>
                                <th scope="col">Course</th>
                                <th scope="col">Level</th>
                                <th scope="col">Mark</th>
                                <th scope="col">GPA / Wtd</th>
                                <th scope="col">Credits (Att / Earn)</th>
                                <th scope="col">Status</th>
                                @if (canAmend)
                                    <th scope="col">Amend</th>
                                @endif
                            </tr>
                        </thead>
                        <tbody>
                            @for (var entry : summary.entries())
                                <tr>
                                    <td class="b3c-num">${entry.schoolYearName()} · ${entry.termLabel()}</td>
                                    <td>
                                        <strong>${entry.courseCode()}</strong> · ${entry.courseTitle()}
                                        @if (entry.subjectArea() != null)
                                            <div class="sx-hint">MMC: ${entry.subjectArea()}</div>
                                        @endif
                                    </td>
                                    <td>${entry.courseLevelLabel()}</td>
                                    <td class="b3c-num">
                                        <strong>${entry.letterGrade()}</strong>
                                        @if (entry.percentage() != null)
                                            <span class="sx-hint">(${entry.percentage().toPlainString()}%)</span>
                                        @endif
                                    </td>
                                    <td class="b3c-num">${entry.gpaPoints().toPlainString()} / ${entry.weightedGpaPoints().toPlainString()}</td>
                                    <td class="b3c-num">${entry.creditsAttempted().toPlainString()} / ${entry.creditsEarned().toPlainString()}</td>
                                    <td>
                                        <span class="b3c-flag@if (entry.amended()) b3c-flag-warn@endif">${entry.status()}</span>
                                        @if (entry.retakeExcludedFromCredit())
                                            <span class="b3c-flag">No dup cr.</span>
                                        @endif
                                        @if (entry.retakeExcludedFromGpa())
                                            <span class="b3c-flag">Excl. GPA</span>
                                        @endif
                                    </td>
                                    @if (canAmend)
                                        <td>
                                            <details class="sx-details" open="${failedAmendEntryId != null && failedAmendEntryId.longValue() == entry.id()}">
                                                <summary>@template.layout.icon(name = "edit")Amend</summary>
                                                <form class="sx-form" method="post" action="/students/${student.id()}/transcript/entries/${entry.id()}/amend">
                                                    @template.layout.csrf()
                                                    <div class="sx-field">
                                                        <label for="amend-grade-${entry.id()}">Letter Grade</label>
                                                        <input id="amend-grade-${entry.id()}" type="text" name="letterGrade" value="${entry.letterGrade()}" maxlength="10" required>
                                                    </div>
                                                    <div class="sx-field">
                                                        <label for="amend-pct-${entry.id()}">Percentage</label>
                                                        <input id="amend-pct-${entry.id()}" type="text" name="percentage" value="${entry.percentage() != null ? entry.percentage().toPlainString() : ""}">
                                                    </div>
                                                    <div class="sx-field">
                                                        <label for="amend-att-${entry.id()}">Credits Attempted</label>
                                                        <input id="amend-att-${entry.id()}" type="text" name="creditsAttempted" value="${entry.creditsAttempted().toPlainString()}">
                                                    </div>
                                                    <div class="sx-field">
                                                        <label for="amend-lvl-${entry.id()}">Course Level</label>
                                                        <select id="amend-lvl-${entry.id()}" name="courseLevel">
                                                            <option value="regular" selected="${"regular".equals(entry.courseLevel())}">Standard</option>
                                                            <option value="honors" selected="${"honors".equals(entry.courseLevel())}">Honors</option>
                                                            <option value="ap" selected="${"ap".equals(entry.courseLevel())}">AP</option>
                                                            <option value="ib" selected="${"ib".equals(entry.courseLevel())}">IB</option>
                                                            <option value="dual_enrollment" selected="${"dual_enrollment".equals(entry.courseLevel())}">Dual Enrollment</option>
                                                            <option value="credit_recovery" selected="${"credit_recovery".equals(entry.courseLevel())}">Credit Recovery</option>
                                                        </select>
                                                    </div>
                                                    <div class="sx-field sx-span">
                                                        <label for="amend-reason-${entry.id()}">Amendment Reason <span class="sx-req">(required)</span></label>
                                                        <input id="amend-reason-${entry.id()}" type="text" name="reason" maxlength="1000" required placeholder="Document why this official record is being amended">
                                                    </div>
                                                    <div class="sx-actions">
                                                        <button type="submit" class="sx-button">@template.layout.icon(name = "save")Record Amendment</button>
                                                    </div>
                                                </form>
                                            </details>
                                        </td>
                                    @endif
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif

            <div class="b3c-sec-head">
                <span>Append-Only Amendment History</span>
                <span class="b3c-sec-meta">${summary.amendments().size()} immutable audit entry(ies)</span>
            </div>
            @if (summary.amendments().isEmpty())
                <p class="b3c-note">No transcript amendments recorded for this student.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <thead>
                            <tr>
                                <th scope="col">Recorded</th>
                                <th scope="col">Course</th>
                                <th scope="col">Grade Change</th>
                                <th scope="col">Reason</th>
                                <th scope="col">Authorized By</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var am : summary.amendments())
                                <tr>
                                    <td class="b3c-num">${am.createdAt().toString()}</td>
                                    <td><strong>${am.courseCode()}</strong> · ${am.courseTitle()}</td>
                                    <td class="b3c-num">${am.previousLetterGrade()} → <strong>${am.newLetterGrade()}</strong></td>
                                    <td>${am.amendmentReason()}</td>
                                    <td>${am.approvedByName() != null ? am.approvedByName() : "—"}</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </div>
    `,
    rail = @`
        <a class="b3c-primary sx-rail-primary" href="/students/${student.id()}/record">Back to Record</a>
        <h2 class="b3c-act-head">Documents</h2>
        <ul class="b3c-act-list">
            @if (canDownloadOfficial)
                <li><a class="b3c-act-link" href="/students/${student.id()}/transcript/pdf?official=true">@template.layout.icon(name = "picture_as_pdf")Official Transcript PDF</a></li>
            @endif
            <li><a class="b3c-act-link" href="/students/${student.id()}/transcript/pdf?official=false">@template.layout.icon(name = "description")Unofficial Transcript PDF</a></li>
            <li><a class="b3c-act-link" href="/students/${student.id()}/report-card/pdf">@template.layout.icon(name = "article")Term Report Card PDF</a></li>
        </ul>
        @if (canViewPosting)
            <h2 class="b3c-act-head">Transcripts Desk</h2>
            <ul class="b3c-act-list">
                <li><a class="b3c-act-link" href="/transcripts/posting">@template.layout.icon(name = "assignment_turned_in")Term Marks Posting</a></li>
            </ul>
        @endif
    `
)
