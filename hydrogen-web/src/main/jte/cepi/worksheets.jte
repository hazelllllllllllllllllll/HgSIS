@import java.util.List
@import org.hydrogen.documents.Form4061WorksheetPacketDocument.BuildingSummaryRow
@import org.hydrogen.documents.Form4061WorksheetPacketDocument.WorksheetARow
@import org.hydrogen.documents.Form4061WorksheetPacketDocument.WorksheetBRow
@import org.hydrogen.domain.attendance.CountDayWorksheetService.WorksheetRow
@import org.hydrogen.domain.cepi.CepiWorkbenchModels.CepiDashboardSnapshot
@import org.hydrogen.web.cepi.CepiWorkbenchController
@import org.hydrogen.web.cepi.CepiWorkbenchController.CountDayAuditOption
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param CepiDashboardSnapshot snapshot
@param List<CountDayAuditOption> audits
@param CountDayAuditOption selectedAudit = null
@param List<WorksheetRow> worksheets = null
@param WorksheetRow ds4061Row = null
@param WorksheetRow worksheetARow = null
@param WorksheetRow worksheetBRow = null
@param List<BuildingSummaryRow> buildingRows = null
@param List<WorksheetARow> worksheetARows = null
@param List<WorksheetBRow> worksheetBRows = null
@param boolean anyCertified = false
@param String notice = null
@param String error = null

@template.layout.b3c_shell(
    pageTitle = "CEPI Form 4061 & Worksheets",
    districtName = districtName,
    schoolName = CepiWorkbenchController.schoolContextLabel(snapshot),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "CEPI State Reporting",
    heading = "Form DS-4061 & Worksheet A / B Certification",
    extraCss = extraCss,
    stepper = @``,
    pivots = @`@template.cepi.pivots(activeTab = "worksheets")`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/state-reporting/cepi">@template.layout.icon(name = "arrow_back")Collections &amp; XML</a>
        @if (selectedAudit != null)
            <a class="app-button app-button--standard" href="/state-reporting/cepi/worksheets/${selectedAudit.id()}/packet.csv">@template.layout.icon(name = "download")Packet CSV</a>
            <a class="app-button app-button--main" href="/state-reporting/cepi/worksheets/${selectedAudit.id()}/packet.pdf">@template.layout.icon(name = "picture_as_pdf")Download Audit Packet PDF</a>
        @endif
    `,
    main = @`
    <div class="cepi-page">
        @if (notice != null && !notice.isBlank())
            <div class="cepi-banner cepi-banner--ok" role="status" data-toast>
                <div class="cepi-banner__body">
                    @template.layout.icon(name = "check")
                    <div>
                        <p class="cepi-banner__title">${notice}</p>
                    </div>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="cepi-banner cepi-banner--danger" role="alert">
                <div class="cepi-banner__body">
                    @template.layout.icon(name = "warning")
                    <div>
                        <p class="cepi-banner__title">${error}</p>
                    </div>
                </div>
            </div>
        @endif

        <section class="cepi-filter-bar" aria-label="Select Michigan Pupil Membership Count Day audit">
            @if (audits == null || audits.isEmpty())
                <div class="cepi-callout__copy">
                    <h2 class="cepi-callout__title">@template.layout.icon(name = "functions")No Count Day Audits Available</h2>
                    <p class="cepi-callout__text">Create and refresh a Fall October or Spring February Count Day audit in Pupil Accounting before calculating Form DS-4061 and Worksheets A &amp; B.</p>
                </div>
                <div class="cepi-filter-bar__actions">
                    <a class="app-button app-button--main" href="/attendance/count-day">@template.layout.icon(name = "open_in_new")Open Count Day Audit Workbench</a>
                </div>
            @else
                <form method="get" action="/state-reporting/cepi/worksheets" class="cepi-filter-bar__form">
                    <label class="cepi-field cepi-filter-bar__field">
                        <span class="cepi-field__label">Count Day Audit Cycle</span>
                        <select class="cepi-select" name="auditId">
                            @for (CountDayAuditOption audit : audits)
                                <option value="${audit.id()}" selected="${selectedAudit != null && selectedAudit.id() == audit.id()}">
                                    SY ${audit.schoolYearName()} · ${CepiWorkbenchController.formatAuditCycle(audit.cycleKind())} (${CepiWorkbenchController.formatDate(audit.countDate())})
                                </option>
                            @endfor
                        </select>
                    </label>
                    <div class="cepi-filter-bar__actions">
                        <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "search")Load Audit</button>
                    </div>
                </form>

                @if (selectedAudit != null)
                    <div class="cepi-filter-bar__actions">
                        @if (snapshot.canManage() && !anyCertified)
                            <form method="post" action="/state-reporting/cepi/worksheets/calculate" class="cepi-inline-form">
                                @template.layout.csrf()
                                <input type="hidden" name="auditId" value="${selectedAudit.id()}">
                                <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "functions")Calculate &amp; Save Worksheets</button>
                            </form>
                        @endif
                        <a class="app-button app-button--standard" href="/state-reporting/cepi/worksheets/${selectedAudit.id()}/packet.pdf">@template.layout.icon(name = "picture_as_pdf")PDF Packet</a>
                        <a class="app-button app-button--standard" href="/state-reporting/cepi/worksheets/${selectedAudit.id()}/packet.csv">@template.layout.icon(name = "download")CSV Packet</a>
                    </div>
                @endif
            @endif
        </section>

        @if (selectedAudit != null)
            <dl class="b3c-figures">
                <div class="cepi-fig--accent">
                    <dt>DS-4061 Total FTE</dt>
                    <dd class="b3c-num">${ds4061Row != null ? CepiWorkbenchController.formatFte4(ds4061Row.totalFte()) : CepiWorkbenchController.formatFte4(selectedAudit.totalClaimedFte())} <small>${ds4061Row != null ? ds4061Row.headcount() + " pupils" : "Pending calculation"}</small></dd>
                </div>
                <div class="cepi-fig--indigo">
                    <dt>Worksheet A (Gen-Ed + Shared)</dt>
                    <dd class="b3c-num">${worksheetARow != null ? CepiWorkbenchController.formatFte4(worksheetARow.totalFte()) : "0.0000"} <small>Grade &amp; residency rollup</small></dd>
                </div>
                <div class="cepi-fig--neutral">
                    <dt>Worksheet B (SpEd Sec 52 / 53a)</dt>
                    <dd class="b3c-num">${worksheetBRow != null ? CepiWorkbenchController.formatFte4(worksheetBRow.totalFte()) : "0.0000"} <small>Special education FTE</small></dd>
                </div>
                <div class="${anyCertified ? "cepi-fig--ok" : "cepi-fig--warn"}">
                    <dt>Certification Status</dt>
                    <dd class="b3c-num">${anyCertified ? "Certified" : (worksheets != null && !worksheets.isEmpty() ? "Draft" : "Not Calculated")} <small>Aggregate only · Zero PII</small></dd>
                </div>
            </dl>

            @if (worksheets == null || worksheets.isEmpty())
                <section class="b3c-box" aria-labelledby="cepi-ws-empty-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="cepi-ws-empty-title">Persisted Form 4061 &amp; Worksheet Snapshots</h2>
                        <span class="b3c-box__meta">Audit #${selectedAudit.id()} · ${CepiWorkbenchController.formatDate(selectedAudit.countDate())}</span>
                    </div>
                    <p class="b3c-box__empty">No saved Form DS-4061, Worksheet A, or Worksheet B snapshots exist for this Count Day audit yet. Run Calculate &amp; Save Worksheets above to compute exact 4-decimal FTE rollups and generate a SHA-256 packet digest.</p>
                </section>
            @else
                <section class="cepi-ws-grid" aria-label="Form DS-4061, Worksheet A, and Worksheet B cards">
                    @for (WorksheetRow ws : worksheets)
                        !{
                            boolean wsCertified = "certified".equalsIgnoreCase(ws.status());
                        }
                        <article class="cepi-ws-card ${wsCertified ? "cepi-ws-card--certified" : ""}">
                            <div class="cepi-ws-card__head">
                                <h2 class="cepi-ws-card__title">${CepiWorkbenchController.formatWorksheetForm(ws.formCode())}</h2>
                                @if (wsCertified)
                                    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "verified")Certified</span>
                                @else
                                    <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "schedule")Draft</span>
                                @endif
                            </div>

                            <dl class="cepi-ws-metrics">
                                <div>
                                    <dt>Headcount</dt>
                                    <dd class="b3c-num">${ws.headcount()}</dd>
                                </div>
                                <div>
                                    <dt>Total FTE</dt>
                                    <dd class="b3c-num">${CepiWorkbenchController.formatFte4(ws.totalFte())}</dd>
                                </div>
                                <div>
                                    <dt>Gen-Ed / Shared-Time</dt>
                                    <dd class="b3c-num">${CepiWorkbenchController.formatFte4(ws.genEdFte())} / ${CepiWorkbenchController.formatFte4(ws.sharedTimeFte())}</dd>
                                </div>
                                <div>
                                    <dt>SpEd Sec 52 / Sec 53a</dt>
                                    <dd class="b3c-num">${CepiWorkbenchController.formatFte4(ws.spedSec52Fte())} / ${CepiWorkbenchController.formatFte4(ws.spedSec53aFte())}</dd>
                                </div>
                            </dl>

                            <div class="cepi-ws-card__foot">
                                <span class="cepi-sha" title="${ws.packetSha256() != null ? ws.packetSha256() : ""}">
                                    <span class="cepi-sha__label">SHA-256</span>
                                    <span>${CepiWorkbenchController.shortSha256(ws.packetSha256())}</span>
                                </span>
                                @if (wsCertified)
                                    <span class="cepi-cell-meta">@template.layout.icon(name = "lock")${ws.certifiedByName() != null ? ws.certifiedByName() : "District Certifier"} · ${CepiWorkbenchController.formatTimestamp(ws.certifiedAt())}</span>
                                @elseif (snapshot.canCertify())
                                    <form method="post" action="/state-reporting/cepi/worksheets/${ws.id()}/certify" class="cepi-inline-form">
                                        @template.layout.csrf()
                                        <input type="hidden" name="auditId" value="${selectedAudit.id()}">
                                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "verified")Certify</button>
                                    </form>
                                @endif
                            </div>
                        </article>
                    @endfor
                </section>

                @if (buildingRows != null && !buildingRows.isEmpty())
                    <section class="b3c-box b3c-box--flush" aria-labelledby="cepi-ds4061-buildings-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="cepi-ds4061-buildings-title">Form DS-4061 Building Membership Rollup</h2>
                            <span class="b3c-box__meta b3c-num">${buildingRows.size()} ${buildingRows.size() == 1 ? "building" : "buildings"}</span>
                        </div>
                        <div class="cepi-table-scroll">
                            <table class="b3c-table-wide cepi-table" data-no-row-select>
                                <caption class="b3c-sr-only">Form DS-4061 per-building FTE rollup</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">EEM Code</th>
                                        <th scope="col">Building</th>
                                        <th scope="col">Headcount</th>
                                        <th scope="col">Gen-Ed FTE</th>
                                        <th scope="col">Shared-Time FTE</th>
                                        <th scope="col">SpEd Sec 52 FTE</th>
                                        <th scope="col">SpEd Sec 53a FTE</th>
                                        <th scope="col">Total FTE</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (BuildingSummaryRow b : buildingRows)
                                        <tr>
                                            <th scope="row"><code class="cepi-code b3c-num">${b.buildingCode()}</code></th>
                                            <td><span class="cepi-cell-primary">${b.schoolName()}</span></td>
                                            <td class="b3c-num">${b.headcount()}</td>
                                            <td class="b3c-num">${CepiWorkbenchController.formatFte4(b.genEdFte())}</td>
                                            <td class="b3c-num">${CepiWorkbenchController.formatFte4(b.sharedTimeFte())}</td>
                                            <td class="b3c-num">${CepiWorkbenchController.formatFte4(b.spedSec52Fte())}</td>
                                            <td class="b3c-num">${CepiWorkbenchController.formatFte4(b.spedSec53aFte())}</td>
                                            <td class="b3c-num"><span class="cepi-cell-primary">${CepiWorkbenchController.formatFte4(b.totalFte())}</span></td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    </section>
                @endif

                @if (worksheetARows != null && !worksheetARows.isEmpty())
                    <section class="b3c-box b3c-box--flush" aria-labelledby="cepi-wsa-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="cepi-wsa-title">Worksheet A · General Education &amp; Shared-Time FTE by Grade and Residency</h2>
                            <span class="b3c-box__meta b3c-num">${worksheetARows.size()} rows</span>
                        </div>
                        <div class="cepi-table-scroll">
                            <table class="b3c-table-wide cepi-table" data-no-row-select>
                                <caption class="b3c-sr-only">Worksheet A general education and shared-time FTE breakdown</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Building</th>
                                        <th scope="col">Grade</th>
                                        <th scope="col">Residency</th>
                                        <th scope="col">Headcount</th>
                                        <th scope="col">Gen-Ed FTE</th>
                                        <th scope="col">Shared-Time FTE</th>
                                        <th scope="col">Total FTE</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (WorksheetARow row : worksheetARows)
                                        <tr>
                                            <th scope="row">
                                                <div class="cepi-cell-stack">
                                                    <span class="cepi-cell-primary">${row.schoolName()}</span>
                                                    <span class="cepi-cell-meta">EEM ${row.buildingCode()}</span>
                                                </div>
                                            </th>
                                            <td class="b3c-num">${row.gradeLevel()}</td>
                                            <td><code class="cepi-code b3c-num">${row.residencyCode()}</code> ${row.residencyLabel()}</td>
                                            <td class="b3c-num">${row.headcount()}</td>
                                            <td class="b3c-num">${CepiWorkbenchController.formatFte4(row.genEdFte())}</td>
                                            <td class="b3c-num">${CepiWorkbenchController.formatFte4(row.sharedTimeFte())}</td>
                                            <td class="b3c-num"><span class="cepi-cell-primary">${CepiWorkbenchController.formatFte4(row.totalFte())}</span></td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    </section>
                @endif

                @if (worksheetBRows != null && !worksheetBRows.isEmpty())
                    <section class="b3c-box b3c-box--flush" aria-labelledby="cepi-wsb-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="cepi-wsb-title">Worksheet B · Special Education Section 52 &amp; Section 53a FTE</h2>
                            <span class="b3c-box__meta b3c-num">${worksheetBRows.size()} rows</span>
                        </div>
                        <div class="cepi-table-scroll">
                            <table class="b3c-table-wide cepi-table" data-no-row-select>
                                <caption class="b3c-sr-only">Worksheet B special education Section 52 and Section 53a FTE breakdown</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Building</th>
                                        <th scope="col">Grade</th>
                                        <th scope="col">Disability / Program</th>
                                        <th scope="col">Sec 52 Count / FTE</th>
                                        <th scope="col">Sec 53a Count / FTE</th>
                                        <th scope="col">Total SpEd FTE</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (WorksheetBRow row : worksheetBRows)
                                        <tr>
                                            <th scope="row">
                                                <div class="cepi-cell-stack">
                                                    <span class="cepi-cell-primary">${row.schoolName()}</span>
                                                    <span class="cepi-cell-meta">EEM ${row.buildingCode()}</span>
                                                </div>
                                            </th>
                                            <td class="b3c-num">${row.gradeLevel()}</td>
                                            <td><code class="cepi-code b3c-num">${row.disabilityCode()}</code> / <code class="cepi-code b3c-num">${row.programCode()}</code></td>
                                            <td class="b3c-num">${row.sec52Headcount()} · ${CepiWorkbenchController.formatFte4(row.sec52Fte())}</td>
                                            <td class="b3c-num">${row.sec53aHeadcount()} · ${CepiWorkbenchController.formatFte4(row.sec53aFte())}</td>
                                            <td class="b3c-num"><span class="cepi-cell-primary">${CepiWorkbenchController.formatFte4(row.totalSpedFte())}</span></td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    </section>
                @endif
            @endif
        @endif
    </div>
    `
)
