@import java.util.List
@import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.ServiceDeliverySession
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param List<ServiceDeliverySession> sessions
@param long actorUserId
@param int eligibleCount
@param int selfLoggedCount
@param String notice = null
@param boolean canViewCaseload = true
@param boolean canViewCompliance = true
@param boolean canViewReferrals = false
@param boolean canViewMdr = false
@param boolean canViewServices = true
@param boolean canViewProgress = false
@param boolean canViewMedicaid = false
@param boolean canViewEl = false
@param boolean canViewPrograms = false
@param boolean canViewStability = false
@param boolean canViewMyReceipts = false
@param boolean canViewReceiptAudit = false
@param boolean canManageSettings = false
<%-- Clinical supervisor co-sign queue for supervised related-service providers (self-cosign strictly blocked). --%>
@template.layout.b3c_shell(
    pageTitle = "Special Ed · Clinical Co-Sign Queue",
    districtName = districtName,
    schoolName = "Special Education",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Special Ed",
    heading = "Clinical supervisor co-sign queue",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${sessions.size()}</b> pending session(s) · <b class="b3c-num">${eligibleCount}</b> ready for your review</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/sped/services">@template.layout.icon(name = "timer")Back to service logs</a>`,
    pivots = @`
        @template.sped.pivots(
            current = "services",
            canViewCaseload = canViewCaseload,
            canViewCompliance = canViewCompliance,
            canViewReferrals = canViewReferrals,
            canViewMdr = canViewMdr,
            canViewServices = canViewServices,
            canViewProgress = canViewProgress,
            canViewMedicaid = canViewMedicaid,
            canViewEl = canViewEl,
            canViewPrograms = canViewPrograms,
            canViewStability = canViewStability,
            canViewMyReceipts = canViewMyReceipts,
            canViewReceiptAudit = canViewReceiptAudit,
            canManageSettings = canManageSettings
        )
    `,
    extraCss = "/css/students.css,/css/sped.css",
    main = @`
        <div class="tier-page">
            @if (notice != null && !notice.isBlank())
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            <dl class="b3c-figures" aria-label="Clinical co-sign queue summary">
                <div class="${sessions.size() > 0 ? "sped-fig--warn" : "sped-fig--ok"}">
                    <dt>Pending co-sign</dt>
                    <dd class="b3c-num">${sessions.size()}</dd>
                </div>
                <div class="${eligibleCount > 0 ? "sped-fig--ok" : ""}">
                    <dt>Eligible for your review</dt>
                    <dd class="b3c-num">${eligibleCount}</dd>
                </div>
                <div>
                    <dt>Self-logged (requires peer supervisor)</dt>
                    <dd class="b3c-num">${selfLoggedCount}</dd>
                </div>
            </dl>

            <nav class="sped-subnav" aria-label="Service delivery sections">
                <a class="app-button app-button--standard" href="/sped/services">@template.layout.icon(name = "timer")Compliance meter &amp; logger</a>
                <a class="app-button app-button--main" href="/sped/services/cosign" aria-current="page">@template.layout.icon(name = "supervisor_account")Supervisor co-sign queue</a>
            </nav>

            <section class="b3c-box sped-touch" aria-labelledby="cosign-queue-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cosign-queue-title">Supervised sessions awaiting review</h2>
                    <span class="b3c-box__meta">Approve to unlock Medicaid SBS eligibility or return for clinical revision</span>
                </div>
                @if (sessions.isEmpty())
                    <p class="b3c-note">No supervised service delivery sessions are awaiting clinical co-sign.</p>
                @else
                    <ul class="sped-session-list">
                        @for (var s : sessions)
                            <li class="sped-session-card">
                                <div class="sped-session-card__head">
                                    <div>
                                        <strong data-pii-blur>${s.studentDisplayName()}</strong>
                                        <span class="sped-subline"><span class="b3c-num" data-pii-blur>${s.studentSisId()}</span> · ${s.serviceType()} · Logged by ${s.providerDisplayName()}</span>
                                    </div>
                                    <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "hourglass_empty")Pending co-sign</span>
                                </div>

                                <dl class="sped-dl">
                                    <div>
                                        <dt>Session date</dt>
                                        <dd class="b3c-num">${s.sessionDate() != null ? s.sessionDate().toString() : "—"}</dd>
                                    </div>
                                    <div>
                                        <dt>Delivered minutes</dt>
                                        <dd class="b3c-num">${s.deliveredMinutes().toPlainString()} min (${s.deliveryMode()})</dd>
                                    </div>
                                    <div>
                                        <dt>CPT / ICD-10</dt>
                                        <dd class="b3c-num">${s.cptHcpcsCode() != null ? s.cptHcpcsCode() : "—"} / ${s.icd10Code() != null ? s.icd10Code() : "—"}</dd>
                                    </div>
                                    <div>
                                        <dt>Group size</dt>
                                        <dd class="b3c-num">${s.groupSize()}</dd>
                                    </div>
                                </dl>

                                @if (s.sessionNote() != null && !s.sessionNote().isBlank())
                                    <p class="b3c-note" data-pii-blur>${s.sessionNote()}</p>
                                @endif

                                @if (s.providerUserId() == actorUserId)
                                    <div class="sped-actions-row">
                                        <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "block")Self-cosign blocked · another clinical supervisor must co-sign this session</span>
                                    </div>
                                @else
                                    <form method="post" action="/sped/services/sessions/${s.id()}/cosign" class="sped-form-grid">
                                        @template.layout.csrf()
                                        <div class="app-field sped-form-grid__full">
                                            <label class="app-field__label" for="cs-note-${s.id()}">Clinical supervisor note (optional for approval, recommended for return)</label>
                                            <textarea id="cs-note-${s.id()}" class="app-field__input app-field__input--multiline" name="supervisorNote" rows="2" maxlength="400" data-pii-blur></textarea>
                                        </div>
                                        <div class="sped-actions-row sped-form-grid__full">
                                            <button type="submit" name="decision" value="return" class="app-button app-button--standard">@template.layout.icon(name = "undo")Return for revision</button>
                                            <button type="submit" name="decision" value="approve" class="app-button app-button--main">@template.layout.icon(name = "verified")Approve and co-sign</button>
                                        </div>
                                    </form>
                                @endif
                            </li>
                        @endfor
                    </ul>
                @endif
            </section>
        </div>
    `
)
