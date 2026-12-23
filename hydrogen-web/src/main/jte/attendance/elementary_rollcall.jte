@import java.time.format.DateTimeFormatter
@import java.util.List
@import java.util.Locale
@import org.hydrogen.domain.attendance.AttendanceCode
@import org.hydrogen.domain.attendance.AttendanceSettings
@import org.hydrogen.domain.attendance.ElementaryRollCallModels.HomeroomSheet
@import org.hydrogen.domain.classes.ClassWorkspaceModels.ClassHeaderContext
@import org.hydrogen.domain.grading.gradebook.GradebookModels.AccessibleSection
@import org.hydrogen.web.security.TemplateSecurity
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param HomeroomSheet sheet
@param String activeSession = "AM"
@param List<AccessibleSection> accessibleSections = java.util.List.of()
@param ClassHeaderContext classHeader = null
@param boolean canViewKitchenRollup = false
@param String notice = null
@param String error = null
!{
    var sec = sheet.section();
    var totals = sheet.totals();
    var normalizedSession = "PM".equalsIgnoreCase(activeSession)
            ? "PM"
            : ("BOTH".equalsIgnoreCase(activeSession) ? "BOTH" : "AM");
    var defaultPresentCode = sheet.selectableCodes().stream()
            .filter(AttendanceCode::defaultPresent)
            .map(AttendanceCode::code)
            .findFirst()
            .orElse(sheet.selectableCodes().stream()
                    .filter(AttendanceCode::isPresent)
                    .map(AttendanceCode::code)
                    .findFirst()
                    .orElse("P"));
    var amPresentCount = sheet.roster().stream()
            .filter(r -> "present".equalsIgnoreCase(r.amCategory()) || defaultPresentCode.equalsIgnoreCase(r.amCode()))
            .count();
    var pmPresentCount = sheet.roster().stream()
            .filter(r -> "present".equalsIgnoreCase(r.pmCategory()) || defaultPresentCode.equalsIgnoreCase(r.pmCode()))
            .count();
    var dayFmt = DateTimeFormatter.ofPattern("EEE, MMM d, yyyy", Locale.US);
    var timeFmt = DateTimeFormatter.ofPattern("h:mm a", Locale.US).withZone(AttendanceSettings.DEFAULT_ZONE);
    var cutoffFmt = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
    var dateLabel = dayFmt.format(sheet.attendanceDate());
    var amCutoffLabel = sec.amRollcallCutoff() != null ? cutoffFmt.format(sec.amRollcallCutoff()) : "8:30 AM";
    var pmCutoffLabel = sec.pmRollcallCutoff() != null ? cutoffFmt.format(sec.pmRollcallCutoff()) : "1:00 PM";
    var lunchCutoffLabel = sec.lunchCutoffTime() != null ? cutoffFmt.format(sec.lunchCutoffTime()) : amCutoffLabel;
    var lunchOptions = List.of(
            new String[] {"hot", "Hot"},
            new String[] {"cold", "Cold"},
            new String[] {"sack", "Sack"},
            new String[] {"milk", "Milk"},
            new String[] {"home", "Home"}
    );
    var pageHeading = sec.courseTitle() + " · Elementary Roll-Call";
}
<%-- Elementary K-5 homeroom AM/PM roll-call + 1-click lunch count sheet.
     Strictly operational: carries zero confidential meal eligibility tiers and blurs student names via data-pii-blur. --%>
@template.layout.b3c_shell(
    pageTitle = "Elementary Roll-Call · " + sec.courseCode() + " §" + sec.sectionNumber(),
    districtName = districtName,
    schoolName = sec.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Attendance",
    linkModuleCrumb = false,
    stepper = @`
        @if (classHeader == null)
            <span class="b3c-list-meta">
                <b>${sec.courseCode()}</b> §${sec.sectionNumber()}
                @if (sec.room() != null) · Room <b class="b3c-num">${sec.room()}</b>@endif
                · <span class="b3c-num">${dateLabel}</span>
            </span>
        @endif
    `,
    heading = classHeader != null ? null : pageHeading,
    recordHeader = @`
        @if (classHeader != null)
            @template.classes.class_header(header = classHeader, activeTab = "attendance", dateParam = sheet.attendanceDate().toString())
        @endif
    `,
    headerActions = @`
        @if (canViewKitchenRollup)
            <a class="app-button app-button--standard" href="/cafeteria/kitchen-rollup?schoolId=${sec.schoolId()}&amp;date=${sheet.attendanceDate().toString()}">Kitchen rollup</a>
        @endif
        @if (classHeader == null)
            <a class="app-button app-button--standard" href="/attendance/sections/${sec.sectionId()}?date=${sheet.attendanceDate().toString()}">Period sheet</a>
        @endif
    `,
    pivots = @`
        @template.layout.pivot(label = "Elementary AM/PM roll-call", href = "/attendance/elementary/" + sec.sectionId() + "?date=" + sheet.attendanceDate().toString() + "&session=" + normalizedSession, current = true)
        @template.layout.pivot(label = "Standard roll-call", href = "/attendance/sections/" + sec.sectionId() + "?date=" + sheet.attendanceDate().toString(), current = false)
        @template.layout.pivot(label = "Seating chart", href = "/attendance/sections/" + sec.sectionId() + "/seating?date=" + sheet.attendanceDate().toString(), current = false)
        @if (canViewKitchenRollup)
            @template.layout.pivot(label = "Kitchen lunch rollup", href = "/cafeteria/kitchen-rollup?schoolId=" + sec.schoolId() + "&date=" + sheet.attendanceDate().toString(), current = false)
        @endif
    `,
    extraCss = "/css/students.css,/css/class_workspace.css,/css/elementary_rollcall.css",
    main = @`
        <div class="erc-page"
             data-elementary-rollcall
             data-active-session="${normalizedSession}"
             data-default-present-code="${defaultPresentCode}">

            <p class="erc-meta-strip">
                <span><strong>${sec.courseCode()}</strong> <span class="b3c-num">§${sec.sectionNumber()}</span></span>
                <span>${sec.schoolName()}</span>
                @if (sec.room() != null)
                    <span>Room <strong class="b3c-num">${sec.room()}</strong></span>
                @endif
                <span>AM cutoff <strong class="b3c-num">${amCutoffLabel}</strong></span>
                <span>PM cutoff <strong class="b3c-num">${pmCutoffLabel}</strong></span>
                @if (sec.lunchCountEnabled())
                    <span>Lunch cutoff <strong class="b3c-num">${lunchCutoffLabel}</strong></span>
                @endif
            </p>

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

            <div class="b3c-filter erc-toolbar">
                <div class="erc-toolbar__group">
                    <form method="get" action="/attendance/elementary/${sec.sectionId()}" class="erc-toolbar__group">
                        <input type="hidden" name="session" value="${normalizedSession}">
                        <div class="app-field">
                            <label class="app-field__label" for="erc-date">Attendance date</label>
                            <input id="erc-date" type="date" name="date" class="app-field__input b3c-num" value="${sheet.attendanceDate().toString()}">
                        </div>
                        <button type="submit" class="app-button app-button--standard">Load date</button>
                    </form>

                    @if (accessibleSections != null && accessibleSections.size() > 1)
                        <form method="get" action="/attendance/elementary/switch" class="erc-toolbar__group">
                            <input type="hidden" name="date" value="${sheet.attendanceDate().toString()}">
                            <input type="hidden" name="session" value="${normalizedSession}">
                            <div class="app-field">
                                <label class="app-field__label" for="erc-section-switch">Homeroom</label>
                                <select id="erc-section-switch" name="sectionId" class="app-field__select">
                                    @for (var entry : accessibleSections)
                                        !{var opt = entry.section();}
                                        <option value="${opt.sectionId()}" selected="${opt.sectionId() == sec.sectionId()}">${opt.courseCode()} §${opt.sectionNumber()} · ${opt.courseTitle()}</option>
                                    @endfor
                                </select>
                            </div>
                            <button type="submit" class="app-button app-button--standard">Switch</button>
                        </form>
                    @endif
                </div>

                <div class="erc-toolbar__actions">
                    <nav class="erc-session-tabs" aria-label="Active roll-call session">
                        <a class="erc-session-tab${"AM".equals(normalizedSession) ? " is-active" : ""}"
                           href="/attendance/elementary/${sec.sectionId()}?date=${sheet.attendanceDate().toString()}&amp;session=AM"
                           aria-current="${"AM".equals(normalizedSession) ? "page" : null}">AM session</a>
                        <a class="erc-session-tab${"PM".equals(normalizedSession) ? " is-active" : ""}"
                           href="/attendance/elementary/${sec.sectionId()}?date=${sheet.attendanceDate().toString()}&amp;session=PM"
                           aria-current="${"PM".equals(normalizedSession) ? "page" : null}">PM session</a>
                        <a class="erc-session-tab${"BOTH".equals(normalizedSession) ? " is-active" : ""}"
                           href="/attendance/elementary/${sec.sectionId()}?date=${sheet.attendanceDate().toString()}&amp;session=BOTH"
                           aria-current="${"BOTH".equals(normalizedSession) ? "page" : null}">Full day</a>
                    </nav>

                    @if (sec.submitted())
                        <span class="b3c-chip b3c-chip--ok">Submitted@if (sec.submittedAt() != null) · <span class="b3c-num">${timeFmt.format(sec.submittedAt())}</span>@endif</span>
                    @else
                        <span class="b3c-chip b3c-chip--warn">Not yet submitted</span>
                    @endif
                </div>
            </div>

            <form method="post" action="/attendance/elementary/${sec.sectionId()}" id="erc-rollcall-form">
                @template.layout.csrf()
                <input type="hidden" name="date" value="${sheet.attendanceDate().toString()}">
                <input type="hidden" name="session" value="${normalizedSession}">

                <div class="erc-totals-bar" data-erc-totals-bar aria-label="Live homeroom totals">
                    <div class="erc-totals-bar__metrics">
                        <div class="erc-metric erc-metric--present">
                            <span class="erc-metric__label">AM Present</span>
                            <span class="erc-metric__val" data-erc-count="am-present">${amPresentCount}</span>
                        </div>
                        <div class="erc-metric erc-metric--present">
                            <span class="erc-metric__label">PM Present</span>
                            <span class="erc-metric__val" data-erc-count="pm-present">${pmPresentCount}</span>
                        </div>
                        @if (sec.lunchCountEnabled())
                            <div class="erc-metric erc-metric--hot">
                                <span class="erc-metric__label">Hot</span>
                                <span class="erc-metric__val" data-erc-count="hot">${totals.hotCount()}</span>
                            </div>
                            <div class="erc-metric erc-metric--cold">
                                <span class="erc-metric__label">Cold</span>
                                <span class="erc-metric__val" data-erc-count="cold">${totals.coldCount()}</span>
                            </div>
                            <div class="erc-metric erc-metric--sack">
                                <span class="erc-metric__label">Sack</span>
                                <span class="erc-metric__val" data-erc-count="sack">${totals.sackCount()}</span>
                            </div>
                            <div class="erc-metric erc-metric--milk">
                                <span class="erc-metric__label">Milk</span>
                                <span class="erc-metric__val" data-erc-count="milk">${totals.milkCount()}</span>
                            </div>
                            <div class="erc-metric erc-metric--home">
                                <span class="erc-metric__label">Home</span>
                                <span class="erc-metric__val" data-erc-count="home">${totals.homeCount()}</span>
                            </div>
                            <div class="erc-metric">
                                <span class="erc-metric__label">Kitchen meals</span>
                                <span class="erc-metric__val" data-erc-count="meals">${totals.totalMeals()}</span>
                            </div>
                            <div class="erc-metric erc-metric--absent">
                                <span class="erc-metric__label">AM absent excl.</span>
                                <span class="erc-metric__val" data-erc-count="excluded">${totals.excludedAbsentCount()}</span>
                            </div>
                        @endif
                    </div>

                    <div class="erc-totals-bar__actions">
                        <button type="button"
                                class="app-button app-button--standard"
                                data-erc-mark-all-present="${normalizedSession}">
                            @if ("BOTH".equals(normalizedSession))
                                Mark all present
                            @else
                                Mark all ${normalizedSession} present
                            @endif
                        </button>
                        <button type="submit" class="app-button app-button--main">
                            @if (sec.lunchCountEnabled())
                                Save roll-call &amp; lunch count
                            @else
                                Save roll-call
                            @endif
                        </button>
                    </div>
                    <span class="b3c-sr-only" aria-live="polite" data-erc-live-announce></span>
                </div>

                <section class="b3c-box b3c-box--flush" aria-labelledby="erc-roster-heading">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="erc-roster-heading">Homeroom roll-call &amp; lunch count</h2>
                        <span class="b3c-box__meta">
                            <span class="b3c-num">${sheet.roster().size()}</span> students · We automatically exclude students marked AM absent from lunch totals.
                        </span>
                    </div>

                    @if (sheet.roster().isEmpty())
                        <p class="b3c-box__empty">We did not find any actively scheduled students in this homeroom for ${dateLabel}.</p>
                    @else
                        <div class="erc-roster">
                            <div class="erc-roster-head${sec.lunchCountEnabled() ? "" : " erc-roster-head--no-lunch"}" aria-hidden="true">
                                <span>Student</span>
                                <span>AM attendance</span>
                                <span>PM attendance</span>
                                @if (sec.lunchCountEnabled())
                                    <span>Lunch choice</span>
                                @endif
                            </div>

                            @for (var row : sheet.roster())
                                !{
                                    var amSlotLocked = row.amClerkLocked() || row.dailyClerkOverride() || (row.clerkLocked() && !row.pmClerkLocked());
                                    var pmSlotLocked = row.pmClerkLocked() || row.dailyClerkOverride() || (row.clerkLocked() && !row.amClerkLocked());
                                    var amLockedCat = row.amAbsent() ? "absent" : (row.amCategory() != null ? row.amCategory() : "");
                                    var pmLockedCat = row.pmCategory() != null ? row.pmCategory() : "";
                                    var rowClasses = "erc-row"
                                            + (sec.lunchCountEnabled() ? "" : " erc-row--no-lunch")
                                            + (row.amAbsent() ? " erc-row--am-absent" : "")
                                            + (row.clerkLocked() ? " erc-row--locked" : "");
                                }
                                <div class="${rowClasses}"
                                     data-erc-row
                                     data-student-id="${row.studentId()}"
                                     data-am-locked="${amSlotLocked ? "true" : "false"}"
                                     data-am-locked-category="${amLockedCat}"
                                     data-pm-locked="${pmSlotLocked ? "true" : "false"}"
                                     data-pm-locked-category="${pmLockedCat}">
                                    <input type="hidden" name="studentIds" value="${row.studentId()}">

                                    <div class="erc-student">
                                        <span class="erc-student__name" data-pii-blur>${row.displayName()}</span>
                                        <span class="erc-student__meta">
                                            @if (row.gradeLevel() != null)Grade <span class="b3c-num">${row.gradeLevel()}</span>@endif
                                            @if (row.seatNumber() != null) · Seat <span class="b3c-num">${row.seatNumber()}</span>@endif
                                            @if (row.dailyClerkOverride()) · Daily status set by desk@endif
                                        </span>
                                    </div>

                                    <div class="erc-slot">
                                        <span class="erc-slot__label">AM attendance</span>
                                        @if (amSlotLocked)
                                            <span class="erc-lock-badge" data-locked-badge="AM">
                                                Locked by Attendance Desk@if (row.amCode() != null) · <span class="b3c-num">${row.amCode()}</span>@endif
                                            </span>
                                        @else
                                            <div class="erc-chips" role="radiogroup" aria-label="AM attendance">
                                                @for (var code : sheet.selectableCodes())
                                                    !{
                                                        var attCat = code.isPresent() ? "present"
                                                                : (code.isAbsentExcused() || code.isAbsentUnexcused()) ? "absent"
                                                                : code.isTardy() ? "tardy"
                                                                : code.category();
                                                        var checkedAm = code.code().equalsIgnoreCase(row.amCode());
                                                    }
                                                    <label class="erc-chip" data-att-code="${code.code()}" data-att-category="${attCat}">
                                                        <input type="radio"
                                                               name="am[${row.studentId()}]"
                                                               value="${code.code()}"
                                                               data-erc-slot="AM"
                                                               data-att-category="${attCat}"
                                                               checked="${checkedAm}">
                                                        <span class="erc-chip__face">${code.code()}<span class="b3c-sr-only"> ${code.label()}</span></span>
                                                    </label>
                                                @endfor
                                            </div>
                                        @endif
                                    </div>

                                    <div class="erc-slot">
                                        <span class="erc-slot__label">PM attendance</span>
                                        @if (pmSlotLocked)
                                            <span class="erc-lock-badge" data-locked-badge="PM">
                                                Locked by Attendance Desk@if (row.pmCode() != null) · <span class="b3c-num">${row.pmCode()}</span>@endif
                                            </span>
                                        @else
                                            <div class="erc-chips" role="radiogroup" aria-label="PM attendance">
                                                @for (var code : sheet.selectableCodes())
                                                    !{
                                                        var attCat = code.isPresent() ? "present"
                                                                : (code.isAbsentExcused() || code.isAbsentUnexcused()) ? "absent"
                                                                : code.isTardy() ? "tardy"
                                                                : code.category();
                                                        var checkedPm = code.code().equalsIgnoreCase(row.pmCode());
                                                    }
                                                    <label class="erc-chip" data-att-code="${code.code()}" data-att-category="${attCat}">
                                                        <input type="radio"
                                                               name="pm[${row.studentId()}]"
                                                               value="${code.code()}"
                                                               data-erc-slot="PM"
                                                               data-att-category="${attCat}"
                                                               checked="${checkedPm}">
                                                        <span class="erc-chip__face">${code.code()}<span class="b3c-sr-only"> ${code.label()}</span></span>
                                                    </label>
                                                @endfor
                                            </div>
                                        @endif
                                    </div>

                                    @if (sec.lunchCountEnabled())
                                        <div class="erc-slot">
                                            <span class="erc-slot__label">Lunch choice</span>
                                            <div class="erc-chips" role="radiogroup" aria-label="Lunch choice">
                                                @for (var opt : lunchOptions)
                                                    !{var checkedLunch = !row.amAbsent() && opt[0].equalsIgnoreCase(row.lunchChoice());}
                                                    <label class="erc-chip erc-chip--lunch" data-lunch-choice="${opt[0]}">
                                                        <input type="radio"
                                                               name="lunch[${row.studentId()}]"
                                                               value="${opt[0]}"
                                                               data-erc-lunch="true"
                                                               checked="${checkedLunch}"
                                                               disabled="${row.amAbsent()}">
                                                        <span class="erc-chip__face">${opt[1]}</span>
                                                    </label>
                                                @endfor
                                            </div>
                                            <span class="erc-lunch-excluded" data-erc-excluded-note hidden="${!row.amAbsent()}">
                                                Excluded while AM Absent
                                            </span>
                                        </div>
                                    @endif
                                </div>
                            @endfor
                        </div>

                        <div class="erc-footer-form">
                            @if (sec.lunchCountEnabled())
                                <div class="erc-notes-field">
                                    <label class="app-field__label" for="erc-notes">Optional kitchen notes for this room</label>
                                    <input id="erc-notes"
                                           type="text"
                                           name="notes"
                                           maxlength="300"
                                           class="app-field__input"
                                           placeholder="Example: Field trip sack lunches ready by 10:45 AM"
                                           value="${sheet.lunchNotes() != null ? sheet.lunchNotes() : ""}">
                                </div>
                            @endif

                            <div class="erc-footer-actions">
                                <p class="erc-sync-note">
                                    We preserve every row locked by the Attendance Desk and update daily attendance and kitchen prep counts together when you save.
                                    @if (sec.syncedToCafeteriaAt() != null)
                                        Last synced to cafeteria at <span class="b3c-num">${timeFmt.format(sec.syncedToCafeteriaAt())}</span>.
                                    @endif
                                </p>
                                <button type="submit" class="app-button app-button--main">
                                    @if (sec.lunchCountEnabled())
                                        Save roll-call &amp; lunch count
                                    @else
                                        Save roll-call
                                    @endif
                                </button>
                            </div>
                        </div>
                    @endif
                </section>
            </form>
        </div>
        <script src="/js/elementary_rollcall.js" defer nonce="${TemplateSecurity.cspNonce()}"></script>
    `
)
