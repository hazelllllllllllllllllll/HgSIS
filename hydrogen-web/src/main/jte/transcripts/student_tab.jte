@import java.util.List
@import org.hydrogen.domain.enrollment.Neighbors
@import org.hydrogen.domain.enrollment.Student
@import org.hydrogen.domain.grading.transcript.TranscriptAmendmentRecord
@import org.hydrogen.domain.grading.transcript.TranscriptEntryRecord
@import org.hydrogen.domain.grading.transcript.TranscriptSummary
@import org.hydrogen.spi.grading.GraduationAudit
@import org.hydrogen.web.students.StudentFrame
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param TranscriptSummary summary
@param boolean canAmend
@param boolean canDownloadOfficial
@param boolean canViewPosting
@param String q = ""
@param String qSuffix = ""
@param Neighbors neighbors = Neighbors.none()
@param String notice = null
@param String error = null
@param Long failedAmendEntryId = null
!{String effectiveQSuffix = (qSuffix != null && !qSuffix.isEmpty()) ? qSuffix : StudentFrame.encodeQSuffix(q);
  boolean hasSteps = neighbors != null && neighbors.position() > 0;}
<%-- A student's transcript, the transcript page of the record: the compact student header, four figures, the eight MMC
     areas with a flat bar, the course history as a full-width table, and the amendments as a timeline in the side
     column. The three PDF links, the amend forms and every field name are unchanged. --%>
@template.layout.b3c_shell(
    pageTitle = "Transcript",
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    extraCss = "/css/students.css,/css/transcripts.css",
    stepper = @`
        @if (hasSteps)
            <span class="b3c-list-meta b3c-num">Student <b>${neighbors.position()}</b> of <b>${neighbors.total()}</b></span>
            @if (neighbors.previousId() != null)
                <a class="b3c-step" href="/students/${neighbors.previousId()}/transcript${effectiveQSuffix}" rel="prev">‹ Prev</a>
            @else
                <span class="b3c-step" aria-disabled="true">‹ Prev</span>
            @endif
            @if (neighbors.nextId() != null)
                <a class="b3c-step" href="/students/${neighbors.nextId()}/transcript${effectiveQSuffix}" rel="next">Next ›</a>
            @else
                <span class="b3c-step" aria-disabled="true">Next ›</span>
            @endif
        @else
            <a class="b3c-step" href="/students/${student.id()}/record${effectiveQSuffix}">‹ Student Record</a>
        @endif
    `,
    headerActions = @`
        @if (canViewPosting)
            <a class="app-button app-button--standard" href="/transcripts/posting">Term marks posting</a>
        @endif
    `,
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
            extraFlags = @`
                @for (var chip : StudentFrame.safetyChipsFor(student.id(), effectiveQSuffix))
                    <a class="b3c-chip ${chip.chipClass()}" href="${chip.href()}">@template.layout.icon(name = chip.icon())${chip.label()}</a>
                @endfor
            `,
            actions = @`
                @if (canDownloadOfficial)
                    <a class="app-button app-button--standard" href="/students/${student.id()}/transcript/pdf?official=true">@template.layout.icon(name = "download")Official Transcript PDF</a>
                @endif
                <a class="app-button app-button--standard" href="/students/${student.id()}/transcript/pdf?official=false">@template.layout.icon(name = "download")Unofficial Transcript PDF</a>
                <a class="app-button app-button--standard" href="/students/${student.id()}/report-card/pdf">@template.layout.icon(name = "download")Term Report Card PDF</a>
            `
        )
    `,
    pivots = @`
        @template.layout.student_pivots(studentId = student.id(), qSuffix = effectiveQSuffix, current = "transcript")
    `,
    main = @`
        <div class="tx-page">
            @if (notice != null && !notice.isBlank())
                <div class="sx-notice" role="status">${notice}</div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            <h2 class="b3c-sr-only">Cumulative GPA and credit summary</h2>
            <dl class="b3c-figures tx-figures" aria-label="Cumulative GPA and credit summary">
                <div><dt>Unweighted GPA</dt><dd class="b3c-num">@if (summary.gpa().unweightedGpa() != null)${summary.gpa().unweightedGpa().toPlainString()}@else N/A@endif</dd></div>
                <div><dt>Weighted GPA</dt><dd class="b3c-num">@if (summary.gpa().weightedGpa() != null)${summary.gpa().weightedGpa().toPlainString()}@else N/A@endif</dd></div>
                <div><dt>Credits earned</dt><dd class="b3c-num">${summary.gpa().creditsEarned().toPlainString()} <small class="b3c-num">of ${summary.gpa().creditsAttempted().toPlainString()} attempted</small></dd></div>
                <div class="${GraduationAudit.Status.ACTION_NEEDED.equals(summary.mmcAudit().status()) || GraduationAudit.Status.BEHIND.equals(summary.mmcAudit().status()) ? "tx-fig--warn" : "tx-fig--ok"}">
                    <dt>MMC status</dt>
                    <dd>
                        <span class="b3c-chip${GraduationAudit.Status.ACTION_NEEDED.equals(summary.mmcAudit().status()) || GraduationAudit.Status.BEHIND.equals(summary.mmcAudit().status()) ? " b3c-chip--warn" : " b3c-chip--ok"}">${summary.mmcStatusLabel()}</span>
                        <small class="b3c-num">${summary.mmcAudit().totalEarned().toPlainString()} / ${summary.mmcAudit().totalRequired().toPlainString()} credits</small>
                    </dd>
                </div>
            </dl>

            <section class="b3c-box b3c-box--flush" aria-labelledby="mmc-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="mmc-title">Michigan Merit Curriculum</h2><span class="b3c-box__meta b3c-num">${summary.mmcAudit().totalEarned().toPlainString()} of ${summary.mmcAudit().totalRequired().toPlainString()} credits earned · ${summary.gpa().entryCount()} recorded HS ${summary.gpa().entryCount() == 1 ? "course" : "courses"}</span></div>
                @if (!summary.mmcAudit().failedCourses().isEmpty())
                    <p class="sx-warn tx-warn" role="status">Unrecovered failures: <span class="b3c-num">${summary.mmcAudit().failedCourses().size()}</span> ${summary.mmcAudit().failedCourses().size() == 1 ? "course needs" : "courses need"} credit recovery.</p>
                @endif
                <ul class="tx-mmc">
                    @for (var area : summary.mmcAudit().areas())
                        <li>
                            <span class="tx-mmc__area">${area.label()}</span>
                            <span class="tx-mmc__num b3c-num">${area.earned().toPlainString()} of ${area.required().toPlainString()}@if (!area.met()) <span class="tx-hint b3c-num">${area.remaining().toPlainString()} remaining</span>@endif</span>
                            <progress class="tx-bar${area.met() ? " tx-bar--met" : ""}" max="${area.required().doubleValue() > 0 ? area.required().doubleValue() : 1.0}" value="${Math.min(area.earned().doubleValue(), area.required().doubleValue() > 0 ? area.required().doubleValue() : 1.0)}" aria-label="${area.label()} progress"></progress>
                            @if (area.met())
                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Met</span>
                            @else
                                <span class="b3c-chip b3c-chip--warn">In Progress</span>
                            @endif
                        </li>
                    @endfor
                </ul>
            </section>

            <div class="b3c-cols">
                <section class="b3c-box b3c-box--flush" aria-labelledby="history-title">
                    <div class="b3c-box__head"><h2 class="b3c-box__title" id="history-title">Course history</h2><span class="b3c-box__meta b3c-num">${summary.entries().size()} chronological ${summary.entries().size() == 1 ? "entry" : "entries"}</span></div>
                    @if (summary.entries().isEmpty())
                        <p class="b3c-box__empty">No transcript entries have been posted for this student yet.</p>
                    @else
                        <div class="b3c-box__scroll">
                            <table class="b3c-table-wide${canAmend ? " b3c-table--paired" : ""}">
                                <caption class="b3c-sr-only">Academic transcript entries</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Year / Term</th>
                                        <th scope="col">Course</th>
                                        <th scope="col">Level</th>
                                        <th scope="col" class="b3c-table-wide__num">Mark</th>
                                        <th scope="col" class="b3c-table-wide__num">GPA / Wtd</th>
                                        <th scope="col" class="b3c-table-wide__num">Credits (Att / Earn)</th>
                                        <th scope="col">Status</th>
                                        @if (canAmend)
                                            <th scope="col" class="b3c-table-wide__actions">Amend</th>
                                        @endif
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var entry : summary.entries())
                                        !{boolean isAmending = canAmend && failedAmendEntryId != null && failedAmendEntryId.longValue() == entry.id();
                                          String rowKey = "tx-amend-" + entry.id();}
                                        <tr id="tx-row-${entry.id()}" class="${canAmend ? "b3c-inline-row" + (isAmending ? " is-inline-editing" : "") : ""}" data-inline-row="${canAmend ? rowKey : null}">
                                            <td class="b3c-num">${entry.schoolYearName()} · ${entry.termLabel()}</td>
                                            <td class="admin-list__name">
                                                ${entry.courseCode()} <span class="b3c-quiet">· ${entry.courseTitle()}</span>
                                                @if (entry.subjectArea() != null)
                                                    <span class="tx-hint">MMC: ${entry.subjectArea()}</span>
                                                @endif
                                            </td>
                                            <td>${entry.courseLevelLabel()}</td>
                                            <td class="b3c-table-wide__num b3c-num">
                                                <strong>${entry.letterGrade()}</strong>
                                                @if (entry.percentage() != null)
                                                    <span class="tx-hint">(${entry.percentage().toPlainString()}%)</span>
                                                @endif
                                            </td>
                                            <td class="b3c-table-wide__num b3c-num">${entry.gpaPoints().toPlainString()} / ${entry.weightedGpaPoints().toPlainString()}</td>
                                            <td class="b3c-table-wide__num b3c-num">${entry.creditsAttempted().toPlainString()} / ${entry.creditsEarned().toPlainString()}</td>
                                            <td>
                                                <span class="b3c-chip${entry.amended() ? " b3c-chip--warn" : ""}">${entry.status() == null || entry.status().isBlank() ? "" : Character.toUpperCase(entry.status().charAt(0)) + entry.status().substring(1).replace('_', ' ')}</span>
                                                @if (entry.amended())
                                                    <span class="b3c-chip b3c-chip--warn">Amended</span>
                                                @endif
                                                @if (entry.retakeExcludedFromCredit())
                                                    <span class="b3c-chip">No dup cr.</span>
                                                @endif
                                                @if (entry.retakeExcludedFromGpa())
                                                    <span class="b3c-chip">Excl. GPA</span>
                                                @endif
                                            </td>
                                            @if (canAmend)
                                                <td class="b3c-table-wide__actions">
                                                    <span class="b3c-inline-actions">
                                                        <button type="button" class="app-button app-button--text" data-inline-edit-toggle="${rowKey}" aria-expanded="${isAmending ? "true" : "false"}" aria-controls="tx-panel-${entry.id()}">@template.layout.icon(name = "edit")Amend</button>
                                                    </span>
                                                </td>
                                            @endif
                                        </tr>
                                        @if (canAmend)
                                            <tr id="tx-panel-${entry.id()}" class="b3c-inline-panel" data-inline-panel="${rowKey}" data-inline-owner="${rowKey}" hidden="${!isAmending}">
                                                <td colspan="8">
                                                    <div class="b3c-inline-panel__wrap">
                                                        <div class="b3c-inline-panel__head">
                                                            <span class="b3c-inline-panel__title">Amend transcript entry · ${entry.courseCode()} (${entry.schoolYearName()} · ${entry.termLabel()})</span>
                                                            <span class="b3c-inline-panel__meta">Recorded as an immutable entry in the Amendments timeline</span>
                                                        </div>
                                                        <form class="sx-form" method="post" action="/students/${student.id()}/transcript/entries/${entry.id()}/amend" data-inline-form="${rowKey}">
                                                            @template.layout.csrf()
                                                            @if (q != null && !q.isEmpty())<input type="hidden" name="q" value="${q}">@endif
                                                            <div class="b3c-inline-grid">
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
                                                                <div class="sx-field b3c-inline-grid__full">
                                                                    <label for="amend-reason-${entry.id()}">Amendment Reason <span class="sx-req">(required)</span></label>
                                                                    <input id="amend-reason-${entry.id()}" type="text" name="reason" maxlength="1000" required placeholder="Document why this official record is being amended">
                                                                </div>
                                                            </div>
                                                            <div class="b3c-inline-panel__foot">
                                                                <span class="b3c-inline-hint">Esc to cancel</span>
                                                                <button type="button" class="sx-button sx-button-quiet" data-inline-edit-cancel="${rowKey}">Cancel</button>
                                                                <button type="submit" class="sx-button">@template.layout.icon(name = "save")Record Amendment</button>
                                                            </div>
                                                        </form>
                                                    </div>
                                                </td>
                                            </tr>
                                        @endif
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>

                <section class="b3c-box" aria-labelledby="amendments-title">
                    <div class="b3c-box__head"><h2 class="b3c-box__title" id="amendments-title">Amendments</h2><span class="b3c-box__meta b3c-num">${summary.amendments().size()} immutable ${summary.amendments().size() == 1 ? "entry" : "entries"}</span></div>
                    @if (summary.amendments().isEmpty())
                        <p class="tx-hint">No transcript amendments recorded for this student.</p>
                    @else
                        <ol class="tx-timeline">
                            @for (var am : summary.amendments())
                                <li>
                                    <span class="tx-timeline__when b3c-num">${am.createdAt().toString()} · ${am.approvedByName() != null ? am.approvedByName() : "—"}</span>
                                    <strong>${am.courseCode()}</strong> · ${am.courseTitle()}
                                    <span class="tx-timeline__change b3c-num">${am.previousLetterGrade()} → ${am.newLetterGrade()}</span>
                                    <span class="tx-timeline__reason">${am.amendmentReason()}</span>
                                </li>
                            @endfor
                        </ol>
                    @endif
                </section>
            </div>
        </div>
    `
)
