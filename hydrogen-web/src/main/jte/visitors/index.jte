@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.visitors.VisitorModels.DeskMetrics
@import org.hydrogen.domain.visitors.VisitorModels.StudentLogRow
@import org.hydrogen.domain.visitors.VisitorModels.StudentOption
@import org.hydrogen.domain.visitors.VisitorModels.VisitorRow
@import org.hydrogen.domain.visitors.VisitorModels.WatchlistRow
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskMetrics metrics
@param List<VisitorRow> inBuilding
@param List<VisitorRow> flagged
@param List<StudentLogRow> studentLogs
@param List<WatchlistRow> watchlist
@param boolean canManageWatchlist
@param boolean canAdminDistrict
@param List<SchoolOption> schools
@param List<SchoolOption> adminSchools
@param List<StudentOption> students
@param Map<String, String> visitorTypes
@param Map<String, String> alertCategories
@param Map<String, String> directions
@param Map<String, String> reasons
@param String todayIso
@param String notice = null
@param String error = null
@param String alert = null
@template.layout.b3c_shell(
    pageTitle = "Visitors",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Visitors",
    heading = "Visitors",
    stepper = @`<span class="b3c-list-meta">Front Desk · visitor check-in, building roster, and student sign-in / sign-out</span>`,
    extraCss = "/css/students.css,/css/visitors.css",
    main = @`
        <div class="vis-page">
            @if (notice != null && !notice.isBlank())
                <div class="sx-notice" role="status">${notice}</div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="sx-problems" role="alert">${error}</div>
            @endif
            @if (alert != null && !alert.isBlank())
                <div class="vis-banner vis-banner--red" role="alert">
                    <p class="vis-banner__title">Front Desk alert</p>
                    <p>${alert}</p>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Front Desk metrics">
                <div>
                    <dt>Currently in building</dt>
                    <dd class="b3c-num">${metrics.inBuilding()}</dd>
                </div>
                <div class="${metrics.flaggedAlerts() > 0 ? "vis-fig--danger" : "vis-fig--ok"}">
                    <dt>Flagged alerts</dt>
                    <dd class="b3c-num">${metrics.flaggedAlerts()}</dd>
                </div>
                <div class="${metrics.lateArrivalsToday() > 0 ? "vis-fig--warn" : ""}">
                    <dt>Late arrivals today</dt>
                    <dd class="b3c-num">${metrics.lateArrivalsToday()}</dd>
                </div>
                <div>
                    <dt>Early dismissals today</dt>
                    <dd class="b3c-num">${metrics.earlyDismissalsToday()}</dd>
                </div>
            </dl>

            @if (!flagged.isEmpty())
                <section class="b3c-box" aria-labelledby="vis-flagged-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="vis-flagged-title">Flagged visitors awaiting review</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${flagged.size()}</span> pending</span>
                    </div>
                    <div class="vis-alert-list">
                        @for (var f : flagged)
                            <article class="vis-alert-card">
                                <div class="vis-alert-card__head">
                                    <p class="vis-banner__title">
                                        <span data-pii-blur="true">${f.displayName()}</span>
                                        · ${f.typeLabel()} · ${f.alertLabel()}
                                    </p>
                                    <p>${f.statusLabel()} at ${f.schoolName()}. Do not admit until an administrator has reviewed this alert.</p>
                                </div>
                                <div class="vis-alert-card__body">
                                    <form method="post" action="/visitors/${f.id()}/resolve" class="vis-alert-card__form">
                                        @template.layout.csrf()
                                        <div class="app-field">
                                            <label class="app-field__label" for="vis-note-${f.id()}">Review note (optional)</label>
                                            <input class="app-field__input" id="vis-note-${f.id()}" type="text" name="note" maxlength="400">
                                        </div>
                                        <button type="submit" name="decision" value="clear" class="app-button app-button--standard">Clear: false positive</button>
                                        <button type="submit" name="decision" value="deny" class="app-button app-button--main app-button--danger">Deny entry</button>
                                    </form>
                                </div>
                            </article>
                        @endfor
                    </div>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="vis-roster-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="vis-roster-title">Who's in the building</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${inBuilding.size()}</span> visitor(s) signed in</span>
                </div>
                @if (inBuilding.isEmpty())
                    <p class="b3c-box__empty">No visitors are currently signed in.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Active visitors table">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Visitors currently in the building</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Badge</th>
                                    <th scope="col">Visitor</th>
                                    <th scope="col">Type</th>
                                    <th scope="col">Destination / host</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">Signed in</th>
                                    <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var v : inBuilding)
                                    <tr>
                                        <td class="b3c-num">${v.badgeCode()}</td>
                                        <td>
                                            <strong data-pii-blur="true">${v.displayName()}</strong>
                                            @if (v.organization() != null)
                                                <span class="b3c-quiet"> · <span data-pii-blur="true">${v.organization()}</span></span>
                                            @endif
                                        </td>
                                        <td>${v.typeLabel()}</td>
                                        <td>
                                            ${v.destination() != null ? v.destination() : "—"}
                                            @if (v.hostStaffName() != null)
                                                <span class="b3c-quiet"> · ${v.hostStaffName()}</span>
                                            @endif
                                        </td>
                                        <td>
                                            @if (v.studentName() != null)
                                                @if (v.studentId() != null)
                                                    <a href="/students/${v.studentId()}/record" data-pii-blur="true">${v.studentName()}</a>
                                                @else
                                                    <span data-pii-blur="true">${v.studentName()}</span>
                                                @endif
                                            @else
                                                —
                                            @endif
                                        </td>
                                        <td class="b3c-num">${v.checkedInClock()}</td>
                                        <td class="b3c-table-wide__actions">
                                            <form method="post" action="/visitors/${v.id()}/check-out" class="vis-inline-form">
                                                @template.layout.csrf()
                                                <button type="submit" class="app-button app-button--standard">Sign out</button>
                                                <a class="app-button app-button--text" href="/visitors/${v.id()}/badge">Print badge</a>
                                            </form>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <div class="vis-columns">
                <section class="b3c-box" aria-labelledby="vis-checkin-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="vis-checkin-title">Visitor check-in</h2>
                        <span class="b3c-box__meta">Screened against the watchlist and custody flags</span>
                    </div>
                    <form method="post" action="/visitors/check-in" class="vis-form-grid">
                        @template.layout.csrf()
                        <div class="sx-field">
                            <label for="vis-school">School</label>
                            <select id="vis-school" name="schoolId" required>
                                @for (var sc : schools)
                                    <option value="${sc.id()}">${sc.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="vis-type">Visitor type</label>
                            <select id="vis-type" name="visitorType" required>
                                @for (var t : visitorTypes.entrySet())
                                    <option value="${t.getKey()}">${t.getValue()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="vis-first">First name</label>
                            <input id="vis-first" type="text" name="firstName" maxlength="100" required autocomplete="off">
                        </div>
                        <div class="sx-field">
                            <label for="vis-last">Last name</label>
                            <input id="vis-last" type="text" name="lastName" maxlength="100" required autocomplete="off">
                        </div>
                        <div class="sx-field">
                            <label for="vis-org">Organization (optional)</label>
                            <input id="vis-org" type="text" name="organization" maxlength="200">
                        </div>
                        <div class="sx-field">
                            <label for="vis-dest">Destination</label>
                            <input id="vis-dest" type="text" name="destination" maxlength="200" placeholder="Room or department">
                        </div>
                        <div class="sx-field">
                            <label for="vis-host">Host staff member</label>
                            <input id="vis-host" type="text" name="hostStaffName" maxlength="200">
                        </div>
                        <div class="sx-field" data-student-picker data-school-filter="#vis-school" data-picker-placeholder="Search by student name or Local ID">
                            <label for="vis-student">Visiting student (optional)</label>
                            <select id="vis-student" name="studentId" data-pii-blur="true">
                                <option value="">None</option>
                                @for (var st : students)
                                    <option value="${st.id()}" data-school-id="${st.schoolId()}">${st.displayName()} · ${st.sisId()}@if (st.gradeLevel() != null) · Gr ${st.gradeLevel()}@endif</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field vis-form-grid__full">
                            <label for="vis-notes">Notes (optional)</label>
                            <input id="vis-notes" type="text" name="notes" maxlength="1000">
                        </div>
                        <div class="sx-actions vis-form-grid__full">
                            <button type="submit" class="app-button app-button--main">Screen and check in</button>
                        </div>
                    </form>
                </section>

                <section class="b3c-box" aria-labelledby="vis-student-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="vis-student-title">Student late arrival / early dismissal</h2>
                        <span class="b3c-box__meta">Updates attendance marks</span>
                    </div>
                    <form method="post" action="/visitors/student-log" class="vis-form-grid">
                        @template.layout.csrf()
                        <div class="sx-field">
                            <label for="vis-log-school">School</label>
                            <select id="vis-log-school" name="schoolId" required>
                                @for (var sc : schools)
                                    <option value="${sc.id()}">${sc.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field" data-student-picker data-school-filter="#vis-log-school" data-picker-placeholder="Search by student name or Local ID">
                            <label for="vis-log-student">Student</label>
                            <select id="vis-log-student" name="studentId" required data-pii-blur="true">
                                <option value="">Choose a student</option>
                                @for (var st : students)
                                    <option value="${st.id()}" data-school-id="${st.schoolId()}">${st.displayName()} · ${st.sisId()}@if (st.gradeLevel() != null) · Gr ${st.gradeLevel()}@endif</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="vis-log-direction">Direction</label>
                            <select id="vis-log-direction" name="direction" required>
                                @for (var d : directions.entrySet())
                                    <option value="${d.getKey()}">${d.getValue()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="vis-log-reason">Reason</label>
                            <select id="vis-log-reason" name="reasonCode" required>
                                @for (var r : reasons.entrySet())
                                    <option value="${r.getKey()}">${r.getValue()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="vis-log-time">Time (optional, HH:mm)</label>
                            <input id="vis-log-time" class="b3c-num" type="time" name="effectiveTime">
                        </div>
                        <div class="sx-field">
                            <label for="vis-log-pickup">Pickup person (early dismissal)</label>
                            <input id="vis-log-pickup" type="text" name="pickupPersonName" maxlength="200" autocomplete="off">
                        </div>
                        <div class="vis-form-grid__full vis-checks">
                            <label class="app-check" for="vis-log-id-verified">
                                <input class="app-check__input" id="vis-log-id-verified" type="checkbox" name="pickupIdVerified" value="true">
                                <span>Photo ID checked at the Front Desk</span>
                            </label>
                        </div>
                        <div class="sx-field vis-form-grid__full">
                            <label for="vis-log-override">Override note (only if the pickup person is not on file)</label>
                            <input id="vis-log-override" type="text" name="overrideNote" maxlength="500">
                        </div>
                        <div class="sx-actions vis-form-grid__full">
                            <button type="submit" class="app-button app-button--main">Record sign-in / sign-out</button>
                        </div>
                    </form>
                </section>
            </div>

            <section class="b3c-box b3c-box--flush" aria-labelledby="vis-log-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="vis-log-title">Student sign-in / sign-out today</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${studentLogs.size()}</span> entr${studentLogs.size() == 1 ? "y" : "ies"}</span>
                </div>
                @if (studentLogs.isEmpty())
                    <p class="b3c-box__empty">No late arrivals or early dismissals recorded today.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Student sign-in and sign-out table">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Student late arrivals and early dismissals today</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Time</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">Direction</th>
                                    <th scope="col">Reason</th>
                                    <th scope="col">Pickup</th>
                                    <th scope="col">Attendance</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var l : studentLogs)
                                    <tr>
                                        <td class="b3c-num">${l.recordedClock()}</td>
                                        <td><a href="/students/${l.studentId()}/record" data-pii-blur="true">${l.studentName()}</a></td>
                                        <td><span class="b3c-chip">${l.directionLabel()}</span></td>
                                        <td>${l.reasonLabel()}</td>
                                        <td>
                                            @if (l.pickupPersonName() != null)
                                                <span data-pii-blur="true">${l.pickupPersonName()}</span>
                                                @if (l.pickupIdVerified())
                                                    <span class="b3c-chip b3c-chip--ok">ID checked</span>
                                                @endif
                                                @if (l.overrideNote() != null)
                                                    <span class="b3c-chip b3c-chip--warn">Override</span>
                                                @endif
                                            @else
                                                —
                                            @endif
                                        </td>
                                        <td>${l.attendanceSynced() ? "Synced" : "Not synced"}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (canManageWatchlist)
                <section class="b3c-box" aria-labelledby="vis-watch-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="vis-watch-title">Watchlist (administrators only)</h2>
                        <span class="b3c-box__meta">Never record ID numbers here</span>
                    </div>
                    <form method="post" action="/visitors/watchlist" class="vis-form-grid">
                        @template.layout.csrf()
                        <div class="sx-field">
                            <label for="vis-w-school">Applies to</label>
                            <select id="vis-w-school" name="schoolId">
                                @if (canAdminDistrict)
                                    <option value="">All schools (district-wide)</option>
                                @endif
                                @for (var sc : adminSchools)
                                    <option value="${sc.id()}">${sc.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="vis-w-category">Alert category</label>
                            <select id="vis-w-category" name="alertCategory" required>
                                @for (var c : alertCategories.entrySet())
                                    <option value="${c.getKey()}">${c.getValue()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="vis-w-first">First name</label>
                            <input id="vis-w-first" type="text" name="firstName" maxlength="100" required autocomplete="off">
                        </div>
                        <div class="sx-field">
                            <label for="vis-w-last">Last name</label>
                            <input id="vis-w-last" type="text" name="lastName" maxlength="100" required autocomplete="off">
                        </div>
                        <div class="sx-field">
                            <label for="vis-w-birth">Birth date (optional)</label>
                            <input id="vis-w-birth" class="b3c-num" type="date" name="birthDate" data-pii-blur="true">
                        </div>
                        <div class="sx-field">
                            <label for="vis-w-effective">Effective on</label>
                            <input id="vis-w-effective" class="b3c-num" type="date" name="effectiveOn" value="${todayIso}">
                        </div>
                        <div class="sx-field">
                            <label for="vis-w-expires">Expires on (optional)</label>
                            <input id="vis-w-expires" class="b3c-num" type="date" name="expiresOn">
                        </div>
                        <div class="sx-field">
                            <label for="vis-w-notes">Notes</label>
                            <input id="vis-w-notes" type="text" name="notes" maxlength="1000">
                        </div>
                        <div class="sx-actions vis-form-grid__full">
                            <button type="submit" class="app-button app-button--main">Add to watchlist</button>
                        </div>
                    </form>
                    @if (watchlist.isEmpty())
                        <p class="b3c-box__empty">The watchlist is empty.</p>
                    @else
                        <div class="b3c-box__scroll vis-watchlist-table" tabindex="0" role="region" aria-label="Watchlist table">
                            <table class="b3c-table-wide">
                                <caption class="b3c-sr-only">Visitor watchlist entries</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Person</th>
                                        <th scope="col">Category</th>
                                        <th scope="col">Applies to</th>
                                        <th scope="col">Effective</th>
                                        <th scope="col">Status</th>
                                        <th scope="col">Notes</th>
                                        <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var w : watchlist)
                                        <tr>
                                            <td><span data-pii-blur="true">${w.displayName()}</span></td>
                                            <td><span class="b3c-chip b3c-chip--warn">${w.categoryLabel()}</span></td>
                                            <td>${w.scopeLabel()}</td>
                                            <td class="b3c-num">${w.effectiveOn().toString()}${w.expiresOn() != null ? " to " + w.expiresOn().toString() : ""}</td>
                                            <td>${w.active() ? "Active" : "Inactive"}</td>
                                            <td><span data-pii-blur="true">${w.notes() != null ? w.notes() : "—"}</span></td>
                                            <td class="b3c-table-wide__actions">
                                                @if (w.active())
                                                    <form method="post" action="/visitors/watchlist/${w.id()}/deactivate" class="vis-inline-form">
                                                        @template.layout.csrf()
                                                        <button type="submit" class="app-button app-button--danger app-button--text">Deactivate</button>
                                                    </form>
                                                @endif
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
        <script src="/js/student_picker.js" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
    `
)
