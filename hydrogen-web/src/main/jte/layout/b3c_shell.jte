@import gg.jte.Content
@param String pageTitle
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String activeModule
@param Content stepper
@param Content main
@param Content tree = null
@param Content rail = null
@param String heading = null
@param Content pivots = null
@param Content headerActions = null
@param Content recordHeader = null
@param boolean linkModuleCrumb = true
@param boolean focusMode = false
@param String extraCss = null
<!DOCTYPE html>
<html lang="en">
!{var shell = org.hydrogen.web.ui.shell.UiShellContext.activeShell();
  var nav = org.hydrogen.web.ui.shell.UiShellContext.navigation();
  var favorites = org.hydrogen.web.ui.shell.UiShellContext.favorites();
  var allowUserOverride = org.hydrogen.web.ui.shell.UiShellContext.allowUserOverride();
  var accentClass = org.hydrogen.web.ui.shell.UiShellContext.accentBodyClass();
  var brandThemeHref = org.hydrogen.web.ui.shell.UiShellContext.brandThemeCssHref();
  var effectiveDistrictName = org.hydrogen.web.ui.shell.UiShellContext.resolveDistrictName(districtName);
  var isMtssStandalone = org.hydrogen.web.ui.shell.UiShellContext.isMtssStandalone();
  var extraSheets = org.hydrogen.web.ui.shell.UiShellContext.extraStylesheets(extraCss);
  var currentUser = org.hydrogen.web.security.TemplateSecurity.currentUser();
  var impersonation = org.hydrogen.web.security.TemplateSecurity.impersonation();
  var canImpersonate = org.hydrogen.web.security.TemplateSecurity.canImpersonate();
  var cspNonce = org.hydrogen.web.security.TemplateSecurity.cspNonce();}
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <title>${pageTitle} · ${org.hydrogen.web.ui.shell.UiShellContext.productName()}</title>
    <link rel="preload" href="${org.hydrogen.web.ui.AssetManifest.url("/css/fonts/l24-icons.woff2")}" as="font" type="font/woff2" crossorigin>
    <link rel="preload" href="${org.hydrogen.web.ui.AssetManifest.url("/css/fonts/segoe-ui-symbol-icons.woff2")}" as="font" type="font/woff2" crossorigin>
    <link rel="stylesheet" href="${org.hydrogen.web.ui.AssetManifest.url("/css/b3c.css")}">
    @if (brandThemeHref != null)
        <link rel="stylesheet" href="${brandThemeHref}">
    @endif
    <link rel="stylesheet" href="${org.hydrogen.web.ui.AssetManifest.url("/css/unified_search.css")}">
    <link rel="stylesheet" href="${org.hydrogen.web.ui.AssetManifest.url("/css/impersonation.css")}">
    @for (var cssHref : extraSheets)
        <link rel="stylesheet" href="${org.hydrogen.web.ui.AssetManifest.url(cssHref)}">
    @endfor
    @if (isMtssStandalone && !extraSheets.contains("/css/mtss_edition.css"))
        <link rel="stylesheet" href="${org.hydrogen.web.ui.AssetManifest.url("/css/mtss_edition.css")}">
    @endif
    <link rel="stylesheet" href="${org.hydrogen.web.ui.AssetManifest.url(shell.stylesheetPath())}">
</head>
<body class="frame frame--side${focusMode ? " frame--focus" : ""} ${accentClass} b3c-page ${shell.bodyClass()}${privacyBlurred ? " is-privacy-blurred" : ""}" data-ui-shell="${shell.id()}">
<a class="skip-link b3c-skip" href="#main-content">Skip to main content</a>
<div class="hn-progress" data-hn-progress aria-hidden="true"></div>
<div class="b3c-shell ${shell.bodyClass()}${privacyBlurred ? " is-privacy-blurred" : ""}" data-b3c-shell data-ui-shell="${shell.id()}">
    @if (impersonation != null)
        @template.ui.impersonation_strip(state = impersonation)
    @endif
    @if ("hydrogen".equals(shell.id()))
        @template.layout.skins.hydrogen_chrome(
            pageTitle = pageTitle,
            districtName = effectiveDistrictName,
            schoolName = schoolName,
            privacyBlurred = privacyBlurred,
            currentPath = currentPath,
            activeModule = activeModule,
            stepper = stepper,
            main = main,
            tree = tree,
            rail = rail,
            heading = heading,
            pivots = pivots,
            headerActions = headerActions,
            recordHeader = recordHeader,
            linkModuleCrumb = linkModuleCrumb,
            focusMode = focusMode,
            nav = nav,
            allowUserOverride = allowUserOverride,
            currentUser = currentUser
        )
    @else
        @template.layout.skins.orbit_chrome(
            pageTitle = pageTitle,
            districtName = effectiveDistrictName,
            schoolName = schoolName,
            privacyBlurred = privacyBlurred,
            currentPath = currentPath,
            activeModule = activeModule,
            stepper = stepper,
            main = main,
            tree = tree,
            rail = rail,
            heading = heading,
            pivots = pivots,
            headerActions = headerActions,
            recordHeader = recordHeader,
            linkModuleCrumb = linkModuleCrumb,
            focusMode = focusMode,
            nav = nav,
            favorites = favorites,
            allowUserOverride = allowUserOverride,
            currentUser = currentUser
        )
    @endif
</div>
<script src="${org.hydrogen.web.ui.AssetManifest.url("/js/hydrogen_shell.js")}" defer nonce="${cspNonce}"></script>
<script src="${org.hydrogen.web.ui.AssetManifest.url("/js/hydrogen_nav.js")}" defer nonce="${cspNonce}"></script>
<script src="${org.hydrogen.web.ui.AssetManifest.url("/js/unified_search.js")}" defer nonce="${cspNonce}"></script>
@if (shell.scriptPath() != null)
<script src="${org.hydrogen.web.ui.AssetManifest.url(shell.scriptPath())}" defer nonce="${cspNonce}"></script>
@endif
@if (canImpersonate || impersonation != null)
<script src="${org.hydrogen.web.ui.AssetManifest.url("/js/impersonation_shortcut.js")}" defer nonce="${cspNonce}"></script>
@endif
</body>
</html>
