@import java.util.List
@import org.hydrogen.domain.assets.AssetAccessService.DeskAccess
@import org.hydrogen.domain.assets.AssetModels
@import org.hydrogen.domain.assets.AssetModels.ClearanceQueueView
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess access
@param ClearanceQueueView queue
@param List<SchoolOption> schools
@param Long selectedSchoolId = null
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Assets · Withdrawals",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Assets",
    heading = "Withdrawals",
    stepper = @`<span class="b3c-list-meta">Equipment clearance queue · <b>${schoolName}</b></span>`,
    headerActions = @`
        @if (access.canKioskScan())
            <a class="app-button app-button--main" href="/assets/scan?mode=collection">Open scan kiosk</a>
        @endif
    `,
    pivots = @`@template.assets.pivots(access = access, current = "withdrawals")`,
    extraCss = "/css/assets.css",
    main = @`
        <div class="ast-page">
            @if (notice != null && !notice.isBlank())
                <div class="ast-banner ast-banner--ok" role="status"><p class="ast-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="ast-banner ast-banner--danger" role="alert"><p class="ast-banner__title">${error}</p></div>
            @endif

            <dl class="b3c-figures" aria-label="Withdrawal clearance metrics">
                <div class="ast-fig--warn">
                    <dt>Students to clear</dt>
                    <dd class="b3c-num">${queue.kpis().studentsToClear()}</dd>
                </div>
                <div class="ast-fig--danger">
                    <dt>Over 3 days</dt>
                    <dd class="b3c-num">${queue.kpis().overThreeDays()}</dd>
                </div>
                <div>
                    <dt>Replacement value</dt>
                    <dd class="b3c-num">${AssetModels.formatCents(queue.kpis().totalReplacementCents())}</dd>
                </div>
                <div class="ast-fig--ok">
                    <dt>Cleared this month</dt>
                    <dd class="b3c-num">${queue.kpis().clearedThisMonth()}</dd>
                </div>
            </dl>

            @if (schools.size() > 1)
                <form class="b3c-filter" method="get" action="/assets/withdrawals">
                    <div class="app-field ast-filter-field">
                        <label class="app-field__label" for="wd-school">School</label>
                        <select class="app-field__select" id="wd-school" name="schoolId">
                            <option value="">All schools</option>
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.equals(sc.id())}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <button type="submit" class="app-button app-button--standard">Apply</button>
                </form>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="ast-wd-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="ast-wd-table-title">Unreturned exit equipment</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${queue.students().size()}</span> student(s)</span>
                </div>
                @if (queue.students().isEmpty())
                    <p class="b3c-box__empty">No withdrawn or transferred students have unreturned equipment.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Withdrawal clearance queue">
                        <table class="b3c-table-wide ast-stack">
                            <caption class="b3c-sr-only">Withdrawal clearance queue</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Exit type</th>
                                    <th scope="col">Days since exit</th>
                                    <th scope="col">Items</th>
                                    <th scope="col">Value</th>
                                    <th scope="col">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : queue.students())
                                    <tr>
                                        <td data-label="Student">
                                            <span data-pii-blur="true">${row.studentName()}</span>
                                            <span class="b3c-quiet b3c-num" data-pii-blur="true">${row.sisId()}</span>
                                            <span class="b3c-quiet"> · ${row.schoolName()}</span>
                                        </td>
                                        <td data-label="Exit type">
                                            <span class="b3c-chip ${"Withdrawn".equals(row.exitType()) ? "b3c-chip--alert" : "b3c-chip--warn"}">${row.exitType()}</span>
                                        </td>
                                        <td data-label="Days since exit" class="b3c-table-wide__num b3c-num">${row.daysFlagged()}</td>
                                        <td data-label="Items" class="b3c-table-wide__num b3c-num">${row.itemCount()}</td>
                                        <td data-label="Value" class="b3c-table-wide__num b3c-num">${AssetModels.formatCents(row.replacementCents())}</td>
                                        <td data-label="Actions" class="b3c-table-wide__actions">
                                            <a class="app-button app-button--text" href="/assets/scan?mode=collection">Scan return</a>
                                            <a class="app-button app-button--text" href="/assets/withdrawals/${row.studentId()}">More</a>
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
