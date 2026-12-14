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
!{var navAreas = nav.areas();
  String activeAreaIndexLabel = "";
  for (int i = 0; i < navAreas.size(); i++) {
      if (navAreas.get(i).id().equals(activeAreaId)) {
          activeAreaIndexLabel = (i + 1 < 10 ? "0" : "") + (i + 1) + " " + navAreas.get(i).label();
          break;
      }
  }}

@if (focusMode)
    <header class="frame-bar b3c-header brd-masthead brd-masthead--focus">
        <div class="brd-focus-left">
            <a class="brd-focus-exit" href="/home" title="Return to Home">
                @template.layout.icon(name = "arrow_back")
                <span>Home</span>
            </a>
            <span class="brd-focus-scope">${scope}</span>
            <span class="brd-focus-sep" aria-hidden="true">/</span>
            <span class="brd-focus-title">${tabLabel}</span>
        </div>
        <div class="frame-suite b3c-tools brd-masthead__utils">
            <span class="brd-redact-cell" title="Privacy Blur status">
                <span class="brd-redact-cell__off">REDACT: OFF</span>
                <span class="brd-redact-cell__on">REDACT: ON</span>
            </span>
            <details class="b3c-account brd-account" data-b3c-account>
                <summary class="frame-suite__item b3c-user brd-account__trigger">
                    <span class="b3c-blur-indicator" data-privacy-blur-badge hidden="${!privacyBlurred}" title="Privacy Blur is on">@template.layout.icon(name = "lock")</span>
                    <span class="b3c-user__name">${currentUser != null ? currentUser.displayName() : "Not signed in"}</span>
                    @template.layout.icon(name = "expand_more")
                </summary>
                @template.layout.skins.skin_account_panel(
                    activeShellId = "broadsheet",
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
    <header class="frame-bar b3c-header brd-masthead">
        <div class="brd-flag">
            <button type="button" class="frame-menu-button brd-menu-btn" aria-expanded="false" aria-controls="frame-phone-menu" aria-label="Menu" data-frame-menu-button>
                @template.layout.icon(name = "menu")
            </button>
            <a class="frame-bar__name b3c-brand brd-brand" href="/home" title="${scope}">
                <span class="brd-brand__district">${districtName}</span>
                @if (schoolName != null && !schoolName.isBlank())
                    <span class="brd-brand__sep" aria-hidden="true"></span>
                    <span class="brd-brand__school">${schoolName}</span>
                @endif
            </a>
        </div>

        <div class="b3c-quick brd-quick" role="search">
            <label class="visually-hidden b3c-sr-only" for="b3c-quick-jump">Jump to a student, class or screen</label>
            @template.layout.icon(name = "search", extraClass = "b3c-quick-icon")
            <input id="b3c-quick-jump" class="b3c-quick-input brd-quick__input" type="search" data-quick-jump
                   placeholder="Jump to a student, class or screen" autocomplete="off"
                   aria-keyshortcuts="Control+K Meta+K /">
            <kbd class="b3c-kbd brd-quick__kbd" data-quick-jump-hint aria-hidden="true">Ctrl K</kbd>
            <button type="button" class="b3c-quick-close" data-quick-jump-close aria-label="Close Quick Jump">@template.layout.icon(name = "close")</button>
        </div>

        <div class="frame-suite b3c-tools brd-masthead__utils">
            <a class="frame-suite__item b3c-quick-open brd-quick-open" href="/students" data-quick-jump-open aria-label="Jump to a student, class or screen">@template.layout.icon(name = "search")</a>
            <span class="brd-redact-cell" title="Privacy Blur status">
                <span class="brd-redact-cell__off">REDACT: OFF</span>
                <span class="brd-redact-cell__on">REDACT: ON</span>
            </span>
            <details class="b3c-account brd-account" data-b3c-account>
                <summary class="frame-suite__item b3c-user brd-account__trigger">
                    <span class="b3c-blur-indicator" data-privacy-blur-badge hidden="${!privacyBlurred}" title="Privacy Blur is on">@template.layout.icon(name = "lock")</span>
                    <span class="b3c-user__name">${currentUser != null ? currentUser.displayName() : "Not signed in"}</span>
                    @template.layout.icon(name = "expand_more")
                </summary>
                @template.layout.skins.skin_account_panel(
                    activeShellId = "broadsheet",
                    privacyBlurred = privacyBlurred,
                    safePath = safePath,
                    allowUserOverride = allowUserOverride,
                    focusMode = focusMode,
                    currentUser = currentUser
                )
            </details>
        </div>
    </header>

    <nav class="brd-nav" aria-label="Modules" data-frame-menu="desktop" data-b3c-tabstrip>
        <div class="brd-track-a">
            <div class="brd-track-a__domains" role="tablist" aria-label="Functional areas">
                @for (int i = 0; i < navAreas.size(); i++)
                    !{var area = navAreas.get(i);
                      boolean isSelected = area.id().equals(activeAreaId);
                      var idxStr = (i + 1 < 10 ? "0" : "") + (i + 1);}
                    <button type="button"
                            class="brd-domain-tab${isSelected ? " is-active" : ""}"
                            role="tab"
                            id="brd-domain-tab-${area.id()}"
                            aria-selected="${isSelected ? "true" : "false"}"
                            aria-controls="brd-group-${area.id()}"
                            tabindex="${isSelected ? "0" : "-1"}"
                            data-brd-domain="${area.id()}">
                        <span class="brd-index b3c-num">${idxStr}</span>
                        <span class="brd-domain-tab__label">${area.label()}</span>
                    </button>
                @endfor
            </div>

            <div class="brd-track-a__utils">
                <details class="brd-sheet-menu brd-sheet-menu--pinned" data-brd-disclosure="pinned">
                    <summary class="brd-sheet-menu__trigger">
                        @template.layout.icon(name = "bookmark")
                        <span>Pinned</span>
                        @if (!favorites.isEmpty())
                            <span class="brd-sheet-menu__count b3c-num">${favorites.size()}</span>
                        @endif
                    </summary>
                    <div class="brd-sheet-panel brd-sheet-panel--narrow" role="region" aria-label="Pinned favorites">
                        <div class="brd-sheet-panel__head">
                            <span class="brd-sheet-panel__title">Pinned Screens</span>
                            @if (currentUser != null)
                                <form method="post" action="/ui/favorites/toggle" class="brd-pin-inline-form">
                                    @template.layout.csrf()
                                    <input type="hidden" name="href" value="${safePath}">
                                    <input type="hidden" name="label" value="${tabLabel}">
                                    <input type="hidden" name="area" value="${activeModule != null ? activeModule : "Home"}">
                                    <input type="hidden" name="next" value="${safePath}">
                                    <button type="submit" class="brd-pin-inline-btn${pinned ? " is-pinned" : ""}" aria-pressed="${pinned ? "true" : "false"}">
                                        @template.layout.icon(name = "push_pin")
                                        <span>${pinned ? "Unpin" : "Pin page"}</span>
                                    </button>
                                </form>
                            @endif
                        </div>
                        @if (favorites.isEmpty())
                            <p class="brd-sheet-panel__empty">Pin any screen to keep it in this ledger for one-click access.</p>
                        @else
                            <ul class="brd-sheet-list">
                                @for (var fav : favorites)
                                    <li class="brd-sheet-list__item">
                                        <a class="brd-sheet-list__link" href="${fav.href()}">
                                            <span class="brd-sheet-list__label">${fav.label()}</span>
                                            @if (fav.area() != null && !fav.area().isBlank())
                                                <span class="brd-sheet-list__meta">${fav.area()}</span>
                                            @endif
                                        </a>
                                        <form method="post" action="/ui/favorites/toggle" class="brd-sheet-list__unpin-form">
                                            @template.layout.csrf()
                                            <input type="hidden" name="href" value="${fav.href()}">
                                            <input type="hidden" name="label" value="${fav.label()}">
                                            <input type="hidden" name="area" value="${fav.area() != null ? fav.area() : ""}">
                                            <input type="hidden" name="next" value="${safePath}">
                                            <button type="submit" class="brd-sheet-list__unpin" aria-label="Remove ${fav.label()} from pinned" title="Unpin">@template.layout.icon(name = "close")</button>
                                        </form>
                                    </li>
                                @endfor
                            </ul>
                        @endif
                    </div>
                </details>

                <details class="brd-sheet-menu brd-sheet-menu--workspaces" data-brd-disclosure="workspaces">
                    <summary class="brd-sheet-menu__trigger">
                        @template.layout.icon(name = "apps")
                        <span>Workspaces</span>
                    </summary>
                    <div class="brd-sheet-panel brd-sheet-panel--narrow" role="region" aria-label="Workspaces">
                        <div class="brd-sheet-panel__head">
                            <span class="brd-sheet-panel__title">Workspaces</span>
                        </div>
                        <ul class="brd-sheet-list">
                            @for (var ws : nav.workspaces())
                                <li class="brd-sheet-list__item">
                                    <a class="brd-sheet-list__ws-link" href="${ws.href()}">
                                        @template.layout.icon(name = ws.icon())
                                        <span>${ws.label()}</span>
                                    </a>
                                </li>
                            @endfor
                        </ul>
                    </div>
                </details>

                <details class="brd-sheet-menu brd-index-sheet" data-brd-disclosure="index">
                    <summary class="brd-sheet-menu__trigger">
                        @template.layout.icon(name = "view_module")
                        <span>Index Sheet</span>
                    </summary>
                    <div class="brd-sheet-panel brd-sheet-panel--index" role="region" aria-label="Complete module index">
                        <div class="brd-sheet-panel__head">
                            <span class="brd-sheet-panel__title">Module Index Sheet</span>
                            <span class="brd-sheet-panel__scope">${scope}</span>
                        </div>
                        <div class="brd-index-grid">
                            @for (int i = 0; i < navAreas.size(); i++)
                                !{var area = navAreas.get(i);
                                  var idxStr = (i + 1 < 10 ? "0" : "") + (i + 1);
                                  var areaReports = area.reports();
                                  var areaCodes = area.codes();
                                  var areaSettings = area.settings();
                                  var areaUtilities = area.utilities();}
                                <section class="brd-index-col">
                                    <p class="brd-index-col__head">
                                        <span class="brd-index b3c-num">${idxStr}</span>
                                        <span>${area.label()}</span>
                                    </p>
                                    <ul class="brd-index-col__modules">
                                        @for (var mod : area.modules())
                                            <li class="brd-index-mod">
                                                <a class="brd-index-mod__link${mod.label().equals(activeModule) ? " is-active" : ""}" href="${mod.href()}">
                                                    <span>${mod.label()}</span>
                                                </a>
                                                @if (mod.features().size() > 1)
                                                    <ul class="brd-index-sub">
                                                        @for (var feat : mod.features())
                                                            @if (!feat.href().equals(mod.href()))
                                                                <li><a class="brd-index-sub__link" href="${feat.href()}">${feat.label()}</a></li>
                                                            @endif
                                                        @endfor
                                                    </ul>
                                                @endif
                                            </li>
                                        @endfor
                                    </ul>
                                    @if (!areaReports.isEmpty())
                                        <p class="brd-index-col__subhead">Reports</p>
                                        <ul class="brd-index-col__extras">
                                            @for (var rpt : areaReports)
                                                <li><a class="brd-index-sub__link" href="${rpt.href()}">${rpt.label()}</a></li>
                                            @endfor
                                        </ul>
                                    @endif
                                    @if (!areaCodes.isEmpty() || !areaSettings.isEmpty() || !areaUtilities.isEmpty())
                                        <p class="brd-index-col__subhead">Setup &amp; Tools</p>
                                        <ul class="brd-index-col__extras">
                                            @for (var item : areaCodes)
                                                <li><a class="brd-index-sub__link" href="${item.href()}">${item.label()}</a></li>
                                            @endfor
                                            @for (var item : areaSettings)
                                                <li><a class="brd-index-sub__link" href="${item.href()}">${item.label()}</a></li>
                                            @endfor
                                            @for (var item : areaUtilities)
                                                <li><a class="brd-index-sub__link" href="${item.href()}">${item.label()}</a></li>
                                            @endfor
                                        </ul>
                                    @endif
                                </section>
                            @endfor
                        </div>
                    </div>
                </details>
            </div>
        </div>

        <div class="brd-track-b">
            @for (var area : navAreas)
                !{boolean isSelected = area.id().equals(activeAreaId);}
                <div class="brd-subnav__group"
                     id="brd-group-${area.id()}"
                     role="tabpanel"
                     aria-labelledby="brd-domain-tab-${area.id()}"
                     data-brd-group="${area.id()}"
                     hidden="${!isSelected}">
                    <span class="brd-subnav__area-tag">${area.label()}</span>
                    <ul class="brd-subnav__list">
                        @for (var mod : area.modules())
                            @template.layout.module_item(module = mod.label(), activeModule = activeModule, currentPath = currentPath)
                        @endfor
                    </ul>
                </div>
            @endfor
        </div>
    </nav>
@endif

<div class="frame-body brd-wrap">
    <main id="main-content" class="b3c-main brd-main" tabindex="-1">
        <div class="brd-print-header" aria-hidden="true">
            <strong>${districtName}</strong>
            @if (schoolName != null && !schoolName.isBlank()) · <span>${schoolName}</span>@endif
            <span> — ${tabLabel}</span>
        </div>

        <div class="frame-page-header brd-page-head">
            <div class="frame-page-header__text brd-head-primary">
                <div class="frame-page-header__line">
                    <nav class="frame-breadcrumb brd-breadcrumb" aria-label="Breadcrumb">
                        <ol>
                            <li><span id="header-back" class="app-contents">${schoolName != null && !schoolName.isBlank() ? schoolName : districtName}</span></li>
                            @if (!activeAreaIndexLabel.isEmpty())
                                <li><span class="brd-crumb-index b3c-num">${activeAreaIndexLabel}</span></li>
                            @endif
                            @if (moduleCrumb)
                                <li>@if (linkModuleCrumb && moduleHref != null)<a href="${moduleHref}" class="app-header-back">${activeModule}</a>@else${activeModule}@endif</li>
                            @elseif (activeModule != null && !activeModule.isBlank())
                                <li><span>${activeModule}</span></li>
                            @endif
                        </ol>
                    </nav>
                </div>
                @if (heading != null)
                    <h1 class="app-header-title brd-title">${heading}</h1>
                @endif
            </div>
            <div class="b3c-head__actions brd-head-meta">
                <section class="app-header-actions b3c-stepper brd-stepper" aria-label="Working list">${stepper}</section>
                @if (headerActions != null || (currentUser != null && !focusMode))
                    <div class="b3c-actions-row brd-actions-row">
                        @if (headerActions != null)${headerActions}@endif
                        @if (currentUser != null && !focusMode)
                            <form method="post" action="/ui/favorites/toggle" class="brd-pin-form">
                                @template.layout.csrf()
                                <input type="hidden" name="href" value="${safePath}">
                                <input type="hidden" name="label" value="${tabLabel}">
                                <input type="hidden" name="area" value="${activeModule != null ? activeModule : "Home"}">
                                <input type="hidden" name="next" value="${safePath}">
                                <button type="submit" class="brd-pin-btn${pinned ? " is-pinned" : ""}"
                                        aria-pressed="${pinned ? "true" : "false"}"
                                        aria-label="${pinned ? "Unpin favorite" : "Pin favorite"}"
                                        title="${pinned ? "Remove from Pinned" : "Pin to Pinned Screens"}">
                                    @template.layout.icon(name = "push_pin")
                                    <span>${pinned ? "Pinned" : "Pin"}</span>
                                </button>
                            </form>
                        @endif
                    </div>
                @endif
            </div>
        </div>

        @if (recordHeader != null)${recordHeader}@endif
        @if (pivots != null)
            <nav class="app-pivots app-pivots--small b3c-pivots brd-pivots" aria-label="Sections of this page" data-b3c-tree>${pivots}</nav>
        @endif

        <div id="page-content" class="b3c-body brd-body">
            @if (pivots == null)<aside class="b3c-tree" aria-label="Record sections" data-b3c-tree>@if (tree != null)${tree}@endif</aside>@endif
            <div class="b3c-sheet">${main}</div>
            <aside class="b3c-actions" aria-label="Actions" data-b3c-actions>@if (rail != null)${rail}@endif</aside>
        </div>
    </main>
</div>

@if (!focusMode)
    <nav id="frame-phone-menu" class="frame-phone-menu brd-phone-menu" aria-label="Modules on a phone" data-frame-menu="phone" hidden>
        @if (!favorites.isEmpty())
            <div class="brd-phone-section">
                <p class="b3c-nav-group__label brd-phone-heading">Pinned</p>
                <ul class="frame-group">
                    @for (var fav : favorites)
                        <li><a class="frame-menu-item" href="${fav.href()}">${fav.label()}</a></li>
                    @endfor
                </ul>
            </div>
        @endif
        @for (int i = 0; i < navAreas.size(); i++)
            !{var area = navAreas.get(i);
              var idxStr = (i + 1 < 10 ? "0" : "") + (i + 1);}
            <div class="brd-phone-section">
                <p class="b3c-nav-group__label brd-phone-heading"><span class="brd-index b3c-num">${idxStr}</span> ${area.label()}</p>
                <ul class="frame-group">
                    @for (var mod : area.modules())
                        @template.layout.module_item(module = mod.label(), activeModule = activeModule, currentPath = currentPath)
                    @endfor
                </ul>
            </div>
        @endfor
        <ul class="frame-phone-menu__account brd-phone-account">
            @if (currentUser != null)
                <li class="brd-phone-user"><strong>${currentUser.displayName()}</strong></li>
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
