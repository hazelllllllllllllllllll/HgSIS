@param org.hydrogen.web.security.TrackSelectionPage page
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="referrer" content="same-origin">
    !{var effectiveDistrict = org.hydrogen.web.ui.shell.UiShellContext.resolveDistrictName(page.districtName());}
    !{boolean hasDistrict = effectiveDistrict != null && !effectiveDistrict.isBlank();}
    !{boolean lmsSaved = "lms".equals(page.rememberedTrack());}
    !{boolean sisSaved = "sis".equals(page.rememberedTrack());}
    <title>Select track to sign in · ${hasDistrict ? effectiveDistrict : "Hydrogen SIS"}</title>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/auth.css">
    <script src="/js/auth.js" defer nonce="${page.nonce()}"></script>
</head>
<body class="${org.hydrogen.web.ui.shell.UiShellContext.accentBodyClass()} h-auth-page">
<a class="b3c-skip" href="#b3c-main">Skip to track selection</a>
<div class="h-auth-shell">
    <aside class="h-auth-hero" aria-label="Signed-in account">
        <svg class="h-auth-chevrons" viewBox="0 0 760 900" preserveAspectRatio="xMaxYMid slice" aria-hidden="true" focusable="false">
            <polygon class="h-auth-chevrons__band-primary" points="290,-40 480,-40 770,450 480,940 290,940 580,450"></polygon>
            <polygon class="h-auth-chevrons__band-secondary" points="110,-40 230,-40 520,450 230,940 110,940 400,450"></polygon>
            <polyline class="h-auth-chevrons__line-primary" points="420,-40 710,450 420,940"></polyline>
            <polyline class="h-auth-chevrons__line-secondary" points="250,-40 540,450 250,940"></polyline>
        </svg>
        <div class="h-auth-signed-in">
            <div class="h-auth-signed-in__who">
                <p class="h-auth-signed-in__label">Signed in as</p>
                <p class="h-auth-signed-in__name">${page.userDisplayName()}</p>
                @if(page.userEmail() != null && !page.userEmail().isBlank())
                    <p class="h-auth-signed-in__email">${page.userEmail()}</p>
                @endif
                @if(page.roleLabel() != null && !page.roleLabel().isBlank())
                    <p class="h-auth-signed-in__role">${page.roleLabel()}</p>
                @endif
            </div>
            @if(page.portalOnly())
                <p class="h-auth-signed-in__note">Both tracks share one login and one navigation menu. You can switch between Learning and the Student &amp; Family Portal anytime from the top menu.</p>
            @else
                <p class="h-auth-signed-in__note">Both tracks share one login and one navigation menu. You can switch between Learning and School Administration anytime from the top menu.</p>
            @endif
            <form class="h-auth-signed-in__out" method="post" action="/sign-out">
                @if(page.csrf() != null)<input type="hidden" name="${page.csrf().parameterName()}" value="${page.csrf().token()}">@endif
                <button type="submit" class="h-auth-rail__row h-auth-signed-in__signout">
                    <span class="h-auth-rail__text">
                        <span class="h-auth-rail__title">Sign out</span>
                        <span class="h-auth-rail__sub">Not you, or on a shared computer?</span>
                    </span>
                    <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                </button>
            </form>
        </div>
    </aside>

    <main class="h-auth-panel" id="b3c-main">
        <div class="h-auth-panel__inner h-auth-panel__inner--track">
            <div class="h-auth-top">
                <span class="h-auth-arrow h-auth-arrow--motif" aria-hidden="true"></span>
            </div>

            <div class="h-auth-content">
                <div class="h-auth-loader" data-auth-loader aria-hidden="true">
                    <span></span><span></span><span></span><span></span><span></span>
                </div>
                @if(hasDistrict)
                    <p class="h-auth-field__label">${effectiveDistrict}</p>
                @endif

                <div class="h-track-head">
                    <h1 class="h-auth-title">Select track to sign in</h1>
                    <p class="h-auth-notice">Choose where you'd like to start your session.</p>
                </div>

                <form method="post" action="/choose-track" class="h-track-form" data-auth-form>
                    @if(page.csrf() != null)<input type="hidden" name="${page.csrf().parameterName()}" value="${page.csrf().token()}">@endif
                    <div class="h-track-grid">
                        <button type="submit" name="track" value="lms" class="h-track-card h-track-card--lms"
                                aria-labelledby="track-lms-title track-lms-cta"
                                aria-describedby="${lmsSaved ? "track-lms-desc track-lms-saved" : "track-lms-desc"}">
                            <span class="h-track-card__head">
                                <span class="h-track-card__icon">@template.layout.icon(name = "menu_book")</span>
                                <span class="h-track-card__heading">
                                    <span class="h-track-card__eyebrow">Coursework &amp; instruction</span>
                                    <span class="h-track-card__title" id="track-lms-title">${page.lmsTrackTitle()}</span>
                                </span>
                                @if(lmsSaved)
                                    <span class="h-track-card__saved" id="track-lms-saved">Saved default</span>
                                @endif
                            </span>
                            <span class="h-track-card__desc" id="track-lms-desc">${page.lmsTrackDescription()}</span>
                            <span class="h-track-card__cta">
                                <span id="track-lms-cta">Continue to Learning</span>
                                <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                            </span>
                        </button>
                        <button type="submit" name="track" value="sis" class="h-track-card h-track-card--sis"
                                aria-labelledby="track-sis-title track-sis-cta"
                                aria-describedby="${sisSaved ? "track-sis-desc track-sis-saved" : "track-sis-desc"}">
                            <span class="h-track-card__head">
                                <span class="h-track-card__icon">@template.layout.icon(name = "school")</span>
                                <span class="h-track-card__heading">
                                    <span class="h-track-card__eyebrow">${page.portalOnly() ? "Records & family" : "Operations & records"}</span>
                                    <span class="h-track-card__title" id="track-sis-title">${page.sisTrackTitle()}</span>
                                </span>
                                @if(sisSaved)
                                    <span class="h-track-card__saved" id="track-sis-saved">Saved default</span>
                                @endif
                            </span>
                            <span class="h-track-card__desc" id="track-sis-desc">${page.sisTrackDescription()}</span>
                            <span class="h-track-card__cta">
                                <span id="track-sis-cta">${page.portalOnly() ? "Continue to Portal" : "Continue to SIS"}</span>
                                <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                            </span>
                        </button>
                    </div>
                    <label class="h-track-remember">
                        <input type="checkbox" name="remember" value="true" checked="${page.rememberedTrack() != null}">
                        <span>Remember my track on this device <small>(you can change it anytime from your account menu)</small></span>
                    </label>
                </form>
            </div>

            <footer class="h-auth-footer" data-auth-footer hidden>
                <button type="button" class="h-auth-util" data-auth-toggle="dark" aria-pressed="false">Dark mode</button>
                <button type="button" class="h-auth-util" data-auth-toggle="contrast" aria-pressed="false">High contrast</button>
            </footer>
        </div>
    </main>
</div>
</body>
</html>
