@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.preenrollment.PreEnrollmentModels.PacketCounts
@import org.hydrogen.domain.preenrollment.PreEnrollmentModels.PacketSummary
@import org.hydrogen.domain.preenrollment.PreEnrollmentTaxonomy
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<PacketSummary> packets
@param PacketCounts counts
@param List<SchoolOption> schools
@param Long selectedSchoolId
@param String selectedStatus
@param String notice
@param String error
@template.layout.b3c_shell(
    pageTitle = "Pre-Enrollment",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Pre-Enrollment",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${packets.size()}</b> packets</span>`,
    heading = "Pre-enrollment",
    headerActions = @`
        <a class="app-button app-button--main" href="/pre-enrollment/new">@template.layout.icon(name = "add")New packet</a>
    `,
    pivots = @`
        @template.layout.pivot(label = "All packets", href = "/pre-enrollment", current = selectedStatus == null || selectedStatus.isEmpty())
        @template.layout.pivot(label = "Submitted", href = "/pre-enrollment?status=submitted", current = "submitted".equals(selectedStatus))
        @template.layout.pivot(label = "Info requested", href = "/pre-enrollment?status=info_requested", current = "info_requested".equals(selectedStatus))
        @template.layout.pivot(label = "Draft", href = "/pre-enrollment?status=draft", current = "draft".equals(selectedStatus))
        @template.layout.pivot(label = "Enrolled", href = "/pre-enrollment?status=enrolled", current = "enrolled".equals(selectedStatus))
        @template.layout.pivot(label = "Denied", href = "/pre-enrollment?status=denied", current = "denied".equals(selectedStatus))
    `,
    main = @`
        <link rel="stylesheet" href="/css/preenrollment.css">
        @if(notice != null && !notice.isBlank())
            <div class="pe-banner pe-banner--ok" role="status">${notice}</div>
        @endif
        @if(error != null && !error.isBlank())
            <div class="pe-banner pe-banner--danger" role="alert">${error}</div>
        @endif

        <div class="pe-kpi-row" aria-label="Pre-enrollment counts">
            <div class="pe-kpi">
                <div class="pe-kpi__label">Awaiting review</div>
                <div class="pe-kpi__value b3c-num">${counts.submitted()}</div>
            </div>
            <div class="pe-kpi pe-kpi--warn">
                <div class="pe-kpi__label">Info requested</div>
                <div class="pe-kpi__value b3c-num">${counts.infoRequested()}</div>
            </div>
            <div class="pe-kpi">
                <div class="pe-kpi__label">Draft packets</div>
                <div class="pe-kpi__value b3c-num">${counts.draft()}</div>
            </div>
            <div class="pe-kpi pe-kpi--ok">
                <div class="pe-kpi__label">Enrolled</div>
                <div class="pe-kpi__value b3c-num">${counts.enrolled()}</div>
            </div>
        </div>

        @if(schools.size() > 1)
            <form class="b3c-filter" method="get" action="/pre-enrollment" role="search" aria-label="Filter pre-enrollment queue">
                <input type="hidden" name="status" value="${selectedStatus}">
                <div class="pe-field">
                    <label for="pe-school">School</label>
                    <select id="pe-school" name="schoolId">
                        <option value="">All accessible schools</option>
                        @for(var s : schools)
                            <option value="${s.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == s.id()}">${s.name()}</option>
                        @endfor
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Filter</button>
            </form>
        @endif

        @if(packets.isEmpty())
            <p class="b3c-note">No registration packets match this filter.</p>
        @else
            <section class="b3c-box b3c-box--flush" aria-labelledby="pe-queue-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pe-queue-title">Registration queue</h2>
                    <span class="b3c-box__meta">${schoolName}</span>
                </div>
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Pre-enrollment registration packets</caption>
                        <thead>
                            <tr>
                                <th scope="col">Packet</th>
                                <th scope="col">Student</th>
                                <th scope="col">School</th>
                                <th scope="col">Grade</th>
                                <th scope="col">Entry date</th>
                                <th scope="col">Checklist</th>
                                <th scope="col">Status</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for(var p : packets)
                                <tr>
                                    <td class="b3c-num"><a href="/pre-enrollment/${p.id()}">${p.packetNumber()}</a></td>
                                    <td><span data-pii-blur>${p.studentDisplayName()}</span></td>
                                    <td>${p.schoolName()}</td>
                                    <td class="b3c-num">${p.gradeLevel()}</td>
                                    <td class="b3c-num">${p.requestedEntryDate().toString()}</td>
                                    <td class="b3c-num">${p.checklistReady()}/${p.checklistTotal()}@if(p.requiredMissingCount() > 0 && !"enrolled".equals(p.status())) (${p.requiredMissingCount()} req. missing)@endif</td>
                                    <td>
                                        <span class="pe-badge pe-badge--${p.status()}">${PreEnrollmentTaxonomy.packetStatusLabel(p.status())}</span>
                                        @if(p.promotedStudentId() != null)
                                            <a class="pe-sis-link" href="/students/${p.promotedStudentId()}/record">SIS <span class="b3c-num" data-pii-blur>${p.promotedSisId()}</span></a>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            </section>
        @endif
    `
)
