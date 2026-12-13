@import org.hydrogen.hub.service.CountySummaryView
@param CountySummaryView summary
@param String activeTab
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <title>County Superintendent Hub · Hydrogen SIS</title>
    <link rel="stylesheet" href="/css/county_hub.css">
</head>
<body class="frame frame--side school-color--blue">
<a class="skip-link" href="#county-main">Skip to county aggregate data</a>
<div class="b3c-shell" data-b3c-shell>
    <header class="frame-bar">
        <span class="frame-bar__name">Hydrogen SIS · County Superintendent Hub</span>
        <div class="frame-suite">
            <span class="frame-suite__item hub-dmz">Aggregate DMZ · Zero Student PII</span>
            @if (summary.latestSnapshotDate() != null)
                <span class="frame-suite__item b3c-num">Snapshot ${summary.latestSnapshotDate().toString()}</span>
            @endif
        </div>
    </header>

    <div class="frame-body">
        <nav class="frame-quick-launch" aria-label="County Hub Views" data-b3c-tabstrip>
            <ul class="frame-group">
                <li>
                    @if ("briefing".equals(activeTab))
                        <a class="frame-menu-item is-active" href="/county?tab=briefing" aria-current="page">Briefing</a>
                    @else
                        <a class="frame-menu-item" href="/county?tab=briefing">Briefing</a>
                    @endif
                </li>
                <li>
                    @if ("scorecard".equals(activeTab))
                        <a class="frame-menu-item is-active" href="/county?tab=scorecard" aria-current="page">Scorecard</a>
                    @else
                        <a class="frame-menu-item" href="/county?tab=scorecard">Scorecard</a>
                    @endif
                </li>
                <li>
                    @if ("alerts".equals(activeTab))
                        <a class="frame-menu-item is-active" href="/county?tab=alerts" aria-current="page">Alerts</a>
                    @else
                        <a class="frame-menu-item" href="/county?tab=alerts">Alerts</a>
                    @endif
                </li>
            </ul>
        </nav>

        <main id="county-main" tabindex="-1">
            <div class="frame-page-header">
                <div class="frame-page-header__text">
                    <nav class="frame-breadcrumb" aria-label="Breadcrumb">
                        <ol><li>County Superintendent Hub · ${summary.schoolYear()}</li></ol>
                    </nav>
                    <h1 class="app-header-title">County Aggregate Overview</h1>
                </div>
                <section class="app-header-actions" aria-label="Reporting">
                    <span class="b3c-num hub-meta">${summary.reportingDistrictCount()} of ${summary.activeDistrictCount()} districts reporting · Threshold &lt;${summary.suppressionThreshold()}</span>
                </section>
            </div>
            <p class="hub-lede">
                District totals only. Small cells under ${summary.suppressionThreshold()} students and near-100% complements are automatically suppressed.
                <span class="b3c-badge b3c-badge-info">FERPA Protected (&lt;${summary.suppressionThreshold()})</span>
            </p>

            <div class="b3c-body">
                <aside class="b3c-tree" aria-label="County Navigation" data-b3c-tree>
                    <h2 class="b3c-tree-head">Views</h2>
                    <ul class="b3c-tree-list">
                        <li>
                            <a class="b3c-tree-item${"briefing".equals(activeTab) ? " is-active" : ""}" href="/county?tab=briefing">
                                <span>Morning Briefing</span>
                                <span class="b3c-tree-count">${summary.activeDistrictCount()}</span>
                            </a>
                        </li>
                        <li>
                            <a class="b3c-tree-item${"scorecard".equals(activeTab) ? " is-active" : ""}" href="/county?tab=scorecard">
                                <span>District Scorecard</span>
                                <span class="b3c-tree-count">${summary.reportingDistrictCount()}</span>
                            </a>
                        </li>
                        <li>
                            <a class="b3c-tree-item${"alerts".equals(activeTab) ? " is-active" : ""}" href="/county?tab=alerts">
                                <span>Active Alerts</span>
                                <span class="b3c-tree-count">${summary.alerts().size()}</span>
                            </a>
                        </li>
                    </ul>
                </aside>

                <div class="b3c-sheet">
                    <section class="b3c-kpi-grid" aria-label="County Totals">
                        <div class="b3c-kpi">
                            <div class="b3c-kpi-label">County Enrollment (Unsuppressed)</div>
                            <div class="b3c-kpi-value">${CountySummaryView.formatCount(summary.countyTotalEnrollment())}</div>
                        </div>
                        <div class="b3c-kpi">
                            <div class="b3c-kpi-label">Weighted Attendance Rate</div>
                            <div class="b3c-kpi-value">${summary.countyAttendanceRate().displayLabel()}</div>
                        </div>
                        <div class="b3c-kpi">
                            <div class="b3c-kpi-label">Chronic Absenteeism</div>
                            <div class="b3c-kpi-value">${CountySummaryView.formatCount(summary.countyChronicAbsentCount())}</div>
                        </div>
                        <div class="b3c-kpi">
                            <div class="b3c-kpi-label">Weighted Graduation Rate</div>
                            <div class="b3c-kpi-value">${summary.countyGraduationRate().displayLabel()}</div>
                        </div>
                    </section>

                    @if (!"alerts".equals(activeTab))
                        <div class="b3c-sec-head">
                            <span>District Aggregate Snapshots</span>
                            <span class="b3c-sec-meta">${summary.districts().size()} districts · ${summary.suppressedDistrictCount()} with small-cell suppression</span>
                        </div>
                        <div class="b3c-table-wrap" role="region" aria-label="District aggregate snapshots" tabindex="0">
                            <table class="b3c-table">
                                <thead>
                                <tr>
                                    <th scope="col">District</th>
                                    <th scope="col">Code</th>
                                    <th scope="col" class="b3c-num">Enrollment</th>
                                    <th scope="col" class="b3c-num">Attendance</th>
                                    <th scope="col" class="b3c-num">Chronic Absent</th>
                                    <th scope="col" class="b3c-num">Graduation</th>
                                    <th scope="col">Status</th>
                                </tr>
                                </thead>
                                <tbody>
                                @if (summary.districts().isEmpty())
                                    <tr>
                                        <td colspan="7">No active district snapshots are currently available.</td>
                                    </tr>
                                @else
                                    @for (var row : summary.districts())
                                        <tr>
                                            <td>${row.displayName()}</td>
                                            <td class="b3c-num">${row.districtCode()}</td>
                                            <td class="b3c-num">
                                                @if (!row.reported())
                                                    Not reported
                                                @elseif (row.enrollment().suppressed())
                                                    <span class="b3c-suppressed" title="Suppressed under FERPA small-cell threshold">${row.enrollment().displayLabel()}</span>
                                                @else
                                                    ${CountySummaryView.formatCount(row.enrollment())}
                                                @endif
                                            </td>
                                            <td class="b3c-num">
                                                @if (row.attendanceRate().suppressed())
                                                    <span class="b3c-suppressed" title="Suppressed under FERPA small-cell threshold">${row.attendanceRate().displayLabel()}</span>
                                                @else
                                                    ${row.attendanceRate().displayLabel()}
                                                @endif
                                            </td>
                                            <td class="b3c-num">
                                                @if (!row.reported())
                                                    Not reported
                                                @elseif (row.chronicAbsent().suppressed())
                                                    <span class="b3c-suppressed" title="Suppressed under FERPA small-cell threshold">${row.chronicAbsent().displayLabel()}</span>
                                                @else
                                                    ${CountySummaryView.formatCount(row.chronicAbsent())}
                                                @endif
                                            </td>
                                            <td class="b3c-num">
                                                @if (row.graduationRate().suppressed())
                                                    <span class="b3c-suppressed" title="Suppressed under FERPA small-cell threshold">${row.graduationRate().displayLabel()}</span>
                                                @else
                                                    ${row.graduationRate().displayLabel()}
                                                @endif
                                            </td>
                                            <td>
                                                @if (!row.reported())
                                                    <span class="b3c-badge b3c-badge-warning">Not Reported</span>
                                                @elseif (row.hasSuppressedCells())
                                                    <span class="b3c-badge">Suppressed Cells</span>
                                                @else
                                                    <span class="b3c-badge b3c-badge-info">Reported</span>
                                                @endif
                                            </td>
                                        </tr>
                                    @endfor
                                @endif
                                </tbody>
                            </table>
                        </div>
                    @endif

                    <div class="b3c-sec-head">
                        <span>Active County Alerts</span>
                        <span class="b3c-sec-meta">${summary.alerts().size()} unacknowledged</span>
                    </div>
                    <div class="b3c-table-wrap" role="region" aria-label="Active county alerts" tabindex="0">
                        <table class="b3c-table">
                            <thead>
                            <tr>
                                <th scope="col">Severity</th>
                                <th scope="col">District</th>
                                <th scope="col">Category</th>
                                <th scope="col">Summary</th>
                            </tr>
                            </thead>
                            <tbody>
                            @if (summary.alerts().isEmpty())
                                <tr>
                                    <td colspan="4">No unacknowledged county alerts.</td>
                                </tr>
                            @else
                                @for (var alert : summary.alerts())
                                    <tr>
                                        <td>
                                            @if ("critical".equalsIgnoreCase(alert.severity()))
                                                <span class="b3c-badge b3c-badge-critical">${alert.severityLabel()}</span>
                                            @elseif ("warning".equalsIgnoreCase(alert.severity()))
                                                <span class="b3c-badge b3c-badge-warning">${alert.severityLabel()}</span>
                                            @else
                                                <span class="b3c-badge b3c-badge-info">${alert.severityLabel()}</span>
                                            @endif
                                        </td>
                                        <td>${alert.districtName()}</td>
                                        <td>${alert.category()}</td>
                                        <td>${alert.summaryText()}</td>
                                    </tr>
                                @endfor
                            @endif
                            </tbody>
                        </table>
                    </div>
                </div>

                <aside class="b3c-actions" aria-label="Provenance and Actions" data-b3c-actions>
                    <a class="b3c-primary" href="/county/api/summary">View JSON Summary</a>

                    <h2 class="b3c-act-head">Views</h2>
                    <ul class="b3c-act-list">
                        <li><a class="b3c-act-link" href="/county?tab=briefing">Briefing View</a></li>
                        <li><a class="b3c-act-link" href="/county?tab=scorecard">Scorecard View</a></li>
                        <li><a class="b3c-act-link" href="/county?tab=alerts">Alerts View</a></li>
                    </ul>

                    <h2 class="b3c-act-head">How This Was Made</h2>
                    <div class="b3c-rail-card">
                        County totals sum unsuppressed district rows only (${summary.suppressedDistrictCount()} district(s) had cells withheld under the &lt;${summary.suppressionThreshold()} rule).
                    </div>
                    <div class="b3c-rail-card">
                        No student names, identifiers, or district database pools exist in this DMZ module.
                    </div>
                </aside>
            </div>
        </main>
    </div>
</div>
</body>
</html>
