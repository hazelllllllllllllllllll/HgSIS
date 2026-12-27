@import gg.jte.Content
@import org.hydrogen.web.portals.PortalChromeModel
@param String pageTitle
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Content main
@param PortalChromeModel portalChrome = null
@param String portalLabel = "Family Portal"
@param boolean studentViewer = false
@param String extraCss = null
<!DOCTYPE html>
<html lang="en">
!{var currentUser = org.hydrogen.web.security.TemplateSecurity.currentUser();
  var impersonation = org.hydrogen.web.security.TemplateSecurity.impersonation();
  var cspNonce = org.hydrogen.web.security.TemplateSecurity.cspNonce();
  var accentClass = org.hydrogen.web.ui.shell.UiShellContext.accentBodyClass();
  var brandThemeHref = org.hydrogen.web.ui.shell.UiShellContext.brandThemeCssHref();
  var effectiveLogoUrl = org.hydrogen.web.ui.shell.UiShellContext.effectiveLogoUrl();
  var effectiveDistrictName = org.hydrogen.web.ui.shell.UiShellContext.resolveDistrictName(districtName);
  var effectiveLabel = portalChrome != null ? portalChrome.portalLabel() : portalLabel;
  var effectiveStudent = portalChrome != null ? portalChrome.studentViewer() : studentViewer;
  var safePath = org.hydrogen.web.ui.shell.UiShellContext.normalizePathForFavorite(currentPath);}
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <title>${pageTitle} · ${effectiveDistrictName != null && !effectiveDistrictName.isBlank() ? effectiveDistrictName : effectiveLabel}</title>
    <link rel="preload" href="${org.hydrogen.web.ui.AssetManifest.url("/css/fonts/l24-icons.woff2")}" as="font" type="font/woff2" crossorigin>
    <link rel="preload" href="${org.hydrogen.web.ui.AssetManifest.url("/css/fonts/segoe-ui-symbol-icons.woff2")}" as="font" type="font/woff2" crossorigin>
    <link rel="stylesheet" href="${org.hydrogen.web.ui.AssetManifest.url("/css/b3c.css")}">
    @if (brandThemeHref != null)
        <link rel="stylesheet" href="${brandThemeHref}">
    @endif
    <link rel="stylesheet" href="${org.hydrogen.web.ui.AssetManifest.url("/css/portals.css")}">
    <link rel="stylesheet" href="${org.hydrogen.web.ui.AssetManifest.url("/css/impersonation.css")}">
    @if (extraCss != null && !extraCss.isBlank())
        <link rel="stylesheet" href="${org.hydrogen.web.ui.AssetManifest.url(extraCss)}">
    @endif
</head>
<body class="frame ${accentClass} pt-body${privacyBlurred ? " is-privacy-blurred" : ""}">
<a class="skip-link b3c-skip" href="#main-content">Skip to main content</a>
<div class="pt-shell${privacyBlurred ? " is-privacy-blurred" : ""}" data-b3c-shell>
    @if (impersonation != null)
        @template.ui.impersonation_strip(state = impersonation)
    @endif
    <header class="frame-bar pt-bar">
        <div class="pt-bar__left">
            <a class="pt-bar__brand" href="/portal">
                @if (effectiveLogoUrl != null)
                    <img class="pt-bar__logo" src="${effectiveLogoUrl}" alt="">
                @endif
                <span>${effectiveDistrictName}</span>
            </a>
            <span class="pt-bar__badge">@template.layout.icon(name = effectiveStudent ? "school" : "family_restroom")${effectiveLabel}</span>
        </div>
        <div class="pt-bar__right">
            @if (!effectiveStudent && org.hydrogen.web.ui.shell.UiShellContext.isModuleActive("outreach"))
                <a class="pt-bar__brand" href="/portal/comms" aria-current="${safePath != null && safePath.startsWith("/portal/comms") ? "page" : null}">@template.layout.icon(name = "campaign")School Feed</a>
            @endif
            @if (portalChrome != null && portalChrome.hasMultipleChildren())
                <details class="pt-switcher" data-pt-switcher>
                    <summary class="pt-switcher__trigger">
                        @template.layout.icon(name = "person")
                        <span class="pt-switcher__name" data-pii-blur>${portalChrome.activeChildLabel()}</span>
                        @template.layout.icon(name = "expand_more")
                    </summary>
                    <div class="pt-switcher__panel">
                        <div class="pt-switcher__head">Switch child</div>
                        @for (var st : portalChrome.linkedStudents())
                            @if (st.allowed())
                                <a class="pt-switcher__item"
                                   href="${portalChrome.switchHrefFor(st.studentId())}"
                                   aria-current="${portalChrome.isActiveStudent(st.studentId()) ? "page" : null}">
                                    <span class="pt-switcher__item-main">
                                        <span data-pii-blur>${st.displayName()}</span>
                                        <span class="pt-switcher__item-meta">Grade ${st.gradeLevel() != null && !st.gradeLevel().isBlank() ? st.gradeLevel() : "—"} · ${st.schoolName()}</span>
                                    </span>
                                    @if (portalChrome.isActiveStudent(st.studentId()))
                                        @template.layout.icon(name = "check")
                                    @endif
                                </a>
                            @else
                                <div class="pt-switcher__item pt-switcher__item--locked">
                                    <span class="pt-switcher__item-main">
                                        <span data-pii-blur>${st.displayName()}</span>
                                        <span class="pt-switcher__item-meta">Age 18 · Consent Required</span>
                                    </span>
                                    @template.layout.icon(name = "lock")
                                </div>
                            @endif
                        @endfor
                        <a class="pt-switcher__all" href="/portal">@template.layout.icon(name = "grid_view")All children</a>
                    </div>
                </details>
            @endif
            <details class="b3c-account" data-b3c-account>
                <summary class="frame-suite__item b3c-user">
                    <span class="b3c-blur-indicator" data-privacy-blur-badge hidden="${!privacyBlurred}" title="Privacy Mode is on (student info hidden)">@template.layout.icon(name = "lock")</span>
                    <span class="b3c-user__name" data-pii-blur>${currentUser != null ? currentUser.displayName() : "Account"}</span>
                    @template.layout.icon(name = "expand_more")
                </summary>
                <div class="b3c-account__panel">
                    <form class="b3c-blur-form" method="post" action="/ui/privacy-blur" data-privacy-blur-toggle>
                        @template.layout.csrf()
                        <input type="hidden" name="blur" value="${privacyBlurred ? "off" : "on"}">
                        <input type="hidden" name="next" value="${safePath}">
                        <button type="submit" class="b3c-account__item" aria-pressed="${privacyBlurred ? "true" : "false"}" aria-label="Privacy Mode: ${privacyBlurred ? "On" : "Off"}">
                            @template.layout.icon(name = privacyBlurred ? "lock" : "visibility")
                            <span class="b3c-account__label">Privacy Mode</span>
                            <b class="b3c-account__state" data-privacy-blur-state>${privacyBlurred ? "On" : "Off"}</b>
                        </button>
                    </form>
                    @if (currentUser != null)
                        <a class="b3c-account__item" href="/account/security">@template.layout.icon(name = "verified")<span class="b3c-account__label">Account security</span></a>
                        <form class="b3c-sign-out" method="post" action="/sign-out">
                            @template.layout.csrf()
                            <button type="submit" class="b3c-account__item b3c-account__item--divider">@template.layout.icon(name = "logout")<span class="b3c-account__label">Sign out</span></button>
                        </form>
                    @endif
                </div>
            </details>
        </div>
    </header>
    <main id="main-content" class="pt-main" tabindex="-1">
        <div id="page-content" class="pt-page">${main}</div>
    </main>
</div>
<script src="${org.hydrogen.web.ui.AssetManifest.url("/js/hydrogen_shell.js")}" defer nonce="${cspNonce}"></script>
@if (impersonation != null)
<script src="${org.hydrogen.web.ui.AssetManifest.url("/js/impersonation_shortcut.js")}" defer nonce="${cspNonce}"></script>
@endif
</body>
</html>
