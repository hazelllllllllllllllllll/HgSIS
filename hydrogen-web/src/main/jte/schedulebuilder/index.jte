@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.ScenarioSummary
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<ScenarioSummary> scenarios
@param List<SchoolOption> viewableSchools
@param List<SchoolOption> editableSchools
@param Long selectedSchoolId
@param boolean canEdit
@param String notice
@param String error
@template.layout.b3c_shell(
    pageTitle = "Master Schedule Builder",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Scheduling",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${scenarios.size()}</b> scenarios</span>`,
    heading = "Master schedule builder",
    headerActions = @`
        <a class="app-button app-button--standard" href="/scheduling">Live master schedule</a>
    `,
    pivots = @`
        @template.layout.pivot(label = "Scenarios", href = "/scheduling/builder", current = true)
        @template.layout.pivot(label = "Course requests", href = "/scheduling/builder/requests", current = false)
        @template.layout.pivot(label = "Live sections", href = "/scheduling", current = false)
    `,
    main = @`
        <link rel="stylesheet" href="/css/schedulebuilder.css">
        @if(notice != null && !notice.isBlank())
            <div class="sb-banner sb-banner--ok" role="status">${notice}</div>
        @endif
        @if(error != null && !error.isBlank())
            <div class="sb-banner sb-banner--danger" role="alert">${error}</div>
        @endif

        @if(canEdit && !editableSchools.isEmpty())
            <section class="b3c-box" aria-labelledby="sb-new-scen">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="sb-new-scen">Create draft scenario</h2></div>
                <div class="b3c-box__body">
                    <form method="post" action="/scheduling/builder/scenarios" class="sb-form-grid">
                        @template.layout.csrf()
                        <div class="sb-field">
                            <label for="scen-school">School</label>
                            <select id="scen-school" name="schoolId" required>
                                @for(var s : editableSchools)
                                    <option value="${s.id()}">${s.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sb-field">
                            <label for="scen-name">Scenario name</label>
                            <input id="scen-name" name="name" type="text" required maxlength="120" placeholder="Fall 2026 Draft A">
                        </div>
                        <div class="sb-field sb-field--end">
                            <button type="submit" class="app-button app-button--main">Create scenario</button>
                        </div>
                    </form>
                </div>
            </section>
        @endif

        <section class="b3c-box b3c-box--flush" aria-labelledby="sb-scen-list">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="sb-scen-list">Schedule scenarios</h2>
                <span class="b3c-box__meta">${schoolName}</span>
            </div>
            @if(scenarios.isEmpty())
                <p class="b3c-box__empty">No schedule scenarios yet. Create a draft scenario above to start placing sections and running the automated seat loader.</p>
            @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Master schedule builder scenarios</caption>
                        <thead>
                            <tr>
                                <th scope="col">Scenario</th>
                                <th scope="col">School</th>
                                <th scope="col">Year</th>
                                <th scope="col" class="b3c-table-wide__num">Draft sections</th>
                                <th scope="col" class="b3c-table-wide__num">Seats placed</th>
                                <th scope="col" class="b3c-table-wide__num">Placement rate</th>
                                <th scope="col">Status</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for(var sc : scenarios)
                                <tr>
                                    <td class="admin-list__name"><a href="/scheduling/builder/scenarios/${sc.id()}">${sc.name()}</a></td>
                                    <td>${sc.schoolName()}</td>
                                    <td class="b3c-num">${sc.schoolYearName()}</td>
                                    <td class="b3c-table-wide__num b3c-num">${sc.sectionCount()}</td>
                                    <td class="b3c-table-wide__num b3c-num">${sc.placedCount()} / ${sc.totalSeats()}</td>
                                    <td class="b3c-table-wide__num b3c-num">${sc.placementRatePct() != null ? sc.placementRatePct().toPlainString() + "%" : "Not loaded"}</td>
                                    <td><span class="sb-badge sb-badge--${sc.status()}">${sc.status()}</span></td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </section>
    `
)
