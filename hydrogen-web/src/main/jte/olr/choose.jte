@import org.hydrogen.domain.olr.OlrModels.OlrCampaignView
@import org.hydrogen.web.olr.PublicOlrController.ChooserCopy
@import org.hydrogen.web.olr.PublicOlrController.OlrCopy
@param String districtName
@param OlrCopy copy
@param ChooserCopy chooser
@param OlrCampaignView campaign
<!DOCTYPE html>
<html lang="${copy.lang()}" dir="${copy.rtl() ? "rtl" : "ltr"}">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="referrer" content="no-referrer">
    <title>${copy.portalTitle()} · ${districtName}</title>
    <link rel="preload" href="/css/fonts/l24-icons.woff2" as="font" type="font/woff2" crossorigin>
    <link rel="preload" href="/css/fonts/segoe-ui-symbol-icons.woff2" as="font" type="font/woff2" crossorigin>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/olr_public.css">
</head>
<body class="school-color--blue olr-body${copy.rtl() ? " olr-rtl" : ""}">
<a class="b3c-skip" href="#olr-main">${chooser.heading()}</a>
<header class="olr-header">
    <div class="olr-header__inner">
        <div class="olr-brand">
            <span class="olr-brand__eyebrow">${districtName}@if(campaign.schoolYearName() != null && !campaign.schoolYearName().isBlank()) · ${campaign.schoolYearName()}@endif</span>
            <p class="olr-brand__title">${copy.portalTitle()}</p>
        </div>
        <nav class="olr-header__nav" aria-label="Language and registration navigation">
            <div class="olr-lang-bar" role="group" aria-label="Language">
                <a class="olr-lang-link${"en".equals(copy.lang()) ? " olr-lang-link--active" : ""}" href="/register?lang=en" hreflang="en">English</a>
                <a class="olr-lang-link${"es".equals(copy.lang()) ? " olr-lang-link--active" : ""}" href="/register?lang=es" hreflang="es">Español</a>
                <a class="olr-lang-link${"ar".equals(copy.lang()) ? " olr-lang-link--active" : ""}" href="/register?lang=ar" hreflang="ar">العربية</a>
                <a class="olr-lang-link${"bn".equals(copy.lang()) ? " olr-lang-link--active" : ""}" href="/register?lang=bn" hreflang="bn">বাংলা</a>
            </div>
            <a class="olr-resume-link" href="/register/resume?lang=${copy.lang()}">@template.layout.icon(name = "search")<span>${copy.checkStatusNav()}</span></a>
        </nav>
    </div>
</header>

<main id="olr-main" class="olr-main">
    <section class="olr-intro" aria-labelledby="olr-choose-heading">
        <h1 class="olr-intro__title" id="olr-choose-heading">${chooser.heading()}</h1>
        <p class="olr-intro__lead">${chooser.lead()}</p>
        @if(campaign.welcomeMessage() != null && !campaign.welcomeMessage().isBlank())
            <p class="olr-intro__welcome">${campaign.welcomeMessage()}</p>
        @endif
    </section>

    <div class="olr-choose-grid" role="region" aria-label="${chooser.heading()}">
        <article class="olr-choose-card olr-choose-card--primary">
            <div class="olr-choose-card__top">
                <span class="olr-choose-card__tag">${chooser.newTag()}</span>
                <span class="olr-choose-card__icon" aria-hidden="true">@template.layout.icon(name = "person_add")</span>
            </div>
            <h2 class="olr-choose-card__title">${chooser.newTitle()}</h2>
            <p class="olr-choose-card__body">${chooser.newBody()}</p>
            <ul class="olr-choose-card__list">
                <li>@template.layout.icon(name = "check")<span>${chooser.newBullet1()}</span></li>
                <li>@template.layout.icon(name = "check")<span>${chooser.newBullet2()}</span></li>
            </ul>
            <div class="olr-choose-card__foot">
                <a class="app-button app-button--main olr-choose-card__btn" href="/register/new?lang=${copy.lang()}">
                    @template.layout.icon(name = "arrow_forward")<span>${chooser.newButton()}</span>
                </a>
            </div>
        </article>

        <article class="olr-choose-card">
            <div class="olr-choose-card__top">
                <span class="olr-choose-card__tag olr-choose-card__tag--muted">${chooser.existingTag()}</span>
                <span class="olr-choose-card__icon olr-choose-card__icon--muted" aria-hidden="true">@template.layout.icon(name = "family_restroom")</span>
            </div>
            <h2 class="olr-choose-card__title">${chooser.existingTitle()}</h2>
            <p class="olr-choose-card__body">${chooser.existingBody()}</p>
            <ul class="olr-choose-card__list">
                <li>@template.layout.icon(name = "check")<span>${chooser.existingBullet1()}</span></li>
                <li>@template.layout.icon(name = "check")<span>${chooser.existingBullet2()}</span></li>
            </ul>
            <div class="olr-choose-card__foot">
                <a class="app-button app-button--standard olr-choose-card__btn" href="/sign-in?next=/portal/enroll">
                    @template.layout.icon(name = "login")<span>${chooser.existingButton()}</span>
                </a>
            </div>
        </article>
    </div>

    <section class="olr-choose-resume" aria-label="${copy.checkStatusNav()}">
        <span class="olr-choose-resume__text">${chooser.resumePrompt()}</span>
        <a class="app-button app-button--text" href="/register/resume?lang=${copy.lang()}">
            @template.layout.icon(name = "search")<span>${copy.checkStatusButton()}</span>
        </a>
    </section>

    <footer class="olr-footer">
        <span>${districtName}</span>
        <span>${copy.portalTitle()}</span>
    </footer>
</main>
</body>
</html>
