@import org.hydrogen.domain.comms.CommsModels.FamilyFeedPostView
@import org.hydrogen.domain.comms.CommsModels.MagicLinkRespondView
@import org.hydrogen.domain.comms.CommsModels.PostItemView
@param String districtName
@param String schoolName = null
@param String brandThemeHref = null
@param String logoUrl = null
@param String accentClass = "school-color--blue"
@param String token
@param MagicLinkRespondView view
@param FamilyFeedPostView post
@param boolean expired = false
@param boolean saved = false
@param String errorMessage = null
@param String eventLabel = null
@param String dueLabel = null
!{var brandName = schoolName != null && !schoolName.isBlank() ? schoolName : districtName;
  var actionBase = "/comms/respond/" + token;}
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="referrer" content="no-referrer">
    <meta name="robots" content="noindex, nofollow">
    <title>${post.title()} · ${brandName}</title>
    <link rel="preload" href="/css/fonts/l24-icons.woff2" as="font" type="font/woff2" crossorigin>
    <link rel="preload" href="/css/fonts/segoe-ui-symbol-icons.woff2" as="font" type="font/woff2" crossorigin>
    <link rel="stylesheet" href="/css/b3c.css">
    @if (brandThemeHref != null)
        <link rel="stylesheet" href="${brandThemeHref}">
    @endif
    <link rel="stylesheet" href="/css/comms-portal.css">
</head>
<body class="${accentClass} cm-pub-body">
<a class="b3c-skip" href="#cm-pub-main">Skip to the post</a>
<header class="cm-pub-header">
    <div class="cm-pub-header__inner">
        <div class="cm-pub-brand">
            @if (logoUrl != null)
                <img class="cm-pub-brand__logo" src="${logoUrl}" alt="">
            @endif
            <div class="cm-pub-brand__text">
                <span class="cm-pub-brand__eyebrow">${districtName}</span>
                <p class="cm-pub-brand__title">${brandName}</p>
            </div>
        </div>
    </div>
</header>

<main id="cm-pub-main" class="cm-pub-main">
    @if (view.guardianFirstName() != null && !view.guardianFirstName().isBlank())
        <p class="cm-pub-greeting">Hello ${view.guardianFirstName()}, here is your update from ${brandName}.</p>
    @endif

    @if (saved)
        <div class="b3c-banner b3c-banner--ok" role="status">
            @template.layout.icon(name = "check_circle")
            <span>Thank you. We saved your response.</span>
        </div>
    @endif

    @if (errorMessage != null && !errorMessage.isBlank())
        <div class="b3c-banner b3c-banner--danger" role="alert">
            @template.layout.icon(name = "error")
            <span>${errorMessage}</span>
        </div>
    @endif

    @if (expired)
        <div class="b3c-banner b3c-banner--warn" role="alert">
            @template.layout.icon(name = "warning")
            <span>This response link has expired, so you can read the post but cannot change your response. Please ask the school to send a new link.</span>
        </div>
    @endif

    <article class="cm-post${post.urgent() ? " cm-post--urgent" : ""}" aria-labelledby="cm-pub-title">
        <header class="cm-post__head">
            <div class="cm-post__heading">
                <h1 class="cm-post__title" id="cm-pub-title">${post.title()}</h1>
                <p class="cm-post__meta">
                    <span class="b3c-chip${post.urgent() ? " b3c-chip--alert" : (post.actionNeeded() ? " b3c-chip--warn" : "")}">${post.postKindLabel()}</span>
                    <span>${post.audienceLabel()}</span>
                    @if (post.studentFirstName() != null && !post.studentFirstName().isBlank())
                        <span>· For ${post.studentFirstName()}</span>
                    @endif
                </p>
            </div>
        </header>

        @if (post.bodyText() != null && !post.bodyText().isBlank())
            <p class="cm-post__body">${post.bodyText()}</p>
        @endif

        @if (eventLabel != null || (post.eventLocation() != null && !post.eventLocation().isBlank()) || dueLabel != null)
            <dl class="cm-facts">
                @if (eventLabel != null)
                    <div><dt>When</dt><dd class="b3c-num">${eventLabel}</dd></div>
                @endif
                @if (post.eventLocation() != null && !post.eventLocation().isBlank())
                    <div><dt>Where</dt><dd>${post.eventLocation()}</dd></div>
                @endif
                @if (dueLabel != null)
                    <div><dt>Please respond by</dt><dd class="b3c-num">${dueLabel}</dd></div>
                @endif
            </dl>
        @endif

        @if (!expired)
            @if ("rsvp".equals(post.postKind()))
                <form method="post" action="${actionBase}/rsvp" class="cm-actions" aria-label="RSVP">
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
                                    <form method="post" action="${actionBase}/release" class="cm-item__form">
                                        @template.layout.csrf()
                                        <input type="hidden" name="itemId" value="${item.id()}">
                                        <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")You signed up</span>
                                        <button type="submit" class="app-button app-button--text">Release my spot</button>
                                    </form>
                                @elseif (item.isFull())
                                    <span class="b3c-chip">Full</span>
                                @else
                                    <form method="post" action="${actionBase}/claim" class="cm-item__form">
                                        @template.layout.csrf()
                                        <input type="hidden" name="itemId" value="${item.id()}">
                                        <label class="cm-qty" for="qty-${item.id()}">
                                            <span class="cm-qty__label">Quantity</span>
                                            <input class="app-field__input cm-qty__input" id="qty-${item.id()}" name="qty" type="number" min="1" max="${Math.max(1, item.remaining())}" value="1">
                                        </label>
                                        <button type="submit" class="app-button app-button--main">Sign me up</button>
                                    </form>
                                @endif
                            </li>
                        @endif
                    @endfor
                </ul>
            @elseif ("poll".equals(post.postKind()))
                <form method="post" action="${actionBase}/poll" class="cm-actions cm-actions--stack" aria-label="Poll choices">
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
                        <a class="app-button app-button--main" href="/portal">@template.layout.icon(name = "description")Open ${post.formTemplateTitle() != null ? post.formTemplateTitle() : "the form"} in your Family Portal</a>
                    @endif
                    <form method="post" action="${actionBase}/ack" class="cm-item__form">
                        @template.layout.csrf()
                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "check")Acknowledge</button>
                    </form>
                </div>
            @endif
        @endif
    </article>

    <p class="cm-note cm-pub-privacy">This private link was made for your family. Please do not forward it. You can also review every post any time in your Family Portal.</p>
</main>

<footer class="cm-pub-footer">
    <span>${brandName}</span>
    <a class="cm-pub-footer__link" href="/portal">Family Portal sign-in</a>
</footer>
</body>
</html>
