@import java.util.List
@import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess
@import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models
@import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.MealAccountRow
@import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.SyncConflictRow
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess deskAccess
@param List<SchoolOption> visibleSchools
@param Long selectedSchoolId = null
@param String searchQuery = ""
@param String balanceFilter = ""
@param List<MealAccountRow> accounts
@param List<SyncConflictRow> conflicts
@param long negativeCount
@param long lowCount
@param String totalBalanceFormatted
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Meal accounts",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Cafeteria",
    heading = "Meal accounts",
    stepper = @`<span class="b3c-list-meta">Operational balances and deposits · Nutrition Desk</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/cafeteria/shifts">Cashier shifts</a>
    `,
    pivots = @`
        @template.cafeteria.subnav(
            current = "accounts",
            section = "pivots",
            posEnabled = deskAccess.posEnabled(),
            canOperatePos = deskAccess.canOperatePos(),
            canAccounts = deskAccess.canViewAccounts(),
            canVoidAdjust = deskAccess.canVoidAdjust(),
            canMenus = deskAccess.canManageMenus(),
            canViewTier3 = deskAccess.canViewEligibilityConfidential(),
            canManageTier3 = deskAccess.canManageEligibility(),
            canCep = deskAccess.canCepAudit(),
            canClaims = deskAccess.canClaimsAndGl(),
            canSettings = deskAccess.canManageSettings())
    `,
    extraCss = "/css/cafeteria.css",
    main = @`
        <div class="caf-page">
            @template.cafeteria.subnav(
                current = "accounts",
                section = "accounts",
                canOperatePos = deskAccess.canOperatePos(),
                canAccounts = deskAccess.canViewAccounts(),
                canVoidAdjust = deskAccess.canVoidAdjust())

            @if (notice != null && !notice.isBlank())
                <div class="caf-banner caf-banner--ok" role="status"><p class="caf-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="caf-banner caf-banner--danger" role="alert"><p class="caf-banner__title">${error}</p></div>
            @endif
            @if (!conflicts.isEmpty() && (notice == null || notice.isBlank()) && (error == null || error.isBlank()))
                <div class="caf-banner caf-banner--warn" role="status">
                    <div>
                        <p class="caf-banner__title"><span class="b3c-num">${conflicts.size()}</span> offline sync ${conflicts.size() == 1 ? "conflict requires" : "conflicts require"} review</p>
                        <p class="caf-banner__text">Review duplicate meal or restriction conflicts queued during offline service</p>
                    </div>
                    <a class="app-button app-button--standard" href="#conflicts">Review conflicts</a>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Meal account summary">
                <div>
                    <dt>Active accounts</dt>
                    <dd class="b3c-num">${accounts.size()}</dd>
                </div>
                <div>
                    <dt>Combined balance</dt>
                    <dd class="b3c-num">${totalBalanceFormatted}</dd>
                </div>
                <div class="${lowCount > 0 ? "caf-fig--warn" : "caf-fig--ok"}">
                    <dt>Low balance</dt>
                    <dd class="b3c-num">${lowCount}</dd>
                </div>
                <div class="${negativeCount > 0 ? "caf-fig--danger" : "caf-fig--ok"}">
                    <dt>Negative balance</dt>
                    <dd class="b3c-num">${negativeCount}</dd>
                </div>
                <div class="${conflicts.isEmpty() ? "caf-fig--ok" : "caf-fig--warn"}">
                    <dt>Sync conflicts</dt>
                    <dd class="b3c-num">${conflicts.size()}</dd>
                </div>
            </dl>

            <form method="get" action="/cafeteria/accounts" class="b3c-filter">
                <div class="app-field">
                    <label class="app-field__label" for="acct-q">Search name, Student ID, or barcode</label>
                    <input class="app-field__input" id="acct-q" name="q" type="search" value="${searchQuery}" data-pii-blur="true">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="acct-school">School</label>
                    <select class="app-field__select" id="acct-school" name="schoolId">
                        <option value="">All visible schools</option>
                        @for (var sc : visibleSchools)
                            <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId == sc.id()}">${sc.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="acct-bal">Balance</label>
                    <select class="app-field__select" id="acct-bal" name="balance">
                        <option value="" selected="${balanceFilter.isBlank()}">All balances</option>
                        <option value="negative" selected="${"negative".equals(balanceFilter)}">Negative</option>
                        <option value="low" selected="${"low".equals(balanceFilter)}">Low balance</option>
                        <option value="positive" selected="${"positive".equals(balanceFilter)}">Positive credit</option>
                    </select>
                </div>
                <div class="b3c-filter__actions">
                    <button type="submit" class="app-button app-button--main">Filter</button>
                    <a class="app-button app-button--quiet" href="/cafeteria/accounts">Reset</a>
                </div>
            </form>

            <section class="b3c-box b3c-box--flush" aria-labelledby="accounts-table-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="accounts-table-title">Student meal accounts</h2>
                    <span class="b3c-box__meta">Reimbursable meals are never denied for negative balance</span>
                </div>
                @if (accounts.isEmpty())
                    <p class="b3c-box__empty">No meal accounts match the selected filter.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Meal accounts">
                        <table class="b3c-table-wide caf-stack">
                            <caption class="b3c-sr-only">Student meal accounts</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Student ID</th>
                                    <th scope="col">School and grade</th>
                                    <th scope="col" class="b3c-table-wide__num">Balance</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Controls</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var acct : accounts)
                                    <tr>
                                        <td data-label="Student" data-pii-blur="true">${acct.displayName()}</td>
                                        <td data-label="Student ID" class="b3c-num" data-pii-blur="true">${acct.sisId()}</td>
                                        <td data-label="School and grade">${acct.schoolName()} · Grade ${acct.gradeLevel()}</td>
                                        <td data-label="Balance" class="b3c-table-wide__num b3c-num">${CafeteriaPhase2Models.formatUsd(acct.balanceCents())}</td>
                                        <td data-label="Status">
                                            @if (acct.negativeBalance())
                                                <span class="b3c-chip b3c-chip--alert">Negative</span>
                                            @elseif (acct.lowBalance())
                                                <span class="b3c-chip b3c-chip--warn">Low</span>
                                            @else
                                                <span class="b3c-chip b3c-chip--ok">Current</span>
                                            @endif
                                        </td>
                                        <td data-label="Controls">
                                            @if (acct.alacarteBlocked())
                                                <span class="b3c-chip">A la carte blocked</span>
                                            @elseif (acct.secondMealBlocked())
                                                <span class="b3c-chip">2nd meals blocked</span>
                                            @else
                                                <span class="b3c-quiet">Standard</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if ((deskAccess.canOperatePos() || deskAccess.canVoidAdjust()) && !accounts.isEmpty())
                <section class="b3c-box" aria-labelledby="deposit-panel-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="deposit-panel-title">Record cash or check deposit</h2>
                        <span class="b3c-box__meta">Posts immediately to Meal account history</span>
                    </div>
                    <details class="b3c-details">
                        <summary>Choose a student account (<span class="b3c-num">${accounts.size()}</span> ${accounts.size() == 1 ? "account" : "accounts"})</summary>
                        <div class="b3c-details__body">
                            @for (var acct : accounts)
                                <details class="caf-deposit-item">
                                    <summary>
                                        <span data-pii-blur="true">${acct.displayName()}</span>
                                        · <span class="b3c-num" data-pii-blur="true">${acct.sisId()}</span>
                                        · <span class="b3c-num">${CafeteriaPhase2Models.formatUsd(acct.balanceCents())}</span>
                                    </summary>
                                    <form method="post" action="/cafeteria/accounts/${acct.studentId()}/deposit" class="caf-form-grid">
                                        @template.layout.csrf()
                                        <div class="app-field">
                                            <label class="app-field__label" for="dep-amt-${acct.studentId()}">Deposit amount ($)</label>
                                            <input class="app-field__input b3c-num" id="dep-amt-${acct.studentId()}" name="amountDollars" type="text" inputmode="decimal" placeholder="20.00" required>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="dep-method-${acct.studentId()}">Method</label>
                                            <select class="app-field__select" id="dep-method-${acct.studentId()}" name="method">
                                                <option value="cash">Cash</option>
                                                <option value="check">Check</option>
                                            </select>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="dep-ref-${acct.studentId()}">Check or envelope reference</label>
                                            <input class="app-field__input" id="dep-ref-${acct.studentId()}" name="externalRef" type="text" data-pii-blur="true">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="dep-memo-${acct.studentId()}">Memo</label>
                                            <input class="app-field__input" id="dep-memo-${acct.studentId()}" name="memo" type="text">
                                        </div>
                                        <div class="caf-form-actions caf-form-grid__full">
                                            <button type="submit" class="app-button app-button--main">Post deposit</button>
                                        </div>
                                    </form>
                                </details>
                            @endfor
                        </div>
                    </details>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" id="conflicts" aria-labelledby="conflicts-title">
                <div class="b3c-box__head b3c-box__head--warn">
                    <h2 class="b3c-box__title" id="conflicts-title">Offline sync conflicts</h2>
                    <span class="b3c-box__meta">Queued when offline registers record a duplicate meal or restriction</span>
                </div>
                @if (conflicts.isEmpty())
                    <p class="b3c-box__empty">No open offline sync conflicts.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Offline sync conflicts">
                        <table class="b3c-table-wide caf-stack">
                            <caption class="b3c-sr-only">Offline sync conflicts</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Conflict</th>
                                    <th scope="col">Student</th>
                                    <th scope="col">School</th>
                                    <th scope="col">Type</th>
                                    <th scope="col" class="b3c-table-wide__actions">Resolution</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var c : conflicts)
                                    !{var rawConflict = c.conflictType() == null ? "" : c.conflictType();
                                      var conflictLabel = switch (rawConflict) {
                                          case "duplicate_reimbursable_meal" -> "Duplicate reimbursable meal";
                                          case "restriction_blocked" -> "Restriction blocked";
                                          case "allergy_blocked" -> "Allergy blocked";
                                          case "insufficient_balance" -> "Insufficient balance";
                                          default -> rawConflict.isBlank() ? "—" : Character.toUpperCase(rawConflict.charAt(0)) + rawConflict.substring(1).replace('_', ' ');
                                      };}
                                    <tr>
                                        <td data-label="Conflict" class="b3c-num">#${c.conflictId()} · Sale #${c.saleId()}</td>
                                        <td data-label="Student" data-pii-blur="true">${c.studentName()}</td>
                                        <td data-label="School">${c.schoolName()}</td>
                                        <td data-label="Type"><span class="b3c-chip b3c-chip--warn" data-conflict-type="${rawConflict}">${conflictLabel}</span></td>
                                        <td data-label="Resolution" class="b3c-table-wide__actions">
                                            @if (deskAccess.canVoidAdjust())
                                                <form method="post" action="/cafeteria/conflicts/${c.conflictId()}/resolve" class="caf-inline-form">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="action" value="reclassified_second_meal">
                                                    <button type="submit" class="app-button app-button--text">Reclassify 2nd meal</button>
                                                </form>
                                                <form method="post" action="/cafeteria/conflicts/${c.conflictId()}/resolve" class="caf-inline-form">
                                                    @template.layout.csrf()
                                                    <input type="hidden" name="action" value="voided">
                                                    <button type="submit" class="app-button app-button--text">Void sale</button>
                                                </form>
                                            @else
                                                <span class="b3c-quiet">Director review</span>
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
