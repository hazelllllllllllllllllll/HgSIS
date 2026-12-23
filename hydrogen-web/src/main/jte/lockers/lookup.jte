@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.lockers.LockerParkingModels.LockerLookupHit
@import org.hydrogen.domain.lockers.LockerParkingModels.SchoolAccess
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param SchoolAccess access
@param List<LockerLookupHit> hits
@param List<String> buildings
@param List<String> hallways
@param String query
@param String selectedBuilding
@param String selectedHallway
@param String notice = null
@param String error = null
!{String q = "?schoolId=" + selectedSchoolId;}
@template.layout.b3c_shell(
    pageTitle = "Locker Quick Lookup",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Lockers",
    heading = "Locker Quick Lookup",
    stepper = @`<span class="b3c-list-meta">Instant student + locker search · <b class="b3c-num">${hits.size()}</b> result(s)</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/lockers${q}">Back to inventory</a>`,
    pivots = @`
        @template.layout.pivot(label = "Inventory + Assignments", href = "/lockers" + q, current = false)
        @if (access.canManageLockers())
            @template.layout.pivot(label = "Mass Assign", href = "/lockers/mass-assign" + q, current = false)
            @template.layout.pivot(label = "Combinations + Rotation", href = "/lockers/rotate" + q, current = false)
        @endif
        @template.layout.pivot(label = "Quick Lookup", href = "/lockers/lookup" + q, current = true)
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

            <form class="b3c-filter" method="get" action="/lockers/lookup" role="search">
                @if (schools.size() > 1)
                    <div class="app-field lk-filter-field">
                        <label class="app-field__label" for="lk-lu-school">School</label>
                        <select class="app-field__select" id="lk-lu-school" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @else
                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                @endif
                <div class="app-field lk-filter-field lk-filter-field--wide">
                    <label class="app-field__label" for="lk-lu-q">Student name, Student ID, locker number, or hallway</label>
                    <input class="app-field__input" id="lk-lu-q" type="search" name="q" value="${query}"
                           maxlength="120" autocomplete="off" placeholder="Search by student, ID, or locker #">
                </div>
                <div class="app-field lk-filter-field">
                    <label class="app-field__label" for="lk-lu-building">Building</label>
                    <select class="app-field__select" id="lk-lu-building" name="building">
                        <option value="">All buildings</option>
                        @for (var b : buildings)
                            <option value="${b}" selected="${b.equals(selectedBuilding)}">${b}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field lk-filter-field">
                    <label class="app-field__label" for="lk-lu-hallway">Hallway</label>
                    <select class="app-field__select" id="lk-lu-hallway" name="hallway">
                        <option value="">All hallways</option>
                        @for (var h : hallways)
                            <option value="${h}" selected="${h.equals(selectedHallway)}">${h}</option>
                        @endfor
                    </select>
                </div>
                <div class="lk-filter-actions">
                    <button type="submit" class="app-button app-button--main">Search</button>
                    <a class="app-button app-button--standard" href="/lockers/lookup${q}">Clear</a>
                </div>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="lk-lu-results-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="lk-lu-results-title">Lookup results in ${schoolName}</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${hits.size()}</span> match(es)</span>
                </div>
                @if (hits.isEmpty())
                    <p class="b3c-box__empty">We couldn't find any lockers or students matching that search. Try a partial last name, Student ID, or locker number.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Locker lookup results">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Matching lockers and assigned students</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Building + Hallway</th>
                                    <th scope="col">Locker</th>
                                    <th scope="col">Active combination</th>
                                    <th scope="col">Status</th>
                                    @if (access.canManageLockers())
                                        <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                    @endif
                                </tr>
                            </thead>
                            <tbody>
                                @for (var hit : hits)
                                    <tr class="${hit.outOfService() ? "lk-row--oos" : ""}">
                                        <td>
                                            @if (hit.studentId() != null)
                                                <a href="/students/${hit.studentId()}/record" data-pii-blur="true"><strong>${hit.studentName()}</strong></a>
                                                <div class="b3c-quiet">
                                                    @if (hit.studentSisId() != null && !hit.studentSisId().isBlank())
                                                        <span class="b3c-num" data-pii-blur="true">${hit.studentSisId()}</span>
                                                    @endif
                                                    @if (hit.studentGradeLevel() != null && !hit.studentGradeLevel().isBlank())
                                                        · Gr ${hit.studentGradeLevel()}
                                                    @endif
                                                </div>
                                            @else
                                                <span class="b3c-quiet">Unassigned</span>
                                            @endif
                                        </td>
                                        <td>
                                            <strong>${hit.building()}</strong>
                                            <div class="b3c-quiet">${hit.hallway()}</div>
                                        </td>
                                        <td class="b3c-num"><strong>${hit.lockerNumber()}</strong></td>
                                        <td>
                                            <span class="lk-combo" data-pii-blur="true">${hit.currentCombination()}</span>
                                            <span class="lk-slot-badge">Slot ${hit.combinationSlot()}</span>
                                        </td>
                                        <td>
                                            @if (hit.outOfService())
                                                <span class="b3c-chip b3c-chip--alert">Out of service</span>
                                                @if (hit.outOfServiceReason() != null && !hit.outOfServiceReason().isBlank())
                                                    <div class="b3c-quiet">${hit.outOfServiceReason()}</div>
                                                @endif
                                            @elseif (hit.activeAssignmentId() != null)
                                                <span class="b3c-chip b3c-chip--ok">Assigned</span>
                                            @else
                                                <span class="b3c-chip">Available</span>
                                            @endif
                                        </td>
                                        @if (access.canManageLockers())
                                            <td class="b3c-table-wide__actions">
                                                @if (hit.activeAssignmentId() != null)
                                                    <form method="post" action="/lockers/assignments/${hit.activeAssignmentId()}/release" class="lk-inline-form">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                                        <input type="hidden" name="returnTo" value="lookup">
                                                        @if (!query.isEmpty())
                                                            <input type="hidden" name="q" value="${query}">
                                                        @endif
                                                        <button type="submit" class="app-button app-button--standard">Release</button>
                                                    </form>
                                                @else
                                                    <a class="app-button app-button--standard" href="/lockers${q}">Manage</a>
                                                @endif
                                            </td>
                                        @endif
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
