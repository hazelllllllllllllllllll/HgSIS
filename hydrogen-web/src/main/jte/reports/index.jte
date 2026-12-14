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
@template.layout.b3c_shell(
    pageTitle = "Block reports",
    districtName = districtName,
    schoolName = "Data workspace",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Data",
    stepper = @`<span class="b3c-list-meta"><b>${reports.size()}</b> reports</span>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><span class="b3c-tree-item is-active" aria-current="page">Block reports</span></li>
            <li><a class="b3c-tree-item" href="/ai">Ask AI</a></li>
        </ul>
    `,
    main = @`
        <h1 class="b3c-name">Block reports</h1>
        @if (error != null)
            <p class="b3c-flag b3c-flag-warn" role="alert">${error}</p>
        @endif
        @if (notice != null)
            <p class="b3c-flag" role="status">${notice}</p>
        @endif

        <div class="b3c-sec-head">
            <span>@template.layout.icon(name = "analytics")Saved reports</span>
            <span class="b3c-sec-meta">${districtName}</span>
        </div>
        @if (reports.isEmpty())
            <p class="b3c-note">No block reports have been created yet.</p>
        @else
            <table class="b3c-table">
                <caption class="b3c-sr-only">Block reports visible to you</caption>
                <thead>
                    <tr>
                        <th scope="col">Title</th>
                        <th scope="col">Blocks</th>
                        <th scope="col">Visibility</th>
                    </tr>
                </thead>
                <tbody>
                    @for (BlockReport report : reports)
                        <tr>
                            <th scope="row"><a href="/reports/${report.id()}">${report.title()}</a></th>
                            <td class="b3c-num">${report.blocks().size()}</td>
                            <td>${report.sharedWithDistrict() ? "Shared district-wide" : "Private"}</td>
                        </tr>
                    @endfor
                </tbody>
            </table>
        @endif

        <div class="b3c-sec-head" id="new-report">
            <span>@template.layout.icon(name = "add")New block report</span>
            <span class="b3c-sec-meta">Queries run read-only over reporting views</span>
        </div>
        <form method="post" action="/reports">
            @template.layout.csrf()
            <table class="b3c-table">
                <tbody>
                    <tr>
                        <th scope="row"><label for="report-title">Title</label></th>
                        <td><input id="report-title" name="title" type="text" maxlength="200" required value="${form.title()}"></td>
                    </tr>
                    <tr>
                        <th scope="row"><label for="report-desc">Description</label></th>
                        <td><input id="report-desc" name="description" type="text" maxlength="1000" value="${form.description()}"></td>
                    </tr>
                    <tr>
                        <th scope="row"><label for="block-kind">Primary block kind</label></th>
                        <td>
                            <select id="block-kind" name="blockKind">
                                <option value="metric" selected="${"metric".equals(form.blockKind())}">Metric</option>
                                <option value="table" selected="${"table".equals(form.blockKind())}">Table</option>
                                <option value="chart" selected="${"chart".equals(form.blockKind())}">Chart</option>
                            </select>
                        </td>
                    </tr>
                    <tr>
                        <th scope="row"><label for="block-title">Block title</label></th>
                        <td><input id="block-title" name="blockTitle" type="text" maxlength="160" value="${form.blockTitle()}"></td>
                    </tr>
                    <tr>
                        <th scope="row"><label for="block-sql">Block SQL (reporting.*)</label></th>
                        <td><textarea id="block-sql" name="blockSql" rows="3">${form.blockSql()}</textarea></td>
                    </tr>
                    <tr>
                        <th scope="row"><label for="blocks-json">Multi-block JSON (optional)</label></th>
                        <td><textarea id="blocks-json" name="blocksJson" rows="3">${form.blocksJson()}</textarea></td>
                    </tr>
                    @if (mayShareDistrict)
                        <tr>
                            <th scope="row"><label for="report-shared">Share district-wide</label></th>
                            <td><input id="report-shared" name="sharedWithDistrict" type="checkbox" value="true" checked="${form.sharedWithDistrict()}"></td>
                        </tr>
                    @endif
                </tbody>
            </table>
            <button type="submit" class="b3c-primary">Create report</button>
        </form>
    `,
    rail = @`
        <a class="b3c-primary" href="#new-report">New report</a>
        <h2 class="b3c-act-head">Count-only email</h2>
        <p class="b3c-note">
            Reports containing only aggregate counts and percentages can be scheduled for recurring email summaries without exposing student PII.
        </p>
    `
)
