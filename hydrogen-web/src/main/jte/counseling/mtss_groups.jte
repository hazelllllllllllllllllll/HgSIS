@import java.util.List
@import org.hydrogen.domain.counseling.MtssGroupModels.GroupWorkspaceView
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param GroupWorkspaceView workspace
@param List<SchoolOption> schools = List.of()
@param Long selectedSchoolId = null
@param Long defaultCreateSchoolId = null
@param long currentUserId = 0L
@param boolean canOpenCaseload = false
@param boolean canOpenEws = false
@param boolean canOpenMtss = true
@param boolean canOpenEdp = false
@param boolean canOpenReferrals = false
@param boolean canOpenRules = false
@param boolean canManageMtss = false
@param String todayIso = ""
@param String notice = null
@param String error = null
!{
    var selectedGroup = workspace.selectedGroup();
    String schoolQs = selectedSchoolId != null ? "&schoolId=" + selectedSchoolId : "";
}
@template.layout.b3c_shell(
    pageTitle = "MTSS intervention groups",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Counseling",
    heading = "Counseling",
    stepper = @`<span class="b3c-list-meta">${schoolName} · Small-group Tier 2–3 interventions &amp; bulk probe logger</span>`,
    headerActions = @`
        @if (canManageMtss)
            <a class="app-button app-button--main" href="#new-group-form">@template.layout.icon(name = "add")New intervention group</a>
        @endif
    `,
    pivots = @`
        @template.counseling.pivots(
            current = "groups",
            canOpenCaseload = canOpenCaseload,
            canOpenEws = canOpenEws,
            canOpenMtss = canOpenMtss,
            canOpenEdp = canOpenEdp,
            canOpenReferrals = canOpenReferrals,
            canOpenRules = canOpenRules,
            schoolId = selectedSchoolId
        )
    `,
    extraCss = "/css/counseling.css,/css/mtss_groups.css",
    main = @`
        <div class="cns-page cns-touch mtg-page">
            @if (error != null && !error.isBlank())
                <div class="cns-banner cns-banner--danger" role="alert"><p class="cns-banner__title">${error}</p></div>
            @elseif (notice != null && !notice.isBlank())
                <div class="cns-banner cns-banner--ok" role="status"><p class="cns-banner__title">${notice}</p></div>
            @endif

            @if (schools.size() > 1)
                <form class="b3c-filter" method="get" action="/counseling/mtss/groups">
                    <div class="app-field">
                        <label class="app-field__label" for="mtg-school-filter">School</label>
                        <select class="app-field__select" id="mtg-school-filter" name="schoolId">
                            <option value="">All schools</option>
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <button type="submit" class="app-button app-button--standard">Filter</button>
                </form>
            @endif

            <div class="mtg-layout">
                <%-- Left rail: active intervention group cards + collapsible new group form --%>
                <div class="mtg-rail">
                    <section class="b3c-box b3c-box--flush" aria-labelledby="mtg-groups-heading">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="mtg-groups-heading">Intervention groups</h2>
                            <span class="b3c-box__meta b3c-num">${workspace.groups().size()} active</span>
                        </div>
                        @if (workspace.groups().isEmpty())
                            <p class="b3c-box__empty">No active intervention groups yet.</p>
                        @else
                            <ul class="mtg-group-list">
                                @for (var g : workspace.groups())
                                    !{boolean isSelected = selectedGroup != null && selectedGroup.id() == g.id();}
                                    <li>
                                        <a class="mtg-group-card${isSelected ? " mtg-group-card--active" : ""}"
                                           href="/counseling/mtss/groups?groupId=${g.id()}${schoolQs}"
                                           aria-current="${isSelected ? "page" : null}">
                                            <div class="mtg-group-card__top">
                                                <span class="mtg-group-card__name">${g.groupName()}</span>
                                                <span class="b3c-chip ${"tier_3".equals(g.tier()) ? "b3c-chip--warn" : "b3c-chip--info"}">${g.tierLabel()}</span>
                                            </div>
                                            <div class="mtg-group-card__domain">${g.domainLabel()} · <span class="b3c-num">${g.plannedMinutes()} min</span></div>
                                            @if ((g.scheduleLabel() != null && !g.scheduleLabel().isBlank()) || (g.roomLabel() != null && !g.roomLabel().isBlank()))
                                                <div class="mtg-group-card__meta">
                                                    @if (g.scheduleLabel() != null && !g.scheduleLabel().isBlank())
                                                        <span>${g.scheduleLabel()}</span>
                                                    @endif
                                                    @if (g.scheduleLabel() != null && !g.scheduleLabel().isBlank() && g.roomLabel() != null && !g.roomLabel().isBlank())
                                                        <span>·</span>
                                                    @endif
                                                    @if (g.roomLabel() != null && !g.roomLabel().isBlank())
                                                        <span>${g.roomLabel()}</span>
                                                    @endif
                                                </div>
                                            @endif
                                            <div class="mtg-group-card__foot">
                                                <span class="b3c-num">${g.memberCount()} ${g.memberCount() == 1 ? "student" : "students"}</span>
                                                <span class="b3c-num">${g.lastSessionDate() != null ? "Last " + g.lastSessionDate().toString() : "No sessions yet"}</span>
                                            </div>
                                        </a>
                                    </li>
                                @endfor
                            </ul>
                        @endif
                    </section>

                    @if (canManageMtss)
                        <details class="b3c-box mtg-new-group" id="new-group-form" open="${workspace.groups().isEmpty()}">
                            <summary class="mtg-new-group__summary">
                                <span>@template.layout.icon(name = "group_add")New intervention group</span>
                            </summary>
                            <form class="mtg-new-group__form" method="post" action="/counseling/mtss/groups">
                                @template.layout.csrf()
                                @if (selectedSchoolId != null)
                                    <input type="hidden" name="filterSchoolId" value="${selectedSchoolId}">
                                @endif
                                @if (schools.size() > 1)
                                    <div class="app-field">
                                        <label class="app-field__label" for="ng-school">School</label>
                                        <select class="app-field__select" id="ng-school" name="schoolId" required>
                                            <option value="">Select school</option>
                                            @for (var sc : schools)
                                                <option value="${sc.id()}" selected="${defaultCreateSchoolId != null && defaultCreateSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                                            @endfor
                                        </select>
                                    </div>
                                @elseif (!schools.isEmpty())
                                    <input type="hidden" name="schoolId" value="${schools.getFirst().id()}">
                                @endif
                                <div class="app-field">
                                    <label class="app-field__label" for="ng-name">Group name</label>
                                    <input class="app-field__input" id="ng-name" name="groupName" type="text" maxlength="120" placeholder="Grade 3 Phonics — Room 108" required>
                                </div>
                                <div class="mtg-pair">
                                    <div class="app-field">
                                        <label class="app-field__label" for="ng-tier">MTSS tier</label>
                                        <select class="app-field__select" id="ng-tier" name="tier" required>
                                            <option value="tier_2">Tier 2</option>
                                            <option value="tier_3">Tier 3</option>
                                        </select>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="ng-minutes">Planned minutes</label>
                                        <input class="app-field__input b3c-num" id="ng-minutes" name="plannedMinutes" type="number" min="1" max="240" value="30" required>
                                    </div>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="ng-domain">Intervention domain</label>
                                    <select class="app-field__select" id="ng-domain" name="domain" required>
                                        <option value="reading_irip">Reading - IRIP (K-3)</option>
                                        <option value="reading_general">Reading (4-12)</option>
                                        <option value="math">Math</option>
                                        <option value="behavior_cico">Behavior - CICO</option>
                                        <option value="attendance_support">Attendance support</option>
                                        <option value="credit_recovery">Credit recovery</option>
                                        <option value="social_emotional">Social-emotional</option>
                                    </select>
                                </div>
                                <div class="mtg-pair">
                                    <div class="app-field">
                                        <label class="app-field__label" for="ng-schedule">Schedule</label>
                                        <input class="app-field__input" id="ng-schedule" name="scheduleLabel" type="text" maxlength="80" placeholder="Mon / Wed / Fri 10:15">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="ng-room">Room</label>
                                        <input class="app-field__input" id="ng-room" name="roomLabel" type="text" maxlength="40" placeholder="Room 108">
                                    </div>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="ng-lead">Lead interventionist</label>
                                    <select class="app-field__select" id="ng-lead" name="leadUserId">
                                        @for (var st : workspace.staffOptions())
                                            <option value="${st.userId()}" selected="${st.userId() == currentUserId}">${st.displayName()}</option>
                                        @endfor
                                    </select>
                                </div>
                                <div class="mtg-form-actions">
                                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Create group</button>
                                </div>
                            </form>
                        </details>
                    @endif
                </div>

                <%-- Main workspace: 20-second bulk session logger + roster management --%>
                <div class="mtg-main">
                    @if (selectedGroup == null)
                        <section class="b3c-box" aria-labelledby="mtg-empty-title">
                            <div class="b3c-box__head">
                                <h2 class="b3c-box__title" id="mtg-empty-title">Small-group intervention logger</h2>
                            </div>
                            <p class="mtg-empty-copy">We have no active intervention groups for this school yet. Create an intervention group on the left, add active MTSS student plans, and log daily sessions and progress probes in one step.</p>
                        </section>
                    @else
                        <%-- 1. 20-Second Group Session & Probe Logger --%>
                        <section class="b3c-box b3c-box--flush" aria-labelledby="mtg-logger-title">
                            <div class="b3c-box__head mtg-group-head">
                                <div>
                                    <h2 class="b3c-box__title" id="mtg-logger-title">${selectedGroup.groupName()}</h2>
                                    <p class="mtg-group-sub">
                                        <span class="b3c-chip ${"tier_3".equals(selectedGroup.tier()) ? "b3c-chip--warn" : "b3c-chip--info"}">${selectedGroup.tierLabel()}</span>
                                        <span>${selectedGroup.domainLabel()}</span>
                                        <span>·</span>
                                        <span>Lead: ${selectedGroup.leadName()}</span>
                                        @if (selectedGroup.scheduleLabel() != null && !selectedGroup.scheduleLabel().isBlank())
                                            <span>·</span>
                                            <span>${selectedGroup.scheduleLabel()}</span>
                                        @endif
                                        @if (selectedGroup.roomLabel() != null && !selectedGroup.roomLabel().isBlank())
                                            <span>·</span>
                                            <span>${selectedGroup.roomLabel()}</span>
                                        @endif
                                    </p>
                                </div>
                                <span class="b3c-box__meta b3c-num">${selectedGroup.plannedMinutes()} min planned</span>
                            </div>

                            @if (workspace.members().isEmpty())
                                <p class="b3c-box__empty">We have not added any active student plans to this group yet. Use Group roster management below to link students and start logging sessions.</p>
                            @elseif (canManageMtss)
                                <form method="post" action="/counseling/mtss/groups/${selectedGroup.id()}/log-session">
                                    @template.layout.csrf()
                                    @if (selectedSchoolId != null)
                                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                    @endif
                                    <div class="mtg-session-bar">
                                        <div class="app-field">
                                            <label class="app-field__label" for="mtg-session-date">Session date</label>
                                            <input class="app-field__input b3c-num" id="mtg-session-date" name="sessionDate" type="date" value="${todayIso}" required>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="mtg-delivered-min">Minutes delivered</label>
                                            <input class="app-field__input b3c-num" id="mtg-delivered-min" name="deliveredMinutes" type="number" min="0" max="480" value="${selectedGroup.plannedMinutes()}" required>
                                        </div>
                                        <div class="app-field mtg-session-bar__notes">
                                            <label class="app-field__label" for="mtg-session-notes">Shared strategy / session note</label>
                                            <input class="app-field__input" id="mtg-session-notes" name="sessionNotes" type="text" maxlength="260" placeholder="Strategy taught, instructional materials, or group observation">
                                        </div>
                                    </div>

                                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Group session attendance and progress probes">
                                        <table class="b3c-table-wide mtg-table">
                                            <caption class="b3c-sr-only">Students in ${selectedGroup.groupName()} for bulk session and progress probe logging</caption>
                                            <thead>
                                                <tr>
                                                    <th scope="col">Student</th>
                                                    <th scope="col">Metric &amp; latest score</th>
                                                    <th scope="col">Attendance</th>
                                                    <th scope="col">Probe score</th>
                                                    <th scope="col">Note</th>
                                                </tr>
                                            </thead>
                                            <tbody>
                                                @for (var m : workspace.members())
                                                    <tr>
                                                        <td>
                                                            <input type="hidden" name="planIds" value="${m.planId()}">
                                                            <a class="mtg-student-link" href="/counseling/mtss/${m.planId()}" data-pii-blur="true">${m.studentName()}</a>
                                                            <span class="cns-subline">
                                                                ID <span class="b3c-num" data-pii-blur="true">${m.sisId()}</span> · Grade <span class="b3c-num">${m.gradeLevel() != null ? m.gradeLevel() : "—"}</span>
                                                            </span>
                                                        </td>
                                                        <td>
                                                            <span class="mtg-metric-name">${m.metricName()}</span>
                                                            <span class="cns-subline b3c-num">
                                                                @if (m.latestScore() != null)
                                                                    Latest ${m.latestScore().toPlainString()} ${m.metricUnit()} (${m.latestProbeDate() != null ? m.latestProbeDate().toString() : "—"})
                                                                @else
                                                                    No probes yet · ${m.metricUnit()}
                                                                @endif
                                                                @if (m.targetScore() != null)
                                                                    · Goal ${m.targetScore().toPlainString()}
                                                                @endif
                                                            </span>
                                                        </td>
                                                        <td>
                                                            <label class="b3c-sr-only" for="att-${m.planId()}">Attendance for ${m.studentName()}</label>
                                                            <select class="app-field__select mtg-select" id="att-${m.planId()}" name="att_${m.planId()}">
                                                                <option value="present" selected>Present</option>
                                                                <option value="tardy">Tardy</option>
                                                                <option value="absent">Absent</option>
                                                                <option value="session_cancelled">Cancelled</option>
                                                            </select>
                                                        </td>
                                                        <td>
                                                            <label class="b3c-sr-only" for="score-${m.planId()}">Probe score for ${m.studentName()}</label>
                                                            <input class="app-field__input b3c-num mtg-score-input" id="score-${m.planId()}" name="score_${m.planId()}" type="text" inputmode="decimal" placeholder="${m.metricUnit()}">
                                                        </td>
                                                        <td>
                                                            <label class="b3c-sr-only" for="note-${m.planId()}">Session note for ${m.studentName()}</label>
                                                            <input class="app-field__input mtg-note-input" id="note-${m.planId()}" name="note_${m.planId()}" type="text" maxlength="220" placeholder="Optional note">
                                                        </td>
                                                    </tr>
                                                @endfor
                                            </tbody>
                                        </table>
                                    </div>

                                    <div class="mtg-form-foot">
                                        <p class="mtg-foot-hint">Saves one delivery fidelity entry per student and updates each student's progress aimline whenever a score is entered.</p>
                                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "task_alt")Log group session</button>
                                    </div>
                                </form>
                            @else
                                <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Group members">
                                    <table class="b3c-table-wide mtg-table">
                                        <caption class="b3c-sr-only">Students assigned to ${selectedGroup.groupName()}</caption>
                                        <thead>
                                            <tr>
                                                <th scope="col">Student</th>
                                                <th scope="col">Plan tier</th>
                                                <th scope="col">Metric</th>
                                                <th scope="col">Latest probe</th>
                                            </tr>
                                        </thead>
                                        <tbody>
                                            @for (var m : workspace.members())
                                                <tr>
                                                    <td>
                                                        <a class="mtg-student-link" href="/counseling/mtss/${m.planId()}" data-pii-blur="true">${m.studentName()}</a>
                                                        <span class="cns-subline">ID <span class="b3c-num" data-pii-blur="true">${m.sisId()}</span> · Grade <span class="b3c-num">${m.gradeLevel() != null ? m.gradeLevel() : "—"}</span></span>
                                                    </td>
                                                    <td><span class="b3c-chip ${"tier_3".equals(m.planTier()) ? "b3c-chip--warn" : "b3c-chip--info"}">${m.planTierLabel()}</span></td>
                                                    <td>${m.metricName()} (${m.metricUnit()})</td>
                                                    <td class="b3c-num">${m.latestScore() != null ? m.latestScore().toPlainString() + " (" + (m.latestProbeDate() != null ? m.latestProbeDate().toString() : "—") + ")" : "No probes yet"}</td>
                                                </tr>
                                            @endfor
                                        </tbody>
                                    </table>
                                </div>
                            @endif
                        </section>

                        <%-- 2. Group Roster Management --%>
                        @if (canManageMtss)
                            <section class="b3c-box b3c-box--flush" aria-labelledby="mtg-roster-title">
                                <div class="b3c-box__head">
                                    <h2 class="b3c-box__title" id="mtg-roster-title">Group roster management</h2>
                                    <span class="b3c-box__meta b3c-num">${workspace.members().size()} ${workspace.members().size() == 1 ? "member" : "members"}</span>
                                </div>

                                <div class="mtg-add-member">
                                    @if (workspace.availablePlans().isEmpty())
                                        <p class="mtg-foot-hint">All active MTSS plans at ${selectedGroup.schoolName()} are already in this group, or no active plans exist yet.</p>
                                    @else
                                        <form class="mtg-add-member__form" method="post" action="/counseling/mtss/groups/${selectedGroup.id()}/members">
                                            @template.layout.csrf()
                                            @if (selectedSchoolId != null)
                                                <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                            @endif
                                            <div class="app-field mtg-add-member__field">
                                                <label class="app-field__label" for="mtg-add-plan">Add active MTSS student plan</label>
                                                <select class="app-field__select" id="mtg-add-plan" name="planId" required>
                                                    <option value="">Select active student plan</option>
                                                    @for (var p : workspace.availablePlans())
                                                        <option value="${p.planId()}">${p.studentName()} (${p.sisId()}) — ${p.tierLabel()} · ${p.domainLabel()} · ${p.metricName()}</option>
                                                    @endfor
                                                </select>
                                            </div>
                                            <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "person_add")Add to group</button>
                                        </form>
                                    @endif
                                </div>

                                @if (!workspace.members().isEmpty())
                                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Manage group roster members">
                                        <table class="b3c-table-wide mtg-roster-table">
                                            <caption class="b3c-sr-only">Active members in ${selectedGroup.groupName()}</caption>
                                            <thead>
                                                <tr>
                                                    <th scope="col">Student</th>
                                                    <th scope="col">Tier</th>
                                                    <th scope="col">Progress metric</th>
                                                    <th scope="col">Baseline to target</th>
                                                    <th scope="col">Action</th>
                                                </tr>
                                            </thead>
                                            <tbody>
                                                @for (var m : workspace.members())
                                                    <tr>
                                                        <td>
                                                            <a href="/counseling/mtss/${m.planId()}" data-pii-blur="true">${m.studentName()}</a>
                                                            <span class="cns-subline">ID <span class="b3c-num" data-pii-blur="true">${m.sisId()}</span></span>
                                                        </td>
                                                        <td><span class="b3c-chip ${"tier_3".equals(m.planTier()) ? "b3c-chip--warn" : "b3c-chip--info"}">${m.planTierLabel()}</span></td>
                                                        <td>${m.metricName()} (${m.metricUnit()})</td>
                                                        <td class="b3c-num">${m.baselineScore() != null ? m.baselineScore().toPlainString() : "—"} → ${m.targetScore() != null ? m.targetScore().toPlainString() : "—"}</td>
                                                        <td class="b3c-table-wide__actions">
                                                            <form class="cns-inline-form" method="post" action="/counseling/mtss/groups/${selectedGroup.id()}/members/${m.memberId()}/remove">
                                                                @template.layout.csrf()
                                                                @if (selectedSchoolId != null)
                                                                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                                                @endif
                                                                <button type="submit" class="app-button app-button--standard">Remove</button>
                                                            </form>
                                                        </td>
                                                    </tr>
                                                @endfor
                                            </tbody>
                                        </table>
                                    </div>
                                @endif

                                <div class="mtg-archive-bar">
                                    <p class="mtg-foot-hint">Archiving hides this group from daily logging while keeping every logged fidelity session and progress probe on each student's plan.</p>
                                    <form class="cns-inline-form" method="post" action="/counseling/mtss/groups/${selectedGroup.id()}/archive">
                                        @template.layout.csrf()
                                        @if (selectedSchoolId != null)
                                            <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                        @endif
                                        <button type="submit" class="app-button app-button--standard mtg-btn-danger">@template.layout.icon(name = "delete")Archive group</button>
                                    </form>
                                </div>
                            </section>
                        @endif
                    @endif
                </div>
            </div>
        </div>
    `
)
