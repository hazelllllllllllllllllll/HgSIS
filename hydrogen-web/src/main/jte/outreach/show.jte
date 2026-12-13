@import java.util.List
@import java.util.stream.Collectors
@import org.hydrogen.domain.outreach.OutreachBroadcast
@import org.hydrogen.domain.outreach.OutreachChannel
@import org.hydrogen.domain.outreach.OutreachDelivery
@import org.hydrogen.web.outreach.OutreachWeb
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param OutreachBroadcast broadcast
@param List<OutreachDelivery> deliveries
@param OutreachWeb web
@param boolean canCompose
@param String notice
@template.layout.b3c_shell(
    pageTitle = broadcast.title(),
    heading = broadcast.title(),
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Outreach",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${deliveries.size()}</b> recipients · Status: <b>${broadcast.status()}</b></span>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item" href="/outreach">Broadcast Console</a></li>
            <li><a class="b3c-tree-item" href="/outreach/new">Compose Broadcast</a></li>
            <li><a class="b3c-tree-item is-active" href="${currentPath}" aria-current="page">Broadcast #${broadcast.id()}</a></li>
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
            @if(notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            <div class="b3c-sec-head">
                <span>@template.layout.icon(name = "campaign")Broadcast Summary</span>
                <span class="b3c-sec-meta">${broadcast.priority().label()} · ${broadcast.audienceSummary()}</span>
            </div>

            <div class="sx-table-wrap">
                <table class="b3c-table">
                    <caption class="b3c-sr-only">Broadcast metadata and delivery counts</caption>
                    <thead>
                        <tr>
                            <th scope="col">Category</th>
                            <th scope="col">Channels</th>
                            <th scope="col">Status</th>
                            <th scope="col">Queued</th>
                            <th scope="col">Sent</th>
                            <th scope="col">Suppressed (Opt-Out)</th>
                            <th scope="col">Suppressed (Carrier SMS STOP)</th>
                            <th scope="col">Suppressed (Quiet Hours)</th>
                            <th scope="col">Failed</th>
                            <th scope="col">Created</th>
                        </tr>
                    </thead>
                    <tbody>
                        <tr>
                            <td>${broadcast.priority().label()}</td>
                            <td>${broadcast.channels().stream().map(OutreachChannel::label).collect(Collectors.joining(", "))}</td>
                            <td>${broadcast.status()}</td>
                            <td class="b3c-num">${broadcast.queuedCount()}</td>
                            <td class="b3c-num">${broadcast.sentCount()}</td>
                            <td class="b3c-num">${broadcast.suppressedOptOutCount()}</td>
                            <td class="b3c-num">${broadcast.suppressedCarrierStopCount()}</td>
                            <td class="b3c-num">${broadcast.suppressedQuietHoursCount()}</td>
                            <td class="b3c-num">${broadcast.failedCount()}</td>
                            <td class="b3c-num">${web.formatInstant(broadcast.createdAt())}</td>
                        </tr>
                    </tbody>
                </table>
            </div>

            <div class="b3c-sec-head">
                <span>@template.layout.icon(name = "mail")Message Content</span>
                <span class="b3c-sec-meta">Created by ${broadcast.createdByName() == null ? "System" : broadcast.createdByName()}</span>
            </div>
            <p>${broadcast.bodyText()}</p>

            <div class="b3c-sec-head" id="recipient-audit">
                <span>@template.layout.icon(name = "fact_check")Per-Recipient Delivery &amp; Suppression Audit</span>
                <span class="b3c-sec-meta">${deliveries.size()} rows</span>
            </div>

            @if(deliveries.isEmpty())
                <p class="b3c-note">No eligible contact destinations matched this broadcast.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <caption class="b3c-sr-only">Per-recipient outreach delivery and suppression audit</caption>
                        <thead>
                            <tr>
                                <th scope="col">Guardian</th>
                                <th scope="col">Student</th>
                                <th scope="col">Channel</th>
                                <th scope="col">Destination</th>
                                <th scope="col">Delivery / Suppression Status</th>
                                <th scope="col">Compliance / Error Code</th>
                                <th scope="col">Attempts</th>
                                <th scope="col">Provider Ref</th>
                                <th scope="col">Sent At</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var d : deliveries)
                                <tr>
                                    <td><span data-pii-blur>${d.guardianName() == null ? "Not on file" : d.guardianName()}</span></td>
                                    <td><span data-pii-blur>${d.studentName() == null ? "Not on file" : d.studentName()}</span></td>
                                    <td>${d.channel().label()}</td>
                                    <td><span data-pii-blur>${d.destination()}</span></td>
                                    <td>${d.auditOutcome()}</td>
                                    <td>${d.errorCode() == null ? "None" : d.errorCode()}</td>
                                    <td class="b3c-num">${d.attemptCount()}</td>
                                    <td class="b3c-num">${d.providerMessageId() == null ? "Not on file" : d.providerMessageId()}</td>
                                    <td class="b3c-num">${web.formatInstant(d.sentAt())}</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </div>
    `,
    rail = @`
        @if(canCompose)
            <a class="b3c-primary sx-rail-primary" href="/outreach/new">New Broadcast</a>
        @endif
        <h2 class="b3c-act-head">Navigation</h2>
        <ul class="b3c-act-list">
            <li><a class="b3c-act-link" href="/outreach">All broadcasts</a></li>
            <li><a class="b3c-act-link" href="#recipient-audit">Recipient audit</a></li>
        </ul>
    `
)
