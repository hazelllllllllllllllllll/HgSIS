@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.pbis.PbisModels.PointLedgerEntry
@import org.hydrogen.domain.pbis.PbisModels.RosterStudentTile
@import org.hydrogen.domain.pbis.PbisModels.SchoolAccess
@import org.hydrogen.domain.pbis.PbisModels.StoreItemRow
@import org.hydrogen.domain.pbis.PbisModels.StudentBalanceSummary
@import org.hydrogen.web.pbis.PbisController
@import org.hydrogen.web.security.TemplateSecurity
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param long selectedSchoolId
@param SchoolAccess access
@param String schoolYearName
@param List<StoreItemRow> items
@param List<RosterStudentTile> students
@param Long selectedStudentId = null
@param StudentBalanceSummary selectedBalance = null
@param List<PointLedgerEntry> recentRedemptions = java.util.List.of()
@param String searchQuery = ""
@param String notice = null
@param String error = null
!{final String q = "?schoolId=" + selectedSchoolId;}
!{final long activeItemCount = items.stream().filter(StoreItemRow::active).count();}
!{final long inStockCount = items.stream().filter(StoreItemRow::inStock).count();}
@template.layout.b3c_shell(
    pageTitle = "PBIS School Store",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "PBIS",
    heading = "PBIS School Store",
    stepper = @`<span class="b3c-list-meta">${schoolYearName} · <b class="b3c-num">${inStockCount}</b> in stock · <b class="b3c-num">${activeItemCount}</b> active rewards</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/pbis/tap${q}">1-Tap Award</a>`,
    pivots = @`
        @template.layout.pivot(label = "Overview", href = "/pbis" + q, current = false)
        @template.layout.pivot(label = "1-Tap Award", href = "/pbis/tap" + q, current = false)
        @template.layout.pivot(label = "School Store", href = "/pbis/store" + q, current = true)
        @template.layout.pivot(label = "Daily CICO", href = "/pbis/cico" + q, current = false)
        @if (access.canManage())
            @template.layout.pivot(label = "Equity Ratios", href = "/pbis/equity" + q, current = false)
            @template.layout.pivot(label = "Expectations", href = "/pbis/settings" + q, current = false)
        @endif
    `,
    extraCss = "/css/students.css,/css/pbis.css",
    main = @`
        <div class="pbis-page" data-pbis-store-sheet="true">
            @if (notice != null && !notice.isBlank())
                <div class="pbis-banner pbis-banner--ok" role="status">
                    <div class="pbis-banner__body"><p class="pbis-banner__title">${notice}</p></div>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="pbis-banner pbis-banner--danger" role="alert">
                    <div class="pbis-banner__body"><p class="pbis-banner__title">${error}</p></div>
                </div>
            @endif

            <form class="b3c-filter" method="get" action="/pbis/store">
                @if (schools.size() > 1)
                    <div class="app-field pbis-filter-field">
                        <label class="app-field__label" for="pbis-store-school">School</label>
                        <select class="app-field__select" id="pbis-store-school" name="schoolId">
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${sc.id() == selectedSchoolId}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @else
                    <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                @endif

                <div class="app-field pbis-filter-field">
                    <label class="app-field__label" for="pbis-store-student-filter">Filter student</label>
                    <input class="app-field__input" id="pbis-store-student-filter" type="search" name="q"
                           value="${searchQuery}" placeholder="Name or student ID"
                           data-pbis-store-student-filter="true" autocomplete="off">
                </div>

                <div class="app-field pbis-filter-field">
                    <label class="app-field__label" for="pbis-store-student">Student shopper</label>
                    <select class="app-field__select" id="pbis-store-student" name="studentId" data-pbis-store-student-select="true">
                        <option value="">Choose a student to check balance…</option>
                        @for (var st : students)
                            <option value="${st.studentId()}"
                                    data-search="${st.displayName()} ${st.sisId() != null ? st.sisId() : ""}"
                                    selected="${selectedStudentId != null && selectedStudentId.longValue() == st.studentId()}">
                                ${st.displayName()} · ${st.currentBalance()} pts
                            </option>
                        @endfor
                    </select>
                </div>

                <div class="pbis-filter-actions">
                    <button type="submit" class="app-button app-button--main">Load balance</button>
                    <a class="app-button app-button--standard" href="/pbis/store${q}">Reset</a>
                </div>
            </form>

            @if (selectedBalance != null)
                <dl class="b3c-figures" aria-label="Selected student PBIS balance">
                    <div class="pbis-fig--ok">
                        <dt>Available balance</dt>
                        <dd class="b3c-num">${selectedBalance.currentBalance()}</dd>
                        <dd class="pbis-fig__sub"><span data-pii-blur="true">${selectedBalance.studentName()}</span></dd>
                    </div>
                    <div class="pbis-fig--accent">
                        <dt>Total earned</dt>
                        <dd class="b3c-num">${selectedBalance.totalEarned()}</dd>
                        <dd class="pbis-fig__sub"><span class="b3c-num">${selectedBalance.earnCount()}</span> award(s)</dd>
                    </div>
                    <div class="pbis-fig--indigo">
                        <dt>Total spent</dt>
                        <dd class="b3c-num">${selectedBalance.totalSpent()}</dd>
                        <dd class="pbis-fig__sub">${schoolYearName}</dd>
                    </div>
                </dl>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="pbis-catalog-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pbis-catalog-title">Store rewards in ${schoolName}</h2>
                    <span class="b3c-box__meta">Atomic balance check and stock update on every redemption</span>
                </div>

                @if (items.isEmpty())
                    <p class="b3c-box__empty">No PBIS school store items are configured for ${schoolName} yet.</p>
                @else
                    <div class="pbis-store-grid">
                        @for (var item : items)
                            !{final boolean canAfford = selectedBalance == null || selectedBalance.currentBalance() >= item.pointCost();}
                            !{final boolean redeemable = item.inStock() && selectedStudentId != null && canAfford;}
                            <article class="pbis-store-card${item.inStock() ? "" : " pbis-store-card--out"}">
                                <div class="pbis-store-card__head">
                                    <h3 class="pbis-store-card__title">${item.title()}</h3>
                                    <span class="pbis-store-card__cost">${item.pointCost()} pts</span>
                                </div>

                                <div class="pbis-store-card__meta">
                                    <span class="b3c-chip">${PbisController.storeCategoryLabel(item.category())}</span>
                                    @if (!item.active())
                                        <span class="b3c-chip b3c-chip--alert">Inactive</span>
                                    @elseif (item.unlimitedStock())
                                        <span class="b3c-chip b3c-chip--ok">Unlimited stock</span>
                                    @elseif (item.stockQty() > 0)
                                        <span class="b3c-chip b3c-chip--ok"><span class="b3c-num">${item.stockQty()}</span> in stock</span>
                                    @else
                                        <span class="b3c-chip b3c-chip--alert">Out of stock</span>
                                    @endif
                                </div>

                                @if (item.description() != null && !item.description().isBlank())
                                    <p class="b3c-quiet">${item.description()}</p>
                                @endif

                                <div class="pbis-store-card__actions">
                                    <form method="post" action="/pbis/store/redeem" class="pbis-inline-form">
                                        @template.layout.csrf()
                                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                        <input type="hidden" name="storeItemId" value="${item.id()}">
                                        @if (selectedStudentId != null)
                                            <input type="hidden" name="studentId" value="${selectedStudentId}">
                                        @else
                                            <label class="b3c-sr-only" for="pbis-redeem-stu-${item.id()}">Student</label>
                                            <select class="app-field__select" id="pbis-redeem-stu-${item.id()}" name="studentId" required disabled="${!item.inStock()}">
                                                <option value="">Choose student…</option>
                                                @for (var st : students)
                                                    <option value="${st.studentId()}">${st.displayName()} (${st.currentBalance()} pts)</option>
                                                @endfor
                                            </select>
                                        @endif
                                        <button type="submit"
                                                class="app-button app-button--main pbis-tap-btn"
                                                disabled="${!item.inStock() || (selectedStudentId != null && !redeemable)}">
                                            @if (!item.inStock())
                                                Unavailable
                                            @elseif (selectedStudentId != null && !canAfford)
                                                Insufficient pts
                                            @else
                                                Redeem
                                            @endif
                                        </button>
                                    </form>

                                    @if (access.canManage())
                                        <form method="post" action="/pbis/store/items" class="pbis-inline-form">
                                            @template.layout.csrf()
                                            <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                                            <input type="hidden" name="itemId" value="${item.id()}">
                                            <input type="hidden" name="toggleActive" value="${!item.active()}">
                                            <button type="submit" class="app-button app-button--standard">
                                                ${item.active() ? "Deactivate" : "Activate"}
                                            </button>
                                        </form>
                                    @endif
                                </div>
                            </article>
                        @endfor
                    </div>
                @endif
            </section>

            @if (access.canManage())
                <section class="b3c-box" aria-labelledby="pbis-add-item-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="pbis-add-item-title">Add store reward item</h2>
                        <span class="b3c-box__meta">Leave stock blank for unlimited inventory</span>
                    </div>
                    <form class="pbis-form-grid pbis-form-grid--three" method="post" action="/pbis/store/items">
                        @template.layout.csrf()
                        <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                        <div class="app-field">
                            <label class="app-field__label" for="pbis-item-title">Reward title</label>
                            <input class="app-field__input" id="pbis-item-title" type="text" name="title"
                                   required maxlength="160" placeholder="Example: Homework Pass">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="pbis-item-cat">Category</label>
                            <select class="app-field__select" id="pbis-item-cat" name="category">
                                @for (var cat : PbisController.UI_STORE_CATEGORIES)
                                    <option value="${cat[0]}">${cat[1]}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="pbis-item-cost">Point cost</label>
                            <input class="app-field__input b3c-num" id="pbis-item-cost" type="number" name="pointCost"
                                   required min="1" max="100000" value="10">
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="pbis-item-stock">Stock quantity (optional)</label>
                            <input class="app-field__input b3c-num" id="pbis-item-stock" type="number" name="stockQty"
                                   min="0" placeholder="Unlimited">
                        </div>
                        <div class="app-field pbis-form-grid__full">
                            <label class="app-field__label" for="pbis-item-desc">Description (optional)</label>
                            <input class="app-field__input" id="pbis-item-desc" type="text" name="description"
                                   maxlength="500" placeholder="Details or pickup instructions">
                        </div>
                        <div class="pbis-form-actions">
                            <button type="submit" class="app-button app-button--main">Save store item</button>
                        </div>
                    </form>
                </section>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="pbis-redemptions-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pbis-redemptions-title">Recent redemptions</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${recentRedemptions.size()}</span> shown</span>
                </div>
                @if (recentRedemptions.isEmpty())
                    <p class="b3c-box__empty">No store redemptions recorded yet for ${schoolYearName}.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Recent store redemptions">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Recent PBIS school store redemptions</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Reward</th>
                                    <th scope="col">Points spent</th>
                                    <th scope="col">Recorded by</th>
                                    <th scope="col">When</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var row : recentRedemptions)
                                    <tr>
                                        <td>
                                            <a href="/students/${row.studentId()}/record" data-pii-blur="true"><strong>${row.studentName()}</strong></a>
                                            @if (row.studentSisId() != null && !row.studentSisId().isBlank())
                                                <span class="b3c-quiet b3c-num" data-pii-blur="true"> · ${row.studentSisId()}</span>
                                            @endif
                                        </td>
                                        <td>${row.storeItemTitle() != null ? row.storeItemTitle() : "Store Reward"}</td>
                                        <td class="b3c-num"><strong>${row.pointsDelta()}</strong></td>
                                        <td>${row.awardedByName() != null ? row.awardedByName() : "Staff"}</td>
                                        <td class="b3c-num">${PbisController.formatTimestamp(row.createdAt())}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>
        </div>
        <script src="/js/pbis-tap.js" defer nonce="${TemplateSecurity.cspNonce()}"></script>
    `
)
