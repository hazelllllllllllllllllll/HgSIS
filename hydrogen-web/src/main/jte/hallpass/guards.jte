@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.hallpass.HallPassModels.CampusFreezeState
@import org.hydrogen.domain.hallpass.HallPassModels.EncounterGuardRow
@import org.hydrogen.domain.hallpass.HallPassModels.HallPassAccess
@import org.hydrogen.web.hallpass.HallPassController
@import org.hydrogen.web.hallpass.HallPassController.StudentChoice
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param HallPassAccess access
@param List<EncounterGuardRow> guards
@param List<StudentChoice> students
@param CampusFreezeState freezeState
@param String todayIso
@param String notice = null
@param String error = null
!{boolean frozen = freezeState != null && freezeState.active();}
!{boolean canUseConsole = access.canIssue() || access.canMonitor() || access.canFreezeCampus();}
!{long activeGuardCount = guards.stream().filter(EncounterGuardRow::active).count();}
@template.layout.b3c_shell(
    pageTitle = "Hall Pass Encounter Guards",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Hall Pass",
    heading = "Hall Pass Encounter Guards",
    stepper = @`<span class="b3c-list-meta">Confidential separation rules · <b class="b3c-num">${activeGuardCount}</b> active</span>`,
    pivots = @`@template.hallpass.pivots(
        current = "guards",
        selectedSchoolId = selectedSchoolId,
        canUseConsole = canUseConsole,
        canManageDestinations = access.canManageDestinations(),
        canManageGuards = true
    )`,
    extraCss = "/css/students.css,/css/hallpass.css",
    main = @`
        <div class="hp-page">
            @if (frozen)
                <section class="hp-freeze-banner" role="alert">
                    <div class="hp-freeze-banner__body">
                        <p class="hp-freeze-banner__eyebrow">Campus Pass Freeze Active · ${HallPassController.freezeKindLabel(freezeState.freezeKind())}</p>
                        <h2 class="hp-freeze-banner__title">New hall passes are currently paused for ${schoolName}</h2>
                    </div>
                </section>
            @endif

            <div class="hp-guard-notice" role="note">
                <p><strong>Confidential &amp; silent enforcement:</strong> When either student in an active pair is already out on a pass, any new pass request for the paired student is declined with neutral availability copy only. Classroom consoles, kiosks, and student portals never reveal that an encounter guard exists or identify the other student.</p>
            </div>

            @if (notice != null && !notice.isBlank())
                <div class="hp-banner hp-banner--ok" role="status">
                    <div class="hp-banner__body"><p class="hp-banner__title">${notice}</p></div>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="hp-banner hp-banner--danger" role="alert">
                    <div class="hp-banner__body"><p class="hp-banner__title">${error}</p></div>
                </div>
            @endif

            @if (schools.size() > 1)
                <form class="b3c-filter" method="get" action="/hall-pass/guards">
                    <div class="app-field hp-filter-field">
                        <label class="app-field__label" for="hp-guard-school">Building</label>
                        <select class="app-field__select" id="hp-guard-school" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <button type="submit" class="app-button app-button--standard">Switch building</button>
                </form>
            @endif

            <section class="b3c-box" aria-labelledby="hp-guard-create-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="hp-guard-create-title">Add silent encounter guard</h2>
                    <span class="b3c-box__meta">${schoolName}</span>
                </div>
                <form class="hp-form-grid" method="post" action="/hall-pass/guards">
                    @template.layout.csrf()
                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                    <div class="app-field">
                        <label class="app-field__label" for="guard-student-a">First student</label>
                        <select class="app-field__select" id="guard-student-a" name="studentAId" required>
                            <option value="">Select student…</option>
                            @for (var st : students)
                                <option value="${st.id()}">${st.displayName()} · ${st.sisId()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="guard-student-b">Second student</label>
                        <select class="app-field__select" id="guard-student-b" name="studentBId" required>
                            <option value="">Select student…</option>
                            @for (var st : students)
                                <option value="${st.id()}">${st.displayName()} · ${st.sisId()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="guard-reason">Reason category</label>
                        <select class="app-field__select" id="guard-reason" name="reasonCode" required>
                            <option value="safety_separation">Safety separation</option>
                            <option value="no_contact_plan">No-contact plan</option>
                            <option value="admin_directive">Administrative directive</option>
                            <option value="counseling_plan">Counseling plan</option>
                            <option value="other">Other</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="guard-starts">Effective start date</label>
                        <input class="app-field__input b3c-num" id="guard-starts" type="date"
                               name="startsOn" value="${todayIso}" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="guard-ends">End date (optional)</label>
                        <input class="app-field__input b3c-num" id="guard-ends" type="date" name="endsOn">
                    </div>
                    <div class="app-field hp-form-grid__full">
                        <label class="app-field__label" for="guard-notes">Confidential administrative notes (optional)</label>
                        <textarea class="app-field__input app-field__input--multiline" id="guard-notes"
                                  name="adminNotes" rows="2" maxlength="500"></textarea>
                    </div>
                    <div class="hp-form-actions">
                        <button type="submit" class="app-button app-button--main">Save encounter guard</button>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="hp-guard-list-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="hp-guard-list-title">Encounter guard pairs</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${guards.size()}</span> total</span>
                </div>
                @if (guards.isEmpty())
                    <p class="b3c-box__empty">No encounter guards are recorded for this building.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Encounter guard pairs">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Confidential hall pass encounter guards</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student A</th>
                                    <th scope="col">Student B</th>
                                    <th scope="col">Reason</th>
                                    <th scope="col">Active dates</th>
                                    <th scope="col">Confidential notes</th>
                                    <th scope="col">Status</th>
                                    <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var g : guards)
                                    <tr>
                                        <td><strong data-pii-blur="true">${g.studentAName()}</strong></td>
                                        <td><strong data-pii-blur="true">${g.studentBName()}</strong></td>
                                        <td>${HallPassController.guardReasonLabel(g.reasonCode())}</td>
                                        <td class="b3c-num">
                                            ${g.startsOn() != null ? g.startsOn().toString() : "—"}
                                            @if (g.endsOn() != null)
                                                to ${g.endsOn().toString()}
                                            @else
                                                (ongoing)
                                            @endif
                                        </td>
                                        <td>
                                            @if (g.adminNotes() != null && !g.adminNotes().isBlank())
                                                <span data-pii-blur="true">${g.adminNotes()}</span>
                                            @else
                                                <span class="b3c-quiet">—</span>
                                            @endif
                                        </td>
                                        <td>
                                            <span class="b3c-chip ${g.active() ? "b3c-chip--ok" : "b3c-chip--warn"}">
                                                ${g.active() ? "Active" : "Inactive"}
                                            </span>
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            @if (g.active())
                                                <form method="post" action="/hall-pass/guards/${g.id()}/deactivate" class="hp-inline-form">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                                    <button type="submit" class="app-button app-button--standard">Deactivate</button>
                                                </form>
                                            @else
                                                <span class="b3c-quiet">Closed</span>
                                            @endif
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
