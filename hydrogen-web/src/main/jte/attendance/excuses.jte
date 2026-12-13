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
    stepper = @`<span class="b3c-list-meta"><b>${excuses.size()}</b> excuse record(s)</span>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item" href="/attendance/clerk">Attendance Desk</a></li>
            <li><a class="b3c-tree-item is-active" href="/attendance/excuses" aria-current="page">Absence Excuses</a></li>
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
            <h1 class="b3c-name">Absence Excuses &amp; Sibling Batching</h1>

            @if (notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif
            @if (error != null)
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            @if (canWrite)
                <div class="b3c-sec-head">
                    <span>Submit Absence Excuse</span>
                    <span class="b3c-sec-meta">Select a student to load household siblings for single-batch submission</span>
                </div>

                <form method="get" action="/attendance/excuses" class="sx-form">
                    <div class="sx-field">
                        <label for="ex-load-student">Load Household Siblings For</label>
                        <select id="ex-load-student" name="studentId">
                            <option value="">Choose student</option>
                            @for (var st : students)
                                <option value="${st.studentId()}" selected="${selectedStudentId != null && selectedStudentId == st.studentId()}">${st.displayName()} (${st.sisId()})</option>
                            @endfor
                        </select>
                    </div>
                    <div class="sx-actions">
                        <button type="submit" class="sx-button sx-button-quiet">Load Siblings</button>
                    </div>
                </form>

                <form method="post" action="/attendance/excuses" class="sx-form">
                    @template.layout.csrf()
                    <div class="sx-field">
                        <label for="ex-student">Primary Student <span class="sx-req">(required)</span></label>
                        <select id="ex-student" name="studentId" required>
                            <option value="">Select student</option>
                            @for (var st : students)
                                <option value="${st.studentId()}" selected="${selectedStudentId != null && selectedStudentId == st.studentId()}">${st.displayName()} (${st.sisId()})</option>
                            @endfor
                        </select>
                    </div>
                    <div class="sx-field">
                        <label for="ex-start">Start Date <span class="sx-req">(required)</span></label>
                        <input id="ex-start" type="date" name="startDate" value="${today}" required>
                    </div>
                    <div class="sx-field">
                        <label for="ex-end">End Date</label>
                        <input id="ex-end" type="date" name="endDate" value="${today}">
                    </div>
                    <div class="sx-field">
                        <label for="ex-category">Reason Category</label>
                        <select id="ex-category" name="reasonCategory">
                            @for (var entry : reasonCategories.entrySet())
                                <option value="${entry.getKey()}">${entry.getValue()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="sx-field">
                        <label for="ex-by">Submitted By (Parent / Guardian)</label>
                        <input id="ex-by" type="text" name="submittedByName" maxlength="120" autocomplete="off">
                    </div>
                    <div class="sx-field sx-span">
                        <label for="ex-note">Reason Note</label>
                        <input id="ex-note" type="text" name="reasonNote" maxlength="1000" autocomplete="off">
                    </div>

                    @if (!siblings.isEmpty())
                        <fieldset class="sx-span">
                            <legend class="sx-legend">Also Apply to Household Siblings (Shared Batch)</legend>
                            @for (var sib : siblings)
                                <label>
                                    <input type="checkbox" name="siblingStudentIds" value="${sib.studentId()}">
                                    <span data-pii-blur>${sib.displayName()}</span> (<span class="b3c-num" data-pii-blur>${sib.sisId()}</span> · ${sib.schoolName()})
                                </label><br>
                            @endfor
                        </fieldset>
                    @endif

                    <div class="sx-actions">
                        <button type="submit" class="sx-button">Submit Excuse</button>
                    </div>
                </form>
            @endif

            <div class="b3c-sec-head">
                <span>Excuse Queue</span>
                <span class="b3c-sec-meta">${excuses.size()} record(s)</span>
            </div>
            @if (excuses.isEmpty())
                <p class="b3c-note">No absence excuses match the current filter.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">School</th>
                                <th scope="col">Dates</th>
                                <th scope="col">Reason</th>
                                <th scope="col">Batch</th>
                                <th scope="col">Status</th>
                                <th scope="col">Action</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var ex : excuses)
                                <tr>
                                    <td><a href="/students/${ex.studentId()}/attendance" data-pii-blur>${ex.studentName()}</a></td>
                                    <td>${ex.schoolName()}</td>
                                    <td class="b3c-num">${ex.startDate().toString()}@if (!ex.startDate().equals(ex.endDate())) – ${ex.endDate().toString()}@endif</td>
                                    <td>${ex.reasonCategoryLabel()}</td>
                                    <td>@if (ex.batchSize() > 1)<span class="b3c-flag">Sibling Batch (${ex.batchSize()})</span>@else Single@endif</td>
                                    <td>
                                        <span class="b3c-flag@if ("pending".equals(ex.status())) b3c-flag-warn@endif">${ex.status()}</span>
                                        @if (ex.appliedCode() != null) (${ex.appliedCode()})@endif
                                    </td>
                                    <td>
                                        @if ("pending".equals(ex.status()) && canWrite)
                                            <form method="post" action="/attendance/excuses/${ex.id()}/approve" class="sx-inline">
                                                @template.layout.csrf()
                                                <input type="hidden" name="applyBatch" value="false">
                                                <button type="submit" class="sx-button">Approve</button>
                                            </form>
                                            @if (ex.batchSize() > 1)
                                                <form method="post" action="/attendance/excuses/${ex.id()}/approve" class="sx-inline">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="applyBatch" value="true">
                                                    <button type="submit" class="sx-button">Approve Batch (${ex.batchSize()})</button>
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
        </div>
    `,
    rail = @`
        <a class="b3c-primary sx-rail-primary" href="/attendance/clerk">Back to Desk</a>
        <h2 class="b3c-act-head">Status Filter</h2>
        <ul class="b3c-act-list">
            <li><a class="b3c-act-link" href="/attendance/excuses">All Excuses</a></li>
            <li><a class="b3c-act-link" href="/attendance/excuses?status=pending">Pending Only</a></li>
            <li><a class="b3c-act-link" href="/attendance/excuses?status=approved">Approved</a></li>
            <li><a class="b3c-act-link" href="/attendance/excuses?status=denied">Denied</a></li>
        </ul>
    `
)
