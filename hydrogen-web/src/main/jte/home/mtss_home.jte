@import java.time.ZoneId
@import org.hydrogen.domain.mtss.MtssHomeService.MtssHomeView
@param String districtName
@param String schoolName = "My schools"
@param boolean privacyBlurred = false
@param String greeting = "Welcome"
@param String notice = ""
@param ZoneId timeZone = ZoneId.of("America/Detroit")
@param MtssHomeView mtssHome
@param boolean canManageSync = false
!{String shellSchoolName = schoolName != null && !schoolName.isBlank() ? schoolName : "My schools";}
<%-- MTSS Command Home: replaces daily attendance Home when the district runs in Hydrogen MTSS Standalone edition.
     Shows aggregate counts, intervention group names, and links only — never student names — because Home can be
     visible on a shared or classroom screen. --%>
@template.layout.b3c_shell(
    pageTitle = "MTSS Command Home",
    districtName = districtName,
    schoolName = shellSchoolName,
    privacyBlurred = privacyBlurred,
    currentPath = "/home",
    activeModule = "Home",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${mtssHome.activePlansCount()}</b> active plans</span>`,
    extraCss = "/css/mtss_edition.css",
    main = @`
        <div class="mtss-home">
            <h1 class="b3c-sr-only">MTSS Command Home</h1>

            @if (notice != null && !notice.isBlank())
                <p class="mtss-notice" role="status">
                    @template.layout.icon(name = "check")
                    <span>${notice}</span>
                </p>
            @endif

            <section class="mtss-command-bar" aria-label="MTSS quick search and actions">
                <div class="mtss-command-bar__intro">
                    <p class="mtss-command-bar__kicker">Hydrogen MTSS · ${shellSchoolName}</p>
                    <h2 class="mtss-command-bar__title">${greeting}</h2>
                </div>
                <div class="mtss-command-bar__controls">
                    <form method="get" action="/students" class="mtss-search-form" role="search">
                        <label class="b3c-sr-only" for="mtss-student-search">Search students by name or ID</label>
                        <div class="mtss-search-form__field">
                            @template.layout.icon(name = "search", extraClass = "mtss-search-form__icon")
                            <input id="mtss-student-search" class="mtss-search-form__input" type="search" name="q"
                                   placeholder="Find a student by name or ID" autocomplete="off">
                        </div>
                        <button type="submit" class="app-button app-button--main">Search students</button>
                    </form>
                    <div class="mtss-command-bar__actions">
                        <a class="app-button app-button--standard" href="/counseling/mtss/groups">
                            @template.layout.icon(name = "groups")
                            <span>Log group session</span>
                        </a>
                        <a class="app-button app-button--standard" href="/counseling/mtss">
                            @template.layout.icon(name = "add")
                            <span>Manage plans</span>
                        </a>
                    </div>
                </div>
            </section>

            <section class="mtss-kpi-section" aria-label="MTSS overview metrics">
                <div class="mtss-kpi-grid">
                    <article class="mtss-kpi-tile mtss-kpi-tile--blue">
                        <div class="mtss-kpi-tile__top">
                            <span class="mtss-kpi-tile__kicker">
                                @template.layout.icon(name = "assignment", extraClass = "mtss-kpi-tile__icon")
                                <span>Interventions</span>
                            </span>
                            <span class="mtss-kpi-tile__tag b3c-num">${mtssHome.iripCount()} IRIP</span>
                        </div>
                        <a class="mtss-kpi-tile__body" href="/counseling/mtss">
                            <h2 class="mtss-kpi-tile__title">Active Tier 2 / 3 plans</h2>
                            <p class="mtss-kpi-tile__value b3c-num">${mtssHome.activePlansCount()}</p>
                            <p class="mtss-kpi-tile__detail b3c-num">${mtssHome.tier2Count()} Tier 2 · ${mtssHome.tier3Count()} Tier 3</p>
                        </a>
                        <div class="mtss-kpi-tile__foot">
                            <a class="mtss-kpi-tile__link" href="/counseling/mtss">
                                <span>Open plans</span>
                                @template.layout.icon(name = "chevron_right")
                            </a>
                        </div>
                    </article>

                    <article class="mtss-kpi-tile mtss-kpi-tile--orange">
                        <div class="mtss-kpi-tile__top">
                            <span class="mtss-kpi-tile__kicker">
                                @template.layout.icon(name = "warning", extraClass = "mtss-kpi-tile__icon")
                                <span>Early warning</span>
                            </span>
                            <span class="mtss-kpi-tile__tag b3c-num">${mtssHome.highRiskEwsCount()} high risk</span>
                        </div>
                        <a class="mtss-kpi-tile__body" href="/counseling/ews">
                            <h2 class="mtss-kpi-tile__title">Early warning risk</h2>
                            <p class="mtss-kpi-tile__value b3c-num">${mtssHome.ewsAtRiskTotal()}</p>
                            <p class="mtss-kpi-tile__detail b3c-num">${mtssHome.highRiskEwsCount()} high risk · ${mtssHome.watchEwsCount()} watch</p>
                        </a>
                        <div class="mtss-kpi-tile__foot">
                            <a class="mtss-kpi-tile__link" href="/counseling/ews">
                                <span>Open early warning</span>
                                @template.layout.icon(name = "chevron_right")
                            </a>
                        </div>
                    </article>

                    <article class="mtss-kpi-tile mtss-kpi-tile--purple">
                        <div class="mtss-kpi-tile__top">
                            <span class="mtss-kpi-tile__kicker">
                                @template.layout.icon(name = "insights", extraClass = "mtss-kpi-tile__icon")
                                <span>Progress monitoring</span>
                            </span>
                            <span class="mtss-kpi-tile__tag">${mtssHome.dueProbesCount() > 0 ? "Due now" : "On cadence"}</span>
                        </div>
                        <a class="mtss-kpi-tile__body" href="/counseling/mtss">
                            <h2 class="mtss-kpi-tile__title">Due probes &amp; reviews</h2>
                            <p class="mtss-kpi-tile__value b3c-num">${mtssHome.dueProbesCount()}</p>
                            <p class="mtss-kpi-tile__detail">${mtssHome.dueProbesCount() == 0 ? "All active plans are on cadence" : "Plans ready for a progress probe"}</p>
                        </a>
                        <div class="mtss-kpi-tile__foot">
                            <a class="mtss-kpi-tile__link" href="/counseling/mtss">
                                <span>Log probes</span>
                                @template.layout.icon(name = "chevron_right")
                            </a>
                        </div>
                    </article>

                    <article class="mtss-kpi-tile mtss-kpi-tile--green">
                        <div class="mtss-kpi-tile__top">
                            <span class="mtss-kpi-tile__kicker">
                                @template.layout.icon(name = "fact_check", extraClass = "mtss-kpi-tile__icon")
                                <span>Team triage</span>
                            </span>
                            <span class="mtss-kpi-tile__tag">${mtssHome.openReferralsCount() > 0 ? "Needs review" : "All clear"}</span>
                        </div>
                        <a class="mtss-kpi-tile__body" href="/counseling/referrals">
                            <h2 class="mtss-kpi-tile__title">Open support referrals</h2>
                            <p class="mtss-kpi-tile__value b3c-num">${mtssHome.openReferralsCount()}</p>
                            <p class="mtss-kpi-tile__detail">${mtssHome.openReferralsCount() == 0 ? "No referrals waiting right now" : "Submitted or under team review"}</p>
                        </a>
                        <div class="mtss-kpi-tile__foot">
                            <a class="mtss-kpi-tile__link" href="/counseling/referrals">
                                <span>Review referrals</span>
                                @template.layout.icon(name = "chevron_right")
                            </a>
                        </div>
                    </article>
                </div>
            </section>

            <div class="mtss-home-columns">
                <section class="b3c-box b3c-box--flush" aria-labelledby="mtss-attention-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="mtss-attention-title">Needs attention</h2>
                        <span class="b3c-box__meta b3c-num">${mtssHome.attentionItems().size()} ${mtssHome.attentionItems().size() == 1 ? "item" : "items"}</span>
                    </div>
                    @if (mtssHome.attentionItems().isEmpty())
                        <p class="b3c-box__empty">You're all caught up. Overdue progress probes, low-fidelity plans, high-risk EWS flags, and open referrals will show up right here.</p>
                    @else
                        <ul class="mtss-attention-list">
                            @for (var item : mtssHome.attentionItems())
                                <li class="mtss-attention-item mtss-attention-item--${item.tone()}">
                                    <div class="mtss-attention-item__text">
                                        <span class="mtss-attention-item__kind mtss-attention-item__kind--${item.tone()}">${item.kind()}</span>
                                        <strong class="mtss-attention-item__headline">${item.headline()}</strong>
                                        <span class="mtss-attention-item__meta">${item.meta()}</span>
                                    </div>
                                    <a class="app-button app-button--standard mtss-attention-item__open" href="${item.href()}">Open</a>
                                </li>
                            @endfor
                        </ul>
                    @endif
                </section>

                <section class="b3c-box b3c-box--flush" aria-labelledby="mtss-groups-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="mtss-groups-title">My intervention groups</h2>
                        <a class="mtss-box-link" href="/counseling/mtss/groups">All groups</a>
                    </div>
                    @if (mtssHome.myGroups().isEmpty())
                        <div class="mtss-groups-empty">
                            <p class="b3c-box__empty">We haven't linked any small-group interventions for this scope yet. Create a Tier 2 or Tier 3 group to log session fidelity and progress probes in one step.</p>
                            <div class="mtss-groups-empty__actions">
                                <a class="app-button app-button--main" href="/counseling/mtss/groups">
                                    @template.layout.icon(name = "add")
                                    <span>Create an intervention group</span>
                                </a>
                            </div>
                        </div>
                    @else
                        <ul class="mtss-groups-list">
                            @for (var group : mtssHome.myGroups())
                                <li class="mtss-group-card">
                                    <div class="mtss-group-card__main">
                                        <div class="mtss-group-card__badges">
                                            <span class="mtss-tier-badge mtss-tier-badge--${"tier_3".equalsIgnoreCase(group.tier()) ? "t3" : "t2"}">${group.tierLabel()}</span>
                                            <span class="mtss-domain-badge">${group.domainLabel()}</span>
                                        </div>
                                        <h3 class="mtss-group-card__name">${group.groupName()}</h3>
                                        <p class="mtss-group-card__meta">
                                            <span class="b3c-num">${group.memberCount()} ${group.memberCount() == 1 ? "student" : "students"}</span>
                                            · <span class="b3c-num">${group.plannedMinutes()} min</span>
                                            @if (group.scheduleLabel() != null && !group.scheduleLabel().isBlank()) · ${group.scheduleLabel()}@endif
                                            @if (group.roomLabel() != null && !group.roomLabel().isBlank()) · ${group.roomLabel()}@endif
                                        </p>
                                    </div>
                                    <a class="app-button app-button--main mtss-group-card__cta" href="${group.href()}">
                                        @template.layout.icon(name = "play_arrow")
                                        <span>Log session</span>
                                    </a>
                                </li>
                            @endfor
                        </ul>
                    @endif
                </section>
            </div>

            <section class="mtss-sync-pulse" aria-label="Host SIS sync status">
                <div class="mtss-sync-pulse__main">
                    @template.layout.icon(name = "sync", extraClass = "mtss-sync-pulse__icon")
                    <div class="mtss-sync-pulse__text">
                        <strong class="mtss-sync-pulse__title">${mtssHome.hostSisLabel()}</strong>
                        <span class="mtss-sync-pulse__meta">
                            <span class="b3c-num">${mtssHome.activeStudentsCount()} active ${mtssHome.activeStudentsCount() == 1 ? "student" : "students"}</span>
                            @if (mtssHome.lastSync() != null)
                                · Last sync: ${mtssHome.lastSync().sourceKindLabel()} (<span class="b3c-num">${mtssHome.lastSync().rowsUpserted()}</span> records updated · ${mtssHome.lastSync().formattedFinishedAt(timeZone)})
                            @else
                                · We haven't recorded an inbound data sync yet.
                            @endif
                        </span>
                    </div>
                </div>
                @if (canManageSync)
                    <a class="app-button app-button--standard mtss-sync-pulse__action" href="/district/mtss-sync">
                        @template.layout.icon(name = "sync")
                        <span>Open Data Sync Hub</span>
                    </a>
                @endif
            </section>
        </div>
    `
)
