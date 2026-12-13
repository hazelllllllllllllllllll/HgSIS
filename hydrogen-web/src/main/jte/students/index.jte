@import org.hydrogen.domain.enrollment.SearchPage
@import org.hydrogen.domain.enrollment.SearchQuery
@param String districtName
@param boolean privacyBlurred
@param SearchQuery query
@param SearchPage results
@param int pageNo
@param long pageCount
@param boolean canEdit
@template.layout.b3c_shell(
    pageTitle = "Students",
    districtName = districtName,
    schoolName = "All schools",
    privacyBlurred = privacyBlurred,
    currentPath = query.text().isEmpty() ? "/students" : "/students?q=" + java.net.URLEncoder.encode(query.text(), java.nio.charset.StandardCharsets.UTF_8),
    activeModule = "Students",
    stepper = @`<span class="b3c-list-meta"><b>${results.total()}</b> students</span>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><span class="b3c-tree-item is-active" aria-current="page">Student List</span></li>
            <li><a class="b3c-tree-item" href="/students/new">New Student</a></li>
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
        <div class="b3c-sec-head"><span>Students</span><span class="b3c-sec-meta">${districtName}</span></div>
        <form class="sx-search" method="get" action="/students" role="search">
            <label class="b3c-sr-only" for="sx-q">Search students</label>
            <input id="sx-q" type="search" name="q" value="${query.text()}" placeholder="Name, student number, or grade=10;school=canton" autocomplete="off">
            <button type="submit" class="sx-button">Search</button>
        </form>
        <details class="sx-help">
            <summary>Query syntax</summary>
            <ul>
                <li><a href="/students?q=grade%3D10">grade=10</a>, <a href="/students?q=grade%3A9-12">grade:9-12</a>, gr:9,10: the grade</li>
                <li><a href="/students?q=school%3Acanton">school:canton</a>: part of a school's name</li>
                <li><a href="/students?q=role%3Dcenter_program">role=center_program</a>: the kind of enrollment (home, operating_shared_time, nonpublic_shared_time, center_program)</li>
                <li><a href="/students?q=status%3Dwithdrawn">status=withdrawn</a> or status=all: students who have left</li>
                <li>id=1001 or uic=99402: the start of a student number or state ID</li>
                <li>Separate filters with a space or a semicolon: grade=10;school=canton garcia</li>
            </ul>
        </details>
        @if(!query.ignored().isEmpty())
            <p class="sx-warn" role="status">Not understood, so left out of the search: @for(var ignored : query.ignored())<code>${ignored}</code> @endfor</p>
        @endif
        @if(results.rows().isEmpty())
            <p class="b3c-note">No students match. Try fewer words, or <a class="sx-link" href="/students?q=status%3Dall">include students who have left</a>.</p>
        @else
            <div class="sx-table-wrap">
            <table class="b3c-table">
                <caption class="b3c-sr-only">Students</caption>
                <thead>
                    <tr><th scope="col">Name</th><th scope="col">Student no.</th><th scope="col">State ID</th><th scope="col">Grade</th><th scope="col">School</th><th scope="col">Status</th></tr>
                </thead>
                <tbody>
                    @for (var row : results.rows())
                        <tr>
                            <td><a href="/students/${row.id()}/record${query.text().isEmpty() ? "" : "?q=" + java.net.URLEncoder.encode(query.text(), java.nio.charset.StandardCharsets.UTF_8)}"><span data-pii-blur>${row.displayName()}</span></a></td>
                            <td class="b3c-num"><span data-pii-blur>${row.sisId()}</span></td>
                            <td class="b3c-num">@if(row.stateStudentId() != null)<span data-pii-blur>${row.stateStudentId()}</span>@else Not on file@endif</td>
                            <td class="b3c-num">@if(row.gradeLevel() != null)${row.gradeLevel()}@else Not on file@endif</td>
                            <td>${row.schoolName()}</td>
                            <td>${row.status()}</td>
                        </tr>
                    @endfor
                </tbody>
            </table>
            </div>
            @if(pageCount > 1)
                <nav class="sx-pager" aria-label="Pages">
                    @if(pageNo > 1)<a href="/students?q=${java.net.URLEncoder.encode(query.text(), java.nio.charset.StandardCharsets.UTF_8)}&amp;page=${pageNo - 1}" rel="prev">‹ Previous page</a>@endif
                    <span>Page ${pageNo} of ${pageCount}</span>
                    @if(pageNo < pageCount)<a href="/students?q=${java.net.URLEncoder.encode(query.text(), java.nio.charset.StandardCharsets.UTF_8)}&amp;page=${pageNo + 1}" rel="next">Next page ›</a>@endif
                </nav>
            @endif
        @endif
        </div>
    `,
    rail = @`
        @if(canEdit)
            <a class="b3c-primary sx-rail-primary" href="/students/new">New Student</a>
        @else
            <button type="button" class="b3c-primary" disabled>New Student</button>
            <p class="sx-hint">Sign in to add students.</p>
        @endif
        <h2 class="b3c-act-head">Search</h2>
        <ul class="b3c-act-list">
            <li><a class="b3c-act-link" href="/students?q=status%3Dall">All students</a></li>
            <li><a class="b3c-act-link" href="/students?q=status%3Dwithdrawn">Withdrawn</a></li>
        </ul>
    `
)
