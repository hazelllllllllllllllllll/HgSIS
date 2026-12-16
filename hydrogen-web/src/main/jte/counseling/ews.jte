@import java.util.List
@import org.hydrogen.domain.counseling.CounselingPhase2Models.EwsDashboardView
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param EwsDashboardView dashboard
@param List<SchoolOption> schools
@param Long selectedSchoolId = null
@param boolean canOpenCaseload = false
@param boolean canOpenEws = true
@param boolean canOpenMtss = false
@param boolean canOpenEdp = false
@param boolean canOpenReferrals = false
@param boolean canOpenRules = false
@param boolean canManageEws = false
@param boolean districtWide = false
@param String selectedRiskTier = "all"
@param String selectedDriver = "all"
@param String selectedTriage = "all"
@param String selectedGrade = ""
@param String searchQuery = ""
@param String activeTab = "queue"
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Early warning system",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Counseling",
    heading = "Counseling",
    stepper = @`<span class="b3c-list-meta">${schoolName} · <b class="b3c-num">${dashboard.schoolYearName()}</b>@if (dashboard.latestComputedAt() != null) · Snapshot <b class="b3c-num">${dashboard.latestComputedAt().toString()}</b>@endif</span>`,
    headerActions = @`
        @if (canManageEws)
            <form class="cns-inline-form" method="post" action="/counseling/ews/refresh">
                @template.layout.csrf()
                @if (selectedSchoolId != null)
                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                @endif
                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "sync")Recalculate now</button>
            </form>
        @endif
    `,
    pivots = @`
        @template.counseling.pivots(
            current = "ews",
            canOpenCaseload = canOpenCaseload,
            canOpenEws = canOpenEws,
            canOpenMtss = canOpenMtss,
            canOpenEdp = canOpenEdp,
            canOpenReferrals = canOpenReferrals,
            canOpenRules = canOpenRules
        )
    `,
    extraCss = "/css/counseling.css",
    main = @`
        <div class="cns-page cns-touch">
            @if (canManageEws)
                <nav class="cns-subnav" aria-label="Early warning views">
                    <a class="app-button ${"queue".equals(activeTab) ? "app-button--main" : "app-button--standard"}"
                       href="/counseling/ews${selectedSchoolId != null ? "?schoolId=" + selectedSchoolId : ""}"
                       aria-current="${"queue".equals(activeTab) ? "page" : null}">Risk queue</a>
                    <a class="app-button ${"thresholds".equals(activeTab) ? "app-button--main" : "app-button--standard"}"
                       href="/counseling/ews/thresholds${selectedSchoolId != null ? "?schoolId=" + selectedSchoolId : ""}"
                       aria-current="${"thresholds".equals(activeTab) ? "page" : null}">Thresholds</a>
                </nav>
            @endif

            @if (error != null && !error.isBlank())
                <div class="cns-banner cns-banner--danger" role="alert"><p class="cns-banner__title">${error}</p></div>
            @elseif (notice != null && !notice.isBlank())
                <div class="cns-banner cns-banner--ok" role="status"><p class="cns-banner__title">${notice}</p></div>
            @elseif (dashboard.staleOver36Hours())
                <div class="cns-banner cns-banner--warn" role="status">
                    <div>
                        <p class="cns-banner__title">Early warning snapshot is <span class="b3c-num">${dashboard.staleHours()}</span> hours old</p>
                        <p class="cns-banner__text">Run Recalculate now to refresh attendance, behavior, and course indicators.</p>
                    </div>
                </div>
            @endif

            @if ("thresholds".equals(activeTab) && canManageEws)
                !{var cfg = dashboard.activeThresholds();}
                <section class="b3c-box" aria-labelledby="ews-thresholds-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="ews-thresholds-title">Early warning thresholds (ABC)</h2>
                        <span class="b3c-box__meta">Deterministic thresholds applied during nightly and on-demand recalculation</span>
                    </div>
                    <form method="post" action="/counseling/ews/thresholds">
                        @template.layout.csrf()
                        <div class="cns-form-grid">
                            <div class="app-field cns-form-grid__full">
                                <label class="app-field__label" for="ews-th-school">Threshold scope</label>
                                <select class="app-field__select" id="ews-th-school" name="schoolId">
                                    @if (districtWide)
                                        <option value="" selected="${selectedSchoolId == null}">District default (all schools)</option>
                                    @endif
                                    @for (var sc : schools)
                                        <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="ews-th-abs-high">High chronic absence (bps, 1000 = 10.0%)</label>
                                <input class="app-field__input b3c-num" id="ews-th-abs-high" name="chronicAbsenceHighBps" type="number" inputmode="numeric" min="100" max="10000" value="${cfg.chronicAbsenceHighBps()}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="ews-th-abs-mod">Moderate chronic absence (bps, 500 = 5.0%)</label>
                                <input class="app-field__input b3c-num" id="ews-th-abs-mod" name="chronicAbsenceModBps" type="number" inputmode="numeric" min="50" max="10000" value="${cfg.chronicAbsenceModBps()}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="ews-th-streak">Unexcused streak days (last 15 days)</label>
                                <input class="app-field__input b3c-num" id="ews-th-streak" name="unexcusedStreakDays" type="number" inputmode="numeric" min="1" max="60" value="${cfg.unexcusedStreakDays()}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="ews-th-tardies">Rolling tardies (last 20 days)</label>
                                <input class="app-field__input b3c-num" id="ews-th-tardies" name="tardyCount20d" type="number" inputmode="numeric" min="1" max="60" value="${cfg.tardyCount20d()}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="ews-th-major">Major / safety incidents YTD (high)</label>
                                <input class="app-field__input b3c-num" id="ews-th-major" name="behaviorMajorHigh" type="number" inputmode="numeric" min="1" max="50" value="${cfg.behaviorMajorHigh()}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="ews-th-rem">Cumulative removal days YTD (high)</label>
                                <input class="app-field__input b3c-num" id="ews-th-rem" name="behaviorRemovalDaysHigh" type="text" inputmode="decimal" value="${cfg.behaviorRemovalDaysHigh().toPlainString()}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="ews-th-fail-high">Current failing courses (high)</label>
                                <input class="app-field__input b3c-num" id="ews-th-fail-high" name="failingCoursesHigh" type="number" inputmode="numeric" min="1" max="20" value="${cfg.failingCoursesHigh()}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="ews-th-fail-mod">Current failing courses (moderate)</label>
                                <input class="app-field__input b3c-num" id="ews-th-fail-mod" name="failingCoursesMod" type="number" inputmode="numeric" min="1" max="20" value="${cfg.failingCoursesMod()}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="ews-th-gpa">GPA drop threshold vs. prior period</label>
                                <input class="app-field__input b3c-num" id="ews-th-gpa" name="gpaDropThreshold" type="text" inputmode="decimal" value="${cfg.gpaDropThreshold().toPlainString()}" required>
                            </div>
                        </div>
                        <div class="cns-actions-row">
                            <a class="app-button app-button--standard" href="/counseling/ews${selectedSchoolId != null ? "?schoolId=" + selectedSchoolId : ""}">Back to risk queue</a>
                            <button type="submit" class="app-button app-button--main">Save thresholds</button>
                        </div>
                    </form>
                </section>
            @else
                <dl class="b3c-figures" aria-label="Early warning summary">
                    <div class="${dashboard.highRiskCount() > 0 ? "cns-fig--danger" : "cns-fig--ok"}">
                        <dt>High risk</dt>
                        <dd class="b3c-num">${dashboard.highRiskCount()}</dd>
                    </div>
                    <div class="${dashboard.moderateCount() > 0 ? "cns-fig--warn" : "cns-fig--ok"}">
                        <dt>Moderate risk</dt>
                        <dd class="b3c-num">${dashboard.moderateCount()}</dd>
                    </div>
                    <div class="${dashboard.unreviewedHighRiskCount() > 0 ? "cns-fig--danger" : "cns-fig--ok"}">
                        <dt>Unreviewed high risk</dt>
                        <dd class="b3c-num">${dashboard.unreviewedHighRiskCount()}</dd>
                    </div>
                    <div>
                        <dt>Intervening</dt>
                        <dd class="b3c-num">${dashboard.interveningCount()}</dd>
                    </div>
                    <div class="cns-fig--ok">
                        <dt>On track</dt>
                        <dd class="b3c-num">${dashboard.onTrackCount()}</dd>
                    </div>
                </dl>

                <form class="b3c-filter" method="get" action="/counseling/ews">
                    @if (schools.size() > 1)
                        <div class="app-field">
                            <label class="app-field__label" for="ews-school">School</label>
                            <select class="app-field__select" id="ews-school" name="schoolId">
                                <option value="">All schools</option>
                                @for (var sc : schools)
                                    <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                                @endfor
                            </select>
                        </div>
                    @endif
                    <div class="app-field">
                        <label class="app-field__label" for="ews-tier">Risk tier</label>
                        <select class="app-field__select" id="ews-tier" name="riskTier">
                            <option value="all" selected="${"all".equals(selectedRiskTier)}">All tiers</option>
                            <option value="high_risk" selected="${"high_risk".equals(selectedRiskTier)}">High risk</option>
                            <option value="moderate" selected="${"moderate".equals(selectedRiskTier)}">Moderate</option>
                            <option value="watch" selected="${"watch".equals(selectedRiskTier)}">Watch</option>
                            <option value="on_track" selected="${"on_track".equals(selectedRiskTier)}">On track</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="ews-driver">Driver</label>
                        <select class="app-field__select" id="ews-driver" name="driver">
                            <option value="all" selected="${"all".equals(selectedDriver)}">All drivers</option>
                            <option value="attendance" selected="${"attendance".equals(selectedDriver)}">Attendance</option>
                            <option value="behavior" selected="${"behavior".equals(selectedDriver)}">Behavior</option>
                            <option value="course" selected="${"course".equals(selectedDriver)}">Course performance</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="ews-triage">Triage</label>
                        <select class="app-field__select" id="ews-triage" name="triage">
                            <option value="all" selected="${"all".equals(selectedTriage)}">All statuses</option>
                            <option value="unreviewed" selected="${"unreviewed".equals(selectedTriage)}">Unreviewed</option>
                            <option value="monitoring" selected="${"monitoring".equals(selectedTriage)}">Monitoring</option>
                            <option value="intervening" selected="${"intervening".equals(selectedTriage)}">Intervening</option>
                            <option value="resolved" selected="${"resolved".equals(selectedTriage)}">Resolved</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="ews-grade">Grade</label>
                        <select class="app-field__select" id="ews-grade" name="grade">
                            <option value="" selected="${selectedGrade.isEmpty()}">All grades</option>
                            @for (var g : new String[] {"K", "01", "02", "03", "04", "05", "06", "07", "08", "09", "10", "11", "12"})
                                <option value="${g}" selected="${g.equals(selectedGrade)}">Grade ${g}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="ews-q">Search name or ID</label>
                        <input class="app-field__input" id="ews-q" name="q" type="search" value="${searchQuery}" placeholder="Last name or Student ID">
                    </div>
                    <button type="submit" class="app-button app-button--standard">Apply</button>
                </form>

                <section class="b3c-box b3c-box--flush" aria-labelledby="ews-queue-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="ews-queue-title">Explainable ABC risk queue</h2>
                        <span class="b3c-box__meta b3c-num">${dashboard.rows().size()} shown</span>
                    </div>
                    @if (dashboard.rows().isEmpty())
                        <p class="b3c-box__empty">No Early Warning snapshots match the current filter. Run Recalculate now to evaluate enrolled students.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Early warning risk queue">
                            <table class="b3c-table-wide cns-stack">
                                <caption class="b3c-sr-only">Early warning risk queue</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Student</th>
                                        <th scope="col">Composite</th>
                                        <th scope="col">A · Attendance</th>
                                        <th scope="col">B · Behavior</th>
                                        <th scope="col">C · Course</th>
                                        <th scope="col">Triage</th>
                                        <th scope="col">Actions</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var row : dashboard.rows())
                                        <tr>
                                            <td data-label="Student">
                                                <a href="/students/${row.studentId()}/counseling/ews" data-pii-blur="true">${row.displayName()}</a>
                                                <span class="cns-subline">
                                                    ID <span class="b3c-num" data-pii-blur="true">${row.sisId()}</span> · Grade <span class="b3c-num">${row.gradeLevel()}</span>
                                                </span>
                                            </td>
                                            <td data-label="Composite">
                                                @if ("high_risk".equals(row.riskTier()))
                                                    <span class="b3c-chip b3c-chip--alert">High risk</span>
                                                @elseif ("moderate".equals(row.riskTier()))
                                                    <span class="b3c-chip b3c-chip--warn">Moderate</span>
                                                @elseif ("watch".equals(row.riskTier()))
                                                    <span class="b3c-chip b3c-chip--info">Watch</span>
                                                @else
                                                    <span class="b3c-chip b3c-chip--ok">On track</span>
                                                @endif
                                            </td>
                                            <td data-label="A · Attendance">
                                                <span class="b3c-num">${row.absencePercentLabel()}</span>
                                                <span class="cns-subline b3c-num">${row.unexcusedStreakDays()}d unexcused · ${row.tardies20d()} tardies</span>
                                            </td>
                                            <td data-label="B · Behavior">
                                                <span class="b3c-num">${row.majorIncidentCount()} major · ${row.removalDaysYtd().toPlainString()} d rem</span>
                                                @if (row.mdrProximityWarning())
                                                    <span class="cns-subline"><span class="b3c-chip b3c-chip--alert">MDR 10d</span></span>
                                                @endif
                                            </td>
                                            <td data-label="C · Course">
                                                <span class="b3c-num">${row.failingCourseCount()} failing@if (row.currentGpa() != null) · GPA ${row.currentGpa().toPlainString()}@endif</span>
                                                @if ("action_needed".equals(row.mmcStatus()))
                                                    <span class="cns-subline">MMC action needed</span>
                                                @elseif ("behind".equals(row.mmcStatus()))
                                                    <span class="cns-subline">MMC behind</span>
                                                @endif
                                            </td>
                                            <td data-label="Triage">
                                                @if ("intervening".equals(row.reviewStatus()))
                                                    <span class="b3c-chip b3c-chip--ok">Intervening</span>
                                                @elseif ("monitoring".equals(row.reviewStatus()))
                                                    <span class="b3c-chip b3c-chip--info">Monitoring</span>
                                                @elseif ("resolved".equals(row.reviewStatus()))
                                                    <span class="b3c-chip">Resolved</span>
                                                @else
                                                    <span class="b3c-chip b3c-chip--warn">Unreviewed</span>
                                                @endif
                                            </td>
                                            <td class="b3c-table-wide__actions" data-label="Actions">
                                                <a href="/students/${row.studentId()}/counseling/ews">Inspect</a>
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>
            @endif
        </div>
    `
)
