@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.substitute.SubstitutePhase2Models.PayrollSummary
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param Long selectedSchoolId = null
@param Map<String, String> vendors
@param String vendorFilter
@param PayrollSummary summary
@param boolean canDesk
@param boolean canImport
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Substitute payroll and timecards",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Substitutes",
    heading = "Substitute payroll and timecards",
    stepper = @`<span class="b3c-list-meta">Coverage unit reconciliation and formula-safe payroll handoff CSV</span>`,
    headerActions = @`
        <a class="app-button app-button--main" href="/substitutes/payroll.csv?from=${summary.fromDate().toString()}&to=${summary.toDate().toString()}@if (selectedSchoolId != null)&schoolId=${selectedSchoolId}@endif@if (vendorFilter != null && !vendorFilter.isBlank())&vendor=${vendorFilter}@endif">Download payroll CSV</a>
    `,
    pivots = @`
        @if (canDesk)@template.layout.pivot(label = "today", href = "/substitutes")@endif
        @template.layout.pivot(label = "feedback", href = "/substitutes/feedback")
        @if (canDesk)@template.layout.pivot(label = "payroll", href = "/substitutes/payroll", current = true)@endif
        @if (canImport)@template.layout.pivot(label = "import", href = "/substitutes/import")@endif
        @if (canImport)@template.layout.pivot(label = "webhooks", href = "/substitutes/webhooks")@endif
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/substitute.css">
        <div class="sub-page sub-touch">
            @if (error != null && !error.isBlank())
                <div class="sx-problems" role="alert">${error}</div>
            @endif

            <form method="get" action="/substitutes/payroll" class="b3c-filter">
                <div class="app-field sub-filter-field">
                    <label class="app-field__label" for="pay-from">Pay period start</label>
                    <input class="app-field__input b3c-num" id="pay-from" type="date" name="from" value="${summary.fromDate().toString()}">
                </div>
                <div class="app-field sub-filter-field">
                    <label class="app-field__label" for="pay-to">Pay period end</label>
                    <input class="app-field__input b3c-num" id="pay-to" type="date" name="to" value="${summary.toDate().toString()}">
                </div>
                @if (schools.size() > 1)
                    <div class="app-field sub-filter-field">
                        <label class="app-field__label" for="pay-school">School</label>
                        <select class="app-field__select" id="pay-school" name="schoolId">
                            <option value="">All schools</option>
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${selectedSchoolId != null && sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @endif
                <div class="app-field sub-filter-field">
                    <label class="app-field__label" for="pay-vendor">Agency</label>
                    <select class="app-field__select" id="pay-vendor" name="vendor">
                        <option value="">All agencies</option>
                        @for (var v : vendors.entrySet())
                            <option value="${v.getKey()}" selected="${v.getKey().equals(vendorFilter)}">${v.getValue()}</option>
                        @endfor
                    </select>
                </div>
                <button type="submit" class="app-button app-button--standard">Apply</button>
            </form>

            <dl class="b3c-figures" aria-label="Payroll summary">
                <div>
                    <dt>Coverage assignments</dt>
                    <dd class="b3c-num">${summary.totalAssignments()}</dd>
                </div>
                <div class="sub-fig--ok">
                    <dt>Total coverage units</dt>
                    <dd class="b3c-num">${summary.totalUnits()}</dd>
                </div>
                <div>
                    <dt>Estimated hours</dt>
                    <dd class="b3c-num">${summary.totalHours()}</dd>
                </div>
                <div class="${summary.exceptionCount() > 0 ? "sub-fig--warn" : "sub-fig--ok"}">
                    <dt>Needs review</dt>
                    <dd class="b3c-num">${summary.exceptionCount()}</dd>
                </div>
            </dl>

            @if (summary.exceptionCount() > 0)
                <div class="sub-banner sub-banner--orange" role="status">
                    <p class="sub-banner__title">${summary.exceptionCount()} coverage row(s) need reconciliation review</p>
                    <p>Check missing Front Desk check-ins or unsubmitted roll-call sheets before exporting to payroll.</p>
                </div>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="sub-pay-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="sub-pay-table-title">Timecard reconciliation</h2>
                    <span class="b3c-box__meta b3c-num">${summary.fromDate().toString()} to ${summary.toDate().toString()}</span>
                </div>
                @if (summary.rows().isEmpty())
                    <p class="b3c-box__empty">No substitute coverage assignments fall within the selected pay period.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Payroll coverage table">
                        <table class="b3c-table-wide sub-stack">
                            <caption class="b3c-sr-only">Reconciled substitute coverage rows for payroll export</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Dates</th>
                                    <th scope="col">School</th>
                                    <th scope="col">Substitute</th>
                                    <th scope="col">Absent teacher</th>
                                    <th scope="col">Scope</th>
                                    <th scope="col">Units / hours</th>
                                    <th scope="col">Desk in / out</th>
                                    <th scope="col">Sheets</th>
                                    <th scope="col">Status</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var r : summary.rows())
                                    <tr>
                                        <td data-label="Dates" class="b3c-num">
                                            ${r.startsOn().toString()}@if (!r.startsOn().equals(r.endsOn())) to ${r.endsOn().toString()}@endif
                                        </td>
                                        <td data-label="School">${r.schoolName()}</td>
                                        <td data-label="Substitute">
                                            <strong data-pii-blur="true">${r.substituteName()}</strong>
                                            <div class="b3c-quiet">${r.coverageTierLabel()}</div>
                                        </td>
                                        <td data-label="Absent teacher">
                                            <span data-pii-blur="true">${r.absentTeacherName()}</span>
                                        </td>
                                        <td data-label="Scope">
                                            ${r.coverageSpanLabel()}
                                            @if (r.externalJobId() != null && !r.externalJobId().isBlank())
                                                <div class="b3c-quiet b3c-num">${r.externalVendor()} · ${r.externalJobId()}</div>
                                            @endif
                                        </td>
                                        <td data-label="Units / hours" class="b3c-num">
                                            ${r.coverageUnits()} u · ${r.estimatedHours()} h
                                        </td>
                                        <td data-label="Desk in / out" class="b3c-num">
                                            ${r.visitorCheckInLabel()} – ${r.visitorCheckOutLabel()}
                                        </td>
                                        <td data-label="Sheets" class="b3c-num">${r.attendanceSheetsSubmitted()}</td>
                                        <td data-label="Status">
                                            @if ("verified".equals(r.reconciliationStatus()))
                                                <span class="b3c-chip b3c-chip--ok">${r.reconciliationLabel()}</span>
                                            @elseif ("unfilled".equals(r.reconciliationStatus()))
                                                <span class="b3c-chip b3c-chip--alert">${r.reconciliationLabel()}</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--warn">${r.reconciliationLabel()}</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
                <p class="sub-help">Exports verified coverage units, hours, and agency job numbers only. Wage rates, deductions, and tax reporting stay in your payroll platform.</p>
            </section>
        </div>
    `
)
