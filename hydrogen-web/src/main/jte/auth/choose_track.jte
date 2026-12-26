@param org.hydrogen.web.security.TrackSelectionPage page
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="referrer" content="same-origin">
    !{var effectiveDistrict = org.hydrogen.web.ui.shell.UiShellContext.resolveDistrictName(page.districtName());}
    !{boolean hasDistrict = effectiveDistrict != null && !effectiveDistrict.isBlank();}
    !{int schoolCount = page.tracks().size();}
    !{int cardCount = schoolCount + (page.showAllSchoolsOption() ? 1 : 0);}
    !{boolean allUnified = page.federationActive() && page.anySchoolHasLms();}
    !{boolean allSaved = "all".equals(page.rememberedTrack());}
    !{String allDescribedBy = allSaved ? "track-all-eyebrow track-all-saved" : "track-all-eyebrow";}
    !{String brandThemeHref = org.hydrogen.web.ui.shell.UiShellContext.brandThemeCssHref();}
    !{String districtLogoUrl = org.hydrogen.web.ui.shell.UiShellContext.districtLogoUrl();}
    <title>Select your track to sign in · ${hasDistrict ? effectiveDistrict : "District Portal"}</title>
    <link rel="stylesheet" href="/css/b3c.css">
    @if(brandThemeHref != null)
        <link rel="stylesheet" href="${brandThemeHref}">
    @endif
    <link rel="stylesheet" href="/css/auth.css">
    <script src="/js/auth.js" defer nonce="${page.nonce()}"></script>
</head>
<body class="${org.hydrogen.web.ui.shell.UiShellContext.districtAccentBodyClass()} h-auth-page">
<a class="b3c-skip" href="#b3c-main">Skip to track selection</a>
<div class="h-auth-shell">
    <aside class="h-auth-hero" aria-label="Signed-in account">
        <svg class="h-auth-chevrons" viewBox="0 0 760 900" preserveAspectRatio="xMaxYMid slice" aria-hidden="true" focusable="false">
            <polygon class="h-auth-chevrons__band-primary" points="290,-40 480,-40 770,450 480,940 290,940 580,450"></polygon>
            <polygon class="h-auth-chevrons__band-secondary" points="110,-40 230,-40 520,450 230,940 110,940 400,450"></polygon>
            <polyline class="h-auth-chevrons__line-primary" points="420,-40 710,450 420,940"></polyline>
            <polyline class="h-auth-chevrons__line-secondary" points="250,-40 540,450 250,940"></polyline>
        </svg>
        @if(districtLogoUrl != null)
            <div class="h-auth-hero-brand">
                <span class="h-auth-hero-brand__frame"><img class="h-auth-hero-brand__logo" src="${districtLogoUrl}" alt=""></span>
                @if(hasDistrict)
                    <span class="h-auth-hero-brand__name">${effectiveDistrict}</span>
                @endif
            </div>
        @endif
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
            @if(allUnified)
                <p class="h-auth-signed-in__note">Schools with LMS enabled open your unified SIS + Learning home. You can switch schools anytime from the top bar.</p>
            @else
                <p class="h-auth-signed-in__note">Each school opens its own home. You can switch schools anytime from the top bar.</p>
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
                    <h1 class="h-auth-title">Select your track to sign in</h1>
                    @if(cardCount == 0)
                        <p class="h-auth-notice">We haven't linked a school to your account yet.</p>
                    @elseif(cardCount == 1)
                        <p class="h-auth-notice">Your account opens one school. Select it to continue.</p>
                    @else
                        <p class="h-auth-notice">Choose the school you want to open. Each card shows what that school includes.</p>
                    @endif
                </div>

                <form class="h-track-form" method="post" action="/choose-track" data-auth-form>
                    @if(page.csrf() != null)<input type="hidden" name="${page.csrf().parameterName()}" value="${page.csrf().token()}">@endif
                    @if(cardCount == 0)
                        <div class="h-track-empty">
                            <p class="h-track-empty__text">Ask your school's front desk to link your account to a school, then sign in again.</p>
                            <a class="h-track-empty__link" href="${page.portalOnly() ? "/portal" : "/home"}">
                                <span>${page.portalOnly() ? "Continue to the portal" : "Continue to Home"}</span>
                                <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                            </a>
                        </div>
                    @else
                        <label class="h-track-remember">
                            <input type="checkbox" name="remember" value="true" checked="${page.rememberedTrack() != null}">
                            <span>Remember my track on this device <small>Tick this first, then select a school. You can change it anytime from your account menu.</small></span>
                        </label>
                        <div class="h-track-grid${cardCount == 1 ? " h-track-grid--single" : ""}" role="group" aria-label="School tracks">
                            @if(page.showAllSchoolsOption())
                                <button type="submit" name="track" value="all" class="h-track-card h-track-card--wide ${allUnified ? "h-track-card--lms" : "h-track-card--sis"}"
                                        aria-labelledby="track-all-title track-all-mode"
                                        aria-describedby="${allDescribedBy}">
                                    <span class="h-track-card__icon">
                                        @if(districtLogoUrl != null)
                                            <img class="h-track-card__logo" src="${districtLogoUrl}" alt="">
                                        @else
                                            @template.layout.icon(name = "language")
                                        @endif
                                    </span>
                                    <span class="h-track-card__heading">
                                        <span class="h-track-card__eyebrow" id="track-all-eyebrow">${schoolCount} ${schoolCount == 1 ? "school" : "schools"}</span>
                                        <span class="h-track-card__title" id="track-all-title">All Schools (District-wide)</span>
                                    </span>
                                    <span class="h-track-card__chips">
                                        @if(allUnified)
                                            <span class="h-track-chip h-track-chip--lms" id="track-all-mode">SIS + LMS</span>
                                        @else
                                            <span class="h-track-chip h-track-chip--sis" id="track-all-mode">SIS</span>
                                        @endif
                                        @if(allSaved)
                                            <span class="h-track-chip h-track-chip--saved" id="track-all-saved">Saved default</span>
                                        @endif
                                    </span>
                                    <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                                </button>
                            @endif
                            @for(var track : page.tracks())
                                !{boolean trackUnified = page.federationActive() && track.lmsEnabled();}
                                !{String trackValue = "school:" + track.schoolId();}
                                !{boolean trackSaved = trackValue.equals(page.rememberedTrack());}
                                !{String trackDom = "track-" + track.schoolId();}
                                !{String trackEyebrow = track.trackLabel() != null && !track.trackLabel().isBlank()
                                        ? track.trackLabel()
                                        : (track.schoolCode() != null ? track.schoolCode() : "");}
                                !{String trackMascot = track.mascotName() == null ? "" : track.mascotName().trim();}
                                !{String trackEyebrowText = trackMascot.isEmpty() ? trackEyebrow : (trackEyebrow.isBlank() ? trackMascot : trackMascot + " · " + trackEyebrow);}
                                !{boolean trackHasEyebrow = !trackEyebrowText.isBlank();}
                                !{String trackColorClass = track.colorClass() == null ? "" : track.colorClass();}
                                !{String trackDescribedBy = trackHasEyebrow
                                        ? (trackSaved ? trackDom + "-eyebrow " + trackDom + "-saved" : trackDom + "-eyebrow")
                                        : (trackSaved ? trackDom + "-saved" : null);}
                                <button type="submit" name="track" value="${trackValue}" class="h-track-card ${trackUnified ? "h-track-card--lms" : "h-track-card--sis"}${trackColorClass.isEmpty() ? "" : " h-track-card--branded " + trackColorClass}"
                                        aria-labelledby="${trackDom}-title ${trackDom}-mode"
                                        aria-describedby="${trackDescribedBy}">
                                    <span class="h-track-card__icon">
                                        @if(track.logoUrl() != null)
                                            <img class="h-track-card__logo" src="${track.logoUrl()}" alt="">
                                        @else
                                            <span class="h-track-card__monogram" aria-hidden="true">${track.monogram()}</span>
                                        @endif
                                    </span>
                                    <span class="h-track-card__heading">
                                        @if(trackHasEyebrow)
                                            <span class="h-track-card__eyebrow" id="${trackDom}-eyebrow">${trackEyebrowText}</span>
                                        @endif
                                        <span class="h-track-card__title" id="${trackDom}-title">${track.schoolName()}</span>
                                    </span>
                                    <span class="h-track-card__chips">
                                        @if(trackUnified)
                                            <span class="h-track-chip h-track-chip--lms" id="${trackDom}-mode">SIS + LMS</span>
                                        @else
                                            <span class="h-track-chip h-track-chip--sis" id="${trackDom}-mode">SIS</span>
                                        @endif
                                        @if(trackSaved)
                                            <span class="h-track-chip h-track-chip--saved" id="${trackDom}-saved">Saved default</span>
                                        @endif
                                    </span>
                                    <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                                </button>
                            @endfor
                        </div>
                    @endif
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
