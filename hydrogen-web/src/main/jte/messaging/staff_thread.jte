@import org.hydrogen.domain.messaging.MessagingModels.MessageNotifyStatus
@import org.hydrogen.domain.messaging.MessagingModels.MessageThreadDetail
@import org.hydrogen.domain.messaging.MessagingModels.MessagingLanguage
@import org.hydrogen.domain.messaging.MessagingModels.MessagingPermissions
@import org.hydrogen.domain.messaging.MessagingModels.SenderRole
@import org.hydrogen.domain.messaging.MessagingModels.ThreadStatus
@import org.hydrogen.web.messaging.StaffMessagingModels
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param MessagingPermissions permissions
@param MessageThreadDetail detail
@param boolean translationEnabled = false
@param String notice = null
@param String error = null
!{var thread = detail.thread();}
@template.layout.b3c_shell(
    pageTitle = "Message Thread",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Messages",
    heading = thread.subject(),
    stepper = @`<span class="b3c-list-meta">We preserve every message verbatim alongside any verified translation · <b class="b3c-num">${detail.messages().size()}</b> messages</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/messages?schoolId=${thread.schoolId()}">Back to inbox</a>`,
    pivots = @`
        @template.layout.pivot(label = "Inbox", href = "/messages?schoolId=" + thread.schoolId(), current = false)
        @template.layout.pivot(label = "Conversation", href = "/messages/" + thread.id(), current = true)
        @if (permissions.canManageDigests())
            @template.layout.pivot(label = "Weekly digests", href = "/messages/digests?schoolId=" + thread.schoolId(), current = false)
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
            @if (detail.ferpaAge18Locked())
                <div class="msg-banner msg-banner--warn" role="status">
                    <div class="msg-banner__body">
                        <p class="msg-banner__title">FERPA Age-18 transfer of rights is active for this student</p>
                        <p class="msg-banner__text">We hold new guardian replies until an active, unrevoked adult student consent waiver is recorded.</p>
                    </div>
                </div>
            @elseif (!detail.canReply() && detail.lockReason() != null && !detail.lockReason().isBlank())
                <div class="msg-banner msg-banner--neutral" role="status">
                    <div class="msg-banner__body">
                        <p class="msg-banner__title">Replies are paused for this conversation</p>
                        <p class="msg-banner__text">${detail.lockReason()}</p>
                    </div>
                </div>
            @endif

            <section class="msg-meta-strip" aria-label="Conversation participants and status">
                <div class="msg-meta-strip__item">
                    <span class="msg-meta-strip__label">Student</span>
                    <span class="msg-meta-strip__value" data-pii-blur>${thread.studentDisplayName()}</span>
                </div>
                <div class="msg-meta-strip__item">
                    <span class="msg-meta-strip__label">Guardian</span>
                    <span class="msg-meta-strip__value" data-pii-blur>${thread.guardianDisplayName()}</span>
                </div>
                <div class="msg-meta-strip__item">
                    <span class="msg-meta-strip__label">Family language</span>
                    <span class="msg-tag msg-tag--lang">${StaffMessagingModels.languageLabel(thread.guardianLanguage())}</span>
                </div>
                <div class="msg-meta-strip__item">
                    <span class="msg-meta-strip__label">Building &amp; class</span>
                    <span class="msg-meta-strip__value">${thread.sectionLabel() != null && !thread.sectionLabel().isBlank() ? thread.sectionLabel() : thread.schoolName()}</span>
                </div>
                <div class="msg-meta-strip__item">
                    <span class="msg-meta-strip__label">Status</span>
                    <span class="${StaffMessagingModels.threadStatusTagClass(thread.status())}">${StaffMessagingModels.threadStatusLabel(thread.status())}</span>
                </div>
                @if (detail.canManageThread())
                    <div class="msg-meta-strip__actions">
                        @if (thread.status() != ThreadStatus.OPEN)
                            <form method="post" action="/messages/${thread.id()}/status" class="msg-inline-form">
                                @template.layout.csrf()
                                <input type="hidden" name="status" value="open">
                                <button type="submit" class="app-button app-button--standard">Reopen thread</button>
                            </form>
                        @endif
                        @if (thread.status() != ThreadStatus.ARCHIVED)
                            <form method="post" action="/messages/${thread.id()}/status" class="msg-inline-form">
                                @template.layout.csrf()
                                <input type="hidden" name="status" value="archived">
                                <button type="submit" class="app-button app-button--standard">Archive</button>
                            </form>
                        @endif
                        @if (thread.status() != ThreadStatus.LOCKED)
                            <form method="post" action="/messages/${thread.id()}/status" class="msg-inline-form">
                                @template.layout.csrf()
                                <input type="hidden" name="status" value="locked">
                                <button type="submit" class="app-button app-button--standard">Lock thread</button>
                            </form>
                        @endif
                    </div>
                @endif
            </section>

            <section class="b3c-box" aria-labelledby="msg-timeline-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="msg-timeline-title">Message history</h2>
                    <span class="b3c-box__meta">
                        ${translationEnabled ? "ZDR-verified automatic translation enabled" : "Original messages only (translation off)"}
                    </span>
                </div>

                @if (detail.messages().isEmpty())
                    <p class="b3c-box__empty">No messages in this thread yet. Send a note below to start the conversation.</p>
                @else
                    <div class="msg-timeline">
                        @for (var msg : detail.messages())
                            <article class="${StaffMessagingModels.messageEntryClass(msg.senderRole())}">
                                <header class="msg-entry__head">
                                    <div class="msg-entry__sender">
                                        @if (msg.senderRole() == SenderRole.GUARDIAN)
                                            <span data-pii-blur>${msg.senderDisplayName()}</span>
                                            <span class="msg-tag msg-tag--lang">Guardian</span>
                                        @else
                                            <span>${msg.senderDisplayName()}</span>
                                            <span class="msg-tag">Staff</span>
                                        @endif
                                    </div>
                                    <div class="msg-entry__meta">
                                        <span class="${StaffMessagingModels.notifyStatusTagClass(msg.notifyStatus())}">
                                            ${StaffMessagingModels.notifyStatusLabel(msg.notifyStatus())}@if (msg.notifyStatus() == MessageNotifyStatus.DEFERRED_QUIET_HOURS && msg.deferredUntil() != null) · until ${StaffMessagingModels.formatShortDateTime(msg.deferredUntil())}@endif
                                        </span>
                                        <time class="b3c-num">${StaffMessagingModels.formatDateTime(msg.createdAt())}</time>
                                    </div>
                                </header>

                                <div class="${StaffMessagingModels.messageBodiesClass(msg.hasTranslation())}">
                                    <div class="msg-body-pane" dir="${StaffMessagingModels.textDir(msg.originalLanguage())}" lang="${msg.originalLanguage().code()}">
                                        <div class="msg-body-pane__label">
                                            <span>Original · ${StaffMessagingModels.languageLabel(msg.originalLanguage())}</span>
                                            @if (msg.originalLanguage().isRtl())
                                                <span class="msg-tag msg-tag--lang">RTL</span>
                                            @endif
                                        </div>
                                        <p class="msg-body-pane__text">${msg.originalBody()}</p>
                                    </div>

                                    @if (msg.hasTranslation())
                                        <div class="msg-body-pane msg-body-pane--translated" dir="${StaffMessagingModels.textDir(msg.translatedLanguage())}" lang="${msg.translatedLanguage().code()}">
                                            <div class="msg-body-pane__label">
                                                <span>${StaffMessagingModels.translationBadgeLabel(msg.translationProvider(), msg.translatedLanguage())}</span>
                                                <span class="msg-tag msg-tag--translated">Translated</span>
                                            </div>
                                            <p class="msg-body-pane__text">${msg.translatedBody()}</p>
                                        </div>
                                    @endif
                                </div>
                            </article>
                        @endfor
                    </div>
                @endif
            </section>

            @if (detail.canReply())
                <section class="b3c-box" aria-labelledby="msg-reply-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="msg-reply-title">Send a reply</h2>
                        <span class="b3c-box__meta">Saved immediately in the family portal</span>
                    </div>
                    <p class="b3c-quiet">We save your reply right away in the family portal. External email or SMS alerts wait automatically if quiet hours are active.</p>
                    <form class="msg-form-grid" method="post" action="/messages/${thread.id()}">
                        @template.layout.csrf()

                        <div class="app-field">
                            <label class="app-field__label" for="msg-reply-lang">Message language</label>
                            <select class="app-field__select" id="msg-reply-lang" name="originalLanguage">
                                @for (var lang : MessagingLanguage.values())
                                    <option value="${lang.code()}" selected="${lang == MessagingLanguage.EN}">${StaffMessagingModels.languageLabel(lang)}</option>
                                @endfor
                            </select>
                        </div>

                        <div class="app-field msg-form-grid__full">
                            <label class="app-field__label" for="msg-reply-body">Reply message</label>
                            <textarea class="msg-textarea" id="msg-reply-body" name="body" maxlength="4000" required
                                      placeholder="Write a clear, supportive update for the family"></textarea>
                        </div>

                        <div class="msg-form-actions">
                            <button type="submit" class="app-button app-button--main">Send reply</button>
                            <a class="app-button app-button--standard" href="/messages?schoolId=${thread.schoolId()}">Return to inbox</a>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
