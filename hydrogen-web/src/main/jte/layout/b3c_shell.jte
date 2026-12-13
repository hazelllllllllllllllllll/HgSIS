@import gg.jte.Content
@param String pageTitle
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String activeModule
@param Content stepper
@param Content tree
@param Content main
@param Content rail
@param String heading = null
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <title>${pageTitle} · Hydrogen SIS</title>
    <link rel="stylesheet" href="/css/b3c.css">
</head>
<%-- The workstation in the design system's side frame (the Rails SIS's layout): the bar in the school color with
     Quick Jump, Privacy Blur and the person; quick launch with the modules; the page header with the breadcrumb,
     the optional title and the Working List stepper; then the record sections, the sheet and the actions.
     The parameters and the data-b3c-* hooks are unchanged from the earlier shell, so every page keeps working.
     A page that prints its own <h1> leaves heading out; one that doesn't passes it, and the header shows it. --%>
!{var modules = new String[] {"Home", "Students", "Attendance", "Gradebook", "Scheduling", "Special Ed", "Outreach", "Data", "Roles"};}
!{var currentUser = org.hydrogen.web.security.TemplateSecurity.currentUser();}
!{var scope = districtName + " · " + schoolName;}
!{var moduleCrumb = activeModule != null && !activeModule.isEmpty() && !activeModule.equals(heading);}

<body class="frame frame--side school-color--blue b3c-page${privacyBlurred ? " is-privacy-blurred" : ""}">
<a class="skip-link b3c-skip" href="#main-content">Skip to main content</a>
<div class="b3c-shell${privacyBlurred ? " is-privacy-blurred" : ""}" data-b3c-shell>
    <header class="frame-bar b3c-header">
        <button type="button" class="frame-menu-button" aria-expanded="false" aria-controls="frame-phone-menu" aria-label="Menu" data-frame-menu-button>
            @template.layout.icon(name = "menu")
        </button>
        <a class="frame-bar__name b3c-brand" href="/home" title="${districtName}">${districtName}</a>
        <div class="frame-suite b3c-tools">
            <div class="b3c-quick" role="search">
                <label class="visually-hidden b3c-sr-only" for="b3c-quick-jump">Jump to student, section, screen</label>
                @template.layout.icon(name = "search", extraClass = "b3c-quick-icon")
                <input id="b3c-quick-jump" class="b3c-quick-input" type="search" data-quick-jump
                       placeholder="Jump to student, section, screen…" autocomplete="off"
                       aria-keyshortcuts="Control+K Meta+K /">
                <kbd class="b3c-kbd" data-quick-jump-hint aria-hidden="true">Ctrl K</kbd>
            </div>
            <form class="b3c-blur-form" method="post" action="/ui/privacy-blur" data-privacy-blur-toggle>
                @template.layout.csrf()
                <input type="hidden" name="blur" value="${privacyBlurred ? "off" : "on"}">
                <input type="hidden" name="next" value="${currentPath}">
                <button type="submit" class="frame-suite__item b3c-tool" aria-pressed="${privacyBlurred ? "true" : "false"}">@template.layout.icon(name = privacyBlurred ? "lock" : "visibility")Privacy Blur: <span data-privacy-blur-state>${privacyBlurred ? "On" : "Off"}</span></button>
            </form>
            @if(currentUser != null)
                <span class="frame-suite__item b3c-user">@template.layout.icon(name = "person")${currentUser.displayName()}</span>
                <form class="b3c-blur-form b3c-sign-out" method="post" action="/sign-out">
                    @template.layout.csrf()
                    <button type="submit" class="frame-suite__item b3c-tool">@template.layout.icon(name = "logout")Sign out</button>
                </form>
            @else
                <span class="frame-suite__item b3c-user">@template.layout.icon(name = "person")Not signed in</span>
            @endif
        </div>
    </header>
    <div class="frame-body">
        <nav class="frame-quick-launch b3c-modules" aria-label="Modules" data-frame-menu="desktop" data-b3c-tabstrip>
            <ul class="frame-group">
                @template.layout.module_item(module = modules[0], activeModule = activeModule, currentPath = currentPath)
            </ul>
            <ul class="frame-group">
                @for (int i = 1; i < modules.length - 1; i++)
                    @template.layout.module_item(module = modules[i], activeModule = activeModule, currentPath = currentPath)
                @endfor
            </ul>
            <ul class="frame-group">
                @template.layout.module_item(module = modules[modules.length - 1], activeModule = activeModule, currentPath = currentPath)
            </ul>
        </nav>
        <main id="main-content" class="b3c-main" tabindex="-1">
            <div class="frame-page-header">
                <div class="frame-page-header__text">
                    <div class="frame-page-header__line">
                        <nav class="frame-history" aria-label="History">
                            <button type="button" class="frame-history__button frame-history__button--back" data-frame-history="back" aria-label="Back" title="Back" disabled>
                                @template.layout.icon(name = "arrow_back", extraClass = "frame-history__icon")
                            </button>
                            <button type="button" class="frame-history__button frame-history__button--forward" data-frame-history="forward" aria-label="Forward" title="Forward" disabled>
                                @template.layout.icon(name = "arrow_forward", extraClass = "frame-history__icon")
                            </button>
                        </nav>
                        <nav class="frame-breadcrumb" aria-label="Breadcrumb">
                            <ol>
                                @if (moduleCrumb)
                                    <li>${scope}</li>
                                    <li><span id="header-back" class="app-contents">@if (activeModule.equals("Home"))<a href="/home" class="app-header-back">${activeModule}</a>@elseif (activeModule.equals("Students"))<a href="/students" class="app-header-back">${activeModule}</a>@elseif (activeModule.equals("Scheduling"))<a href="/scheduling" class="app-header-back">${activeModule}</a>@elseif (activeModule.equals("Roles"))<a href="/district/roles" class="app-header-back">${activeModule}</a>@else${activeModule}@endif</span></li>
                                @else
                                    <li><span id="header-back" class="app-contents">${scope}</span></li>
                                @endif
                            </ol>
                        </nav>
                    </div>
                    @if (heading != null)
                        <h1 class="app-header-title">${heading}</h1>
                    @endif
                </div>
                <section class="app-header-actions b3c-stepper" aria-label="Working list">${stepper}</section>
            </div>
            <div id="page-content" class="b3c-body">
                <aside class="b3c-tree" aria-label="Record sections" data-b3c-tree>${tree}</aside>
                <div class="b3c-sheet">${main}</div>
                <aside class="b3c-actions" aria-label="Actions" data-b3c-actions>${rail}</aside>
            </div>
        </main>
    </div>
    <nav id="frame-phone-menu" class="frame-phone-menu" aria-label="Modules on a phone" data-frame-menu="phone" hidden>
        <ul class="frame-group">
            @for (var module : modules)
                @template.layout.module_item(module = module, activeModule = activeModule, currentPath = currentPath)
            @endfor
        </ul>
        @if(currentUser != null)
            <ul class="frame-phone-menu__account">
                <li><strong>${currentUser.displayName()}</strong></li>
                <li>
                    <form method="post" action="/sign-out">
                        @template.layout.csrf()
                        <button type="submit" class="frame-phone-menu__item">@template.layout.icon(name = "logout")Sign out</button>
                    </form>
                </li>
            </ul>
        @endif
    </nav>
</div>
<script src="/js/hydrogen_shell.js" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
</body>
</html>
