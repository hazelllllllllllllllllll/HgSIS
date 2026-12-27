@import java.util.List
@import org.hydrogen.domain.comms.CommsModels.ReachabilitySummary
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param ReachabilitySummary summary
@param List<SchoolOption> schools
@param Long selectedSchoolId = null

@template.layout.b3c_shell(
    pageTitle = "Contact Hygiene & Reachability Radar",
    heading = "Reachability Radar",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Communications Hub",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${summary.reachablePercent()}%</b> reachable · <b class="b3c-num">${summary.unreachableStudents()}</b> unreachable students · <b class="b3c-num">${summary.recentBouncedDestinations()}</b> recent bounces</span>`,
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
        @template.layout.pivot(label = "Custom Groups", href = "/comms/groups")
        @template.layout.pivot(label = "Reachability Radar", href = "/comms/reachability", current = true)
    `,
    extraCss = "/css/comms-hub.css",
    main = @`
        <div class="cm-page">
            <form class="b3c-filter" method="get" action="/comms/reachability" role="search" aria-label="Filter reachability radar by school">
                <div class="cm-field">
                    <label class="cm-field__label" for="cm-reach-school">School</label>
                    <select class="cm-select" id="cm-reach-school" name="schoolId">
                        <option value="">All Accessible Schools</option>
                        @for (var sc : schools)
                            <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                        @endfor
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
                <a class="app-button app-button--standard" href="/comms/reachability">Reset</a>
            </form>

            <section class="b3c-box" aria-labelledby="cm-reach-overview-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cm-reach-overview-title">Building Contact Hygiene</h2>
                    <span class="b3c-box__meta">Excludes custody-restricted guardians, TCPA SMS STOP opt-outs, and 30-day bounced destinations</span>
                </div>

                <dl class="cm-kpis" aria-label="Family reachability KPIs">
                    <div class="cm-kpi">
                        <dt>Active Students</dt>
                        <dd>${summary.totalActiveStudents()}</dd>
                    </div>
                    <div class="cm-kpi cm-kpi--ok">
                        <dt>Reachable (${summary.reachablePercent()}%)</dt>
                        <dd>${summary.reachableStudents()}</dd>
                    </div>
                    <div class="cm-kpi">
                        <dt>SMS Reachable (${summary.smsReachablePercent()}%)</dt>
                        <dd>${summary.smsReachableStudents()}</dd>
                    </div>
                    <div class="cm-kpi">
                        <dt>Email Reachable (${summary.emailReachablePercent()}%)</dt>
                        <dd>${summary.emailReachableStudents()}</dd>
                    </div>
                    <div class="cm-kpi${summary.unreachableStudents() > 0 ? " cm-kpi--alert" : " cm-kpi--ok"}">
                        <dt>Unreachable Students</dt>
                        <dd>${summary.unreachableStudents()}</dd>
                    </div>
                    <div class="cm-kpi${summary.recentBouncedDestinations() > 0 ? " cm-kpi--warn" : ""}">
                        <dt>30-Day Bounces</dt>
                        <dd>${summary.recentBouncedDestinations()}</dd>
                    </div>
                    <div class="cm-kpi">
                        <dt>SMS Opt-Outs</dt>
                        <dd>${summary.smsOptOutCount()}</dd>
                    </div>
                </dl>

                <div class="cm-progress-pair">
                    <div class="cm-progress-block">
                        <div class="cm-progress-block__label">
                            <span>Overall Family Reachability</span>
                            <strong>${summary.reachablePercent()}%</strong>
                        </div>
                        <progress class="cm-progress cm-progress--response" value="${summary.reachablePercent()}" max="100" aria-label="Overall reachability ${summary.reachablePercent()} percent"></progress>
                    </div>
                    <div class="cm-progress-block">
                        <div class="cm-progress-block__label">
                            <span>SMS Reachability</span>
                            <strong>${summary.smsReachablePercent()}%</strong>
                        </div>
                        <progress class="cm-progress" value="${summary.smsReachablePercent()}" max="100" aria-label="SMS reachability ${summary.smsReachablePercent()} percent"></progress>
                    </div>
                    <div class="cm-progress-block">
                        <div class="cm-progress-block__label">
                            <span>Email Reachability</span>
                            <strong>${summary.emailReachablePercent()}%</strong>
                        </div>
                        <progress class="cm-progress" value="${summary.emailReachablePercent()}" max="100" aria-label="Email reachability ${summary.emailReachablePercent()} percent"></progress>
                    </div>
                </div>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="cm-issues-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cm-issues-title">Actionable Contact Hygiene Queue</h2>
                    <span class="b3c-box__meta">${summary.issues().size()} flagged students</span>
                </div>
                @if (summary.issues().isEmpty())
                    <p class="b3c-box__empty">Every active student in this scope has at least one reachable non-restricted guardian contact with no recent delivery bounces.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Students with unreachable, bounced, or opted-out guardian contacts</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Grade</th>
                                    <th scope="col">School</th>
                                    <th scope="col">Issue</th>
                                    <th scope="col">Detail</th>
                                    <th scope="col">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : summary.issues())
                                    <tr>
                                        <td><span data-pii-blur><strong>${row.studentName()}</strong></span></td>
                                        <td class="b3c-num">${row.gradeLevel()}</td>
                                        <td>${row.schoolName()}</td>
                                        <td>
                                            @if ("no_guardian".equals(row.issueCode()) || "missing_contact".equals(row.issueCode()))
                                                <span class="cm-badge cm-badge--alert">${row.issueLabel()}</span>
                                            @else
                                                <span class="cm-badge cm-badge--warn">${row.issueLabel()}</span>
                                            @endif
                                        </td>
                                        <td>${row.detail()}</td>
                                        <td class="b3c-table-wide__actions">
                                            <a class="app-button app-button--standard" href="/students/${row.studentId()}/guardians">Fix Guardians</a>
                                        </td>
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
