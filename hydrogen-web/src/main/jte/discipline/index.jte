@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.discipline.DisciplineModels.DeskMetrics
@import org.hydrogen.domain.discipline.DisciplineModels.IncidentRow
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskMetrics metrics
@param List<IncidentRow> incidents
@param boolean canManage
@param String selectedStatus
@param Map<String, String> statuses
@param String notice = null
@template.layout.b3c_shell(
    pageTitle = "Discipline",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Discipline",
    heading = "Discipline & Behavior",
    headerActions = @`
        @if (canManage)
            <a class="app-button app-button--standard" href="/discipline/settings">@template.layout.icon(name = "tune")Chips &amp; forms</a>
            <a class="app-button app-button--main" href="/discipline/new">@template.layout.icon(name = "add")Log incident</a>
        @endif
    `,
    stepper = @`<span class="b3c-list-meta">Michigan MSDS behavior &amp; IDEA 10-day removal tracking</span>`,
    extraCss = "/css/students.css,/css/discipline.css",
    main = @`
        <div class="disc-page">
            @if (notice != null && !notice.isBlank())
                <div class="sx-notice" role="status">${notice}</div>
            @endif

            <dl class="b3c-figures" aria-label="Discipline metrics">
                <div><dt>Total incidents</dt><dd class="b3c-num">${metrics.totalIncidents()}</dd></div>
                <div><dt>Open / in review</dt><dd class="b3c-num">${metrics.openIncidents()}</dd></div>
                <div><dt>Removal days YTD</dt><dd class="b3c-num">${metrics.totalRemovalDaysYtd().toPlainString()}</dd></div>
                <div class="${metrics.ideaMdrAlertCount() > 0 ? "disc-fig--danger" : "disc-fig--ok"}">
                    <dt>IDEA 10-day MDR alerts</dt>
                    <dd class="b3c-num">
                        @if (metrics.ideaMdrAlertCount() > 0)
                            <span class="b3c-chip b3c-chip--warn">${metrics.ideaMdrAlertCount()} open</span>
                        @else
                            0
                        @endif
                    </dd>
                </div>
            </dl>

            <div class="disc-filters" role="navigation" aria-label="Filter incidents by status">
                <a class="app-button ${selectedStatus.isEmpty() ? "app-button--main" : "app-button--standard"}" href="/discipline">All</a>
                @for (var entry : statuses.entrySet())
                    <a class="app-button ${entry.getKey().equals(selectedStatus) ? "app-button--main" : "app-button--standard"}" href="/discipline?status=${entry.getKey()}">${entry.getValue()}</a>
                @endfor
            </div>

            <section class="b3c-box b3c-box--flush" aria-labelledby="disc-list-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="disc-list-title">Incident log</h2>
                    <span class="b3c-box__meta b3c-num">${incidents.size()} incident(s)@if (metrics.seclusionRestraintCount() > 0) · ${metrics.seclusionRestraintCount()} PA 394 seclusion/restraint flag(s)@endif</span>
                </div>
                @if (incidents.isEmpty())
                    <p class="b3c-box__empty">No discipline incidents match this filter.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Discipline incidents table">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">School discipline incidents</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Incident</th>
                                    <th scope="col">Date</th>
                                    <th scope="col">School</th>
                                    <th scope="col">Behavior / Location</th>
                                    <th scope="col">Severity</th>
                                    <th scope="col" class="b3c-table-wide__num">Students</th>
                                    <th scope="col" class="b3c-table-wide__num">Removal days</th>
                                    <th scope="col">Status &amp; Flags</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var inc : incidents)
                                    <tr>
                                        <td class="admin-list__name b3c-num"><a href="/discipline/${inc.id()}">${inc.incidentNumber()}</a></td>
                                        <td class="b3c-num">${inc.occurredOn().toString()}</td>
                                        <td>${inc.schoolName()}</td>
                                        <td>
                                            <strong>${inc.behaviorLabel()}</strong>
                                            <span class="b3c-quiet"> · ${inc.locationLabel()}</span>
                                        </td>
                                        <td>
                                            <span class="b3c-chip${!"minor".equals(inc.severity()) ? " b3c-chip--warn" : ""}">${inc.severityLabel()}</span>
                                        </td>
                                        <td class="b3c-table-wide__num b3c-num">${inc.participantCount()}</td>
                                        <td class="b3c-table-wide__num b3c-num">${inc.totalRemovalDays().toPlainString()}</td>
                                        <td>
                                            <span class="b3c-chip">${inc.statusLabel()}</span>
                                            @if (inc.ideaMdrRequired())
                                                <span class="b3c-chip b3c-chip--warn">IDEA MDR</span>
                                            @endif
                                            @if (inc.seclusionUsed() || inc.restraintUsed())
                                                <span class="b3c-chip b3c-chip--warn">PA 394</span>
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
