@import java.util.List
@import org.hydrogen.domain.comms.CommsModels.CommsGroupDetail
@import org.hydrogen.domain.comms.CommsModels.CommsGroupMemberView
@import org.hydrogen.domain.comms.CommsModels.CommsGroupView
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.web.comms.CommsHubController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param CommsGroupDetail detail
@param CommsGroupView group
@param List<CommsGroupMemberView> members
@param List<SchoolOption> schools
@param boolean canEditGroup = false
@param String noticeText = null
@param String error = null

@template.layout.b3c_shell(
    pageTitle = "Group Roster",
    heading = group.name(),
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Communications Hub",
    stepper = @`<span class="b3c-list-meta">${group.groupTypeLabel()} · <b class="b3c-num">${members.size()}</b> members · <b class="b3c-num">${group.moderatorCount()}</b> moderators</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/comms/groups">
            @template.layout.icon(name = "arrow_back")
            <span>All Groups</span>
        </a>
        <a class="app-button app-button--main" href="/comms/new?groupId=${group.id()}">
            @template.layout.icon(name = "send")
            <span>Post to Group</span>
        </a>
        @if (canEditGroup)
            <form method="post" action="/comms/groups/${group.id()}/archive" class="cm-inline-form">
                @template.layout.csrf()
                <button type="submit" class="app-button app-button--standard cm-btn-danger">
                    @template.layout.icon(name = "delete")
                    <span>Archive Group</span>
                </button>
            </form>
        @endif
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

            <section class="b3c-box" aria-labelledby="cm-group-overview-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cm-group-overview-title">Group Settings</h2>
                    <div class="cm-badges">
                        <span class="cm-badge cm-badge--announcement">${group.groupTypeLabel()}</span>
                        <span class="cm-badge">${group.schoolName() != null ? group.schoolName() : "District-wide"}</span>
                    </div>
                </div>
                <dl class="cm-meta-grid">
                    <div>
                        <dt>Slug</dt>
                        <dd class="b3c-num">${group.slug()}</dd>
                    </div>
                    <div>
                        <dt>Family Replies</dt>
                        <dd>${group.allowFamilyReplies() ? "Enabled for moderators" : "Announcements only"}</dd>
                    </div>
                    <div>
                        <dt>Total Members</dt>
                        <dd class="b3c-num">${members.size()}</dd>
                    </div>
                    <div>
                        <dt>Created</dt>
                        <dd class="b3c-num">${CommsHubController.formatShortInstant(group.createdAt())}</dd>
                    </div>
                </dl>
                @if (group.description() != null && !group.description().isBlank())
                    <p class="cm-post-card__excerpt">${group.description()}</p>
                @endif
            </section>

            @if (canEditGroup)
                <section class="b3c-box" aria-labelledby="cm-add-grade-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="cm-add-grade-title">Bulk Add Students by Grade</h2>
                        <span class="b3c-box__meta">Adds active students; their non-restricted guardians inherit group posts automatically</span>
                    </div>
                    <form method="post" action="/comms/groups/${group.id()}/members/grade" class="cm-form">
                        @template.layout.csrf()
                        <div class="cm-form-grid">
                            <div class="cm-field">
                                <label class="cm-field__label" for="cm-bulk-school">School</label>
                                <select class="cm-select" id="cm-bulk-school" name="schoolId">
                                    <option value="">${group.schoolName() != null ? group.schoolName() + " (Group default)" : "All active schools"}</option>
                                    @for (var sc : schools)
                                        <option value="${sc.id()}" selected="${group.schoolId() != null && group.schoolId().longValue() == sc.id()}">${sc.name()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="cm-field">
                                <label class="cm-field__label" for="cm-bulk-grade">Grade Level</label>
                                <input class="cm-input" id="cm-bulk-grade" type="text" name="gradeLevel" required maxlength="16" placeholder="e.g. K, 5, 8, 11">
                            </div>
                            <div class="cm-actions">
                                <button type="submit" class="app-button app-button--main">
                                    @template.layout.icon(name = "person_add")
                                    <span>Add Grade to Group</span>
                                </button>
                            </div>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="cm-members-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cm-members-title">Group Roster</h2>
                    <span class="b3c-box__meta">${members.size()} members</span>
                </div>
                @if (members.isEmpty())
                    <p class="b3c-box__empty">No members in this group yet. Add students by grade above to populate the roster.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Members of communication group ${group.name()}</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Name</th>
                                    <th scope="col">Member Type</th>
                                    <th scope="col">Role</th>
                                    <th scope="col">Details</th>
                                    <th scope="col">Added</th>
                                    @if (canEditGroup)
                                        <th scope="col">Action</th>
                                    @endif
                                </tr>
                            </thead>
                            <tbody>
                                @for (var m : members)
                                    <tr>
                                        <td>
                                            @if ("student".equals(m.memberKind()) || "guardian".equals(m.memberKind()))
                                                <span data-pii-blur><strong>${m.displayName()}</strong></span>
                                            @else
                                                <strong>${m.displayName()}</strong>
                                            @endif
                                        </td>
                                        <td><span class="cm-badge">${m.memberKind()}</span></td>
                                        <td>
                                            @if ("moderator".equals(m.role()))
                                                <span class="cm-badge cm-badge--pin">Moderator</span>
                                            @else
                                                <span class="cm-badge">Member</span>
                                            @endif
                                        </td>
                                        <td>
                                            @if ("guardian".equals(m.memberKind()))
                                                <span data-pii-blur>${m.secondaryLabel()}</span>
                                            @else
                                                ${m.secondaryLabel()}
                                            @endif
                                        </td>
                                        <td class="b3c-num">${CommsHubController.formatShortInstant(m.createdAt())}</td>
                                        @if (canEditGroup)
                                            <td>
                                                <form method="post" action="/comms/groups/${group.id()}/members/${m.id()}/remove" class="cm-inline-form">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--standard">Remove</button>
                                                </form>
                                            </td>
                                        @endif
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>
        </div>
    `
)
