@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.hallpass.HallPassModels.CampusFreezeState
@import org.hydrogen.domain.hallpass.HallPassModels.DestinationOccupancyRow
@import org.hydrogen.domain.hallpass.HallPassModels.HallPassAccess
@import org.hydrogen.web.hallpass.HallPassController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param HallPassAccess access
@param List<DestinationOccupancyRow> destinations
@param CampusFreezeState freezeState
@param String notice = null
@param String error = null
!{boolean frozen = freezeState != null && freezeState.active();}
!{boolean canUseConsole = access.canIssue() || access.canMonitor() || access.canFreezeCampus();}
@template.layout.b3c_shell(
    pageTitle = "Hall Pass Destinations",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Hall Pass",
    heading = "Hall Pass Destinations & Occupancy Caps",
    stepper = @`<span class="b3c-list-meta">Building configuration · <b class="b3c-num">${destinations.size()}</b> destinations</span>`,
    pivots = @`@template.hallpass.pivots(
        current = "destinations",
        selectedSchoolId = selectedSchoolId,
        canUseConsole = canUseConsole,
        canManageDestinations = true,
        canManageGuards = access.canManageEncounterGuards()
    )`,
    extraCss = "/css/students.css,/css/hallpass.css",
    main = @`
        <div class="hp-page">
            @if (frozen)
                <section class="hp-freeze-banner" role="alert">
                    <div class="hp-freeze-banner__body">
                        <p class="hp-freeze-banner__eyebrow">Campus Pass Freeze Active · ${HallPassController.freezeKindLabel(freezeState.freezeKind())}</p>
                        <h2 class="hp-freeze-banner__title">New hall passes are currently paused for ${schoolName}</h2>
                    </div>
                </section>
            @endif

            @if (notice != null && !notice.isBlank())
                <div class="hp-banner hp-banner--ok" role="status">
                    <div class="hp-banner__body"><p class="hp-banner__title">${notice}</p></div>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="hp-banner hp-banner--danger" role="alert">
                    <div class="hp-banner__body"><p class="hp-banner__title">${error}</p></div>
                </div>
            @endif

            @if (schools.size() > 1)
                <form class="b3c-filter" method="get" action="/hall-pass/destinations">
                    <div class="app-field hp-filter-field">
                        <label class="app-field__label" for="hp-dest-school">Building</label>
                        <select class="app-field__select" id="hp-dest-school" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <button type="submit" class="app-button app-button--standard">Switch building</button>
                </form>
            @endif

            <section class="b3c-box" aria-labelledby="hp-dest-create-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="hp-dest-create-title">Add destination</h2>
                    <span class="b3c-box__meta">${schoolName}</span>
                </div>
                <form class="hp-form-grid hp-form-grid--three" method="post" action="/hall-pass/destinations">
                    @template.layout.csrf()
                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                    <div class="app-field">
                        <label class="app-field__label" for="dest-code">Code</label>
                        <input class="app-field__input" id="dest-code" type="text" name="code"
                               maxlength="40" required placeholder="e.g. RESTROOM_N">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="dest-name">Destination name</label>
                        <input class="app-field__input" id="dest-name" type="text" name="name"
                               maxlength="120" required placeholder="e.g. North Wing Restroom">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="dest-category">Category</label>
                        <select class="app-field__select" id="dest-category" name="category" required>
                            <option value="restroom">Restroom</option>
                            <option value="clinic">Health Room</option>
                            <option value="counseling">Counseling</option>
                            <option value="library">Library</option>
                            <option value="main_desk">Main Desk</option>
                            <option value="water">Water</option>
                            <option value="other">Other</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="dest-cap">Max concurrent occupancy</label>
                        <input class="app-field__input b3c-num" id="dest-cap" type="number"
                               name="maxConcurrentOccupancy" min="1" max="100" value="2" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="dest-duration">Max duration (minutes)</label>
                        <input class="app-field__input b3c-num" id="dest-duration" type="number"
                               name="maxDurationMinutes" min="1" max="120" value="7" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="dest-sort">Sort order</label>
                        <input class="app-field__input b3c-num" id="dest-sort" type="number"
                               name="sortOrder" min="0" max="9999" value="100" required>
                    </div>
                    <div class="hp-form-grid__full hp-check-row">
                        <label class="app-check" for="dest-self">
                            <input class="app-check__input" id="dest-self" type="checkbox"
                                   name="allowStudentSelfRequest" value="true" checked>
                            <span>Allow student portal self-request</span>
                        </label>
                        <label class="app-check" for="dest-clinic">
                            <input class="app-check__input" id="dest-clinic" type="checkbox"
                                   name="isClinicHandoff" value="true">
                            <span>Health Room Clinic E-Pass handoff</span>
                        </label>
                        <label class="app-check" for="dest-active">
                            <input class="app-check__input" id="dest-active" type="checkbox"
                                   name="active" value="true" checked>
                            <span>Active</span>
                        </label>
                    </div>
                    <div class="hp-form-actions">
                        <button type="submit" class="app-button app-button--main">Save destination</button>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="hp-dest-list-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="hp-dest-list-title">Configured destinations</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${destinations.size()}</span> total</span>
                </div>
                @if (destinations.isEmpty())
                    <p class="b3c-box__empty">No hall pass destinations configured for this building.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Hall pass destinations">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Hall pass destinations and occupancy caps</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Code</th>
                                    <th scope="col">Name</th>
                                    <th scope="col">Category</th>
                                    <th scope="col">Occupancy</th>
                                    <th scope="col">Time limit</th>
                                    <th scope="col">Options</th>
                                    <th scope="col">Status</th>
                                    <th scope="col" class="b3c-table-wide__actions">Update</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var d : destinations)
                                    <tr>
                                        <td class="b3c-num">${d.code()}</td>
                                        <td><strong>${d.name()}</strong></td>
                                        <td>${HallPassController.categoryLabel(d.category())}</td>
                                        <td class="b3c-num">${d.activeCount()} / ${d.maxConcurrentOccupancy()}</td>
                                        <td class="b3c-num">${d.maxDurationMinutes()} min</td>
                                        <td>
                                            @if (d.allowStudentSelfRequest())
                                                <span class="b3c-chip">Self-request</span>
                                            @endif
                                            @if (d.isClinicHandoff())
                                                <span class="b3c-chip">Clinic E-Pass</span>
                                            @endif
                                        </td>
                                        <td>
                                            <span class="b3c-chip ${d.active() ? "b3c-chip--ok" : "b3c-chip--warn"}">
                                                ${d.active() ? "Active" : "Inactive"}
                                            </span>
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            <details>
                                                <summary class="app-button app-button--standard">Edit</summary>
                                                <form class="hp-form-grid" method="post" action="/hall-pass/destinations">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                                    <input type="hidden" name="id" value="${d.id()}">
                                                    <div class="app-field">
                                                        <label class="app-field__label" for="edit-code-${d.id()}">Code</label>
                                                        <input class="app-field__input" id="edit-code-${d.id()}" type="text"
                                                               name="code" value="${d.code()}" maxlength="40" required>
                                                    </div>
                                                    <div class="app-field">
                                                        <label class="app-field__label" for="edit-name-${d.id()}">Name</label>
                                                        <input class="app-field__input" id="edit-name-${d.id()}" type="text"
                                                               name="name" value="${d.name()}" maxlength="120" required>
                                                    </div>
                                                    <div class="app-field">
                                                        <label class="app-field__label" for="edit-cat-${d.id()}">Category</label>
                                                        <select class="app-field__select" id="edit-cat-${d.id()}" name="category" required>
                                                            <option value="restroom" selected="${"restroom".equals(d.category())}">Restroom</option>
                                                            <option value="clinic" selected="${"clinic".equals(d.category())}">Health Room</option>
                                                            <option value="counseling" selected="${"counseling".equals(d.category())}">Counseling</option>
                                                            <option value="library" selected="${"library".equals(d.category())}">Library</option>
                                                            <option value="main_desk" selected="${"main_desk".equals(d.category())}">Main Desk</option>
                                                            <option value="water" selected="${"water".equals(d.category())}">Water</option>
                                                            <option value="other" selected="${"other".equals(d.category())}">Other</option>
                                                        </select>
                                                    </div>
                                                    <div class="app-field">
                                                        <label class="app-field__label" for="edit-cap-${d.id()}">Max occupancy</label>
                                                        <input class="app-field__input b3c-num" id="edit-cap-${d.id()}" type="number"
                                                               name="maxConcurrentOccupancy" min="1" max="100"
                                                               value="${d.maxConcurrentOccupancy()}" required>
                                                    </div>
                                                    <div class="app-field">
                                                        <label class="app-field__label" for="edit-dur-${d.id()}">Max minutes</label>
                                                        <input class="app-field__input b3c-num" id="edit-dur-${d.id()}" type="number"
                                                               name="maxDurationMinutes" min="1" max="120"
                                                               value="${d.maxDurationMinutes()}" required>
                                                    </div>
                                                    <div class="app-field">
                                                        <label class="app-field__label" for="edit-sort-${d.id()}">Sort order</label>
                                                        <input class="app-field__input b3c-num" id="edit-sort-${d.id()}" type="number"
                                                               name="sortOrder" min="0" max="9999"
                                                               value="${d.sortOrder()}" required>
                                                    </div>
                                                    <div class="hp-form-grid__full hp-check-row">
                                                        <label class="app-check" for="edit-self-${d.id()}">
                                                            <input class="app-check__input" id="edit-self-${d.id()}" type="checkbox"
                                                                   name="allowStudentSelfRequest" value="true" checked="${d.allowStudentSelfRequest()}">
                                                            <span>Self-request</span>
                                                        </label>
                                                        <label class="app-check" for="edit-clinic-${d.id()}">
                                                            <input class="app-check__input" id="edit-clinic-${d.id()}" type="checkbox"
                                                                   name="isClinicHandoff" value="true" checked="${d.isClinicHandoff()}">
                                                            <span>Clinic E-Pass</span>
                                                        </label>
                                                        <label class="app-check" for="edit-active-${d.id()}">
                                                            <input class="app-check__input" id="edit-active-${d.id()}" type="checkbox"
                                                                   name="active" value="true" checked="${d.active()}">
                                                            <span>Active</span>
                                                        </label>
                                                    </div>
                                                    <div class="hp-form-actions">
                                                        <button type="submit" class="app-button app-button--main">Save changes</button>
                                                    </div>
                                                </form>
                                            </details>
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
