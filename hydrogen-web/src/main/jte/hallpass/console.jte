@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.hallpass.HallPassModels.ActivePassView
@import org.hydrogen.domain.hallpass.HallPassModels.CampusFreezeState
@import org.hydrogen.domain.hallpass.HallPassModels.DestinationOccupancyRow
@import org.hydrogen.domain.hallpass.HallPassModels.HallPassAccess
@import org.hydrogen.web.hallpass.HallPassController
@import org.hydrogen.web.hallpass.HallPassController.SectionChoice
@import org.hydrogen.web.hallpass.HallPassController.StudentChoice
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param HallPassAccess access
@param List<ActivePassView> activePasses
@param List<DestinationOccupancyRow> destinations
@param CampusFreezeState freezeState
@param List<StudentChoice> students
@param List<SectionChoice> sections
@param long overdueCount
@param long clinicCount
@param long atCapCount
@param String notice = null
@param String error = null
@param String unavailable = null
!{boolean frozen = freezeState != null && freezeState.active();}
!{List<DestinationOccupancyRow> activeDestinations = destinations.stream().filter(DestinationOccupancyRow::active).toList();}
@template.layout.b3c_shell(
    pageTitle = "Digital Hall Pass",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Hall Pass",
    heading = "Digital Hall Pass",
    stepper = @`<span class="b3c-list-meta">Live hallway ledger · <b class="b3c-num">${activePasses.size()}</b> active · <b class="b3c-num">${destinations.size()}</b> destinations</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/hall-pass/kiosk?schoolId=${selectedSchoolId}">Open classroom kiosk</a>`,
    pivots = @`@template.hallpass.pivots(
        current = "console",
        selectedSchoolId = selectedSchoolId,
        canUseConsole = true,
        canManageDestinations = access.canManageDestinations(),
        canManageGuards = access.canManageEncounterGuards()
    )`,
    extraCss = "/css/students.css,/css/hallpass.css",
    main = @`
        <div class="hp-page">
            @if (frozen)
                <section class="hp-freeze-banner" role="alert" aria-live="assertive">
                    <div class="hp-freeze-banner__body">
                        <p class="hp-freeze-banner__eyebrow">Campus Pass Freeze Active · ${HallPassController.freezeKindLabel(freezeState.freezeKind())}</p>
                        <h2 class="hp-freeze-banner__title">All new hall passes are paused for ${schoolName}</h2>
                        <p class="hp-freeze-banner__meta">
                            @if (freezeState.reason() != null && !freezeState.reason().isBlank())
                                ${freezeState.reason()} ·
                            @endif
                            Activated at <span class="b3c-num">${HallPassController.formatClock(freezeState.activatedAt())}</span>.
                            Use the highlighted active hallway roster below for hall-sweep check-in.
                        </p>
                    </div>
                    @if (access.canFreezeCampus())
                        <div class="hp-freeze-banner__actions">
                            <form method="post" action="/hall-pass/freeze/lift" class="hp-inline-form">
                                @template.layout.csrf()
                                <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                <button type="submit" class="app-button app-button--standard">Lift campus freeze</button>
                            </form>
                        </div>
                    @endif
                </section>
            @endif

            @if (notice != null && !notice.isBlank())
                <div class="hp-banner hp-banner--ok" role="status">
                    <div class="hp-banner__body"><p class="hp-banner__title">${notice}</p></div>
                </div>
            @endif
            @if (unavailable != null && !unavailable.isBlank())
                <div class="hp-banner hp-banner--neutral" role="status">
                    <div class="hp-banner__body"><p class="hp-banner__title">${unavailable}</p></div>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="hp-banner hp-banner--danger" role="alert">
                    <div class="hp-banner__body"><p class="hp-banner__title">${error}</p></div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Hall pass summary">
                <div class="${frozen ? "hp-fig--danger" : "hp-fig--accent"}">
                    <dt>Currently in hallways</dt>
                    <dd class="b3c-num">${activePasses.size()}</dd>
                    <dd class="hp-fig__sub">${frozen ? "Hall-sweep check-in active" : "Active building passes"}</dd>
                </div>
                <div class="${overdueCount > 0 ? "hp-fig--danger" : "hp-fig--ok"}">
                    <dt>Overdue passes</dt>
                    <dd class="b3c-num" data-hp-overdue-count="true">${overdueCount}</dd>
                    <dd class="hp-fig__sub">Past expected return time</dd>
                </div>
                <div class="${clinicCount > 0 ? "hp-fig--warn" : ""}">
                    <dt>Health Room E-Passes</dt>
                    <dd class="b3c-num">${clinicCount}</dd>
                    <dd class="hp-fig__sub">En route or checked in</dd>
                </div>
                <div class="${atCapCount > 0 ? "hp-fig--warn" : "hp-fig--ok"}">
                    <dt>Destinations at cap</dt>
                    <dd class="b3c-num">${atCapCount}</dd>
                    <dd class="hp-fig__sub">Of <span class="b3c-num">${activeDestinations.size()}</span> active</dd>
                </div>
            </dl>

            @if (schools.size() > 1)
                <form class="b3c-filter" method="get" action="/hall-pass">
                    <div class="app-field hp-filter-field">
                        <label class="app-field__label" for="hp-school-filter">Building</label>
                        <select class="app-field__select" id="hp-school-filter" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <button type="submit" class="app-button app-button--standard">Switch building</button>
                </form>
            @endif

            <div class="hp-columns">
                @if (access.canIssue())
                    <section class="b3c-box" aria-labelledby="hp-issue-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="hp-issue-title">1-tap issue hall pass</h2>
                            <span class="b3c-box__meta">${frozen ? "Paused by freeze" : "Select student, tap destination"}</span>
                        </div>
                        @if (activeDestinations.isEmpty())
                            <p class="b3c-box__empty">No active hall pass destinations are configured for this building yet.</p>
                        @else
                            <form class="hp-form-grid" method="post" action="/hall-pass/issue">
                                @template.layout.csrf()
                                <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                <input type="hidden" name="initiatedByRole" value="teacher">

                                <div class="app-field">
                                    <label class="app-field__label" for="hp-student-search">Filter student list</label>
                                    <input class="app-field__input" id="hp-student-search" type="search"
                                           placeholder="Name or student ID" autocomplete="off"
                                           data-hp-student-filter="true" disabled="${frozen}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="hp-student-sis">Or enter Student ID</label>
                                    <input class="app-field__input b3c-num" id="hp-student-sis" type="text" name="sisId"
                                           maxlength="64" autocomplete="off" disabled="${frozen}">
                                </div>
                                <div class="app-field hp-form-grid__full">
                                    <label class="app-field__label" for="hp-student-select">Student</label>
                                    <select class="app-field__select" id="hp-student-select" name="studentId"
                                            data-hp-student-select="true" disabled="${frozen}">
                                        <option value="">Select a student…</option>
                                        @for (var st : students)
                                            <option value="${st.id()}" data-search="${st.displayName()} ${st.sisId()} ${st.gradeLevel()}">${st.displayName()} · ${st.sisId()}${st.gradeLevel() != null && !st.gradeLevel().isBlank() ? " · Gr " + st.gradeLevel() : ""}</option>
                                        @endfor
                                    </select>
                                </div>
                                @if (!sections.isEmpty())
                                    <div class="app-field">
                                        <label class="app-field__label" for="hp-origin-section">Classroom section (optional)</label>
                                        <select class="app-field__select" id="hp-origin-section" name="originSectionId" disabled="${frozen}">
                                            <option value="">No specific section</option>
                                            @for (var sec : sections)
                                                <option value="${sec.id()}">${sec.label()}</option>
                                            @endfor
                                        </select>
                                    </div>
                                @endif
                                <div class="app-field">
                                    <label class="app-field__label" for="hp-origin-room">Origin room (optional)</label>
                                    <input class="app-field__input" id="hp-origin-room" type="text" name="originRoom"
                                           maxlength="40" placeholder="e.g. Room 204" disabled="${frozen}">
                                </div>

                                <div class="hp-form-grid__full">
                                    <p class="app-field__label">Tap destination to issue pass</p>
                                    <div class="hp-quick-dests">
                                        @for (var d : activeDestinations)
                                            !{boolean blocked = frozen || d.atCapacity();}
                                            <button type="submit" name="destinationId" value="${d.id()}"
                                                    class="hp-quick-dest${d.atCapacity() ? " hp-quick-dest--full" : ""}"
                                                    disabled="${blocked}">
                                                <span class="hp-quick-dest__name">${d.name()}</span>
                                                <span class="hp-quick-dest__meta">
                                                    ${d.activeCount()}/${d.maxConcurrentOccupancy()} out · ${d.maxDurationMinutes()} min${d.isClinicHandoff() ? " · Clinic E-Pass" : ""}${d.atCapacity() ? " · Full" : ""}
                                                </span>
                                            </button>
                                        @endfor
                                    </div>
                                </div>
                            </form>
                        @endif
                    </section>
                @endif

                <section class="b3c-box" aria-labelledby="hp-occupancy-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="hp-occupancy-title">Live destination occupancy</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${activeDestinations.size()}</span> active</span>
                    </div>
                    @if (activeDestinations.isEmpty())
                        <p class="b3c-box__empty">No active destinations found for this building.</p>
                    @else
                        <div class="hp-dest-grid">
                            @for (var d : activeDestinations)
                                !{int pctBucket = HallPassController.occupancyBucket(d.activeCount(), d.maxConcurrentOccupancy());}
                                !{boolean isFull = d.atCapacity();}
                                !{boolean isWarn = !isFull && pctBucket >= 75;}
                                <article class="hp-dest-card${isFull ? " hp-dest-card--full" : (isWarn ? " hp-dest-card--warn" : "")}">
                                    <div class="hp-dest-card__head">
                                        <h3 class="hp-dest-card__name">${d.name()}</h3>
                                        <span class="hp-dest-card__count b3c-num">${d.activeCount()} / ${d.maxConcurrentOccupancy()}</span>
                                    </div>
                                    <div class="hp-meter${isFull ? " hp-meter--full" : (isWarn ? " hp-meter--warn" : "")}"
                                         role="progressbar" aria-label="${d.name()} occupancy"
                                         aria-valuemin="0" aria-valuemax="${d.maxConcurrentOccupancy()}" aria-valuenow="${d.activeCount()}">
                                        <div class="hp-meter__fill hp-pct--${pctBucket}"></div>
                                    </div>
                                    <div class="hp-dest-card__meta">
                                        <span>${HallPassController.categoryLabel(d.category())}</span>
                                        <span>· <span class="b3c-num">${d.maxDurationMinutes()}</span> min limit</span>
                                        @if (d.isClinicHandoff())
                                            <span class="b3c-chip">Clinic E-Pass</span>
                                        @endif
                                        @if (isFull)
                                            <span class="b3c-chip b3c-chip--alert">At capacity</span>
                                        @endif
                                    </div>
                                </article>
                            @endfor
                        </div>
                    @endif
                </section>
            </div>

            <section class="b3c-box b3c-box--flush" aria-labelledby="hp-active-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="hp-active-title">Active passes in ${schoolName}</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${activePasses.size()}</span> currently out</span>
                </div>
                @if (activePasses.isEmpty())
                    <p class="b3c-box__empty">No students are currently out on a hall pass.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Active hall passes">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Students currently out on hall passes</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Origin</th>
                                    <th scope="col">Destination</th>
                                    <th scope="col">Issued</th>
                                    <th scope="col">Timer</th>
                                    <th scope="col">Status</th>
                                    <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var p : activePasses)
                                    !{boolean overdue = p.isOverdue();}
                                    !{boolean warn = !overdue && p.remainingSeconds() <= 120;}
                                    !{String clinicLabel = p.neutralClinicStatusLabel();}
                                    <tr data-hp-pass-row="true" class="${overdue ? "hp-row--overdue" : (frozen ? "hp-row--frozen" : "")}">
                                        <td>
                                            <a href="/students/${p.studentId()}/record" data-pii-blur="true"><strong>${p.studentName()}</strong></a>
                                            @if (p.studentSisId() != null && !p.studentSisId().isBlank())
                                                <span class="b3c-quiet"> · <span class="b3c-num" data-pii-blur="true">${p.studentSisId()}</span></span>
                                            @endif
                                        </td>
                                        <td>${p.originRoom() != null && !p.originRoom().isBlank() ? p.originRoom() : "—"}</td>
                                        <td>
                                            <span>${p.destinationName()}</span>
                                            @if (clinicLabel != null && !clinicLabel.isBlank())
                                                <div>
                                                    <span class="hp-clinic-tag${"arrived_clinic".equals(p.clinicArrivalStatus()) ? " hp-clinic-tag--arrived" : ""}">${clinicLabel}</span>
                                                </div>
                                            @endif
                                        </td>
                                        <td class="b3c-num">${HallPassController.formatClock(p.issuedAt())}</td>
                                        <td>
                                            <span class="hp-timer ${overdue ? "hp-timer--overdue" : (warn ? "hp-timer--warn" : "hp-timer--ok")}"
                                                  data-expected-return-epoch="${p.expectedReturnAt() != null ? p.expectedReturnAt().getEpochSecond() : 0L}">
                                                ${HallPassController.formatRemaining(p.remainingSeconds())}
                                            </span>
                                        </td>
                                        <td>
                                            <span class="b3c-chip ${overdue ? "b3c-chip--alert" : "b3c-chip--ok"}"
                                                  data-hp-status-chip="true"
                                                  data-hp-status="${overdue ? "overdue" : p.status()}">
                                                ${overdue ? "Overdue" : "Active"}
                                            </span>
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            <form method="post" action="/hall-pass/${p.id()}/return" class="hp-inline-form">
                                                @template.layout.csrf()
                                                <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                                <button type="submit" class="app-button app-button--main">Return</button>
                                            </form>
                                            <form method="post" action="/hall-pass/${p.id()}/cancel" class="hp-inline-form">
                                                @template.layout.csrf()
                                                <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                                <button type="submit" class="app-button app-button--standard">Cancel</button>
                                            </form>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (access.canFreezeCampus())
                <section class="b3c-box" aria-labelledby="hp-freeze-control-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="hp-freeze-control-title">Campus-wide pass freeze</h2>
                        <span class="b3c-box__meta">${frozen ? "Active" : "Inactive"}</span>
                    </div>
                    @if (frozen)
                        <p class="b3c-quiet">A campus pass freeze is currently active for ${schoolName}. Lift the freeze to restore classroom, kiosk, and student portal pass issuance.</p>
                        <form method="post" action="/hall-pass/freeze/lift" class="hp-inline-form">
                            @template.layout.csrf()
                            <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                            <button type="submit" class="app-button app-button--main">Lift campus freeze</button>
                        </form>
                    @else
                        <form class="hp-freeze-panel" method="post" action="/hall-pass/freeze">
                            @template.layout.csrf()
                            <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                            <div class="app-field">
                                <label class="app-field__label" for="hp-freeze-kind">Freeze mode</label>
                                <select class="app-field__select" id="hp-freeze-kind" name="freezeKind" required>
                                    <option value="hold">Hold in Place</option>
                                    <option value="lockdown">Lockdown</option>
                                    <option value="shelter">Shelter</option>
                                    <option value="testing">Testing Quiet Hold</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="hp-freeze-reason">Reason (optional)</label>
                                <input class="app-field__input" id="hp-freeze-reason" type="text" name="reason"
                                       maxlength="240" placeholder="e.g. State assessment session">
                            </div>
                            <div>
                                <button type="submit" class="app-button app-button--main app-button--danger">Activate campus freeze</button>
                            </div>
                        </form>
                    @endif
                </section>
            @endif
        </div>
        <script src="/js/hallpass-timer.js" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
    `
)
