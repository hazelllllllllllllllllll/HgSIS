@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.pbis.PbisModels.ExpectationRow
@import org.hydrogen.domain.pbis.PbisModels.RosterStudentTile
@import org.hydrogen.domain.pbis.PbisModels.SchoolAccess
@import org.hydrogen.web.pbis.PbisController
@import org.hydrogen.web.pbis.PbisController.SectionChoice
@import org.hydrogen.web.security.TemplateSecurity
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param SchoolAccess access
@param String schoolYearName
@param List<ExpectationRow> expectations
@param List<RosterStudentTile> students
@param List<SectionChoice> sections
@param Long selectedSectionId = null
@param String searchQuery = ""
@param String notice = null
@param String error = null
!{final String q = "?schoolId=" + selectedSchoolId;}
!{final Long firstExpId = expectations.isEmpty() ? null : expectations.getFirst().id();}
!{final int firstExpPoints = expectations.isEmpty() ? 1 : expectations.getFirst().defaultPoints();}
@template.layout.b3c_shell(
    pageTitle = "PBIS 1-Tap Award",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "PBIS",
    heading = "1-Tap Teacher Point Award",
    stepper = @`<span class="b3c-list-meta">${schoolYearName} · <b class="b3c-num">${students.size()}</b> students in view · <b class="b3c-num">${expectations.size()}</b> active expectations</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/pbis/store${q}">School Store</a>`,
    pivots = @`
        @template.layout.pivot(label = "Overview", href = "/pbis" + q, current = false)
        @template.layout.pivot(label = "1-Tap Award", href = "/pbis/tap" + q, current = true)
        @template.layout.pivot(label = "School Store", href = "/pbis/store" + q, current = false)
        @template.layout.pivot(label = "Daily CICO", href = "/pbis/cico" + q, current = false)
        @if (access.canManage())
            @template.layout.pivot(label = "Equity Ratios", href = "/pbis/equity" + q, current = false)
            @template.layout.pivot(label = "Expectations", href = "/pbis/settings" + q, current = false)
        @endif
    `,
    extraCss = "/css/students.css,/css/pbis.css",
    main = @`
        <div class="pbis-page" data-pbis-tap-sheet="true">
            @if (notice != null && !notice.isBlank())
                <div class="pbis-banner pbis-banner--ok" role="status">
                    <div class="pbis-banner__body"><p class="pbis-banner__title">${notice}</p></div>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="pbis-banner pbis-banner--danger" role="alert">
                    <div class="pbis-banner__body"><p class="pbis-banner__title">${error}</p></div>
                </div>
            @endif

            <form class="b3c-filter" method="get" action="/pbis/tap">
                @if (schools.size() > 1)
                    <div class="app-field pbis-filter-field">
                        <label class="app-field__label" for="pbis-tap-school">School</label>
                        <select class="app-field__select" id="pbis-tap-school" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @else
                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                @endif

                <div class="app-field pbis-filter-field">
                    <label class="app-field__label" for="pbis-tap-section">Class roster</label>
                    <select class="app-field__select" id="pbis-tap-section" name="sectionId">
                        <option value="">All active students (${schoolName})</option>
                        @for (var sec : sections)
                            <option value="${sec.id()}" selected="${selectedSectionId != null && selectedSectionId.longValue() == sec.id()}">${sec.label()}</option>
                        @endfor
                    </select>
                </div>

                <div class="app-field pbis-filter-field">
                    <label class="app-field__label" for="pbis-tap-query">Search student</label>
                    <input class="app-field__input" id="pbis-tap-query" type="search" name="q"
                           value="${searchQuery}" placeholder="Name or student ID"
                           data-pbis-roster-filter="true" autocomplete="off">
                </div>

                <div class="pbis-filter-actions">
                    <button type="submit" class="app-button app-button--standard">Load roster</button>
                    <a class="app-button app-button--standard" href="/pbis/tap${q}">Reset</a>
                </div>
            </form>

            <form method="post" action="/pbis/award" id="pbis-award-form">
                @template.layout.csrf()
                <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                @if (selectedSectionId != null)
                    <input type="hidden" name="sectionId" value="${selectedSectionId}">
                @endif
                @if (searchQuery != null && !searchQuery.isBlank())
                    <input type="hidden" name="q" value="${searchQuery}">
                @endif

                <div class="pbis-sticky-bar" aria-label="Live award selection totals">
                    <div class="pbis-sticky-bar__metrics">
                        <div class="pbis-metric pbis-metric--accent">
                            <span class="pbis-metric__label">Selected</span>
                            <span class="pbis-metric__val" data-pbis-selected-count="true">0</span>
                        </div>
                        <div class="pbis-metric pbis-metric--ok">
                            <span class="pbis-metric__label">Per student</span>
                            <span class="pbis-metric__val" data-pbis-active-points="true">+${firstExpPoints}</span>
                        </div>
                        <div class="pbis-metric">
                            <span class="pbis-metric__label">Batch total</span>
                            <span class="pbis-metric__val" data-pbis-total-points="true">0</span>
                        </div>
                    </div>

                    <div class="pbis-sticky-bar__actions">
                        <button type="button" class="app-button app-button--standard" data-pbis-select-all="true">Select all</button>
                        <button type="button" class="app-button app-button--standard" data-pbis-clear-all="true">Clear</button>
                        <button type="submit" class="app-button app-button--main">Award selected</button>
                        @if (selectedSectionId != null)
                            <button type="submit" name="awardWholeSection" value="true" class="app-button app-button--standard">Award whole class</button>
                        @endif
                    </div>
                    <span class="b3c-sr-only" aria-live="polite" data-pbis-live-announce="true"></span>
                </div>

                <section class="b3c-box" aria-labelledby="pbis-exp-picker-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="pbis-exp-picker-title">1. Choose expectation and details</h2>
                        <span class="b3c-box__meta">Tap an expectation tile, then tap any student</span>
                    </div>

                    @if (expectations.isEmpty())
                        <p class="b3c-quiet">No school expectations are active yet. Points will be recorded as general positive recognition unless an administrator adds expectations in Settings.</p>
                    @else
                        <div class="pbis-exp-grid" role="radiogroup" aria-label="PBIS expectation">
                            @for (var exp : expectations)
                                !{final String mod = PbisController.badgeCssModifier(exp.badgeColor());}
                                !{final boolean isFirst = firstExpId != null && firstExpId.longValue() == exp.id();}
                                <label class="pbis-exp-tile pbis-exp-tile--${mod}">
                                    <input type="radio"
                                           name="expectationId"
                                           value="${exp.id()}"
                                           data-pbis-exp-radio="true"
                                           data-default-points="${exp.defaultPoints()}"
                                           checked="${isFirst}">
                                    <span class="pbis-exp-tile__face">
                                        <span class="pbis-exp-tile__code">${exp.code()}</span>
                                        <span class="pbis-exp-tile__label">${exp.label()}</span>
                                        <span class="pbis-exp-tile__pts">+${exp.defaultPoints()} default pts</span>
                                    </span>
                                </label>
                            @endfor
                        </div>
                    @endif

                    <div class="pbis-form-grid pbis-form-grid--three">
                        <div class="app-field">
                            <label class="app-field__label" for="pbis-custom-points">Points override (optional)</label>
                            <input class="app-field__input b3c-num" id="pbis-custom-points" type="number"
                                   name="points" min="1" max="1000" placeholder="Use expectation default"
                                   data-pbis-points-input="true">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="pbis-location">Campus location</label>
                            <select class="app-field__select" id="pbis-location" name="locationCode">
                                <option value="">Unspecified location</option>
                                @for (var loc : PbisController.UI_LOCATIONS)
                                    <option value="${loc[0]}">${loc[1]}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="pbis-note">Recognition note (optional)</label>
                            <input class="app-field__input" id="pbis-note" type="text" name="note"
                                   maxlength="300" placeholder="Example: Helped a classmate organize lab supplies">
                        </div>
                    </div>
                </section>

                <section class="b3c-box b3c-box--flush" aria-labelledby="pbis-roster-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="pbis-roster-title">2. Tap student(s) to award</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${students.size()}</span> student(s) · Use 1-Tap for instant single award or check multiple for batch</span>
                    </div>

                    @if (students.isEmpty())
                        <p class="b3c-box__empty">No active students matched this roster selection.</p>
                    @else
                        <div class="pbis-roster-grid">
                            @for (var st : students)
                                <article class="pbis-student-card"
                                         data-pbis-student-card="true"
                                         data-search="${st.displayName()} ${st.sisId() != null ? st.sisId() : ""} ${st.gradeLevel() != null ? st.gradeLevel() : ""}">
                                    <label class="pbis-student-card__check">
                                        <input type="checkbox"
                                               name="studentIds"
                                               value="${st.studentId()}"
                                               data-pbis-student-check="true">
                                        <span class="pbis-student-card__info">
                                            <span class="pbis-student-card__name" data-pii-blur="true">${st.displayName()}</span>
                                            <span class="pbis-student-card__meta">
                                                @if (st.sisId() != null && !st.sisId().isBlank())
                                                    <span data-pii-blur="true">${st.sisId()}</span>
                                                @endif
                                                @if (st.gradeLevel() != null && !st.gradeLevel().isBlank())
                                                    · Gr ${st.gradeLevel()}
                                                @endif
                                                @if (st.earnedToday() > 0)
                                                    · +${st.earnedToday()} today
                                                @endif
                                            </span>
                                        </span>
                                    </label>
                                    <div class="pbis-student-card__foot">
                                        <span class="pbis-balance-pill">${st.currentBalance()} pts</span>
                                        <button type="submit"
                                                name="singleStudentId"
                                                value="${st.studentId()}"
                                                class="app-button app-button--main pbis-tap-btn">
                                            1-Tap Award
                                        </button>
                                    </div>
                                </article>
                            @endfor
                        </div>
                    @endif
                </section>
            </form>
        </div>
        <script src="/js/pbis-tap.js" defer nonce="${TemplateSecurity.cspNonce()}"></script>
    `
)
