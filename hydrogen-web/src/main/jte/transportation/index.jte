@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.transportation.TransportationModels.DeskDashboardView
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskDashboardView dashboard
@param List<SchoolOption> schools
@param String activeTab
@param Long selectedSchoolId
@param String selectedLegType
@param String selectedVehicleCategory
@param boolean canDismissalDesk = false
@param String notice = null
@param String error = null
!{int totalRiders = dashboard.routes().stream().mapToInt(r -> r.assignedRiderCount()).sum();}
!{long pendingChanges = dashboard.changeRequests().stream().filter(c -> "pending".equals(c.status()) || "in_routing".equals(c.status())).count();}
!{int se4094Issues = dashboard.se4094Reconciliation() == null ? 0 : dashboard.se4094Reconciliation().diagnostics().size();}
@template.layout.b3c_shell(
    pageTitle = "Transportation & Daily Dismissal",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Transportation",
    heading = "Transportation & Daily Dismissal",
    headerActions = @`
        @if (dashboard.canSync())
            <a class="app-button app-button--standard" href="/transportation/sync/export?profile=traversa-v1">Export Traversa CSV</a>
            <a class="app-button app-button--standard" href="/transportation/sync/export?profile=polyplot-wayne-v1">Export Polyplot CSV</a>
        @endif
    `,
    stepper = @`<span class="b3c-list-meta">${dashboard.schoolYearName()} · Routes, vendor sync &amp; Michigan SE-4159 / SE-4094</span>`,
    pivots = @`
        @template.layout.pivot(label = "routes", href = "/transportation?tab=routes", current = "routes".equals(activeTab))
        @template.layout.pivot(label = "changes", href = "/transportation?tab=changes", current = "changes".equals(activeTab))
        @if (dashboard.canSync())
            @template.layout.pivot(label = "sync", href = "/transportation?tab=sync", current = "sync".equals(activeTab))
        @endif
        @if (dashboard.canViewCompliance() || dashboard.canAccessConfidential())
            @template.layout.pivot(label = "compliance", href = "/transportation?tab=compliance", current = "compliance".equals(activeTab))
        @endif
        @if (canDismissalDesk)
            @template.layout.pivot(label = "dismissal", href = "/dismissal")
        @endif
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/transportation.css">
        <div class="trn-page">
            @if (notice != null && !notice.isBlank())
                <div class="trn-banner trn-banner--ok" role="status">
                    <div><p class="trn-banner__title">${notice}</p></div>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="trn-banner trn-banner--danger" role="alert">
                    <div><p class="trn-banner__title">${error}</p></div>
                </div>
            @endif

            <dl class="b3c-figures" aria-label="Transportation summary metrics">
                <div>
                    <dt>Active routes</dt>
                    <dd class="b3c-num">${dashboard.routes().size()}</dd>
                    <dd class="trn-fig__sub">${dashboard.schoolYearName()}</dd>
                </div>
                <div>
                    <dt>Assigned riders</dt>
                    <dd class="b3c-num">${totalRiders}</dd>
                    <dd class="trn-fig__sub">Effective today across visible routes</dd>
                </div>
                <div class="${pendingChanges > 0 ? "trn-fig--warn" : "trn-fig--ok"}">
                    <dt>Open change queue</dt>
                    <dd class="b3c-num">${pendingChanges}</dd>
                    <dd class="trn-fig__sub">Address, enrollment &amp; IEP triggers</dd>
                </div>
                <div class="${se4094Issues > 0 ? "trn-fig--danger" : "trn-fig--ok"}">
                    <dt>SE-4094 mismatches</dt>
                    <dd class="b3c-num">${se4094Issues}</dd>
                    <dd class="trn-fig__sub">IEP vs. specialized bus check</dd>
                </div>
            </dl>

            @if ("routes".equals(activeTab))
                <form class="b3c-filter" method="get" action="/transportation">
                    <input type="hidden" name="tab" value="routes">
                    <div class="app-field trn-filter-field">
                        <label class="app-field__label" for="trn-school">Building</label>
                        <select class="app-field__select" id="trn-school" name="schoolId">
                            <option value="">All assigned buildings</option>
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId == sc.id()}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="app-field trn-filter-field">
                        <label class="app-field__label" for="trn-leg">Leg</label>
                        <select class="app-field__select" id="trn-leg" name="legType">
                            <option value="" selected="${selectedLegType.isEmpty()}">All legs</option>
                            <option value="am" selected="${"am".equals(selectedLegType)}">AM</option>
                            <option value="pm" selected="${"pm".equals(selectedLegType)}">PM</option>
                            <option value="midday_shuttle" selected="${"midday_shuttle".equals(selectedLegType)}">Mid-Day Shuttle</option>
                            <option value="late_bus" selected="${"late_bus".equals(selectedLegType)}">Late Bus</option>
                        </select>
                    </div>
                    <div class="app-field trn-filter-field">
                        <label class="app-field__label" for="trn-vcat">Category</label>
                        <select class="app-field__select" id="trn-vcat" name="vehicleCategory">
                            <option value="" selected="${selectedVehicleCategory.isEmpty()}">All categories</option>
                            <option value="regular_vocational" selected="${"regular_vocational".equals(selectedVehicleCategory)}">Regular / Vocational</option>
                            <option value="specialized_se" selected="${"specialized_se".equals(selectedVehicleCategory)}">Specialized SpEd</option>
                            <option value="van_alternate" selected="${"van_alternate".equals(selectedVehicleCategory)}">Van / Alternate</option>
                        </select>
                    </div>
                    <button type="submit" class="app-button app-button--standard">Apply</button>
                </form>

                <section class="b3c-box b3c-box--flush" aria-labelledby="trn-routes-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="trn-routes-title">Active bus routes &amp; stops</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${dashboard.routes().size()}</span> route(s)</span>
                    </div>
                    @if (dashboard.routes().isEmpty())
                        <p class="b3c-box__empty">No active routes match this filter.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Transportation routes table">
                            <table class="b3c-table-wide">
                                <thead>
                                    <tr>
                                        <th scope="col">Route</th>
                                        <th scope="col">Bus</th>
                                        <th scope="col">Leg and category</th>
                                        <th scope="col">Driver or contractor</th>
                                        <th scope="col">Riders / cap</th>
                                        <th scope="col">Stops</th>
                                        <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var r : dashboard.routes())
                                        <tr>
                                            <td>
                                                <strong>${r.routeCode()}</strong> · ${r.routeName()}
                                                <div class="b3c-quiet">${r.schoolName()}</div>
                                            </td>
                                            <td class="b3c-num">${r.busNumber() != null ? r.busNumber() : "—"}</td>
                                            <td>
                                                <span class="b3c-chip">${r.legType()}</span>
                                                <span class="b3c-chip ${"specialized_se".equals(r.vehicleCategory()) ? "b3c-chip--info" : ""}">${r.vehicleCategory()}</span>
                                            </td>
                                            <td>${r.driverDisplayName() != null ? r.driverDisplayName() : (r.contractorName() != null ? r.contractorName() : "Unassigned")}</td>
                                            <td class="b3c-num">
                                                ${r.assignedRiderCount()} / ${r.capacity() != null ? String.valueOf(r.capacity()) : "—"}
                                                @if (r.overCapacity())
                                                    <span class="b3c-chip b3c-chip--alert">Over capacity</span>
                                                @endif
                                            </td>
                                            <td class="b3c-num">${r.stops().size()}</td>
                                            <td class="b3c-table-wide__actions">
                                                <div class="trn-inline-form">
                                                    @if (dashboard.canDownloadRosterPdf())
                                                        <a class="app-button app-button--standard" href="/transportation/routes/${r.id()}/roster.pdf" target="_blank">Safety Roster PDF</a>
                                                    @endif
                                                    @if (dashboard.canSendDelayAlerts())
                                                        <details class="trn-row-disclosure">
                                                            <summary class="app-button app-button--text">Send delay alert</summary>
                                                            <form class="trn-row-disclosure__form" method="post" action="/transportation/routes/${r.id()}/delay-alert">
                                                                @template.layout.csrf()
                                                                <input type="hidden" name="presetCode" value="delay">
                                                                <div class="app-field">
                                                                    <label class="app-field__label" for="trn-delay-${r.id()}">Delay (minutes)</label>
                                                                    <input class="app-field__input b3c-num" id="trn-delay-${r.id()}" type="number" name="delayMinutes" value="15" min="5" max="120" required>
                                                                </div>
                                                                <button type="submit" class="app-button app-button--main">Send delay alert</button>
                                                            </form>
                                                        </details>
                                                    @endif
                                                </div>
                                            </td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>

                @if (dashboard.canManageRoutes())
                    <section class="b3c-box" aria-labelledby="trn-create-route-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="trn-create-route-title">Add route &amp; stop</h2>
                        </div>
                        <form class="trn-form-grid" method="post" action="/transportation/routes">
                            @template.layout.csrf()
                            <div class="app-field">
                                <label class="app-field__label" for="rt-code">Route code</label>
                                <input class="app-field__input" id="rt-code" type="text" name="routeCode" placeholder="R-14" required maxlength="40">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="rt-name">Route name</label>
                                <input class="app-field__input" id="rt-name" type="text" name="routeName" placeholder="Maple Elementary Run" required maxlength="120">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="rt-bus">Bus number</label>
                                <input class="app-field__input" id="rt-bus" type="text" name="busNumber" placeholder="14" maxlength="32">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="rt-leg">Leg</label>
                                <select class="app-field__select" id="rt-leg" name="legType" required>
                                    <option value="am">AM</option>
                                    <option value="pm">PM</option>
                                    <option value="midday_shuttle">Mid-Day Shuttle</option>
                                    <option value="late_bus">Late Bus</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="rt-vcat">Vehicle category</label>
                                <select class="app-field__select" id="rt-vcat" name="vehicleCategory" required>
                                    <option value="regular_vocational">Regular / Vocational</option>
                                    <option value="specialized_se">Specialized SpEd</option>
                                    <option value="van_alternate">Van / Alternate</option>
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="rt-cap">Capacity</label>
                                <input class="app-field__input b3c-num" id="rt-cap" type="number" name="capacity" min="1" max="120" value="48">
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="rt-school">Primary building (optional)</label>
                                <select class="app-field__select" id="rt-school" name="schoolId">
                                    <option value="">District / Multi-school</option>
                                    @for (var sc : schools)
                                        <option value="${sc.id()}">${sc.name()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="app-field">
                                <label class="app-field__label" for="rt-driver">Driver display name</label>
                                <input class="app-field__input" id="rt-driver" type="text" name="driverDisplayName" maxlength="120">
                            </div>
                            <div class="trn-form-actions">
                                <button type="submit" class="app-button app-button--main">Create route</button>
                            </div>
                        </form>

                        @if (!dashboard.routes().isEmpty())
                            <details class="trn-disclosure">
                                <summary class="app-button app-button--standard">Add stop to existing route</summary>
                                <div class="trn-disclosure__panel">
                                    <form class="trn-form-grid" method="post" action="/transportation/stops">
                                        @template.layout.csrf()
                                        <div class="app-field">
                                            <label class="app-field__label" for="st-route">Route</label>
                                            <select class="app-field__select" id="st-route" name="routeId" required>
                                                @for (var r : dashboard.routes())
                                                    <option value="${r.id()}">${r.routeCode()} (${r.legType()}) — ${r.routeName()}</option>
                                                @endfor
                                            </select>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="st-seq">Stop sequence</label>
                                            <input class="app-field__input b3c-num" id="st-seq" type="number" name="stopSequence" min="1" value="1" required>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="st-code">Stop code</label>
                                            <input class="app-field__input" id="st-code" type="text" name="stopCode" placeholder="S-101" maxlength="40">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="st-time">Scheduled time (HH:MM)</label>
                                            <input class="app-field__input b3c-num" id="st-time" type="time" name="scheduledTime">
                                        </div>
                                        <div class="app-field trn-form-grid__full">
                                            <label class="app-field__label" for="st-desc">Stop description</label>
                                            <input class="app-field__input" id="st-desc" type="text" name="description" placeholder="Oak St &amp; 4th Ave" required maxlength="200">
                                        </div>
                                        <div class="trn-form-actions">
                                            <button type="submit" class="app-button app-button--main">Save stop</button>
                                        </div>
                                    </form>
                                </div>
                            </details>
                        @endif
                    </section>
                @endif
            @endif

            @if ("changes".equals(activeTab))
                <section class="b3c-box b3c-box--flush" aria-labelledby="trn-changes-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="trn-changes-title">Transportation change queue</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${dashboard.changeRequests().size()}</span> item(s)</span>
                    </div>
                    @if (dashboard.changeRequests().isEmpty())
                        <p class="b3c-box__empty">No transportation change requests queued for this school year.</p>
                    @else
                        <div class="b3c-box__scroll">
                            <table class="b3c-table-wide">
                                <thead>
                                    <tr>
                                        <th scope="col">Student</th>
                                        <th scope="col">Building</th>
                                        <th scope="col">Request type</th>
                                        <th scope="col">Source</th>
                                        <th scope="col">Status</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var cr : dashboard.changeRequests())
                                        <tr>
                                            <td><a href="/students/${cr.studentId()}/transportation" data-pii-blur="true">${cr.studentDisplayName()}</a> <span class="b3c-quiet b3c-num" data-pii-blur="true">(${cr.sisId()})</span></td>
                                            <td>${cr.schoolName()}</td>
                                            <td>${cr.requestType()}</td>
                                            <td>${cr.source()}</td>
                                            <td><span class="b3c-chip ${"completed".equals(cr.status()) ? "b3c-chip--ok" : "b3c-chip--warn"}">${cr.status()}</span></td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>
            @endif

            @if ("sync".equals(activeTab) && dashboard.canSync())
                <section class="b3c-box" aria-labelledby="trn-sync-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="trn-sync-title">Routing vendor CSV sync</h2>
                        <span class="b3c-box__meta">Tier 2 · Traversa, Polyplot, Transfinder, Versatrans &amp; Generic CSV</span>
                    </div>
                    <p class="b3c-note">Exports automatically strip confidential program status, neutralize CSV formula characters, and normalize Michigan street lines. Imports honor student and assignment manual locks.</p>
                    <div class="trn-export-row">
                        @for (var sp : dashboard.syncProfiles())
                            <a class="app-button app-button--standard" href="/transportation/sync/export?profile=${sp.profileKey()}">Export ${sp.displayName()}</a>
                        @endfor
                    </div>

                    <form class="trn-form-grid" method="post" action="/transportation/sync/import" enctype="multipart/form-data">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="sync-profile">Vendor format</label>
                            <select class="app-field__select" id="sync-profile" name="profile">
                                @for (var sp : dashboard.syncProfiles())
                                    <option value="${sp.profileKey()}">${sp.displayName()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="sync-file">Inbound assignment CSV</label>
                            <input class="app-field__input" id="sync-file" type="file" name="file" accept=".csv,text/csv" required>
                        </div>
                        <div class="trn-form-actions">
                            <button type="submit" name="commit" value="false" class="app-button app-button--standard">Run Dry-Run Preview</button>
                            <button type="submit" name="commit" value="true" class="app-button app-button--main">Commit Import</button>
                        </div>
                    </form>

                    @if (!dashboard.recentBatches().isEmpty())
                        <h3 class="trn-subhead">Recent sync batches</h3>
                        <div class="b3c-box__scroll">
                            <table class="b3c-table-wide">
                                <thead>
                                    <tr>
                                        <th scope="col">Batch</th>
                                        <th scope="col">Profile</th>
                                        <th scope="col">Direction</th>
                                        <th scope="col">Status</th>
                                        <th scope="col">Rows</th>
                                        <th scope="col">Locked skipped</th>
                                        <th scope="col">Unmatched</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var b : dashboard.recentBatches())
                                        <tr>
                                            <td class="b3c-num">#${b.id()}</td>
                                            <td>${b.profileKey()}</td>
                                            <td>${b.direction()}</td>
                                            <td><span class="b3c-chip">${b.status()}</span></td>
                                            <td class="b3c-num">${b.rowCount()}</td>
                                            <td class="b3c-num">${b.skippedLockedCount()}</td>
                                            <td class="b3c-num">${b.unmatchedCount()}</td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>
            @endif

            @if ("compliance".equals(activeTab) && (dashboard.canViewCompliance() || dashboard.canAccessConfidential()))
                @if (dashboard.canViewCompliance())
                    <section class="b3c-box" aria-labelledby="trn-se4159-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="trn-se4159-title">Michigan SE-4159 Count Week ridership</h2>
                            <span class="b3c-box__meta">Tier 2 · SE-4159-RL &amp; SE-4159-SL (3-year retention)</span>
                        </div>
                        @if (dashboard.countWeekEvaluation() != null)
                            !{var cw = dashboard.countWeekEvaluation();}
                            <p class="b3c-note">
                                Fall Count Week: <strong class="b3c-num">${cw.countWeek().monday().toString()}</strong>
                                to <strong class="b3c-num">${cw.countWeek().friday().toString()}</strong>
                                (Count Wednesday: <span class="b3c-num">${cw.countWeek().countWednesday().toString()}</span>) ·
                                RL Avg: <strong class="b3c-num">${cw.regularTotalAverageRiders().toString()}</strong> ·
                                SL Avg: <strong class="b3c-num">${cw.specializedTotalAverageRiders().toString()}</strong> ·
                                Total Miles: <strong class="b3c-num">${cw.totalCountWeekMiles().toString()}</strong>
                            </p>
                        @endif

                        @if (!dashboard.routes().isEmpty())
                            <form class="trn-form-grid" method="post" action="/transportation/compliance/se4159">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <label class="app-field__label" for="cw-route">Morning route</label>
                                    <select class="app-field__select" id="cw-route" name="routeId" required>
                                        @for (var r : dashboard.routes())
                                            <option value="${r.id()}">${r.routeCode()} (${r.vehicleCategory()}) — ${r.routeName()}</option>
                                        @endfor
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="cw-date">Count date</label>
                                    <input class="app-field__input b3c-num" id="cw-date" type="date" name="logDate" required>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="cw-am">Morning riders</label>
                                    <input class="app-field__input b3c-num" id="cw-am" type="number" name="morningRiderCount" min="0" value="0" required>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="cw-sig">Driver signature name</label>
                                    <input class="app-field__input" id="cw-sig" type="text" name="driverSignatureName" maxlength="120">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="cw-odo1">Start odometer</label>
                                    <input class="app-field__input b3c-num" id="cw-odo1" type="number" step="0.1" name="startOdometer">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="cw-odo2">End odometer</label>
                                    <input class="app-field__input b3c-num" id="cw-odo2" type="number" step="0.1" name="endOdometer">
                                </div>
                                <div class="trn-form-grid__full trn-check-group">
                                    <label class="app-check" for="cw-certify">
                                        <input class="app-check__input" id="cw-certify" type="checkbox" name="certify" value="true">
                                        <span>Certify and lock for 3-year audit retention</span>
                                    </label>
                                </div>
                                <div class="trn-form-actions">
                                    <button type="submit" class="app-button app-button--main">Save SE-4159 log</button>
                                </div>
                            </form>
                        @endif
                    </section>

                    <section class="b3c-box b3c-box--flush" aria-labelledby="trn-se4094-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="trn-se4094-title">Michigan SE-4094 IEP-to-Specialized-Route reconciliation</h2>
                        </div>
                        @if (dashboard.se4094Reconciliation() == null || dashboard.se4094Reconciliation().diagnostics().isEmpty())
                            <p class="b3c-box__empty">No SE-4094 specialized transportation mismatches detected.</p>
                        @else
                            <div class="b3c-box__scroll">
                                <table class="b3c-table-wide">
                                    <thead>
                                        <tr>
                                            <th scope="col">Student</th>
                                            <th scope="col">Diagnostic</th>
                                            <th scope="col">Detail</th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        @for (var d : dashboard.se4094Reconciliation().diagnostics())
                                            <tr>
                                                <td><a href="/students/${d.studentId()}/transportation" data-pii-blur="true">${d.displayName()}</a> <span class="b3c-quiet b3c-num" data-pii-blur="true">(${d.sisId()})</span></td>
                                                <td><span class="b3c-chip ${"error".equals(d.severity()) ? "b3c-chip--alert" : "b3c-chip--warn"}">${d.code()}</span></td>
                                                <td>${d.message()}</td>
                                            </tr>
                                        @endfor
                                    </tbody>
                                </table>
                            </div>
                        @endif
                    </section>
                @endif

                @if (dashboard.canAccessConfidential())
                    <section class="b3c-box" aria-labelledby="trn-conf-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="trn-conf-title">Confidential McKinney-Vento &amp; Foster Care ledger</h2>
                            <span class="b3c-box__meta">Tier 3 · liaison only</span>
                        </div>
                        <div class="trn-banner trn-banner--teal trn-banner--spaced" role="note">
                            <div>
                                <p class="trn-banner__title">Confidential McKinney-Vento &amp; Foster Care arrangements</p>
                                <p class="trn-banner__text">AES-256-GCM encrypted at rest · every view is logged · liaison only, never exposed to rosters, vendors, or AI</p>
                            </div>
                        </div>
                        @if (dashboard.confidentialArrangements().isEmpty())
                            <p class="b3c-box__empty">No confidential school-of-origin arrangements recorded for this school year.</p>
                        @else
                            <div class="trn-note-list">
                                @for (var c : dashboard.confidentialArrangements())
                                    <article class="trn-note-card">
                                        <div class="trn-note-card__head">
                                            <strong data-pii-blur="true">${c.studentDisplayName()} (${c.sisId()})</strong>
                                            <span class="b3c-quiet">${c.programType()} · ${c.arrangementType()} · Origin: ${c.schoolOfOriginName()} · Effective <span class="b3c-num">${c.effectiveFrom().toString()}</span></span>
                                        </div>
                                        @if (c.notesPlaintext() != null && !c.notesPlaintext().isBlank())
                                            <p class="trn-note-card__body" data-pii-blur="true">${c.notesPlaintext()}</p>
                                        @endif
                                    </article>
                                @endfor
                            </div>
                        @endif
                    </section>
                @endif
            @endif
        </div>
    `
)
