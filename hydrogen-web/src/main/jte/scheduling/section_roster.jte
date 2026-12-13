@import java.util.List
@import java.util.Set
@import org.hydrogen.domain.enrollment.StudentSummary
@import org.hydrogen.domain.scheduling.RosterEntry
@import org.hydrogen.domain.scheduling.Section
@import org.hydrogen.web.students.FormState
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Section section
@param List<RosterEntry> roster
@param String rosterTsv
@param Set<Long> viewableStudentIds
@param boolean canManageRoster
@param List<StudentSummary> eligibleStudents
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
        <span class="b3c-list-meta"><b class="b3c-num">${roster.size()}</b>@if(section.maxEnrollment() != null) / <b class="b3c-num">${section.maxEnrollment()}</b>@endif seats</span>
    `,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item" href="/scheduling">Master Schedule</a></li>
            <li><span class="b3c-tree-item is-active" aria-current="page">${section.courseCode()} §${section.sectionNumber()}</span></li>
        </ul>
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
                    <span class="b3c-flag"><span class="b3c-dot" aria-hidden="true"></span><span class="b3c-num">${roster.size()}</span>@if(section.maxEnrollment() != null) of <span class="b3c-num">${section.maxEnrollment()}</span>@endif enrolled</span>
                </div>
            </section>

            <div class="b3c-sec-head">
                <span>Section Roster</span>
                <span class="b3c-sec-meta" id="tsv-copy-status" aria-live="polite">Active students</span>
            </div>

            <div class="sx-search">
                <button type="button" class="sx-button sx-button-quiet" data-copy-tsv>Copy TSV</button>
                <a class="sx-button sx-button-quiet" href="/scheduling/sections/${section.id()}/export.csv">Export CSV</a>
            </div>
            <textarea id="section-roster-tsv" class="b3c-sr-only" readonly tabindex="-1" aria-hidden="true">${rosterTsv}</textarea>

            @if(roster.isEmpty())
                <p class="b3c-note">No students are currently enrolled in this section.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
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
                                    <th scope="col">Action</th>
                                @endif
                            </tr>
                        </thead>
                        <tbody>
                            @for (var entry : roster)
                                <tr>
                                    <td>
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
                                        <td>
                                            <form method="post" action="/scheduling/sections/${section.id()}/schedules/${entry.scheduleId()}/drop" class="sx-inline">
                                                @template.layout.csrf()
                                                <input type="hidden" name="endDate" value="${today}">
                                                <button type="submit" class="sx-button sx-button-quiet">Drop</button>
                                            </form>
                                        </td>
                                    @endif
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif

            @if(canManageRoster)
                <div class="b3c-sec-head" id="enroll-student">
                    <span>Enroll Student</span>
                    <span class="b3c-sec-meta">Checks seat capacity, period overlap, and cross-campus travel buffer</span>
                </div>
                <form method="post" action="/scheduling/sections/${section.id()}/enroll" class="sx-form">
                    @template.layout.csrf()
                    <div class="sx-field">
                        <label for="er-student">Student <span class="sx-req">(required)</span></label>
                        <select id="er-student" name="studentId" required>
                            <option value="">Choose student</option>
                            @for (var st : eligibleStudents)
                                <option value="${st.id()}" selected="${form.is("studentId", Long.toString(st.id()))}">${st.displayName()} (${st.sisId()} · Grade ${st.gradeLevel() != null ? st.gradeLevel() : "?"})</option>
                            @endfor
                        </select>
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
            @endif
        </div>
        <script nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}">
            (function () {
                var btn = document.querySelector('[data-copy-tsv]');
                var src = document.getElementById('section-roster-tsv');
                var status = document.getElementById('tsv-copy-status');
                if (btn && src && navigator.clipboard) {
                    btn.addEventListener('click', function () {
                        navigator.clipboard.writeText(src.value).then(function () {
                            if (status) {
                                status.textContent = 'Copied TSV to clipboard';
                            }
                        });
                    });
                }
            })();
        </script>
    `,
    rail = @`
        <a class="b3c-primary sx-rail-primary" href="/scheduling/sections/${section.id()}/export.csv">Export CSV</a>
        <h2 class="b3c-act-head">Section</h2>
        <ul class="b3c-act-list">
            <li><a class="b3c-act-link" href="/scheduling">Back to Master Schedule</a></li>
            @if(canManageRoster)
                <li><a class="b3c-act-link" href="#enroll-student">Enroll Student</a></li>
            @endif
        </ul>
    `
)
