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
<!DOCTYPE html>
<html lang="en">
!{var shell = org.hydrogen.web.ui.shell.UiShellContext.activeShell();
  var nav = org.hydrogen.web.ui.shell.UiShellContext.navigation();
  var favorites = org.hydrogen.web.ui.shell.UiShellContext.favorites();
  var allowUserOverride = org.hydrogen.web.ui.shell.UiShellContext.allowUserOverride();
  var currentUser = org.hydrogen.web.security.TemplateSecurity.currentUser();
  var cspNonce = org.hydrogen.web.security.TemplateSecurity.cspNonce();}
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <title>${pageTitle} · Hydrogen SIS</title>
    <link rel="preload" href="/css/fonts/l24-icons.woff2" as="font" type="font/woff2" crossorigin>
    <link rel="preload" href="/css/fonts/segoe-ui-symbol-icons.woff2" as="font" type="font/woff2" crossorigin>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="${shell.stylesheetPath()}">
</head>
<body class="frame frame--side${focusMode ? " frame--focus" : ""} school-color--blue b3c-page ${shell.bodyClass()}${privacyBlurred ? " is-privacy-blurred" : ""}" data-ui-shell="${shell.id()}">
<a class="skip-link b3c-skip" href="#main-content">Skip to main content</a>
<div class="b3c-shell ${shell.bodyClass()}${privacyBlurred ? " is-privacy-blurred" : ""}" data-b3c-shell data-ui-shell="${shell.id()}">
    @if ("hydrogen".equals(shell.id()))
        @template.layout.skins.hydrogen_chrome(
            pageTitle = pageTitle,
            districtName = districtName,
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
    @elseif ("orbital".equals(shell.id()))
        @template.layout.skins.orbital_chrome(
            pageTitle = pageTitle,
            districtName = districtName,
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
    @elseif ("broadsheet".equals(shell.id()))
        @template.layout.skins.broadsheet_chrome(
            pageTitle = pageTitle,
            districtName = districtName,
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
    @elseif ("atlas".equals(shell.id()))
        @template.layout.skins.atlas_chrome(
            pageTitle = pageTitle,
            districtName = districtName,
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
    @else
        @template.layout.skins.orbit_chrome(
            pageTitle = pageTitle,
            districtName = districtName,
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
<script src="/js/hydrogen_shell.js" defer nonce="${cspNonce}"></script>
@if (shell.scriptPath() != null)
<script src="${shell.scriptPath()}" defer nonce="${cspNonce}"></script>
@endif
</body>
</html>
