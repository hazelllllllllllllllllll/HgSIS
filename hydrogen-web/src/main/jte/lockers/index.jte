@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.lockers.LockerParkingModels.LockerView
@import org.hydrogen.domain.lockers.LockerParkingModels.SchoolAccess
@import org.hydrogen.web.lockers.LockerAdminController.StudentChoice
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param SchoolAccess access
@param List<LockerView> lockers
@param List<String> buildings
@param List<String> hallways
@param String selectedBuilding
@param String selectedHallway
@param String selectedStatus
@param long totalCount
@param long assignedCount
@param long availableCount
@param long outOfServiceCount
@param List<LockerView> availableLockers
@param List<StudentChoice> unassignedStudents
@param String notice = null
@param String error = null
!{String q = "?schoolId=" + selectedSchoolId;}
@template.layout.b3c_shell(
    pageTitle = "Lockers",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Lockers",
    heading = "Building Lockers",
    stepper = @`<span class="b3c-list-meta">Locker inventory · <b class="b3c-num">${totalCount}</b> total · <b class="b3c-num">${availableCount}</b> ready</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/lockers/lookup${q}">Quick lookup</a>`,
    pivots = @`
        @template.layout.pivot(label = "Inventory + Assignments", href = "/lockers" + q, current = true)
        @if (access.canManageLockers())
            @template.layout.pivot(label = "Mass Assign", href = "/lockers/mass-assign" + q, current = false)
            @template.layout.pivot(label = "Combinations + Rotation", href = "/lockers/rotate" + q, current = false)
        @endif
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

            <dl class="b3c-figures" aria-label="Locker inventory summary">
                <div class="lk-fig--accent">
                    <dt>Total lockers</dt>
                    <dd class="b3c-num">${totalCount}</dd>
                    <dd class="lk-fig__sub">${schoolName}</dd>
                </div>
                <div class="lk-fig--ok">
                    <dt>Assigned</dt>
                    <dd class="b3c-num">${assignedCount}</dd>
                    <dd class="lk-fig__sub">Active student assignments</dd>
                </div>
                <div>
                    <dt>Available</dt>
                    <dd class="b3c-num">${availableCount}</dd>
                    <dd class="lk-fig__sub">In service and open</dd>
                </div>
                <div class="${outOfServiceCount > 0 ? "lk-fig--warn" : "lk-fig--ok"}">
                    <dt>Out of service</dt>
                    <dd class="b3c-num">${outOfServiceCount}</dd>
                    <dd class="lk-fig__sub">Held for repair or latch check</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/lockers">
                @if (schools.size() > 1)
                    <div class="app-field lk-filter-field">
                        <label class="app-field__label" for="lk-school">School</label>
                        <select class="app-field__select" id="lk-school" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @else
                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                @endif
                <div class="app-field lk-filter-field">
                    <label class="app-field__label" for="lk-building-filter">Building</label>
                    <select class="app-field__select" id="lk-building-filter" name="building">
                        <option value="">All buildings</option>
                        @for (var b : buildings)
                            <option value="${b}" selected="${b.equals(selectedBuilding)}">${b}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field lk-filter-field">
                    <label class="app-field__label" for="lk-hallway-filter">Hallway</label>
                    <select class="app-field__select" id="lk-hallway-filter" name="hallway">
                        <option value="">All hallways</option>
                        @for (var h : hallways)
                            <option value="${h}" selected="${h.equals(selectedHallway)}">${h}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field lk-filter-field">
                    <label class="app-field__label" for="lk-status-filter">Status</label>
                    <select class="app-field__select" id="lk-status-filter" name="status">
                        <option value="all" selected="${"all".equals(selectedStatus)}">All lockers</option>
                        <option value="available" selected="${"available".equals(selectedStatus)}">Available</option>
                        <option value="assigned" selected="${"assigned".equals(selectedStatus)}">Assigned</option>
                        <option value="oos" selected="${"oos".equals(selectedStatus)}">Out of service</option>
                    </select>
                </div>
                <div class="lk-filter-actions">
                    <button type="submit" class="app-button app-button--main">Apply filter</button>
                    <a class="app-button app-button--standard" href="/lockers${q}">Reset</a>
                </div>
            </form>

            @if (access.canManageLockers())
                <div class="lk-columns">
                    <section class="b3c-box" aria-labelledby="lk-add-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="lk-add-title">Add a locker</h2>
                            <span class="b3c-box__meta">Leave combination blank to generate one</span>
                        </div>
                        <form class="lk-form-grid" method="post" action="/lockers">
                            @template.layout.csrf()
                            <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                            <div class="app-field">
                                <label class="app-field__label" for="lk-new-building">Building</label>
                                <input class="app-field__input" id="lk-new-building" type="text" name="building"
                                       required maxlength="80" placeholder="e.g. Main">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="lk-new-hallway">Hallway</label>
                                <input class="app-field__input" id="lk-new-hallway" type="text" name="hallway"
                                       required maxlength="80" placeholder="e.g. North Wing 200">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="lk-new-number">Locker number</label>
                                <input class="app-field__input b3c-num" id="lk-new-number" type="text" name="lockerNumber"
                                       required maxlength="32" placeholder="e.g. 204">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="lk-new-combo">Combination (optional)</label>
                                <input class="app-field__input b3c-num" id="lk-new-combo" type="text" name="currentCombination"
                                       maxlength="32" placeholder="e.g. 12-28-06">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="lk-new-slot">Combination slot</label>
                                <select class="app-field__select" id="lk-new-slot" name="combinationSlot">
                                    <option value="1" selected>Slot 1</option>
                                    <option value="2">Slot 2</option>
                                    <option value="3">Slot 3</option>
                                    <option value="4">Slot 4</option>
                                    <option value="5">Slot 5</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="lk-new-notes">Staff notes (optional)</label>
                                <input class="app-field__input" id="lk-new-notes" type="text" name="notes"
                                       maxlength="500" placeholder="Upper tier, ADA height, etc.">
                            </div>
                            <div class="lk-form-actions">
                                <button type="submit" class="app-button app-button--main">Save locker</button>
                            </div>
                        </form>
                    </section>

                    <section class="b3c-box" aria-labelledby="lk-assign-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="lk-assign-title">Assign a student</h2>
                            <span class="b3c-box__meta"><span class="b3c-num">${availableLockers.size()}</span> open lockers</span>
                        </div>
                        @if (availableLockers.isEmpty())
                            <p class="b3c-box__empty">We don't have any open in-service lockers in ${schoolName} right now. Add a locker or release an existing assignment first.</p>
                        @else
                            <form class="lk-form-grid" method="post" action="/lockers/assign">
                                @template.layout.csrf()
                                <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                <div class="app-field lk-form-grid__full">
                                    <label class="app-field__label" for="lk-assign-locker">Available locker</label>
                                    <select class="app-field__select" id="lk-assign-locker" name="lockerId" required>
                                        <option value="">Choose an open locker…</option>
                                        @for (var av : availableLockers)
                                            <option value="${av.id()}">${av.building()} · ${av.hallway()} · #${av.lockerNumber()}</option>
                                        @endfor
                                    </select>
                                </div>
                                <div class="app-field lk-form-grid__full">
                                    <label class="app-field__label" for="lk-assign-student">Unassigned student</label>
                                    <select class="app-field__select" id="lk-assign-student" name="studentId">
                                        <option value="">Choose a student…</option>
                                        @for (var st : unassignedStudents)
                                            <option value="${st.id()}">${st.displayName()}${st.sisId() != null && !st.sisId().isBlank() ? " · " + st.sisId() : ""}${st.gradeLevel() != null && !st.gradeLevel().isBlank() ? " · Gr " + st.gradeLevel() : ""}</option>
                                        @endfor
                                    </select>
                                </div>
                                <div class="app-field lk-form-grid__full">
                                    <label class="app-field__label" for="lk-assign-sis">Or enter Student ID</label>
                                    <input class="app-field__input b3c-num" id="lk-assign-sis" type="text" name="sisId"
                                           maxlength="64" autocomplete="off" placeholder="Optional if student is chosen above">
                                </div>
                                <div class="lk-form-actions">
                                    <button type="submit" class="app-button app-button--main">Assign locker</button>
                                    <a class="app-button app-button--standard" href="/lockers/mass-assign${q}">Mass assign by grade</a>
                                </div>
                            </form>
                        @endif
                    </section>
                </div>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="lk-inventory-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="lk-inventory-title">Locker inventory in ${schoolName}</h2>
                    <span class="b3c-box__meta">Showing <span class="b3c-num">${lockers.size()}</span> locker(s)</span>
                </div>
                @if (lockers.isEmpty())
                    <p class="b3c-box__empty">We couldn't find any lockers matching this filter. Try resetting your building or status filters, or add your first locker above.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="School lockers">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">School lockers and active student assignments</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Building + Hallway</th>
                                    <th scope="col">Locker</th>
                                    <th scope="col">Combination</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Assigned student</th>
                                    <th scope="col">Notes</th>
                                    @if (access.canManageLockers())
                                        <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                    @endif
                                </tr>
                            </thead>
                            <tbody>
                                @for (var l : lockers)
                                    <tr class="${l.outOfService() ? "lk-row--oos" : ""}">
                                        <td>
                                            <strong>${l.building()}</strong>
                                            <div class="b3c-quiet">${l.hallway()}</div>
                                        </td>
                                        <td class="b3c-num"><strong>${l.lockerNumber()}</strong></td>
                                        <td>
                                            <span class="lk-combo" data-pii-blur="true">${l.currentCombination()}</span>
                                            <span class="lk-slot-badge">Slot ${l.combinationSlot()}</span>
                                        </td>
                                        <td>
                                            @if (l.outOfService())
                                                <span class="b3c-chip b3c-chip--alert">Out of service</span>
                                                @if (l.outOfServiceReason() != null && !l.outOfServiceReason().isBlank())
                                                    <div class="b3c-quiet">${l.outOfServiceReason()}</div>
                                                @endif
                                            @elseif (l.assigned())
                                                <span class="b3c-chip b3c-chip--ok">Assigned</span>
                                            @else
                                                <span class="b3c-chip">Available</span>
                                            @endif
                                        </td>
                                        <td>
                                            @if (l.assigned() && l.assignedStudentId() != null)
                                                <a href="/students/${l.assignedStudentId()}/record" data-pii-blur="true"><strong>${l.assignedStudentName()}</strong></a>
                                                <div class="b3c-quiet">
                                                    @if (l.assignedStudentSisId() != null && !l.assignedStudentSisId().isBlank())
                                                        <span class="b3c-num" data-pii-blur="true">${l.assignedStudentSisId()}</span>
                                                    @endif
                                                    @if (l.assignedStudentGrade() != null && !l.assignedStudentGrade().isBlank())
                                                        · Gr ${l.assignedStudentGrade()}
                                                    @endif
                                                </div>
                                            @else
                                                <span class="b3c-quiet">Unassigned</span>
                                            @endif
                                        </td>
                                        <td>
                                            @if (l.notes() != null && !l.notes().isBlank())
                                                <span>${l.notes()}</span>
                                            @else
                                                <span class="b3c-quiet">—</span>
                                            @endif
                                        </td>
                                        @if (access.canManageLockers())
                                            <td class="b3c-table-wide__actions">
                                                <div class="lk-action-stack">
                                                    @if (l.assigned() && l.activeAssignmentId() != null)
                                                        <form method="post" action="/lockers/assignments/${l.activeAssignmentId()}/release" class="lk-inline-form">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                                            <button type="submit" class="app-button app-button--standard">Release</button>
                                                        </form>
                                                    @elseif (l.outOfService())
                                                        <form method="post" action="/lockers/${l.id()}/out-of-service" class="lk-inline-form">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                                            <input type="hidden" name="outOfService" value="false">
                                                            <button type="submit" class="app-button app-button--main">Return to service</button>
                                                        </form>
                                                    @else
                                                        <details class="lk-disclosure">
                                                            <summary>Mark out of service</summary>
                                                            <div class="lk-disclosure__body">
                                                                <form method="post" action="/lockers/${l.id()}/out-of-service" class="lk-inline-form">
                                                                    @template.layout.csrf()
                                                                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                                                    <input type="hidden" name="outOfService" value="true">
                                                                    <label class="b3c-sr-only" for="lk-oos-reason-${l.id()}">Out of service reason</label>
                                                                    <input class="app-field__input lk-inline-input" id="lk-oos-reason-${l.id()}"
                                                                           type="text" name="reason" maxlength="240" placeholder="Reason (e.g. Jammed latch)">
                                                                    <button type="submit" class="app-button app-button--standard">Confirm</button>
                                                                </form>
                                                            </div>
                                                        </details>
                                                    @endif
                                                </div>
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
