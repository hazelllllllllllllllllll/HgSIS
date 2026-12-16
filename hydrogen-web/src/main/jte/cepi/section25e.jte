@import java.util.List
@import org.hydrogen.domain.cepi.CepiWorkbenchModels.CepiDashboardSnapshot
@import org.hydrogen.domain.cepi.CepiWorkbenchModels.Section25eClaimView
@import org.hydrogen.web.cepi.CepiWorkbenchController
@import org.hydrogen.web.cepi.CepiWorkbenchController.StudentPickerOption
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param CepiDashboardSnapshot snapshot
@param List<Section25eClaimView> claims
@param List<StudentPickerOption> students
@param String notice = null
@param String error = null

@template.layout.b3c_shell(
    pageTitle = "CEPI Section 25e Claims",
    districtName = districtName,
    schoolName = CepiWorkbenchController.schoolContextLabel(snapshot),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "CEPI State Reporting",
    heading = "Section 25e Mid-Year Transfer Claims",
    extraCss = extraCss,
    stepper = @``,
    pivots = @`@template.cepi.pivots(activeTab = "section25e")`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/state-reporting/cepi">@template.layout.icon(name = "arrow_back")Collections &amp; XML</a>
        @if (snapshot.canManage())
            <a class="app-button app-button--main" href="#new-sec25e-claim">@template.layout.icon(name = "add")New Section 25e Claim</a>
        @endif
    `,
    main = @`
    <div class="cepi-page">
        @if (notice != null && !notice.isBlank())
            <div class="cepi-banner cepi-banner--ok" role="status" data-toast>
                <div class="cepi-banner__body">
                    @template.layout.icon(name = "check")
                    <div>
                        <p class="cepi-banner__title">${notice}</p>
                    </div>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="cepi-banner cepi-banner--danger" role="alert">
                <div class="cepi-banner__body">
                    @template.layout.icon(name = "warning")
                    <div>
                        <p class="cepi-banner__title">${error}</p>
                    </div>
                </div>
            </div>
        @endif

        @if (snapshot.canManage())
            <section class="b3c-box" id="new-sec25e-claim" aria-labelledby="cepi-sec25e-create-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cepi-sec25e-create-title">New Section 25e Mid-Year Transfer Claim</h2>
                    <span class="b3c-box__meta">MCL 388.1625e FTE adjustment between Fall and Spring count dates</span>
                </div>
                <form method="post" action="/state-reporting/cepi/section-25e" class="cepi-stack">
                    @template.layout.csrf()
                    <div class="cepi-form-grid cepi-form-grid--3">
                        <div class="cepi-field" data-student-picker data-picker-placeholder="Search by student name or Local ID">
                            <label class="cepi-field__label" for="sec25e-student">Student</label>
                            <select class="cepi-select" id="sec25e-student" name="studentId" required data-pii-blur>
                                <option value="">Choose a student</option>
                                @for (StudentPickerOption st : students)
                                    <option value="${st.studentId()}" data-school-id="${st.schoolId()}">${st.displayName()} · ${st.localId()}@if (st.gradeLevel() != null && !st.gradeLevel().isBlank()) · Gr ${st.gradeLevel()}@endif</option>
                                @endfor
                            </select>
                        </div>
                        <label class="cepi-field">
                            <span class="cepi-field__label">Prior District EEM Code</span>
                            <input class="cepi-input" type="text" name="priorDistrictCode" required maxlength="16" placeholder="e.g. 82010">
                            <span class="cepi-field__hint">5-digit Michigan EEM district code of the prior reporting district.</span>
                        </label>
                        <label class="cepi-field">
                            <span class="cepi-field__label">Prior District Name (optional)</span>
                            <input class="cepi-input" type="text" name="priorDistrictName" maxlength="160" placeholder="e.g. Lakeshore Public Schools">
                        </label>
                        <label class="cepi-field">
                            <span class="cepi-field__label">First Date of Attendance / Enrollment</span>
                            <input class="cepi-input" type="date" name="enrollmentDate" required>
                        </label>
                        <label class="cepi-field">
                            <span class="cepi-field__label">Claimed FTE</span>
                            <input class="cepi-input" type="number" name="claimedFte" required step="0.01" min="0.01" max="1.00" value="1.00">
                            <span class="cepi-field__hint">Enter decimal FTE between 0.01 and 1.00.</span>
                        </label>
                        <label class="cepi-field">
                            <span class="cepi-field__label">Documentation Notes (optional)</span>
                            <input class="cepi-input" type="text" name="notes" maxlength="300" placeholder="e.g. Residency verified and SRM transfer submitted">
                        </label>
                    </div>
                    <div class="cepi-form-actions">
                        <span class="cepi-field__hint">Claims track mid-year transfer FTE through submission, ISD pupil accounting review, and CEPI approval.</span>
                        <div class="cepi-form-actions__group">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Create Section 25e Claim</button>
                        </div>
                    </div>
                </form>
            </section>
        @endif

        <section class="b3c-box b3c-box--flush" aria-labelledby="cepi-sec25e-table-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="cepi-sec25e-table-title">Active &amp; Historical Section 25e Claims</h2>
                <span class="b3c-box__meta b3c-num">${claims != null ? claims.size() : 0} claims</span>
            </div>

            @if (claims == null || claims.isEmpty())
                <p class="b3c-box__empty">No Section 25e mid-year transfer claims recorded for the current school year.</p>
            @else
                <div class="cepi-table-scroll">
                    <table class="b3c-table-wide cepi-table" data-no-row-select>
                        <caption class="b3c-sr-only">Section 25e mid-year transfer claims</caption>
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">Local ID &amp; UIC</th>
                                <th scope="col">Prior District</th>
                                <th scope="col">Enrollment Date</th>
                                <th scope="col">Claimed FTE</th>
                                <th scope="col">Status</th>
                                <th scope="col" class="b3c-table-wide__actions">Actions</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (Section25eClaimView claim : claims)
                                !{
                                    String stLower = claim.status() == null ? "" : claim.status().trim().toLowerCase(java.util.Locale.ROOT);
                                    String statusChip = switch (stLower) {
                                        case "approved" -> "b3c-chip--ok";
                                        case "submitted" -> "b3c-chip--info";
                                        case "denied" -> "b3c-chip--alert";
                                        case "withdrawn" -> "";
                                        default -> "b3c-chip--warn";
                                    };
                                }
                                <tr>
                                    <th scope="row">
                                        <div class="cepi-cell-stack">
                                            <a class="cepi-link" href="/students/${claim.studentId()}" data-pii-blur>${claim.studentName()}</a>
                                            @if (claim.notes() != null && !claim.notes().isBlank())
                                                <span class="cepi-cell-meta">${claim.notes()}</span>
                                            @endif
                                        </div>
                                    </th>
                                    <td>
                                        <div class="cepi-cell-stack">
                                            <code class="cepi-code b3c-num" data-pii-blur>${claim.localId() != null ? claim.localId() : "—"}</code>
                                            <span class="cepi-cell-meta" data-pii-blur>UIC: ${claim.uic() != null && !claim.uic().isBlank() ? claim.uic() : "Missing"}</span>
                                        </div>
                                    </td>
                                    <td>
                                        <div class="cepi-cell-stack">
                                            <code class="cepi-code b3c-num">${claim.priorDistrictCode()}</code>
                                            @if (claim.priorDistrictName() != null && !claim.priorDistrictName().isBlank())
                                                <span class="cepi-cell-meta">${claim.priorDistrictName()}</span>
                                            @endif
                                        </div>
                                    </td>
                                    <td class="b3c-num">${CepiWorkbenchController.formatDate(claim.enrollmentDate())}</td>
                                    <td class="b3c-num">${CepiWorkbenchController.formatFte(claim.claimedFte())}</td>
                                    <td>
                                        <span class="b3c-chip ${statusChip}">${CepiWorkbenchController.formatStatusLabel(claim.status())}</span>
                                    </td>
                                    <td class="b3c-table-wide__actions">
                                        @if (snapshot.canManage())
                                            <details class="cepi-actions">
                                                <summary class="app-button app-button--standard cepi-actions__trigger">Update Status @template.layout.icon(name = "expand_more")</summary>
                                                <div class="cepi-actions__menu">
                                                    <form method="post" action="/state-reporting/cepi/section-25e/${claim.id()}/status" class="cepi-actions__form">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="status" value="submitted">
                                                        <button type="submit" class="cepi-actions__item cepi-actions__item--main">@template.layout.icon(name = "send")Mark Submitted</button>
                                                    </form>
                                                    <form method="post" action="/state-reporting/cepi/section-25e/${claim.id()}/status" class="cepi-actions__form">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="status" value="approved">
                                                        <button type="submit" class="cepi-actions__item cepi-actions__item--main">@template.layout.icon(name = "check")Mark Approved</button>
                                                    </form>
                                                    <div class="cepi-actions__sep" role="separator"></div>
                                                    <form method="post" action="/state-reporting/cepi/section-25e/${claim.id()}/status" class="cepi-actions__form">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="status" value="denied">
                                                        <button type="submit" class="cepi-actions__item cepi-actions__item--danger">@template.layout.icon(name = "block")Mark Denied</button>
                                                    </form>
                                                    <form method="post" action="/state-reporting/cepi/section-25e/${claim.id()}/status" class="cepi-actions__form">
                                                        @template.layout.csrf()
                                                        <input type="hidden" name="status" value="withdrawn">
                                                        <button type="submit" class="cepi-actions__item">@template.layout.icon(name = "cancel")Withdraw Claim</button>
                                                    </form>
                                                </div>
                                            </details>
                                        @else
                                            <span class="b3c-quiet">Read-only</span>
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
