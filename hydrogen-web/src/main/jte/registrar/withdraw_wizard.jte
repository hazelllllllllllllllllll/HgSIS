@import java.util.Map
@import org.hydrogen.domain.registrar.RegistrarLifecycleModels.WithdrawWizardSnapshot
@import org.hydrogen.web.registrar.RegistrarLifecycleController
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param WithdrawWizardSnapshot snapshot
@param Map<String, String> exitCodes
@param String todayIso = ""
@param Long lastRecordsRequestId = null
@param Integer lastDroppedSections = null
@param Boolean lastAssetsFlagged = null
@param String notice = null
@param String error = null
!{
    String enrollmentStartText = snapshot.enrollmentStartDate() != null ? snapshot.enrollmentStartDate().toString() : "—";
    String scheduleCardClass = snapshot.activeSectionCount() > 0 ? "rg-clearance-card--warn" : "rg-clearance-card--ok";
    String assetsCardClass = snapshot.unreturnedAssetCount() > 0 ? "rg-clearance-card--warn" : "rg-clearance-card--ok";
    String moneyCardClass = (snapshot.openFeeBalanceCents() > 0 || snapshot.cafeteriaBalanceCents() < 0)
            ? "rg-clearance-card--warn"
            : "rg-clearance-card--ok";
    boolean anySupportFlag = snapshot.hasActiveSpedPlan()
            || snapshot.hasActiveHealthAlert()
            || snapshot.hasActiveTransportAssignment();
    String supportCardClass = anySupportFlag ? "rg-clearance-card--indigo" : "rg-clearance-card--ok";
    boolean isWithdrawn = "withdrawn".equalsIgnoreCase(snapshot.status());
}
@template.layout.b3c_shell(
    pageTitle = "Transfer-Out & Withdrawal Clearance",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    heading = "Transfer-Out & Withdrawal Clearance",
    extraCss = extraCss,
    stepper = @`<a class="b3c-step" href="/students/${snapshot.studentId()}/enrollments">‹ Enrollments</a>`,
    pivots = @``,
    headerActions = @`
        @if (snapshot.canExportCa60())
            <a class="app-button app-button--standard" href="/students/${snapshot.studentId()}/ca60.pdf" data-no-boost>@template.layout.icon(name = "picture_as_pdf")Download Michigan CA-60 PDF</a>
        @endif
        <a class="app-button app-button--standard" href="/registrar/records-requests">@template.layout.icon(name = "sync_alt")Records Transfers</a>
    `,
    main = @`
    <div class="rg-page">
        @if (notice != null && !notice.isBlank())
            <div class="rg-banner rg-banner--ok" role="status" data-toast>
                <div class="rg-banner__body">
                    @template.layout.icon(name = "check_circle")
                    <div>
                        <p class="rg-banner__title">${notice}</p>
                        @if (lastDroppedSections != null || lastRecordsRequestId != null || Boolean.TRUE.equals(lastAssetsFlagged))
                            <p class="rg-banner__text">
                                @if (lastDroppedSections != null)Dropped ${lastDroppedSections} section(s). @endif
                                @if (Boolean.TRUE.equals(lastAssetsFlagged))Unreturned equipment flagged for follow-up. @endif
                                @if (lastRecordsRequestId != null)Outbound 14-day records request #${lastRecordsRequestId} created.@endif
                            </p>
                        @endif
                    </div>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="rg-banner rg-banner--danger" role="alert">
                <div class="rg-banner__body">
                    @template.layout.icon(name = "error")
                    <div>
                        <p class="rg-banner__title">${error}</p>
                    </div>
                </div>
            </div>
        @endif

        <section class="rg-student-strip" aria-label="Student identity summary">
            <div class="rg-student-strip__who">
                <h2 class="rg-student-strip__name" data-pii-blur>${snapshot.studentName()}</h2>
                <div class="rg-student-strip__meta b3c-num">
                    <span data-pii-blur>Local ID: <code class="rg-code">${snapshot.localId() != null && !snapshot.localId().isBlank() ? snapshot.localId() : "—"}</code></span>
                    <span data-pii-blur>State ID (UIC): <code class="rg-code">${snapshot.stateId() != null && !snapshot.stateId().isBlank() ? snapshot.stateId() : "Not on file"}</code></span>
                    <span>${snapshot.schoolName() != null ? snapshot.schoolName() : "No school"}</span>
                    <span>Grade ${snapshot.gradeLevel() != null && !snapshot.gradeLevel().isBlank() ? snapshot.gradeLevel() : "—"}</span>
                </div>
            </div>
            <div class="rg-row-actions">
                <span class="b3c-chip ${isWithdrawn ? "b3c-chip--warn" : "b3c-chip--ok"}">${RegistrarLifecycleController.studentStatusLabel(snapshot.status())}</span>
                @if (lastRecordsRequestId != null)
                    <a class="app-button app-button--standard" href="/registrar/records-requests">@template.layout.icon(name = "sync_alt")View Records Request #${lastRecordsRequestId}</a>
                @endif
            </div>
        </section>

        <section class="rg-callout rg-callout--statutory" aria-label="Statutory non-blocking clearance notice">
            <div class="rg-callout__copy">
                @template.layout.icon(name = "info")
                <div>
                    <p class="rg-callout__title">Pending equipment or balances never block a statutory withdrawal</p>
                    <p class="rg-callout__text">Under Michigan law (MCL 380.1135), student exits and cumulative CA-60 transfers proceed immediately regardless of outstanding devices, textbooks, fees, or cafeteria balances. Flagged items remain tracked for follow-up.</p>
                </div>
            </div>
        </section>

        <section class="rg-clearance-grid" aria-label="Holistic student clearance checklist">
            <article class="rg-clearance-card ${scheduleCardClass}">
                <div class="rg-clearance-card__head">
                    <h2 class="rg-clearance-card__title">@template.layout.icon(name = "schedule")Schedule &amp; Enrollment</h2>
                    <span class="b3c-chip ${snapshot.activeSectionCount() > 0 ? "b3c-chip--warn" : "b3c-chip--ok"} b3c-num">${snapshot.activeSectionCount()} active</span>
                </div>
                <p class="rg-clearance-card__metric b3c-num">${snapshot.activeSectionCount()} active class section(s)</p>
                <ul class="rg-clearance-card__list">
                    <li class="rg-clearance-card__kv">
                        <span>Enrollment Status</span>
                        <strong>${RegistrarLifecycleController.studentStatusLabel(snapshot.status())}</strong>
                    </li>
                    <li class="rg-clearance-card__kv">
                        <span>Active Enrollment Start</span>
                        <span class="b3c-num">${enrollmentStartText}</span>
                    </li>
                </ul>
            </article>

            <article class="rg-clearance-card ${assetsCardClass}">
                <div class="rg-clearance-card__head">
                    <h2 class="rg-clearance-card__title">@template.layout.icon(name = "devices")Equipment &amp; Devices</h2>
                    <span class="b3c-chip ${snapshot.unreturnedAssetCount() > 0 ? "b3c-chip--warn" : "b3c-chip--ok"} b3c-num">${snapshot.unreturnedAssetCount()} open</span>
                </div>
                <p class="rg-clearance-card__metric b3c-num">${snapshot.unreturnedAssetCount()} unreturned item(s)</p>
                <ul class="rg-clearance-card__list">
                    <li class="rg-clearance-card__kv">
                        <span>Replacement Value</span>
                        <strong class="b3c-num">${RegistrarLifecycleController.formatMoneyCents(snapshot.assetReplacementTotalCents())}</strong>
                    </li>
                </ul>
                @if (snapshot.unreturnedAssetLabels() != null && !snapshot.unreturnedAssetLabels().isEmpty())
                    <ul class="rg-asset-tags">
                        @for (String assetLabel : snapshot.unreturnedAssetLabels())
                            <li>${assetLabel}</li>
                        @endfor
                    </ul>
                @endif
            </article>

            <article class="rg-clearance-card ${moneyCardClass}">
                <div class="rg-clearance-card__head">
                    <h2 class="rg-clearance-card__title">@template.layout.icon(name = "payments")Fees &amp; Cafeteria</h2>
                    <span class="b3c-chip ${(snapshot.openFeeBalanceCents() > 0 || snapshot.cafeteriaBalanceCents() < 0) ? "b3c-chip--warn" : "b3c-chip--ok"}">${(snapshot.openFeeBalanceCents() > 0 || snapshot.cafeteriaBalanceCents() < 0) ? "Balance Open" : "Clear"}</span>
                </div>
                <p class="rg-clearance-card__metric b3c-num">${RegistrarLifecycleController.formatMoneyCents(snapshot.openFeeBalanceCents())}</p>
                <ul class="rg-clearance-card__list">
                    <li class="rg-clearance-card__kv">
                        <span>Open School Fees</span>
                        <strong class="b3c-num">${RegistrarLifecycleController.formatMoneyCents(snapshot.openFeeBalanceCents())}</strong>
                    </li>
                    <li class="rg-clearance-card__kv">
                        <span>Cafeteria Account Balance</span>
                        <strong class="b3c-num">${RegistrarLifecycleController.formatMoneyCents(snapshot.cafeteriaBalanceCents())}</strong>
                    </li>
                </ul>
            </article>

            <article class="rg-clearance-card ${supportCardClass}">
                <div class="rg-clearance-card__head">
                    <h2 class="rg-clearance-card__title">@template.layout.icon(name = "support")Support / Health / Bus</h2>
                    <span class="b3c-chip ${anySupportFlag ? "b3c-chip--info" : "b3c-chip--ok"}">${anySupportFlag ? "Notify Teams" : "No Active Flags"}</span>
                </div>
                <ul class="rg-clearance-card__list">
                    <li class="rg-clearance-card__kv">
                        <span>Special Education Plan</span>
                        <span class="b3c-chip ${snapshot.hasActiveSpedPlan() ? "b3c-chip--info" : ""}">${snapshot.hasActiveSpedPlan() ? "Active plan on file" : "None"}</span>
                    </li>
                    <li class="rg-clearance-card__kv">
                        <span>Health Alert</span>
                        <span class="b3c-chip ${snapshot.hasActiveHealthAlert() ? "b3c-chip--warn" : ""}">${snapshot.hasActiveHealthAlert() ? "Active alert — notify nurse" : "None"}</span>
                    </li>
                    <li class="rg-clearance-card__kv">
                        <span>Transportation Assignment</span>
                        <span class="b3c-chip ${snapshot.hasActiveTransportAssignment() ? "b3c-chip--info" : ""}">${snapshot.hasActiveTransportAssignment() ? "Active route assigned" : "None"}</span>
                    </li>
                </ul>
            </article>
        </section>

        <section class="b3c-box" aria-labelledby="rg-withdraw-form-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="rg-withdraw-form-title">@template.layout.icon(name = "logout")Execute Holistic Transfer-Out / Withdrawal</h2>
                <span class="b3c-box__meta">Closes active enrollment, optionally drops classes, flags equipment, and logs MCL 380.1135 outbound transfer</span>
            </div>

            @if (!snapshot.canWithdraw())
                <p class="b3c-box__empty">You have read-only access to this withdrawal clearance summary. Contact a registrar with withdrawal permissions to complete the exit.</p>
            @else
                <form method="post" action="/students/${snapshot.studentId()}/withdraw-wizard" class="rg-stack">
                    @template.layout.csrf()

                    <div class="rg-form-grid">
                        <label class="rg-field">
                            <span class="rg-field__label">Exit Date</span>
                            <input class="rg-input b3c-num" type="date" name="exitDate" value="${todayIso}" required>
                            <span class="rg-field__hint">Final date of enrollment at ${snapshot.schoolName() != null ? snapshot.schoolName() : "this school"}.</span>
                        </label>
                        <label class="rg-field">
                            <span class="rg-field__label">Michigan MSDS Exit Code</span>
                            <select class="rg-select" name="exitCode" required>
                                <option value="">Choose an exit code</option>
                                @for (Map.Entry<String, String> entry : exitCodes.entrySet())
                                    <option value="${entry.getKey()}" selected="${"08".equals(entry.getKey())}">${entry.getKey()} — ${entry.getValue()}</option>
                                @endfor
                            </select>
                        </label>
                    </div>

                    <div class="rg-checks-stack" role="group" aria-label="Holistic clearance actions">
                        <label class="rg-check-label">
                            <input type="checkbox" name="dropActiveSections" value="true" checked="${snapshot.activeSectionCount() > 0}">
                            <span>Drop ${snapshot.activeSectionCount()} active class section(s) effective on exit date</span>
                        </label>
                        <label class="rg-check-label">
                            <input type="checkbox" name="flagUnreturnedAssets" value="true" checked="${snapshot.unreturnedAssetCount() > 0}">
                            <span>Flag ${snapshot.unreturnedAssetCount()} unreturned equipment item(s) for follow-up (non-blocking)</span>
                        </label>
                        <label class="rg-check-label">
                            <input type="checkbox" name="createOutboundRecordsRequest" value="true" checked="${snapshot.canCreateRecordsRequest()}" disabled="${!snapshot.canCreateRecordsRequest()}">
                            <span>Create 14-day MCL 380.1135 outbound records transfer request for receiving district</span>
                        </label>
                    </div>

                    <div class="rg-form-grid rg-form-grid--3">
                        <label class="rg-field">
                            <span class="rg-field__label">Receiving District Name</span>
                            <input class="rg-input" type="text" name="destinationDistrictName" maxlength="180" placeholder="e.g. Harbor View Public Schools">
                        </label>
                        <label class="rg-field">
                            <span class="rg-field__label">Receiving EEM Code (optional)</span>
                            <input class="rg-input b3c-num" type="text" name="destinationDistrictCode" maxlength="16" placeholder="e.g. 82010">
                        </label>
                        <label class="rg-field">
                            <span class="rg-field__label">Receiving Registrar Email (optional)</span>
                            <input class="rg-input" type="email" name="destinationContactEmail" maxlength="180" placeholder="records@receiving.edu">
                        </label>
                        <label class="rg-field rg-form-grid__full">
                            <span class="rg-field__label">Withdrawal &amp; Clearance Note (optional)</span>
                            <textarea class="rg-textarea" name="note" maxlength="1000" placeholder="Record transfer verification, parent contact notes, or equipment follow-up details"></textarea>
                        </label>
                    </div>

                    <div class="rg-form-actions">
                        <span class="rg-field__hint">The student's cumulative history, grades, attendance, and CA-60 PDF remain permanently available after withdrawal.</span>
                        <div class="rg-form-actions__group">
                            <button type="submit" class="app-button app-button--danger app-button--main">@template.layout.icon(name = "logout")Complete Holistic Withdrawal</button>
                        </div>
                    </div>
                </form>
            @endif
        </section>
    </div>
    `
)
