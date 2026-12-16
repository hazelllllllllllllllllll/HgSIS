@import org.hydrogen.domain.assets.AssetModels
@import org.hydrogen.domain.assets.AssetModels.StudentAssetsTabView
@import org.hydrogen.domain.enrollment.Student
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param StudentAssetsTabView tab
@template.layout.b3c_shell(
    pageTitle = "Student record · Assets",
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    extraCss = "/css/students.css,/css/assets.css",
    stepper = @`<a class="b3c-step" href="/students/${student.id()}/record">‹ Student record</a>`,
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
            extraFlags = @`
                @if (tab.headerAlert() != null)
                    <span class="b3c-chip ${"alert".equals(tab.headerAlert().severity()) ? "b3c-chip--alert" : "b3c-chip--warn"}">${tab.headerAlert().label()}</span>
                @endif
            `,
            compact = true
        )
    `,
    pivots = @`@template.layout.student_pivots(studentId = student.id(), current = "assets")`,
    main = @`
        <div class="ast-page">
            @if (!tab.assignedNow().isEmpty())
                <dl class="b3c-figures" aria-label="Student equipment summary">
                    <div>
                        <dt>Items out</dt>
                        <dd class="b3c-num">${tab.assignedNow().size()}</dd>
                    </div>
                    <div class="${tab.hasOverdueLoaner() ? "ast-fig--warn" : "ast-fig--ok"}">
                        <dt>Loaner due</dt>
                        <dd>${tab.hasOverdueLoaner() ? "Overdue" : "On time"}</dd>
                    </div>
                    <div>
                        <dt>Open repairs</dt>
                        <dd class="b3c-num">${tab.openRepairCount()}</dd>
                    </div>
                    <div class="${tab.agreement() != null && ("signed_portal".equals(tab.agreement().aupStatus()) || "signed_paper".equals(tab.agreement().aupStatus())) ? "ast-fig--ok" : "ast-fig--warn"}">
                        <dt>Agreement</dt>
                        <dd>${tab.agreement() != null && ("signed_portal".equals(tab.agreement().aupStatus()) || "signed_paper".equals(tab.agreement().aupStatus())) ? "Signed" : "Pending"}</dd>
                    </div>
                </dl>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="stu-ast-now-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="stu-ast-now-title">Devices and equipment</h2>
                    <span class="b3c-box__meta">${tab.schoolYearName()} · assigned now</span>
                </div>
                @if (tab.assignedNow().isEmpty())
                    <p class="b3c-box__empty">No district devices or equipment are currently checked out to this student.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Assigned equipment">
                        <table class="b3c-table-wide ast-stack">
                            <caption class="b3c-sr-only">Assigned district devices and equipment</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Asset tag</th>
                                    <th scope="col">Model</th>
                                    <th scope="col">Kind</th>
                                    <th scope="col">Out since</th>
                                    <th scope="col">Due</th>
                                    <th scope="col">Accessories</th>
                                    <th scope="col">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var item : tab.assignedNow())
                                    <tr>
                                        <td data-label="Asset tag" class="b3c-num">${item.assetTag()}</td>
                                        <td data-label="Model">${item.modelDisplay()}</td>
                                        <td data-label="Kind">${AssetModels.assignmentKindLabel(item.assignmentKind())}</td>
                                        <td data-label="Out since" class="b3c-num">${item.checkedOutAt() != null ? item.checkedOutAt().toString().substring(0, 10) : "-"}</td>
                                        <td data-label="Due" class="b3c-num">${item.dueOn() != null ? item.dueOn().toString() : "End of year"}</td>
                                        <td data-label="Accessories">${item.chargerIssued() ? "Charger" : "None"}${item.caseIssued() ? " · Case" : ""}</td>
                                        <td data-label="Actions" class="b3c-table-wide__actions">
                                            <a class="app-button app-button--text" href="/assets/assignments/${item.assignmentId()}/receipt/pdf">Receipt (PDF)</a>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="stu-ast-rep-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="stu-ast-rep-title">Repairs and assessments</h2>
                    <span class="b3c-box__meta">Parent-safe summary</span>
                </div>
                @if (tab.repairs().isEmpty() && tab.assessments().isEmpty())
                    <p class="b3c-box__empty">No repair tickets or damage assessments recorded.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Repairs and assessments">
                        <table class="b3c-table-wide ast-stack">
                            <caption class="b3c-sr-only">Repairs and damage assessments</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Asset tag</th>
                                    <th scope="col">Model</th>
                                    <th scope="col">Reason</th>
                                    <th scope="col">Coverage</th>
                                    <th scope="col">Billable</th>
                                    <th scope="col">Status</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var a : tab.assessments())
                                    <tr>
                                        <td data-label="Asset tag" class="b3c-num">${a.assetTag()}</td>
                                        <td data-label="Model">${a.modelDisplay()}</td>
                                        <td data-label="Reason">${AssetModels.damageCodeLabel(a.assessmentReason())}</td>
                                        <td data-label="Coverage">${AssetModels.coverageLabel(a.coverageType())}</td>
                                        <td data-label="Billable" class="b3c-table-wide__num b3c-num">${AssetModels.formatCents(a.billableAmountCents())}</td>
                                        <td data-label="Status"><span class="b3c-chip">${AssetModels.feeSyncLabel(a.feeSyncStatus())}</span></td>
                                    </tr>
                                @endfor
                                @for (var r : tab.repairs())
                                    <tr>
                                        <td data-label="Asset tag" class="b3c-num">${r.assetTag()}</td>
                                        <td data-label="Model">${r.modelDisplay()}</td>
                                        <td data-label="Reason">${AssetModels.damageCodeLabel(r.damageCode())} (${r.ticketNumber()})</td>
                                        <td data-label="Coverage">${r.swapLoanerTag() != null ? "Loaner " + r.swapLoanerTag() : "Repair ticket"}</td>
                                        <td data-label="Billable" class="b3c-table-wide__num b3c-num">-</td>
                                        <td data-label="Status"><span class="b3c-chip">${r.status() == null || r.status().isBlank() ? "" : Character.toUpperCase(r.status().charAt(0)) + r.status().substring(1).replace('_', ' ')}</span></td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box" aria-label="Custody history">
                <details class="b3c-details">
                    <summary>Custody history (<span class="b3c-num">${tab.custodyHistory().size()}</span> ${tab.custodyHistory().size() == 1 ? "event" : "events"})</summary>
                    <div class="b3c-details__body">
                    @if (tab.custodyHistory().isEmpty())
                        <p class="b3c-box__empty">No custody events recorded for this student.</p>
                    @else
                        <ol class="ast-timeline">
                            @for (var ev : tab.custodyHistory())
                                <li>
                                    <div class="ast-timeline__head">
                                        <strong class="b3c-num">${ev.assetTag()}</strong>
                                        <span>${ev.eventType() == null || ev.eventType().isBlank() ? "" : Character.toUpperCase(ev.eventType().charAt(0)) + ev.eventType().substring(1).replace('_', ' ')}</span>
                                        <span class="b3c-num b3c-quiet">${ev.occurredAt() != null ? ev.occurredAt().toString().substring(0, 10) : ""}</span>
                                    </div>
                                    <p class="ast-timeline__detail">${ev.summary() != null ? ev.summary() : ""}</p>
                                </li>
                            @endfor
                        </ol>
                    @endif
                    </div>
                </details>
            </section>
        </div>
    `
)
