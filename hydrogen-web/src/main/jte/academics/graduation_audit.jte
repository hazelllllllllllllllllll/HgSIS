@import java.util.List
@import org.hydrogen.domain.academics.AcademicsModels.GraduationAuditDashboard
@import org.hydrogen.domain.academics.AcademicsModels.GraduationAuditRow
@import org.hydrogen.domain.academics.AcademicsModels.MmcAreaStatus
@import org.hydrogen.domain.academics.AcademicsModels.SchoolOption
@import org.hydrogen.web.academics.AcademicsController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param GraduationAuditDashboard dashboard
@param Long filterSchoolId = null
@param String filterGradeLevel = ""
@param String filterStatus = ""
@param List<String> gradeOptions
@param String notice = null
@param String error = null
!{
    String cleanGrade = filterGradeLevel == null ? "" : filterGradeLevel.trim();
    String cleanStatus = filterStatus == null ? "" : filterStatus.trim();
    boolean isFiltered = filterSchoolId != null || !cleanGrade.isEmpty() || !cleanStatus.isEmpty();
    int studentCount = dashboard.students() != null ? dashboard.students().size() : 0;
    String offTrackTileClass = dashboard.offTrackCount() > 0 ? "ac-fig--danger" : "ac-fig--neutral";
}
@template.layout.b3c_shell(
    pageTitle = "Graduation Audit",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Academics",
    heading = "Graduation Audit",
    extraCss = extraCss,
    stepper = @`<span class="b3c-list-meta">Michigan Merit Curriculum · <b>${studentCount}</b> Audited</span>`,
    pivots = @`@template.academics.pivots(activeTab = "graduation_audit")`,
    main = @`
    <div class="ac-page">
        @if (notice != null && !notice.isBlank())
            <div class="ac-banner ac-banner--ok" role="status" data-toast>
                <div class="ac-banner__body">
                    @template.layout.icon(name = "check_circle")
                    <div>
                        <p class="ac-banner__title">${notice}</p>
                    </div>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="ac-banner ac-banner--danger" role="alert">
                <div class="ac-banner__body">
                    @template.layout.icon(name = "error")
                    <div>
                        <p class="ac-banner__title">${error}</p>
                    </div>
                </div>
            </div>
        @endif

        <dl class="b3c-figures" aria-label="Michigan Merit Curriculum graduation audit summary">
            <div class="ac-fig--ok">
                <dt>On Track</dt>
                <dd class="b3c-num">${dashboard.onTrackCount()} <small>Meeting MMC pace &amp; credits</small></dd>
            </div>
            <div class="ac-fig--warn">
                <dt>At Risk</dt>
                <dd class="b3c-num">${dashboard.atRiskCount()} <small>Missing 1–2 MMC subject areas</small></dd>
            </div>
            <div class="${offTrackTileClass}">
                <dt>Off Track</dt>
                <dd class="b3c-num">${dashboard.offTrackCount()} <small>Credit recovery or plan needed</small></dd>
            </div>
            <div class="ac-fig--indigo">
                <dt>Graduated</dt>
                <dd class="b3c-num">${dashboard.graduatedCount()} <small>Completed graduation status</small></dd>
            </div>
        </dl>

        <section class="b3c-box b3c-box--flush" aria-labelledby="ac-grad-table-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="ac-grad-table-title">@template.layout.icon(name = "fact_check")Batch Michigan Merit Curriculum (MMC) Audit</h2>
                <span class="b3c-box__meta b3c-num">${studentCount} student(s)</span>
            </div>

            <form method="get" action="/academics/graduation-audit" class="b3c-filter ac-filter" aria-label="Filter graduation audit students">
                <label class="ac-field ac-field--compact">
                    <span class="ac-field__label">School</span>
                    <select class="ac-select" name="schoolId">
                        <option value="" selected="${filterSchoolId == null}">All schools</option>
                        @if (dashboard.schools() != null)
                            @for (SchoolOption sc : dashboard.schools())
                                <option value="${sc.id()}" selected="${filterSchoolId != null && filterSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                            @endfor
                        @endif
                    </select>
                </label>
                <label class="ac-field ac-field--compact">
                    <span class="ac-field__label">Grade Level</span>
                    <select class="ac-select" name="gradeLevel">
                        <option value="" selected="${cleanGrade.isEmpty()}">All high school grades (09–12)</option>
                        @for (String gr : gradeOptions)
                            <option value="${gr}" selected="${gr.equalsIgnoreCase(cleanGrade)}">Grade ${gr}</option>
                        @endfor
                    </select>
                </label>
                <label class="ac-field ac-field--compact">
                    <span class="ac-field__label">Audit Status</span>
                    <select class="ac-select" name="status">
                        <option value="" selected="${cleanStatus.isEmpty()}">All statuses</option>
                        <option value="on_track" selected="${"on_track".equalsIgnoreCase(cleanStatus)}">On Track</option>
                        <option value="at_risk" selected="${"at_risk".equalsIgnoreCase(cleanStatus)}">At Risk</option>
                        <option value="off_track" selected="${"off_track".equalsIgnoreCase(cleanStatus)}">Off Track</option>
                        <option value="graduated" selected="${"graduated".equalsIgnoreCase(cleanStatus)}">Graduated</option>
                    </select>
                </label>
                <div class="ac-filter__actions">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "search")Filter</button>
                    @if (isFiltered)
                        <a class="app-button app-button--standard" href="/academics/graduation-audit">Clear</a>
                    @endif
                </div>
            </form>

            @if (dashboard.students() == null || dashboard.students().isEmpty())
                <p class="b3c-box__empty">No students match the selected graduation audit filters.</p>
            @else
                <div class="ac-table-scroll">
                    <table class="b3c-table ac-table" data-no-row-select>
                        <caption class="b3c-sr-only">Batch senior and high-school Michigan Merit Curriculum graduation audit</caption>
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">School / Grade</th>
                                <th scope="col">Credits &amp; GPA</th>
                                <th scope="col">MMC Status</th>
                                <th scope="col">Missing MMC Areas</th>
                                <th scope="col">Actions</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (GraduationAuditRow row : dashboard.students())
                                !{
                                    boolean hasOverride = row.counselorStatus() != null && !row.counselorStatus().isBlank();
                                    String currentOverride = hasOverride ? row.counselorStatus().trim() : "";
                                }
                                <tr>
                                    <th scope="row">
                                        <div class="ac-cell-stack">
                                            <a class="ac-link" href="/students/${row.studentId()}/record" data-pii-blur>${row.studentName()}</a>
                                            <span class="ac-cell-meta b3c-num">
                                                @if (row.localId() != null && !row.localId().isBlank())
                                                    <span data-pii-blur>${row.localId()}</span>
                                                @endif
                                                <span>Cohort ${row.cohortYear()}</span>
                                            </span>
                                        </div>
                                    </th>
                                    <td>
                                        <div class="ac-cell-stack">
                                            <span>${row.schoolName()}</span>
                                            <span class="ac-cell-meta b3c-num">Grade ${row.gradeLevel() != null ? row.gradeLevel() : "—"}</span>
                                        </div>
                                    </td>
                                    <td class="b3c-num ac-credits-cell">
                                        <div class="ac-cell-stack">
                                            <span class="ac-cell-primary">${AcademicsController.formatCredits(row.totalCreditsEarned())} / ${AcademicsController.formatCredits(row.totalCreditsRequired())} cr</span>
                                            <span class="ac-cell-meta">GPA ${AcademicsController.formatGpa(row.gpa())}</span>
                                        </div>
                                    </td>
                                    <td>
                                        <div class="ac-cell-stack">
                                            <span>
                                                <span class="b3c-chip ${AcademicsController.auditStatusChipClass(row.effectiveStatus())}">${AcademicsController.auditStatusLabel(row.effectiveStatus())}</span>
                                            </span>
                                            @if (hasOverride)
                                                <span class="ac-cell-meta">Counselor override (auto: ${AcademicsController.auditStatusLabel(row.computedStatus())})</span>
                                            @endif
                                        </div>
                                    </td>
                                    <td>
                                        <div class="ac-cell-stack">
                                            @if (row.missingAreasCount() == 0)
                                                <span class="ac-cell-meta">All MMC areas satisfied</span>
                                            @elseif (row.areaBreakdown() != null && !row.areaBreakdown().isEmpty())
                                                <div class="ac-mmc-chips">
                                                    @for (MmcAreaStatus area : row.areaBreakdown())
                                                        @if (!area.satisfied())
                                                            !{java.math.BigDecimal gap = area.requiredCredits() != null && area.earnedCredits() != null ? area.requiredCredits().subtract(area.earnedCredits()) : null;}
                                                            <span class="b3c-chip b3c-chip--warn">${area.areaLabel()}@if (gap != null && gap.signum() > 0) <span class="b3c-num">-${AcademicsController.formatCredits(gap)}</span>@endif</span>
                                                        @endif
                                                    @endfor
                                                </div>
                                            @elseif (row.missingAreasSummary() != null && !row.missingAreasSummary().isBlank())
                                                <span class="ac-cell-meta">${row.missingAreasSummary()}</span>
                                            @endif
                                            @if (row.counselorNote() != null && !row.counselorNote().isBlank())
                                                <span class="ac-cell-meta">Note: ${row.counselorNote()}</span>
                                            @endif
                                        </div>
                                    </td>
                                    <td>
                                        <div class="ac-row-actions">
                                            <a class="app-button app-button--standard" href="/students/${row.studentId()}/transcript">@template.layout.icon(name = "description")Transcript</a>
                                            <details class="ac-actions">
                                                <summary class="app-button app-button--standard ac-actions__trigger">Review @template.layout.icon(name = "expand_more")</summary>
                                                <div class="ac-actions__menu">
                                                    @if (row.areaBreakdown() != null && !row.areaBreakdown().isEmpty())
                                                        <ul class="ac-mmc-list" aria-label="MMC subject breakdown">
                                                            @for (MmcAreaStatus area : row.areaBreakdown())
                                                                <li class="ac-mmc-item ${area.satisfied() ? "ac-mmc-item--met" : "ac-mmc-item--missing"}">
                                                                    <span>${area.areaLabel()}</span>
                                                                    <span class="b3c-num">${AcademicsController.formatCredits(area.earnedCredits())} / ${AcademicsController.formatCredits(area.requiredCredits())}</span>
                                                                </li>
                                                            @endfor
                                                        </ul>
                                                    @endif
                                                    @if (dashboard.canManage())
                                                        <form method="post" action="/academics/graduation-audit/${row.studentId()}/override" class="ac-actions__form">
                                                            @template.layout.csrf()
                                                            <input type="hidden" name="cohortYear" value="${row.cohortYear()}">
                                                            @if (filterSchoolId != null)
                                                                <input type="hidden" name="filterSchoolId" value="${filterSchoolId}">
                                                            @endif
                                                            @if (!cleanGrade.isEmpty())
                                                                <input type="hidden" name="filterGradeLevel" value="${cleanGrade}">
                                                            @endif
                                                            @if (!cleanStatus.isEmpty())
                                                                <input type="hidden" name="filterStatus" value="${cleanStatus}">
                                                            @endif
                                                            <label class="ac-field">
                                                                <span class="ac-field__label">Counselor Status Override</span>
                                                                <select class="ac-select ac-select--cell" name="counselorStatus">
                                                                    <option value="" selected="${currentOverride.isEmpty()}">Use computed status (${AcademicsController.auditStatusLabel(row.computedStatus())})</option>
                                                                    <option value="on_track" selected="${"on_track".equalsIgnoreCase(currentOverride)}">On Track</option>
                                                                    <option value="at_risk" selected="${"at_risk".equalsIgnoreCase(currentOverride)}">At Risk</option>
                                                                    <option value="off_track" selected="${"off_track".equalsIgnoreCase(currentOverride)}">Off Track</option>
                                                                    <option value="graduated" selected="${"graduated".equalsIgnoreCase(currentOverride)}">Graduated</option>
                                                                </select>
                                                            </label>
                                                            <label class="ac-field">
                                                                <span class="ac-field__label">Counselor Note</span>
                                                                <textarea class="ac-textarea" name="counselorNote" maxlength="1000" placeholder="Document personal curriculum, credit recovery, or graduation verification note">${row.counselorNote() != null ? row.counselorNote() : ""}</textarea>
                                                            </label>
                                                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save Review</button>
                                                        </form>
                                                    @endif
                                                </div>
                                            </details>
                                        </div>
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
