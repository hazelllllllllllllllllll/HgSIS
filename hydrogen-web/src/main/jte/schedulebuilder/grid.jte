@import java.util.List
@import org.hydrogen.domain.schedulebuilder.MasterGridService.GridSnapshot
@import org.hydrogen.domain.schedulebuilder.MasterScheduleSolver.SolverDiagnostics
@import org.hydrogen.web.schedulebuilder.MasterGridAndFlexWinController.GridBoardRow
@import org.hydrogen.web.security.TemplateSecurity
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param GridSnapshot snapshot
@param String axis
@param String dayFilter
@param List<GridBoardRow> boardRows
@param int lockedCount
@param int collisionCardCount
@param SolverDiagnostics latestDiagnostics = null
@param String notice = null
@param String error = null
!{
    var s = snapshot.summary();
    var report = snapshot.conflictReport();
    var latestRun = snapshot.latestSolverRun();
    boolean isRoomAxis = "room".equals(axis);
    boolean canEdit = snapshot.canEdit();
    String daySuffix = (dayFilter != null && !dayFilter.isBlank()) ? "&day=" + dayFilter : "";
}
@template.layout.b3c_shell(
    pageTitle = "Master Schedule Grid · " + s.name(),
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Scheduling",
    stepper = @`<span class="mg-badge mg-badge--${s.status()}">${s.status()}</span>`,
    heading = "Master Grid · " + s.name(),
    headerActions = @`
        <a class="app-button app-button--standard" href="/scheduling/builder/scenarios/${s.id()}">Scenario table</a>
        @if(canEdit)
            <form method="post" action="/scheduling/builder/scenarios/${s.id()}/grid/solve" class="mg-inline-form">
                @template.layout.csrf()
                <input type="hidden" name="axis" value="${axis}">
                <input type="hidden" name="day" value="${dayFilter}">
                <input type="hidden" name="mode" value="place_and_load">
                <button type="submit" class="app-button app-button--main">
                    <span class="icon" data-icon="bolt" aria-hidden="true"></span>
                    Auto-Solve &amp; Load
                </button>
            </form>
            <form method="post" action="/scheduling/builder/scenarios/${s.id()}/grid/solve" class="mg-inline-form">
                @template.layout.csrf()
                <input type="hidden" name="axis" value="${axis}">
                <input type="hidden" name="day" value="${dayFilter}">
                <input type="hidden" name="mode" value="rebalance_only">
                <button type="submit" class="app-button app-button--standard">Rebalance seats</button>
            </form>
        @endif
    `,
    pivots = @`
        @template.layout.pivot(label = "Scenarios", href = "/scheduling/builder", current = false)
        @template.layout.pivot(label = "Master grid", href = "/scheduling/builder/scenarios/" + s.id() + "/grid", current = true)
        @template.layout.pivot(label = "Course requests", href = "/scheduling/builder/requests", current = false)
        @template.layout.pivot(label = "Flex/WIN", href = "/scheduling/flex-win", current = false)
        @template.layout.pivot(label = "Live sections", href = "/scheduling", current = false)
    `,
    extraCss = "/css/master_grid.css",
    main = @`
        <div class="mg-page"
             data-mg-board="true"
             data-mg-axis="${axis}"
             data-mg-can-edit="${canEdit ? "true" : "false"}">

            <div class="b3c-sr-only" role="status" aria-live="polite" data-mg-live-announce></div>

            @if(notice != null && !notice.isBlank())
                <div class="mg-banner mg-banner--ok" role="status">
                    <div class="mg-banner__body">
                        <p class="mg-banner__title">${notice}</p>
                    </div>
                </div>
            @endif
            @if(error != null && !error.isBlank())
                <div class="mg-banner mg-banner--danger" role="alert">
                    <div class="mg-banner__body">
                        <p class="mg-banner__title">${error}</p>
                    </div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Master grid metrics">
                <div>
                    <dt>Draft sections</dt>
                    <dd class="b3c-num">${snapshot.sections().size()}</dd>
                </div>
                <div class="mg-fig--ok">
                    <dt>Placement rate</dt>
                    <dd class="b3c-num">${s.placementRatePct() != null ? s.placementRatePct().toPlainString() + "%" : "—"}</dd>
                </div>
                <div class="mg-fig--solver">
                    <dt>Pinned / Load variance</dt>
                    <dd class="b3c-num">${lockedCount} · ${snapshot.currentLoadVariance().toPlainString()}</dd>
                </div>
                <div class="${report.resourceCollisions().isEmpty() ? "mg-fig--ok" : "mg-fig--danger"}">
                    <dt>Live collisions</dt>
                    <dd class="b3c-num">${report.resourceCollisions().size()}</dd>
                </div>
            </dl>

            @if(latestRun != null)
                <div class="mg-banner mg-banner--solver" role="region" aria-label="Auto-Solve diagnostics">
                    <div class="mg-banner__body">
                        <p class="mg-banner__title">
                            Latest Auto-Solve (${latestRun.runMode()}) ·
                            <span class="b3c-num">${latestRun.primaryPlaced()}/${latestRun.primaryTotal()}</span>
                            primary requests (<span class="b3c-num">${latestRun.placementRatePct().toPlainString()}%</span>) ·
                            Variance <span class="b3c-num">${latestRun.loadVariance().toPlainString()}</span>
                        </p>
                        @if(latestDiagnostics != null)
                            <p class="mg-banner__text">
                                Moved <span class="b3c-num">${latestDiagnostics.movedSections()}</span> unlocked section(s),
                                preserved <span class="b3c-num">${latestDiagnostics.lockedSections()}</span> pinned section(s),
                                resource collisions <span class="b3c-num">${latestDiagnostics.initialResourceCollisions()} &rarr; ${latestDiagnostics.finalResourceCollisions()}</span>,
                                singleton collisions <span class="b3c-num">${latestDiagnostics.initialSingletonCollisions()} &rarr; ${latestDiagnostics.finalSingletonCollisions()}</span>,
                                smoothed <span class="b3c-num">${latestDiagnostics.smoothedStudents()}</span> student seat(s).
                            </p>
                            @if(!latestDiagnostics.warnings().isEmpty())
                                <ul class="mg-banner__list">
                                    @for(var warn : latestDiagnostics.warnings())
                                        <li>${warn}</li>
                                    @endfor
                                </ul>
                            @endif
                        @endif
                    </div>
                </div>
            @endif

            @if(!report.resourceCollisions().isEmpty())
                <div class="mg-banner mg-banner--danger" role="alert">
                    <div class="mg-banner__body">
                        <p class="mg-banner__title">
                            <span class="icon" data-icon="warning" aria-hidden="true"></span>
                            Active schedule collisions (<span class="b3c-num">${report.resourceCollisions().size()}</span> across <span class="b3c-num">${collisionCardCount}</span> section card(s))
                        </p>
                        <ul class="mg-banner__list">
                            @for(var col : report.resourceCollisions())
                                <li><strong>[${col.kind()}]</strong> ${col.periodCode()} · ${col.detail()}</li>
                            @endfor
                        </ul>
                    </div>
                </div>
            @endif

            <div class="mg-toolbar" role="region" aria-label="Board controls">
                <div class="mg-toolbar__group">
                    <div class="mg-axis-tabs" role="navigation" aria-label="Grid axis switcher">
                        <a class="mg-axis-tab${!isRoomAxis ? " is-active" : ""}"
                           href="/scheduling/builder/scenarios/${s.id()}/grid?axis=teacher${daySuffix}"
                           aria-current="${!isRoomAxis ? "page" : null}">
                            <span class="icon" data-icon="person" aria-hidden="true"></span>
                            Teacher &times; Period
                        </a>
                        <a class="mg-axis-tab${isRoomAxis ? " is-active" : ""}"
                           href="/scheduling/builder/scenarios/${s.id()}/grid?axis=room${daySuffix}"
                           aria-current="${isRoomAxis ? "page" : null}">
                            <span class="icon" data-icon="grid_view" aria-hidden="true"></span>
                            Room &times; Period
                        </a>
                    </div>

                    @if(!snapshot.rotationDays().isEmpty())
                        <div class="mg-axis-tabs" role="navigation" aria-label="Rotation day filter">
                            <a class="mg-axis-tab${dayFilter.isBlank() ? " is-active" : ""}"
                               href="/scheduling/builder/scenarios/${s.id()}/grid?axis=${axis}"
                               aria-current="${dayFilter.isBlank() ? "page" : null}">All days</a>
                            @for(var rd : snapshot.rotationDays())
                                <a class="mg-axis-tab${rd.equalsIgnoreCase(dayFilter) ? " is-active" : ""}"
                                   href="/scheduling/builder/scenarios/${s.id()}/grid?axis=${axis}&day=${rd}"
                                   aria-current="${rd.equalsIgnoreCase(dayFilter) ? "page" : null}">Day ${rd}</a>
                            @endfor
                        </div>
                    @endif
                </div>

                <div class="mg-legend" aria-label="Card status legend">
                    <span class="mg-legend__item"><span class="mg-legend__swatch mg-legend__swatch--locked"></span> Pinned</span>
                    <span class="mg-legend__item"><span class="mg-legend__swatch mg-legend__swatch--collision"></span> Collision</span>
                    <span class="mg-legend__item"><span class="mg-legend__swatch mg-legend__swatch--full"></span> Near/at capacity</span>
                </div>
            </div>

            @if(snapshot.periods().isEmpty())
                <section class="b3c-box">
                    <p class="b3c-box__empty">No active bell periods found for ${s.schoolName()}. Configure bell schedules first.</p>
                </section>
            @elseif(boardRows.isEmpty())
                <section class="b3c-box">
                    <p class="b3c-box__empty">
                        No draft sections in this scenario yet.
                        <a href="/scheduling/builder/scenarios/${s.id()}">Add draft sections</a> to populate the Master Grid.
                    </p>
                </section>
            @else
                <div class="mg-board-wrap">
                    <table class="mg-matrix">
                        <caption class="b3c-sr-only">
                            Master schedule ${isRoomAxis ? "Room by Period" : "Teacher by Period"} interactive board
                        </caption>
                        <thead>
                            <tr>
                                <th scope="col" class="mg-matrix__corner">${isRoomAxis ? "Room" : "Teacher"}</th>
                                @for(var period : snapshot.periods())
                                    <th scope="col">
                                        <span class="mg-matrix__period-code">${period.code()}</span>
                                        <span class="mg-matrix__period-name">${period.name()}</span>
                                    </th>
                                @endfor
                            </tr>
                        </thead>
                        <tbody>
                            @for(var row : boardRows)
                                <tr>
                                    <th scope="row" class="mg-matrix__rowhead">
                                        ${row.rowLabel()}
                                        <span class="mg-matrix__rowmeta">${row.sectionCount()} section(s)</span>
                                    </th>
                                    @for(var cell : row.cells())
                                        <td class="mg-cell${cell.hasCollision() ? " mg-cell--collision" : ""}"
                                            data-mg-dropzone="true"
                                            data-row-key="${row.rowKey()}"
                                            data-period-id="${cell.bellPeriodId()}"
                                            data-period-code="${cell.periodCode()}">
                                            <div class="mg-cell__stack">
                                                @if(cell.cards().isEmpty())
                                                    <span class="mg-cell__empty">—</span>
                                                @else
                                                    @for(var card : cell.cards())
                                                        !{
                                                            String seatTone = card.placedSeats() >= card.maxSeats()
                                                                    ? "mg-seat-pill--full"
                                                                    : (card.placedSeats() * 10 >= card.maxSeats() * 8
                                                                            ? "mg-seat-pill--warn"
                                                                            : "mg-seat-pill--ok");
                                                            String cardClasses = "mg-card"
                                                                    + (card.locked() ? " mg-card--locked" : "")
                                                                    + (card.hasCollision() ? " mg-card--collision" : "");
                                                        }
                                                        <article class="${cardClasses}"
                                                                 draggable="${canEdit && !card.locked() ? "true" : "false"}"
                                                                 data-mg-card="true"
                                                                 data-sec-id="${card.id()}"
                                                                 data-sec-label="${card.courseCode()} #${card.sectionNumber()} · ${card.courseTitle()}"
                                                                 data-period-id="${card.bellPeriodId()}"
                                                                 data-rotation-day="${card.rotationDayCode() != null ? card.rotationDayCode() : ""}"
                                                                 data-teacher-id="${card.teacherUserId() != null ? card.teacherUserId().toString() : ""}"
                                                                 data-room="${card.room() != null ? card.room() : ""}"
                                                                 data-locked="${card.locked() ? "true" : "false"}">
                                                            <div class="mg-card__head">
                                                                <div>
                                                                    <div class="mg-card__code">${card.courseCode()} #${card.sectionNumber()}</div>
                                                                    <div class="mg-card__title">${card.courseTitle()}</div>
                                                                </div>
                                                                @if(canEdit)
                                                                    <form method="post" action="/scheduling/builder/scenarios/${s.id()}/grid/lock" class="mg-inline-form">
                                                                        @template.layout.csrf()
                                                                        <input type="hidden" name="sectionId" value="${card.id()}">
                                                                        <input type="hidden" name="locked" value="${card.locked() ? "false" : "true"}">
                                                                        <input type="hidden" name="axis" value="${axis}">
                                                                        <input type="hidden" name="day" value="${dayFilter}">
                                                                        <button type="submit"
                                                                                class="mg-icon-btn${card.locked() ? " mg-icon-btn--pinned" : ""}"
                                                                                aria-label="${card.locked() ? "Unpin" : "Pin"} ${card.courseCode()} section ${card.sectionNumber()}"
                                                                                title="${card.locked() ? "Pinned — click to unlock" : "Unlocked — click to pin"}">
                                                                            <span class="icon" data-icon="${card.locked() ? "push_pin" : "lock"}" aria-hidden="true"></span>
                                                                            ${card.locked() ? "Pinned" : "Pin"}
                                                                        </button>
                                                                    </form>
                                                                @elseif(card.locked())
                                                                    <span class="mg-badge mg-badge--locked">
                                                                        <span class="icon" data-icon="push_pin" aria-hidden="true"></span>
                                                                        Pinned
                                                                    </span>
                                                                @endif
                                                            </div>

                                                            <div class="mg-card__meta">
                                                                <span>${card.dayDisplay()}</span>
                                                                @if(isRoomAxis)
                                                                    <span>· ${card.teacherName() != null ? card.teacherName() : "Unassigned teacher"}</span>
                                                                @else
                                                                    <span>· Room ${card.room() != null ? card.room() : "Unassigned"}</span>
                                                                @endif
                                                            </div>

                                                            <div class="mg-card__foot">
                                                                <span class="mg-seat-pill ${seatTone}" title="Loaded seats / max seats">
                                                                    ${card.placedSeats()} / ${card.maxSeats()} seats
                                                                </span>

                                                                <div class="mg-card-actions">
                                                                    @for(var colKind : card.collisionKinds())
                                                                        <span class="mg-badge mg-badge--collision">
                                                                            <span class="icon" data-icon="warning" aria-hidden="true"></span>
                                                                            ${colKind}
                                                                        </span>
                                                                    @endfor
                                                                    @if(canEdit && !card.locked())
                                                                        <button type="button"
                                                                                class="mg-icon-btn"
                                                                                data-mg-move-trigger="true"
                                                                                aria-label="Move ${card.courseCode()} section ${card.sectionNumber()}">
                                                                            <span class="icon" data-icon="compare_arrows" aria-hidden="true"></span>
                                                                            Move
                                                                        </button>
                                                                    @endif
                                                                </div>
                                                            </div>
                                                        </article>
                                                    @endfor
                                                @endif
                                            </div>
                                        </td>
                                    @endfor
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif

            @if(canEdit)
                <form method="post" action="/scheduling/builder/scenarios/${s.id()}/grid/move" data-mg-drag-form="true" hidden>
                    @template.layout.csrf()
                    <input type="hidden" name="axis" value="${axis}">
                    <input type="hidden" name="day" value="${dayFilter}">
                    <input type="hidden" name="sectionId" value="">
                    <input type="hidden" name="bellPeriodId" value="">
                    <input type="hidden" name="rotationDayCode" value="">
                    <input type="hidden" name="teacherUserId" value="">
                    <input type="hidden" name="room" value="">
                </form>

                <div class="mg-popover-backdrop" data-mg-popover-backdrop="true" hidden>
                    <section class="mg-popover"
                             role="dialog"
                             aria-modal="true"
                             aria-labelledby="mg-move-popover-heading"
                             data-mg-move-popover="true">
                        <div class="mg-popover__head">
                            <h2 class="mg-popover__title" id="mg-move-popover-heading" data-mg-popover-section-label="true">Move section</h2>
                            <button type="button" class="mg-icon-btn" data-mg-popover-close="true" aria-label="Close move dialog">
                                <span class="icon" data-icon="close" aria-hidden="true"></span>
                            </button>
                        </div>
                        <form method="post" action="/scheduling/builder/scenarios/${s.id()}/grid/move" class="mg-popover__body" data-mg-move-form="true">
                            @template.layout.csrf()
                            <input type="hidden" name="axis" value="${axis}">
                            <input type="hidden" name="day" value="${dayFilter}">
                            <input type="hidden" name="sectionId" value="">

                            <div class="mg-field">
                                <label for="mg-move-period">Bell period</label>
                                <select id="mg-move-period" name="bellPeriodId" required>
                                    @for(var period : snapshot.periods())
                                        <option value="${period.bellPeriodId()}">${period.code()} · ${period.name()}</option>
                                    @endfor
                                </select>
                            </div>

                            <div class="mg-field">
                                <label for="mg-move-day">Rotation day</label>
                                <select id="mg-move-day" name="rotationDayCode">
                                    <option value="">Daily</option>
                                    @for(var rd : snapshot.rotationDays())
                                        <option value="${rd}">Day ${rd}</option>
                                    @endfor
                                    @if(snapshot.rotationDays().isEmpty())
                                        <option value="A">Day A</option>
                                        <option value="B">Day B</option>
                                    @endif
                                </select>
                            </div>

                            <div class="mg-field">
                                <label for="mg-move-teacher">Teacher</label>
                                <select id="mg-move-teacher" name="teacherUserId">
                                    <option value="">Unassigned</option>
                                    @for(var t : snapshot.availableTeachers())
                                        <option value="${t.id()}">${t.displayName()}</option>
                                    @endfor
                                </select>
                            </div>

                            <div class="mg-field">
                                <label for="mg-move-room">Room</label>
                                <input id="mg-move-room" name="room" type="text" maxlength="40" placeholder="204">
                            </div>

                            <div class="mg-popover__actions">
                                <button type="button" class="app-button app-button--standard" data-mg-popover-close="true">Cancel</button>
                                <button type="submit" class="app-button app-button--main">Save move</button>
                            </div>
                        </form>
                    </section>
                </div>
            @endif
        </div>
        <script src="${org.hydrogen.web.ui.AssetManifest.url("/js/islands/master_grid.js")}" defer nonce="${TemplateSecurity.cspNonce()}"></script>
    `
)
