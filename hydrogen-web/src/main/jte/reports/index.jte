@import java.util.List
@import org.hydrogen.domain.reports.BlockReport
@import org.hydrogen.web.reports.ReportsController.NewReportForm
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param List<BlockReport> reports
@param NewReportForm form
@param boolean mayShareDistrict
@param String error
@param String notice
<%-- Saved reports: a full-width table of the reports the person may open, and the new-report form as its own flat box.
     Every field name is unchanged. --%>
@template.layout.b3c_shell(
    pageTitle = "Saved Reports",
    heading = "Saved Reports",
    districtName = districtName,
    schoolName = "Data workspace",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Data",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${reports.size()}</b> reports</span>`,
    headerActions = @`<a class="app-button app-button--main" href="#new-report">@template.layout.icon(name = "add")New report</a>`,
    pivots = @`@template.data.pivots(current = "reports")`,
    extraCss = "/css/students.css,/css/ai.css",
    main = @`
        <div class="ai-page">
            @if (error != null)
                <p class="sx-problems" role="alert">${error}</p>
            @endif
            @if (notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="reports-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="reports-title">Saved reports</h2><span class="b3c-box__meta">${districtName}</span></div>
                @if (reports.isEmpty())
                    <p class="b3c-box__empty">No saved reports have been created yet.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Saved reports visible to you</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Title</th>
                                    <th scope="col" class="b3c-table-wide__num">Blocks</th>
                                    <th scope="col">Visibility</th>
                                    <th scope="col" class="b3c-table-wide__actions"><span class="b3c-sr-only">Action</span></th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (BlockReport report : reports)
                                    <tr>
                                        <td class="admin-list__name"><a href="/reports/${report.id()}">${report.title()}</a></td>
                                        <td class="b3c-table-wide__num b3c-num">${report.blocks().size()}</td>
                                        <td>
                                            @if (report.sharedWithDistrict())
                                                <span class="b3c-chip b3c-chip--info">Shared district-wide</span>
                                            @else
                                                <span class="b3c-chip">Private</span>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            <form method="post" action="/home/tiles/pin-report/${report.id()}" class="sx-inline">
                                                @template.layout.csrf()
                                                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "push_pin")Pin to Home</button>
                                            </form>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box" id="new-report" aria-labelledby="new-report-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="new-report-title">New saved report</h2><span class="b3c-box__meta">Queries run read-only over reporting views</span></div>
                <form method="post" action="/reports">
                    @template.layout.csrf()
                    <div class="ai-config">
                        <label for="report-title">Title</label>
                        <div><input id="report-title" name="title" type="text" maxlength="200" required value="${form.title()}"></div>
                        <label for="report-desc">Description</label>
                        <div><input id="report-desc" name="description" type="text" maxlength="1000" value="${form.description()}"></div>
                        <label for="block-kind">Primary block kind</label>
                        <div>
                            <select id="block-kind" name="blockKind">
                                <option value="metric" selected="${"metric".equals(form.blockKind())}">Metric</option>
                                <option value="table" selected="${"table".equals(form.blockKind())}">Table</option>
                                <option value="chart" selected="${"chart".equals(form.blockKind())}">Chart</option>
                            </select>
                        </div>
                        <label for="block-title">Block title</label>
                        <div><input id="block-title" name="blockTitle" type="text" maxlength="160" value="${form.blockTitle()}"></div>
                        <label for="block-sql">Block SQL (reporting.*)</label>
                        <div><textarea id="block-sql" name="blockSql" rows="3">${form.blockSql()}</textarea></div>
                        <label for="blocks-json">Multi-block JSON (optional)</label>
                        <div><textarea id="blocks-json" name="blocksJson" rows="3">${form.blocksJson()}</textarea></div>
                        @if (mayShareDistrict)
                            <label for="report-shared">Share district-wide</label>
                            <div><input id="report-shared" name="sharedWithDistrict" type="checkbox" value="true" checked="${form.sharedWithDistrict()}"></div>
                        @endif
                    </div>
                    <div class="ai-form-actions"><button type="submit" class="app-button app-button--main">Create report</button></div>
                </form>
            </section>

            <section class="b3c-box" aria-labelledby="count-only-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="count-only-title">Count-only email</h2></div>
                <p class="ai-see">Reports containing only aggregate counts and percentages can be scheduled for recurring email summaries without exposing student PII.</p>
            </section>
        </div>
    `
)
