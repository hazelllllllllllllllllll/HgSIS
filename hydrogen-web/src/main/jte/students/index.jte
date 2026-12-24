@import org.hydrogen.domain.enrollment.SearchPage
@import org.hydrogen.domain.enrollment.SearchQuery
@import org.hydrogen.web.security.TemplateSecurity
@import org.hydrogen.web.ui.shell.UiShellContext
@param String districtName
@param boolean privacyBlurred
@param SearchQuery query
@param SearchPage results
@param int pageNo
@param long pageCount
@param boolean canEdit
!{String q = query.text();}
!{String qParam = java.net.URLEncoder.encode(q, java.nio.charset.StandardCharsets.UTF_8);}
!{var terms = UiShellContext.terminology();}
!{boolean mtssOnly = UiShellContext.isMtssStandalone();}
<%-- The directory: one column. The page header holds the one main action; the saved lists are pivots; then the
     search toolbar and a table as wide as the page. --%>
@template.layout.b3c_shell(
    pageTitle = "Students",
    districtName = districtName,
    schoolName = "All " + terms.buildingPlural().toLowerCase(java.util.Locale.ROOT),
    privacyBlurred = privacyBlurred,
    currentPath = q.isEmpty() ? "/students" : "/students?q=" + qParam,
    activeModule = "Students",
    extraCss = "/css/students.css,/css/action_center.css",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${results.total()}</b> students</span>`,
    heading = "Students",
    headerActions = @`
        @if (mtssOnly)
            <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "sync")Synced from ${UiShellContext.hostSisLabel()}</span>
            @if (UiShellContext.navigation() != null && UiShellContext.navigation().canManageDistrictSettings())
                <a class="app-button app-button--standard" href="/district/mtss-sync">@template.layout.icon(name = "upload_file")Sync data</a>
            @endif
        @else
            <a class="app-button app-button--standard" href="/students/action-center">@template.layout.icon(name = "bolt")Student Action Center</a>
            <a class="app-button app-button--standard" href="/printing">@template.layout.icon(name = "article")Bulk Print Center</a>
            @if(canEdit)
                <a class="app-button app-button--main" href="/students/new">@template.layout.icon(name = "person_add")New student</a>
            @else
                <button type="button" class="app-button app-button--main" disabled title="Sign in to add students.">@template.layout.icon(name = "person_add")New student</button>
            @endif
        @endif
    `,
    pivots = @`
        @template.layout.pivot(label = "Active", href = "/students", current = q.isEmpty())
        @template.layout.pivot(label = "All students", href = "/students?q=status%3Dall", current = q.equals("status=all"))
        @template.layout.pivot(label = "Withdrawn", href = "/students?q=status%3Dwithdrawn", current = q.equals("status=withdrawn"))
    `,
    main = @`
        <div class="sx-page">
        <div class="sis-toolbar b3c-toolbar">
            <form class="sis-search-form" method="get" action="/students" role="search">
                <div class="app-field">
                    <label class="app-field__label" for="sx-q">Search students</label>
                    <input id="sx-q" class="app-field__input" type="search" name="q" value="${q}" placeholder="Name, ${terms.localIdLabel()}, ${terms.stateIdLabel()}, or grade=10" autocomplete="off">
                </div>
                <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "search")<span class="app-button__label">Search</span></button>
            </form>
        </div>
        <details class="sx-help">
            <summary>Query syntax</summary>
            <ul>
                <li><a href="/students?q=grade%3D10">grade=10</a>, <a href="/students?q=grade%3A9-12">grade:9-12</a>, gr:9,10: the grade</li>
                <li><a href="/students?q=school%3Alincoln">school:lincoln</a>: part of a school's name</li>
                <li><a href="/students?q=role%3Dcenter_program">role=center_program</a>: the kind of enrollment (home, operating_shared_time, nonpublic_shared_time, center_program)</li>
                <li><a href="/students?q=status%3Dwithdrawn">status=withdrawn</a> or status=all: students who have left</li>
                <li>id=1001 or uic=99402: the start of a ${terms.localIdLabel()} or ${terms.stateIdLabel()}</li>
                <li>Separate filters with a space or a semicolon: grade=10;school=lincoln garcia</li>
            </ul>
        </details>
        @if(!query.ignored().isEmpty())
            <p class="sx-warn" role="status">Not understood, so left out of the search: @for(var ignored : query.ignored())<code>${ignored}</code> @endfor</p>
        @endif
        @if(!q.isEmpty())
            <p class="admin-list__help" role="status" aria-live="polite">Students matching “${q}”.</p>
        @endif
        @if (!mtssOnly)
            <div class="sac-dir-bar" data-sac-directory-bar role="region" aria-label="Selected students actions" aria-live="polite" hidden>
                <div class="sac-dir-bar__info">
                    @template.layout.icon(name = "bolt")
                    <span class="sac-dir-bar__count b3c-num" data-sac-directory-count>0 students selected</span>
                </div>
                <div class="sac-dir-bar__actions">
                    <a class="app-button sac-dir-bar__cta" href="/students/action-center" data-sac-directory-open>@template.layout.icon(name = "bolt")Open in Student Action Center</a>
                    <button type="button" class="app-button sac-dir-bar__clear" data-sac-directory-clear>@template.layout.icon(name = "clear")Clear</button>
                </div>
            </div>
        @endif
        <div class="admin-list b3c-list b3c-box b3c-box--flush">
        @if(results.rows().isEmpty())
            <p class="admin-list__empty b3c-note">No students match. Try fewer words, or <a class="sx-link" href="/students?q=status%3Dall">include students who have left</a>.</p>
        @else
            <div class="admin-list__scroll">
            <table class="admin-list__table b3c-table-wide" data-sac-directory-table>
                <caption class="visually-hidden">Students</caption>
                <thead>
                    <tr><th scope="col">Name</th><th scope="col">Grade</th><th scope="col">${terms.buildingSingular()}</th><th scope="col">${terms.localIdLabel()}</th><th scope="col">${terms.stateIdLabel()}</th><th scope="col">Status</th></tr>
                </thead>
                <tbody>
                    @for (var row : results.rows())
                        !{String statusDisplay = row.status() == null || row.status().isBlank() ? "" : Character.toUpperCase(row.status().charAt(0)) + row.status().substring(1).replace('_', ' ');}
                        <tr class="student-result" data-student-id="${row.id()}">
                            <td class="admin-list__name" data-head="Name"><a href="/students/${row.id()}/record${q.isEmpty() ? "" : "?q=" + qParam}"><span data-pii-blur>${row.displayName()}</span></a></td>
                            <td class="b3c-num" data-head="Grade">@if(row.gradeLevel() != null)${row.gradeLevel()}@else<span class="b3c-quiet">Not on file</span>@endif</td>
                            <td data-head="${terms.buildingSingular()}">${row.schoolName()}</td>
                            <td class="b3c-num" data-head="${terms.localIdLabel()}"><span data-pii-blur>${row.sisId()}</span></td>
                            <td class="b3c-num" data-head="${terms.stateIdLabel()}">@if(row.stateStudentId() != null)<span data-pii-blur>${row.stateStudentId()}</span>@else<span class="b3c-quiet">Not on file</span>@endif</td>
                            <td data-head="Status"><span class="b3c-chip b3c-chip--status ${"active".equalsIgnoreCase(row.status()) ? "b3c-chip--ok" : "b3c-chip--warn"}">${statusDisplay}</span></td>
                        </tr>
                    @endfor
                </tbody>
            </table>
            </div>
        @endif
        </div>
        @if(pageCount > 1)
            <nav class="sx-pager" aria-label="Pages">
                @if(pageNo > 1)<a href="/students?q=${qParam}&amp;page=${pageNo - 1}" rel="prev">‹ Previous page</a>@endif
                <span>Page <span class="b3c-num">${pageNo}</span> of <span class="b3c-num">${pageCount}</span></span>
                @if(pageNo < pageCount)<a href="/students?q=${qParam}&amp;page=${pageNo + 1}" rel="next">Next page ›</a>@endif
            </nav>
        @endif
        @if (!mtssOnly)
            <script src="/js/student_action_center.js" defer nonce="${TemplateSecurity.cspNonce()}"></script>
        @endif
        </div>
    `
)
