@import java.util.List
@import org.hydrogen.domain.comms.CommsModels.CommsGroupView
@import org.hydrogen.domain.comms.CommsModels.CommsPostSummary
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.web.comms.CommsHubController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<CommsPostSummary> posts
@param List<CommsPostSummary> pinnedPosts
@param List<CommsPostSummary> feedPosts
@param List<CommsGroupView> groups
@param List<SchoolOption> schools
@param Long selectedSchoolId = null
@param Long selectedGroupId = null
@param String selectedKind = ""
@param int pendingDigestCount = 0
@param boolean canManageGroups = false
@param boolean canUseUrgentOverride = false
@param String noticeText = null
@param String error = null

@template.layout.b3c_shell(
    pageTitle = "Communications Hub",
    heading = "Communications Hub",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Communications Hub",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${posts.size()}</b> posts · <b class="b3c-num">${groups.size()}</b> groups · <b class="b3c-num">${pendingDigestCount}</b> queued for 6 PM digest</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/comms/reachability">
            @template.layout.icon(name = "verified")
            <span>Reachability Radar</span>
        </a>
        <a class="app-button app-button--main" href="/comms/new">
            @template.layout.icon(name = "add")
            <span>New Post</span>
        </a>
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

            <section class="cm-hub-strip" aria-label="Communications shortcuts and Smart Digest status">
                <nav class="cm-quick-links" aria-label="Family communications modules">
                    <a class="cm-quick-link cm-quick-link--active" href="/comms/new">
                        @template.layout.icon(name = "add")
                        <span>Compose Post</span>
                    </a>
                    <a class="cm-quick-link" href="/comms/groups">
                        @template.layout.icon(name = "groups")
                        <span>Groups</span>
                    </a>
                    <a class="cm-quick-link" href="/comms/reachability">
                        @template.layout.icon(name = "verified")
                        <span>Reachability</span>
                    </a>
                    <a class="cm-quick-link" href="/messages">
                        @template.layout.icon(name = "forum")
                        <span>Direct Inbox</span>
                    </a>
                    <a class="cm-quick-link" href="/conferences">
                        @template.layout.icon(name = "event_available")
                        <span>Conferences</span>
                    </a>
                    <a class="cm-quick-link" href="/forms">
                        @template.layout.icon(name = "description")
                        <span>Forms</span>
                    </a>
                    <a class="cm-quick-link" href="/outreach">
                        @template.layout.icon(name = "campaign")
                        <span>Attendance Callouts</span>
                    </a>
                </nav>

                <div class="cm-digest-bar">
                    <span class="cm-digest-pill">
                        @template.layout.icon(name = "schedule")
                        <span>6:00 PM Smart Digest: ${pendingDigestCount} pending</span>
                    </span>
                    @if (canManageGroups || canUseUrgentOverride)
                        <form method="post" action="/comms/digest/run-now" class="cm-inline-form">
                            @template.layout.csrf()
                            <button type="submit" class="app-button app-button--standard">
                                @template.layout.icon(name = "send")
                                <span>Run Digest Now</span>
                            </button>
                        </form>
                    @endif
                </div>
            </section>

            <form class="b3c-filter" method="get" action="/comms" role="search" aria-label="Filter communications feed">
                <div class="cm-field">
                    <label class="cm-field__label" for="cm-filter-school">School</label>
                    <select class="cm-select" id="cm-filter-school" name="schoolId">
                        <option value="">All Schools</option>
                        @for (var sc : schools)
                            <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="cm-field">
                    <label class="cm-field__label" for="cm-filter-group">Custom Group</label>
                    <select class="cm-select" id="cm-filter-group" name="groupId">
                        <option value="">All Groups</option>
                        @for (var g : groups)
                            <option value="${g.id()}" selected="${selectedGroupId != null && selectedGroupId.longValue() == g.id()}">${g.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="cm-field">
                    <label class="cm-field__label" for="cm-filter-kind">Post Type</label>
                    <select class="cm-select" id="cm-filter-kind" name="kind">
                        <option value="" selected="${selectedKind.isEmpty()}">All Types</option>
                        <option value="announcement" selected="${"announcement".equals(selectedKind)}">Announcement</option>
                        <option value="urgent" selected="${"urgent".equals(selectedKind)}">Urgent Alert</option>
                        <option value="rsvp" selected="${"rsvp".equals(selectedKind)}">RSVP Event</option>
                        <option value="signup" selected="${"signup".equals(selectedKind)}">Volunteer &amp; Supply Sign-Up</option>
                        <option value="poll" selected="${"poll".equals(selectedKind)}">Family Poll</option>
                        <option value="form_notice" selected="${"form_notice".equals(selectedKind)}">Permission Slip / Form</option>
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
                <a class="app-button app-button--standard" href="/comms">Reset</a>
            </form>

            <div class="cm-layout">
                <div class="cm-main-col">
                    @if (!pinnedPosts.isEmpty())
                        <section class="b3c-box" aria-labelledby="cm-pinned-title">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="cm-pinned-title">Pinned &amp; Urgent Alerts</h2>
                                <span class="b3c-box__meta">${pinnedPosts.size()} highlighted</span>
                            </div>
                            <div class="cm-post-list">
                                @for (var post : pinnedPosts)
                                    <article class="cm-post-card${"urgent".equals(post.postKind()) ? " cm-post-card--urgent" : " cm-post-card--pinned"}">
                                        <div class="cm-post-card__top">
                                            <div class="cm-badges">
                                                <span class="cm-badge cm-badge--${post.postKind()}">${post.postKindLabel()}</span>
                                                @if (post.pinned())
                                                    <span class="cm-badge cm-badge--pin">Pinned</span>
                                                @endif
                                                @if (post.triggerTvTakeover())
                                                    <span class="cm-badge cm-badge--tv">Hallway TV Takeover</span>
                                                @endif
                                                <span class="cm-badge">${post.deliveryModeLabel()}</span>
                                            </div>
                                            <span class="cm-hint b3c-num">${CommsHubController.formatShortInstant(post.publishedAt())}</span>
                                        </div>
                                        <h3 class="cm-post-card__title">
                                            <a href="/comms/${post.id()}">${post.title()}</a>
                                        </h3>
                                        <div class="cm-post-card__meta">
                                            <span>Audience: <strong>${post.audienceLabel()}</strong></span>
                                            <span>By ${post.authorName()}</span>
                                            @if (post.eventStartsAt() != null)
                                                <span>Event: ${CommsHubController.formatShortInstant(post.eventStartsAt())}</span>
                                            @endif
                                            @if (post.responseDueAt() != null)
                                                <span>Due: ${CommsHubController.formatShortInstant(post.responseDueAt())}</span>
                                            @endif
                                        </div>
                                        <p class="cm-post-card__excerpt">${post.bodyExcerpt()}</p>
                                        <div class="cm-engagement">
                                            <div class="cm-engagement__row">
                                                <div class="cm-engagement__stats">
                                                    <span><strong>${post.readPercent()}%</strong> read (${post.readCount()}/${post.recipientCount()})</span>
                                                    @if (post.requiresAction())
                                                        <span><strong>${post.responseCount()}/${post.recipientCount()}</strong> responded</span>
                                                        <span><strong>${post.nonResponderCount()}</strong> non-responders</span>
                                                    @endif
                                                    @if ("rsvp".equals(post.postKind()))
                                                        <span>Attending: <strong>${post.rsvpAttendingCount()}</strong> · Maybe: ${post.rsvpMaybeCount()}</span>
                                                    @endif
                                                </div>
                                                <a class="app-button app-button--standard" href="/comms/${post.id()}">Track &amp; Nudge</a>
                                            </div>
                                            <progress class="cm-progress" value="${post.readPercent()}" max="100" aria-label="Read rate ${post.readPercent()} percent"></progress>
                                        </div>
                                    </article>
                                @endfor
                            </div>
                        </section>
                    @endif

                    <section class="b3c-box" aria-labelledby="cm-feed-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="cm-feed-title">School &amp; Class Feed</h2>
                            <span class="b3c-box__meta">${schoolName}</span>
                        </div>

                        @if (feedPosts.isEmpty() && pinnedPosts.isEmpty())
                            <p class="b3c-box__empty">No communications posts match these filters yet. Publish an announcement, RSVP event, volunteer sign-up, or family poll to get started.</p>
                            <div class="cm-actions">
                                <a class="app-button app-button--main" href="/comms/new">
                                    @template.layout.icon(name = "add")
                                    <span>Compose First Post</span>
                                </a>
                            </div>
                        @elseif (feedPosts.isEmpty())
                            <p class="b3c-box__empty">All matching posts are shown in Pinned &amp; Urgent Alerts above.</p>
                        @else
                            <div class="cm-post-list">
                                @for (var post : feedPosts)
                                    <article class="cm-post-card">
                                        <div class="cm-post-card__top">
                                            <div class="cm-badges">
                                                <span class="cm-badge cm-badge--${post.postKind()}">${post.postKindLabel()}</span>
                                                <span class="cm-badge">${post.deliveryModeLabel()}</span>
                                                @if (post.formTemplateTitle() != null && !post.formTemplateTitle().isBlank())
                                                    <span class="cm-badge">Form: ${post.formTemplateTitle()}</span>
                                                @endif
                                            </div>
                                            <span class="cm-hint b3c-num">${CommsHubController.formatShortInstant(post.publishedAt())}</span>
                                        </div>
                                        <h3 class="cm-post-card__title">
                                            <a href="/comms/${post.id()}">${post.title()}</a>
                                        </h3>
                                        <div class="cm-post-card__meta">
                                            <span>Audience: <strong>${post.audienceLabel()}</strong></span>
                                            <span>By ${post.authorName()}</span>
                                            @if (post.eventStartsAt() != null)
                                                <span>Event: ${CommsHubController.formatShortInstant(post.eventStartsAt())}</span>
                                            @endif
                                            @if (post.eventLocation() != null && !post.eventLocation().isBlank())
                                                <span>Location: ${post.eventLocation()}</span>
                                            @endif
                                            @if (post.responseDueAt() != null)
                                                <span>Due: ${CommsHubController.formatShortInstant(post.responseDueAt())}</span>
                                            @endif
                                        </div>
                                        <p class="cm-post-card__excerpt">${post.bodyExcerpt()}</p>
                                        <div class="cm-engagement">
                                            <div class="cm-engagement__row">
                                                <div class="cm-engagement__stats">
                                                    <span><strong>${post.readPercent()}%</strong> read (${post.readCount()}/${post.recipientCount()})</span>
                                                    @if (post.requiresAction())
                                                        <span><strong>${post.responseCount()}/${post.recipientCount()}</strong> responded</span>
                                                        <span><strong>${post.nonResponderCount()}</strong> non-responders</span>
                                                    @endif
                                                    @if ("rsvp".equals(post.postKind()))
                                                        <span>Attending: <strong>${post.rsvpAttendingCount()}</strong> · Maybe: ${post.rsvpMaybeCount()}</span>
                                                    @endif
                                                </div>
                                                <a class="app-button app-button--standard" href="/comms/${post.id()}">View Detail</a>
                                            </div>
                                            <progress class="cm-progress" value="${post.readPercent()}" max="100" aria-label="Read rate ${post.readPercent()} percent"></progress>
                                        </div>
                                    </article>
                                @endfor
                            </div>
                        @endif
                    </section>
                </div>

                <aside class="cm-side-col" aria-label="Custom groups and digest guidance">
                    <section class="b3c-box b3c-box--flush" aria-labelledby="cm-groups-rail-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="cm-groups-rail-title">Custom Groups</h2>
                            <a class="b3c-box__meta" href="/comms/groups">Manage</a>
                        </div>
                        @if (groups.isEmpty())
                            <p class="b3c-box__empty">No active groups in this school scope.</p>
                        @else
                            <ul class="cm-group-list">
                                @for (var g : groups)
                                    <li>
                                        <a class="cm-group-list__link${selectedGroupId != null && selectedGroupId.longValue() == g.id() ? " cm-group-list__link--active" : ""}" href="/comms?groupId=${g.id()}">
                                            <span class="cm-group-list__name">${g.name()}</span>
                                            <span class="cm-group-list__meta">${g.groupTypeLabel()} · ${g.memberCount()} members</span>
                                        </a>
                                    </li>
                                @endfor
                            </ul>
                        @endif
                    </section>

                    <section class="b3c-box" aria-labelledby="cm-digest-info-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="cm-digest-info-title">Calm Family Delivery</h2>
                        </div>
                        <p class="cm-hint">Routine announcements bundle into a single 6:00 PM Smart Digest per family unless a guardian opts into Instant Alerts. Custody-restricted and opted-out contacts are automatically enforced on every post.</p>
                        <div class="cm-actions">
                            <a class="app-button app-button--standard" href="/comms/reachability">Check Contact Hygiene</a>
                        </div>
                    </section>
                </aside>
            </div>
        </div>
    `
)
