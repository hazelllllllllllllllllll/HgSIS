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
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <title>${pageTitle} · Hydrogen SIS</title>
    <link rel="preload" href="/css/fonts/l24-icons.woff2" as="font" type="font/woff2" crossorigin>
    <link rel="preload" href="/css/fonts/segoe-ui-symbol-icons.woff2" as="font" type="font/woff2" crossorigin>
    <link rel="stylesheet" href="/css/b3c.css">
</head>
<%-- The workstation in the design system's side frame (the Rails SIS's layout), in one column of content:
     the bar in the school color (district name, Quick Jump, Privacy Blur, the person's menu); quick launch with
     the module names as words; the page header (breadcrumb, the one title, the actions); the optional record
     header and pivots; then the page.
     The parameters and the data-b3c-* hooks of the earlier three-column shell still work, so a page not yet moved
     keeps compiling: a tree or rail that is passed is drawn beside the sheet as before, and one that is left out
     takes no room. pivots are the record's sections as lower-case links (layout/pivot.jte); recordHeader is the
     block under the page header (the student header); headerActions are the page's buttons, main one last.
     A page that prints its own <h1> leaves heading out; one that doesn't passes it, and the header shows it. --%>
!{var dailyModules = new String[] {"Home", "Attendance", "Gradebook", "Report Cards", "Substitutes"};}
!{var enrollmentModules = new String[] {"Students", "Pre-Enrollment", "Scheduling", "Transportation", "Assets"};}
!{var supportModules = new String[] {"Discipline", "Special Ed", "Health", "Counseling", "Outreach"};}
!{var districtModules = new String[] {"Cafeteria", "Fees", "Visitors", "Data", "Integrations", "Roles"};}
!{var currentUser = org.hydrogen.web.security.TemplateSecurity.currentUser();}
!{var scope = districtName + " · " + schoolName;}
!{String moduleHref = activeModule == null ? null : switch (activeModule) {
    case "Home" -> "/home";
    case "Students" -> "/students";
    case "Pre-Enrollment" -> "/pre-enrollment";
    case "Attendance" -> "/attendance/clerk";
    case "Gradebook" -> "/gradebook";
    case "Standards" -> "/district/standards";
    case "Report Cards" -> "/report-cards";
    case "Scheduling" -> "/scheduling";
    case "Transportation" -> "/transportation";
    case "Discipline" -> "/discipline";
    case "Special Ed" -> "/sped";
    case "Health" -> "/health";
    case "Counseling" -> "/counseling";
    case "Substitutes" -> "/substitutes";
    case "Outreach" -> "/outreach";
    case "Cafeteria" -> "/cafeteria";
    case "Fees" -> "/fees";
    case "Assets" -> "/assets";
    case "Visitors" -> "/visitors";
    case "Data" -> "/data";
    case "Integrations" -> "/integrations";
    case "Roles" -> "/district/roles";
    default -> null;
};}
!{boolean onModuleRoot = moduleHref != null && currentPath != null && (currentPath.equals(moduleHref) || currentPath.startsWith(moduleHref + "?"));}
!{boolean moduleCrumb = activeModule != null && !activeModule.isEmpty() && !activeModule.equals(heading) && !onModuleRoot;}

<body class="frame frame--side${focusMode ? " frame--focus" : ""} school-color--blue b3c-page${privacyBlurred ? " is-privacy-blurred" : ""}">
<a class="skip-link b3c-skip" href="#main-content">Skip to main content</a>
<div class="b3c-shell${privacyBlurred ? " is-privacy-blurred" : ""}" data-b3c-shell>
    <header class="frame-bar b3c-header">
        <button type="button" class="frame-menu-button" aria-expanded="false" aria-controls="frame-phone-menu" aria-label="Menu" data-frame-menu-button>
            @template.layout.icon(name = "menu")
        </button>
        <a class="frame-bar__name b3c-brand" href="/home" title="${districtName}">${districtName}</a>
        <div class="frame-suite b3c-tools">
            @if (!focusMode)
                <div class="b3c-quick" role="search">
                    <label class="visually-hidden b3c-sr-only" for="b3c-quick-jump">Jump to a student, class or screen</label>
                    @template.layout.icon(name = "search", extraClass = "b3c-quick-icon")
                    <input id="b3c-quick-jump" class="b3c-quick-input" type="search" data-quick-jump
                           placeholder="Jump to a student, class or screen" autocomplete="off"
                           aria-keyshortcuts="Control+K Meta+K /">
                    <kbd class="b3c-kbd" data-quick-jump-hint aria-hidden="true">Ctrl K</kbd>
                    <button type="button" class="b3c-quick-close" data-quick-jump-close aria-label="Close Quick Jump">@template.layout.icon(name = "close")</button>
                </div>
                <a class="frame-suite__item b3c-quick-open" href="/students" data-quick-jump-open aria-label="Jump to a student, class or screen">@template.layout.icon(name = "search")</a>
            @endif
            <details class="b3c-account" data-b3c-account>
                <summary class="frame-suite__item b3c-user">
                    <span class="b3c-blur-indicator" data-privacy-blur-badge hidden="${!privacyBlurred}" title="Privacy Blur is on">@template.layout.icon(name = "lock")</span>
                    <span class="b3c-user__name">${currentUser != null ? currentUser.displayName() : "Not signed in"}</span>
                    @template.layout.icon(name = "expand_more")
                </summary>
                <div class="b3c-account__panel">
                    <form class="b3c-blur-form" method="post" action="/ui/privacy-blur" data-privacy-blur-toggle>
                        @template.layout.csrf()
                        <input type="hidden" name="blur" value="${privacyBlurred ? "off" : "on"}">
                        <input type="hidden" name="next" value="${currentPath}">
                        <button type="submit" class="b3c-account__item" aria-pressed="${privacyBlurred ? "true" : "false"}" aria-label="Privacy Blur: ${privacyBlurred ? "On" : "Off"}">
                            @template.layout.icon(name = privacyBlurred ? "lock" : "visibility")
                            <span class="b3c-account__label">Privacy Blur</span>
                            <b class="b3c-account__state" data-privacy-blur-state>${privacyBlurred ? "On" : "Off"}</b>
                        </button>
                    </form>
                    @if(currentUser != null)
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
    <div class="frame-body">
        <nav class="frame-quick-launch b3c-modules" aria-label="Modules" data-frame-menu="desktop" data-b3c-tabstrip>
            <p class="b3c-launch-scope"><strong>${schoolName}</strong>${districtName}</p>
            <div class="b3c-nav-group">
                <p class="b3c-nav-group__label">Daily</p>
                <ul class="frame-group">
                    @for (var module : dailyModules)
                        @template.layout.module_item(module = module, activeModule = activeModule, currentPath = currentPath)
                    @endfor
                </ul>
            </div>
            <div class="b3c-nav-group">
                <p class="b3c-nav-group__label">Enrollment</p>
                <ul class="frame-group">
                    @for (var module : enrollmentModules)
                        @template.layout.module_item(module = module, activeModule = activeModule, currentPath = currentPath)
                    @endfor
                </ul>
            </div>
            <div class="b3c-nav-group">
                <p class="b3c-nav-group__label">Support</p>
                <ul class="frame-group">
                    @for (var module : supportModules)
                        @template.layout.module_item(module = module, activeModule = activeModule, currentPath = currentPath)
                    @endfor
                </ul>
            </div>
            <div class="b3c-nav-group">
                <p class="b3c-nav-group__label">District</p>
                <ul class="frame-group">
                    @for (var module : districtModules)
                        @template.layout.module_item(module = module, activeModule = activeModule, currentPath = currentPath)
                    @endfor
                </ul>
            </div>
        </nav>
        <main id="main-content" class="b3c-main" tabindex="-1">
            <div class="frame-page-header">
                <div class="frame-page-header__text">
                    <div class="frame-page-header__line">
                        <nav class="frame-breadcrumb" aria-label="Breadcrumb">
                            <ol>
                                <li><span id="header-back" class="app-contents">${scope}</span></li>
                                @if (moduleCrumb)
                                    <li>@if (linkModuleCrumb && moduleHref != null)<a href="${moduleHref}" class="app-header-back">${activeModule}</a>@else${activeModule}@endif</li>
                                @endif
                            </ol>
                        </nav>
                    </div>
                    @if (heading != null)
                        <h1 class="app-header-title">${heading}</h1>
                    @endif
                </div>
                <div class="b3c-head__actions">
                    <section class="app-header-actions b3c-stepper" aria-label="Working list">${stepper}</section>
                    @if (headerActions != null)<div class="b3c-actions-row">${headerActions}</div>@endif
                </div>
            </div>
            @if (recordHeader != null)${recordHeader}@endif
            @if (pivots != null)
                <nav class="app-pivots app-pivots--small b3c-pivots" aria-label="Sections of this page" data-b3c-tree>${pivots}</nav>
            @endif
            <div id="page-content" class="b3c-body">
                @if (pivots == null)<aside class="b3c-tree" aria-label="Record sections" data-b3c-tree>@if (tree != null)${tree}@endif</aside>@endif
                <div class="b3c-sheet">${main}</div>
                <aside class="b3c-actions" aria-label="Actions" data-b3c-actions>@if (rail != null)${rail}@endif</aside>
            </div>
        </main>
    </div>
    <nav id="frame-phone-menu" class="frame-phone-menu" aria-label="Modules on a phone" data-frame-menu="phone" hidden>
        <p class="b3c-nav-group__label">Daily</p>
        <ul class="frame-group">
            @for (var module : dailyModules)
                @template.layout.module_item(module = module, activeModule = activeModule, currentPath = currentPath)
            @endfor
        </ul>
        <p class="b3c-nav-group__label">Enrollment</p>
        <ul class="frame-group">
            @for (var module : enrollmentModules)
                @template.layout.module_item(module = module, activeModule = activeModule, currentPath = currentPath)
            @endfor
        </ul>
        <p class="b3c-nav-group__label">Support</p>
        <ul class="frame-group">
            @for (var module : supportModules)
                @template.layout.module_item(module = module, activeModule = activeModule, currentPath = currentPath)
            @endfor
        </ul>
        <p class="b3c-nav-group__label">District</p>
        <ul class="frame-group">
            @for (var module : districtModules)
                @template.layout.module_item(module = module, activeModule = activeModule, currentPath = currentPath)
            @endfor
        </ul>
        <ul class="frame-phone-menu__account">
            @if(currentUser != null)
                <li><strong>${currentUser.displayName()}</strong></li>
            @endif
            <li>
                <form method="post" action="/ui/privacy-blur" data-privacy-blur-toggle>
                    @template.layout.csrf()
                    <input type="hidden" name="blur" value="${privacyBlurred ? "off" : "on"}">
                    <input type="hidden" name="next" value="${currentPath}">
                    <button type="submit" class="frame-phone-menu__item" aria-pressed="${privacyBlurred ? "true" : "false"}" aria-label="Privacy Blur: ${privacyBlurred ? "On" : "Off"}">@template.layout.icon(name = privacyBlurred ? "lock" : "visibility")Privacy Blur <b data-privacy-blur-state>${privacyBlurred ? "On" : "Off"}</b></button>
                </form>
            </li>
            @if(currentUser != null)
                <li><a class="frame-phone-menu__item" href="/account/security">@template.layout.icon(name = "verified")Account security</a></li>
                <li>
                    <form method="post" action="/sign-out">
                        @template.layout.csrf()
                        <button type="submit" class="frame-phone-menu__item">@template.layout.icon(name = "logout")Sign out</button>
                    </form>
                </li>
            @endif
        </ul>
    </nav>
</div>
<script src="/js/hydrogen_shell.js" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
</body>
</html>
