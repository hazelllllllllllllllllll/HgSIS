@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.attendance.AttendanceCode
@import org.hydrogen.domain.attendance.AttendanceQueryService.AbsenceExcuseView
@import org.hydrogen.domain.attendance.AttendanceQueryService.ClerkStudentOption
@import org.hydrogen.domain.attendance.AttendanceQueryService.SchoolSummary
@import org.hydrogen.domain.attendance.ReviewAbsenceExcuseService.HouseholdSibling
@param String districtName
@param String schoolScopeName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolSummary> schools
@param Long schoolFilter
@param String statusFilter
@param boolean canWrite
@param List<AttendanceCode> allCodes
@param List<AbsenceExcuseView> excuses
@param List<ClerkStudentOption> students
@param Long selectedStudentId
@param List<HouseholdSibling> siblings
@param Map<String, String> reasonCategories
@param String today
@param String notice
@param String error
@template.layout.b3c_shell(
    pageTitle = "Absence Excuses",
    districtName = districtName,
    schoolName = schoolScopeName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Attendance",
    heading = "Absence excuses",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${excuses.size()}</b> excuse record(s)</span>`,
    pivots = @`
        @template.layout.pivot(label = "Today", href = "/attendance/clerk")
        @template.layout.pivot(label = "Bulk entry", href = "/attendance/clerk/bulk")
        @template.layout.pivot(label = "Excuses", href = "/attendance/excuses", current = true)
        @template.layout.pivot(label = "Truancy", href = "/attendance/truancy")
    `,
    extraCss = "/css/students.css",
    main = @`
        <div class="sx-page">
            @if (notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif
            @if (error != null)
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            @if (canWrite)
                <section class="b3c-box" aria-labelledby="submit-excuse-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="submit-excuse-title">Submit absence excuse</h2>
                        <span class="b3c-box__meta">Select a student to load household siblings for single-batch submission</span>
                    </div>

                    <form method="get" action="/attendance/excuses" class="sx-form">
                        <div class="sx-field">
                            <label for="ex-load-student">Load household siblings for</label>
                            <select id="ex-load-student" name="studentId">
                                <option value="">Choose student</option>
                                @for (var st : students)
                                    <option value="${st.studentId()}" selected="${selectedStudentId != null && selectedStudentId == st.studentId()}">${st.displayName()} (${st.sisId()})</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-actions">
                            <button type="submit" class="sx-button sx-button-quiet">Load siblings</button>
                        </div>
                    </form>

                    <form method="post" action="/attendance/excuses" class="sx-form">
                        @template.layout.csrf()
                        <div class="sx-field">
                            <label for="ex-student">Primary student <span class="sx-req">(required)</span></label>
                            <select id="ex-student" name="studentId" required>
                                <option value="">Select student</option>
                                @for (var st : students)
                                    <option value="${st.studentId()}" selected="${selectedStudentId != null && selectedStudentId == st.studentId()}">${st.displayName()} (${st.sisId()})</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="ex-start">Start date <span class="sx-req">(required)</span></label>
                            <input id="ex-start" type="date" name="startDate" value="${today}" required>
                        </div>
                        <div class="sx-field">
                            <label for="ex-end">End date</label>
                            <input id="ex-end" type="date" name="endDate" value="${today}">
                        </div>
                        <div class="sx-field">
                            <label for="ex-category">Reason category</label>
                            <select id="ex-category" name="reasonCategory">
                                @for (var entry : reasonCategories.entrySet())
                                    <option value="${entry.getKey()}">${entry.getValue()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="ex-by">Submitted by (parent or guardian)</label>
                            <input id="ex-by" type="text" name="submittedByName" maxlength="120" autocomplete="off">
                        </div>
                        <div class="sx-field sx-span">
                            <label for="ex-note">Reason note</label>
                            <input id="ex-note" type="text" name="reasonNote" maxlength="1000" autocomplete="off">
                        </div>

                        @if (!siblings.isEmpty())
                            <fieldset class="sx-span">
                                <legend class="sx-legend">Also apply to household siblings (shared batch)</legend>
                                @for (var sib : siblings)
                                    <label>
                                        <input type="checkbox" name="siblingStudentIds" value="${sib.studentId()}">
                                        <span data-pii-blur>${sib.displayName()}</span> (<span class="b3c-num" data-pii-blur>${sib.sisId()}</span> · ${sib.schoolName()})
                                    </label><br>
                                @endfor
                            </fieldset>
                        @endif

                        <div class="sx-actions">
                            <button type="submit" class="sx-button">Submit excuse</button>
                        </div>
                    </form>
                </section>
            @endif

            <nav class="sis-queue-links b3c-filter-links" aria-label="Excuse status">
                <a class="sis-queue-link" href="/attendance/excuses" aria-current="${statusFilter == null || statusFilter.isEmpty() ? "page" : null}">All</a>
                <a class="sis-queue-link" href="/attendance/excuses?status=pending" aria-current="${"pending".equals(statusFilter) ? "page" : null}">Pending</a>
                <a class="sis-queue-link" href="/attendance/excuses?status=approved" aria-current="${"approved".equals(statusFilter) ? "page" : null}">Approved</a>
                <a class="sis-queue-link" href="/attendance/excuses?status=denied" aria-current="${"denied".equals(statusFilter) ? "page" : null}">Denied</a>
            </nav>
            <section class="b3c-box b3c-box--flush" aria-labelledby="queue-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="queue-title">Excuse queue</h2><span class="b3c-box__meta"><span class="b3c-num">${excuses.size()}</span> record(s)</span></div>
                @if (excuses.isEmpty())
                    <p class="b3c-box__empty">No absence excuses match the current filter.</p>
                @else
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Excuse queue</caption>
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">School</th>
                                <th scope="col">Dates</th>
                                <th scope="col">Reason</th>
                                <th scope="col">Batch</th>
                                <th scope="col">Status</th>
                                <th scope="col" class="b3c-table-wide__actions">Action</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var ex : excuses)
                                <tr>
                                    <td class="admin-list__name"><a href="/students/${ex.studentId()}/attendance" data-pii-blur>${ex.studentName()}</a></td>
                                    <td>${ex.schoolName()}</td>
                                    <td class="b3c-num">${ex.startDate().toString()}@if (!ex.startDate().equals(ex.endDate())) – ${ex.endDate().toString()}@endif</td>
                                    <td>${ex.reasonCategoryLabel()}</td>
                                    <td>@if (ex.batchSize() > 1)<span class="b3c-chip b3c-chip--info">Sibling Batch (<span class="b3c-num">${ex.batchSize()}</span>)</span>@else Single@endif</td>
                                    <td>
                                        <span class="b3c-chip ${"pending".equals(ex.status()) ? "b3c-chip--warn" : "approved".equals(ex.status()) ? "b3c-chip--ok" : ""}">${ex.status()}</span>
                                        @if (ex.appliedCode() != null) (${ex.appliedCode()})@endif
                                    </td>
                                    <td class="b3c-table-wide__actions">
                                        @if ("pending".equals(ex.status()) && canWrite)
                                            <form method="post" action="/attendance/excuses/${ex.id()}/approve" class="sx-inline">
                                                @template.layout.csrf()
                                                <input type="hidden" name="applyBatch" value="false">
                                                <button type="submit" class="sx-button sx-button-quiet">Approve</button>
                                            </form>
                                            @if (ex.batchSize() > 1)
                                                <form method="post" action="/attendance/excuses/${ex.id()}/approve" class="sx-inline">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="applyBatch" value="true">
                                                    <button type="submit" class="sx-button sx-button-quiet">Approve batch (${ex.batchSize()})</button>
                                                </form>
                                            @endif
                                            <form method="post" action="/attendance/excuses/${ex.id()}/deny" class="sx-inline">
                                                @template.layout.csrf()
                                                <button type="submit" class="sx-button sx-button-quiet">Deny</button>
                                            </form>
                                        @elseif (ex.reviewedByName() != null)
                                            <span class="sx-hint">Reviewed by ${ex.reviewedByName()}</span>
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
