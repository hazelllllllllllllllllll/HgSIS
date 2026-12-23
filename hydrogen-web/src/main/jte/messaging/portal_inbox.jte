@import java.util.List
@import org.hydrogen.domain.messaging.MessagingModels.FamilyDigestPreference
@import org.hydrogen.domain.messaging.MessagingModels.GuardianProfile
@import org.hydrogen.web.messaging.PortalMessagingModels
@import org.hydrogen.web.messaging.PortalMessagingModels.PortalChildOption
@import org.hydrogen.web.messaging.PortalMessagingModels.PortalInboxStats
@import org.hydrogen.web.messaging.PortalMessagingModels.PortalQuietHoursNotice
@import org.hydrogen.web.messaging.PortalMessagingModels.PortalThreadRowView
@import org.hydrogen.web.portals.PortalChromeModel
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param PortalChromeModel portalChrome = null
@param GuardianProfile guardian
@param PortalInboxStats stats
@param List<PortalThreadRowView> threads
@param List<PortalChildOption> eligibleChildren
@param Long selectedStudentId = null
@param PortalQuietHoursNotice quietHours
@param FamilyDigestPreference householdPref
@param String notice = null
@param String error = null
@template.layout.portal_shell(
    pageTitle = "Family Messages",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = "Family Portal",
    studentViewer = false,
    extraCss = "/css/messaging.css",
    main = @`
        <div class="msg-page">
            <div class="pt-context">
                <div class="pt-context__identity">
                    <h1 class="pt-title">Family Messages</h1>
                    <p class="pt-ids">
                        Two-way conversations with your children's teachers and school staff
                        · <b class="b3c-num">${stats.totalThreads()}</b> ${stats.totalThreads() == 1 ? "conversation" : "conversations"}
                        · <b class="b3c-num">${stats.unreadMessages()}</b> unread
                    </p>
                </div>
                <div class="pt-quick-links">
                    <a class="app-button app-button--main" href="/portal/digest-preferences">@template.layout.icon(name = "tune")Weekly Digest Preferences</a>
                    <a class="app-button app-button--text" href="/portal">@template.layout.icon(name = "arrow_back")Back to Family Portal</a>
                </div>
            </div>

            @if (notice != null && !notice.isBlank())
                <div class="msg-banner msg-banner--ok" role="status">
                    <div class="msg-banner__body"><p class="msg-banner__title">${notice}</p></div>
                </div>
            @endif

            @if (error != null && !error.isBlank())
                <div class="msg-banner msg-banner--danger" role="alert">
                    <div class="msg-banner__body"><p class="msg-banner__title">${error}</p></div>
                </div>
            @endif

            @if (stats.lockedChildrenCount() > 0)
                <div class="msg-banner msg-banner--warn" role="note">
                    <div class="msg-banner__body">
                        <p class="msg-banner__title">FERPA Age-18 transfer of rights is active</p>
                        <p class="msg-banner__text">
                            <b class="b3c-num">${stats.lockedChildrenCount()}</b> linked ${stats.lockedChildrenCount() == 1 ? "student is" : "students are"} not shown in Family Messages because FERPA transfers educational rights at age 18 until the student grants adult consent in their Student Portal.
                        </p>
                    </div>
                </div>
            @endif

            @if (quietHours.currentlyQuietHours())
                <div class="msg-banner msg-banner--neutral" role="note">
                    <div class="msg-banner__body">
                        <p class="msg-banner__title">Quiet hours are currently active (${quietHours.windowLabel()} · ${quietHours.timeZoneLabel()})</p>
                        <p class="msg-banner__text">
                            You can read and reply to any conversation right now. External email and text alerts pause during quiet hours@if (quietHours.nextAllowedLabel() != null) and resume at <b class="b3c-num">${quietHours.nextAllowedLabel()}</b>@endif.
                        </p>
                    </div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Family messaging summary">
                <div class="${stats.unreadMessages() > 0 ? "msg-fig--accent" : "msg-fig--ok"}">
                    <dt>Unread messages</dt>
                    <dd class="b3c-num">${stats.unreadMessages()}</dd>
                </div>
                <div class="msg-fig--indigo">
                    <dt>Open conversations</dt>
                    <dd class="b3c-num">${stats.openThreads()}</dd>
                </div>
                <div class="msg-fig--ok">
                    <dt>Eligible children</dt>
                    <dd class="b3c-num">${stats.eligibleChildrenCount()}</dd>
                </div>
                <div class="${householdPref.enabled() ? "msg-fig--neutral" : "msg-fig--warn"}">
                    <dt>Friday Weekly Digest</dt>
                    <dd>${householdPref.enabled() ? "Active" : "Paused"}</dd>
                    <p class="msg-fig__sub">${PortalMessagingModels.deliveryChannelLabel(householdPref.deliveryChannel())} · ${PortalMessagingModels.languageLabel(householdPref.preferredLanguage())}</p>
                </div>
            </dl>

            @if (eligibleChildren.size() > 1)
                <section class="b3c-box" aria-labelledby="portal-msg-filter-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="portal-msg-filter-title">Filter by student</h2>
                        <span class="b3c-box__meta b3c-num">${eligibleChildren.size()} eligible children</span>
                    </div>
                    <div class="pt-quick-links">
                        <a class="app-button ${selectedStudentId == null ? "app-button--main" : "app-button--standard"}"
                           href="/portal/messages"
                           aria-current="${selectedStudentId == null ? "true" : null}">All children</a>
                        @for (PortalChildOption child : eligibleChildren)
                            <a class="app-button ${selectedStudentId != null && selectedStudentId.longValue() == child.studentId() ? "app-button--main" : "app-button--standard"}"
                               href="/portal/messages?studentId=${child.studentId()}"
                               aria-current="${selectedStudentId != null && selectedStudentId.longValue() == child.studentId() ? "true" : null}">
                                <span data-pii-blur>${child.displayName()}</span> (Grade ${child.gradeLevel()})
                            </a>
                        @endfor
                    </div>
                </section>
            @endif

            <section class="b3c-box" aria-labelledby="portal-inbox-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="portal-inbox-title">Conversations</h2>
                    <span class="b3c-box__meta">Quiet hours: ${quietHours.windowLabel()} (${quietHours.timeZoneLabel()})</span>
                </div>

                @if (threads.isEmpty())
                    <p class="b3c-box__empty">
                        There are no teacher or school conversations in your inbox yet. When a teacher or counselor sends a message about your child, it will appear here right away.
                    </p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table b3c-table-wide pt-stack">
                            <caption class="b3c-sr-only">Teacher and school message conversations</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Conversation</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">Staff &amp; class</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Last update</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (PortalThreadRowView row : threads)
                                    <tr class="${row.unreadCount() > 0 ? "msg-row--unread" : (row.status().dbValue().equals("locked") ? "msg-row--locked" : "")}">
                                        <td data-label="Conversation">
                                            <div class="msg-cell-stack">
                                                <a href="${row.threadHref()}"><strong>${row.subject()}</strong></a>
                                                @if (row.lastMessagePreview() != null && !row.lastMessagePreview().isBlank())
                                                    <span class="msg-cell-sub" dir="${PortalMessagingModels.textDir(row.guardianLanguage())}" lang="${row.guardianLanguage().code()}">${row.lastMessagePreview()}</span>
                                                @endif
                                                <div class="msg-badge-row">
                                                    @if (row.unreadCount() > 0)
                                                        <span class="msg-tag msg-tag--unread b3c-num">${row.unreadCount()} unread</span>
                                                    @endif
                                                    <span class="msg-tag msg-tag--lang">${PortalMessagingModels.languageLabel(row.guardianLanguage())}</span>
                                                    @if (row.hasDeferredNotification())
                                                        <span class="msg-tag msg-tag--deferred">Quiet hours queued</span>
                                                    @endif
                                                </div>
                                            </div>
                                        </td>
                                        <td data-label="Student">
                                            <div class="msg-cell-stack">
                                                <strong data-pii-blur>${row.studentDisplayName()}</strong>
                                                <span class="msg-cell-sub">${row.schoolName()}</span>
                                            </div>
                                        </td>
                                        <td data-label="Staff &amp; class">
                                            <div class="msg-cell-stack">
                                                <strong>${row.staffDisplayName()}</strong>
                                                @if (!row.sectionLabel().isBlank())
                                                    <span class="msg-cell-sub">${row.sectionLabel()}</span>
                                                @endif
                                            </div>
                                        </td>
                                        <td data-label="Status">
                                            <span class="${row.statusTagClass()}">${row.statusLabel()}</span>
                                        </td>
                                        <td data-label="Last update">
                                            <span class="b3c-num">${row.lastActivityLabel()}</span>
                                        </td>
                                        <td data-label="Action" class="b3c-table-wide__actions">
                                            <a class="app-button ${row.unreadCount() > 0 ? "app-button--main" : "app-button--standard"}" href="${row.threadHref()}">Open thread</a>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box" aria-labelledby="portal-digest-callout-title">
                <div class="pt-strip-bar">
                    <div class="pt-strip-bar__info">
                        @template.layout.icon(name = "notifications")
                        <div>
                            <h2 class="b3c-box__title" id="portal-digest-callout-title">Friday Weekly Family Digest</h2>
                            <p class="b3c-quiet">
                                Choose your preferred language (English, Español, العربية, বাংলা), delivery channel, and which sections (grades, attendance, and account balances) appear in your Friday summary.
                            </p>
                        </div>
                    </div>
                    <a class="app-button app-button--standard" href="/portal/digest-preferences">@template.layout.icon(name = "settings")Manage digest preferences</a>
                </div>
            </section>
        </div>
    `
)