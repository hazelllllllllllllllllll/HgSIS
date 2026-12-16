@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.health.HealthModels.ScreeningEntry
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<ScreeningEntry> screenings
@param List<SchoolOption> schools
@param Long selectedSchoolId
@param String selectedType
@param boolean canViewClinicOps = false
@param boolean canManageScreenings = true
@param String notice = null
@param String error = null
!{long passed = screenings.stream().filter(s -> "pass".equals(s.result())).count();}
!{long referredOrFailed = screenings.stream().filter(s -> "fail".equals(s.result()) || "referred".equals(s.result())).count();}
!{long pending = screenings.stream().filter(s -> "pending".equals(s.result())).count();}
@template.layout.b3c_shell(
    pageTitle = "School Health · Screenings",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Health",
    heading = "School Health & Clinic",
    stepper = @`<span class="b3c-list-meta">Michigan MCL 380.1177 Vision &amp; Hearing + PA 316 KOHA Dental tracking</span>`,
    pivots = @`@template.health.pivots(current = "screenings", canViewClinicOps = canViewClinicOps, canManageScreenings = canManageScreenings)`,
    extraCss = "/css/students.css,/css/health.css",
    main = @`
        <div class="hlth-page">
            @if (notice != null && !notice.isBlank())
                <div class="hlth-banner hlth-banner--ok" role="status"><p class="hlth-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="hlth-banner hlth-banner--danger" role="alert"><p class="hlth-banner__title">${error}</p></div>
            @endif

            <dl class="b3c-figures" aria-label="Screening metrics">
                <div>
                    <dt>Recorded screenings</dt>
                    <dd class="b3c-num">${screenings.size()}</dd>
                </div>
                <div class="hlth-fig--ok">
                    <dt>Passed</dt>
                    <dd class="b3c-num">${passed}</dd>
                </div>
                <div class="${referredOrFailed > 0 ? "hlth-fig--warn" : "hlth-fig--ok"}">
                    <dt>Referred or failed</dt>
                    <dd class="b3c-num">${referredOrFailed}</dd>
                </div>
                <div class="${pending > 0 ? "hlth-fig--warn" : ""}">
                    <dt>Pending</dt>
                    <dd class="b3c-num">${pending}</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/health/screenings">
                <div class="app-field hlth-filter-field">
                    <label class="app-field__label" for="scr-school">Building</label>
                    <select class="app-field__select" id="scr-school" name="schoolId">
                        <option value="">All assigned buildings</option>
                        @for (var sc : schools)
                            <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId == sc.id()}">${sc.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field hlth-filter-field">
                    <label class="app-field__label" for="scr-type">Screening</label>
                    <select class="app-field__select" id="scr-type" name="type">
                        <option value="" selected="${selectedType.isEmpty()}">All types</option>
                        <option value="vision" selected="${"vision".equals(selectedType)}">Vision</option>
                        <option value="hearing" selected="${"hearing".equals(selectedType)}">Hearing</option>
                        <option value="dental_koha" selected="${"dental_koha".equals(selectedType)}">Dental (KOHA · PA 316)</option>
                        <option value="scoliosis" selected="${"scoliosis".equals(selectedType)}">Scoliosis</option>
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Filter</button>
            </form>

            <section class="b3c-box" aria-labelledby="scr-add-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="scr-add-title">Record screening</h2>
                </div>
                <form class="hlth-form-grid" method="post" action="/health/screenings">
                    @template.layout.csrf()
                    <div class="app-field">
                        <label class="app-field__label" for="scr-student-id">Student ID</label>
                        <input class="app-field__input b3c-num" id="scr-student-id" type="number" name="studentId" min="1" required>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="scr-new-type">Screening type</label>
                        <select class="app-field__select" id="scr-new-type" name="screeningType" required>
                            <option value="vision">Vision</option>
                            <option value="hearing">Hearing</option>
                            <option value="dental_koha">Dental (KOHA · PA 316)</option>
                            <option value="scoliosis">Scoliosis</option>
                            <option value="other">Other</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="scr-date">Date screened</label>
                        <input class="app-field__input b3c-num" id="scr-date" type="date" name="screenedOn">
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="scr-result">Result</label>
                        <select class="app-field__select" id="scr-result" name="result" required>
                            <option value="pass">Pass</option>
                            <option value="fail">Fail</option>
                            <option value="referred">Referred</option>
                            <option value="waived">Waived</option>
                            <option value="pending">Pending</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="scr-koha">KOHA treatment urgency (dental only)</label>
                        <select class="app-field__select" id="scr-koha" name="kohaTreatmentClass">
                            <option value="">Not applicable</option>
                            <option value="class_1_none">Class 1 — No obvious problem</option>
                            <option value="class_2_routine">Class 2 — Routine dental care</option>
                            <option value="class_3_urgent">Class 3 — Urgent dental care</option>
                        </select>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="scr-provider">Provider or LHD</label>
                        <input class="app-field__input" id="scr-provider" type="text" name="providerName" placeholder="Local Health Dept or clinic">
                    </div>
                    <div class="hlth-form-actions">
                        <button type="submit" class="app-button app-button--main">Save screening</button>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="scr-list-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="scr-list-title">Recorded screenings</h2>
                    <span class="b3c-box__meta b3c-num">${screenings.size()} record(s)</span>
                </div>
                @if (screenings.isEmpty())
                    <p class="b3c-box__empty">No health screenings recorded for this filter.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Health screenings table">
                        <table class="b3c-table-wide hlth-stack">
                            <caption class="b3c-sr-only">Health screenings</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Grade and building</th>
                                    <th scope="col">Screening</th>
                                    <th scope="col">Date</th>
                                    <th scope="col">Result</th>
                                    <th scope="col">Provider and KOHA</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var s : screenings)
                                    <tr>
                                        <td class="admin-list__name" data-label="Student">
                                            <a href="/students/${s.studentId()}/health" data-pii-blur="true">${s.studentDisplayName()}</a>
                                        </td>
                                        <td data-label="Grade and building">${s.gradeLevel()} · <span class="b3c-quiet">${s.schoolName()}</span></td>
                                        <td data-label="Screening"><span class="b3c-chip">${s.screeningType()}</span></td>
                                        <td class="b3c-num" data-label="Date">${s.screenedOn() != null ? s.screenedOn().toString() : "—"}</td>
                                        <td data-label="Result">
                                            <span class="b3c-chip ${"pass".equals(s.result()) ? "b3c-chip--ok" : ("waived".equals(s.result()) ? "b3c-chip--info" : ("fail".equals(s.result()) ? "b3c-chip--alert" : "b3c-chip--warn"))}">${s.result()}</span>
                                        </td>
                                        <td data-label="Provider and KOHA">
                                            ${s.providerName() != null ? s.providerName() : "—"}
                                            @if (s.kohaTreatmentClass() != null)
                                                <span class="b3c-quiet"> · KOHA: ${s.kohaTreatmentClass()}</span>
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
