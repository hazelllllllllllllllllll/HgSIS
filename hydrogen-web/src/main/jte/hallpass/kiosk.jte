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
@param String room = null
@param Long sectionId = null
@param List<SectionChoice> sections
@param List<StudentChoice> students
@param List<DestinationOccupancyRow> destinations
@param List<ActivePassView> activePasses
@param int totalActiveCount
@param CampusFreezeState freezeState
@param String notice = null
@param String error = null
@param String unavailable = null
!{boolean frozen = freezeState != null && freezeState.active();}
@template.layout.b3c_shell(
    pageTitle = "Digital Hall Pass Kiosk",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Hall Pass",
    heading = "Classroom Hall Pass Kiosk",
    focusMode = true,
    stepper = @`<span class="b3c-list-meta">${room != null && !room.isBlank() ? "Room " + room + " · " : ""}<b class="b3c-num">${totalActiveCount}</b> out across building</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/hall-pass?schoolId=${selectedSchoolId}">Teacher console</a>`,
    extraCss = "/css/students.css,/css/hallpass.css",
    main = @`
        <div class="hp-page">
            @if (frozen)
                <section class="hp-freeze-banner" role="alert" aria-live="assertive">
                    <div class="hp-freeze-banner__body">
                        <p class="hp-freeze-banner__eyebrow">Hallway Hold Active · ${HallPassController.freezeKindLabel(freezeState.freezeKind())}</p>
                        <h2 class="hp-freeze-banner__title">Hall passes are paused right now</h2>
                        <p class="hp-freeze-banner__meta">Please remain in your classroom. Returning students may tap Sign Back In below.</p>
                    </div>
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

            <form class="b3c-filter" method="get" action="/hall-pass/kiosk">
                @if (schools.size() > 1)
                    <div class="app-field hp-filter-field">
                        <label class="app-field__label" for="hp-kiosk-school">Building</label>
                        <select class="app-field__select" id="hp-kiosk-school" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @else
                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                @endif
                <div class="app-field hp-filter-field">
                    <label class="app-field__label" for="hp-kiosk-room">Classroom station room</label>
                    <input class="app-field__input" id="hp-kiosk-room" type="text" name="room"
                           value="${room != null ? room : ""}" maxlength="40" placeholder="e.g. 204">
                </div>
                @if (!sections.isEmpty())
                    <div class="app-field hp-filter-field">
                        <label class="app-field__label" for="hp-kiosk-section">Section (optional)</label>
                        <select class="app-field__select" id="hp-kiosk-section" name="sectionId">
                            <option value="">Any section</option>
                            @for (var sec : sections)
                                <option value="${sec.id()}" selected="${sectionId != null && sectionId == sec.id()}">${sec.label()}</option>
                            @endfor
                        </select>
                    </div>
                @endif
                <button type="submit" class="app-button app-button--standard">Set station</button>
            </form>

            <div class="hp-kiosk-grid">
                <section class="b3c-box" aria-labelledby="hp-kiosk-signout-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="hp-kiosk-signout-title">Sign out of class</h2>
                        <span class="b3c-box__meta">${frozen ? "Paused" : "Choose your name or ID, then tap a destination"}</span>
                    </div>
                    @if (!access.canIssue())
                        <p class="b3c-box__empty">This station is in monitor-only mode.</p>
                    @elseif (destinations.isEmpty())
                        <p class="b3c-box__empty">No active destinations are available for this building.</p>
                    @else
                        <form class="hp-form-grid" method="post" action="/hall-pass/kiosk/issue">
                            @template.layout.csrf()
                            <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                            @if (room != null && !room.isBlank())
                                <input type="hidden" name="room" value="${room}">
                            @endif
                            @if (sectionId != null && sectionId > 0)
                                <input type="hidden" name="sectionId" value="${sectionId}">
                            @endif

                            <div class="app-field">
                                <label class="app-field__label" for="hp-kiosk-filter">Find your name</label>
                                <input class="app-field__input" id="hp-kiosk-filter" type="search"
                                       placeholder="Type first or last name" autocomplete="off"
                                       data-hp-student-filter="true" disabled="${frozen}">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="hp-kiosk-sis">Or scan / enter Student ID</label>
                                <input class="app-field__input b3c-num" id="hp-kiosk-sis" type="text" name="sisId"
                                       maxlength="64" autocomplete="off" disabled="${frozen}">
                            </div>
                            <div class="app-field hp-form-grid__full">
                                <label class="app-field__label" for="hp-kiosk-student">Student</label>
                                <select class="app-field__select" id="hp-kiosk-student" name="studentId"
                                        data-hp-student-select="true" disabled="${frozen}">
                                    <option value="">Select your name…</option>
                                    @for (var st : students)
                                        <option value="${st.id()}" data-search="${st.displayName()} ${st.sisId()} ${st.gradeLevel()}">${st.displayName()} · ${st.sisId()}</option>
                                    @endfor
                                </select>
                            </div>

                            <div class="hp-form-grid__full">
                                <p class="app-field__label">Tap your destination</p>
                                <div class="hp-kiosk-dests">
                                    @for (var d : destinations)
                                        !{boolean blocked = frozen || d.atCapacity();}
                                        <button type="submit" name="destinationId" value="${d.id()}"
                                                class="hp-kiosk-tile${d.isClinicHandoff() ? " hp-kiosk-tile--clinic" : ""}${d.atCapacity() ? " hp-kiosk-tile--full" : ""}"
                                                disabled="${blocked}">
                                            <span class="hp-kiosk-tile__title">${d.name()}</span>
                                            <span class="hp-kiosk-tile__meta">
                                                ${d.atCapacity() ? "Currently full" : (d.maxConcurrentOccupancy() - d.activeCount()) + " spot(s) open"} · ${d.maxDurationMinutes()} min
                                            </span>
                                        </button>
                                    @endfor
                                </div>
                            </div>
                        </form>
                    @endif
                </section>

                <section class="b3c-box" aria-labelledby="hp-kiosk-out-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="hp-kiosk-out-title">Currently out — sign back in</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${activePasses.size()}</span> active</span>
                    </div>
                    @if (activePasses.isEmpty())
                        <p class="b3c-box__empty">Everyone is in class.</p>
                    @else
                        <ul class="hp-kiosk-list">
                            @for (var p : activePasses)
                                !{boolean overdue = p.isOverdue();}
                                !{boolean warn = !overdue && p.remainingSeconds() <= 120;}
                                !{String clinicLabel = p.neutralClinicStatusLabel();}
                                <li class="hp-kiosk-pass${overdue ? " hp-kiosk-pass--overdue" : ""}" data-hp-pass-row="true">
                                    <div class="hp-kiosk-pass__info">
                                        <span class="hp-kiosk-pass__name" data-pii-blur="true">${p.studentName()}</span>
                                        <span class="hp-kiosk-pass__meta">
                                            ${p.destinationName()}
                                            @if (p.originRoom() != null && !p.originRoom().isBlank())
                                                · Room ${p.originRoom()}
                                            @endif
                                            @if (clinicLabel != null && !clinicLabel.isBlank())
                                                · ${clinicLabel}
                                            @endif
                                        </span>
                                        <div>
                                            <span class="hp-timer ${overdue ? "hp-timer--overdue" : (warn ? "hp-timer--warn" : "hp-timer--ok")}"
                                                  data-expected-return-epoch="${p.expectedReturnAt() != null ? p.expectedReturnAt().getEpochSecond() : 0L}">
                                                ${HallPassController.formatRemaining(p.remainingSeconds())}
                                            </span>
                                        </div>
                                    </div>
                                    <form method="post" action="/hall-pass/kiosk/${p.id()}/return" class="hp-inline-form">
                                        @template.layout.csrf()
                                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                        @if (room != null && !room.isBlank())
                                            <input type="hidden" name="room" value="${room}">
                                        @endif
                                        @if (sectionId != null && sectionId > 0)
                                            <input type="hidden" name="sectionId" value="${sectionId}">
                                        @endif
                                        <button type="submit" class="app-button app-button--main hp-kiosk-return-btn">Sign back in</button>
                                    </form>
                                </li>
                            @endfor
                        </ul>
                    @endif
                </section>
            </div>
        </div>
        <script src="/js/hallpass-timer.js" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
    `
)
