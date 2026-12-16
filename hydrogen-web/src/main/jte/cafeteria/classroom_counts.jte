@import java.time.LocalDate
@import java.util.List
@import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess
@import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.ClassroomStudentOption
@import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.KitchenPrepSummary
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess deskAccess
@param List<SchoolOption> visibleSchools
@param long activeSchoolId
@param LocalDate serviceDate
@param KitchenPrepSummary prep
@param Long activeSectionId = null
@param List<ClassroomStudentOption> roster
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Classroom lunch counts",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Cafeteria",
    heading = "Classroom lunch counts and kitchen prep",
    stepper = @`<span class="b3c-list-meta"><b>${prep.schoolName()}</b> · Service date <b class="b3c-num">${serviceDate.toString()}</b> · Cutoff <span class="b3c-num">${prep.cutoffTimeLabel()}</span></span>`,
    pivots = @`
        @template.cafeteria.subnav(
            current = "classroom-counts",
            section = "pivots",
            posEnabled = deskAccess.posEnabled(),
            canOperatePos = deskAccess.canOperatePos(),
            canAccounts = deskAccess.canViewAccounts(),
            canVoidAdjust = deskAccess.canVoidAdjust(),
            canMenus = deskAccess.canManageMenus(),
            canViewTier3 = deskAccess.canViewEligibilityConfidential(),
            canManageTier3 = deskAccess.canManageEligibility(),
            canCep = deskAccess.canCepAudit(),
            canClaims = deskAccess.canClaimsAndGl(),
            canSettings = deskAccess.canManageSettings())
    `,
    extraCss = "/css/cafeteria.css",
    main = @`
        <div class="caf-page caf-touch">
            @if (notice != null && !notice.isBlank())
                <div class="caf-banner caf-banner--ok" role="status"><p class="caf-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="caf-banner caf-banner--danger" role="alert"><p class="caf-banner__title">${error}</p></div>
            @endif

            <form method="get" action="/cafeteria/classroom-counts" class="b3c-filter">
                <div class="app-field">
                    <label class="app-field__label" for="clc-school">School</label>
                    <select class="app-field__select" id="clc-school" name="schoolId">
                        @for (var sc : visibleSchools)
                            <option value="${sc.id()}" selected="${sc.id() == activeSchoolId}">${sc.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="clc-date">Service date</label>
                    <input class="app-field__input b3c-num" id="clc-date" name="date" type="date" value="${serviceDate.toString()}">
                </div>
                <div class="b3c-filter__actions">
                    <button type="submit" class="app-button app-button--standard">Apply</button>
                </div>
            </form>

            <dl class="b3c-figures" aria-label="Kitchen prep totals">
                @for (var opt : prep.menuOptions())
                    <div>
                        <dt>${opt.shortCode()} · ${opt.optionLabel()}</dt>
                        <dd class="b3c-num">${prep.optionTotals().getOrDefault(opt.shortCode(), 0)}</dd>
                    </div>
                @endfor
                <div>
                    <dt>Home lunch</dt>
                    <dd class="b3c-num">${prep.homeLunchTotal()}</dd>
                </div>
                <div class="${prep.totalRooms() > 0 && prep.submittedRooms() == prep.totalRooms() ? "caf-fig--ok" : (prep.pastCutoff() ? "caf-fig--danger" : "caf-fig--warn")}">
                    <dt>Rooms submitted</dt>
                    <dd class="b3c-num">${prep.submittedRooms()} / ${prep.totalRooms()}</dd>
                </div>
                <div>
                    <dt>Excluded absent</dt>
                    <dd class="b3c-num">${prep.totalExcludedAbsent()}</dd>
                </div>
            </dl>

            <section class="b3c-box b3c-box--flush" aria-labelledby="prep-rooms-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="prep-rooms-title">Homeroom submission status</h2>
                    <span class="b3c-box__meta">Full-day absent students excluded automatically</span>
                </div>
                @if (prep.rooms().isEmpty())
                    <p class="b3c-box__empty">No active homerooms found for this school.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Homeroom lunch counts">
                        <table class="b3c-table-wide caf-stack">
                            <caption class="b3c-sr-only">Homeroom lunch counts</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Room and teacher</th>
                                    <th scope="col">Status</th>
                                    <th scope="col" class="b3c-table-wide__num">Counted</th>
                                    <th scope="col" class="b3c-table-wide__num">Home</th>
                                    <th scope="col" class="b3c-table-wide__num">Excluded absent</th>
                                    <th scope="col" class="b3c-table-wide__actions">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var room : prep.rooms())
                                    <tr>
                                        <td data-label="Room and teacher">${room.sectionLabel()}</td>
                                        <td data-label="Status">
                                            @if (room.submitted())
                                                <span class="b3c-chip b3c-chip--ok">Submitted</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">Pending</span>
                                            @endif
                                        </td>
                                        <td data-label="Counted" class="b3c-table-wide__num b3c-num">${room.submittedCount()}</td>
                                        <td data-label="Home" class="b3c-table-wide__num b3c-num">${room.homeLunchCount()}</td>
                                        <td data-label="Excluded absent" class="b3c-table-wide__num b3c-num">${room.excludedAbsentCount()}</td>
                                        <td data-label="Action" class="b3c-table-wide__actions">
                                            <a class="app-button app-button--text" href="/cafeteria/classroom-counts?schoolId=${activeSchoolId}&amp;sectionId=${room.sectionId()}&amp;date=${serviceDate.toString()}">Record count</a>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (activeSectionId != null && activeSectionId > 0)
                <section class="b3c-box" aria-labelledby="clc-entry-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="clc-entry-title">Enter classroom lunch choices</h2>
                        <span class="b3c-box__meta">Absent students are skipped automatically</span>
                    </div>
                    @if (roster.isEmpty())
                        <p class="b3c-box__empty">No active students scheduled in this homeroom.</p>
                    @else
                        <form method="post" action="/cafeteria/classroom-counts">
                            @template.layout.csrf()
                            <input type="hidden" name="schoolId" value="${activeSchoolId}">
                            <input type="hidden" name="sectionId" value="${activeSectionId}">
                            <input type="hidden" name="date" value="${serviceDate.toString()}">
                            <div class="caf-clc-list">
                                @for (var st : roster)
                                    <div class="caf-clc-row">
                                        <div>
                                            <strong data-pii-blur="true">${st.displayName()}</strong>
                                            <span class="b3c-quiet"> · Grade ${st.gradeLevel()}</span>
                                            @if (st.absentToday())
                                                <span class="b3c-chip b3c-chip--warn">Absent today</span>
                                            @endif
                                        </div>
                                        <div class="caf-lunch-choices" role="radiogroup" aria-label="Lunch choice">
                                            @for (var opt : prep.menuOptions())
                                                !{boolean checked = "menu_option".equals(st.currentChoiceType()) && st.currentMenuCycleId() != null && st.currentMenuCycleId() == opt.menuCycleId();}
                                                <label class="caf-lunch-choice">
                                                    <input type="radio" name="choice_${st.studentId()}" value="cycle:${opt.menuCycleId()}" checked="${checked}" disabled="${st.absentToday()}">
                                                    <span>${opt.shortCode()}</span>
                                                </label>
                                            @endfor
                                            <label class="caf-lunch-choice">
                                                <input type="radio" name="choice_${st.studentId()}" value="home" checked="${"brought_from_home".equals(st.currentChoiceType())}" disabled="${st.absentToday()}">
                                                <span>Home</span>
                                            </label>
                                        </div>
                                    </div>
                                @endfor
                            </div>
                            <div class="caf-form-actions">
                                <button type="submit" class="app-button app-button--main">Save classroom lunch count</button>
                            </div>
                        </form>
                    @endif
                </section>
            @endif
        </div>
    `
)
