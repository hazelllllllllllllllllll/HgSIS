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
@template.layout.b3c_shell(
    pageTitle = report.title(),
    districtName = districtName,
    schoolName = "Data workspace",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Data",
    stepper = @`<span class="b3c-list-meta"><b>${executed.executedBlocks().size()}</b> blocks</span>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item" href="/reports">All block reports</a></li>
            <li><span class="b3c-tree-item is-active" aria-current="page">${report.title()}</span></li>
            <li><a class="b3c-tree-item" href="/ai">Ask AI</a></li>
        </ul>
    `,
    main = @`
        <h1 class="b3c-name">${report.title()}</h1>
        @if (report.description() != null)
            <p class="b3c-note">${report.description()}</p>
        @endif
        @if (error != null)
            <p class="b3c-flag b3c-flag-warn" role="alert">${error}</p>
        @endif
        @if (notice != null)
            <p class="b3c-flag" role="status">${notice}</p>
        @endif

        @for (ExecutedReportBlock item : executed.executedBlocks())
            !{var block = item.block();}
            <div class="b3c-sec-head" data-block-id="${block.id()}" data-block-kind="${block.kind().jsonValue()}">
                <span>@template.layout.icon(name = "insights")${block.title()}</span>
                <span class="b3c-sec-meta">${block.kind().jsonValue()} · ${item.rows().size()}${item.truncated() ? "+" : ""} rows</span>
            </div>
            @if (block.kind() == ReportBlock.Kind.METRIC && item.rows().size() == 1 && item.columns().size() == 1)
                !{var val = item.rows().getFirst().get(item.columns().getFirst());}
                <p class="b3c-metric"><strong class="b3c-num" data-pii-blur>${val == null ? "Not on file" : val.toString()}</strong></p>
            @elseif (item.rows().isEmpty())
                <p class="b3c-note">No rows in your reach matched this block.</p>
            @else
                @if (item.truncated())
                    <p class="b3c-note" role="status">Showing the first ${item.rows().size()} rows; narrow the block's query to see the rest.</p>
                @endif
                <table class="b3c-table">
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
            @endif
        @endfor

        <div class="b3c-sec-head" id="schedules">
            <span>@template.layout.icon(name = "mail")Count-only scheduled emails</span>
            <span class="b3c-sec-meta">PII columns are structurally rejected; groups under 10 are suppressed</span>
        </div>
        @if (schedules.isEmpty())
            <p class="b3c-note">No recurring count-only email schedules exist for this report.</p>
        @else
            <table class="b3c-table">
                <caption class="b3c-sr-only">Active schedules for ${report.title()}</caption>
                <thead>
                    <tr>
                        <th scope="col">Cron schedule</th>
                        <th scope="col">Recipient roles</th>
                        <th scope="col">Posture</th>
                        @if (maySchedule)
                            <th scope="col">Turn off</th>
                        @endif
                    </tr>
                </thead>
                <tbody>
                    @for (ReportSchedule sched : schedules)
                        <tr>
                            <td><code>${sched.cronExpr()}</code></td>
                            <td>${String.join(", ", sched.recipientRoles())}</td>
                            <td>Count-only verified</td>
                            @if (maySchedule)
                                <td>
                                    <form method="post" action="/reports/${report.id()}/schedules/${sched.id()}/deactivate">
                                        @template.layout.csrf()
                                        <button type="submit">Turn off</button>
                                    </form>
                                </td>
                            @endif
                        </tr>
                    @endfor
                </tbody>
            </table>
        @endif

        @if (maySchedule)
            <form method="post" action="/reports/${report.id()}/schedules">
                @template.layout.csrf()
                <table class="b3c-table">
                    <tbody>
                        <tr>
                            <th scope="row"><label for="sched-cron">Cron schedule (UTC)</label></th>
                            <td><input id="sched-cron" name="cronExpr" type="text" maxlength="100" required value="${scheduleForm.cronExpr()}"></td>
                        </tr>
                        <tr>
                            <th scope="row">Recipient roles</th>
                            <td>
                                @for (RoleSummary r : availableRoles)
                                    <label>
                                        <input type="checkbox"
                                               name="recipientRoles"
                                               value="${r.role().key()}"
                                               checked="${scheduleForm.recipientRoles().contains(r.role().key())}">
                                        ${r.role().name()}
                                    </label><br>
                                @endfor
                            </td>
                        </tr>
                    </tbody>
                </table>
                <button type="submit" class="b3c-primary">Schedule count-only email</button>
            </form>
        @endif
    `,
    rail = @`
        <a class="b3c-primary" href="/reports">All reports</a>
        <h2 class="b3c-act-head">Zero-PII delivery</h2>
        <p class="b3c-note">
            Scheduled emails reject queries selecting student names, student numbers, email addresses, birth dates, or non-aggregate rows.
        </p>
    `
)
