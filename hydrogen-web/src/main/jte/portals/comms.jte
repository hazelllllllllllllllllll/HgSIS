@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.comms.CommsModels.FamilyFeedPostView
@import org.hydrogen.domain.comms.CommsModels.GuardianDeliveryPrefs
@import org.hydrogen.domain.comms.CommsModels.PostItemView
@import org.hydrogen.web.comms.PortalCommsController.PostLabels
@import org.hydrogen.web.portals.PortalChromeModel
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param PortalChromeModel portalChrome = null
@param List<FamilyFeedPostView> actionNeededPosts
@param List<FamilyFeedPostView> newsFeedPosts
@param Map<Long, PostLabels> labels
@param GuardianDeliveryPrefs prefs
@param String notice = null
@param String error = null
@template.layout.portal_shell(
    pageTitle = "School Feed",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = "Family Portal",
    studentViewer = false,
    extraCss = "/css/comms-portal.css",
    main = @`
        !{var digestHour = prefs.digestHourLocal();
          var digestLabel = (digestHour % 12 == 0 ? 12 : digestHour % 12) + ":00 " + (digestHour >= 12 ? "PM" : "AM");
          var sections = java.util.List.of(actionNeededPosts, newsFeedPosts);}
        <div class="cm-page">
            <div class="pt-context">
                <div class="pt-context__identity">
                    <h1 class="pt-title">School Feed</h1>
                    <p class="pt-ids">
                        <b class="b3c-num">${actionNeededPosts.size()}</b> ${actionNeededPosts.size() == 1 ? "item needs" : "items need"} your attention
                        · <b class="b3c-num">${newsFeedPosts.size()}</b> ${newsFeedPosts.size() == 1 ? "update" : "updates"} from your schools
                    </p>
                </div>
                <div class="pt-quick-links">
                    <a class="app-button app-button--text" href="/portal">@template.layout.icon(name = "arrow_back")Back to Family Portal</a>
                </div>
            </div>

            @if (notice != null && !notice.isBlank())
                <div class="b3c-banner b3c-banner--ok" role="status" data-toast>
                    @template.layout.icon(name = "check_circle")
                    <span>${notice}</span>
                </div>
            @endif

            @if (error != null && !error.isBlank())
                <div class="b3c-banner b3c-banner--danger" role="alert">
                    @template.layout.icon(name = "error")
                    <span>${error}</span>
                </div>
            @endif

            <section class="b3c-box cm-prefs" aria-labelledby="cm-prefs-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cm-prefs-title">How you hear from your schools</h2>
                    <span class="b3c-box__meta">${prefs.isSmartDigest() ? "Daily Smart Digest at " + digestLabel : "Instant alerts"}</span>
                </div>
                <form method="post" action="/portal/comms/prefs" class="cm-prefs__form">
                    @template.layout.csrf()
                    <fieldset class="cm-prefs__group">
                        <legend class="cm-prefs__legend">Routine posts</legend>
                        <label class="app-check">
                            <input class="app-check__input" type="radio" name="deliveryMode" value="smart_digest" checked="${prefs.isSmartDigest()}">
                            <span><strong>Daily Smart Digest at ${digestLabel}</strong> — one calm message each day that bundles every routine post.</span>
                        </label>
                        <label class="app-check">
                            <input class="app-check__input" type="radio" name="deliveryMode" value="instant" checked="${!prefs.isSmartDigest()}">
                            <span><strong>Instant alerts</strong> — hear about each post as soon as it is published.</span>
                        </label>
                    </fieldset>
                    <fieldset class="cm-prefs__group">
                        <legend class="cm-prefs__legend">Channels</legend>
                        <label class="app-check">
                            <input class="app-check__input" type="checkbox" name="preferEmail" value="1" checked="${prefs.preferEmail()}">
                            <span>Email</span>
                        </label>
                        <label class="app-check">
                            <input class="app-check__input" type="checkbox" name="preferSms" value="1" checked="${prefs.preferSms()}">
                            <span>Text message</span>
                        </label>
                        <p class="cm-note">Urgent alerts from your school always reach you right away, whichever option you choose.</p>
                    </fieldset>
                    <div class="cm-prefs__actions">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "check")Save preferences</button>
                    </div>
                </form>
            </section>

            @for (int s = 0; s < 2; s++)
                !{var posts = sections.get(s);
                  boolean actionSection = s == 0;}
                <section class="b3c-box cm-section${actionSection ? " cm-section--action" : ""}" aria-labelledby="cm-section-title-${s}">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="cm-section-title-${s}">${actionSection ? "Action Needed" : "School & Class Feed"}</h2>
                        <span class="b3c-box__meta"><b class="b3c-num">${posts.size()}</b> ${posts.size() == 1 ? "post" : "posts"}</span>
                    </div>
                    @if (posts.isEmpty())
                        <p class="b3c-box__empty">${actionSection ? "You are all caught up. Nothing needs a response right now." : "There are no school or class updates yet."}</p>
                    @else
                        <div class="cm-feed">
                            @for (var post : posts)
                                !{var postLabels = labels.get(post.recipientId());}
                                <article class="cm-post${post.urgent() ? " cm-post--urgent" : ""}${post.pinned() ? " cm-post--pinned" : ""}" id="post-${post.recipientId()}" aria-labelledby="cm-post-title-${post.recipientId()}">
                                    <header class="cm-post__head">
                                        <div class="cm-post__heading">
                                            <h3 class="cm-post__title" id="cm-post-title-${post.recipientId()}">${post.title()}</h3>
                                            <p class="cm-post__meta">
                                                <span class="b3c-chip${post.urgent() ? " b3c-chip--alert" : (post.actionNeeded() ? " b3c-chip--warn" : "")}">${post.postKindLabel()}</span>
                                                @if (post.pinned())
                                                    <span class="b3c-chip b3c-chip--info">@template.layout.icon(name = "push_pin")Pinned</span>
                                                @endif
                                                <span>${post.audienceLabel()}</span>
                                                @if (postLabels != null && postLabels.published() != null)
                                                    <span>· ${postLabels.published()}</span>
                                                @endif
                                                @if (post.studentFirstName() != null && !post.studentFirstName().isBlank())
                                                    <span>· For <span data-pii-blur>${post.studentFirstName()}</span></span>
                                                @endif
                                            </p>
                                        </div>
                                    </header>

                                    @if (post.bodyText() != null && !post.bodyText().isBlank())
                                        <p class="cm-post__body">${post.bodyText()}</p>
                                    @endif

                                    @if ((postLabels != null && postLabels.event() != null) || (post.eventLocation() != null && !post.eventLocation().isBlank()) || (postLabels != null && postLabels.due() != null))
                                        <dl class="cm-facts">
                                            @if (postLabels != null && postLabels.event() != null)
                                                <div><dt>When</dt><dd class="b3c-num">${postLabels.event()}</dd></div>
                                            @endif
                                            @if (post.eventLocation() != null && !post.eventLocation().isBlank())
                                                <div><dt>Where</dt><dd>${post.eventLocation()}</dd></div>
                                            @endif
                                            @if (postLabels != null && postLabels.due() != null)
                                                <div><dt>Please respond by</dt><dd class="b3c-num">${postLabels.due()}</dd></div>
                                            @endif
                                        </dl>
                                    @endif

                                    @if ("rsvp".equals(post.postKind()))
                                        <form method="post" action="/portal/comms/${post.recipientId()}/rsvp" class="cm-actions" aria-label="RSVP">
                                            @template.layout.csrf()
                                            <button type="submit" name="status" value="attending" class="app-button app-button--${"attending".equals(post.myRsvpStatus()) ? "main" : "standard"}" aria-pressed="${"attending".equals(post.myRsvpStatus()) ? "true" : "false"}">@template.layout.icon(name = "check")Attending</button>
                                            <button type="submit" name="status" value="maybe" class="app-button app-button--${"maybe".equals(post.myRsvpStatus()) ? "main" : "standard"}" aria-pressed="${"maybe".equals(post.myRsvpStatus()) ? "true" : "false"}">@template.layout.icon(name = "info")Maybe</button>
                                            <button type="submit" name="status" value="not_attending" class="app-button app-button--${"not_attending".equals(post.myRsvpStatus()) ? "main" : "standard"}" aria-pressed="${"not_attending".equals(post.myRsvpStatus()) ? "true" : "false"}">@template.layout.icon(name = "close")Cannot attend</button>
                                        </form>
                                    @elseif ("signup".equals(post.postKind()))
                                        <ul class="cm-items" aria-label="Sign-up slots">
                                            @for (PostItemView item : post.items())
                                                @if (!"poll_option".equals(item.itemKind()))
                                                    !{boolean mine = post.myClaimedItemIds().contains(item.id());}
                                                    <li class="cm-item">
                                                        <div class="cm-item__text">
                                                            <strong>${item.label()}</strong>
                                                            @if (item.detailText() != null && !item.detailText().isBlank())
                                                                <span class="cm-note">${item.detailText()}</span>
                                                            @endif
                                                            <span class="cm-note"><b class="b3c-num">${item.remaining()}</b> of <b class="b3c-num">${item.quantityNeeded()}</b> still needed</span>
                                                        </div>
                                                        @if (mine)
                                                            <form method="post" action="/portal/comms/${post.recipientId()}/release" class="cm-item__form">
                                                                @template.layout.csrf()
                                                                <input type="hidden" name="itemId" value="${item.id()}">
                                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")You signed up</span>
                                                                <button type="submit" class="app-button app-button--text">Release my spot</button>
                                                            </form>
                                                        @elseif (item.isFull())
                                                            <span class="b3c-chip">Full</span>
                                                        @else
                                                            <form method="post" action="/portal/comms/${post.recipientId()}/claim" class="cm-item__form">
                                                                @template.layout.csrf()
                                                                <input type="hidden" name="itemId" value="${item.id()}">
                                                                <label class="cm-qty" for="qty-${post.recipientId()}-${item.id()}">
                                                                    <span class="cm-qty__label">Quantity</span>
                                                                    <input class="app-field__input cm-qty__input" id="qty-${post.recipientId()}-${item.id()}" name="qty" type="number" min="1" max="${Math.max(1, item.remaining())}" value="1">
                                                                </label>
                                                                <button type="submit" class="app-button app-button--main">Sign me up</button>
                                                            </form>
                                                        @endif
                                                    </li>
                                                @endif
                                            @endfor
                                        </ul>
                                    @elseif ("poll".equals(post.postKind()))
                                        <form method="post" action="/portal/comms/${post.recipientId()}/poll" class="cm-actions cm-actions--stack" aria-label="Poll choices">
                                            @template.layout.csrf()
                                            @for (PostItemView item : post.items())
                                                @if ("poll_option".equals(item.itemKind()))
                                                    <button type="submit" name="itemId" value="${item.id()}" class="app-button app-button--${post.myPollItemId() != null && post.myPollItemId() == item.id() ? "main" : "standard"}" aria-pressed="${post.myPollItemId() != null && post.myPollItemId() == item.id() ? "true" : "false"}">${item.label()}</button>
                                                @endif
                                            @endfor
                                        </form>
                                    @else
                                        <div class="cm-actions">
                                            @if ("form_notice".equals(post.postKind()) && post.formTemplateId() != null)
                                                <a class="app-button app-button--main" href="/portal">@template.layout.icon(name = "description")Open ${post.formTemplateTitle() != null ? post.formTemplateTitle() : "the form"}</a>
                                            @endif
                                            @if ("urgent".equals(post.postKind()) || "form_notice".equals(post.postKind()) || post.actionNeeded())
                                                <form method="post" action="/portal/comms/${post.recipientId()}/ack" class="cm-item__form">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "check")Acknowledge</button>
                                                </form>
                                            @endif
                                        </div>
                                    @endif
                                </article>
                            @endfor
                        </div>
                    @endif
                </section>
            @endfor
        </div>
    `
)
