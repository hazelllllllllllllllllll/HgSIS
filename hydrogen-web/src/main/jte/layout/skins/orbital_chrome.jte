@import gg.jte.Content
@import java.util.List
@import org.hydrogen.domain.auth.AuthUser
@import org.hydrogen.web.ui.shell.ShellNavigation
@import org.hydrogen.web.ui.shell.UiShellContext
@import org.hydrogen.web.ui.shell.UiShellRepository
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
@param List<UiShellRepository.UserFavorite> favorites
@param boolean allowUserOverride
@param AuthUser currentUser
!{var scope = districtName + " · " + schoolName;}
!{var moduleHref = UiShellContext.moduleHref(activeModule);}
!{boolean atModuleRoot = moduleHref != null && currentPath != null && (currentPath.equals(moduleHref) || currentPath.startsWith(moduleHref + "?"));}
!{boolean moduleCrumb = activeModule != null && !activeModule.isEmpty() && !activeModule.equals(heading) && !atModuleRoot;}
!{var activeAreaId = nav.activeAreaId(activeModule);}
!{var safePath = UiShellContext.normalizePathForFavorite(currentPath);}
!{boolean pinned = UiShellContext.isFavorite(safePath);}
!{var tabLabel = (heading != null && !heading.isBlank()) ? heading : (pageTitle != null && !pageTitle.isBlank() ? pageTitle : (activeModule != null ? activeModule : "Home"));}

@if (focusMode)
    <header class="frame-bar b3c-header odk-bar odk-bar--focus">
        <div class="odk-bar__left">
            <a class="odk-focus-exit" href="/home" title="Return to Home">
                @template.layout.icon(name = "arrow_back")
                <span>Home</span>
            </a>
            <span class="odk-focus-scope">${scope}</span>
            <span class="odk-focus-sep" aria-hidden="true">/</span>
            <span class="odk-focus-title">${tabLabel}</span>
        </div>
        <div class="frame-suite b3c-tools odk-bar__right">
            <details class="b3c-account odk-account" data-b3c-account>
                <summary class="frame-suite__item b3c-user odk-user">
                    <span class="b3c-blur-indicator odk-blur-chip" data-privacy-blur-badge hidden="${!privacyBlurred}" title="Privacy Blur is on">
                        @template.layout.icon(name = "lock")
                        <span class="odk-blur-chip__text">Blur</span>
                    </span>
                    <span class="b3c-user__name">${currentUser != null ? currentUser.displayName() : "Not signed in"}</span>
                    @template.layout.icon(name = "expand_more")
                </summary>
                @template.layout.skins.skin_account_panel(
                    activeShellId = "orbital",
                    privacyBlurred = privacyBlurred,
                    safePath = safePath,
                    allowUserOverride = allowUserOverride,
                    focusMode = focusMode,
                    currentUser = currentUser
                )
            </details>
        </div>
    </header>
@else
    <header class="frame-bar b3c-header odk-bar">
        <div class="odk-bar__left">
            <button type="button" class="frame-menu-button odk-menu-btn" aria-expanded="false" aria-controls="frame-phone-menu" aria-label="Menu" data-frame-menu-button>
                @template.layout.icon(name = "menu")
            </button>
            <a class="frame-bar__name b3c-brand odk-brand" href="/home" title="${scope}">
                <span class="odk-crest" aria-hidden="true"></span>
                <span class="odk-brand__district">${districtName}</span>
            </a>
            @if (schoolName != null && !schoolName.isBlank())
                <span class="odk-school-pill" title="${schoolName}">${schoolName}</span>
            @endif
        </div>

        <div class="odk-bar__center">
            <div class="b3c-quick odk-lens" role="search">
                <label class="visually-hidden b3c-sr-only" for="b3c-quick-jump">Jump to a student, class or screen</label>
                @template.layout.icon(name = "search", extraClass = "b3c-quick-icon")
                <input id="b3c-quick-jump" class="b3c-quick-input" type="search" data-quick-jump
                       placeholder="Jump to a student, class or screen" autocomplete="off"
                       aria-keyshortcuts="Control+K Meta+K /">
                <kbd class="b3c-kbd" data-quick-jump-hint aria-hidden="true">Ctrl K</kbd>
                <button type="button" class="b3c-quick-close" data-quick-jump-close aria-label="Close Quick Jump">@template.layout.icon(name = "close")</button>
            </div>
        </div>

        <div class="frame-suite b3c-tools odk-bar__right">
            <a class="frame-suite__item b3c-quick-open odk-quick-open" href="/students" data-quick-jump-open aria-label="Jump to a student, class or screen">@template.layout.icon(name = "search")</a>

            <details class="odk-popover" data-odk-popover="workspaces">
                <summary class="odk-capsule-btn" aria-label="Workspaces" title="Switch workspace">
                    @template.layout.icon(name = "apps")
                    <span class="odk-capsule-btn__label">Workspaces</span>
                </summary>
                <div class="odk-popover__panel odk-popover__panel--workspaces" role="region" aria-label="Workspaces">
                    <div class="odk-popover__head">Workspaces</div>
                    <ul class="odk-popover__list">
                        @for (var ws : nav.workspaces())
                            <li class="odk-popover__item">
                                <a class="odk-popover__ws-link" href="${ws.href()}">
                                    @template.layout.icon(name = ws.icon())
                                    <span>${ws.label()}</span>
                                </a>
                            </li>
                        @endfor
                    </ul>
                </div>
            </details>

            <details class="odk-popover" data-odk-popover="favorites">
                <summary class="odk-capsule-btn" aria-label="Favorites" title="Pinned favorites">
                    @template.layout.icon(name = "bookmark")
                    <span class="odk-capsule-btn__label">Pinned</span>
                    @if (!favorites.isEmpty())
                        <span class="odk-badge b3c-num">${favorites.size()}</span>
                    @endif
                </summary>
                <div class="odk-popover__panel odk-popover__panel--favorites" role="region" aria-label="Pinned favorites">
                    <div class="odk-popover__head odk-popover__head--row">
                        <span>Pinned Favorites</span>
                        @if (currentUser != null)
                            <form method="post" action="/ui/favorites/toggle" class="odk-pin-inline">
                                @template.layout.csrf()
                                <input type="hidden" name="href" value="${safePath}">
                                <input type="hidden" name="label" value="${tabLabel}">
                                <input type="hidden" name="area" value="${activeModule != null ? activeModule : "Home"}">
                                <input type="hidden" name="next" value="${safePath}">
                                <button type="submit" class="odk-pin-chip${pinned ? " is-pinned" : ""}" aria-pressed="${pinned ? "true" : "false"}">
                                    @template.layout.icon(name = pinned ? "check" : "push_pin")
                                    <span>${pinned ? "Pinned" : "Pin page"}</span>
                                </button>
                            </form>
                        @endif
                    </div>
                    @if (favorites.isEmpty())
                        <p class="odk-popover__empty">Pin frequent screens here for quick access from the top capsule.</p>
                    @else
                        <ul class="odk-popover__list">
                            @for (var fav : favorites)
                                <li class="odk-popover__item">
                                    <a class="odk-popover__link" href="${fav.href()}">
                                        <span class="odk-popover__label">${fav.label()}</span>
                                        @if (fav.area() != null && !fav.area().isBlank())
                                            <span class="odk-popover__meta">${fav.area()}</span>
                                        @endif
                                    </a>
                                    <form method="post" action="/ui/favorites/toggle" class="odk-popover__unpin-form">
                                        @template.layout.csrf()
                                        <input type="hidden" name="href" value="${fav.href()}">
                                        <input type="hidden" name="label" value="${fav.label()}">
                                        <input type="hidden" name="area" value="${fav.area() != null ? fav.area() : ""}">
                                        <input type="hidden" name="next" value="${safePath}">
                                        <button type="submit" class="odk-popover__unpin" aria-label="Remove ${fav.label()} from favorites" title="Remove">
                                            @template.layout.icon(name = "close")
                                        </button>
                                    </form>
                                </li>
                            @endfor
                        </ul>
                    @endif
                </div>
            </details>

            <details class="b3c-account odk-account" data-b3c-account>
                <summary class="frame-suite__item b3c-user odk-user">
                    <span class="b3c-blur-indicator odk-blur-chip" data-privacy-blur-badge hidden="${!privacyBlurred}" title="Privacy Blur is on">
                        @template.layout.icon(name = "lock")
                        <span class="odk-blur-chip__text">Blur</span>
                    </span>
                    <span class="b3c-user__name">${currentUser != null ? currentUser.displayName() : "Not signed in"}</span>
                    @template.layout.icon(name = "expand_more")
                </summary>
                @template.layout.skins.skin_account_panel(
                    activeShellId = "orbital",
                    privacyBlurred = privacyBlurred,
                    safePath = safePath,
                    allowUserOverride = allowUserOverride,
                    focusMode = focusMode,
                    currentUser = currentUser
                )
            </details>
        </div>
    </header>
@endif

<div class="frame-body">
    <main id="main-content" class="b3c-main odk-main" tabindex="-1">
        <div class="odk-print-header" aria-hidden="true">
            <strong>${districtName}</strong>
            @if (schoolName != null && !schoolName.isBlank()) · <span>${schoolName}</span>@endif
            <span> — ${tabLabel}</span>
        </div>
        <div class="frame-page-header odk-page-head">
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
                    <h1 class="app-header-title odk-title">${heading}</h1>
                @endif
            </div>
            <div class="b3c-head__actions odk-head-actions">
                <section class="app-header-actions b3c-stepper" aria-label="Working list">${stepper}</section>
                @if (headerActions != null)<div class="b3c-actions-row">${headerActions}</div>@endif
                @if (currentUser != null && !focusMode)
                    <form method="post" action="/ui/favorites/toggle" class="odk-fav-toggle">
                        @template.layout.csrf()
                        <input type="hidden" name="href" value="${safePath}">
                        <input type="hidden" name="label" value="${tabLabel}">
                        <input type="hidden" name="area" value="${activeModule != null ? activeModule : "Home"}">
                        <input type="hidden" name="next" value="${safePath}">
                        <button type="submit" class="odk-fav-btn${pinned ? " is-pinned" : ""}"
                                aria-pressed="${pinned ? "true" : "false"}"
                                aria-label="${pinned ? "Unpin favorite" : "Pin favorite"}"
                                title="${pinned ? "Remove from Favorites" : "Pin to Favorites"}">
                            @template.layout.icon(name = "grade")
                        </button>
                    </form>
                @endif
            </div>
        </div>
        @if (recordHeader != null)${recordHeader}@endif
        @if (pivots != null)
            <nav class="app-pivots app-pivots--small b3c-pivots odk-pivots" aria-label="Sections of this page" data-b3c-tree>${pivots}</nav>
        @endif
        <div id="page-content" class="b3c-body">
            @if (pivots == null)<aside class="b3c-tree" aria-label="Record sections" data-b3c-tree>@if (tree != null)${tree}@endif</aside>@endif
            <div class="b3c-sheet">${main}</div>
            <aside class="b3c-actions" aria-label="Actions" data-b3c-actions>@if (rail != null)${rail}@endif</aside>
        </div>
    </main>
</div>

@if (!focusMode)
    <nav class="odk-dock-wrap" aria-label="Modules" data-frame-menu="desktop" data-b3c-tabstrip data-odk-active-area="${activeAreaId}">
        <div id="odk-module-tray" class="odk-tray is-open" data-odk-tray>
            @for (var area : nav.areas())
                !{boolean isAreaActive = area.id().equals(activeAreaId);}
                <div class="odk-tray__group" data-odk-area="${area.id()}" hidden="${!isAreaActive}">
                    <span class="odk-tray__domain">${area.label()}</span>
                    <ul class="odk-tray__list">
                        @for (var mod : area.modules())
                            @template.layout.module_item(module = mod.label(), activeModule = activeModule, currentPath = currentPath)
                        @endfor
                    </ul>
                </div>
            @endfor
        </div>

        <div class="odk-dock" role="toolbar" aria-label="Module domains">
            <div class="odk-dock__domains">
                @for (var area : nav.areas())
                    !{boolean isAreaActive = area.id().equals(activeAreaId);}
                    <button type="button"
                            class="odk-domain-btn${isAreaActive ? " is-active" : ""}"
                            data-odk-domain="${area.id()}"
                            aria-pressed="${isAreaActive ? "true" : "false"}"
                            aria-expanded="${isAreaActive ? "true" : "false"}"
                            aria-controls="odk-module-tray">
                        @template.layout.icon(name = area.icon())
                        <span class="odk-domain-btn__label">${area.label()}</span>
                    </button>
                @endfor
            </div>
            <span class="odk-dock__sep" aria-hidden="true"></span>
            <button type="button"
                    class="odk-tray-toggle"
                    data-odk-tray-toggle
                    aria-expanded="true"
                    aria-controls="odk-module-tray"
                    aria-label="Hide module tray"
                    title="Collapse or expand module tray">
                @template.layout.icon(name = "expand_more")
            </button>
            <details class="odk-popover odk-all-menu" data-odk-popover="all-modules">
                <summary class="odk-all-menu__trigger" aria-label="All modules" title="All modules">
                    @template.layout.icon(name = "view_module")
                </summary>
                <div class="odk-all-menu__panel" role="region" aria-label="All modules">
                    <div class="odk-popover__head">All Modules</div>
                    <div class="odk-all-menu__grid">
                        @for (var area : nav.areas())
                            <div class="odk-all-menu__col">
                                <p class="odk-all-menu__heading">${area.label()}</p>
                                <ul class="odk-all-menu__list">
                                    @for (var mod : area.modules())
                                        <li>
                                            <a class="odk-all-menu__link${mod.label().equals(activeModule) ? " is-active" : ""}" href="${mod.href()}">${mod.label()}</a>
                                        </li>
                                    @endfor
                                </ul>
                            </div>
                        @endfor
                    </div>
                </div>
            </details>
        </div>
    </nav>

    <nav id="frame-phone-menu" class="frame-phone-menu odk-phone-menu" aria-label="Modules on a phone" data-frame-menu="phone" hidden>
        @if (!favorites.isEmpty())
            <p class="b3c-nav-group__label">Pinned Favorites</p>
            <ul class="frame-group">
                @for (var fav : favorites)
                    <li><a class="frame-menu-item" href="${fav.href()}">${fav.label()}</a></li>
                @endfor
            </ul>
        @endif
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
                    <button type="submit" class="frame-phone-menu__item" aria-pressed="${privacyBlurred ? "true" : "false"}" aria-label="Privacy Blur: ${privacyBlurred ? "On" : "Off"}">@template.layout.icon(name = privacyBlurred ? "lock" : "visibility")Privacy Blur <b data-privacy-blur-state>${privacyBlurred ? "On" : "Off"}</b></button>
                </form>
            </li>
            @if (allowUserOverride)
                <li><a class="frame-phone-menu__item" href="/ui/appearance">@template.layout.icon(name = "tune")Appearance &amp; Skins</a></li>
            @endif
            @if (currentUser != null)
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
@endif
