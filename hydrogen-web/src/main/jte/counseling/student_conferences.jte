@import java.util.List
@import org.hydrogen.domain.counseling.CounselingAccessService.StudentCounselingAccess
@import org.hydrogen.domain.counseling.CounselingModels.ConferenceLogRecord
@import org.hydrogen.domain.counseling.CounselingModels.ResolvedCounselor
@import org.hydrogen.domain.enrollment.Student
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param StudentCounselingAccess access
@param ResolvedCounselor assignedCounselor = null
@param String edpHeaderStatus = "not_started"
@param boolean edpHeaderRequired = false
@param List<ConferenceLogRecord> conferences
@param String todayIso = ""
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Counseling · Conferences",
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    extraCss = "/css/students.css,/css/counseling.css",
    stepper = @`<a class="b3c-step" href="/students/${student.id()}/counseling">‹ Student counseling</a>`,
    recordHeader = @`
        @template.layout.student_header(
            displayName = student.displayName(),
            generationCode = student.generationCode(),
            sisId = student.sisId(),
            stateId = student.stateStudentId(),
            gradeLevel = student.gradeLevel(),
            schoolName = student.schoolName(),
            status = student.status(),
            statusLabel = student.statusLabel(),
            preferredName = student.preferredFirstName(),
            compact = true,
            extraMeta = @`
                @if (assignedCounselor != null)
                    Counselor <b data-pii-blur="true">${assignedCounselor.counselorName()}</b>
                @endif
            `
        )
    `,
    pivots = @`@template.layout.student_pivots(studentId = student.id(), current = "counseling")`,
    main = @`
        <div class="cns-page cns-touch">
            @template.counseling.student_subnav(
                studentId = student.id(),
                current = "conferences",
                canViewTier2 = access.canViewTier2(),
                canAccessTier3 = access.canAccessTier3()
            )
            @if (notice != null && !notice.isBlank())
                <div class="cns-banner cns-banner--ok" role="status"><p class="cns-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="cns-banner cns-banner--danger" role="alert"><p class="cns-banner__title">${error}</p></div>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="conf-list-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="conf-list-title">Parent and student conference log</h2>
                    <span class="b3c-box__meta b3c-num">${conferences.size()} entries</span>
                </div>
                @if (conferences.isEmpty())
                    <p class="b3c-box__empty">No counseling conferences logged for this student.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Conference logs">
                        <table class="b3c-table-wide cns-stack">
                            <caption class="b3c-sr-only">Parent and student conference log</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Date</th>
                                    <th scope="col">Method</th>
                                    <th scope="col">Topic</th>
                                    <th scope="col">Attendees</th>
                                    <th scope="col">Summary</th>
                                    <th scope="col">Follow-up</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var c : conferences)
                                    !{String methodLabel = c.contactMethod() == null || c.contactMethod().isBlank() ? "" : Character.toUpperCase(c.contactMethod().charAt(0)) + c.contactMethod().substring(1).replace('_', ' ');
                                      String topicLabel = c.topicCategory() == null || c.topicCategory().isBlank() ? "" : Character.toUpperCase(c.topicCategory().charAt(0)) + c.topicCategory().substring(1).replace('_', ' ');}
                                    <tr>
                                        <td class="b3c-num" data-label="Date">${c.occurredOn() != null ? c.occurredOn().toString() : "—"}</td>
                                        <td data-label="Method">${methodLabel}</td>
                                        <td data-label="Topic">${topicLabel}</td>
                                        <td data-label="Attendees" data-pii-blur="true">${c.attendeesText() != null ? c.attendeesText() : "—"}</td>
                                        <td data-label="Summary" data-pii-blur="true">${c.summary()}</td>
                                        <td class="b3c-num" data-label="Follow-up">${c.followUpDueOn() != null ? c.followUpDueOn().toString() : "—"}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (access.canManageConferencesPostsecondary())
                <section class="b3c-box" aria-labelledby="conf-add-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="conf-add-title">Log conference</h2>
                    </div>
                    <form class="cns-form-grid" method="post" action="/students/${student.id()}/counseling/conferences">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="cf-date">Date</label>
                            <input class="app-field__input b3c-num" id="cf-date" name="occurredOn" type="date" value="${todayIso}" required>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cf-method">Contact method</label>
                            <select class="app-field__select" id="cf-method" name="contactMethod" required>
                                <option value="in_person">In person</option>
                                <option value="phone">Phone</option>
                                <option value="video">Video</option>
                                <option value="email">Email</option>
                                <option value="home_visit">Home visit</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cf-topic">Topic</label>
                            <select class="app-field__select" id="cf-topic" name="topicCategory" required>
                                <option value="academic_progress">Academic progress</option>
                                <option value="edp_career">EDP and career planning</option>
                                <option value="attendance">Attendance</option>
                                <option value="mtss_irip">MTSS / IRIP</option>
                                <option value="behavior_support">Behavior support</option>
                                <option value="college_financial_aid">College and financial aid</option>
                                <option value="family_coordination">Family coordination</option>
                                <option value="other">Other</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cf-followup">Follow-up due on (optional)</label>
                            <input class="app-field__input b3c-num" id="cf-followup" name="followUpDueOn" type="date">
                        </div>
                        <div class="app-field cns-form-grid__full">
                            <label class="app-field__label" for="cf-att">Attendees</label>
                            <input class="app-field__input" id="cf-att" name="attendeesText" type="text" maxlength="300">
                        </div>
                        <div class="app-field cns-form-grid__full">
                            <label class="app-field__label" for="cf-sum">Summary</label>
                            <textarea class="app-field__input app-field__input--multiline" id="cf-sum" name="summary" rows="4" required></textarea>
                        </div>
                        <div class="cns-form-grid__full">
                            <button type="submit" class="app-button app-button--main">Save conference</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
