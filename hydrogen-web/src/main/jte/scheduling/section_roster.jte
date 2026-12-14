@import java.util.List
@import java.util.Set
@import org.hydrogen.domain.scheduling.RosterEntry
@import org.hydrogen.domain.scheduling.SchedulableStudent
@import org.hydrogen.domain.scheduling.Section
@import org.hydrogen.web.students.FormState
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Section section
@param List<RosterEntry> roster
@param String rosterTsv
@param Set<Long> viewableStudentIds
@param Set<Long> editableStudentIds
@param boolean partialRoster
@param boolean canManageRoster
@param String studentQ
@param List<SchedulableStudent> studentMatches
@param boolean offerOverride
@param String today
@param String notice
@param FormState form
@template.layout.b3c_shell(
    pageTitle = "Section Roster · " + section.courseCode() + " §" + section.sectionNumber(),
    districtName = districtName,
    schoolName = section.effectiveSchoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Scheduling",
    stepper = @`
        <a class="b3c-step" href="/scheduling">‹ Master schedule</a>
        <span class="b3c-list-meta"><b class="b3c-num">${section.activeEnrollmentCount()}</b>@if(section.maxEnrollment() != null) / <b class="b3c-num">${section.maxEnrollment()}</b>@endif seats</span>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
            @if(notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif
            @template.students.problems(form = form)

            <section class="b3c-strip" aria-label="Section summary">
                <div class="b3c-strip-text">
                    <h1 class="b3c-name">${section.courseCode()} · ${section.courseTitle()} <span class="b3c-num">§${section.sectionNumber()}</span></h1>
                    <p class="b3c-ids">
                        @if(section.periodCode() != null)Period <span class="b3c-num">${section.periodCode()}</span> (<span class="b3c-num">${section.timeLabel()}</span>)@else Unscheduled@endif
                        · ${section.dayLabel()}
                        · Room @if(section.room() != null)${section.room()}@else Not on file@endif
                        · Teacher @if(section.teacherNames() != null)${section.teacherNames()}@else Unassigned@endif
                    </p>
                    <p class="b3c-ids">
                        Offered by ${section.schoolName()}@if(section.hostSchoolName() != null) · Hosted at ${section.hostSchoolName()}@endif
                        @if(section.termName() != null) · ${section.termName()}@endif
                    </p>
                </div>
                <div class="b3c-flags">
                    <span class="b3c-flag"><span class="b3c-dot" aria-hidden="true"></span><span class="b3c-num">${section.activeEnrollmentCount()}</span>@if(section.maxEnrollment() != null) of <span class="b3c-num">${section.maxEnrollment()}</span>@endif enrolled@if(partialRoster) · @if(roster.isEmpty())none in your caseload@else<span class="b3c-num">${roster.size()}</span> in your caseload@endif@endif</span>
                </div>
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="roster-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="roster-title">Section Roster</h2>
                    <span class="b3c-box__meta" id="tsv-copy-status" aria-live="polite">Active students</span>
                </div>

                <div class="b3c-box__head">
                    <div class="sx-search">
                        <button type="button" class="sx-button sx-button-quiet" data-copy-tsv>Copy TSV</button>
                        <a class="sx-button sx-button-quiet" href="/scheduling/sections/${section.id()}/export.csv">Export CSV</a>
                    </div>
                </div>
                <label for="section-roster-tsv" class="b3c-sr-only">Roster as tab-separated text</label>
                <textarea id="section-roster-tsv" class="b3c-sr-only" readonly tabindex="-1" aria-hidden="true">${rosterTsv}</textarea>

                @if(roster.isEmpty() && partialRoster && section.activeEnrollmentCount() > 0)
                    <p class="b3c-box__empty">None of the <span class="b3c-num">${section.activeEnrollmentCount()}</span> students enrolled in this section are in your caseload.</p>
                @elseif(roster.isEmpty())
                    <p class="b3c-box__empty">No students are currently enrolled in this section.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Students enrolled in ${section.courseCode()} section ${section.sectionNumber()}</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Student no.</th>
                                    <th scope="col">Grade</th>
                                    <th scope="col">Home school</th>
                                    <th scope="col">Seat</th>
                                    <th scope="col">Start date</th>
                                    @if(canManageRoster)
                                        <th scope="col" class="b3c-table-wide__actions">Action</th>
                                    @endif
                                </tr>
                            </thead>
                            <tbody>
                                @for (var entry : roster)
                                    <tr>
                                        <td class="admin-list__name">
                                            @if(viewableStudentIds.contains(entry.studentId()))
                                                <a href="/students/${entry.studentId()}/schedule"><span data-pii-blur>${entry.displayName()}</span></a>
                                            @else
                                                <span data-pii-blur>${entry.displayName()}</span>
                                            @endif
                                        </td>
                                        <td class="b3c-num">@if(entry.sisId() != null)<span data-pii-blur>${entry.sisId()}</span>@else —@endif</td>
                                        <td class="b3c-num">@if(entry.gradeLevel() != null)${entry.gradeLevel()}@else Not on file@endif</td>
                                        <td>${entry.homeSchoolName()}</td>
                                        <td class="b3c-num">@if(entry.seatNumber() != null)${entry.seatNumber()}@else —@endif</td>
                                        <td class="b3c-num">${entry.startDate().toString()}</td>
                                        @if(canManageRoster)
                                            <td class="b3c-table-wide__actions">
                                                @if("dropped".equals(entry.status()) && entry.endDate() != null)
                                                    Leaves <span class="b3c-num">${entry.endDate().toString()}</span>
                                                @elseif(!editableStudentIds.contains(entry.studentId()))
                                                    —
                                                @else
                                                    <form method="post" action="/scheduling/sections/${section.id()}/schedules/${entry.scheduleId()}/drop" class="sx-inline">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="endDate" value="${today}">
                                                        <button type="submit" class="sx-button sx-button-quiet">Drop</button>
                                                    </form>
                                                @endif
                                            </td>
                                        @endif
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if(canManageRoster)
                <section class="b3c-box" id="enroll-student" aria-labelledby="enroll-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="enroll-title">Enroll Student</h2>
                        <span class="b3c-box__meta">Checks seat capacity, period overlap, and cross-campus travel buffer</span>
                    </div>
                    @if(offerOverride)
                        <form method="post" action="/scheduling/sections/${section.id()}/enroll" class="sx-form" aria-label="Confirm enrolling over capacity">
                            @template.layout.csrf()
                            <p class="sx-notice" role="alert">This section is full. Enrolling this student anyway puts the class over its seat limit, and the override is recorded under your name.</p>
                            <input type="hidden" name="studentId" value="${form.v("studentId")}">
                            <input type="hidden" name="startDate" value="${form.v("startDate")}">
                            <input type="hidden" name="seatNumber" value="${form.v("seatNumber")}">
                            <input type="hidden" name="overrideCapacity" value="1">
                            <div class="sx-actions">
                                <button type="submit" class="sx-button">Enroll anyway</button>
                                <a class="sx-button sx-button-quiet" href="/scheduling/sections/${section.id()}">Cancel</a>
                            </div>
                        </form>
                    @endif
                    <form method="get" action="/scheduling/sections/${section.id()}#enroll-student" class="sx-search" role="search" aria-label="Find a student to enroll">
                        <label for="er-q">Find student</label>
                        <input id="er-q" type="search" name="studentQ" value="${studentQ}" autocomplete="off"
                               placeholder="Last name, first name or student number"
                               data-student-search="/scheduling/sections/${section.id()}/students">
                        <button type="submit" class="sx-button sx-button-quiet">Search</button>
                    </form>
                    <form method="post" action="/scheduling/sections/${section.id()}/enroll" class="sx-form">
                        @template.layout.csrf()
                        <div class="sx-field">
                            <label for="er-student">Student <span class="sx-req">(required)</span></label>
                            <select id="er-student" name="studentId" required aria-describedby="er-student-hint">
                                @template.scheduling.student_options(matches = studentMatches, q = studentQ, selectedId = form.v("studentId"))
                            </select>
                            <span class="b3c-note" id="er-student-hint">Shows up to 20 matching students you may schedule.</span>
                        </div>
                        <div class="sx-field">
                            <label for="er-start">Start date <span class="sx-req">(required)</span></label>
                            <input id="er-start" type="date" name="startDate" value="${!form.v("startDate").isEmpty() ? form.v("startDate") : today}" required>
                        </div>
                        <div class="sx-field">
                            <label for="er-seat">Seat</label>
                            <input id="er-seat" name="seatNumber" value="${form.v("seatNumber")}" autocomplete="off">
                        </div>
                        <div class="sx-actions">
                            <button type="submit" class="sx-button">Enroll Student</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
        <script nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}">
            (function () {
                var btn = document.querySelector('[data-copy-tsv]');
                var src = document.getElementById('section-roster-tsv');
                var status = document.getElementById('tsv-copy-status');
                function say(text) {
                    if (status) {
                        status.textContent = text;
                    }
                }
                function selectForManualCopy() {
                    src.classList.remove('b3c-sr-only');
                    src.removeAttribute('aria-hidden');
                    src.removeAttribute('tabindex');
                    src.focus();
                    src.select();
                    say('Press Ctrl+C (Cmd+C on a Mac) to copy the selected roster.');
                }
                if (btn && src) {
                    btn.addEventListener('click', function () {
                        if (navigator.clipboard && window.isSecureContext) {
                            navigator.clipboard.writeText(src.value).then(function () {
                                say('Copied TSV to clipboard');
                            }, selectForManualCopy);
                        } else {
                            selectForManualCopy();
                        }
                    });
                }

                var search = document.querySelector('[data-student-search]');
                var picker = document.getElementById('er-student');
                if (search && picker && window.fetch) {
                    var timer = null;
                    var latest = 0;
                    search.addEventListener('input', function () {
                        clearTimeout(timer);
                        timer = setTimeout(function () {
                            var ticket = ++latest;
                            var url = search.getAttribute('data-student-search') + '?q=' + encodeURIComponent(search.value);
                            fetch(url, {credentials: 'same-origin', headers: {'Accept': 'text/html'}})
                                .then(function (r) { return r.ok ? r.text() : null; })
                                .then(function (html) {
                                    if (html !== null && ticket === latest) {
                                        picker.innerHTML = html;
                                    }
                                });
                        }, 250);
                    });
                }
            })();
        </script>
    `
)
