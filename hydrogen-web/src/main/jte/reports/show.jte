@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.reports.ExecutedBlockReport
@import org.hydrogen.domain.reports.ExecutedReportBlock
@import org.hydrogen.domain.reports.ReportBlock
@import org.hydrogen.domain.reports.ReportSchedule
@import org.hydrogen.domain.roles.RoleSummary
@import org.hydrogen.web.reports.ReportsController.NewScheduleForm
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param ExecutedBlockReport executed
@param List<ReportSchedule> schedules
@param List<RoleSummary> availableRoles
@param NewScheduleForm scheduleForm
@param boolean maySchedule
@param String error
@param String notice
!{var report = executed.report();}
<%-- One block report: each block in its own flat box (a metric as one large number, a table full width), then the
     count-only schedules. Block cells keep data-pii-blur. --%>
@template.layout.b3c_shell(
    pageTitle = report.title(),
    heading = report.title(),
    districtName = districtName,
    schoolName = "Data workspace",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Data",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${executed.executedBlocks().size()}</b> blocks</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/reports">All reports</a>`,
    pivots = @`
        @template.layout.pivot(label = "Report", href = "/reports/" + report.id(), current = true)
        @if (maySchedule || !schedules.isEmpty())
            @template.layout.pivot(label = "Scheduled emails", href = "#schedules")
        @endif
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/ai.css">
        <div class="ai-page">
            @if (report.description() != null)
                <p class="b3c-note">${report.description()}</p>
            @endif
            @if (error != null)
                <p class="sx-problems" role="alert">${error}</p>
            @endif
            @if (notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            @for (ExecutedReportBlock item : executed.executedBlocks())
                !{var block = item.block();}
                <section class="b3c-box b3c-box--flush" aria-labelledby="block-title-${block.id()}" data-block-id="${block.id()}" data-block-kind="${block.kind().jsonValue()}">
                    <div class="b3c-box__head"><h2 class="b3c-box__title" id="block-title-${block.id()}">${block.title()}</h2><span class="b3c-box__meta">${block.kind().jsonValue()} · <span class="b3c-num">${item.rows().size()}${item.truncated() ? "+" : ""}</span> rows</span></div>
                    @if (block.kind() == ReportBlock.Kind.METRIC && item.rows().size() == 1 && item.columns().size() == 1)
                        !{var val = item.rows().getFirst().get(item.columns().getFirst());}
                        <p class="ai-metric"><strong class="b3c-num" data-pii-blur>${val == null ? "Not on file" : val.toString()}</strong></p>
                    @elseif (item.rows().isEmpty())
                        <p class="b3c-box__empty">No rows in your reach matched this block.</p>
                    @else
                        @if (item.truncated())
                            <p class="b3c-box__empty" role="status">Showing the first <span class="b3c-num">${item.rows().size()}</span> rows; narrow the block's query to see the rest.</p>
                        @endif
                        <div class="b3c-box__scroll">
                            <table class="b3c-table-wide">
                                <caption class="b3c-sr-only">${block.title()}</caption>
                                <thead>
                                    <tr>
                                        @for (String col : item.columns())
                                            <th scope="col">${col}</th>
                                        @endfor
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (Map<String, Object> row : item.rows())
                                        <tr>
                                            @for (String col : item.columns())
                                                !{var cell = row.get(col);}
                                                <td data-pii-blur>${cell == null ? "Not on file" : cell.toString()}</td>
                                            @endfor
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>
            @endfor

            <section class="b3c-box b3c-box--flush" id="schedules" aria-labelledby="schedules-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="schedules-title">Count-only scheduled emails</h2><span class="b3c-box__meta">PII columns are structurally rejected; groups under 10 are suppressed</span></div>
                @if (schedules.isEmpty())
                    <p class="b3c-box__empty">No recurring count-only email schedules exist for this report.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Active schedules for ${report.title()}</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Cron schedule</th>
                                    <th scope="col">Recipient roles</th>
                                    <th scope="col">Posture</th>
                                    @if (maySchedule)
                                        <th scope="col"><span class="b3c-sr-only">Turn off</span></th>
                                    @endif
                                </tr>
                            </thead>
                            <tbody>
                                @for (ReportSchedule sched : schedules)
                                    <tr>
                                        <td><code class="b3c-num">${sched.cronExpr()}</code></td>
                                        <td>${String.join(", ", sched.recipientRoles())}</td>
                                        <td><span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Count-only verified</span></td>
                                        @if (maySchedule)
                                            <td class="b3c-table-wide__actions">
                                                <form method="post" action="/reports/${report.id()}/schedules/${sched.id()}/deactivate" class="sx-inline">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--standard">Turn off</button>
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

            @if (maySchedule)
                <section class="b3c-box" aria-labelledby="new-schedule-title">
                    <div class="b3c-box__head"><h2 class="b3c-box__title" id="new-schedule-title">Schedule a count-only email</h2><span class="b3c-box__meta">Scheduled emails reject queries selecting student names, numbers, email addresses, birth dates or non-aggregate rows</span></div>
                    <form method="post" action="/reports/${report.id()}/schedules">
                        @template.layout.csrf()
                        <div class="ai-config">
                            <label for="sched-cron">Cron schedule (UTC)</label>
                            <div><input id="sched-cron" name="cronExpr" type="text" maxlength="100" required value="${scheduleForm.cronExpr()}"></div>
                            <span class="ai-config__l">Recipient roles</span>
                            <div class="ai-checks">
                                @for (RoleSummary r : availableRoles)
                                    <label class="ai-check">
                                        <input type="checkbox"
                                               name="recipientRoles"
                                               value="${r.role().key()}"
                                               checked="${scheduleForm.recipientRoles().contains(r.role().key())}">
                                        ${r.role().name()}
                                    </label>
                                @endfor
                            </div>
                        </div>
                        <div class="ai-form-actions"><button type="submit" class="app-button app-button--main">Schedule count-only email</button></div>
                    </form>
                </section>
            @endif
        </div>
    `
)
