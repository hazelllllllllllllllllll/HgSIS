@import org.hydrogen.domain.fees.FeeAccessService.DeskAccess
@import org.hydrogen.domain.fees.FeeModels.AthleticProgramClearanceView
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess desk
@param String activePivot
@param String notice
@param String error
@param AthleticProgramClearanceView view
@template.layout.b3c_shell(
    pageTitle = "Manage athletic roster",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Fees",
    heading = "Athletics",
    stepper = @`<span class="b3c-list-meta">Manage roster · <b>${view.levelCode()} ${view.sportName()}</b></span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/fees/athletics/programs/${view.programId()}">View clearance roster</a>
    `,
    pivots = @`@template.fees.pivots(desk = desk, activePivot = activePivot)`,
    extraCss = "/css/fees.css",
    main = @`
        <div class="fee-page">
            @if (notice != null && !notice.isBlank())
                <div class="fee-banner fee-banner--ok" role="status"><p class="fee-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="fee-banner fee-banner--danger" role="alert"><p class="fee-banner__title">${error}</p></div>
            @endif

            <div class="b3c-cols">
                <section class="b3c-box b3c-box--flush">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title">Roster</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${view.rows().size()}</span> student(s)</span>
                    </div>
                    @if (view.rows().isEmpty())
                        <p class="b3c-box__empty">No students on this program roster yet.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Manage athletic roster">
                            <table class="b3c-table-wide fee-stack">
                                <caption class="b3c-sr-only">Athletic program roster</caption>
                                <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Grade</th>
                                    <th scope="col">Roster status</th>
                                    <th scope="col">Fee clearance</th>
                                    <th scope="col">Actions</th>
                                </tr>
                                </thead>
                                <tbody>
                                @for (var r : view.rows())
                                    <tr>
                                        <td data-label="Student"><span data-pii-blur="true">${r.studentDisplayName()}</span></td>
                                        <td data-label="Grade" class="b3c-num">${r.gradeLevel() != null ? r.gradeLevel() : "—"}</td>
                                        <td data-label="Roster status"><span class="b3c-chip">${r.rosterStatus()}</span></td>
                                        <td data-label="Fee clearance">
                                            @if (r.cleared())
                                                <span class="b3c-chip b3c-chip--ok">Cleared</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">Pending</span>
                                            @endif
                                        </td>
                                        <td data-label="Actions" class="b3c-table-wide__actions">
                                            @if ("active".equals(r.rosterStatus()))
                                                <form class="fee-inline-form" method="post" action="/fees/athletics/programs/${view.programId()}/remove">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="enrollmentId" value="${r.enrollmentId()}">
                                                    <input type="hidden" name="status" value="withdrawn">
                                                    <button type="submit" class="app-button app-button--text">Remove from roster</button>
                                                </form>
                                            @else
                                                <span class="b3c-quiet">—</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>

                <section class="b3c-box">
                    <div class="b3c-box__head"><h2 class="b3c-box__title">Add student to roster</h2></div>
                    <form method="post" action="/fees/athletics/programs/${view.programId()}/enroll">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="enr-stu">Student record ID</label>
                            <input class="app-field__input b3c-num" id="enr-stu" name="studentId" inputmode="numeric" required>
                        </div>
                        <p class="b3c-quiet">Adding a student assesses the program fee and automatically evaluates household family caps and automatic adjustments.</p>
                        <div class="fee-form-actions">
                            <button type="submit" class="app-button app-button--main">Add to roster</button>
                        </div>
                    </form>
                </section>
            </div>
        </div>
    `
)
