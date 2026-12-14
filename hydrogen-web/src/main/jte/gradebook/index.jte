@import java.util.List
@import org.hydrogen.domain.grading.gradebook.GradebookModels.AccessibleSection
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param List<AccessibleSection> sections
@template.layout.b3c_shell(
    pageTitle = "Gradebook",
    districtName = districtName,
    schoolName = sections.isEmpty() ? "Gradebook" : sections.get(0).section().teachingBuildingName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Gradebook",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${sections.size()}</b> classes</span>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item is-active" href="/gradebook" aria-current="page">@template.layout.icon(name = "grading")My Gradebooks</a></li>
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/gradebook.css">
        <div class="gb-page" data-gradebook-index>
            <div class="b3c-sec-head">
                <h1>Gradebook</h1>
                <span class="b3c-sec-meta">Classes you can open</span>
            </div>
            @if (sections.isEmpty())
                <p class="b3c-note">You are not assigned to any class gradebook this school year.</p>
            @else
                <div class="gb-grid-wrap">
                    <table class="gb-table">
                        <thead>
                            <tr>
                                <th scope="col">Class</th>
                                <th scope="col">Section</th>
                                <th scope="col">Period</th>
                                <th scope="col">Building</th>
                                <th scope="col">Access</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var entry : sections)
                                !{var sec = entry.section();}
                                <tr>
                                    <td><a class="sx-link" href="/gradebook/sections/${sec.sectionId()}">${sec.courseCode()} · ${sec.courseTitle()}</a></td>
                                    <td>§${sec.sectionNumber()}</td>
                                    <td>${sec.periodCode() != null ? sec.periodCode() : "—"}</td>
                                    <td>${sec.teachingBuildingName()}</td>
                                    <td>
                                        @if (entry.editable())
                                            <span class="gb-chip gb-chip--accent">Can edit</span>
                                        @else
                                            <span class="gb-chip">Read-only</span>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
        </div>
    `,
    rail = @`
        <h2 class="b3c-act-head">Gradebook</h2>
        <p class="b3c-note">Open a class to enter scores, manage categories, and sync term marks.</p>
    `
)
