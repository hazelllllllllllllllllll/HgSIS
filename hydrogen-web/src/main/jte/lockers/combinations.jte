@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.lockers.LockerParkingModels.LockerView
@import org.hydrogen.domain.lockers.LockerParkingModels.SchoolAccess
@import org.hydrogen.web.lockers.LockerAdminController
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
@param long withHistoryCount
@param long assignedCount
@param String notice = null
@param String error = null
!{String q = "?schoolId=" + selectedSchoolId;}
@template.layout.b3c_shell(
    pageTitle = "Combination Rotation",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Lockers",
    heading = "Combination Rotation",
    stepper = @`<span class="b3c-list-meta">Combinations + audit history · <b class="b3c-num">${lockers.size()}</b> lockers in scope</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/lockers${q}">Back to inventory</a>`,
    pivots = @`
        @template.layout.pivot(label = "Inventory + Assignments", href = "/lockers" + q, current = false)
        @template.layout.pivot(label = "Mass Assign", href = "/lockers/mass-assign" + q, current = false)
        @template.layout.pivot(label = "Combinations + Rotation", href = "/lockers/rotate" + q, current = true)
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

            <dl class="b3c-figures" aria-label="Combination rotation summary">
                <div class="lk-fig--accent">
                    <dt>Lockers in scope</dt>
                    <dd class="b3c-num">${lockers.size()}</dd>
                    <dd class="lk-fig__sub">${selectedBuilding.isEmpty() ? "All buildings" : selectedBuilding}${selectedHallway.isEmpty() ? "" : " · " + selectedHallway}</dd>
                </div>
                <div class="lk-fig--ok">
                    <dt>Currently assigned</dt>
                    <dd class="b3c-num">${assignedCount}</dd>
                    <dd class="lk-fig__sub">Updated immediately on profile + portal</dd>
                </div>
                <div>
                    <dt>With rotation history</dt>
                    <dd class="b3c-num">${withHistoryCount}</dd>
                    <dd class="lk-fig__sub">Prior combos archived with timestamp</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/lockers/rotate">
                @if (schools.size() > 1)
                    <div class="app-field lk-filter-field">
                        <label class="app-field__label" for="lk-rot-school">School</label>
                        <select class="app-field__select" id="lk-rot-school" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @else
                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                @endif
                <div class="app-field lk-filter-field">
                    <label class="app-field__label" for="lk-rot-building">Building</label>
                    <select class="app-field__select" id="lk-rot-building" name="building">
                        <option value="">All buildings</option>
                        @for (var b : buildings)
                            <option value="${b}" selected="${b.equals(selectedBuilding)}">${b}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field lk-filter-field">
                    <label class="app-field__label" for="lk-rot-hallway">Hallway</label>
                    <select class="app-field__select" id="lk-rot-hallway" name="hallway">
                        <option value="">All hallways</option>
                        @for (var h : hallways)
                            <option value="${h}" selected="${h.equals(selectedHallway)}">${h}</option>
                        @endfor
                    </select>
                </div>
                <div class="lk-filter-actions">
                    <button type="submit" class="app-button app-button--main">Filter scope</button>
                    <a class="app-button app-button--standard" href="/lockers/rotate${q}">Reset</a>
                </div>
            </form>

            @if (!lockers.isEmpty())
                <section class="b3c-box" aria-labelledby="lk-batch-rotate-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="lk-batch-rotate-title">Batch combination rotation</h2>
                        <span class="b3c-box__meta">Advances each locker to its next slot (1–5)</span>
                    </div>
                    <p class="lk-note">We archive every prior combination with your user ID and timestamp before generating a fresh combination for all <strong class="b3c-num">${lockers.size()}</strong> locker(s) in this filter.</p>
                    <form method="post" action="/lockers/rotate" class="lk-inline-form">
                        @template.layout.csrf()
                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                        @if (!selectedBuilding.isEmpty())
                            <input type="hidden" name="building" value="${selectedBuilding}">
                        @endif
                        @if (!selectedHallway.isEmpty())
                            <input type="hidden" name="hallway" value="${selectedHallway}">
                        @endif
                        <button type="submit" class="app-button app-button--main">Rotate all ${lockers.size()} locker(s) in scope</button>
                    </form>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="lk-rot-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="lk-rot-table-title">Individual locker combinations + history</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${lockers.size()}</span> locker(s)</span>
                </div>
                @if (lockers.isEmpty())
                    <p class="b3c-box__empty">We didn't find any lockers in this filter. Reset the building or hallway filter above, or add lockers from the inventory page.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Locker combinations and rotation controls">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Locker combinations, rotation history, and single-locker rotation actions</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Building + Hallway</th>
                                    <th scope="col">Locker</th>
                                    <th scope="col">Active combination</th>
                                    <th scope="col">Assigned student</th>
                                    <th scope="col">Rotation history</th>
                                    <th scope="col" class="b3c-table-wide__actions">Rotate single locker</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var l : lockers)
                                    <tr>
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
                                            @if (l.assigned() && l.assignedStudentId() != null)
                                                <a href="/students/${l.assignedStudentId()}/record" data-pii-blur="true">${l.assignedStudentName()}</a>
                                            @else
                                                <span class="b3c-quiet">Unassigned</span>
                                            @endif
                                        </td>
                                        <td>
                                            @if (l.combinationHistory().isEmpty())
                                                <span class="b3c-quiet">No prior rotations</span>
                                            @else
                                                <details class="lk-disclosure">
                                                    <summary><span class="b3c-num">${l.combinationHistory().size()}</span> prior combination(s)</summary>
                                                    <div class="lk-disclosure__body">
                                                        <ul class="lk-history-list">
                                                            @for (var h : l.combinationHistory())
                                                                <li>
                                                                    <span class="lk-slot-badge">Slot ${h.slot()}</span>
                                                                    <span class="lk-combo" data-pii-blur="true">${h.combo()}</span>
                                                                    <span class="b3c-quiet b3c-num">${LockerAdminController.formatTimestamp(h.rotatedAt())}</span>
                                                                </li>
                                                            @endfor
                                                        </ul>
                                                    </div>
                                                </details>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            <form method="post" action="/lockers/rotate" class="lk-inline-form">
                                                @template.layout.csrf()
                                                <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                                <input type="hidden" name="lockerId" value="${l.id()}">
                                                @if (!selectedBuilding.isEmpty())
                                                    <input type="hidden" name="building" value="${selectedBuilding}">
                                                @endif
                                                @if (!selectedHallway.isEmpty())
                                                    <input type="hidden" name="hallway" value="${selectedHallway}">
                                                @endif
                                                <label class="b3c-sr-only" for="lk-next-combo-${l.id()}">Next combination (optional)</label>
                                                <input class="app-field__input lk-inline-input b3c-num" id="lk-next-combo-${l.id()}"
                                                       type="text" name="nextCombination" maxlength="32"
                                                       placeholder="Auto-generate">
                                                <label class="b3c-sr-only" for="lk-next-slot-${l.id()}">Next slot</label>
                                                <select class="app-field__select lk-inline-select" id="lk-next-slot-${l.id()}" name="nextSlot">
                                                    <option value="">Next slot</option>
                                                    <option value="1">Slot 1</option>
                                                    <option value="2">Slot 2</option>
                                                    <option value="3">Slot 3</option>
                                                    <option value="4">Slot 4</option>
                                                    <option value="5">Slot 5</option>
                                                </select>
                                                <button type="submit" class="app-button app-button--standard">Rotate</button>
                                            </form>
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
