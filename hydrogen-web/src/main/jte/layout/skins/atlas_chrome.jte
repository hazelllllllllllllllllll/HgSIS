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
!{var hasSchool = schoolName != null && !schoolName.isBlank();}
!{var scope = hasSchool ? districtName + " · " + schoolName : districtName;}
!{var moduleHref = UiShellContext.moduleHref(activeModule);}
!{boolean atModuleRoot = moduleHref != null && currentPath != null && (currentPath.equals(moduleHref) || currentPath.startsWith(moduleHref + "?"));}
!{boolean moduleCrumb = activeModule != null && !activeModule.isEmpty() && !activeModule.equals(heading) && !atModuleRoot;}
!{var activeAreaId = nav.activeAreaId(activeModule);}
!{var safePath = UiShellContext.normalizePathForFavorite(currentPath);}
!{boolean pinned = UiShellContext.isFavorite(safePath);}
!{var tabLabel = (heading != null && !heading.isBlank()) ? heading : (pageTitle != null && !pageTitle.isBlank() ? pageTitle : (activeModule != null ? activeModule : "Home"));}

<div class="atl-shell${focusMode ? " atl-shell--focus" : ""}">
    @if (!focusMode)
        <nav class="atl-nav" aria-label="Modules" data-frame-menu="desktop" data-b3c-tabstrip data-atl-active-area="${activeAreaId}">
            <div class="atl-spine">
                <div class="atl-spine__top">
                    <a class="atl-spine__home" href="/home" aria-label="${districtName} Home" data-tooltip="${districtName}">
                        @template.layout.icon(name = "school")
                    </a>
                    <div class="atl-spine__domains" role="group" aria-label="Module areas">
                        @for (var area : nav.areas())
                            !{boolean isActiveArea = area.id().equals(activeAreaId);}
                            <button type="button"
                                    class="atl-spine__btn${isActiveArea ? " is-active" : ""}"
                                    data-atl-domain="${area.id()}"
                                    aria-pressed="${isActiveArea ? "true" : "false"}"
                                    aria-label="${area.label()}"
                                    data-tooltip="${area.label()}">
                                @template.layout.icon(name = area.icon())
                            </button>
                        @endfor
                        <button type="button"
                                class="atl-spine__btn"
                                data-atl-domain="workspaces"
                                aria-pressed="false"
                                aria-label="Workspaces"
                                data-tooltip="Workspaces">
                            @template.layout.icon(name = "apps")
                        </button>
                    </div>
                </div>
                <div class="atl-spine__bottom">
                    <button type="button"
                            class="atl-spine__btn atl-spine__btn--toggle"
                            data-atl-shelf-toggle
                            aria-expanded="true"
                            aria-controls="atl-shelf"
                            aria-label="Collapse module shelf"
                            data-tooltip="Collapse shelf">
                        @template.layout.icon(name = "menu_open")
                    </button>
                    <form class="atl-spine__blur-form" method="post" action="/ui/privacy-blur" data-privacy-blur-toggle>
                        @template.layout.csrf()
                        <input type="hidden" name="blur" value="${privacyBlurred ? "off" : "on"}">
                        <input type="hidden" name="next" value="${safePath}">
                        <button type="submit"
                                class="atl-spine__btn atl-spine__btn--blur"
                                aria-pressed="${privacyBlurred ? "true" : "false"}"
                                aria-label="Privacy Blur: ${privacyBlurred ? "On" : "Off"}"
                                data-tooltip="Privacy Blur">
                            @template.layout.icon(name = privacyBlurred ? "lock" : "visibility")
                        </button>
                    </form>
                    @if (allowUserOverride)
                        <a class="atl-spine__btn atl-spine__btn--link"
                           href="/ui/appearance"
                           aria-label="Appearance and Skins"
                           data-tooltip="Appearance">
                            @template.layout.icon(name = "tune")
                        </a>
                    @endif
                </div>
            </div>

            <div id="atl-shelf" class="atl-shelf" data-atl-shelf>
                <div class="atl-school-card">
                    <strong class="atl-school-card__school">${hasSchool ? schoolName : districtName}</strong>
                    @if (hasSchool)
                        <span class="atl-school-card__district">${districtName}</span>
                    @endif
                </div>

                @if (!favorites.isEmpty())
                    <div class="atl-favorites" aria-label="Pinned favorites">
                        <p class="atl-shelf__heading atl-shelf__heading--icon">
                            @template.layout.icon(name = "bookmark")
                            <span>Pinned</span>
                        </p>
                        <ul class="atl-fav-list">
                            @for (var fav : favorites)
                                <li class="atl-fav-item">
                                    <a class="atl-fav-link" href="${fav.href()}">
                                        <span class="atl-fav-link__label">${fav.label()}</span>
                                    </a>
                                    <form method="post" action="/ui/favorites/toggle" class="atl-fav-unpin-form">
                                        @template.layout.csrf()
                                        <input type="hidden" name="href" value="${fav.href()}">
                                        <input type="hidden" name="label" value="${fav.label()}">
                                        <input type="hidden" name="area" value="${fav.area() != null ? fav.area() : ""}">
                                        <input type="hidden" name="next" value="${safePath}">
                                        <button type="submit"
                                                class="atl-fav-unpin"
                                                aria-label="Remove ${fav.label()} from favorites"
                                                title="Unpin">
                                            @template.layout.icon(name = "close")
                                        </button>
                                    </form>
                                </li>
                            @endfor
                        </ul>
                    </div>
                @endif

                <div class="atl-shelf__groups">
                    @for (var area : nav.areas())
                        <div class="atl-group" data-atl-group="${area.id()}">
                            <p class="atl-shelf__heading">${area.label()}</p>
                            <ul class="frame-group atl-group__list">
                                @for (var mod : area.modules())
                                    @template.layout.module_item(module = mod.label(), activeModule = activeModule, currentPath = currentPath)
                                @endfor
                            </ul>
                        </div>
                    @endfor

                    <div class="atl-group" data-atl-group="workspaces" hidden>
                        <p class="atl-shelf__heading">Workspaces</p>
                        <ul class="atl-ws-list">
                            @for (var ws : nav.workspaces())
                                <li>
                                    <a class="atl-ws-link" href="${ws.href()}">
                                        @template.layout.icon(name = ws.icon())
                                        <span>${ws.label()}</span>
                                    </a>
                                </li>
                            @endfor
                        </ul>
                    </div>
                </div>

                <div class="atl-shelf__footer">
                    <button type="button"
                            class="atl-all-toggle"
                            data-atl-all-toggle
                            aria-pressed="false">
                        @template.layout.icon(name = "unfold_more")
                        <span>All areas</span>
                    </button>
                </div>
            </div>
        </nav>
    @endif

    <div class="atl-stage">
        <div class="atl-workspace">
            <header class="frame-bar b3c-header atl-topbar${focusMode ? " atl-topbar--focus" : ""}">
                @if (focusMode)
                    <div class="atl-topbar__left atl-topbar__left--focus">
                        <a class="atl-focus-exit" href="/home" title="Return to Home">
                            @template.layout.icon(name = "arrow_back")
                            <span>Home</span>
                        </a>
                        <span class="atl-focus-scope">${scope}</span>
                        <span class="atl-topbar__sep" aria-hidden="true">&#8250;</span>
                        <span class="atl-focus-title">${tabLabel}</span>
                    </div>
                @else
                    <div class="atl-topbar__left">
                        <button type="button" class="frame-menu-button atl-menu-btn" aria-expanded="false" aria-controls="frame-phone-menu" aria-label="Menu" data-frame-menu-button>
                            @template.layout.icon(name = "menu")
                        </button>
                        <a class="atl-topbar__mobile-brand" href="/home">${districtName}</a>
                        <div class="atl-topbar__crumb">
                            <span class="atl-topbar__scope">${scope}</span>
                            @if (activeModule != null && !activeModule.isBlank())
                                <span class="atl-topbar__sep" aria-hidden="true">&#8250;</span>
                                @if (moduleHref != null && !atModuleRoot)
                                    <a class="atl-topbar__mod" href="${moduleHref}">${activeModule}</a>
                                @else
                                    <span class="atl-topbar__mod">${activeModule}</span>
                                @endif
                            @endif
                        </div>
                        @if (currentUser != null)
                            <form method="post" action="/ui/favorites/toggle" class="atl-pin-form">
                                @template.layout.csrf()
                                <input type="hidden" name="href" value="${safePath}">
                                <input type="hidden" name="label" value="${tabLabel}">
                                <input type="hidden" name="area" value="${activeModule != null ? activeModule : "Home"}">
                                <input type="hidden" name="next" value="${safePath}">
                                <button type="submit"
                                        class="atl-pin-btn${pinned ? " is-pinned" : ""}"
                                        aria-pressed="${pinned ? "true" : "false"}"
                                        aria-label="${pinned ? "Unpin favorite" : "Pin favorite"}"
                                        title="${pinned ? "Remove from Favorites" : "Pin to Favorites"}">
                                    @template.layout.icon(name = "grade")
                                </button>
                            </form>
                        @endif
                    </div>
                @endif

                <div class="frame-suite b3c-tools atl-topbar__right">
                    @if (!focusMode)
                        <div class="b3c-quick atl-quick" role="search">
                            <label class="visually-hidden b3c-sr-only" for="b3c-quick-jump">Jump to a student, class or screen</label>
                            @template.layout.icon(name = "search", extraClass = "b3c-quick-icon")
                            <input id="b3c-quick-jump" class="b3c-quick-input" type="search" data-quick-jump
                                   placeholder="Jump to a student, class or screen" autocomplete="off"
                                   aria-keyshortcuts="Control+K Meta+K /">
                            <kbd class="b3c-kbd" data-quick-jump-hint aria-hidden="true">Ctrl K</kbd>
                            <button type="button" class="b3c-quick-close" data-quick-jump-close aria-label="Close Quick Jump">@template.layout.icon(name = "close")</button>
                        </div>
                        <a class="frame-suite__item b3c-quick-open atl-quick-open" href="/students" data-quick-jump-open aria-label="Jump to a student, class or screen">@template.layout.icon(name = "search")</a>
                    @endif
                    <details class="b3c-account atl-account" data-b3c-account>
                        <summary class="frame-suite__item b3c-user atl-user">
                            <span class="b3c-blur-indicator atl-blur-badge" data-privacy-blur-badge hidden="${!privacyBlurred}" title="Privacy Blur is on">@template.layout.icon(name = "lock")</span>
                            <span class="b3c-user__name">${currentUser != null ? currentUser.displayName() : "Not signed in"}</span>
                            @template.layout.icon(name = "expand_more")
                        </summary>
                        @template.layout.skins.skin_account_panel(
                            activeShellId = "atlas",
                            privacyBlurred = privacyBlurred,
                            safePath = safePath,
                            allowUserOverride = allowUserOverride,
                            focusMode = focusMode,
                            currentUser = currentUser
                        )
                    </details>
                </div>
            </header>

            <main id="main-content" class="b3c-main atl-main" tabindex="-1">
                <div class="atl-print-header" aria-hidden="true">
                    <strong>${districtName}</strong>
                    @if (hasSchool) · <span>${schoolName}</span>@endif
                    <span> — ${tabLabel}</span>
                </div>
                <div class="frame-page-header atl-page-header">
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
                            <h1 class="app-header-title atl-title">${heading}</h1>
                        @endif
                    </div>
                    <div class="b3c-head__actions">
                        <section class="app-header-actions b3c-stepper" aria-label="Working list">${stepper}</section>
                        @if (headerActions != null)<div class="b3c-actions-row">${headerActions}</div>@endif
                    </div>
                </div>
                @if (recordHeader != null)${recordHeader}@endif
                @if (pivots != null)
                    <nav class="app-pivots app-pivots--small b3c-pivots atl-pivots" aria-label="Sections of this page" data-b3c-tree>${pivots}</nav>
                @endif
                <div id="page-content" class="b3c-body atl-body">
                    @if (pivots == null)<aside class="b3c-tree" aria-label="Record sections" data-b3c-tree>@if (tree != null)${tree}@endif</aside>@endif
                    <div class="b3c-sheet">${main}</div>
                    <aside class="b3c-actions" aria-label="Actions" data-b3c-actions>@if (rail != null)${rail}@endif</aside>
                </div>
            </main>
        </div>
    </div>
</div>

@if (!focusMode)
    <nav id="frame-phone-menu" class="frame-phone-menu atl-phone-menu" aria-label="Modules on a phone" data-frame-menu="phone" hidden>
        @if (!favorites.isEmpty())
            <p class="b3c-nav-group__label">Pinned</p>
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
        @if (!nav.workspaces().isEmpty())
            <p class="b3c-nav-group__label">Workspaces</p>
            <ul class="frame-group">
                @for (var ws : nav.workspaces())
                    <li><a class="frame-menu-item" href="${ws.href()}">${ws.label()}</a></li>
                @endfor
            </ul>
        @endif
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
