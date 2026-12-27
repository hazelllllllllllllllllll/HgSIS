@import java.util.List
@import org.hydrogen.domain.comms.CommsModels.CommsGroupView
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<CommsGroupView> groups
@param List<SchoolOption> schools
@param Long selectedSchoolId = null
@param boolean canManageGroups = false
@param String noticeText = null
@param String error = null

@template.layout.b3c_shell(
    pageTitle = "Custom Groups",
    heading = "Custom Communication Groups",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Communications Hub",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${groups.size()}</b> active groups · Athletics, Clubs, Bus Routes, PTO &amp; Staff Teams</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/comms">
            @template.layout.icon(name = "arrow_back")
            <span>Back to Feed</span>
        </a>
        <a class="app-button app-button--main" href="/comms/new">
            @template.layout.icon(name = "add")
            <span>New Post</span>
        </a>
    `,
    pivots = @`
        @template.layout.pivot(label = "Feed", href = "/comms")
        @template.layout.pivot(label = "Custom Groups", href = "/comms/groups", current = true)
        @template.layout.pivot(label = "Reachability Radar", href = "/comms/reachability")
    `,
    extraCss = "/css/comms-hub.css",
    main = @`
        <div class="cm-page">
            @if (noticeText != null && !noticeText.isBlank())
                <div class="cm-banner cm-banner--ok" role="status">
                    @template.layout.icon(name = "check_circle")
                    <span>${noticeText}</span>
                </div>
            @endif

            @if (error != null && !error.isBlank())
                <div class="cm-banner cm-banner--error" role="alert">
                    @template.layout.icon(name = "warning")
                    <span>${error}</span>
                </div>
            @endif

            <form class="b3c-filter" method="get" action="/comms/groups" role="search" aria-label="Filter groups by school">
                <div class="cm-field">
                    <label class="cm-field__label" for="cm-group-filter-school">School</label>
                    <select class="cm-select" id="cm-group-filter-school" name="schoolId">
                        <option value="">All Schools</option>
                        @for (var sc : schools)
                            <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                        @endfor
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
                <a class="app-button app-button--standard" href="/comms/groups">Reset</a>
            </form>

            @if (canManageGroups)
                <section class="b3c-box" aria-labelledby="cm-create-group-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="cm-create-group-title">Create Custom Group</h2>
                        <span class="b3c-box__meta">Coaches and advisors can message only their assigned groups</span>
                    </div>
                    <form method="post" action="/comms/groups" class="cm-form">
                        @template.layout.csrf()
                        <div class="cm-form-grid">
                            <div class="cm-field">
                                <label class="cm-field__label" for="cm-grp-name">Group Name</label>
                                <input class="cm-input" id="cm-grp-name" type="text" name="name" required maxlength="120" placeholder="e.g. Varsity Soccer, Bus Route 14, Band Boosters">
                            </div>
                            <div class="cm-field">
                                <label class="cm-field__label" for="cm-grp-type">Group Type</label>
                                <select class="cm-select" id="cm-grp-type" name="groupType">
                                    <option value="club">Club &amp; Activity</option>
                                    <option value="athletics">Athletics</option>
                                    <option value="bus">Bus Route</option>
                                    <option value="pto">PTO / Booster</option>
                                    <option value="staff">Staff Team</option>
                                    <option value="custom">Custom Group</option>
                                </select>
                            </div>
                            <div class="cm-field">
                                <label class="cm-field__label" for="cm-grp-school">School Scope</label>
                                <select class="cm-select" id="cm-grp-school" name="schoolId">
                                    <option value="">District-wide</option>
                                    @for (var sc : schools)
                                        <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                                    @endfor
                                </select>
                            </div>
                        </div>
                        <div class="cm-field">
                            <label class="cm-field__label" for="cm-grp-desc">Description (optional)</label>
                            <input class="cm-input" id="cm-grp-desc" type="text" name="description" maxlength="500" placeholder="Who belongs to this group and what updates are shared">
                        </div>
                        <div class="cm-actions">
                            <label class="cm-check">
                                <input type="checkbox" name="allowFamilyReplies" value="true">
                                <span>Allow family replies to route to group moderators</span>
                            </label>
                            <button type="submit" class="app-button app-button--main">
                                @template.layout.icon(name = "group_add")
                                <span>Create Group</span>
                            </button>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box" aria-labelledby="cm-group-dir-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cm-group-dir-title">Active Groups</h2>
                    <span class="b3c-box__meta">${schoolName}</span>
                </div>

                @if (groups.isEmpty())
                    <p class="b3c-box__empty">No active communication groups found for this school scope.</p>
                @else
                    <div class="cm-group-grid">
                        @for (var g : groups)
                            <article class="cm-group-card">
                                <div class="cm-badges">
                                    <span class="cm-badge cm-badge--announcement">${g.groupTypeLabel()}</span>
                                    <span class="cm-badge">${g.schoolName() != null ? g.schoolName() : "District-wide"}</span>
                                </div>
                                <h3 class="cm-group-card__title">
                                    <a href="/comms/groups/${g.id()}">${g.name()}</a>
                                </h3>
                                @if (g.description() != null && !g.description().isBlank())
                                    <p class="cm-hint">${g.description()}</p>
                                @else
                                    <p class="cm-hint">Custom communication group roster.</p>
                                @endif
                                <div class="cm-post-card__meta b3c-num">
                                    <span><strong>${g.memberCount()}</strong> members</span>
                                    <span><strong>${g.moderatorCount()}</strong> moderators</span>
                                </div>
                                <div class="cm-group-card__foot">
                                    <a class="app-button app-button--standard" href="/comms/groups/${g.id()}">Manage Roster</a>
                                    <a class="app-button app-button--main" href="/comms/new?groupId=${g.id()}">Post to Group</a>
                                </div>
                            </article>
                        @endfor
                    </div>
                @endif
            </section>
        </div>
    `
)
