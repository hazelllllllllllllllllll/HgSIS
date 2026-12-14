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
@template.layout.b3c_shell(
    pageTitle = "Family Outreach",
    heading = "Family Outreach",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Outreach",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${broadcasts.size()}</b> broadcasts · <b class="b3c-num">${totalSent}</b> sent · <b class="b3c-num">${totalSuppressed}</b> suppressed</span>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item is-active" href="/outreach" aria-current="page">Broadcast Console</a></li>
            <li><a class="b3c-tree-item" href="/outreach/new">Compose Broadcast</a></li>
            <li><a class="b3c-tree-item" href="#attendance-callouts">Attendance Callouts</a></li>
            <li><a class="b3c-tree-item" href="#opt-out-ledger">Opt-Out Ledger</a></li>
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
            @if(notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif
            @template.students.problems(form = form)

            <div class="b3c-sec-head">
                <span>@template.layout.icon(name = "campaign")Delivery Overview</span>
                <span class="b3c-sec-meta">Quiet hours: ${quietHoursLabel}</span>
            </div>

            <div class="sx-table-wrap">
                <table class="b3c-table">
                    <caption class="b3c-sr-only">Aggregate outreach delivery totals</caption>
                    <thead>
                        <tr>
                            <th scope="col">Broadcasts</th>
                            <th scope="col">Queued</th>
                            <th scope="col">Sent</th>
                            <th scope="col">Suppressed (STOP / Quiet Hours)</th>
                            <th scope="col">Failed</th>
                        </tr>
                    </thead>
                    <tbody>
                        <tr>
                            <td class="b3c-num">${broadcasts.size()}</td>
                            <td class="b3c-num">${totalQueued}</td>
                            <td class="b3c-num">${totalSent}</td>
                            <td class="b3c-num">${totalSuppressed}</td>
                            <td class="b3c-num">${totalFailed}</td>
                        </tr>
                    </tbody>
                </table>
            </div>

            <form class="sx-form" method="get" action="/outreach" role="search" aria-label="Filter broadcasts by school">
                <div class="sx-field">
                    <label for="f-outreach-school">Filter by school</label>
                    <select id="f-outreach-school" name="schoolId">
                        <option value="">${allowsDistrictWide ? "All district schools" : "All assigned schools"}</option>
                        @for (var school : accessibleSchools)
                            <option value="${school.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == school.id()}">${school.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="sx-actions">
                    <button type="submit" class="sx-button">Apply filter</button>
                    <a class="sx-button sx-button-quiet" href="/outreach">Reset</a>
                </div>
            </form>

            <div class="b3c-sec-head" id="broadcast-history">
                <span>@template.layout.icon(name = "history")Broadcast History</span>
                <span class="b3c-sec-meta">${schoolName}</span>
            </div>

            @if(broadcasts.isEmpty())
                <p class="b3c-note">No outreach broadcasts have been recorded for this scope yet.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <caption class="b3c-sr-only">Outreach broadcast history</caption>
                        <thead>
                            <tr>
                                <th scope="col">Title</th>
                                <th scope="col">Category</th>
                                <th scope="col">Audience</th>
                                <th scope="col">Channels</th>
                                <th scope="col">Status</th>
                                <th scope="col">Queued</th>
                                <th scope="col">Sent</th>
                                <th scope="col">Suppressed</th>
                                <th scope="col">Failed</th>
                                <th scope="col">Created</th>
                                <th scope="col">Audit</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var b : broadcasts)
                                <tr>
                                    <td><strong>${b.title()}</strong></td>
                                    <td>${b.priority().label()}</td>
                                    <td>${b.audienceSummary()}</td>
                                    <td>${b.channels().stream().map(OutreachChannel::label).collect(Collectors.joining(", "))}</td>
                                    <td>${b.status()}</td>
                                    <td class="b3c-num">${b.queuedCount()}</td>
                                    <td class="b3c-num">${b.sentCount()}</td>
                                    <td class="b3c-num">${b.totalSuppressedCount()}</td>
                                    <td class="b3c-num">${b.failedCount()}</td>
                                    <td class="b3c-num">${web.formatInstant(b.createdAt())}</td>
                                    <td><a href="/outreach/${b.id()}">Recipient audit</a></td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif

            <div class="b3c-sec-head" id="attendance-callouts">
                <span>@template.layout.icon(name = "record_voice_over")Unexcused Attendance Callouts</span>
                <span class="b3c-sec-meta">Deduplicated per household contact</span>
            </div>

            <form method="post" action="/outreach/attendance-callouts" class="sx-form">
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
                <div class="sx-actions">
                    <button type="submit" class="sx-button">Run Attendance Callout</button>
                </div>
            </form>

            @if(calloutRuns.isEmpty())
                <p class="b3c-note">No attendance callout runs recorded yet.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <caption class="b3c-sr-only">Attendance callout runs</caption>
                        <thead>
                            <tr>
                                <th scope="col">Date</th>
                                <th scope="col">School</th>
                                <th scope="col">Unexcused Students</th>
                                <th scope="col">Households</th>
                                <th scope="col">Queued</th>
                                <th scope="col">Sent</th>
                                <th scope="col">Suppressed</th>
                                <th scope="col">Status</th>
                                <th scope="col">Audit</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var run : calloutRuns)
                                <tr>
                                    <td class="b3c-num">${run.attendanceDate().toString()}</td>
                                    <td>${run.schoolName()}</td>
                                    <td class="b3c-num">${run.unexcusedStudentCount()}</td>
                                    <td class="b3c-num">${run.householdCount()}</td>
                                    <td class="b3c-num">${run.queuedCount()}</td>
                                    <td class="b3c-num">${run.sentCount()}</td>
                                    <td class="b3c-num">${run.suppressedOptOutCount() + run.suppressedQuietHoursCount()}</td>
                                    <td>${run.status()}</td>
                                    <td><a href="/outreach/${run.broadcastId()}">Open run</a></td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif

            <div class="b3c-sec-head" id="opt-out-ledger">
                <span>@template.layout.icon(name = "block")TCPA &amp; Carrier STOP Opt-Out Ledger</span>
                <span class="b3c-sec-meta">SMS STOP is never overridden, including emergency alerts</span>
            </div>

            <form method="post" action="/outreach/opt-outs" class="sx-form">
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
                <div class="sx-actions">
                    <button type="submit" class="sx-button">Update Opt-Out Ledger</button>
                </div>
            </form>

            @if(optOuts.isEmpty())
                <p class="b3c-note">No opt-out entries recorded in this district.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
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
                                    <td><span data-pii-blur>${entry.destination()}</span></td>
                                    <td>${entry.optedOut() ? "Opted out" : "Active (re-subscribed)"}</td>
                                    <td>${entry.source()}</td>
                                    <td>${entry.lastKeyword() == null ? "Not on file" : entry.lastKeyword()}</td>
                                    <td class="b3c-num">${web.formatInstant(entry.updatedAt())}</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </div>
    `,
    rail = @`
        <a class="b3c-primary sx-rail-primary" href="/outreach/new">Compose Broadcast</a>
        <h2 class="b3c-act-head">Sections</h2>
        <ul class="b3c-act-list">
            <li><a class="b3c-act-link" href="#broadcast-history">Broadcast history</a></li>
            <li><a class="b3c-act-link" href="#attendance-callouts">Attendance callouts</a></li>
            <li><a class="b3c-act-link" href="#opt-out-ledger">Opt-out ledger</a></li>
        </ul>
    `
)
