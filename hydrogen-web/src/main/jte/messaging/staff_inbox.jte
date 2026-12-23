@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.messaging.MessagingModels.MessageThreadSummary
@import org.hydrogen.domain.messaging.MessagingModels.MessagingPermissions
@import org.hydrogen.web.messaging.StaffMessagingModels
@import org.hydrogen.web.messaging.StaffMessagingModels.InboxStats
@import org.hydrogen.web.messaging.StaffMessagingModels.SectionFilterOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param Long selectedSchoolId = null
@param List<SectionFilterOption> sections
@param Long selectedSectionId = null
@param String statusFilter = ""
@param boolean unreadOnly = false
@param boolean schoolWideView = false
@param MessagingPermissions permissions
@param InboxStats stats
@param List<MessageThreadSummary> threads
@param String notice = null
@param String error = null
!{String schoolQuery = selectedSchoolId != null ? "?schoolId=" + selectedSchoolId : "";}
@template.layout.b3c_shell(
    pageTitle = "Family Messaging",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Messages",
    heading = "Family messaging",
    stepper = @`<span class="b3c-list-meta">We keep two-way family conversations clear, multilingual, and respectful of quiet hours · <b class="b3c-num">${stats.totalThreads()}</b> threads</span>`,
    headerActions = @`@if (permissions.canUse() || permissions.canManage())<a class="app-button app-button--main" href="/messages/new${schoolQuery}">New message</a>@endif`,
    pivots = @`
        @template.layout.pivot(label = "Inbox", href = "/messages" + schoolQuery, current = true)
        @if (permissions.canUse() || permissions.canManage())
            @template.layout.pivot(label = "New message", href = "/messages/new" + schoolQuery, current = false)
        @endif
        @if (permissions.canManageDigests())
            @template.layout.pivot(label = "Weekly digests", href = "/messages/digests" + schoolQuery, current = false)
        @endif
    `,
    extraCss = "/css/students.css,/css/messaging.css",
    main = @`
        <div class="msg-page">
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

            <dl class="b3c-figures" aria-label="Messaging inbox summary">
                <div class="msg-fig--accent">
                    <dt>Visible threads</dt>
                    <dd class="b3c-num">${stats.totalThreads()}</dd>
                    <dd class="msg-fig__sub">Two-way family conversations</dd>
                </div>
                <div class="msg-fig--ok">
                    <dt>Open threads</dt>
                    <dd class="b3c-num">${stats.openThreads()}</dd>
                    <dd class="msg-fig__sub">Active conversations ready for replies</dd>
                </div>
                <div class="${StaffMessagingModels.unreadTileClass(stats)}">
                    <dt>Unread replies</dt>
                    <dd class="b3c-num">${stats.unreadThreads()}</dd>
                    <dd class="msg-fig__sub">Threads waiting for your review</dd>
                </div>
                <div class="${StaffMessagingModels.deferredTileClass(stats)}">
                    <dt>Quiet-hours deferred</dt>
                    <dd class="b3c-num">${stats.deferredThreads()}</dd>
                    <dd class="msg-fig__sub">External alerts scheduled after quiet hours</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/messages">
                @if (schools.size() > 1)
                    <div class="app-field msg-filter-field">
                        <label class="app-field__label" for="msg-filter-school">Building</label>
                        <select class="app-field__select" id="msg-filter-school" name="schoolId">
                            <option value="">All assigned buildings</option>
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId == sc.id()}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @endif

                @if (!sections.isEmpty())
                    <div class="app-field msg-filter-field">
                        <label class="app-field__label" for="msg-filter-section">Class section</label>
                        <select class="app-field__select" id="msg-filter-section" name="sectionId">
                            <option value="">All sections</option>
                            @for (var sec : sections)
                                <option value="${sec.id()}" selected="${selectedSectionId != null && selectedSectionId == sec.id()}">${sec.label()}</option>
                            @endfor
                        </select>
                    </div>
                @endif

                <div class="app-field msg-filter-field">
                    <label class="app-field__label" for="msg-filter-status">Status</label>
                    <select class="app-field__select" id="msg-filter-status" name="status">
                        <option value="" selected="${statusFilter == null || statusFilter.isBlank()}">All statuses</option>
                        <option value="open" selected="${StaffMessagingModels.isStatus(statusFilter, "open")}">Open</option>
                        <option value="archived" selected="${StaffMessagingModels.isStatus(statusFilter, "archived")}">Archived</option>
                        <option value="locked" selected="${StaffMessagingModels.isStatus(statusFilter, "locked")}">Locked</option>
                    </select>
                </div>

                <div class="msg-filter-check">
                    <label class="app-check" for="msg-filter-unread">
                        <input class="app-check__input" id="msg-filter-unread" type="checkbox" name="unreadOnly" value="true" checked="${unreadOnly}">
                        <span>Unread only</span>
                    </label>
                </div>

                @if (permissions.canManage())
                    <div class="msg-filter-check">
                        <label class="app-check" for="msg-filter-school-wide">
                            <input class="app-check__input" id="msg-filter-school-wide" type="checkbox" name="schoolWide" value="true" checked="${schoolWideView}">
                            <span>All building threads</span>
                        </label>
                    </div>
                @endif

                <div class="msg-filter-actions">
                    <button type="submit" class="app-button app-button--standard">Apply filters</button>
                    @if (selectedSectionId != null || unreadOnly || schoolWideView || (statusFilter != null && !statusFilter.isBlank()))
                        <a class="app-button app-button--standard" href="/messages${schoolQuery}">Clear filters</a>
                    @endif
                </div>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="msg-inbox-list-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="msg-inbox-list-title">Conversations</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${threads.size()}</span> shown</span>
                </div>
                @if (threads.isEmpty())
                    <p class="b3c-box__empty">We did not find any conversations matching your filters yet. Start a new family message whenever you are ready.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Family message threads">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Two-way family message threads, participants, language, and status</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Conversation</th>
                                    <th scope="col">Student &amp; guardian</th>
                                    <th scope="col">Context</th>
                                    <th scope="col">Status &amp; alerts</th>
                                    <th scope="col">Last activity</th>
                                    <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var thread : threads)
                                    <tr class="${StaffMessagingModels.threadRowClass(thread)}">
                                        <td>
                                            <div class="msg-cell-stack">
                                                <a href="/messages/${thread.id()}"><strong>${thread.subject()}</strong></a>
                                                @if (thread.lastMessagePreview() != null && !thread.lastMessagePreview().isBlank())
                                                    <span class="msg-cell-sub">${thread.lastMessagePreview()}</span>
                                                @endif
                                            </div>
                                        </td>
                                        <td>
                                            <div class="msg-cell-stack">
                                                <span data-pii-blur><strong>${thread.studentDisplayName()}</strong></span>
                                                <span class="msg-cell-sub" data-pii-blur>${thread.guardianDisplayName()}</span>
                                            </div>
                                        </td>
                                        <td>
                                            <div class="msg-cell-stack">
                                                <span>${thread.sectionLabel() != null && !thread.sectionLabel().isBlank() ? thread.sectionLabel() : thread.schoolName()}</span>
                                                <span class="msg-cell-sub">${thread.staffDisplayName()} · ${StaffMessagingModels.languageLabel(thread.guardianLanguage())}</span>
                                            </div>
                                        </td>
                                        <td>
                                            <div class="msg-badge-row">
                                                <span class="${StaffMessagingModels.threadStatusTagClass(thread.status())}">
                                                    ${StaffMessagingModels.threadStatusLabel(thread.status())}
                                                </span>
                                                @if (thread.unreadCount() > 0)
                                                    <span class="msg-tag msg-tag--unread b3c-num">${thread.unreadCount()} unread</span>
                                                @endif
                                                @if (thread.hasDeferredNotification())
                                                    <span class="msg-tag msg-tag--deferred">Deferred quiet hours</span>
                                                @endif
                                            </div>
                                        </td>
                                        <td class="b3c-num">${StaffMessagingModels.formatShortDateTime(thread.lastMessageAt() != null ? thread.lastMessageAt() : thread.createdAt())}</td>
                                        <td class="b3c-table-wide__actions">
                                            <a class="app-button app-button--standard" href="/messages/${thread.id()}">Open thread</a>
                                        </td>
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
