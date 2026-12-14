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
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "School Health · Screenings",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Health",
    heading = "Kindergarten Vision, Hearing & Dental Screenings",
    headerActions = @`
        <a class="app-button app-button--outlined" href="/health/mcir">MCIR Compliance</a>
    `,
    stepper = @`<span class="b3c-list-meta">Michigan MCL 380.1177 Vision &amp; Hearing + PA 316 KOHA Dental tracking</span>`,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/health.css">
        <div class="hlth-page">
            @if (notice != null && !notice.isBlank())
                <div class="hlth-banner hlth-banner--ok" role="status"><p class="hlth-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="hlth-banner hlth-banner--danger" role="alert"><p class="hlth-banner__title">${error}</p></div>
            @endif

            <div class="hlth-bar">
                <form class="hlth-filters" method="get" action="/health/screenings">
                    <label for="scr-school">Building</label>
                    <select id="scr-school" name="schoolId">
                        <option value="">All assigned buildings</option>
                        @for (var sc : schools)
                            <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId == sc.id()}">${sc.name()}</option>
                        @endfor
                    </select>
                    <label for="scr-type">Screening</label>
                    <select id="scr-type" name="type">
                        <option value="" selected="${selectedType.isEmpty()}">All types</option>
                        <option value="vision" selected="${"vision".equals(selectedType)}">Vision</option>
                        <option value="hearing" selected="${"hearing".equals(selectedType)}">Hearing</option>
                        <option value="dental_koha" selected="${"dental_koha".equals(selectedType)}">Dental (KOHA · PA 316)</option>
                        <option value="scoliosis" selected="${"scoliosis".equals(selectedType)}">Scoliosis</option>
                    </select>
                    <button type="submit" class="app-button app-button--raised">Filter</button>
                </form>
            </div>

            <section class="b3c-box" aria-labelledby="scr-add-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="scr-add-title">Record screening</h2>
                </div>
                <form class="hlth-form-grid" method="post" action="/health/screenings">
                    @template.layout.csrf()
                    <div>
                        <label for="scr-student-id">Student ID</label>
                        <input id="scr-student-id" type="number" name="studentId" min="1" required>
                    </div>
                    <div>
                        <label for="scr-new-type">Screening type</label>
                        <select id="scr-new-type" name="screeningType" required>
                            <option value="vision">Vision</option>
                            <option value="hearing">Hearing</option>
                            <option value="dental_koha">Dental (KOHA · PA 316)</option>
                            <option value="scoliosis">Scoliosis</option>
                            <option value="other">Other</option>
                        </select>
                    </div>
                    <div>
                        <label for="scr-date">Date screened</label>
                        <input id="scr-date" type="date" name="screenedOn">
                    </div>
                    <div>
                        <label for="scr-result">Result</label>
                        <select id="scr-result" name="result" required>
                            <option value="pass">Pass</option>
                            <option value="fail">Fail</option>
                            <option value="referred">Referred</option>
                            <option value="waived">Waived</option>
                            <option value="pending">Pending</option>
                        </select>
                    </div>
                    <div>
                        <label for="scr-koha">KOHA treatment urgency (dental only)</label>
                        <select id="scr-koha" name="kohaTreatmentClass">
                            <option value="">Not applicable</option>
                            <option value="class_1_none">Class 1 — No obvious problem</option>
                            <option value="class_2_routine">Class 2 — Routine dental care</option>
                            <option value="class_3_urgent">Class 3 — Urgent dental care</option>
                        </select>
                    </div>
                    <div>
                        <label for="scr-provider">Provider / LHD</label>
                        <input id="scr-provider" type="text" name="providerName" placeholder="Local Health Dept or clinic">
                    </div>
                    <div class="hlth-form-grid__full">
                        <button type="submit" class="app-button app-button--main">Save screening</button>
                    </div>
                </form>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="scr-list-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="scr-list-title">Recorded screenings</h2>
                    <span class="b3c-box__meta">${screenings.size()} record(s)</span>
                </div>
                @if (screenings.isEmpty())
                    <p class="b3c-box__empty">No health screenings recorded for this filter.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Health screenings table">
                        <table class="b3c-table-wide">
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Grade / Building</th>
                                    <th scope="col">Screening</th>
                                    <th scope="col">Date</th>
                                    <th scope="col">Result</th>
                                    <th scope="col">Provider / KOHA</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var s : screenings)
                                    <tr>
                                        <td class="admin-list__name">
                                            <a href="/students/${s.studentId()}/health" data-pii-blur="true">${s.studentDisplayName()}</a>
                                        </td>
                                        <td>${s.gradeLevel()} · <span class="b3c-quiet">${s.schoolName()}</span></td>
                                        <td><span class="b3c-chip">${s.screeningType()}</span></td>
                                        <td class="b3c-num">${s.screenedOn() != null ? s.screenedOn().toString() : "—"}</td>
                                        <td>
                                            <span class="b3c-chip ${"pass".equals(s.result()) ? "hlth-chip--complete" : ("waived".equals(s.result()) ? "hlth-chip--waiver" : "hlth-chip--provisional")}">${s.result()}</span>
                                        </td>
                                        <td>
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
