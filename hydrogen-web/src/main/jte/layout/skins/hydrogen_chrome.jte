@import gg.jte.Content
@import org.hydrogen.domain.auth.AuthUser
@import org.hydrogen.web.ui.shell.ShellNavigation
@import org.hydrogen.web.ui.shell.UiShellContext
@param String pageTitle
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String activeModule
@param Content stepper
@param Content main
@param Content tree
@param Content rail
@param String heading
@param Content pivots
@param Content headerActions
@param Content recordHeader
@param boolean linkModuleCrumb
@param boolean focusMode
@param ShellNavigation.NavigationView nav
@param boolean allowUserOverride
@param AuthUser currentUser
!{var scope = districtName + " · " + schoolName;}
!{var moduleHref = UiShellContext.moduleHref(activeModule);}
!{boolean atModuleRoot = moduleHref != null && currentPath != null && (currentPath.equals(moduleHref) || currentPath.startsWith(moduleHref + "?"));}
!{boolean moduleCrumb = activeModule != null && !activeModule.isEmpty() && !activeModule.equals(heading) && !atModuleRoot;}
!{var safePath = UiShellContext.normalizePathForFavorite(currentPath);}
!{var effectiveLogoUrl = UiShellContext.effectiveLogoUrl();}

<header class="frame-bar b3c-header">
    @if (!focusMode)
        <button type="button" class="frame-menu-button" aria-expanded="false" aria-controls="frame-phone-menu" aria-label="Menu" data-frame-menu-button>
            @template.layout.icon(name = "menu")
        </button>
    @endif
    <a class="frame-bar__name b3c-brand" href="/home" title="${districtName}">
        @if (effectiveLogoUrl != null)
            <img class="b3c-brand__logo" src="${effectiveLogoUrl}" alt="">
        @endif
        <span>${districtName}</span>
    </a>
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
                <span class="b3c-blur-indicator" data-privacy-blur-badge hidden="${!privacyBlurred}" title="Privacy Mode is on (student info hidden)">@template.layout.icon(name = "lock")</span>
                <span class="b3c-user__name">${currentUser != null ? currentUser.displayName() : "Not signed in"}</span>
                @template.layout.icon(name = "expand_more")
            </summary>
            @template.layout.skins.skin_account_panel(
                activeShellId = "hydrogen",
                privacyBlurred = privacyBlurred,
                safePath = safePath,
                allowUserOverride = allowUserOverride,
                focusMode = focusMode,
                currentUser = currentUser,
                hasLmsFederation = nav.hasLmsFederation()
            )
        </details>
    </div>
</header>
<div class="frame-body">
    @if (!focusMode)
        <nav class="frame-quick-launch b3c-modules" aria-label="Modules" data-frame-menu="desktop" data-b3c-tabstrip>
            <p class="b3c-launch-scope"><strong>${schoolName}</strong>${districtName}</p>
            @for (var area : nav.areas())
                <div class="b3c-nav-group">
                    <p class="b3c-nav-group__label">${area.label()}</p>
                    <ul class="frame-group">
                        @for (var mod : area.modules())
                            @template.layout.module_item(module = mod.label(), activeModule = activeModule, currentPath = currentPath)
                        @endfor
                    </ul>
                </div>
            @endfor
        </nav>
    @endif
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
            @if (pivots == null)<aside class="b3c-tree" aria-label="Record sections" data-b3c-tree hidden="${tree == null}">@if (tree != null)${tree}@endif</aside>@endif
            <div class="b3c-sheet">${main}</div>
            <aside class="b3c-actions" aria-label="Actions" data-b3c-actions hidden="${rail == null}">@if (rail != null)${rail}@endif</aside>
        </div>
    </main>
</div>
@if (!focusMode)
    <nav id="frame-phone-menu" class="frame-phone-menu" aria-label="Modules on a phone" data-frame-menu="phone" hidden>
        @for (var area : nav.areas())
            <p class="b3c-nav-group__label">${area.label()}</p>
            <ul class="frame-group">
                @for (var mod : area.modules())
                    @template.layout.module_item(module = mod.label(), activeModule = activeModule, currentPath = currentPath)
                @endfor
            </ul>
        @endfor
        <ul class="frame-phone-menu__account">
            @if (currentUser != null)
                <li><strong>${currentUser.displayName()}</strong></li>
            @endif
            <li>
                <form method="post" action="/ui/privacy-blur" data-privacy-blur-toggle>
                    @template.layout.csrf()
                    <input type="hidden" name="blur" value="${privacyBlurred ? "off" : "on"}">
                    <input type="hidden" name="next" value="${safePath}">
                    <button type="submit" class="frame-phone-menu__item" aria-pressed="${privacyBlurred ? "true" : "false"}" aria-label="Privacy Mode: ${privacyBlurred ? "On" : "Off"}">@template.layout.icon(name = privacyBlurred ? "lock" : "visibility")Privacy Mode <b data-privacy-blur-state>${privacyBlurred ? "On" : "Off"}</b></button>
                </form>
            </li>
            @if (currentUser != null)
                <li><a class="frame-phone-menu__item" href="/account/settings">@template.layout.icon(name = "settings")Account settings</a></li>
                <li>
                    <form method="post" action="/sign-out">
                        @template.layout.csrf()
                        <button type="submit" class="frame-phone-menu__item">@template.layout.icon(name = "logout")Sign out</button>
                    </form>
                </li>
            @endif
        </ul>
    </nav>
@endif
