@import org.hydrogen.domain.home.HomeLiveTileModels.LiveTileBoard
@import org.hydrogen.domain.home.HomeLiveTileModels.StatusTone
@import org.hydrogen.domain.home.TodoSeverity
@import org.hydrogen.web.home.HomeLabels
@import org.hydrogen.web.home.HomePage
@param HomePage page
@param LiveTileBoard liveTiles = null
@param boolean lmsTrackActive = false
@param String activeSchoolName = "My schools"
@param org.hydrogen.domain.federation.LmsFederationModels.LmsHomeSummary lmsHome = null
@param boolean canViewBriefing = false
!{var teacher = page.teacher();}
!{var staff = page.staff();}
!{var focus = teacher == null ? null : teacher.focus();}
!{boolean showBriefingCta = canViewBriefing || org.hydrogen.web.ui.shell.UiShellContext.navigation().allModules().stream().anyMatch(m -> "morning_briefing".equals(m.id()));}
!{String shellSchoolName = activeSchoolName != null && !activeSchoolName.isBlank() ? activeSchoolName : "My schools";}
<%-- Optional add-on live tiles follow their module: a tile for Cafeteria, Special Ed or Transportation is dropped
     (and its catalog entry hidden) while that module is not active. Core SIS tiles are never filtered. --%>
!{java.util.function.Predicate<String> tileKindActive = kind -> switch (kind) {
    case "cafeteria_today" -> org.hydrogen.web.ui.shell.UiShellContext.isModuleActive("cafeteria");
    case "sped_compliance" -> org.hydrogen.web.ui.shell.UiShellContext.isModuleActive("special_ed");
    case "dismissal_today" -> org.hydrogen.web.ui.shell.UiShellContext.isModuleActive("transportation");
    case "coverage_today" -> org.hydrogen.web.ui.shell.UiShellContext.isModuleActive("substitute");
    case "comms_health" -> org.hydrogen.web.ui.shell.UiShellContext.isModuleActive("outreach");
    case "system_status" -> org.hydrogen.web.ui.shell.UiShellContext.isModuleActive("integrations");
    case "saved_report" -> org.hydrogen.web.ui.shell.UiShellContext.isModuleActive("data_workspace");
    default -> true;
};}
!{LiveTileBoard homeTiles = liveTiles == null ? null : new LiveTileBoard(
    liveTiles.tiles().stream().filter(t -> tileKindActive.test(t.tileKind())).toList(),
    liveTiles.catalog().stream().filter(c -> tileKindActive.test(c.tileKind())).toList(),
    liveTiles.customized(),
    liveTiles.canCreateAiReport());}
<%-- Unified Home: when the active school track has LMS federation on (lmsTrackActive), Learning joins this page as
     three more hero actions, one more row of live tiles and up to four To do rows. Every Learning link goes through
     /federation/lms-launch with data-no-boost, so the sign-on hand-off is a full page load. lmsLive is false when
     the LMS did not answer: the tiles then show their plain "open" wording and Learning adds no To do rows. With
     lmsTrackActive false none of it is printed. --%>
!{boolean lmsLive = lmsTrackActive && lmsHome != null && lmsHome.reachable();}
!{int lmsHelp = lmsLive ? lmsHome.openHelpRequestsCount() : 0;}
!{int lmsGrading = lmsLive ? lmsHome.pendingGradingCount() : 0;}
!{int lmsAlerts = lmsLive ? lmsHome.openAlertsCount() : 0;}
!{int lmsTwoWay = lmsLive ? lmsHome.missingTwoWayCount() : 0;}
!{int lmsOnline = lmsLive ? lmsHome.activeStudentsOnline() : 0;}
!{int lmsOnSite = lmsLive ? lmsHome.onSiteTodayCount() : 0;}
!{int lmsStudents = lmsLive ? lmsHome.totalStudentsCount() : 0;}
!{int lmsCourses = lmsLive ? lmsHome.activeCoursesCount() : 0;}
!{int lmsEnrollments = lmsLive ? lmsHome.activeEnrollmentsCount() : 0;}
!{int lmsPinOnly = lmsLive ? lmsHome.pinOnlyStudentsCount() : 0;}
!{int lmsAttention = lmsHelp + lmsAlerts;}
!{int lmsTodoCount = (lmsHelp > 0 ? 1 : 0) + (lmsGrading > 0 ? 1 : 0) + (lmsAlerts > 0 ? 1 : 0) + (lmsTwoWay > 0 ? 1 : 0);}
!{long todoOpenCount = page.todos().openCount() + lmsTodoCount;}
!{String lmsCritical = TodoSeverity.CRITICAL.label();}
!{String lmsWarning = TodoSeverity.WARNING.label();}
!{StatusTone lmsGradingTone = !lmsLive ? StatusTone.NEUTRAL : (lmsGrading >= 10 ? StatusTone.ALERT : (lmsGrading > 0 ? StatusTone.WARN : StatusTone.OK));}
!{StatusTone lmsTriageTone = !lmsLive ? StatusTone.NEUTRAL : (lmsHelp > 0 ? StatusTone.ALERT : (lmsAlerts > 0 ? StatusTone.WARN : StatusTone.OK));}
!{StatusTone lmsLiveTone = lmsLive && (lmsOnline > 0 || lmsOnSite > 0) ? StatusTone.OK : StatusTone.NEUTRAL;}
!{StatusTone lmsCoursesTone = StatusTone.NEUTRAL;}
<%-- Smart Home on the design system's Home rules (ui/sis.css): the one filled card + live tiles beside the
     burnt-orange To do panel. Teachers get the Happening now card (the class, its room and roster, and the
     take-attendance button), staff get the Today card (a sentence, four linked figures, two actions). The page prints
     counts and class names only, never a student's name: Home can be on a classroom screen. --%>
@template.layout.b3c_shell(
    pageTitle = "Home",
    districtName = page.districtName(),
    schoolName = shellSchoolName,
    privacyBlurred = page.privacyBlurred(),
    currentPath = page.showDismissed() ? "/home?showDismissed=true" : "/home",
    activeModule = "Home",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${todoOpenCount}</b> to do</span>`,
    extraCss = "/css/students.css,/css/home_tiles.css",
    main = @`
        <div class="sis-home ht-home">
        <h1 class="b3c-sr-only">Home</h1>
        @if(!page.notice().isEmpty())
            <p class="sx-notice" role="status">${page.notice()}</p>
        @endif
        @if(page.isEmpty())
            <section class="b3c-box b3c-box--flush" aria-label="Getting started">
                <div class="b3c-box__head"><h2 class="b3c-box__title">Getting started</h2></div>
                <p class="b3c-box__empty">You're all set here once a school role is added to your account. Your classes and to-dos will show up right here.</p>
            </section>
        @endif

        <div class="sis-home-grid ht-home-grid ${teacher != null ? "sis-home-grid--teacher" : "sis-home-grid--staff"}">
            <div class="ht-home-primary">
            @if(teacher != null)
                @if(focus != null)
                    <section class="sis-hero sis-hero--now sis-hero--accent" aria-label="Right now">
                        <p class="sis-hero__kicker">${focus.state().name().equals("NOW") ? "Happening now" : "Up next"}@if(focus.periodName() != null) · ${focus.periodName()}@elseif(focus.periodCode() != null) · ${focus.periodCode()}@endif</p>
                        <h2 class="sis-hero__title">${focus.courseTitle()}</h2>
                        <p class="sis-hero__meta">@if(focus.room() != null)Room ${focus.room()} · @endif<span class="b3c-num">${HomeLabels.times(focus)}</span> · <span class="b3c-num">${focus.rosterCount()}</span> ${focus.rosterCount() == 1 ? "student" : "students"}</p>
                        @if(focus.takesAttendance())
                            <p class="sis-hero__status">${focus.attendanceSubmitted() ? "Attendance submitted" : "Attendance not taken"}</p>
                        @endif
                        <div class="sis-hero__actions">
                            @if(focus.attendanceHref() != null)
                                <a class="sis-hero-btn sis-hero-btn--primary" href="${focus.attendanceHref()}">${focus.attendanceSubmitted() ? "Review attendance" : "Take attendance"}</a>
                            @endif
                            <a class="sis-hero-btn sis-hero-btn--ghost" href="/attendance/sections/${focus.sectionId()}/seating">Seating</a>
                            <a class="sis-hero-btn sis-hero-btn--ghost" href="/gradebook/sections/${focus.sectionId()}">Gradebook</a>
                            @if(lmsTrackActive)
                                <a class="sis-hero-btn sis-hero-btn--ghost" href="/federation/lms-launch?next=/lms/live" data-no-boost="true">Live Classroom</a>
                                <a class="sis-hero-btn sis-hero-btn--ghost" href="/federation/lms-launch?next=/lms/grading" data-no-boost="true">Grading Studio</a>
                                <a class="sis-hero-btn sis-hero-btn--ghost" href="/federation/lms-launch?next=/lms/students/action-center" data-no-boost="true">Student Action Center</a>
                            @endif
                        </div>
                    </section>
                @else
                    <section class="sis-hero sis-hero--calm" aria-label="Right now">
                        <p class="sis-hero__kicker">${HomeLabels.dayState(teacher.state())}</p>
                        <h2 class="sis-hero__title">@if(teacher.isEmpty())No classes today@else Nothing more to take today@endif</h2>
                    </section>
                @endif
            @elseif(staff != null)
                <section id="staff-today" class="sis-hero sis-hero--today sis-hero--accent" aria-label="Today summary">
                    <p class="sis-hero__kicker">Today at school</p>
                    <h2 class="sis-hero__title">@if(staff.classesExpected() == 0)No classes are meeting today@elseif(staff.unsubmittedTotal() == 0)Every class has submitted attendance@elseif(staff.unsubmittedTotal() == 1)1 class still owes attendance@else${staff.unsubmittedTotal()} classes still owe attendance@endif</h2>
                    <div class="sis-today-stats">
                        @if(page.canViewStudents())
                            <a class="sis-today-stat sis-today-stat--link" href="/students"><strong class="sis-today-stat__value b3c-num">${staff.activeStudents()}</strong><span class="sis-today-stat__label">Enrolled students</span></a>
                        @else
                            <div class="sis-today-stat"><strong class="sis-today-stat__value b3c-num">${staff.activeStudents()}</strong><span class="sis-today-stat__label">Enrolled students</span></div>
                        @endif
                        <a class="sis-today-stat sis-today-stat--link" href="/attendance/clerk"><strong class="sis-today-stat__value b3c-num">${staff.classesSubmitted()} of ${staff.classesExpected()}</strong><span class="sis-today-stat__label">Classes submitted</span><span class="sis-today-stat__detail b3c-num">${HomeLabels.percent(staff.submissionPercent())}</span></a>
                        <a class="sis-today-stat sis-today-stat--link" href="/attendance/excuses"><strong class="sis-today-stat__value b3c-num">${staff.pendingExcuses()}</strong><span class="sis-today-stat__label">Excuses to review</span></a>
                        <a class="sis-today-stat sis-today-stat--link" href="/attendance/clerk"><strong class="sis-today-stat__value b3c-num">${staff.unexcusedToday()}</strong><span class="sis-today-stat__label">Absent, no excuse</span></a>
                    </div>
                    <div class="sis-hero__actions">
                        <a class="sis-hero-btn sis-hero-btn--primary" href="/attendance/clerk">Open the attendance desk</a>
                        @if(showBriefingCta)<a class="sis-hero-btn sis-hero-btn--ghost" href="/home/briefing">Morning Briefing</a>@endif
                        @if(staff.pendingExcuses() > 0)<a class="sis-hero-btn sis-hero-btn--ghost" href="/attendance/excuses">Review excuses</a>@endif
                        @if(lmsTrackActive)
                            <a class="sis-hero-btn sis-hero-btn--ghost" href="/federation/lms-launch?next=/lms/live" data-no-boost="true">Live Classroom</a>
                            <a class="sis-hero-btn sis-hero-btn--ghost" href="/federation/lms-launch?next=/lms/grading" data-no-boost="true">Grading Studio</a>
                            <a class="sis-hero-btn sis-hero-btn--ghost" href="/federation/lms-launch?next=/lms/students/action-center" data-no-boost="true">Student Action Center</a>
                        @endif
                    </div>
                </section>
            @else
                <section class="sis-hero sis-hero--calm" aria-label="Today">
                    <p class="sis-hero__kicker">Today</p>
                    <h2 class="sis-hero__title">Welcome</h2>
                </section>
            @endif
            @if(lmsTrackActive)
                <section id="home-lms-tiles" class="ht-section" aria-labelledby="ht-lms-title">
                    <div class="ht-head">
                        <div class="ht-head__title-group">
                            <h2 id="ht-lms-title" class="ht-heading">
                                <span class="icon ht-heading__icon" data-icon="menu_book" aria-hidden="true"></span>
                                <span>Learning &amp; Coursework</span>
                            </h2>
                            <span class="ht-head__count b3c-num">4 tiles</span>
                        </div>
                        <div class="ht-head__actions">
                            <a class="ht-head__link" href="/federation/lms-launch?next=/lms/" data-no-boost="true">
                                <span>Open Full Learning Workspace</span>
                                <span class="icon" data-icon="arrow_forward" aria-hidden="true"></span>
                            </a>
                        </div>
                    </div>
                    @if(!lmsLive)
                        <p class="ht-section__note" role="status">Live Learning counts are not available right now. Each tile still opens its workspace.</p>
                    @endif
                    <div class="ht-grid ht-grid--pair">
                        <article class="ht-tile ht-tile--tone-${lmsGradingTone.cssKey()}" data-lms-tile="grading">
                            <div class="ht-tile__top">
                                <span class="ht-tile__kicker">
                                    <span class="icon ht-tile__icon" data-icon="grading" aria-hidden="true"></span>
                                    <span>Learning</span>
                                </span>
                                <span class="ht-tile__badge ht-tile__badge--${lmsGradingTone.cssKey()}">${lmsGradingTone.label()}</span>
                            </div>
                            <a class="ht-tile__body" href="/federation/lms-launch?next=/lms/grading" data-no-boost="true">
                                <h3 class="ht-tile__title">Grading Queue</h3>
                                @if(lmsLive)
                                    <p class="ht-tile__value b3c-num">${lmsGrading} pending</p>
                                    <p class="ht-tile__detail">${lmsGrading == 0 ? "All caught up right now" : "Submitted work waiting for review"}</p>
                                @else
                                    <p class="ht-tile__value">Open queue</p>
                                    <p class="ht-tile__detail">Review submitted quizzes and rubric work</p>
                                @endif
                            </a>
                            <div class="ht-tile__foot">
                                <a class="ht-tile__open" href="/federation/lms-launch?next=/lms/grading" data-no-boost="true" aria-label="Open Grading Queue">
                                    <span>Open</span>
                                    <span class="icon" data-icon="chevron_right" aria-hidden="true"></span>
                                </a>
                            </div>
                        </article>

                        <article class="ht-tile ht-tile--tone-${lmsTriageTone.cssKey()}" data-lms-tile="triage">
                            <div class="ht-tile__top">
                                <span class="ht-tile__kicker">
                                    <span class="icon ht-tile__icon" data-icon="warning" aria-hidden="true"></span>
                                    <span>Learning</span>
                                </span>
                                <span class="ht-tile__badge ht-tile__badge--${lmsTriageTone.cssKey()}">${lmsTriageTone.label()}</span>
                            </div>
                            <a class="ht-tile__body" href="/federation/lms-launch?next=/lms/alerts/triage" data-no-boost="true">
                                <h3 class="ht-tile__title">Focus Triage &amp; Help</h3>
                                @if(lmsLive)
                                    <p class="ht-tile__value b3c-num">${lmsAttention} open</p>
                                    <p class="ht-tile__detail b3c-num">${lmsHelp} help · ${lmsAlerts} ${lmsAlerts == 1 ? "alert" : "alerts"} · ${lmsTwoWay} missing 2-way</p>
                                @else
                                    <p class="ht-tile__value">Open triage</p>
                                    <p class="ht-tile__detail">Monitor student help requests and alerts</p>
                                @endif
                            </a>
                            <div class="ht-tile__foot">
                                <a class="ht-tile__open" href="/federation/lms-launch?next=/lms/alerts/triage" data-no-boost="true" aria-label="Open Focus Triage and Help">
                                    <span>Open</span>
                                    <span class="icon" data-icon="chevron_right" aria-hidden="true"></span>
                                </a>
                            </div>
                        </article>

                        <article class="ht-tile ht-tile--tone-${lmsLiveTone.cssKey()}" data-lms-tile="live">
                            <div class="ht-tile__top">
                                <span class="ht-tile__kicker">
                                    <span class="icon ht-tile__icon" data-icon="school" aria-hidden="true"></span>
                                    <span>Learning</span>
                                </span>
                                <span class="ht-tile__badge ht-tile__badge--${lmsLiveTone.cssKey()}">${lmsLiveTone.label()}</span>
                            </div>
                            <a class="ht-tile__body" href="/federation/lms-launch?next=/lms/live" data-no-boost="true">
                                <h3 class="ht-tile__title">Live Classroom &amp; On-Site</h3>
                                @if(lmsLive)
                                    <p class="ht-tile__value b3c-num">${lmsOnline} online</p>
                                    <p class="ht-tile__detail b3c-num">${lmsOnSite} checked in on-site today · ${lmsStudents} active ${lmsStudents == 1 ? "student" : "students"}</p>
                                @else
                                    <p class="ht-tile__value">Open live grid</p>
                                    <p class="ht-tile__detail">Watch active learners and on-site check-ins</p>
                                @endif
                            </a>
                            <div class="ht-tile__foot">
                                <a class="ht-tile__open" href="/federation/lms-launch?next=/lms/live" data-no-boost="true" aria-label="Open Live Classroom and On-Site">
                                    <span>Open</span>
                                    <span class="icon" data-icon="chevron_right" aria-hidden="true"></span>
                                </a>
                            </div>
                        </article>

                        <article class="ht-tile ht-tile--tone-${lmsCoursesTone.cssKey()}" data-lms-tile="courses">
                            <div class="ht-tile__top">
                                <span class="ht-tile__kicker">
                                    <span class="icon ht-tile__icon" data-icon="menu_book" aria-hidden="true"></span>
                                    <span>Learning</span>
                                </span>
                                <span class="ht-tile__badge ht-tile__badge--${lmsCoursesTone.cssKey()}">${lmsCoursesTone.label()}</span>
                            </div>
                            <a class="ht-tile__body" href="/federation/lms-launch?next=/lms/students/action-center" data-no-boost="true">
                                <h3 class="ht-tile__title">Courses &amp; Action Center</h3>
                                @if(lmsLive)
                                    <p class="ht-tile__value b3c-num">${lmsCourses} ${lmsCourses == 1 ? "course" : "courses"}</p>
                                    <p class="ht-tile__detail b3c-num">${lmsEnrollments} active ${lmsEnrollments == 1 ? "enrollment" : "enrollments"} · ${lmsPinOnly} PIN-only ${lmsPinOnly == 1 ? "student" : "students"}</p>
                                @else
                                    <p class="ht-tile__value">Action Center</p>
                                    <p class="ht-tile__detail">Run plain-English bulk actions, PINs &amp; enrollments</p>
                                @endif
                            </a>
                            <div class="ht-tile__foot">
                                <a class="ht-tile__open" href="/federation/lms-launch?next=/lms/students/action-center" data-no-boost="true" aria-label="Open Courses and Action Center">
                                    <span>Open</span>
                                    <span class="icon" data-icon="chevron_right" aria-hidden="true"></span>
                                </a>
                                <a class="ht-tile__aux" href="/federation/lms-launch?next=/lms/authoring/courses" data-no-boost="true">
                                    <span class="icon" data-icon="edit_note" aria-hidden="true"></span>
                                    <span>Course Authoring</span>
                                </a>
                            </div>
                        </article>
                    </div>
                </section>
            @endif
            @if(homeTiles != null)
                @template.home.live_tiles(board = homeTiles)
            @endif
            </div>

            <section id="todos" class="sis-todo-panel ht-todo-panel" aria-labelledby="todos-title">
                <div class="sis-todo-panel__head">
                    <h2 class="sis-todo-panel__heading" id="todos-title">To do</h2>
                    <div class="sis-todo-panel__meta"><span class="sis-todo-panel__count b3c-num">${todoOpenCount} open</span>@if(page.todos().dismissedCount() > 0 && !page.showDismissed())<a class="sis-todo-panel__toggle b3c-num" href="/home?showDismissed=true">Show ${page.todos().dismissedCount()} hidden</a>@endif@if(page.showDismissed())<a class="sis-todo-panel__toggle" href="/home">Hide dismissed</a>@endif</div>
                </div>
                <div class="sis-todo-panel__body">
                    @if(!page.hasTodos() && lmsTodoCount == 0)
                        <p class="sis-todo-empty">Nothing needs your attention right now.</p>
                    @else
                        <ul class="sis-todo-list">
                            @if(lmsHelp > 0)
                                <li class="sis-todo-row sis-todo-row--learning" data-count="${lmsHelp}">
                                    <div class="sis-todo-row__main">
                                        <span class="sis-todo-marker sis-todo-marker--due b3c-num" role="img" aria-label="${lmsCritical}: ${lmsHelp}">${lmsHelp}</span>
                                        <div class="sis-todo-row__text">
                                            <strong class="sis-todo-row__title">Student help requests waiting</strong>
                                            <span class="sis-todo-row__subtitle"><span class="sis-todo-row__severity">${lmsCritical}</span> · ${shellSchoolName} · Learning workspace</span>
                                        </div>
                                        <a class="sis-todo-go sis-todo-go--solid" href="/federation/lms-launch?next=/lms/alerts/triage" data-no-boost="true" aria-label="Open student help requests">Open</a>
                                    </div>
                                </li>
                            @endif
                            @if(lmsGrading > 0)
                                <li class="sis-todo-row sis-todo-row--learning" data-count="${lmsGrading}">
                                    <div class="sis-todo-row__main">
                                        <span class="sis-todo-marker sis-todo-marker--due b3c-num" role="img" aria-label="${lmsWarning}: ${lmsGrading}">${lmsGrading}</span>
                                        <div class="sis-todo-row__text">
                                            <strong class="sis-todo-row__title">Submissions waiting to be graded</strong>
                                            <span class="sis-todo-row__subtitle"><span class="sis-todo-row__severity">${lmsWarning}</span> · ${shellSchoolName} · Grading studio</span>
                                        </div>
                                        <a class="sis-todo-go ${lmsHelp == 0 ? "sis-todo-go--solid" : "sis-todo-go--outlined"}" href="/federation/lms-launch?next=/lms/grading" data-no-boost="true" aria-label="Open submissions waiting to be graded">Open</a>
                                    </div>
                                </li>
                            @endif
                            @if(lmsAlerts > 0)
                                <li class="sis-todo-row sis-todo-row--learning" data-count="${lmsAlerts}">
                                    <div class="sis-todo-row__main">
                                        <span class="sis-todo-marker sis-todo-marker--due b3c-num" role="img" aria-label="${lmsWarning}: ${lmsAlerts}">${lmsAlerts}</span>
                                        <div class="sis-todo-row__text">
                                            <strong class="sis-todo-row__title">Learning focus alerts open</strong>
                                            <span class="sis-todo-row__subtitle"><span class="sis-todo-row__severity">${lmsWarning}</span> · ${shellSchoolName} · Focus triage</span>
                                        </div>
                                        <a class="sis-todo-go ${lmsHelp == 0 && lmsGrading == 0 ? "sis-todo-go--solid" : "sis-todo-go--outlined"}" href="/federation/lms-launch?next=/lms/alerts/triage" data-no-boost="true" aria-label="Open learning focus alerts">Open</a>
                                    </div>
                                </li>
                            @endif
                            @if(lmsTwoWay > 0)
                                <li class="sis-todo-row sis-todo-row--learning" data-count="${lmsTwoWay}">
                                    <div class="sis-todo-row__main">
                                        <span class="sis-todo-marker sis-todo-marker--due b3c-num" role="img" aria-label="${lmsWarning}: ${lmsTwoWay}">${lmsTwoWay}</span>
                                        <div class="sis-todo-row__text">
                                            <strong class="sis-todo-row__title">Students missing weekly two-way interaction</strong>
                                            <span class="sis-todo-row__subtitle"><span class="sis-todo-row__severity">${lmsWarning}</span> · ${shellSchoolName} · Virtual compliance</span>
                                        </div>
                                        <a class="sis-todo-go ${lmsHelp == 0 && lmsGrading == 0 && lmsAlerts == 0 ? "sis-todo-go--solid" : "sis-todo-go--outlined"}" href="/federation/lms-launch?next=/lms/reports/two-way" data-no-boost="true" aria-label="Open students missing weekly two-way interaction">Open</a>
                                    </div>
                                </li>
                            @endif
                            @for (var item : page.todos().items())
                                <li class="sis-todo-row${item.dismissed() ? " sis-todo-row--hidden" : ""}" data-count="${item.count()}">
                                    <div class="sis-todo-row__main">
                                        <span class="sis-todo-marker sis-todo-marker--due b3c-num" role="img" aria-label="${item.severity().label()}: ${item.count()}">${item.count()}</span>
                                        <div class="sis-todo-row__text">
                                            <strong class="sis-todo-row__title">${item.title()}</strong>
                                            <span class="sis-todo-row__subtitle"><span class="sis-todo-row__severity">${item.severity().label()}</span> · ${item.schoolName()}@if(!item.description().isEmpty()) · ${item.description()}@endif@if(item.dismissed()) · <strong>@if(item.snoozedUntil() != null)Snoozed until ${HomeLabels.snoozedUntil(item.snoozedUntil(), page.timeZone())}@else Hidden@endif</strong>@endif</span>
                                        </div>
                                        @if(!item.dismissed() && item.href() != null)
                                            <a class="sis-todo-go ${lmsTodoCount == 0 && item == page.todos().items().get(0) ? "sis-todo-go--solid" : "sis-todo-go--outlined"}" href="${item.href()}">Open</a>
                                        @endif
                                    </div>
                                    <div class="sis-todo-row__foot">
                                        @if(item.dismissed())
                                            <form class="sx-inline" method="post" action="/home/todos/${item.key()}/restore">
                                                @template.layout.csrf()
                                                <button type="submit" class="sis-todo-control">Restore</button>
                                            </form>
                                        @else
                                            @if(item.canSnooze())
                                                <form class="sx-inline" method="post" action="/home/todos/${item.key()}/dismiss">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="snooze" value="true">
                                                    <button type="submit" class="sis-todo-control">Snooze 24 hours</button>
                                                </form>
                                            @endif
                                            <form class="sx-inline" method="post" action="/home/todos/${item.key()}/dismiss">
                                                @template.layout.csrf()
                                                <input type="hidden" name="snooze" value="false">
                                                <button type="submit" class="sis-todo-control">Dismiss</button>
                                            </form>
                                        @endif
                                    </div>
                                </li>
                            @endfor
                        </ul>
                    @endif
                    @if(!page.todos().skippedRules().isEmpty())
                        !{int skippedCount = page.todos().skippedRules().size();}
                        <p class="sx-warn" role="status">${skippedCount} installed ${skippedCount == 1 ? "check" : "checks"} could not run and ${skippedCount == 1 ? "was" : "were"} skipped.</p>
                    @endif
                </div>
            </section>
        </div>

        @if(teacher != null && staff != null)
            <section id="staff-today" class="sis-hero sis-hero--calm" aria-label="Today summary">
                <p class="sis-hero__kicker">Today at school</p>
                <h2 class="sis-hero__title">@if(staff.unsubmittedTotal() == 0)Every class has submitted attendance@elseif(staff.unsubmittedTotal() == 1)1 class still owes attendance@else${staff.unsubmittedTotal()} classes still owe attendance@endif</h2>
                <div class="sis-hero__actions">
                    <a class="sis-hero-btn sis-hero-btn--calm-primary" href="/attendance/clerk">Open the attendance desk</a>
                    @if(showBriefingCta)<a class="sis-hero-btn sis-hero-btn--calm-ghost" href="/home/briefing">Morning Briefing</a>@endif
                </div>
            </section>
        @endif

        @if(teacher != null)
            <section id="teacher-now" class="b3c-box b3c-box--flush" aria-labelledby="teacher-now-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="teacher-now-title">My classes today</h2><span class="b3c-box__meta">${HomeLabels.dayState(teacher.state())}</span></div>
                @if(teacher.isEmpty())
                    <p class="b3c-box__empty">You have no classes today.</p>
                @else
                    <div class="b3c-box__scroll">
                    <table class="b3c-table-wide" data-no-row-select>
                        <caption class="b3c-sr-only">My classes today</caption>
                        <thead>
                            <tr><th scope="col">Class</th><th scope="col">Period</th><th scope="col">Time</th><th scope="col">Status</th><th scope="col" class="b3c-table-wide__num">Students</th><th scope="col">Attendance</th><th scope="col"><span class="b3c-sr-only">Action</span></th></tr>
                        </thead>
                        <tbody>
                            @for (var slot : teacher.slots())
                                <tr aria-current="${slot.state().name().equals("NOW") ? "true" : "false"}">
                                    <th scope="row">${slot.courseTitle()} <span class="b3c-num">${slot.sectionNumber()}</span>@if(slot.room() != null) <span class="b3c-quiet">· Room ${slot.room()}</span>@endif</th>
                                    <td>@if(slot.periodCode() != null)${slot.periodCode()}@else All day@endif</td>
                                    <td class="b3c-num">${HomeLabels.times(slot)}</td>
                                    <td><strong>${HomeLabels.slotState(slot.state())}</strong></td>
                                    <td class="b3c-table-wide__num b3c-num">${slot.rosterCount()}</td>
                                    <td>${HomeLabels.attendance(slot)}</td>
                                    <td class="b3c-table-wide__actions ht-slot-actions">
                                        @if(slot.attendanceHref() != null)<a class="ht-slot-action ht-slot-action--primary" href="${slot.attendanceHref()}">@if(slot.attendanceSubmitted())Review attendance@else Take attendance@endif</a>@endif
                                        <a class="ht-slot-action" href="/attendance/sections/${slot.sectionId()}/seating">Seating</a>
                                        <a class="ht-slot-action" href="/gradebook/sections/${slot.sectionId()}">Gradebook</a>
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                    </div>
                @endif
            </section>
        @endif

        @if(staff != null && staff.unsubmittedTotal() > 0)
            <section class="b3c-box b3c-box--flush" aria-labelledby="unsubmitted-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="unsubmitted-title">Classes that have not submitted attendance</h2><span class="b3c-box__meta b3c-num">${staff.classesSubmitted()} of ${staff.classesExpected()} classes have submitted</span></div>
                <div class="b3c-box__scroll">
                <table class="b3c-table-wide" data-no-row-select>
                    <caption class="b3c-sr-only">Classes that have not submitted attendance</caption>
                    <thead>
                        <tr><th scope="col">Class</th><th scope="col">Period</th><th scope="col">Teacher</th><th scope="col"><span class="b3c-sr-only">Action</span></th></tr>
                    </thead>
                    <tbody>
                        @for (var roster : staff.unsubmitted())
                            <tr>
                                <th scope="row">${roster.courseTitle()} <span class="b3c-num">${roster.sectionNumber()}</span></th>
                                <td>@if(roster.periodCode() != null)${roster.periodCode()}@else All day@endif</td>
                                <td>${roster.teachers()}</td>
                                <td class="b3c-table-wide__actions">@if(roster.href() != null)<a href="${roster.href()}">Open roll</a>@endif</td>
                            </tr>
                        @endfor
                    </tbody>
                </table>
                </div>
            </section>
        @endif
        </div>
    `
)
