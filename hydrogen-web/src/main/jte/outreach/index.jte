@import java.util.List
@import java.util.stream.Collectors
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.outreach.AttendanceCalloutRun
@import org.hydrogen.domain.outreach.ContactOptOutEntry
@import org.hydrogen.domain.outreach.OutreachBroadcast
@import org.hydrogen.domain.outreach.OutreachChannel
@import org.hydrogen.web.outreach.OutreachWeb
@import org.hydrogen.web.students.FormState
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> accessibleSchools
@param boolean allowsDistrictWide
@param Long selectedSchoolId
@param List<OutreachBroadcast> broadcasts
@param List<AttendanceCalloutRun> calloutRuns
@param List<ContactOptOutEntry> optOuts
@param boolean canRevokeOptOuts
@param int totalQueued
@param int totalSent
@param int totalSuppressed
@param int totalFailed
@param String today
@param String quietHoursLabel
@param OutreachWeb web
@param String notice
@param FormState form
<%-- The broadcast console: pivots for its three parts, the figures, then each part in its own flat box. The main
     action, New broadcast, is in the page header; the compose form is its own page. --%>
@template.layout.b3c_shell(
    pageTitle = "Family Outreach",
    heading = "Outreach",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Outreach",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${broadcasts.size()}</b> broadcasts · <b class="b3c-num">${totalSent}</b> sent · <b class="b3c-num">${totalSuppressed}</b> suppressed</span>`,
    headerActions = @`<a class="app-button app-button--main" href="/outreach/new">@template.layout.icon(name = "add")New broadcast</a>`,
    pivots = @`
        @template.layout.pivot(label = "Broadcasts", href = "#broadcast-history", current = true)
        @template.layout.pivot(label = "Absence calls", href = "#attendance-callouts")
        @template.layout.pivot(label = "Opt-outs", href = "#opt-out-ledger")
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/outreach.css">
        <div class="outreach-page">
            @if(notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif
            @template.students.problems(form = form)

            <section aria-labelledby="delivery-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="delivery-title">Delivery overview</h2><span class="b3c-box__meta">Quiet hours: ${quietHoursLabel}</span></div>
                <dl class="outreach-kpis">
                    <div><dt>Broadcasts</dt><dd class="b3c-num">${broadcasts.size()}</dd></div>
                    <div><dt>Queued</dt><dd class="b3c-num">${totalQueued}</dd></div>
                    <div><dt>Sent</dt><dd class="b3c-num">${totalSent}</dd></div>
                    <div><dt>Suppressed (STOP / Quiet Hours)</dt><dd class="b3c-num">${totalSuppressed}</dd></div>
                    <div class="${totalFailed > 0 ? "is-bad" : ""}"><dt>Failed</dt><dd class="b3c-num">${totalFailed}</dd></div>
                </dl>
            </section>

            <form class="b3c-filter" method="get" action="/outreach" role="search" aria-label="Filter broadcasts by school">
                <div class="sx-field">
                    <label for="f-outreach-school">Filter by school</label>
                    <select id="f-outreach-school" name="schoolId">
                        <option value="">${allowsDistrictWide ? "All district schools" : "All assigned schools"}</option>
                        @for (var school : accessibleSchools)
                            <option value="${school.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == school.id()}">${school.name()}</option>
                        @endfor
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
                <a class="app-button app-button--standard" href="/outreach">Reset</a>
            </form>

            <section class="b3c-box b3c-box--flush" id="broadcast-history" aria-labelledby="history-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="history-title">Broadcast history</h2><span class="b3c-box__meta">${schoolName}</span></div>
                @if(broadcasts.isEmpty())
                    <p class="b3c-box__empty">No outreach broadcasts have been recorded for this scope yet.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Outreach broadcast history</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Title</th>
                                    <th scope="col">Category</th>
                                    <th scope="col">Audience</th>
                                    <th scope="col">Channels</th>
                                    <th scope="col">Status</th>
                                    <th scope="col" class="b3c-table-wide__num">Queued</th>
                                    <th scope="col" class="b3c-table-wide__num">Sent</th>
                                    <th scope="col" class="b3c-table-wide__num">Suppressed</th>
                                    <th scope="col" class="b3c-table-wide__num">Failed</th>
                                    <th scope="col">Created</th>
                                    <th scope="col"><span class="b3c-sr-only">Audit</span></th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var b : broadcasts)
                                    <tr>
                                        <td class="admin-list__name">${b.title()}</td>
                                        <td>${b.priority().label()}</td>
                                        <td>${b.audienceSummary()}</td>
                                        <td>${b.channels().stream().map(OutreachChannel::label).collect(Collectors.joining(", "))}</td>
                                        <td><span class="b3c-chip b3c-chip--status${b.failedCount() > 0 ? " b3c-chip--warn" : ""}">${b.status()}</span></td>
                                        <td class="b3c-table-wide__num b3c-num">${b.queuedCount()}</td>
                                        <td class="b3c-table-wide__num b3c-num">${b.sentCount()}</td>
                                        <td class="b3c-table-wide__num b3c-num">${b.totalSuppressedCount()}</td>
                                        <td class="b3c-table-wide__num b3c-num">${b.failedCount()}</td>
                                        <td class="b3c-num">${web.formatInstant(b.createdAt())}</td>
                                        <td class="b3c-table-wide__actions"><a href="/outreach/${b.id()}">Recipient audit</a></td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box" id="attendance-callouts" aria-labelledby="callouts-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="callouts-title">Unexcused attendance callouts</h2><span class="b3c-box__meta">Deduplicated per household contact</span></div>
                <form method="post" action="/outreach/attendance-callouts" class="outreach-form-row">
                    @template.layout.csrf()
                    <div class="sx-field">
                        <label for="ac-school">School <span class="sx-req">(required)</span></label>
                        <select id="ac-school" name="schoolId" required>
                            @if(accessibleSchools.size() > 1)
                                <option value="">Choose school</option>
                            @endif
                            @for (var school : accessibleSchools)
                                <option value="${school.id()}" selected="${form.is("schoolId", Long.toString(school.id()))}">${school.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="sx-field">
                        <label for="ac-date">Attendance date <span class="sx-req">(required)</span></label>
                        <input id="ac-date" type="date" name="attendanceDate" value="${form.v("attendanceDate").isEmpty() ? today : form.v("attendanceDate")}" required>
                    </div>
                    <div class="sx-field">
                        <label for="ac-channels">Channels</label>
                        <select id="ac-channels" name="channels">
                            <option value="voice,sms">Voice + SMS</option>
                            <option value="voice">Voice only</option>
                            <option value="sms">SMS only</option>
                            <option value="voice,sms,email">Voice + SMS + Email</option>
                        </select>
                    </div>
                    <button type="submit" class="app-button app-button--main">Run Attendance Callout</button>
                </form>
            </section>

            @if(calloutRuns.isEmpty())
                <p class="b3c-note">No attendance callout runs recorded yet.</p>
            @else
                <section class="b3c-box b3c-box--flush" aria-labelledby="runs-title">
                    <div class="b3c-box__head"><h2 class="b3c-box__title" id="runs-title">Callout runs</h2></div>
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Attendance callout runs</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Date</th>
                                    <th scope="col">School</th>
                                    <th scope="col" class="b3c-table-wide__num">Unexcused students</th>
                                    <th scope="col" class="b3c-table-wide__num">Households</th>
                                    <th scope="col" class="b3c-table-wide__num">Queued</th>
                                    <th scope="col" class="b3c-table-wide__num">Sent</th>
                                    <th scope="col" class="b3c-table-wide__num">Suppressed</th>
                                    <th scope="col">Status</th>
                                    <th scope="col"><span class="b3c-sr-only">Audit</span></th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var run : calloutRuns)
                                    <tr>
                                        <td class="b3c-num">${run.attendanceDate().toString()}</td>
                                        <td class="admin-list__name">${run.schoolName()}</td>
                                        <td class="b3c-table-wide__num b3c-num">${run.unexcusedStudentCount()}</td>
                                        <td class="b3c-table-wide__num b3c-num">${run.householdCount()}</td>
                                        <td class="b3c-table-wide__num b3c-num">${run.queuedCount()}</td>
                                        <td class="b3c-table-wide__num b3c-num">${run.sentCount()}</td>
                                        <td class="b3c-table-wide__num b3c-num">${run.suppressedOptOutCount() + run.suppressedQuietHoursCount()}</td>
                                        <td><span class="b3c-chip b3c-chip--status">${run.status()}</span></td>
                                        <td class="b3c-table-wide__actions"><a href="/outreach/${run.broadcastId()}">Open run</a></td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                </section>
            @endif

            <section class="b3c-box" id="opt-out-ledger" aria-labelledby="optout-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="optout-title">Opt-out ledger</h2><span class="b3c-box__meta">SMS STOP is never overridden, including emergency alerts</span></div>
                <form method="post" action="/outreach/opt-outs" class="outreach-form-row">
                    @template.layout.csrf()
                    <div class="sx-field">
                        <label for="oo-channel">Channel <span class="sx-req">(required)</span></label>
                        <select id="oo-channel" name="channel" required>
                            <option value="sms" selected="${form.is("channel", "sms")}">SMS</option>
                            <option value="voice" selected="${form.is("channel", "voice")}">Voice</option>
                            <option value="email" selected="${form.is("channel", "email")}">Email</option>
                        </select>
                    </div>
                    <div class="sx-field">
                        <label for="oo-dest">Phone or email <span class="sx-req">(required)</span></label>
                        <input id="oo-dest" name="destination" value="${form.v("destination")}" placeholder="+17345550100 or parent@example.org" required autocomplete="off">
                    </div>
                    <div class="sx-field">
                        <label for="oo-action">Ledger action</label>
                        <select id="oo-action" name="action">
                            <option value="opt_out" selected="${!form.is("action", "revoke")}">Record opt-out (STOP)</option>
                            @if(canRevokeOptOuts)
                                <option value="revoke" selected="${form.is("action", "revoke")}">Revoke opt-out (START)</option>
                            @endif
                        </select>
                    </div>
                    <button type="submit" class="app-button app-button--main">Update Opt-Out Ledger</button>
                </form>
            </section>

            @if(optOuts.isEmpty())
                <p class="b3c-note">No opt-out entries recorded in this district.</p>
            @else
                <section class="b3c-box b3c-box--flush" aria-labelledby="entries-title">
                    <div class="b3c-box__head"><h2 class="b3c-box__title" id="entries-title">Ledger entries</h2></div>
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Contact opt-out compliance ledger</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Channel</th>
                                    <th scope="col">Destination</th>
                                    <th scope="col">State</th>
                                    <th scope="col">Source</th>
                                    <th scope="col">Keyword</th>
                                    <th scope="col">Updated</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var entry : optOuts)
                                    <tr>
                                        <td>${entry.channel().label()}</td>
                                        <td class="admin-list__name"><span data-pii-blur>${entry.destination()}</span></td>
                                        <td>${entry.optedOut() ? "Opted out" : "Active (re-subscribed)"}</td>
                                        <td>${entry.source()}</td>
                                        <td>${entry.lastKeyword() == null ? "Not on file" : entry.lastKeyword()}</td>
                                        <td class="b3c-num">${web.formatInstant(entry.updatedAt())}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                </section>
            @endif
        </div>
    `
)
