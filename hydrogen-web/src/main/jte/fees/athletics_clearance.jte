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
@param String clearanceFilter
@param String rosterStatusFilter
@template.layout.b3c_shell(
    pageTitle = "Athletic clearance",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Fees",
    heading = "Athletics",
    stepper = @`<span class="b3c-list-meta">${view.seasonDisplayName()} · <b>${view.levelCode()} ${view.sportName()}</b></span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/fees/athletics">All programs</a>
        @if (desk.canManageAthletics())
            <a class="app-button app-button--main" href="/fees/athletics/programs/${view.programId()}/manage">Manage roster</a>
        @endif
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

            <dl class="b3c-figures" aria-label="Roster clearance totals">
                <div>
                    <dt>On roster</dt>
                    <dd class="b3c-num">${view.onRosterCount()}</dd>
                </div>
                <div class="fee-fig--ok">
                    <dt>Cleared</dt>
                    <dd class="b3c-num">${view.clearedCount()}</dd>
                </div>
                <div class="fee-fig--warn">
                    <dt>Pending</dt>
                    <dd class="b3c-num">${view.pendingCount()}</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/fees/athletics/programs/${view.programId()}">
                <div class="app-field">
                    <label class="app-field__label" for="clr-sel">Clearance</label>
                    <select class="app-field__select" id="clr-sel" name="clearance">
                        <option value="all" selected="${"all".equalsIgnoreCase(clearanceFilter)}">All</option>
                        <option value="cleared" selected="${"cleared".equalsIgnoreCase(clearanceFilter)}">Cleared</option>
                        <option value="pending" selected="${"pending".equalsIgnoreCase(clearanceFilter)}">Pending</option>
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="rst-sel">Roster status</label>
                    <select class="app-field__select" id="rst-sel" name="rosterStatus">
                        <option value="all" selected="${"all".equalsIgnoreCase(rosterStatusFilter)}">All</option>
                        <option value="active" selected="${"active".equalsIgnoreCase(rosterStatusFilter)}">Active</option>
                        <option value="cut" selected="${"cut".equalsIgnoreCase(rosterStatusFilter)}">Cut</option>
                        <option value="withdrawn" selected="${"withdrawn".equalsIgnoreCase(rosterStatusFilter)}">Withdrawn</option>
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
            </form>

            <section class="b3c-box b3c-box--flush">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title">Fee clearance roster</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${view.rows().size()}</span> student(s)</span>
                </div>
                @if (view.rows().isEmpty())
                    <p class="b3c-box__empty">No students match the selected roster filters.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Athletic fee clearance roster">
                        <table class="b3c-table-wide fee-stack">
                            <caption class="b3c-sr-only">Athletic fee clearance roster</caption>
                            <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">Grade</th>
                                <th scope="col">Roster status</th>
                                <th scope="col">Fee clearance</th>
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
