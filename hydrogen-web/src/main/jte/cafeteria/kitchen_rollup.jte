@import java.time.LocalDate
@import java.time.format.DateTimeFormatter
@import java.util.List
@import java.util.Locale
@import org.hydrogen.domain.attendance.AttendanceSettings
@import org.hydrogen.domain.attendance.ElementaryRollCallModels.KitchenLunchRollup
@import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess deskAccess = null
@param List<SchoolOption> visibleSchools = java.util.List.of()
@param long activeSchoolId
@param LocalDate serviceDate
@param KitchenLunchRollup rollup
@param String notice = null
@param String error = null
!{
    var totals = rollup.buildingTotals();
    var dayFmt = DateTimeFormatter.ofPattern("EEE, MMM d, yyyy", Locale.US);
    var timeFmt = DateTimeFormatter.ofPattern("h:mm a", Locale.US).withZone(AttendanceSettings.DEFAULT_ZONE);
    var cutoffFmt = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
    var dateLabel = dayFmt.format(serviceDate);
    var cutoffLabel = rollup.cutoffTime() != null ? cutoffFmt.format(rollup.cutoffTime()) : "9:00 AM";
    var missingRooms = rollup.rooms().stream().filter(r -> !r.submitted()).toList();
    var roomsStatusClass = rollup.totalRooms() > 0 && rollup.submittedRooms() == rollup.totalRooms()
            ? "erc-fig--ok"
            : (rollup.pastCutoff() ? "erc-fig--danger" : "erc-fig--warn");
    var displaySchool = rollup.schoolName() != null && !rollup.schoolName().isBlank() ? rollup.schoolName() : schoolName;
}
<%-- Building Kitchen Lunch Count Rollup: strictly operational meal counts by room.
     Zero confidential USDA meal eligibility tiers and zero student names. --%>
@template.layout.b3c_shell(
    pageTitle = "Kitchen Lunch Rollup",
    districtName = districtName,
    schoolName = displaySchool,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Cafeteria",
    heading = "Kitchen lunch rollup",
    stepper = @`
        <span class="b3c-list-meta">
            <b>${displaySchool}</b> · Service date <b class="b3c-num">${dateLabel}</b> · Cutoff <span class="b3c-num">${cutoffLabel}</span>
        </span>
    `,
    pivots = @`
        @if (deskAccess != null && deskAccess.moduleEnabled())
            @template.cafeteria.subnav(
                current = "kitchen-rollup",
                section = "pivots",
                posEnabled = deskAccess.posEnabled(),
                canOperatePos = deskAccess.canOperatePos(),
                canAccounts = deskAccess.canViewAccounts(),
                canVoidAdjust = deskAccess.canVoidAdjust(),
                canMenus = deskAccess.canManageMenus(),
                canViewTier3 = deskAccess.canViewEligibilityConfidential(),
                canManageTier3 = deskAccess.canManageEligibility(),
                canCep = deskAccess.canCepAudit(),
                canClaims = deskAccess.canClaimsAndGl(),
                canSettings = deskAccess.canManageSettings())
        @endif
        @template.layout.pivot(
            label = "Kitchen rollup",
            href = "/cafeteria/kitchen-rollup?schoolId=" + activeSchoolId + "&date=" + serviceDate.toString(),
            current = true)
    `,
    extraCss = "/css/cafeteria.css,/css/elementary_rollcall.css",
    main = @`
        <div class="erc-page">
            @if (notice != null && !notice.isBlank())
                <div class="erc-banner erc-banner--ok" role="status">
                    <p class="erc-banner__title">${notice}</p>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="erc-banner erc-banner--danger" role="alert">
                    <p class="erc-banner__title">${error}</p>
                </div>
            @endif

            <form method="get" action="/cafeteria/kitchen-rollup" class="b3c-filter">
                @if (visibleSchools != null && !visibleSchools.isEmpty())
                    <div class="app-field">
                        <label class="app-field__label" for="kr-school">School</label>
                        <select class="app-field__select" id="kr-school" name="schoolId">
                            @for (var sc : visibleSchools)
                                <option value="${sc.id()}" selected="${sc.id() == activeSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @endif
                <div class="app-field">
                    <label class="app-field__label" for="kr-date">Service date</label>
                    <input class="app-field__input b3c-num" id="kr-date" name="date" type="date" value="${serviceDate.toString()}">
                </div>
                <div class="b3c-filter__actions">
                    <button type="submit" class="app-button app-button--standard">Apply</button>
                </div>
            </form>

            <dl class="b3c-figures" aria-label="Building kitchen lunch totals">
                <div class="erc-fig--hot">
                    <dt>Hot</dt>
                    <dd class="b3c-num">${totals.hotCount()}</dd>
                </div>
                <div class="erc-fig--cold">
                    <dt>Cold</dt>
                    <dd class="b3c-num">${totals.coldCount()}</dd>
                </div>
                <div class="erc-fig--sack">
                    <dt>Sack</dt>
                    <dd class="b3c-num">${totals.sackCount()}</dd>
                </div>
                <div class="erc-fig--milk">
                    <dt>Milk</dt>
                    <dd class="b3c-num">${totals.milkCount()}</dd>
                </div>
                <div class="erc-fig--home">
                    <dt>Home</dt>
                    <dd class="b3c-num">${totals.homeCount()}</dd>
                </div>
                <div class="erc-fig--ok">
                    <dt>Total meals</dt>
                    <dd class="b3c-num">${totals.totalMeals()}</dd>
                </div>
                <div class="${roomsStatusClass}">
                    <dt>Rooms submitted</dt>
                    <dd class="b3c-num">${rollup.submittedRooms()} / ${rollup.totalRooms()}</dd>
                </div>
                <div>
                    <dt>Excluded absent</dt>
                    <dd class="b3c-num">${totals.excludedAbsentCount()}</dd>
                </div>
            </dl>

            @if (!missingRooms.isEmpty())
                <section class="b3c-box b3c-box--flush" aria-labelledby="kr-missing-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="kr-missing-title">Waiting on rooms</h2>
                        <span class="b3c-box__meta">
                            We are still waiting on <span class="b3c-num">${missingRooms.size()}</span>
                            ${missingRooms.size() == 1 ? "homeroom" : "homerooms"}
                            @if (rollup.pastCutoff()) past the <span class="b3c-num">${cutoffLabel}</span> cutoff.@else before the <span class="b3c-num">${cutoffLabel}</span> cutoff.@endif
                        </span>
                    </div>
                    <ul class="erc-missing-list">
                        @for (var missing : missingRooms)
                            <li class="erc-missing-item">
                                <span>
                                    <strong>${missing.roomLabel() != null && !missing.roomLabel().isBlank() ? missing.roomLabel() : missing.courseTitle()}</strong>
                                    @if (missing.teacherName() != null && !missing.teacherName().isBlank()) · ${missing.teacherName()}@endif
                                </span>
                                @if (missing.rollCallHref() != null && !missing.rollCallHref().isBlank())
                                    <a href="${missing.rollCallHref()}">Open roll-call</a>
                                @endif
                            </li>
                        @endfor
                    </ul>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="kr-rooms-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="kr-rooms-title">Room-by-room lunch counts</h2>
                    <span class="b3c-box__meta">
                        We exclude AM absent students automatically · Updated <span class="b3c-num">${timeFmt.format(rollup.generatedAt())}</span>
                    </span>
                </div>

                @if (rollup.rooms().isEmpty())
                    <p class="b3c-box__empty">We did not find any active homerooms scheduled for ${displaySchool} on ${dateLabel}.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Homeroom lunch count breakdown">
                        <table class="b3c-table-wide erc-stack" data-no-row-select>
                            <caption class="b3c-sr-only">Homeroom lunch counts for ${displaySchool} on ${dateLabel}</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Room &amp; teacher</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Submitted</th>
                                    <th scope="col" class="b3c-table-wide__num">Hot</th>
                                    <th scope="col" class="b3c-table-wide__num">Cold</th>
                                    <th scope="col" class="b3c-table-wide__num">Sack</th>
                                    <th scope="col" class="b3c-table-wide__num">Milk</th>
                                    <th scope="col" class="b3c-table-wide__num">Home</th>
                                    <th scope="col" class="b3c-table-wide__num">Meals</th>
                                    <th scope="col" class="b3c-table-wide__num">Absent excl.</th>
                                    <th scope="col">Notes</th>
                                    <th scope="col" class="b3c-table-wide__actions">Action</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var room : rollup.rooms())
                                    !{var rt = room.totals();}
                                    <tr>
                                        <td data-label="Room &amp; teacher">
                                            <strong>${room.roomLabel() != null && !room.roomLabel().isBlank() ? room.roomLabel() : room.courseTitle()}</strong>
                                            <span class="b3c-quiet">
                                                @if (room.teacherName() != null && !room.teacherName().isBlank()) · ${room.teacherName()}@endif
                                                · <span class="b3c-num">${room.enrolledCount()}</span> enrolled
                                            </span>
                                        </td>
                                        <td data-label="Status">
                                            @if (room.submitted())
                                                <span class="b3c-chip b3c-chip--ok">Submitted</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">Missing</span>
                                            @endif
                                        </td>
                                        <td data-label="Submitted" class="b3c-num">
                                            @if (room.submittedAt() != null)
                                                ${timeFmt.format(room.submittedAt())}
                                                @if (room.submittedByName() != null && !room.submittedByName().isBlank())
                                                    <span class="b3c-quiet"> · ${room.submittedByName()}</span>
                                                @endif
                                            @else
                                                —
                                            @endif
                                        </td>
                                        <td data-label="Hot" class="b3c-table-wide__num b3c-num">${rt.hotCount()}</td>
                                        <td data-label="Cold" class="b3c-table-wide__num b3c-num">${rt.coldCount()}</td>
                                        <td data-label="Sack" class="b3c-table-wide__num b3c-num">${rt.sackCount()}</td>
                                        <td data-label="Milk" class="b3c-table-wide__num b3c-num">${rt.milkCount()}</td>
                                        <td data-label="Home" class="b3c-table-wide__num b3c-num">${rt.homeCount()}</td>
                                        <td data-label="Meals" class="b3c-table-wide__num b3c-num"><strong>${rt.totalMeals()}</strong></td>
                                        <td data-label="Absent excl." class="b3c-table-wide__num b3c-num">${rt.excludedAbsentCount()}</td>
                                        <td data-label="Notes">${room.notes() != null && !room.notes().isBlank() ? room.notes() : "—"}</td>
                                        <td data-label="Action" class="b3c-table-wide__actions">
                                            @if (room.rollCallHref() != null && !room.rollCallHref().isBlank())
                                                <a class="app-button app-button--text" href="${room.rollCallHref()}">Open roll-call</a>
                                            @else
                                                <a class="app-button app-button--text" href="/attendance/elementary/${room.sectionId()}?date=${serviceDate.toString()}">Open roll-call</a>
                                            @endif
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
