@import java.util.List
@import org.hydrogen.domain.enrollment.Student
@import org.hydrogen.domain.fees.FeeAccessService.StudentFeeAccess
@import org.hydrogen.domain.fees.FeeModels
@import org.hydrogen.domain.fees.FeeModels.*
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param StudentFeeAccess stuAccess
@param StudentAccountSummary summary
@param List<StudentObligation> obligations
@param List<LedgerTransaction> ledgerTxns
@param List<HouseholdMemberBalance> household
@param List<CatalogItem> activeCatalog
@param String notice
@param String error
@template.layout.b3c_shell(
    pageTitle = "Fees · Student",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    stepper = @`<span class="b3c-list-meta">Student fees · <b>${schoolName}</b></span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/students/${student.id()}/fees/statement.pdf">Download statement (PDF)</a>
        @if (stuAccess.canCollectDesk())
            <a class="app-button app-button--main" href="/fees/desk?student=${student.id()}">Collect at desk</a>
        @endif
    `,
    recordHeader = @`@template.layout.student_header(
        displayName = student.displayName(),
        generationCode = student.generationCode(),
        preferredName = student.preferredFirstName(),
        sisId = student.sisId(),
        stateId = student.stateStudentId(),
        gradeLevel = student.gradeLevel(),
        schoolName = student.schoolName(),
        status = student.status(),
        statusLabel = student.statusLabel(),
        extraFlags = @`@if (summary.currentBalance().signum() > 0)<span class="b3c-chip b3c-chip--warn">Balance due <span class="b3c-num">${FeeModels.formatUsd(summary.currentBalance())}</span></span>@endif`
    )`,
    pivots = @`@template.layout.student_pivots(studentId = student.id(), current = "fees")`,
    main = @`
        <link rel="stylesheet" href="/css/fees.css">
        <div class="fee-page">
            @if (notice != null && !notice.isBlank())
                <div class="fee-banner fee-banner--ok" role="status"><p class="fee-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="fee-banner fee-banner--danger" role="alert"><p class="fee-banner__title">${error}</p></div>
            @endif

            <dl class="b3c-figures" aria-label="Student fee summary">
                <div class="${summary.currentBalance().signum() > 0 ? "fee-fig--warn" : "fee-fig--ok"}">
                    <dt>Current balance</dt>
                    <dd class="b3c-num">${FeeModels.formatUsd(summary.currentBalance())}</dd>
                </div>
                <div>
                    <dt>Charged this year</dt>
                    <dd class="b3c-num">${FeeModels.formatUsd(summary.chargedThisYear())}</dd>
                </div>
                <div>
                    <dt>Paid this year</dt>
                    <dd class="b3c-num">${FeeModels.formatUsd(summary.paidThisYear())}</dd>
                </div>
                <div>
                    <dt>Adjustments this year</dt>
                    <dd class="b3c-num">${FeeModels.formatUsd(summary.adjustmentsThisYear())}</dd>
                </div>
            </dl>

            <div class="b3c-cols">
                <div class="fee-page">
                    <section class="b3c-box b3c-box--flush">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title">Open obligations</h2>
                            <span class="b3c-box__meta"><span class="b3c-num">${obligations.size()}</span> total items</span>
                        </div>
                        @if (obligations.isEmpty())
                            <p class="b3c-box__empty">No fee obligations recorded for this student.</p>
                        @else
                            <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Student obligations">
                                <table class="b3c-table-wide fee-stack">
                                    <thead>
                                    <tr>
                                        <th>Item</th>
                                        <th>Due</th>
                                        <th>Charged</th>
                                        <th>Paid / adjusted</th>
                                        <th>Open</th>
                                        <th>Status</th>
                                        <th>Actions</th>
                                    </tr>
                                    </thead>
                                    <tbody>
                                    @for (var ob : obligations)
                                        <tr>
                                            <td data-label="Item">
                                                ${ob.description()}
                                                <span class="b3c-quiet"> · Fund <span class="b3c-num">${ob.fundCode()}</span></span>
                                                @if (ob.assetTag() != null && !ob.assetTag().isBlank())
                                                    <span class="b3c-quiet"> · Tag <span class="b3c-num">${ob.assetTag()}</span></span>
                                                @endif
                                                @if (ob.itemReference() != null && !ob.itemReference().isBlank())
                                                    <span class="b3c-quiet"> · Ref <span class="b3c-num">${ob.itemReference()}</span></span>
                                                @endif
                                            </td>
                                            <td data-label="Due" class="b3c-num">${ob.dueOn() != null ? ob.dueOn().toString() : "—"}</td>
                                            <td data-label="Charged" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(ob.assessedAmount())}</td>
                                            <td data-label="Paid / adjusted" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(ob.paidAndAdjusted())}</td>
                                            <td data-label="Open" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(ob.remainingBalance())}</td>
                                            <td data-label="Status"><span class="b3c-chip">${ob.status()}</span></td>
                                            <td data-label="Actions" class="b3c-table-wide__actions">
                                                @if (ob.isOpen() && stuAccess.canCollectDesk())
                                                    <a class="app-button app-button--text" href="/fees/desk?student=${student.id()}">Collect at desk</a>
                                                @endif
                                                @if (ob.isOpen() && ob.isLibraryFine() && (stuAccess.canAssessCharges() || stuAccess.canVoidRefundAdjust()))
                                                    <form class="fee-inline-form" method="post" action="/students/${student.id()}/fees/obligations/${ob.id()}/item-returned">
                                                        @template.layout.csrf()
                                                        <button type="submit" class="app-button app-button--text">Item returned</button>
                                                    </form>
                                                @endif
                                            </td>
                                        </tr>
                                    @endfor
                                    </tbody>
                                </table>
                            </div>
                        @endif
                    </section>

                    <section class="b3c-box b3c-box--flush">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title">Ledger</h2>
                            <span class="b3c-box__meta">Append-only financial history</span>
                        </div>
                        @if (ledgerTxns.isEmpty())
                            <p class="b3c-box__empty">No ledger transactions recorded yet.</p>
                        @else
                            <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Student ledger">
                                <table class="b3c-table-wide fee-stack">
                                    <thead>
                                    <tr>
                                        <th>Type</th>
                                        <th>Description</th>
                                        <th>Amount</th>
                                        <th>Balance</th>
                                        <th>Receipt</th>
                                    </tr>
                                    </thead>
                                    <tbody>
                                    @for (var t : ledgerTxns)
                                        <tr>
                                            <td data-label="Type"><span class="b3c-chip">${t.txnType()}</span></td>
                                            <td data-label="Description">${t.memo()}</td>
                                            <td data-label="Amount" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(t.signedAmount())}</td>
                                            <td data-label="Balance" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(t.balanceAfter())}</td>
                                            <td data-label="Receipt" class="b3c-table-wide__actions">
                                                @if (t.receiptId() != null)
                                                    <a class="app-button app-button--text" href="/fees/receipts/${t.receiptId()}/pdf">PDF</a>
                                                @else
                                                    <span class="b3c-quiet">—</span>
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

                <div class="fee-page">
                    <section class="b3c-box">
                        <div class="b3c-box__head"><h2 class="b3c-box__title">Household</h2></div>
                        <ul class="fee-list">
                            @for (var m : household)
                                <li>
                                    <a href="/students/${m.studentId()}/fees" data-pii-blur="true">${m.displayName()}</a>
                                    <span class="b3c-num">${FeeModels.formatUsd(m.openBalance())}</span>
                                    <p class="fee-list__sub b3c-quiet">Grade ${m.gradeLevel() != null ? m.gradeLevel() : "—"} · ${m.schoolName()}</p>
                                </li>
                            @endfor
                        </ul>
                        @if (stuAccess.canCollectDesk())
                            <div class="fee-form-actions">
                                <a class="app-button app-button--standard" href="/fees/desk?student=${student.id()}">Check out household at desk</a>
                            </div>
                        @endif
                    </section>

                    @if (stuAccess.canAssessCharges() && !activeCatalog.isEmpty())
                        <section class="b3c-box">
                            <div class="b3c-box__head"><h2 class="b3c-box__title">Assess fee or fine</h2></div>
                            <form method="post" action="/fees/desk/quick-assess">
                                @template.layout.csrf()
                                <input type="hidden" name="studentId" value="${student.id()}">
                                <input type="hidden" name="returnTo" value="student">
                                <div class="app-field">
                                    <label class="app-field__label" for="stu-cat">Catalog item</label>
                                    <select class="app-field__select" id="stu-cat" name="feeCatalogId" required>
                                        @for (var c : activeCatalog)
                                            <option value="${c.id()}">${c.title()} (${FeeModels.formatUsd(c.defaultAmount())})</option>
                                        @endfor
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="stu-amt">Override amount (optional)</label>
                                    <input class="app-field__input b3c-num" id="stu-amt" name="overrideAmount" inputmode="decimal">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="stu-ref">Asset tag or ISBN (optional)</label>
                                    <input class="app-field__input" id="stu-ref" name="itemReference">
                                </div>
                                <div class="fee-form-actions">
                                    <button type="submit" class="app-button app-button--standard">Assess fee</button>
                                </div>
                            </form>
                        </section>
                    @endif

                    @if (stuAccess.canVoidRefundAdjust())
                        <section class="b3c-box">
                            <div class="b3c-box__head"><h2 class="b3c-box__title">Adjust or void</h2></div>
                            <form method="post" action="/students/${student.id()}/fees/adjust">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <label class="app-field__label" for="adj-type">Action</label>
                                    <select class="app-field__select" id="adj-type" name="txnType" required>
                                        <option value="void_reversal">Void or reverse obligation</option>
                                        <option value="waiver">District fee adjustment</option>
                                        <option value="adjustment">Account credit adjustment</option>
                                        <option value="refund">Refund overpayment credit</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="adj-ob">Target obligation (optional)</label>
                                    <select class="app-field__select" id="adj-ob" name="obligationId">
                                        <option value="">Account level</option>
                                        @for (var ob : obligations)
                                            @if (ob.isOpen())
                                                <option value="${ob.id()}">${ob.description()} (${FeeModels.formatUsd(ob.remainingBalance())})</option>
                                            @endif
                                        @endfor
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="adj-amt">Amount</label>
                                    <input class="app-field__input b3c-num" id="adj-amt" name="amount" inputmode="decimal" required>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="adj-memo">Neutral memo</label>
                                    <input class="app-field__input" id="adj-memo" name="memo" required value="District Fee Adjustment">
                                </div>
                                <div class="fee-form-actions">
                                    <button type="submit" class="app-button app-button--standard">Post adjustment</button>
                                </div>
                            </form>
                        </section>
                    @endif
                </div>
            </div>
        </div>
    `
)
