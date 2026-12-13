@import java.util.LinkedHashSet
@import java.util.List
@import java.util.Set
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.scheduling.BellPeriod
@import org.hydrogen.domain.scheduling.Course
@import org.hydrogen.domain.scheduling.Section
@import org.hydrogen.domain.scheduling.TermOption
@import org.hydrogen.web.students.FormState
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<Section> sections
@param List<SchoolOption> viewableSchools
@param List<SchoolOption> hostSchools
@param java.util.Map<Long, String> hostSending
@param List<SchoolOption> editableSchools
@param List<TermOption> terms
@param List<BellPeriod> periods
@param List<TermOption> formTerms
@param List<BellPeriod> formPeriods
@param java.util.Map<Long, Long> periodSchools
@param List<Course> formCourses
@param Long selectedSchoolId
@param Long selectedTermId
@param String selectedPeriodCode
@param String selectedDayCode
@param boolean canEditMaster
@param String notice
@param FormState form
!{
    Set<String> distinctPeriodCodes = new LinkedHashSet<>();
    for (BellPeriod p : periods) {
        distinctPeriodCodes.add(p.code());
    }
}
@template.layout.b3c_shell(
    pageTitle = "Master Schedule",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Scheduling",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${sections.size()}</b> sections</span>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item is-active" href="/scheduling" aria-current="page">Master Schedule</a></li>
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
            @if(notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif
            @template.students.problems(form = form)

            <div class="b3c-sec-head">
                <span>@template.layout.icon(name = "calendar_month")Master Schedule</span>
                <span class="b3c-sec-meta">${schoolName}</span>
            </div>

            <form class="sx-form" method="get" action="/scheduling" role="search" aria-label="Filter master schedule">
                <div class="sx-field">
                    <label for="f-school">School or building</label>
                    <select id="f-school" name="schoolId">
                        <option value="">All accessible schools</option>
                        @for (var school : viewableSchools)
                            <option value="${school.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == school.id()}">${school.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="sx-field">
                    <label for="f-term">Term</label>
                    <select id="f-term" name="termId">
                        <option value="">All terms</option>
                        @for (var term : terms)
                            <option value="${term.id()}" selected="${selectedTermId != null && selectedTermId.longValue() == term.id()}">${term.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="sx-field">
                    <label for="f-period">Period</label>
                    <select id="f-period" name="periodCode">
                        <option value="">All periods</option>
                        @for (var code : distinctPeriodCodes)
                            <option value="${code}" selected="${code.equalsIgnoreCase(selectedPeriodCode)}">${code}</option>
                        @endfor
                    </select>
                </div>
                <div class="sx-field">
                    <label for="f-day">Rotation day</label>
                    <select id="f-day" name="dayCode">
                        <option value="">All days</option>
                        <option value="DAILY" selected="${"DAILY".equalsIgnoreCase(selectedDayCode)}">Daily</option>
                        <option value="A" selected="${"A".equalsIgnoreCase(selectedDayCode)}">Day A</option>
                        <option value="B" selected="${"B".equalsIgnoreCase(selectedDayCode)}">Day B</option>
                    </select>
                </div>
                <div class="sx-actions">
                    <button type="submit" class="sx-button">Apply filters</button>
                    <a class="sx-button sx-button-quiet" href="/scheduling">Reset</a>
                </div>
            </form>

            @if(sections.isEmpty())
                <p class="b3c-note">No sections match the selected filters.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <caption class="b3c-sr-only">Master schedule sections</caption>
                        <thead>
                            <tr>
                                <th scope="col">Period</th>
                                <th scope="col">Days</th>
                                <th scope="col">Course</th>
                                <th scope="col">Section</th>
                                <th scope="col">Building</th>
                                <th scope="col">Term</th>
                                <th scope="col">Room</th>
                                <th scope="col">Teacher</th>
                                <th scope="col">Seats</th>
                                <th scope="col">Roster</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var sec : sections)
                                <tr>
                                    <td class="b3c-num">@if(sec.periodCode() != null)${sec.periodCode()} (${sec.timeLabel()})@else Unscheduled@endif</td>
                                    <td>${sec.dayLabel()}</td>
                                    <td><strong>${sec.courseCode()}</strong> · ${sec.courseTitle()}</td>
                                    <td class="b3c-num">${sec.sectionNumber()}</td>
                                    <td>
                                        ${sec.schoolName()}
                                        @if(sec.hostSchoolName() != null)
                                            · <span class="b3c-flag"><span class="b3c-dot" aria-hidden="true"></span>Hosted at ${sec.hostSchoolName()}</span>
                                        @endif
                                    </td>
                                    <td>@if(sec.termName() != null)${sec.termName()}@else Full year@endif</td>
                                    <td>@if(sec.room() != null)${sec.room()}@else Not on file@endif</td>
                                    <td>@if(sec.teacherNames() != null)${sec.teacherNames()}@else Unassigned@endif</td>
                                    <td class="b3c-num">${sec.activeEnrollmentCount()}@if(sec.maxEnrollment() != null) / ${sec.maxEnrollment()}@endif</td>
                                    <td><a href="/scheduling/sections/${sec.id()}">Open roster</a></td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif

            @if(canEditMaster)
                <div class="b3c-sec-head" id="create-section">
                    <span>Create Section</span>
                    <span class="b3c-sec-meta">Supports cross-campus host buildings</span>
                </div>
                <form method="post" action="/scheduling/sections" class="sx-form">
                    @template.layout.csrf()
                    <div class="sx-field">
                        <label for="cs-school">Offering school <span class="sx-req">(required)</span></label>
                        <select id="cs-school" name="schoolId" required>
                            <option value="">Choose school</option>
                            @for (var school : editableSchools)
                                <option value="${school.id()}" selected="${form.is("schoolId", Long.toString(school.id()))}">${school.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="sx-field">
                        <label for="cs-host">Host building (cross-campus)</label>
                        <select id="cs-host" name="hostSchoolId">
                            <option value="">Same as offering school</option>
                            @for (var school : hostSchools)
                                <option value="${school.id()}" data-sending="${hostSending.get(school.id())}" selected="${form.is("hostSchoolId", Long.toString(school.id()))}">${school.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="sx-field">
                        <label for="cs-course">Course <span class="sx-req">(required)</span></label>
                        <select id="cs-course" name="courseId" required>
                            <option value="">Choose course</option>
                            @for (var course : formCourses)
                                <option value="${course.id()}" data-school="${course.schoolId() == null ? "" : Long.toString(course.schoolId())}" selected="${form.is("courseId", Long.toString(course.id()))}">${course.courseCode()} · ${course.title()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="sx-field">
                        <label for="cs-term">Term</label>
                        <select id="cs-term" name="termId">
                            <option value="">Full school year</option>
                            @for (var term : formTerms)
                                <option value="${term.id()}" data-school="${term.schoolId() == null ? "" : Long.toString(term.schoolId())}" selected="${form.is("termId", Long.toString(term.id()))}">${term.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="sx-field">
                        <label for="cs-num">Section number <span class="sx-req">(required)</span></label>
                        <input id="cs-num" name="sectionNumber" value="${form.v("sectionNumber")}" required autocomplete="off">
                    </div>
                    <div class="sx-field">
                        <label for="cs-period">Bell period</label>
                        <select id="cs-period" name="bellPeriodId">
                            <option value="">Unscheduled</option>
                            @for (var period : formPeriods)
                                <option value="${period.id()}" data-school="${String.valueOf(periodSchools.get(period.id()))}" selected="${form.is("bellPeriodId", Long.toString(period.id()))}">${period.code()} · ${period.name()} (${period.startsAt().toString()}–${period.endsAt().toString()})</option>
                            @endfor
                        </select>
                    </div>
                    <div class="sx-field">
                        <label for="cs-day">Rotation day</label>
                        <input id="cs-day" name="rotationDayCode" value="${form.v("rotationDayCode")}" placeholder="Blank for Daily, or A / B" autocomplete="off">
                    </div>
                    <div class="sx-field">
                        <label for="cs-room">Room</label>
                        <input id="cs-room" name="room" value="${form.v("room")}" autocomplete="off">
                    </div>
                    <div class="sx-field">
                        <label for="cs-max">Max seats</label>
                        <input id="cs-max" name="maxEnrollment" value="${form.v("maxEnrollment")}" inputmode="numeric" autocomplete="off">
                    </div>
                    <div class="sx-actions">
                        <button type="submit" class="sx-button">Create Section</button>
                    </div>
                </form>
                <script nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}">
                    (function () {
                        // Offer only the chosen school's parts: hosts linked to the offering school, courses and
                        // terms of the offering school or the district, periods of the building the section meets in.
                        // The server checks the same rules on submit.
                        var school = document.getElementById('cs-school');
                        var host = document.getElementById('cs-host');
                        if (!school || !host) {
                            return;
                        }
                        function show(select, keep) {
                            Array.prototype.forEach.call(select.options, function (option) {
                                if (option.value === '') {
                                    return;
                                }
                                var ok = keep(option);
                                option.hidden = !ok;
                                option.disabled = !ok;
                                if (!ok && option.selected) {
                                    select.value = '';
                                }
                            });
                        }
                        function refresh() {
                            var offering = school.value;
                            show(host, function (o) {
                                return offering === '' || (o.getAttribute('data-sending') || '').split(' ').indexOf(offering) >= 0;
                            });
                            var meetsAt = host.value || offering;
                            var ownOrDistrict = function (o) {
                                var s = o.getAttribute('data-school') || '';
                                return s === '' || offering === '' || s === offering;
                            };
                            show(document.getElementById('cs-course'), ownOrDistrict);
                            show(document.getElementById('cs-term'), ownOrDistrict);
                            show(document.getElementById('cs-period'), function (o) {
                                return meetsAt === '' || o.getAttribute('data-school') === meetsAt;
                            });
                        }
                        school.addEventListener('change', refresh);
                        host.addEventListener('change', refresh);
                        refresh();
                    })();
                </script>
            @endif
        </div>
    `,
    rail = @`
        @if(canEditMaster)
            <a class="b3c-primary sx-rail-primary" href="#create-section">New Section</a>
        @endif
        <h2 class="b3c-act-head">Views</h2>
        <ul class="b3c-act-list">
            <li><a class="b3c-act-link" href="/scheduling">All sections</a></li>
            <li><a class="b3c-act-link" href="/scheduling?dayCode=A">Day A sections</a></li>
            <li><a class="b3c-act-link" href="/scheduling?dayCode=B">Day B sections</a></li>
        </ul>
    `
)
