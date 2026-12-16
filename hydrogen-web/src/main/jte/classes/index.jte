@import java.util.List
@import org.hydrogen.domain.classes.ClassWorkspaceModels.SwitchableClass
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SwitchableClass> classes
<%-- My Classes Hub (/classes): flat card grid giving teachers and staff instant entry into every class workspace. --%>
@template.layout.b3c_shell(
    pageTitle = "My Classes",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Classes",
    linkModuleCrumb = false,
    heading = "My Classes",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${classes.size()}</b> ${classes.size() == 1 ? "class" : "classes"}</span>`,
    extraCss = "/css/class_workspace.css",
    main = @`
        <div class="cls-page" data-cls-index>
            @if (classes.isEmpty())
                <section class="b3c-box" aria-labelledby="cls-empty-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="cls-empty-title">@template.layout.icon(name = "school")No active classes assigned</h2>
                    </div>
                    <p class="b3c-box__empty">You do not have any active class sections assigned for the current school year.</p>
                </section>
            @else
                <div class="cls-card-grid" role="list" aria-label="Accessible classes">
                    @for (var c : classes)
                        <article class="cls-card" role="listitem" data-cls-card="${c.sectionId()}">
                            <div class="cls-card__head">
                                <div class="cls-card__title-wrap">
                                    <a class="cls-card__title" href="/attendance/sections/${c.sectionId()}">${c.courseTitle()}</a>
                                    <p class="cls-card__sub">
                                        <strong class="b3c-num">${c.courseCode()} §${c.sectionNumber()}</strong>
                                        @if (c.room() != null && !c.room().isBlank()) · Room ${c.room()}@endif
                                        · ${c.schoolName()}
                                    </p>
                                </div>
                                @if (c.periodLabel() != null && !c.periodLabel().isBlank())
                                    <span class="b3c-chip b3c-chip--info b3c-num">${c.periodLabel()}</span>
                                @endif
                            </div>

                            <div class="cls-card__meta">
                                <span class="b3c-chip">
                                    @template.layout.icon(name = "groups")<span class="b3c-num">${c.enrolledCount()}</span> ${c.enrolledCount() == 1 ? "student" : "students"}
                                </span>
                                @if (c.standardsEnabled())
                                    <span class="b3c-chip b3c-chip--ok">Standards Enabled</span>
                                @endif
                            </div>

                            <div class="cls-card__links">
                                <a class="app-button app-button--main" href="/attendance/sections/${c.sectionId()}">
                                    @template.layout.icon(name = "fact_check")Attendance
                                </a>
                                <a class="app-button app-button--standard" href="/attendance/sections/${c.sectionId()}/seating">
                                    @template.layout.icon(name = "grid_view")Seating
                                </a>
                                <a class="app-button app-button--standard" href="/gradebook/sections/${c.sectionId()}">
                                    @template.layout.icon(name = "grading")Gradebook
                                </a>
                                <a class="app-button app-button--standard" href="/classes/${c.sectionId()}/roster">
                                    @template.layout.icon(name = "groups")Roster
                                </a>
                                @if (c.standardsEnabled())
                                    <a class="app-button app-button--standard" href="/standards/sections/${c.sectionId()}">
                                        @template.layout.icon(name = "task_alt")Standards
                                    </a>
                                @endif
                            </div>
                        </article>
                    @endfor
                </div>
            @endif
        </div>
    `
)
