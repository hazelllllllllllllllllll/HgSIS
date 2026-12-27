@import java.time.ZoneId
@import java.time.format.DateTimeFormatter
@import org.hydrogen.domain.home.ModularHomeService.ModularHomeView
@param String districtName
@param String schoolName = "My schools"
@param boolean privacyBlurred = false
@param String greeting = "Welcome"
@param String notice = ""
@param ZoneId timeZone = ZoneId.of("America/Detroit")
@param ModularHomeView modularHome
@param boolean canManageSettings = false
!{String shellSchoolName = schoolName != null && !schoolName.isBlank() ? schoolName : "My schools";}
!{int quickActionLimit = Math.min(3, modularHome.quickActions().size());}
!{boolean noModules = modularHome.activeModuleLabels().isEmpty();}
!{var syncPulse = modularHome.syncPulse();}
<%-- Adaptive Modular Home for Crossover Mode districts (Core SIS is off and one or more modules run beside a host SIS).
     Prints aggregate counts, module names and links only, never a student's name, because Home can be on a shared or
     classroom screen. Every card, action and row arrives already limited to the modules the district turned on. --%>
@template.layout.b3c_shell(
    pageTitle = "Home",
    districtName = districtName,
    schoolName = shellSchoolName,
    privacyBlurred = privacyBlurred,
    currentPath = "/home",
    activeModule = "Home",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${modularHome.activeModuleLabels().size()}</b> active ${modularHome.activeModuleLabels().size() == 1 ? "module" : "modules"}</span>`,
    extraCss = "/css/modular_home.css",
    main = @`
        <div class="mh-home">
            <h1 class="b3c-sr-only">Home</h1>

            @if (notice != null && !notice.isBlank())
                <p class="mh-notice" role="status">
                    @template.layout.icon(name = "check")
                    <span>${notice}</span>
                </p>
            @endif

            <section class="mh-command-bar" aria-label="Home overview and quick actions">
                <div class="mh-command-bar__intro">
                    <p class="mh-command-bar__kicker">${modularHome.bundleLabel()} · ${shellSchoolName}</p>
                    <h2 class="mh-command-bar__title">${greeting}</h2>
                    @if (!noModules)
                        <ul class="mh-chips" aria-label="Active modules">
                            @for (String moduleLabel : modularHome.activeModuleLabels())
                                <li class="mh-chip">${moduleLabel}</li>
                            @endfor
                        </ul>
                    @endif
                </div>
                @if (modularHome.showStudentSearch() || quickActionLimit > 0)
                    <div class="mh-command-bar__controls">
                        @if (modularHome.showStudentSearch())
                            <form method="get" action="/students" class="mh-search-form" role="search">
                                <label class="b3c-sr-only" for="mh-student-search">Search students by name or ID</label>
                                <div class="mh-search-form__field">
                                    @template.layout.icon(name = "search", extraClass = "mh-search-form__icon")
                                    <input id="mh-student-search" class="mh-search-form__input" type="search" name="q"
                                           placeholder="Find a student by name or ID" autocomplete="off">
                                </div>
                                <button type="submit" class="app-button app-button--main">Search students</button>
                            </form>
                        @endif
                        @if (quickActionLimit > 0)
                            <div class="mh-command-bar__actions">
                                @for (int qa = 0; qa < quickActionLimit; qa++)
                                    !{var action = modularHome.quickActions().get(qa);}
                                    <a class="app-button ${action.primary() ? "app-button--main" : "app-button--standard"}" href="${action.href()}">
                                        @if (action.icon() != null && !action.icon().isBlank())
                                            @template.layout.icon(name = action.icon())
                                        @endif
                                        <span>${action.label()}</span>
                                    </a>
                                @endfor
                            </div>
                        @endif
                    </div>
                @endif
            </section>

            @if (noModules)
                <section class="mh-empty" aria-labelledby="mh-empty-title">
                    <h2 class="mh-empty__title" id="mh-empty-title">No active modules configured</h2>
                    <p class="mh-empty__text">Your district has not turned on any modules yet. Once one is active, its live numbers and next steps show up here.</p>
                    @if (canManageSettings)
                        <a class="app-button app-button--main" href="/district/settings">
                            @template.layout.icon(name = "settings")
                            <span>Open District Settings</span>
                        </a>
                    @else
                        <p class="mh-empty__text">Ask a district administrator to turn modules on in District Settings.</p>
                    @endif
                </section>
            @endif

            @if (!modularHome.kpiCards().isEmpty())
                <section class="mh-section" aria-label="Module overview metrics">
                    <div class="mh-grid">
                        @for (var card : modularHome.kpiCards())
                            !{String cardTone = card.tone() == null ? "blue" : switch (card.tone()) {
                                case "orange", "green", "purple", "indigo", "red" -> card.tone();
                                default -> "blue";
                            };}
                            <article class="mh-tile mh-tile--${cardTone}">
                                <div class="mh-tile__top">
                                    <span class="mh-tile__kicker">
                                        @if (card.icon() != null && !card.icon().isBlank())
                                            @template.layout.icon(name = card.icon(), extraClass = "mh-tile__icon")
                                        @endif
                                        <span>${card.kicker()}</span>
                                    </span>
                                    @if (card.tag() != null && !card.tag().isBlank())
                                        <span class="mh-tile__tag b3c-num">${card.tag()}</span>
                                    @endif
                                </div>
                                <a class="mh-tile__body" href="${card.href()}">
                                    <h2 class="mh-tile__title">${card.title()}</h2>
                                    <p class="mh-tile__value b3c-num">${card.value()}</p>
                                    @if (card.detail() != null && !card.detail().isBlank())
                                        <p class="mh-tile__detail b3c-num">${card.detail()}</p>
                                    @endif
                                </a>
                                <div class="mh-tile__foot">
                                    <a class="mh-tile__link" href="${card.href()}">
                                        <span>${card.linkLabel() == null || card.linkLabel().isBlank() ? "Open" : card.linkLabel()}</span>
                                        @template.layout.icon(name = "chevron_right")
                                    </a>
                                </div>
                            </article>
                        @endfor
                    </div>
                </section>
            @endif

            @if (!modularHome.actionItems().isEmpty())
                <section class="mh-queue b3c-box b3c-box--flush" aria-labelledby="mh-queue-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="mh-queue-title">Needs your attention</h2>
                        <span class="b3c-box__meta b3c-num">${modularHome.actionItems().size()} ${modularHome.actionItems().size() == 1 ? "item" : "items"}</span>
                    </div>
                    <ul class="mh-queue__list">
                        @for (var item : modularHome.actionItems())
                            !{String sev = item.severity() == null ? "" : item.severity().toLowerCase();}
                            !{String sevKey = sev.contains("crit") || sev.contains("alert") || sev.contains("urgent") || sev.contains("high") ? "alert" : (sev.contains("warn") || sev.contains("medium") ? "warn" : "info");}
                            <li class="mh-queue-item">
                                <span class="mh-queue-item__kind mh-queue-item__kind--${sevKey}">${item.severity()}</span>
                                <div class="mh-queue-item__text">
                                    <strong class="mh-queue-item__title">${item.title()}</strong>
                                    @if (item.detail() != null && !item.detail().isBlank())
                                        <span class="mh-queue-item__detail">${item.detail()}</span>
                                    @endif
                                </div>
                                <a class="app-button app-button--standard mh-queue-item__open" href="${item.href()}">${item.actionLabel() == null || item.actionLabel().isBlank() ? "Open" : item.actionLabel()}</a>
                            </li>
                        @endfor
                    </ul>
                </section>
            @endif

            @if (syncPulse != null)
                <section class="mh-sync" aria-label="Host SIS sync">
                    <div class="mh-sync__main">
                        @template.layout.icon(name = "sync", extraClass = "mh-sync__icon")
                        <div class="mh-sync__text">
                            <strong class="mh-sync__title"><span class="b3c-num">${syncPulse.activeStudentsCount()}</span> active ${syncPulse.activeStudentsCount() == 1 ? "student" : "students"} synced from ${syncPulse.hostSisLabel()}</strong>
                            <span class="mh-sync__meta">
                                @if (syncPulse.lastSyncStatus() == null || syncPulse.lastSyncStatus().isBlank())
                                    No sync has run yet
                                @else
                                    Last sync: ${syncPulse.lastSyncStatus()}@if (syncPulse.lastSyncAt() != null) · <span class="b3c-num">${DateTimeFormatter.ofPattern("MMM d, h:mm a").format(syncPulse.lastSyncAt().atZone(timeZone))}</span>@endif
                                @endif
                            </span>
                        </div>
                    </div>
                    @if (syncPulse.canManageSync())
                        <a class="app-button app-button--standard mh-sync__action" href="/district/mtss-sync">Manage sync</a>
                    @endif
                </section>
            @endif
        </div>
    `
)
