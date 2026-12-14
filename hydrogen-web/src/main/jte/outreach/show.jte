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
<%-- One broadcast: the figures, the message, and the per-recipient audit. Names, students and destinations keep
     data-pii-blur. --%>
@template.layout.b3c_shell(
    pageTitle = broadcast.title(),
    heading = broadcast.title(),
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Outreach",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${deliveries.size()}</b> recipients · Status: <b>${broadcast.status()}</b></span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/outreach">All broadcasts</a>
        @if(canCompose)
            <a class="app-button app-button--main" href="/outreach/new">@template.layout.icon(name = "add")New broadcast</a>
        @endif
    `,
    pivots = @`
        @template.layout.pivot(label = "Summary", href = "#broadcast-summary", current = true)
        @template.layout.pivot(label = "Message", href = "#message-content")
        @template.layout.pivot(label = "Recipient audit", href = "#recipient-audit")
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/outreach.css">
        <div class="outreach-page">
            @if(notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            <section id="broadcast-summary" aria-labelledby="summary-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="summary-title">Broadcast summary</h2><span class="b3c-box__meta">${broadcast.priority().label()} · ${broadcast.audienceSummary()}</span></div>
                <dl class="outreach-kpis">
                    <div><dt>Queued</dt><dd class="b3c-num">${broadcast.queuedCount()}</dd></div>
                    <div><dt>Sent</dt><dd class="b3c-num">${broadcast.sentCount()}</dd></div>
                    <div><dt>Suppressed (Opt-Out)</dt><dd class="b3c-num">${broadcast.suppressedOptOutCount()}</dd></div>
                    <div><dt>Suppressed (Carrier SMS STOP)</dt><dd class="b3c-num">${broadcast.suppressedCarrierStopCount()}</dd></div>
                    <div><dt>Suppressed (Quiet Hours)</dt><dd class="b3c-num">${broadcast.suppressedQuietHoursCount()}</dd></div>
                    <div class="${broadcast.failedCount() > 0 ? "is-bad" : ""}"><dt>Failed</dt><dd class="b3c-num">${broadcast.failedCount()}</dd></div>
                </dl>
                <p class="outreach-hint">
                    <span class="b3c-chip b3c-chip--status">${broadcast.status()}</span>
                    ${broadcast.channels().stream().map(OutreachChannel::label).collect(Collectors.joining(", "))}
                    · Created <span class="b3c-num">${web.formatInstant(broadcast.createdAt())}</span>
                </p>
            </section>

            <section class="b3c-box" id="message-content" aria-labelledby="message-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="message-title">Message content</h2><span class="b3c-box__meta">Created by ${broadcast.createdByName() == null ? "System" : broadcast.createdByName()}</span></div>
                <p class="outreach-body">${broadcast.bodyText()}</p>
            </section>

            <section class="b3c-box b3c-box--flush" id="recipient-audit" aria-labelledby="audit-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="audit-title">Per-recipient delivery &amp; suppression audit</h2><span class="b3c-box__meta b3c-num">${deliveries.size()} rows</span></div>
                @if(deliveries.isEmpty())
                    <p class="b3c-box__empty">No eligible contact destinations matched this broadcast.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Per-recipient outreach delivery and suppression audit</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Guardian</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">Channel</th>
                                    <th scope="col">Destination</th>
                                    <th scope="col">Delivery / Suppression Status</th>
                                    <th scope="col">Compliance / Error Code</th>
                                    <th scope="col" class="b3c-table-wide__num">Attempts</th>
                                    <th scope="col">Provider Ref</th>
                                    <th scope="col">Sent At</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var d : deliveries)
                                    <tr>
                                        <td class="admin-list__name"><span data-pii-blur>${d.guardianName() == null ? "Not on file" : d.guardianName()}</span></td>
                                        <td><span data-pii-blur>${d.studentName() == null ? "Not on file" : d.studentName()}</span></td>
                                        <td>${d.channel().label()}</td>
                                        <td><span data-pii-blur>${d.destination()}</span></td>
                                        <td>${d.auditOutcome()}</td>
                                        <td>${d.errorCode() == null ? "None" : d.errorCode()}</td>
                                        <td class="b3c-table-wide__num b3c-num">${d.attemptCount()}</td>
                                        <td class="b3c-num">${d.providerMessageId() == null ? "Not on file" : d.providerMessageId()}</td>
                                        <td class="b3c-num">${web.formatInstant(d.sentAt())}</td>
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
