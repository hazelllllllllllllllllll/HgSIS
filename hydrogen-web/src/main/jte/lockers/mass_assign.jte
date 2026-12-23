@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.lockers.LockerParkingModels.HomeroomOption
@import org.hydrogen.domain.lockers.LockerParkingModels.MassAssignPreview
@import org.hydrogen.domain.lockers.LockerParkingModels.SchoolAccess
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param SchoolAccess access
@param List<String> buildings
@param List<String> hallways
@param List<String> gradeLevels
@param List<HomeroomOption> homerooms
@param String selectedGradeLevel
@param Long selectedHomeroomSectionId
@param String selectedBuilding
@param String selectedHallway
@param MassAssignPreview preview = null
@param String notice = null
@param String error = null
!{String q = "?schoolId=" + selectedSchoolId;}
!{int eligibleCount = preview != null ? preview.eligibleUnassignedStudents() : 0;}
!{int openLockerCount = preview != null ? preview.availableLockers() : 0;}
!{int plannedCount = preview != null ? preview.plannedAssignments() : 0;}
!{int overflowCount = preview != null ? preview.unassignedOverflowCount() : 0;}
@template.layout.b3c_shell(
    pageTitle = "Mass Locker Assignment",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Lockers",
    heading = "Mass Locker Assignment",
    stepper = @`<span class="b3c-list-meta">Dry-run preview + atomic commit · <b class="b3c-num">${plannedCount}</b> planned</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/lockers${q}">Back to inventory</a>`,
    pivots = @`
        @template.layout.pivot(label = "Inventory + Assignments", href = "/lockers" + q, current = false)
        @template.layout.pivot(label = "Mass Assign", href = "/lockers/mass-assign" + q, current = true)
        @template.layout.pivot(label = "Combinations + Rotation", href = "/lockers/rotate" + q, current = false)
        @template.layout.pivot(label = "Quick Lookup", href = "/lockers/lookup" + q, current = false)
    `,
    extraCss = "/css/students.css,/css/lockers.css",
    main = @`
        <div class="lk-page">
            @if (notice != null && !notice.isBlank())
                <div class="lk-banner lk-banner--ok" role="status">
                    <div class="lk-banner__body"><p class="lk-banner__title">${notice}</p></div>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="lk-banner lk-banner--danger" role="alert">
                    <div class="lk-banner__body"><p class="lk-banner__title">${error}</p></div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Mass assignment preview counts">
                <div class="lk-fig--accent">
                    <dt>Unassigned students</dt>
                    <dd class="b3c-num">${eligibleCount}</dd>
                    <dd class="lk-fig__sub">Matching grade + homeroom</dd>
                </div>
                <div>
                    <dt>Available lockers</dt>
                    <dd class="b3c-num">${openLockerCount}</dd>
                    <dd class="lk-fig__sub">In service in chosen hallway</dd>
                </div>
                <div class="lk-fig--ok">
                    <dt>Ready to assign</dt>
                    <dd class="b3c-num">${plannedCount}</dd>
                    <dd class="lk-fig__sub">Sorted alphabetically by student</dd>
                </div>
                <div class="${overflowCount > 0 ? "lk-fig--warn" : "lk-fig--ok"}">
                    <dt>Remaining overflow</dt>
                    <dd class="b3c-num">${overflowCount}</dd>
                    <dd class="lk-fig__sub">Students needing more lockers</dd>
                </div>
            </dl>

            <section class="b3c-box" aria-labelledby="lk-ma-filter-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="lk-ma-filter-title">Target students + locker bank</h2>
                    <span class="b3c-box__meta">We preview pairings before anything is saved</span>
                </div>
                <form class="lk-form-grid lk-form-grid--three" method="get" action="/lockers/mass-assign">
                    @if (schools.size() > 1)
                        <div class="app-field">
                            <label class="app-field__label" for="lk-ma-school">School</label>
                            <select class="app-field__select" id="lk-ma-school" name="schoolId">
                                @for (var sc : schools)
                                    <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                                @endfor
                            </select>
                        </div>
                    @else
                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                    @endif
                    <div class="app-field">
                        <label class="app-field__label" for="lk-ma-grade">Grade level</label>
                        <select class="app-field__select" id="lk-ma-grade" name="gradeLevel">
                            <option value="">All grade levels</option>
                            @for (var g : gradeLevels)
                                <option value="${g}" selected="${g.equals(selectedGradeLevel)}">Grade ${g}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="lk-ma-homeroom">Homeroom section</label>
                        <select class="app-field__select" id="lk-ma-homeroom" name="homeroomSectionId">
                            <option value="">All homerooms</option>
                            @for (var hr : homerooms)
                                <option value="${hr.sectionId()}" selected="${selectedHomeroomSectionId != null && selectedHomeroomSectionId.longValue() == hr.sectionId()}">
                                    ${hr.courseTitle()}${hr.sectionNumber() != null && !hr.sectionNumber().isBlank() ? " · " + hr.sectionNumber() : ""}${hr.room() != null && !hr.room().isBlank() ? " · Room " + hr.room() : ""} (${hr.activeStudentCount()})
                                </option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="lk-ma-building">Building</label>
                        <select class="app-field__select" id="lk-ma-building" name="building">
                            <option value="">All buildings</option>
                            @for (var b : buildings)
                                <option value="${b}" selected="${b.equals(selectedBuilding)}">${b}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="lk-ma-hallway">Hallway</label>
                        <select class="app-field__select" id="lk-ma-hallway" name="hallway">
                            <option value="">All hallways</option>
                            @for (var h : hallways)
                                <option value="${h}" selected="${h.equals(selectedHallway)}">${h}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="lk-form-actions">
                        <button type="submit" class="app-button app-button--main">Update preview</button>
                        <a class="app-button app-button--standard" href="/lockers/mass-assign${q}">Clear filters</a>
                    </div>
                </form>
            </section>

            @if (preview != null && plannedCount > 0)
                <div class="lk-preview-bar" role="region" aria-label="Commit mass locker assignment">
                    <p class="lk-preview-bar__text">
                        We're ready to assign <strong class="b3c-num">${plannedCount}</strong> locker(s) alphabetically in one atomic batch.
                        @if (overflowCount > 0)
                            <span class="b3c-quiet"> (<span class="b3c-num">${overflowCount}</span> eligible student(s) will stay unassigned until more lockers open.)</span>
                        @endif
                    </p>
                    <form method="post" action="/lockers/mass-assign/commit" class="lk-inline-form">
                        @template.layout.csrf()
                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                        @if (selectedGradeLevel != null && !selectedGradeLevel.isBlank())
                            <input type="hidden" name="gradeLevel" value="${selectedGradeLevel}">
                        @endif
                        @if (selectedHomeroomSectionId != null)
                            <input type="hidden" name="homeroomSectionId" value="${selectedHomeroomSectionId}">
                        @endif
                        @if (selectedBuilding != null && !selectedBuilding.isBlank())
                            <input type="hidden" name="building" value="${selectedBuilding}">
                        @endif
                        @if (selectedHallway != null && !selectedHallway.isBlank())
                            <input type="hidden" name="hallway" value="${selectedHallway}">
                        @endif
                        <button type="submit" class="app-button app-button--main">Commit ${plannedCount} assignment(s)</button>
                    </form>
                </div>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="lk-ma-preview-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="lk-ma-preview-title">Dry-run pairing preview</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${plannedCount}</span> planned pair(s)</span>
                </div>
                @if (preview == null || preview.plannedPairs().isEmpty())
                    <p class="b3c-box__empty">We don't have any student-to-locker pairs ready for this filter. Adjust the grade, homeroom, or building filter above to check another group.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Planned locker assignments">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Dry-run student-to-locker pairings before commit</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Student ID</th>
                                    <th scope="col">Grade</th>
                                    <th scope="col">Building + Hallway</th>
                                    <th scope="col">Proposed locker</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : preview.plannedPairs())
                                    <tr>
                                        <td>
                                            <a href="/students/${row.studentId()}/record" data-pii-blur="true"><strong>${row.studentName()}</strong></a>
                                        </td>
                                        <td class="b3c-num" data-pii-blur="true">${row.sisId() != null ? row.sisId() : "—"}</td>
                                        <td>${row.gradeLevel() != null && !row.gradeLevel().isBlank() ? row.gradeLevel() : "—"}</td>
                                        <td>
                                            <strong>${row.building()}</strong>
                                            <span class="b3c-quiet"> · ${row.hallway()}</span>
                                        </td>
                                        <td class="b3c-num"><strong>#${row.lockerNumber()}</strong></td>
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
