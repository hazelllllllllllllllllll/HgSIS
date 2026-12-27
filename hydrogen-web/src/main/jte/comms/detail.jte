@import org.hydrogen.domain.comms.CommsModels.CommsPostDetail
@import org.hydrogen.domain.comms.CommsModels.CommsPostSummary
@import org.hydrogen.web.comms.CommsHubController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param CommsPostDetail detail
@param CommsPostSummary summary
@param int nonResponderCount = 0
@param String noticeText = null
@param String error = null

@template.layout.b3c_shell(
    pageTitle = "Post Engagement",
    heading = summary.title(),
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Communications Hub",
    stepper = @`<span class="b3c-list-meta">${summary.postKindLabel()} · <b class="b3c-num">${summary.readPercent()}%</b> read · <b class="b3c-num">${summary.responseCount()}/${summary.recipientCount()}</b> responded</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/comms">
            @template.layout.icon(name = "arrow_back")
            <span>Back to Feed</span>
        </a>
        <form method="post" action="/comms/${summary.id()}/pin" class="cm-inline-form">
            @template.layout.csrf()
            <input type="hidden" name="pinned" value="${summary.pinned() ? "false" : "true"}">
            <button type="submit" class="app-button app-button--standard">
                @template.layout.icon(name = "push_pin")
                <span>${summary.pinned() ? "Unpin" : "Pin Post"}</span>
            </button>
        </form>
        <form method="post" action="/comms/${summary.id()}/archive" class="cm-inline-form">
            @template.layout.csrf()
            <button type="submit" class="app-button app-button--standard cm-btn-danger">
                @template.layout.icon(name = "delete")
                <span>Archive</span>
            </button>
        </form>
    `,
    pivots = @`
        @template.layout.pivot(label = "Feed", href = "/comms", current = true)
        @template.layout.pivot(label = "Custom Groups", href = "/comms/groups")
        @template.layout.pivot(label = "Reachability Radar", href = "/comms/reachability")
    `,
    extraCss = "/css/comms-hub.css",
    main = @`
        <div class="cm-page">
            @if (noticeText != null && !noticeText.isBlank())
                <div class="cm-banner cm-banner--ok" role="status">
                    @template.layout.icon(name = "check_circle")
                    <span>${noticeText}</span>
                </div>
            @endif

            @if (error != null && !error.isBlank())
                <div class="cm-banner cm-banner--error" role="alert">
                    @template.layout.icon(name = "warning")
                    <span>${error}</span>
                </div>
            @endif

            <!-- Post Summary & Body -->
            <section class="b3c-box" aria-labelledby="cm-post-body-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cm-post-body-title">Published Message</h2>
                    <div class="cm-badges">
                        <span class="cm-badge cm-badge--${summary.postKind()}">${summary.postKindLabel()}</span>
                        @if (summary.pinned())
                            <span class="cm-badge cm-badge--pin">Pinned</span>
                        @endif
                        @if (summary.triggerTvTakeover())
                            <span class="cm-badge cm-badge--tv">Hallway TV Takeover Active</span>
                        @endif
                        <span class="cm-badge">${summary.deliveryModeLabel()}</span>
                    </div>
                </div>

                <dl class="cm-meta-grid">
                    <div>
                        <dt>Audience</dt>
                        <dd>${summary.audienceLabel()}</dd>
                    </div>
                    <div>
                        <dt>Author</dt>
                        <dd>${summary.authorName()}</dd>
                    </div>
                    <div>
                        <dt>Published</dt>
                        <dd class="b3c-num">${CommsHubController.formatInstant(summary.publishedAt())}</dd>
                    </div>
                    @if (summary.eventStartsAt() != null)
                        <div>
                            <dt>Event Start</dt>
                            <dd class="b3c-num">${CommsHubController.formatInstant(summary.eventStartsAt())}</dd>
                        </div>
                    @endif
                    @if (summary.eventLocation() != null && !summary.eventLocation().isBlank())
                        <div>
                            <dt>Event Location</dt>
                            <dd>${summary.eventLocation()}</dd>
                        </div>
                    @endif
                    @if (summary.responseDueAt() != null)
                        <div>
                            <dt>Response Due</dt>
                            <dd class="b3c-num">${CommsHubController.formatInstant(summary.responseDueAt())}</dd>
                        </div>
                    @endif
                    @if (summary.formTemplateTitle() != null && !summary.formTemplateTitle().isBlank())
                        <div>
                            <dt>Linked Digital Form</dt>
                            <dd>${summary.formTemplateTitle()}</dd>
                        </div>
                    @endif
                </dl>

                <p class="cm-post-body">${summary.bodyText()}</p>
            </section>

            <!-- Live Engagement Progress & 1-Click Nudge -->
            <section class="b3c-box" aria-labelledby="cm-engagement-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cm-engagement-title">Live Engagement &amp; Follow-Up</h2>
                    <span class="b3c-box__meta">12-hour per-recipient reminder cooldown enforced</span>
                </div>

                <dl class="cm-kpis" aria-label="Post engagement figures">
                    <div class="cm-kpi">
                        <dt>Eligible Recipients</dt>
                        <dd>${summary.recipientCount()}</dd>
                    </div>
                    <div class="cm-kpi cm-kpi--ok">
                        <dt>Read (${summary.readPercent()}%)</dt>
                        <dd>${summary.readCount()}</dd>
                    </div>
                    <div class="cm-kpi cm-kpi--ok">
                        <dt>Responded (${summary.responsePercent()}%)</dt>
                        <dd>${summary.responseCount()}</dd>
                    </div>
                    <div class="cm-kpi${nonResponderCount > 0 ? " cm-kpi--warn" : ""}">
                        <dt>Non-Responders</dt>
                        <dd>${nonResponderCount}</dd>
                    </div>
                    @if ("rsvp".equals(summary.postKind()))
                        <div class="cm-kpi cm-kpi--ok">
                            <dt>RSVP Attending</dt>
                            <dd>${summary.rsvpAttendingCount()}</dd>
                        </div>
                        <div class="cm-kpi">
                            <dt>Maybe / Declined</dt>
                            <dd>${summary.rsvpMaybeCount()} / ${summary.rsvpDeclinedCount()}</dd>
                        </div>
                    @endif
                </dl>

                <div class="cm-progress-pair">
                    <div class="cm-progress-block">
                        <div class="cm-progress-block__label">
                            <span>Read Rate</span>
                            <strong>${summary.readPercent()}% (${summary.readCount()}/${summary.recipientCount()})</strong>
                        </div>
                        <progress class="cm-progress" value="${summary.readPercent()}" max="100" aria-label="Read rate ${summary.readPercent()} percent"></progress>
                    </div>
                    <div class="cm-progress-block">
                        <div class="cm-progress-block__label">
                            <span>Response Rate</span>
                            <strong>${summary.responsePercent()}% (${summary.responseCount()}/${summary.recipientCount()})</strong>
                        </div>
                        <progress class="cm-progress cm-progress--response" value="${summary.responsePercent()}" max="100" aria-label="Response rate ${summary.responsePercent()} percent"></progress>
                    </div>
                </div>

                <div class="cm-detail-actions">
                    <form method="post" action="/comms/${summary.id()}/nudge" class="cm-inline-form">
                        @template.layout.csrf()
                        <button type="submit" class="app-button app-button--main">
                            @template.layout.icon(name = "notifications")
                            <span>Nudge Non-Responders (${nonResponderCount})</span>
                        </button>
                    </form>
                    <span class="cm-hint">Queues a single instant reminder to families who have not yet ${summary.requiresAction() ? "responded" : "opened this post"}.</span>
                </div>
            </section>

            <!-- Volunteer Slots / Supply Items / Poll Options -->
            @if (!detail.items().isEmpty())
                <section class="b3c-box b3c-box--flush" aria-labelledby="cm-items-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="cm-items-title">${"poll".equals(summary.postKind()) ? "Poll Results" : "Volunteer & Supply Slots"}</h2>
                        <span class="b3c-box__meta">${detail.items().size()} items</span>
                    </div>
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Interactive slots or poll choices for this post</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Type</th>
                                    <th scope="col">Item / Choice</th>
                                    <th scope="col">Details</th>
                                    <th scope="col" class="b3c-table-wide__num">${"poll".equals(summary.postKind()) ? "Votes" : "Claimed"}</th>
                                    @if (!"poll".equals(summary.postKind()))
                                        <th scope="col" class="b3c-table-wide__num">Needed</th>
                                        <th scope="col" class="b3c-table-wide__num">Remaining</th>
                                        <th scope="col">Status</th>
                                    @endif
                                </tr>
                            </thead>
                            <tbody>
                                @for (var item : detail.items())
                                    <tr>
                                        <td>
                                            @if ("poll_option".equals(item.itemKind()))
                                                <span class="cm-badge cm-badge--poll">Poll Choice</span>
                                            @elseif ("supply_item".equals(item.itemKind()))
                                                <span class="cm-badge cm-badge--signup">Supply</span>
                                            @else
                                                <span class="cm-badge cm-badge--signup">Volunteer</span>
                                            @endif
                                        </td>
                                        <td><strong>${item.label()}</strong></td>
                                        <td>${item.detailText() != null ? item.detailText() : "—"}</td>
                                        <td class="b3c-table-wide__num b3c-num">${item.quantityClaimed()}</td>
                                        @if (!"poll".equals(summary.postKind()))
                                            <td class="b3c-table-wide__num b3c-num">${item.quantityNeeded()}</td>
                                            <td class="b3c-table-wide__num b3c-num">${item.remaining()}</td>
                                            <td>
                                                @if (item.isFull())
                                                    <span class="cm-badge cm-badge--ok">Filled</span>
                                                @else
                                                    <span class="cm-badge cm-badge--warn">Open</span>
                                                @endif
                                            </td>
                                        @endif
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                </section>
            @endif

            <!-- Individual Family Responses -->
            <section class="b3c-box b3c-box--flush" aria-labelledby="cm-responses-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cm-responses-title">Family Responses</h2>
                    <span class="b3c-box__meta">${detail.responses().size()} recorded</span>
                </div>
                @if (detail.responses().isEmpty())
                    <p class="b3c-box__empty">No guardian responses recorded yet.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Recorded family responses for this post</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Guardian</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">Response</th>
                                    <th scope="col">Slot / Choice</th>
                                    <th scope="col" class="b3c-table-wide__num">Qty</th>
                                    <th scope="col">Note</th>
                                    <th scope="col">Via</th>
                                    <th scope="col">Updated</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var resp : detail.responses())
                                    <tr>
                                        <td><span data-pii-blur>${resp.guardianName()}</span></td>
                                        <td>
                                            @if (resp.studentName() != null && !resp.studentName().isBlank())
                                                <span data-pii-blur>${resp.studentName()}</span>
                                            @else
                                                —
                                            @endif
                                        </td>
                                        <td>
                                            @if ("rsvp".equals(resp.responseKind()))
                                                <span class="cm-badge${"attending".equals(resp.rsvpStatus()) ? " cm-badge--ok" : " cm-badge--warn"}">${CommsHubController.rsvpLabel(resp.rsvpStatus())}</span>
                                            @else
                                                <span class="cm-badge">${resp.responseKind()}</span>
                                            @endif
                                        </td>
                                        <td>${resp.itemLabel() != null ? resp.itemLabel() : "—"}</td>
                                        <td class="b3c-table-wide__num b3c-num">${resp.quantityClaimed()}</td>
                                        <td>${resp.note() != null && !resp.note().isBlank() ? resp.note() : "—"}</td>
                                        <td>${resp.respondedVia()}</td>
                                        <td class="b3c-num">${CommsHubController.formatShortInstant(resp.updatedAt())}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <!-- Recipient Delivery & Read Ledger -->
            <section class="b3c-box b3c-box--flush" aria-labelledby="cm-recipients-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cm-recipients-title">Recipient Delivery &amp; Read Status</h2>
                    <span class="b3c-box__meta">${detail.recipients().size()} recipients</span>
                </div>
                @if (detail.recipients().isEmpty())
                    <p class="b3c-box__empty">No eligible guardian recipients matched this post audience.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Recipient delivery, read, response, and nudge status</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Guardian</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">Delivery</th>
                                    <th scope="col">Read</th>
                                    <th scope="col">Response</th>
                                    <th scope="col">Last Nudged</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var rec : detail.recipients())
                                    <tr>
                                        <td><span data-pii-blur>${rec.guardianName()}</span></td>
                                        <td>
                                            @if (rec.studentName() != null && !rec.studentName().isBlank())
                                                <span data-pii-blur>${rec.studentName()}</span>
                                            @else
                                                —
                                            @endif
                                        </td>
                                        <td>${CommsHubController.deliveryStatusLabel(rec.deliveryModeEffective())}</td>
                                        <td class="b3c-num">${rec.readAt() != null ? CommsHubController.formatShortInstant(rec.readAt()) : "Unread"}</td>
                                        <td>
                                            @if (rec.responded())
                                                <span class="cm-badge cm-badge--ok">Responded</span>
                                            @else
                                                <span class="cm-badge cm-badge--warn">Pending</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num">${CommsHubController.formatShortInstant(rec.nudgedAt())}</td>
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
