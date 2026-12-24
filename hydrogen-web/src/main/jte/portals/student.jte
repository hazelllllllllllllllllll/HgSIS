@import java.math.BigDecimal
@import java.util.List
@import org.hydrogen.domain.assets.AssetModels.ParentPortalDevicesSummary
@import org.hydrogen.domain.cafeteria.CafeteriaModels.PortalMealBenefitsCard
@import org.hydrogen.domain.counseling.CounselingModels.PortalEdpSummary
@import org.hydrogen.domain.counseling.CounselingPhase2Models.PortalIripCardView
@import org.hydrogen.domain.fees.FeeModels
@import org.hydrogen.domain.fees.FeeModels.PortalStudentFeeSummary
@import org.hydrogen.domain.health.HealthNoticeService.PortalHealthComplianceSummary
@import org.hydrogen.domain.lockers.LockerParkingModels.PortalLockerParkingSummary
@import org.hydrogen.domain.portals.PortalAccessService.StudentPortalView
@import org.hydrogen.domain.portals.PortalAccessService.ViewerRole
@import org.hydrogen.domain.sped.SpecialProgramsModels.PortalSpecialProgramsSummary
@import org.hydrogen.domain.standards.StandardsPhase2Models.PortalReportCardsWorkspace
@import org.hydrogen.domain.standards.StandardsPhase2Models.PortalStandardsProgressView
@import org.hydrogen.domain.transportation.DailyDismissalModels.PortalDismissalView
@import org.hydrogen.web.portals.PortalChromeModel
@import org.hydrogen.web.portals.PortalController
@import org.hydrogen.web.portals.PortalController.OverviewAcademicStats
@import org.hydrogen.web.portals.PortalController.OverviewActionItem
@import org.hydrogen.web.portals.PortalController.RecentAssignmentRow
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param StudentPortalView view
@param PortalChromeModel portalChrome = null
@param OverviewAcademicStats academicStats = null
@param List<RecentAssignmentRow> recentAssignments = null
@param List<OverviewActionItem> actionItems = null
@param String errorMessage = null
@param PortalHealthComplianceSummary healthCompliance = null
@param PortalMealBenefitsCard mealBenefitsCard = null
@param PortalStudentFeeSummary feeStudentSummary = null
@param PortalEdpSummary edpSummary = null
@param ParentPortalDevicesSummary portalAssetsSummary = null
@param PortalReportCardsWorkspace portalReportCards = null
@param PortalStandardsProgressView portalStandardsProgress = null
@param PortalIripCardView iripCard = null
@param PortalSpecialProgramsSummary specialProgramsSummary = null
@param PortalDismissalView dismissalSummary = null
@param PortalLockerParkingSummary portalLockerParkingSummary = null
@param boolean scheduleGated = false
@template.layout.portal_shell(
    pageTitle = view.access().viewerRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = view.access().viewerRole() == ViewerRole.STUDENT ? "Student Portal" : "Family Portal",
    studentViewer = view.access().viewerRole() == ViewerRole.STUDENT,
    main = @`
        !{boolean isStudent = view.access().viewerRole() == ViewerRole.STUDENT;
          boolean mtssOnly = org.hydrogen.web.ui.shell.UiShellContext.isMtssStandalone();
          OverviewAcademicStats stats = academicStats != null ? academicStats : new OverviewAcademicStats(null, view.courses().size(), 0);
          List<OverviewActionItem> actions = actionItems != null ? actionItems : List.of();
          List<RecentAssignmentRow> recent = recentAssignments != null ? recentAssignments : List.of();
          boolean hasFees = !mtssOnly && feeStudentSummary != null && feeStudentSummary.moduleEnabled() && feeStudentSummary.allowed();
          boolean hasMeals = !mtssOnly && mealBenefitsCard != null && mealBenefitsCard.moduleEnabled();
          boolean hasSped = PortalController.hasSpecialProgramsContent(specialProgramsSummary);
          boolean spedAlreadyInActions = actions.stream().anyMatch(i -> i.href().contains("/special-programs"));}
        @template.portals.nav(
            studentId = view.studentId(),
            studentDisplayName = view.studentDisplayName(),
            gradeLevel = view.gradeLevel(),
            schoolName = view.schoolName(),
            sisId = view.sisId(),
            activeTab = "overview",
            portalChrome = portalChrome
        )

        @if (errorMessage != null && !errorMessage.isBlank())
            <div class="sx-problems" role="alert">${errorMessage}</div>
        @endif

        <ul class="pt-kpi-grid" aria-label="At-a-glance status">
            @if (!mtssOnly && view.access().canViewGrades())
                @if (scheduleGated)
                    <li>
                        <a class="pt-kpi pt-kpi--warn" href="/portal/confirm?studentId=${view.studentId()}">
                            <span class="pt-kpi__label">Classes &amp; Schedule</span>
                            <span class="pt-kpi__value">Action needed</span>
                            <span class="pt-kpi__sub">Confirm annual data to unlock schedule</span>
                        </a>
                    </li>
                @else
                    <li>
                        <a class="pt-kpi${stats.totalMissingCount() > 0 ? " pt-kpi--warn" : ""}" href="/portal/students/${view.studentId()}/academics">
                            <span class="pt-kpi__label">${isStudent ? "My Classes" : "Classes & Grades"}</span>
                            <span class="pt-kpi__value">
                                @if (stats.averageGradePercent() != null)
                                    ${stats.averageGradePercent().toPlainString()}%
                                @elseif (portalStandardsProgress != null && portalStandardsProgress.moduleEnabled() && portalStandardsProgress.k5Student())
                                    Standards
                                @else
                                    ${stats.courseCount()}
                                @endif
                            </span>
                            <span class="pt-kpi__sub">
                                @if (stats.totalMissingCount() > 0)
                                    ${stats.courseCount()} ${stats.courseCount() == 1 ? "class" : "classes"} · ${stats.totalMissingCount()} missing
                                @elseif (stats.courseCount() > 0)
                                    ${stats.courseCount()} ${stats.courseCount() == 1 ? "class" : "classes"} · All work turned in
                                @else
                                    No classes scheduled
                                @endif
                            </span>
                        </a>
                    </li>
                @endif
            @endif

            @if (!mtssOnly && view.access().canViewAttendance() && view.attendance() != null)
                !{var att = view.attendance();
                  int unexcused = att.daysAbsentUnexcused();
                  boolean highRate = att.attendanceRatePercent() != null && att.attendanceRatePercent().compareTo(new BigDecimal("95.00")) >= 0;
                  String attClass = unexcused >= 3 ? " pt-kpi--danger" : (unexcused > 0 ? " pt-kpi--warn" : (highRate ? " pt-kpi--ok" : ""));}
                <li>
                    <a class="pt-kpi${attClass}" href="/portal/students/${view.studentId()}/attendance">
                        <span class="pt-kpi__label">${isStudent ? "Your Attendance" : "Attendance"}</span>
                        <span class="pt-kpi__value">${att.attendanceRatePercent().toPlainString()}%</span>
                        <span class="pt-kpi__sub">
                            @if (unexcused == 0)
                                0 unexcused absences
                            @else
                                ${unexcused} unexcused ${unexcused == 1 ? "absence" : "absences"}
                            @endif
                        </span>
                    </a>
                </li>
            @endif

            @if (hasFees || hasMeals)
                !{boolean owesFees = hasFees && feeStudentSummary.currentBalance().signum() > 0;
                  boolean mealNeedsAction = hasMeals && mealBenefitsCard.actionNeeded();
                  String hhClass = (owesFees || mealNeedsAction) ? " pt-kpi--warn" : " pt-kpi--ok";}
                <li>
                    <a class="pt-kpi${hhClass}" href="/portal/students/${view.studentId()}/household">
                        <span class="pt-kpi__label">Balance &amp; Meals</span>
                        <span class="pt-kpi__value">
                            @if (hasFees)
                                ${FeeModels.formatUsd(feeStudentSummary.currentBalance())}
                            @else
                                ${mealBenefitsCard.statusLabel()}
                            @endif
                        </span>
                        <span class="pt-kpi__sub">
                            @if (hasMeals)
                                ${mealBenefitsCard.canDownloadNoticePdf() ? "Notice ready" : "Meal account active"}
                            @elseif (owesFees)
                                ${feeStudentSummary.openObligations().size()} open ${feeStudentSummary.openObligations().size() == 1 ? "item" : "items"}
                            @else
                                All school fees paid
                            @endif
                        </span>
                    </a>
                </li>
            @endif

            <li>
                <a class="pt-kpi${actions.isEmpty() ? " pt-kpi--ok" : " pt-kpi--warn"}" href="${actions.isEmpty() ? "/portal/students/" + view.studentId() + "/support" : "#pt-actions-card"}">
                    <span class="pt-kpi__label">Action Items</span>
                    <span class="pt-kpi__value">${actions.size()}</span>
                    <span class="pt-kpi__sub">
                        @if (actions.isEmpty())
                            All caught up
                        @elseif (actions.size() == 1)
                            1 item needs attention
                        @else
                            ${actions.size()} items need attention
                        @endif
                    </span>
                </a>
            </li>
        </ul>

        @if (!actions.isEmpty())
            <section id="pt-actions-card" class="b3c-box pt-attention" aria-labelledby="pt-actions-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pt-actions-title">@template.layout.icon(name = "notifications")Needs your attention</h2>
                    <span class="b3c-box__meta b3c-num">${actions.size()} ${actions.size() == 1 ? "item" : "items"}</span>
                </div>
                <ul class="pt-attention-list">
                    @for (var item : actions)
                        <li class="pt-attention-item">
                            <span class="pt-attention-item__text">
                                @template.layout.icon(name = item.icon())
                                <span>${item.label()}</span>
                            </span>
                            <a class="app-button app-button--standard" href="${item.href()}">${item.actionLabel()}</a>
                        </li>
                    @endfor
                </ul>
            </section>
        @endif

        @if (!mtssOnly && scheduleGated)
            <section class="b3c-box" aria-labelledby="schedule-gate-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="schedule-gate-title">@template.layout.icon(name = "lock")This year's schedule</h2>
                    <span class="b3c-chip b3c-chip--warn">Confirmation required</span>
                </div>
                <p class="b3c-note">Complete your annual data confirmation to view this year's schedule. We hold class schedules until a parent or guardian reviews contact details, emergency pickup contacts, and annual permissions.</p>
                <div class="pt-card-actions">
                    <a class="app-button app-button--main" href="/portal/confirm?studentId=${view.studentId()}">@template.layout.icon(name = "verified")Complete annual data confirmation</a>
                </div>
            </section>
        @elseif (!mtssOnly && view.access().canViewGrades())
            <section class="b3c-box" aria-labelledby="standing-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="standing-title">${isStudent ? "Your classes" : "Current classes"}</h2>
                    <a class="app-button app-button--text" href="/portal/students/${view.studentId()}/academics">@template.layout.icon(name = "grading")Try What-If calculator</a>
                </div>
                @if (view.courses().isEmpty())
                    <p class="b3c-note">No active classes scheduled.</p>
                @else
                    <ul class="pt-tiles">
                        @for (var course : view.courses())
                            <li>
                                <a class="pt-tile" id="course-section-${course.sectionId()}" href="/portal/students/${view.studentId()}/academics?sectionId=${course.sectionId()}">
                                    <span class="pt-tile__course">${course.courseTitle()} · ${course.courseCode()}</span>
                                    <span class="pt-tile__meta">${course.teacherNames()} · ${course.gradingPeriodName() != null ? course.gradingPeriodName() : "Current"}</span>
                                    <span class="pt-tile__grade">
                                        @if (course.displayCurrentPercentage() != null)
                                            <span class="pt-tile__letter">${course.displayCurrentLetter() != null ? course.displayCurrentLetter() : ""}</span>
                                            <span class="pt-tile__pct b3c-num">${course.displayCurrentPercentage().toPlainString()}%</span>
                                        @else
                                            <span class="pt-tile__none">No grades yet</span>
                                        @endif
                                    </span>
                                    <span class="pt-tile__meta pt-tile__foot">
                                        @if (course.projection().current().missingCount() > 0)
                                            <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "warning")<span class="b3c-num">${course.projection().current().missingCount()}</span> missing</span>
                                        @else
                                            <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Up to date</span>
                                        @endif
                                        <span>@template.layout.icon(name = "chevron_right")</span>
                                    </span>
                                </a>
                            </li>
                        @endfor
                    </ul>
                @endif
            </section>

            @if (!recent.isEmpty())
                <section class="b3c-box b3c-box--flush" aria-labelledby="recent-work-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="recent-work-title">Recent &amp; missing assignments</h2>
                        <span class="b3c-box__meta">Based on posted teacher grades</span>
                    </div>
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide pt-stack">
                            <caption class="b3c-sr-only">Recent and missing published assignments</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Assignment</th>
                                    <th scope="col">Class</th>
                                    <th scope="col" class="b3c-table-wide__num">Score</th>
                                    <th scope="col">Status</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : recent)
                                    <tr>
                                        <td class="admin-list__name" data-label="Assignment">${row.assignmentTitle()}</td>
                                        <td data-label="Class">${row.courseTitle()}</td>
                                        <td class="b3c-table-wide__num b3c-num" data-label="Score">
                                            ${row.actualScore() != null ? row.actualScore().toPlainString() : "—"} / ${row.pointsPossible().toPlainString()}
                                        </td>
                                        <td data-label="Status">
                                            !{var rawAssignStatus = row.statusCode() == null ? "" : row.statusCode().trim();
                                              var assignStatusLabel = switch (rawAssignStatus.toLowerCase(java.util.Locale.ROOT)) {
                                                  case "scored" -> "Graded";
                                                  case "missing" -> "Missing";
                                                  case "late" -> "Late";
                                                  case "excused" -> "Excused";
                                                  case "incomplete" -> "Incomplete";
                                                  case "collected" -> "Turned in";
                                                  case "exempt" -> "Exempt";
                                                  default -> rawAssignStatus.isEmpty() ? "—" : Character.toUpperCase(rawAssignStatus.charAt(0)) + rawAssignStatus.substring(1).replace('_', ' ');
                                              };}
                                            @if ("missing".equalsIgnoreCase(rawAssignStatus))
                                                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "warning")Missing</span>
                                            @elseif ("scored".equalsIgnoreCase(rawAssignStatus) || "collected".equalsIgnoreCase(rawAssignStatus))
                                                <span class="b3c-chip b3c-chip--ok">${assignStatusLabel}</span>
                                            @elseif ("late".equalsIgnoreCase(rawAssignStatus) || "incomplete".equalsIgnoreCase(rawAssignStatus))
                                                <span class="b3c-chip b3c-chip--warn">${assignStatusLabel}</span>
                                            @else
                                                <span class="b3c-chip">${assignStatusLabel}</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                    <div class="pt-actions">
                        <a class="app-button app-button--standard" href="/portal/students/${view.studentId()}/academics">@template.layout.icon(name = "grading")View all assignments &amp; What-If calculator</a>
                    </div>
                </section>
            @endif
        @else
            <section class="b3c-box">
                <p class="b3c-note">Grade visibility is not enabled on this portal link.</p>
            </section>
        @endif

        @if (dismissalSummary != null)
            <section class="b3c-box" aria-labelledby="pt-dismissal-strip-title">
                <div class="pt-strip-bar">
                    <div class="pt-strip-bar__info">
                        @template.layout.icon(name = "route")
                        <div>
                            <h2 class="b3c-box__title" id="pt-dismissal-strip-title">Going home today: ${dismissalSummary.todayPlan().resolvedModeLabel()}</h2>
                            <p class="b3c-quiet">
                                @if (dismissalSummary.todayPlan().isBusRider() && dismissalSummary.todayPlan().routeCode() != null)
                                    Bus ${dismissalSummary.todayPlan().busNumber() != null ? dismissalSummary.todayPlan().busNumber() : dismissalSummary.todayPlan().routeCode()} ·
                                @endif
                                @if (dismissalSummary.canSubmitChange())
                                    Changes open until <span class="b3c-num">${dismissalSummary.cutoff().cutoffTimeLabel()}</span>
                                @else
                                    Changes closed for today
                                @endif
                            </p>
                        </div>
                    </div>
                    <a class="app-button app-button--standard" href="/portal/students/${view.studentId()}/dismissal">Change today's plan</a>
                </div>
            </section>
        @endif

        @if (portalLockerParkingSummary != null && portalLockerParkingSummary.hasContent())
            !{var stripLocker = portalLockerParkingSummary.locker();
              var stripPermit = portalLockerParkingSummary.parkingPermit();}
            <section class="b3c-box" aria-labelledby="pt-locker-parking-strip-title">
                <div class="pt-strip-bar">
                    <div class="pt-strip-bar__info">
                        @template.layout.icon(name = "lock")
                        <div>
                            <h2 class="b3c-box__title" id="pt-locker-parking-strip-title">Locker &amp; Parking</h2>
                            <p class="b3c-quiet">
                                @if (stripLocker != null)
                                    Locker <strong class="b3c-num">${stripLocker.lockerNumber()}</strong> (${stripLocker.building()}${stripLocker.hallway() != null && !stripLocker.hallway().isBlank() ? " · " + stripLocker.hallway() : ""}) · Combo <strong class="b3c-num" data-pii-blur>${stripLocker.currentCombination() != null && !stripLocker.currentCombination().isBlank() ? stripLocker.currentCombination() : "Not set"}</strong>
                                @endif
                                @if (stripLocker != null && stripPermit != null)
                                    ·
                                @endif
                                @if (stripPermit != null)
                                    Permit <strong class="b3c-num">${stripPermit.permitNumber()}</strong> (${stripPermit.lotName()}) · Plate <strong class="b3c-num" data-pii-blur>${stripPermit.licensePlate()}</strong>
                                @endif
                            </p>
                        </div>
                    </div>
                    <a class="app-button app-button--standard" href="/portal/students/${view.studentId()}/household#portal-locker-parking-title">View details</a>
                </div>
            </section>
        @endif

        @if (hasSped && !spedAlreadyInActions)
            <section class="b3c-box" aria-labelledby="pt-sped-strip-title">
                <div class="pt-strip-bar">
                    <div class="pt-strip-bar__info">
                        @template.layout.icon(name = "accessibility_new")
                        <div>
                            <h2 class="b3c-box__title" id="pt-sped-strip-title">Special programs &amp; support plan</h2>
                            <p class="b3c-quiet">View active plans, notices, meetings, and consent records.</p>
                        </div>
                    </div>
                    <a class="app-button app-button--standard" href="/portal/students/${view.studentId()}/special-programs">Open special programs</a>
                </div>
            </section>
        @endif
    `
)
