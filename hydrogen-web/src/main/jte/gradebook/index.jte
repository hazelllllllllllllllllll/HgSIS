@import java.util.List
@import org.hydrogen.domain.grading.gradebook.GradebookModels.AccessibleSection
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param List<AccessibleSection> sections
<%-- The teacher's classes: one flat box with a full-width table, no tree and no rail. The page's one title is the
     shell's heading; "Can edit" and "Read-only" stay as words in the access chips. --%>
@template.layout.b3c_shell(
    pageTitle = "Gradebook",
    districtName = districtName,
    schoolName = sections.isEmpty() ? "Gradebook" : sections.get(0).section().teachingBuildingName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Gradebook",
    heading = "Gradebook",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${sections.size()}</b> ${sections.size() == 1 ? "class" : "classes"}</span>`,
    extraCss = "/css/students.css,/css/gradebook.css",
    main = @`
        <div class="gb-page" data-gradebook-index>
            <section class="b3c-box b3c-box--flush" aria-labelledby="gb-classes-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="gb-classes-title">Your classes</h2><span class="b3c-box__meta">Open a class to enter scores, manage categories and sync term marks</span></div>
                @if (sections.isEmpty())
                    <p class="b3c-box__empty">You are not assigned to any class gradebook this school year.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Classes you can open</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Class</th>
                                    <th scope="col">Section</th>
                                    <th scope="col">Period</th>
                                    <th scope="col">Building</th>
                                    <th scope="col">Access</th>
                                    <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var entry : sections)
                                    !{var sec = entry.section();}
                                    <tr>
                                        <td class="admin-list__name"><a class="sx-link" href="/gradebook/sections/${sec.sectionId()}">${sec.courseCode()} <span class="b3c-quiet">· ${sec.courseTitle()}</span></a></td>
                                        <td class="b3c-num">§${sec.sectionNumber()}</td>
                                        <td class="b3c-num">${sec.periodCode() != null ? sec.periodCode() : "—"}</td>
                                        <td>${sec.teachingBuildingName()}</td>
                                        <td>
                                            @if (entry.editable())
                                                <span class="b3c-chip b3c-chip--info">Can edit</span>
                                            @else
                                                <span class="b3c-chip">Read-only</span>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            <a class="app-button app-button--standard" href="/attendance/sections/${sec.sectionId()}">Attendance</a>
                                            <a class="app-button app-button--standard" href="/attendance/sections/${sec.sectionId()}/seating">Seating</a>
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
