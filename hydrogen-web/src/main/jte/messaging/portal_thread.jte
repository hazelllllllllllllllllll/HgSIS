@import java.util.List
@import org.hydrogen.domain.messaging.MessagingModels.GuardianProfile
@import org.hydrogen.domain.messaging.MessagingModels.MessageNotifyStatus
@import org.hydrogen.domain.messaging.MessagingModels.MessageThreadDetail
@import org.hydrogen.domain.messaging.MessagingModels.MessagingLanguage
@import org.hydrogen.domain.messaging.MessagingModels.SenderRole
@import org.hydrogen.web.messaging.PortalMessagingModels
@import org.hydrogen.web.messaging.PortalMessagingModels.PortalMessageEntryView
@import org.hydrogen.web.messaging.PortalMessagingModels.PortalQuietHoursNotice
@import org.hydrogen.web.portals.PortalChromeModel
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param PortalChromeModel portalChrome = null
@param GuardianProfile guardian
@param MessageThreadDetail detail
@param List<PortalMessageEntryView> messages
@param boolean anyTranslated = false
@param boolean anyDeferred = false
@param String viewMode = "both"
@param MessagingLanguage threadLanguage
@param boolean translationActive = false
@param PortalQuietHoursNotice quietHours
@param String notice = null
@param String error = null
!{var thread = detail.thread();}
@template.layout.portal_shell(
    pageTitle = "Message Conversation",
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
                    <h1 class="pt-title">${detail.ferpaAge18Locked() ? "Conversation Locked" : thread.subject()}</h1>
                    <p class="pt-ids">
                        @if (detail.ferpaAge18Locked())
                            FERPA Age-18 transfer of rights is active for this conversation
                        @else
                            With <b>${thread.staffDisplayName()}</b>
                            @if (thread.sectionLabel() != null && !thread.sectionLabel().isBlank()) · ${thread.sectionLabel()}@endif
                            · <b class="b3c-num">${messages.size()}</b> ${messages.size() == 1 ? "message" : "messages"}
                        @endif
                    </p>
                </div>
                <div class="pt-quick-links">
                    <a class="app-button app-button--standard" href="/portal/digest-preferences">@template.layout.icon(name = "tune")Digest Preferences</a>
                    <a class="app-button app-button--text" href="/portal/messages">@template.layout.icon(name = "arrow_back")Back to Messages</a>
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

            @if (detail.ferpaAge18Locked())
                <section class="msg-banner msg-banner--warn" role="alert" aria-label="FERPA Age-18 lock">
                    <div class="msg-banner__body">
                        <p class="msg-banner__title">FERPA Age-18 transfer of rights — adult student consent required</p>
                        <p class="msg-banner__text">${PortalMessagingModels.lockReasonMessage("ferpa_age_18")}</p>
                    </div>
                </section>
            @else
                @if (!detail.canReply())
                    <div class="msg-banner msg-banner--neutral" role="status">
                        <div class="msg-banner__body">
                            <p class="msg-banner__title">This conversation is read-only</p>
                            <p class="msg-banner__text">${PortalMessagingModels.lockReasonMessage(detail.lockReason())}</p>
                        </div>
                    </div>
                @endif

                <div class="msg-banner ${quietHours.currentlyQuietHours() || anyDeferred ? "msg-banner--warn" : "msg-banner--neutral"}" role="note">
                    <div class="msg-banner__body">
                        <p class="msg-banner__title">
                            @if (quietHours.currentlyQuietHours())
                                Quiet hours are active (${quietHours.windowLabel()} · ${quietHours.timeZoneLabel()})
                            @else
                                Quiet hours policy: ${quietHours.windowLabel()} (${quietHours.timeZoneLabel()})
                            @endif
                        </p>
                        <p class="msg-banner__text">
                            @if (quietHours.currentlyQuietHours())
                                Replies save to this portal thread immediately, and external notifications wait until quiet hours end@if (quietHours.nextAllowedLabel() != null) (<b class="b3c-num">${quietHours.nextAllowedLabel()}</b>)@endif.
                            @else
                                Your replies are saved immediately in the portal. External email and text alerts automatically pause during quiet hours so staff and families are not disturbed overnight.
                            @endif
                        </p>
                    </div>
                </div>

                <section class="msg-meta-strip" aria-label="Conversation details">
                    <div class="msg-meta-strip__item">
                        <span class="msg-meta-strip__label">Student</span>
                        <span class="msg-meta-strip__value" data-pii-blur>${thread.studentDisplayName()}</span>
                    </div>
                    <div class="msg-meta-strip__item">
                        <span class="msg-meta-strip__label">Staff member</span>
                        <span class="msg-meta-strip__value">${thread.staffDisplayName()}</span>
                    </div>
                    <div class="msg-meta-strip__item">
                        <span class="msg-meta-strip__label">School &amp; class</span>
                        <span class="msg-meta-strip__value">${thread.sectionLabel() != null && !thread.sectionLabel().isBlank() ? thread.sectionLabel() : thread.schoolName()}</span>
                    </div>
                    <div class="msg-meta-strip__item">
                        <span class="msg-meta-strip__label">Preferred language</span>
                        <span class="msg-tag msg-tag--lang">${PortalMessagingModels.languageLabel(threadLanguage)}</span>
                    </div>
                    <div class="msg-meta-strip__item">
                        <span class="msg-meta-strip__label">Status</span>
                        <span class="${PortalMessagingModels.threadStatusTagClass(thread.status())}">${PortalMessagingModels.threadStatusLabel(thread.status())}</span>
                    </div>
                </section>

                <section class="b3c-box" aria-labelledby="portal-thread-history-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="portal-thread-history-title">Messages</h2>
                        @if (anyTranslated)
                            <div class="pt-quick-links" role="group" aria-label="Message language view">
                                <a class="app-button ${"both".equals(viewMode) ? "app-button--main" : "app-button--standard"}"
                                   href="/portal/messages/${thread.id()}?view=both"
                                   aria-current="${"both".equals(viewMode) ? "true" : null}">Original &amp; translated</a>
                                <a class="app-button ${"translated".equals(viewMode) ? "app-button--main" : "app-button--standard"}"
                                   href="/portal/messages/${thread.id()}?view=translated"
                                   aria-current="${"translated".equals(viewMode) ? "true" : null}">Translated</a>
                                <a class="app-button ${"original".equals(viewMode) ? "app-button--main" : "app-button--standard"}"
                                   href="/portal/messages/${thread.id()}?view=original"
                                   aria-current="${"original".equals(viewMode) ? "true" : null}">Original only</a>
                            </div>
                        @else
                            <span class="b3c-box__meta">${translationActive ? "Automatic translation ready when languages differ" : "Showing original messages verbatim"}</span>
                        @endif
                    </div>

                    @if (messages.isEmpty())
                        <p class="b3c-box__empty">No messages have been posted in this conversation yet.</p>
                    @else
                        <div class="msg-timeline">
                            @for (PortalMessageEntryView msg : messages)
                                <article class="msg-entry ${msg.senderRole() == SenderRole.STAFF ? "msg-entry--staff" : "msg-entry--guardian"}">
                                    <div class="msg-entry__head">
                                        <div class="msg-entry__sender">
                                            @if (msg.senderRole() == SenderRole.GUARDIAN)
                                                <span data-pii-blur>${msg.senderDisplayName()}</span>
                                                <span class="msg-tag msg-tag--lang">You</span>
                                            @else
                                                <span>${msg.senderDisplayName()}</span>
                                                <span class="msg-tag">School staff</span>
                                            @endif
                                        </div>
                                        <div class="msg-entry__meta">
                                            <span class="${msg.notifyStatusTagClass()}">
                                                ${msg.notifyStatusLabel()}@if (msg.notifyStatus() == MessageNotifyStatus.DEFERRED_QUIET_HOURS && msg.deferredUntilLabel() != null) · ${msg.deferredUntilLabel()}@endif
                                            </span>
                                            <time class="b3c-num">${msg.createdAtLabel()}</time>
                                        </div>
                                    </div>

                                    @if (msg.hasTranslation() && "both".equals(viewMode))
                                        <div class="msg-entry__bodies msg-entry__bodies--dual">
                                            <div class="msg-body-pane msg-body-pane--translated"
                                                 dir="${PortalMessagingModels.textDir(msg.translatedLanguage())}"
                                                 lang="${msg.translatedLanguage().code()}">
                                                <div class="msg-body-pane__label">
                                                    <span>${PortalMessagingModels.translationBadgeLabel(msg.translationProvider(), msg.translatedLanguage())}</span>
                                                    @if (msg.translatedLanguage().isRtl())
                                                        <span class="msg-tag msg-tag--lang">RTL</span>
                                                    @endif
                                                </div>
                                                <p class="msg-body-pane__text">${msg.translatedBody()}</p>
                                            </div>
                                            <div class="msg-body-pane"
                                                 dir="${PortalMessagingModels.textDir(msg.originalLanguage())}"
                                                 lang="${msg.originalLanguage().code()}">
                                                <div class="msg-body-pane__label">
                                                    <span>Original · ${PortalMessagingModels.languageLabel(msg.originalLanguage())}</span>
                                                    @if (msg.originalLanguage().isRtl())
                                                        <span class="msg-tag msg-tag--lang">RTL</span>
                                                    @endif
                                                </div>
                                                <p class="msg-body-pane__text">${msg.originalBody()}</p>
                                            </div>
                                        </div>
                                    @elseif (msg.hasTranslation() && "translated".equals(viewMode))
                                        <div class="msg-entry__bodies">
                                            <div class="msg-body-pane msg-body-pane--translated"
                                                 dir="${PortalMessagingModels.textDir(msg.translatedLanguage())}"
                                                 lang="${msg.translatedLanguage().code()}">
                                                <div class="msg-body-pane__label">
                                                    <span>${PortalMessagingModels.translationBadgeLabel(msg.translationProvider(), msg.translatedLanguage())}</span>
                                                    <span class="msg-tag msg-tag--translated">Translated</span>
                                                </div>
                                                <p class="msg-body-pane__text">${msg.translatedBody()}</p>
                                            </div>
                                            <details class="pt-disclosure">
                                                <summary>Show original message (${PortalMessagingModels.languageLabel(msg.originalLanguage())})</summary>
                                                <div class="msg-body-pane"
                                                     dir="${PortalMessagingModels.textDir(msg.originalLanguage())}"
                                                     lang="${msg.originalLanguage().code()}">
                                                    <p class="msg-body-pane__text">${msg.originalBody()}</p>
                                                </div>
                                            </details>
                                        </div>
                                    @else
                                        <div class="msg-entry__bodies">
                                            <div class="msg-body-pane"
                                                 dir="${PortalMessagingModels.textDir(msg.originalLanguage())}"
                                                 lang="${msg.originalLanguage().code()}">
                                                <div class="msg-body-pane__label">
                                                    <span>Original · ${PortalMessagingModels.languageLabel(msg.originalLanguage())}</span>
                                                    @if (msg.originalLanguage().isRtl())
                                                        <span class="msg-tag msg-tag--lang">RTL</span>
                                                    @endif
                                                </div>
                                                <p class="msg-body-pane__text">${msg.originalBody()}</p>
                                            </div>
                                            @if (msg.hasTranslation())
                                                <details class="pt-disclosure">
                                                    <summary>Show translated message (${PortalMessagingModels.languageLabel(msg.translatedLanguage())})</summary>
                                                    <div class="msg-body-pane msg-body-pane--translated"
                                                         dir="${PortalMessagingModels.textDir(msg.translatedLanguage())}"
                                                         lang="${msg.translatedLanguage().code()}">
                                                        <p class="msg-body-pane__text">${msg.translatedBody()}</p>
                                                    </div>
                                                </details>
                                            @endif
                                        </div>
                                    @endif
                                </article>
                            @endfor
                        </div>
                    @endif
                </section>

                @if (detail.canReply())
                    <section class="b3c-box" aria-labelledby="portal-reply-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="portal-reply-title">Reply to ${thread.staffDisplayName()}</h2>
                            <span class="b3c-box__meta">Saved immediately in this conversation</span>
                        </div>
                        <form class="msg-form-grid" method="post" action="/portal/messages/${thread.id()}">
                            @template.layout.csrf()
                            @if (!"both".equals(viewMode))
                                <input type="hidden" name="view" value="${viewMode}">
                            @endif

                            <div class="app-field">
                                <label class="app-field__label" for="portal-reply-language">Your message language</label>
                                <select class="app-field__select" id="portal-reply-language" name="originalLanguage">
                                    @for (MessagingLanguage lang : MessagingLanguage.values())
                                        <option value="${lang.code()}" selected="${lang == threadLanguage}">${PortalMessagingModels.languageLabel(lang)}</option>
                                    @endfor
                                </select>
                            </div>

                            <div class="app-field msg-form-grid__full">
                                <label class="app-field__label" for="portal-reply-body">Message</label>
                                <textarea class="msg-textarea"
                                          id="portal-reply-body"
                                          name="body"
                                          maxlength="4000"
                                          required
                                          dir="${PortalMessagingModels.textDir(threadLanguage)}"
                                          lang="${threadLanguage.code()}"
                                          placeholder="Write your reply here"></textarea>
                                <p class="msg-field-hint">
                                    Your original wording is always preserved verbatim. Quiet hours (${quietHours.windowLabel()} · ${quietHours.timeZoneLabel()}) hold external alerts overnight without delaying your reply here.
                                </p>
                            </div>

                            <div class="msg-form-actions">
                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "send")Send reply</button>
                                <a class="app-button app-button--standard" href="/portal/messages">Cancel</a>
                            </div>
                        </form>
                    </section>
                @endif
            @endif
        </div>
    `
)