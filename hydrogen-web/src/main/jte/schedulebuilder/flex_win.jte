@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.schedulebuilder.FlexWinModels.FlexWinBlock
@import org.hydrogen.domain.schedulebuilder.FlexWinModels.FlexWinOffering
@import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.PeriodOption
@import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.StudentOption
@import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.TeacherOption
@import org.hydrogen.web.schedulebuilder.MasterGridAndFlexWinController.FlexWinMetrics
@import org.hydrogen.web.security.TemplateSecurity
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> accessibleSchools
@param Long selectedSchoolId = null
@param long activeSchoolId
@param List<FlexWinBlock> blocks
@param List<FlexWinOffering> offerings
@param List<PeriodOption> periods
@param List<TeacherOption> hosts
@param List<StudentOption> students
@param FlexWinMetrics metrics
@param String fromDate = ""
@param String toDate = ""
@param String defaultFromDate
@param String defaultToDate
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Flex/WIN Periods",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Scheduling",
    stepper = @`<span class="fw-badge fw-badge--intervention">Flex / WIN</span>`,
    heading = "Flex/WIN Intervention & Enrichment Periods",
    headerActions = @`
        <a class="app-button app-button--standard" href="/scheduling/builder">Schedule builder</a>
        <a class="app-button app-button--standard" href="/scheduling">Live sections</a>
    `,
    pivots = @`
        @template.layout.pivot(label = "Flex/WIN", href = "/scheduling/flex-win", current = true)
        @template.layout.pivot(label = "Scenarios", href = "/scheduling/builder", current = false)
        @template.layout.pivot(label = "Course requests", href = "/scheduling/builder/requests", current = false)
        @template.layout.pivot(label = "Live sections", href = "/scheduling", current = false)
    `,
    extraCss = "/css/master_grid.css",
    main = @`
        <div class="mg-page" data-fw-catalog="true">
            @if(notice != null && !notice.isBlank())
                <div class="mg-banner mg-banner--ok" role="status">
                    <div class="mg-banner__body"><p class="mg-banner__title">${notice}</p></div>
                </div>
            @endif
            @if(error != null && !error.isBlank())
                <div class="mg-banner mg-banner--danger" role="alert">
                    <div class="mg-banner__body"><p class="mg-banner__title">${error}</p></div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Flex/WIN metrics">
                <div>
                    <dt>Active blocks</dt>
                    <dd class="b3c-num">${metrics.activeBlocks()}</dd>
                </div>
                <div class="mg-fig--ok">
                    <dt>Open sessions</dt>
                    <dd class="b3c-num">${metrics.openOfferings()} / ${metrics.totalOfferings()}</dd>
                </div>
                <div class="mg-fig--solver">
                    <dt>Enrolled seats</dt>
                    <dd class="b3c-num">${metrics.totalEnrolled()}</dd>
                </div>
                <div class="mg-fig--warn">
                    <dt>Counselor mandates</dt>
                    <dd class="b3c-num">${metrics.totalMandates()}</dd>
                </div>
            </dl>

            @if(accessibleSchools.size() > 1)
                <form method="get" action="/scheduling/flex-win" class="mg-toolbar">
                    <div class="mg-toolbar__group">
                        <div class="mg-field">
                            <label for="fw-filter-school">School</label>
                            <select id="fw-filter-school" name="schoolId">
                                <option value="">All accessible schools</option>
                                @for(var sc : accessibleSchools)
                                    <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.equals(sc.id())}">${sc.name()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="mg-field">
                            <label for="fw-filter-from">From date</label>
                            <input id="fw-filter-from" name="from" type="date" value="${fromDate}">
                        </div>
                        <div class="mg-field">
                            <label for="fw-filter-to">To date</label>
                            <input id="fw-filter-to" name="to" type="date" value="${toDate}">
                        </div>
                        <div class="mg-field mg-field--end">
                            <button type="submit" class="app-button app-button--standard">Filter</button>
                        </div>
                    </div>
                </form>
            @endif

            <div class="fw-grid-2">
                <section class="b3c-box" aria-labelledby="fw-create-block-head">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="fw-create-block-head">Create Flex/WIN block</h2>
                    </div>
                    <div class="b3c-box__body">
                        <form method="post" action="/scheduling/flex-win/blocks" class="mg-form-grid">
                            @template.layout.csrf()
                            <div class="mg-field">
                                <label for="fw-block-school">School</label>
                                <select id="fw-block-school" name="schoolId" required>
                                    @for(var sc : accessibleSchools)
                                        <option value="${sc.id()}" selected="${sc.id() == activeSchoolId}">${sc.name()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="mg-field">
                                <label for="fw-block-title">Block title</label>
                                <input id="fw-block-title" name="title" type="text" required maxlength="160" placeholder="Algebra I Targeted Support">
                            </div>
                            <div class="mg-field">
                                <label for="fw-block-category">Category</label>
                                <select id="fw-block-category" name="category" required>
                                    <option value="intervention">Intervention</option>
                                    <option value="remediation">Remediation</option>
                                    <option value="enrichment">Enrichment</option>
                                    <option value="advisory">Advisory</option>
                                </select>
                            </div>
                            <div class="mg-field">
                                <label for="fw-block-period">Bell period</label>
                                <select id="fw-block-period" name="bellPeriodId" required>
                                    @for(var p : periods)
                                        <option value="${p.id()}">${p.code()} · ${p.name()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="mg-field">
                                <label for="fw-block-day">Rotation day</label>
                                <select id="fw-block-day" name="rotationDayCode">
                                    <option value="">Daily</option>
                                    <option value="A">Day A</option>
                                    <option value="B">Day B</option>
                                </select>
                            </div>
                            <div class="mg-field">
                                <label for="fw-block-host">Host staff</label>
                                <select id="fw-block-host" name="hostUserId" required>
                                    @for(var h : hosts)
                                        <option value="${h.id()}">${h.displayName()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="mg-field">
                                <label for="fw-block-room">Room</label>
                                <input id="fw-block-room" name="room" type="text" maxlength="40" placeholder="Room 210">
                            </div>
                            <div class="mg-field">
                                <label for="fw-block-seats">Max seats</label>
                                <input id="fw-block-seats" name="maxSeats" type="number" min="1" max="250" value="24" required>
                            </div>
                            <div class="mg-field mg-field--end">
                                <label class="mg-checkbox">
                                    <input type="checkbox" name="mandatePriority" value="true">
                                    Mandate priority
                                </label>
                            </div>
                            <div class="mg-field mg-field--end">
                                <button type="submit" class="app-button app-button--main">Create block</button>
                            </div>
                        </form>
                    </div>
                </section>

                <section class="b3c-box" aria-labelledby="fw-gen-offerings-head">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="fw-gen-offerings-head">Generate dated Flex/WIN sessions</h2>
                    </div>
                    <div class="b3c-box__body">
                        <p class="b3c-note">Generates dated session offerings for active blocks matching the school rotation calendar (skips dates already scheduled).</p>
                        <form method="post" action="/scheduling/flex-win/offerings" class="mg-form-grid mg-form-grid--2">
                            @template.layout.csrf()
                            <div class="mg-field">
                                <label for="fw-gen-school">School</label>
                                <select id="fw-gen-school" name="schoolId" required>
                                    @for(var sc : accessibleSchools)
                                        <option value="${sc.id()}" selected="${sc.id() == activeSchoolId}">${sc.name()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="mg-field">
                                <label for="fw-gen-from">From date</label>
                                <input id="fw-gen-from" name="fromDate" type="date" value="${defaultFromDate}" required>
                            </div>
                            <div class="mg-field">
                                <label for="fw-gen-to">To date</label>
                                <input id="fw-gen-to" name="toDate" type="date" value="${defaultToDate}" required>
                            </div>
                            <div class="mg-field mg-field--end">
                                <button type="submit" class="app-button app-button--main">Generate sessions</button>
                            </div>
                        </form>
                    </div>
                </section>
            </div>

            <section class="fw-drawer" data-fw-signup-drawer="true" aria-labelledby="fw-drawer-heading" hidden>
                <div class="fw-drawer__head">
                    <h2 class="fw-drawer__title" id="fw-drawer-heading" data-fw-drawer-offering-label="true">Assign student to Flex/WIN session</h2>
                    <button type="button" class="mg-icon-btn" data-fw-drawer-close="true" aria-label="Close sign-up panel">
                        <span class="icon" data-icon="close" aria-hidden="true"></span>
                    </button>
                </div>
                <div class="fw-drawer__body">
                    <form method="post" action="/scheduling/flex-win" class="mg-form-grid" data-fw-signup-form="true">
                        @template.layout.csrf()
                        @if(selectedSchoolId != null)
                            <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                        @endif
                        <div class="mg-field">
                            <label for="fw-signup-student">Student</label>
                            <select id="fw-signup-student" name="studentId" data-pii-blur required>
                                @for(var st : students)
                                    <option value="${st.id()}">${st.displayName()} · Gr ${st.gradeLevel()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="mg-field">
                            <label for="fw-signup-source">Assignment priority</label>
                            <select id="fw-signup-source" name="assignmentSource" required>
                                <option value="student_choice">Student choice</option>
                                <option value="teacher_request">Teacher request</option>
                                <option value="counselor_mandate">Counselor mandate (highest)</option>
                            </select>
                        </div>
                        <div class="mg-field mg-field--end">
                            <button type="submit" class="app-button app-button--main">Assign seat</button>
                        </div>
                    </form>
                </div>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="fw-offerings-head">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="fw-offerings-head">Scheduled Flex/WIN sessions (<span class="b3c-num">${offerings.size()}</span>)</h2>
                    <span class="b3c-box__meta">Priority: Counselor mandate &gt; Teacher request &gt; Student choice</span>
                </div>
                @if(offerings.isEmpty())
                    <p class="b3c-box__empty">No Flex/WIN sessions scheduled yet. Create a block and generate sessions above.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Scheduled Flex/WIN dated offerings</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Date</th>
                                    <th scope="col">Period</th>
                                    <th scope="col">Session</th>
                                    <th scope="col">Host &amp; room</th>
                                    <th scope="col">Status</th>
                                    <th scope="col" class="b3c-table-wide__num">Seats</th>
                                    <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for(var off : offerings)
                                    !{
                                        String seatClass = off.isFull()
                                                ? "mg-seat-pill--full"
                                                : (off.enrolledCount() * 10 >= off.maxSeats() * 8
                                                        ? "mg-seat-pill--warn"
                                                        : "mg-seat-pill--ok");
                                    }
                                    <tr>
                                        <td class="b3c-num">${off.sessionDate().toString()}</td>
                                        <td class="b3c-num">${off.periodCode()} <span class="b3c-quiet">· ${off.dayDisplay()}</span></td>
                                        <td class="admin-list__name">
                                            ${off.blockTitle()}
                                            <span class="fw-badge fw-badge--${off.category()}">${off.category()}</span>
                                        </td>
                                        <td>${off.hostName()}<span class="b3c-quiet">${off.room() != null ? " · " + off.room() : ""}</span></td>
                                        <td><span class="fw-badge fw-badge--${off.status()}">${off.status()}</span></td>
                                        <td class="b3c-table-wide__num">
                                            <span class="mg-seat-pill ${seatClass}">${off.enrolledCount()} / ${off.maxSeats()}</span>
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            <button type="button"
                                                    class="app-button app-button--standard"
                                                    data-fw-open-signup="true"
                                                    data-signup-url="/scheduling/flex-win/offerings/${off.id()}/signup"
                                                    data-offering-label="${off.blockTitle()} (${off.sessionDate().toString()} · ${off.periodCode()})">
                                                Sign up / Mandate
                                            </button>
                                            <a class="app-button app-button--main"
                                               href="/scheduling/flex-win/offerings/${off.id()}/attendance">
                                                Roll-call (${off.presentCount()}P/${off.absentCount()}A/${off.tardyCount()}T)
                                            </a>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="fw-blocks-head">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="fw-blocks-head">Active Flex/WIN block catalog (<span class="b3c-num">${blocks.size()}</span>)</h2>
                </div>
                @if(blocks.isEmpty())
                    <p class="b3c-box__empty">No active Flex/WIN blocks yet.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Active Flex/WIN blocks</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Title</th>
                                    <th scope="col">Category</th>
                                    <th scope="col">Period / Day</th>
                                    <th scope="col">Host</th>
                                    <th scope="col">Room</th>
                                    <th scope="col" class="b3c-table-wide__num">Max seats</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for(var blk : blocks)
                                    <tr>
                                        <td class="admin-list__name">
                                            ${blk.title()}
                                            @if(blk.mandatePriority())
                                                <span class="fw-badge fw-badge--mandate">Mandate priority</span>
                                            @endif
                                        </td>
                                        <td><span class="fw-badge fw-badge--${blk.category()}">${blk.category()}</span></td>
                                        <td class="b3c-num">${blk.periodCode()} · ${blk.dayDisplay()}</td>
                                        <td>${blk.hostName()}</td>
                                        <td>${blk.room() != null ? blk.room() : "—"}</td>
                                        <td class="b3c-table-wide__num b3c-num">${blk.maxSeats()}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>
        </div>
        <script src="${org.hydrogen.web.ui.AssetManifest.url("/js/islands/master_grid.js")}" defer nonce="${TemplateSecurity.cspNonce()}"></script>
    `
)
