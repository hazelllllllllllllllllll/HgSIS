@import java.util.List
@import org.hydrogen.domain.attendance.AttendanceProductivityModels.SchoolYearOption
@import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyDashboardCounts
@import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyNoticeRow
@import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyPolicy
@import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyWatchCandidate
@import org.hydrogen.domain.attendance.AttendanceQueryService.SchoolSummary
@param String districtName
@param String schoolScopeName
@param boolean privacyBlurred
@param String currentPath
@param String pivotDate
@param List<SchoolSummary> schools
@param Long schoolFilter
@param List<SchoolYearOption> schoolYears
@param SchoolYearOption activeYear
@param String statusFilter
@param String tierFilter
@param TruancyPolicy policy
@param boolean canEditPolicy
@param boolean canBulkEntry
@param List<TruancyWatchCandidate> watchQueue
@param List<TruancyNoticeRow> notices
@param TruancyDashboardCounts counts
@param TruancyNoticeRow selectedNotice
@param boolean openPolicyPanel
@param String today
@param String notice
@param String error
!{Long activeYearId = activeYear != null ? activeYear.id() : null;
  String schoolAmp = schoolFilter != null ? "&schoolId=" + schoolFilter : "";
  String schoolOnly = schoolFilter != null ? "?schoolId=" + schoolFilter : "";}
@template.layout.b3c_shell(
    pageTitle = "Truancy & Chronic Absenteeism",
    districtName = districtName,
    schoolName = schoolScopeName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Attendance",
    heading = "Truancy & chronic absenteeism",
    stepper = @`<span class="b3c-list-meta">Year <b class="b3c-num">${activeYear != null ? activeYear.name() : "Current"}</b></span>`,
    pivots = @`
        @template.layout.pivot(label = "Today", href = "/attendance/clerk?date=" + pivotDate + schoolAmp, current = false)
        @if (canBulkEntry)
            @template.layout.pivot(label = "Bulk entry", href = "/attendance/clerk/bulk?date=" + pivotDate + schoolAmp, current = false)
        @endif
        @template.layout.pivot(label = "Excuses", href = "/attendance/excuses" + schoolOnly, current = false)
        @template.layout.pivot(label = "Truancy", href = "/attendance/truancy" + schoolOnly, current = true)
    `,
    extraCss = "/css/attendance_bulk_truancy.css",
    main = @`
        <div class="abt-page">
            @if (error != null)
                <div class="abt-banner abt-banner--danger" role="alert">
                    <div class="abt-banner__body">
                        @template.layout.icon(name = "error")
                        <div>
                            <p class="abt-banner__title">We couldn't finish that action</p>
                            <p class="abt-banner__text">${error}</p>
                        </div>
                    </div>
                </div>
            @elseif (notice != null)
                <div class="abt-banner abt-banner--ok" role="status">
                    <div class="abt-banner__body">
                        @template.layout.icon(name = "check_circle")
                        <div>
                            <p class="abt-banner__title">Truancy record updated</p>
                            <p class="abt-banner__text">${notice}</p>
                        </div>
                    </div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Truancy and chronic absenteeism overview">
                <div>
                    <dt>Watch queue (Tier 1: ${policy.tier1UnexcusedDays().stripTrailingZeros().toPlainString()}+ days)</dt>
                    <dd class="b3c-num">${counts.watchQueueCount()}</dd>
                </div>
                <div class="${counts.tier2Open() > 0 ? "abt-fig--warn" : ""}">
                    <dt>Tier 2 open (${policy.tier2UnexcusedDays().stripTrailingZeros().toPlainString()}+ days)</dt>
                    <dd class="b3c-num">${counts.tier2Open()}</dd>
                </div>
                <div class="${counts.tier3Open() + counts.isdReferredCount() > 0 ? "abt-fig--danger" : ""}">
                    <dt>Tier 3 / ISD (${policy.tier3UnexcusedDays().stripTrailingZeros().toPlainString()}+ days)</dt>
                    <dd class="b3c-num">${counts.tier3Open() + counts.isdReferredCount()}</dd>
                </div>
                <div class="${counts.chronicCount() > 0 ? "abt-fig--danger" : "abt-fig--ok"}">
                    <dt>Chronic (&gt;=${policy.chronicAbsenteeismPct().stripTrailingZeros().toPlainString()}%)</dt>
                    <dd class="b3c-num">${counts.chronicCount()}</dd>
                </div>
            </dl>

            <form method="get" action="/attendance/truancy" class="b3c-filter">
                @if (schools.size() > 1)
                    <div class="app-field">
                        <label class="app-field__label" for="abt-filter-school">School</label>
                        <select id="abt-filter-school" name="schoolId" class="app-field__select">
                            <option value="">All accessible schools</option>
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${schoolFilter != null && schoolFilter == sc.id()}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @endif
                @if (schoolYears.size() > 1)
                    <div class="app-field">
                        <label class="app-field__label" for="abt-filter-year">School year</label>
                        <select id="abt-filter-year" name="schoolYearId" class="app-field__select">
                            @for (var sy : schoolYears)
                                <option value="${sy.id()}" selected="${activeYearId != null && activeYearId == sy.id()}">${sy.name()}</option>
                            @endfor
                        </select>
                    </div>
                @endif
                <div class="app-field">
                    <label class="app-field__label" for="abt-filter-tier">Tier</label>
                    <select id="abt-filter-tier" name="tier" class="app-field__select">
                        <option value="">All tiers</option>
                        <option value="tier_1" selected="${"tier_1".equals(tierFilter)}">Tier 1</option>
                        <option value="tier_2" selected="${"tier_2".equals(tierFilter)}">Tier 2</option>
                        <option value="tier_3" selected="${"tier_3".equals(tierFilter)}">Tier 3</option>
                        <option value="chronic_10pct" selected="${"chronic_10pct".equals(tierFilter)}">Chronic (&gt;=10%)</option>
                        <option value="isd_referral" selected="${"isd_referral".equals(tierFilter)}">County ISD referral</option>
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="abt-filter-status">Notice status</label>
                    <select id="abt-filter-status" name="status" class="app-field__select">
                        <option value="">All statuses</option>
                        <option value="issued" selected="${"issued".equals(statusFilter)}">Issued</option>
                        <option value="conference_held" selected="${"conference_held".equals(statusFilter)}">Conference held</option>
                        <option value="referred_isd" selected="${"referred_isd".equals(statusFilter)}">Referred to ISD</option>
                        <option value="resolved" selected="${"resolved".equals(statusFilter)}">Resolved</option>
                    </select>
                </div>
                <button type="submit" class="app-button app-button--main">Apply</button>
                <a class="app-button app-button--standard" href="/attendance/truancy">Reset</a>
            </form>

            <section class="b3c-box b3c-box--flush" id="abt-watch-queue" aria-labelledby="abt-watch-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="abt-watch-title">@template.layout.icon(name = "flag")Active threshold watch queue</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${watchQueue.size()}</span> awaiting notice</span>
                </div>
                @if (watchQueue.isEmpty())
                    <p class="b3c-box__empty">No active students currently have unissued truancy or chronic absenteeism thresholds.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Active truancy watch queue">
                        <table class="b3c-table-wide abt-stack">
                            <caption class="b3c-sr-only">Active truancy watch queue</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">School</th>
                                    <th scope="col" class="b3c-table-wide__num">Unexcused days</th>
                                    <th scope="col" class="b3c-table-wide__num">Absence rate</th>
                                    <th scope="col">Recommended tier</th>
                                    <th scope="col">Preferred language</th>
                                    <th scope="col"><span class="b3c-sr-only">Action</span></th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : watchQueue)
                                    <tr>
                                        <th scope="row" data-label="Student">
                                            <a href="/students/${row.studentId()}/attendance" data-pii-blur>${row.displayName()}</a>
                                            <span class="abt-cell-meta b3c-num" data-pii-blur>${row.sisId()} · Grade ${row.gradeLevel() != null ? row.gradeLevel() : "—"}</span>
                                        </th>
                                        <td data-label="School">${row.schoolName()}</td>
                                        <td class="b3c-table-wide__num b3c-num" data-label="Unexcused days">${row.unexcusedDays().toPlainString()}</td>
                                        <td class="b3c-table-wide__num b3c-num" data-label="Absence rate">
                                            ${row.absenceRatePct().toPlainString()}%
                                            @if (row.chronicFlag())
                                                <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "report")Chronic</span>
                                            @endif
                                        </td>
                                        <td data-label="Recommended tier">
                                            @if ("tier_3".equals(row.recommendedTier()) || "isd_referral".equals(row.recommendedTier()) || "chronic_10pct".equals(row.recommendedTier()))
                                                <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "report")${row.recommendedTier().replace('_', ' ')}</span>
                                            @elseif ("tier_2".equals(row.recommendedTier()))
                                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "warning")Tier 2</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--info">@template.layout.icon(name = "flag")Tier 1</span>
                                            @endif
                                        </td>
                                        <td data-label="Preferred language">
                                            <span class="b3c-chip">@template.layout.icon(name = "language")${row.preferredLanguage()}</span>
                                        </td>
                                        <td class="b3c-table-wide__actions" data-label="Action">
                                            <form method="post" action="/attendance/truancy/notices" class="abt-inline-form">
                                                @template.layout.csrf()
                                                <input type="hidden" name="studentId" value="${row.studentId()}">
                                                @if (activeYearId != null)<input type="hidden" name="schoolYearId" value="${activeYearId}">@endif
                                                @if (schoolFilter != null)<input type="hidden" name="schoolId" value="${schoolFilter}">@endif
                                                <input type="hidden" name="tier" value="${row.recommendedTier()}">
                                                <input type="hidden" name="languageCode" value="${row.preferredLanguage()}">
                                                <input type="hidden" name="deliveryChannel" value="print_letter">
                                                <button type="submit" class="app-button app-button--standard">
                                                    @template.layout.icon(name = "send")Issue notice (${row.preferredLanguage()})
                                                </button>
                                            </form>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box b3c-box--flush" id="abt-notices-table" aria-labelledby="abt-notices-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="abt-notices-title">@template.layout.icon(name = "history")Issued notices, conferences &amp; ISD referrals</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${notices.size()}</span> recorded</span>
                </div>
                @if (notices.isEmpty())
                    <p class="b3c-box__empty">No truancy notices match the current filter.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Issued truancy notices">
                        <table class="b3c-table-wide abt-stack">
                            <caption class="b3c-sr-only">Issued truancy notices</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Tier</th>
                                    <th scope="col" class="b3c-table-wide__num">Snapshot</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Conference</th>
                                    <th scope="col"><span class="b3c-sr-only">Actions</span></th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var n : notices)
                                    <tr>
                                        <th scope="row" data-label="Student">
                                            <a href="/students/${n.studentId()}/attendance" data-pii-blur>${n.studentDisplayName()}</a>
                                            <span class="abt-cell-meta b3c-num" data-pii-blur>${n.sisId()} · ${n.schoolName()}</span>
                                        </th>
                                        <td data-label="Tier">
                                            <span class="b3c-chip ${"tier_3".equals(n.tier()) || "isd_referral".equals(n.tier()) || "chronic_10pct".equals(n.tier()) ? "b3c-chip--alert" : ("tier_2".equals(n.tier()) ? "b3c-chip--warn" : "b3c-chip--info")}">${n.tier().replace('_', ' ')}</span>
                                            <span class="abt-cell-meta">${n.languageCode()}</span>
                                        </td>
                                        <td class="b3c-table-wide__num b3c-num" data-label="Snapshot">
                                            ${n.unexcusedDaysSnapshot().toPlainString()} unexc. · ${n.absenceRatePctSnapshot().toPlainString()}%
                                        </td>
                                        <td data-label="Status">
                                            @if ("resolved".equals(n.status()))
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check_circle")Resolved</span>
                                            @elseif ("referred_isd".equals(n.status()))
                                                <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "policy")Referred to ISD</span>
                                            @elseif ("conference_held".equals(n.status()))
                                                <span class="b3c-chip b3c-chip--info">@template.layout.icon(name = "event_note")Conference held</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "flag")Issued</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num" data-label="Conference">${n.conferenceDate() != null ? n.conferenceDate().toString() : "—"}</td>
                                        <td class="b3c-table-wide__actions" data-label="Actions">
                                            <a class="app-button app-button--text" href="/attendance/truancy/notices/${n.id()}/print?lang=${n.languageCode()}">@template.layout.icon(name = "article")Print (${n.languageCode()})</a>
                                            @if ("en".equals(n.languageCode()) || "es".equals(n.languageCode()))
                                                <a class="app-button app-button--text" href="/attendance/truancy/notices/${n.id()}/pdf">@template.layout.icon(name = "picture_as_pdf")PDF</a>
                                            @endif
                                            <a class="app-button app-button--text" href="/attendance/truancy/notices/${n.id()}/isd-referral-pdf">@template.layout.icon(name = "download")ISD Packet</a>
                                            <a class="app-button app-button--standard" href="/attendance/truancy?noticeId=${n.id()}#abt-case-drawer">@template.layout.icon(name = "event_note")Manage</a>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (selectedNotice != null)
                <div class="b3c-forms" id="abt-case-drawer">
                    <section class="b3c-box" aria-labelledby="abt-conf-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="abt-conf-title">@template.layout.icon(name = "event_note")Log parent conference</h2>
                            <span class="b3c-box__meta" data-pii-blur>${selectedNotice.studentDisplayName()} (${selectedNotice.sisId()})</span>
                        </div>
                        <form method="post" action="/attendance/truancy/notices/${selectedNotice.id()}/conference" class="abt-form-grid">
                            @template.layout.csrf()
                            @if (schoolFilter != null)<input type="hidden" name="schoolId" value="${schoolFilter}">@endif
                            @if (activeYearId != null)<input type="hidden" name="schoolYearId" value="${activeYearId}">@endif
                            <div class="app-field abt-form-grid__full">
                                <label class="app-field__label" for="abt-conf-date">Conference date</label>
                                <input id="abt-conf-date" name="conferenceDate" type="date" class="app-field__input" value="${selectedNotice.conferenceDate() != null ? selectedNotice.conferenceDate().toString() : today}" required>
                            </div>
                            <div class="app-field abt-form-grid__full">
                                <label class="app-field__label" for="abt-conf-notes">Conference notes and attendance plan</label>
                                <textarea id="abt-conf-notes" name="conferenceNotes" class="app-field__input app-field__input--multiline" rows="4" maxlength="2000">${selectedNotice.conferenceNotes() != null ? selectedNotice.conferenceNotes() : ""}</textarea>
                            </div>
                            <div class="abt-form-actions">
                                <button type="submit" class="app-button app-button--main">
                                    @template.layout.icon(name = "save")Save conference log
                                </button>
                            </div>
                        </form>
                    </section>

                    <section class="b3c-box" aria-labelledby="abt-status-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="abt-status-title">@template.layout.icon(name = "policy")Notice status &amp; ISD referral packet</h2>
                        </div>
                        <dl class="abt-kv">
                            <dt>Notice</dt>
                            <dd class="b3c-num">#${selectedNotice.id()} · ${selectedNotice.tier().replace('_', ' ')}</dd>
                            <dt>Current status</dt>
                            <dd>${selectedNotice.status().replace('_', ' ')}</dd>
                            <dt>Multilingual print</dt>
                            <dd class="abt-lang-links">
                                <a class="app-button app-button--text" href="/attendance/truancy/notices/${selectedNotice.id()}/print?lang=en">English</a>
                                <a class="app-button app-button--text" href="/attendance/truancy/notices/${selectedNotice.id()}/print?lang=es">Español</a>
                                <a class="app-button app-button--text" href="/attendance/truancy/notices/${selectedNotice.id()}/print?lang=ar">العربية</a>
                                <a class="app-button app-button--text" href="/attendance/truancy/notices/${selectedNotice.id()}/print?lang=bn">বাংলা</a>
                            </dd>
                            @if (selectedNotice.referralPacketSha256() != null)
                                <dt>Referral packet SHA-256</dt>
                                <dd><code class="app-code">${selectedNotice.referralPacketSha256().substring(0, 16)}…</code></dd>
                            @endif
                        </dl>

                        <form method="post" action="/attendance/truancy/notices/${selectedNotice.id()}/status" class="abt-form-grid">
                            @template.layout.csrf()
                            @if (schoolFilter != null)<input type="hidden" name="schoolId" value="${schoolFilter}">@endif
                            @if (activeYearId != null)<input type="hidden" name="schoolYearId" value="${activeYearId}">@endif
                            <div class="app-field abt-form-grid__full">
                                <label class="app-field__label" for="abt-next-status">Update status</label>
                                <select id="abt-next-status" name="status" class="app-field__select">
                                    <option value="conference_held" selected="${"conference_held".equals(selectedNotice.status())}">Conference held</option>
                                    <option value="referred_isd" selected="${"referred_isd".equals(selectedNotice.status())}">Referred to county ISD</option>
                                    <option value="resolved" selected="${"resolved".equals(selectedNotice.status())}">Resolved</option>
                                </select>
                            </div>
                            <div class="abt-form-actions">
                                <a class="app-button app-button--standard" href="/attendance/truancy/notices/${selectedNotice.id()}/isd-referral-pdf?markReferred=true">
                                    @template.layout.icon(name = "download")Generate &amp; mark ISD referral PDF
                                </a>
                                <button type="submit" class="app-button app-button--danger">Update status</button>
                            </div>
                        </form>
                    </section>
                </div>
            @endif

            <details class="b3c-details" open="${openPolicyPanel}">
                <summary>@template.layout.icon(name = "admin_panel_settings")District truancy &amp; chronic absenteeism policy</summary>
                <div class="b3c-details__body">
                    @if (canEditPolicy)
                        <form method="post" action="/attendance/truancy/policy" class="abt-form-grid">
                            @template.layout.csrf()
                            <div class="app-field">
                                <label class="app-field__label" for="abt-t1">Tier 1 unexcused days</label>
                                <input id="abt-t1" name="tier1UnexcusedDays" type="number" step="0.5" min="0.5" max="360" class="app-field__input b3c-num" value="${policy.tier1UnexcusedDays().toPlainString()}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="abt-t2">Tier 2 unexcused days</label>
                                <input id="abt-t2" name="tier2UnexcusedDays" type="number" step="0.5" min="1" max="362" class="app-field__input b3c-num" value="${policy.tier2UnexcusedDays().toPlainString()}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="abt-t3">Tier 3 unexcused days</label>
                                <input id="abt-t3" name="tier3UnexcusedDays" type="number" step="0.5" min="1.5" max="365" class="app-field__input b3c-num" value="${policy.tier3UnexcusedDays().toPlainString()}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="abt-chronic">Chronic absenteeism threshold (%)</label>
                                <input id="abt-chronic" name="chronicAbsenteeismPct" type="number" step="0.5" min="1" max="100" class="app-field__input b3c-num" value="${policy.chronicAbsenteeismPct().toPlainString()}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="abt-min-days">Minimum enrolled days for chronic flag</label>
                                <input id="abt-min-days" name="minEnrolledDays" type="number" min="1" max="365" class="app-field__input b3c-num" value="${policy.minEnrolledDays()}" required>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="abt-fallback-lang">Fallback notice language</label>
                                <select id="abt-fallback-lang" name="noticeLanguageFallback" class="app-field__select">
                                    <option value="en" selected="${"en".equals(policy.noticeLanguageFallback())}">English (en)</option>
                                    <option value="es" selected="${"es".equals(policy.noticeLanguageFallback())}">Español (es)</option>
                                    <option value="ar" selected="${"ar".equals(policy.noticeLanguageFallback())}">العربية (ar)</option>
                                    <option value="bn" selected="${"bn".equals(policy.noticeLanguageFallback())}">বাংলা (bn)</option>
                                </select>
                            </div>
                            <div class="abt-form-actions">
                                <button type="submit" class="app-button app-button--main">
                                    @template.layout.icon(name = "save")Save truancy policy
                                </button>
                            </div>
                        </form>
                    @else
                        <dl class="abt-kv">
                            <dt>Tier 1 / Tier 2 / Tier 3</dt>
                            <dd class="b3c-num">${policy.tier1UnexcusedDays().toPlainString()} / ${policy.tier2UnexcusedDays().toPlainString()} / ${policy.tier3UnexcusedDays().toPlainString()} unexcused days</dd>
                            <dt>Chronic absenteeism</dt>
                            <dd class="b3c-num">&gt;=${policy.chronicAbsenteeismPct().toPlainString()}% (minimum ${policy.minEnrolledDays()} enrolled days)</dd>
                            <dt>Fallback notice language</dt>
                            <dd>${policy.noticeLanguageFallback()}</dd>
                        </dl>
                    @endif
                </div>
            </details>
        </div>
    `
)
