@import org.hydrogen.domain.olr.OlrModels.PublicOlrPacketStatusView
@import org.hydrogen.domain.preenrollment.PreEnrollmentTaxonomy
@import org.hydrogen.web.olr.PublicOlrController.OlrCopy
@param String districtName
@param OlrCopy copy
@param String packetNumber
@param PublicOlrPacketStatusView statusView
@param boolean notFound
<!DOCTYPE html>
<html lang="${copy.lang()}" dir="${copy.rtl() ? "rtl" : "ltr"}">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="referrer" content="no-referrer">
    <title>${copy.checkStatusNav()} · ${districtName}</title>
    <link rel="preload" href="/css/fonts/l24-icons.woff2" as="font" type="font/woff2" crossorigin>
    <link rel="preload" href="/css/fonts/segoe-ui-symbol-icons.woff2" as="font" type="font/woff2" crossorigin>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/olr_public.css">
</head>
<body class="school-color--blue olr-body${copy.rtl() ? " olr-rtl" : ""}">
<a class="b3c-skip" href="#olr-main">${copy.resumeHeading()}</a>
<header class="olr-header">
    <div class="olr-header__inner">
        <div class="olr-brand">
            <span class="olr-brand__eyebrow">${districtName}</span>
            <p class="olr-brand__title">${copy.portalTitle()}</p>
        </div>
        <nav class="olr-header__nav" aria-label="Language and registration navigation">
            <div class="olr-lang-bar" role="group" aria-label="Language">
                <a class="olr-lang-link${"en".equals(copy.lang()) ? " olr-lang-link--active" : ""}" href="/register/resume?lang=en" hreflang="en">English</a>
                <a class="olr-lang-link${"es".equals(copy.lang()) ? " olr-lang-link--active" : ""}" href="/register/resume?lang=es" hreflang="es">Español</a>
                <a class="olr-lang-link${"ar".equals(copy.lang()) ? " olr-lang-link--active" : ""}" href="/register/resume?lang=ar" hreflang="ar">العربية</a>
                <a class="olr-lang-link${"bn".equals(copy.lang()) ? " olr-lang-link--active" : ""}" href="/register/resume?lang=bn" hreflang="bn">বাংলা</a>
            </div>
            <a class="olr-resume-link" href="/register?lang=${copy.lang()}">@template.layout.icon(name = "add")<span>${copy.registerNav()}</span></a>
        </nav>
    </div>
</header>

<main id="olr-main" class="olr-main">
    <section class="olr-intro" aria-labelledby="olr-resume-heading">
        <h1 class="olr-intro__title" id="olr-resume-heading">${copy.resumeHeading()}</h1>
        <p class="olr-intro__lead">${copy.resumeLead()}</p>
    </section>

    @if(notFound)
        <div class="olr-banner olr-banner--warn" role="alert">
            @template.layout.icon(name = "warning")
            <div class="olr-banner__body">
                <p class="olr-banner__text">${copy.resumeNotFound()}</p>
            </div>
        </div>
    @endif

    <section class="olr-card" aria-labelledby="olr-lookup-title">
        <div class="olr-card__head">
            <h2 class="olr-card__title" id="olr-lookup-title">${copy.checkStatusNav()}</h2>
        </div>
        <div class="olr-card__body">
            <form method="post" action="/register/resume">
                @template.layout.csrf()
                <input type="hidden" name="lang" value="${copy.lang()}">
                <div class="olr-grid">
                    <div class="olr-field">
                        <label for="packetNumber">${copy.packetNumberLabel()}</label>
                        <input id="packetNumber" name="packetNumber" type="text" required maxlength="32" value="${packetNumber}" autocomplete="off">
                    </div>
                    <div class="olr-field">
                        <label for="resumeToken">${copy.resumeTokenLabel()}</label>
                        <input id="resumeToken" name="resumeToken" type="text" required maxlength="128" autocomplete="off">
                    </div>
                </div>
                <div class="olr-actions">
                    <div class="olr-actions__group">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "search")<span>${copy.resumeSubmitButton()}</span></button>
                        <a class="app-button app-button--standard" href="/register?lang=${copy.lang()}">@template.layout.icon(name = "arrow_back")<span>${copy.backToRegisterLink()}</span></a>
                    </div>
                </div>
            </form>
        </div>
    </section>

    @if(statusView != null)
        <section class="olr-card" aria-labelledby="olr-status-title">
            <div class="olr-card__head">
                <h2 class="olr-card__title" id="olr-status-title">${copy.statusCardTitle()}</h2>
                <span class="olr-badge olr-badge--${statusView.status()}">${PreEnrollmentTaxonomy.packetStatusLabel(statusView.status())}</span>
            </div>
            <div class="olr-card__body">
                <dl class="olr-status-dl">
                    <dt>${copy.packetNumberLabel()}</dt>
                    <dd class="b3c-num">${statusView.packetNumber()}</dd>
                    <dt>${copy.schoolLabel()}</dt>
                    <dd>${statusView.schoolName()}</dd>
                    <dt>${copy.studentFirstLabel()}</dt>
                    <dd>${statusView.studentFirstName()} ${statusView.studentLastName()}</dd>
                    <dt>${copy.gradeLabel()}</dt>
                    <dd class="b3c-num">${statusView.gradeLevel()}</dd>
                    @if(statusView.submittedAt() != null)
                        <dt>Submitted</dt>
                        <dd class="b3c-num">${statusView.submittedAt().toString()}</dd>
                    @endif
                    @if(statusView.reviewNotes() != null && !statusView.reviewNotes().isBlank())
                        <dt>Enrollment notes</dt>
                        <dd>${statusView.reviewNotes()}</dd>
                    @endif
                </dl>

                <h3>${copy.missingChecklistHeading()}</h3>
                @if(statusView.missingChecklistItems().isEmpty())
                    <p class="olr-intro__lead">${copy.allChecklistDone()}</p>
                @else
                    <ul class="olr-checklist">
                        @for(var item : statusView.missingChecklistItems())
                            <li class="olr-checklist__item">
                                <span>${item}</span>
                                <span class="olr-badge olr-badge--missing">Needed</span>
                            </li>
                        @endfor
                    </ul>
                @endif
            </div>
        </section>
    @endif
</main>

<footer class="olr-footer">
    <span>${districtName} · Hydrogen SIS</span>
    <span>${copy.portalTitle()}</span>
</footer>
</body>
</html>
