@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.fees.FeeAccessService.DeskAccess
@import org.hydrogen.domain.fees.FeeModels
@import org.hydrogen.domain.fees.FeePhase2Models.BalanceReminderPreview
@import org.hydrogen.domain.fees.FeePhase2Models.ReminderFilter
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param DeskAccess desk
@param List<SchoolOption> schools
@param Long selectedSchoolId
@param String activePivot
@param String notice
@param String error
@param ReminderFilter filter
@param BalanceReminderPreview preview
@param String previewLang
@param String previewText
@template.layout.b3c_shell(
    pageTitle = "Balance reminders",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Fees",
    heading = "Balance reminders",
    stepper = @`<span class="b3c-list-meta"><b>${schoolName}</b> · Multilingual outreach gated by FERPA age 18 and contact preferences</span>`,
    pivots = @`@template.fees.pivots(desk = desk, activePivot = activePivot)`,
    extraCss = "/css/fees.css",
    main = @`
        <div class="fee-page">
            <nav class="fee-subnav" aria-label="Account sections">
                @if (desk.canViewAccounts())
                    <a class="app-button app-button--standard" href="/fees/accounts">Student accounts</a>
                @endif
                <a class="app-button app-button--main" href="/fees/accounts/reminders" aria-current="page">Balance reminders</a>
            </nav>

            @if (error != null && !error.isBlank())
                <div class="fee-banner fee-banner--danger" role="alert"><p class="fee-banner__title">${error}</p></div>
            @elseif (notice != null && !notice.isBlank())
                <div class="fee-banner fee-banner--ok" role="status"><p class="fee-banner__title">${notice}</p></div>
            @elseif (preview.quietHoursActive())
                <div class="fee-banner fee-banner--warn" role="status">
                    <div>
                        <p class="fee-banner__title">Quiet hours active</p>
                        <p class="fee-banner__text">SMS reminders queued now will wait until <span class="b3c-num">${preview.quietHoursNextAllowedLabel()}</span> before delivery.</p>
                    </div>
                </div>
            @endif

            <form class="b3c-filter" method="get" action="/fees/accounts/reminders">
                <div class="app-field">
                    <label class="app-field__label" for="rem-school">School</label>
                    <select class="app-field__select" id="rem-school" name="schoolId">
                        <option value="">All schools</option>
                        @for (var sc : schools)
                            <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId == sc.id()}">${sc.name()}</option>
                        @endfor
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="rem-min">Minimum balance ($)</label>
                    <input class="app-field__input b3c-num" id="rem-min" name="minBalance" inputmode="decimal"
                           value="${filter.minBalance().toPlainString()}">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="rem-days">Days overdue</label>
                    <select class="app-field__select" id="rem-days" name="minDaysOverdue">
                        <option value="0" selected="${filter.minDaysOverdue() == 0}">Any</option>
                        <option value="15" selected="${filter.minDaysOverdue() == 15}">15+ days</option>
                        <option value="30" selected="${filter.minDaysOverdue() == 30}">30+ days</option>
                        <option value="60" selected="${filter.minDaysOverdue() == 60}">60+ days</option>
                    </select>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="rem-ch">Channel</label>
                    <select class="app-field__select" id="rem-ch" name="channelMode">
                        <option value="both" selected="${"both".equals(filter.channelMode())}">Email and SMS</option>
                        <option value="email" selected="${"email".equals(filter.channelMode())}">Email only</option>
                        <option value="sms" selected="${"sms".equals(filter.channelMode())}">SMS only</option>
                    </select>
                </div>
                <input type="hidden" name="previewLang" value="${previewLang}">
                <button type="submit" class="app-button app-button--standard">Apply</button>
            </form>

            <dl class="b3c-figures" aria-label="Reminder compliance summary">
                <div>
                    <dt>Eligible recipients</dt>
                    <dd class="b3c-num">${preview.eligibleRecipientCount()}</dd>
                </div>
                <div class="${preview.suppressedNoContactOrOptOutCount() > 0 ? "fee-fig--warn" : "fee-fig--ok"}">
                    <dt>Suppressed · No contact or opt-out</dt>
                    <dd class="b3c-num">${preview.suppressedNoContactOrOptOutCount()}</dd>
                </div>
                <div class="${preview.suppressedFerpaAge18Count() > 0 ? "fee-fig--warn" : "fee-fig--ok"}">
                    <dt>Suppressed · FERPA age 18</dt>
                    <dd class="b3c-num">${preview.suppressedFerpaAge18Count()}</dd>
                </div>
                <div>
                    <dt>Languages in batch</dt>
                    <dd class="b3c-num">${preview.languageCount()}</dd>
                </div>
            </dl>

            <div class="b3c-cols">
                <section class="b3c-box b3c-box--flush">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title">Recipient preview</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${preview.recipients().size()}</span> row(s)</span>
                    </div>
                    @if (preview.recipients().isEmpty())
                        <p class="b3c-box__empty">No student accounts with open balances match these filters.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Balance reminder recipients">
                            <table class="b3c-table-wide fee-stack">
                                <caption class="b3c-sr-only">Balance reminder recipients</caption>
                                <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Grade</th>
                                    <th scope="col">Open balance</th>
                                    <th scope="col">Language</th>
                                    <th scope="col">Channel</th>
                                    <th scope="col">Delivery status</th>
                                </tr>
                                </thead>
                                <tbody>
                                @for (var r : preview.recipients())
                                    <tr>
                                        <td data-label="Student">
                                            <span data-pii-blur="true">${r.studentDisplayName()}</span>
                                            <span class="b3c-quiet"> · <span class="b3c-num" data-pii-blur="true">${r.sisId()}</span></span>
                                        </td>
                                        <td data-label="Grade" class="b3c-num">${r.gradeLevel() != null ? r.gradeLevel() : "—"}</td>
                                        <td data-label="Open balance" class="b3c-table-wide__num b3c-num">${FeeModels.formatUsd(r.openBalance())}</td>
                                        <td data-label="Language"><span class="b3c-chip">${r.languageCode().toUpperCase()}</span></td>
                                        <td data-label="Channel">${r.channel()}</td>
                                        <td data-label="Delivery status">
                                            <span class="b3c-chip ${"will_send".equals(r.status()) ? "b3c-chip--ok" : "b3c-chip--warn"}">
                                                ${r.statusLabel()}
                                            </span>
                                        </td>
                                    </tr>
                                @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>

                <section class="b3c-box">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title">Multilingual message preview</h2>
                    </div>
                    <nav class="fee-subnav" aria-label="Preview language">
                        <a class="app-button ${"en".equals(previewLang) ? "app-button--main" : "app-button--standard"}"
                           href="/fees/accounts/reminders?minBalance=${filter.minBalance().toPlainString()}&minDaysOverdue=${filter.minDaysOverdue()}&channelMode=${filter.channelMode()}&previewLang=en${selectedSchoolId != null ? "&schoolId=" + selectedSchoolId : ""}">English</a>
                        <a class="app-button ${"es".equals(previewLang) ? "app-button--main" : "app-button--standard"}"
                           href="/fees/accounts/reminders?minBalance=${filter.minBalance().toPlainString()}&minDaysOverdue=${filter.minDaysOverdue()}&channelMode=${filter.channelMode()}&previewLang=es${selectedSchoolId != null ? "&schoolId=" + selectedSchoolId : ""}">Español</a>
                        <a class="app-button ${"ar".equals(previewLang) ? "app-button--main" : "app-button--standard"}"
                           href="/fees/accounts/reminders?minBalance=${filter.minBalance().toPlainString()}&minDaysOverdue=${filter.minDaysOverdue()}&channelMode=${filter.channelMode()}&previewLang=ar${selectedSchoolId != null ? "&schoolId=" + selectedSchoolId : ""}">العربية</a>
                        <a class="app-button ${"bn".equals(previewLang) ? "app-button--main" : "app-button--standard"}"
                           href="/fees/accounts/reminders?minBalance=${filter.minBalance().toPlainString()}&minDaysOverdue=${filter.minDaysOverdue()}&channelMode=${filter.channelMode()}&previewLang=bn${selectedSchoolId != null ? "&schoolId=" + selectedSchoolId : ""}">বাংলা</a>
                    </nav>
                    <div class="fee-preview-card" dir="${"ar".equals(previewLang) ? "rtl" : null}">${previewText}</div>
                    <p class="b3c-quiet">Reminders include only school name, student first name, open balance total, and portal link.</p>

                    <form method="post" action="/fees/accounts/reminders/send">
                        @template.layout.csrf()
                        @if (selectedSchoolId != null)
                            <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                        @endif
                        <input type="hidden" name="minBalance" value="${filter.minBalance().toPlainString()}">
                        <input type="hidden" name="minDaysOverdue" value="${filter.minDaysOverdue()}">
                        <input type="hidden" name="channelMode" value="${filter.channelMode()}">
                        <label class="app-check">
                            <input class="app-check__input" type="checkbox" name="includeAdultStudentEmail" value="true" checked="${filter.includeAdultStudentEmail()}">
                            <span>Also email eligible 18+ students at their district email</span>
                        </label>
                        <div class="fee-form-actions">
                            <button type="submit" class="app-button app-button--main fee-full-btn">@template.layout.icon(name = "send")Queue reminders</button>
                        </div>
                    </form>
                </section>
            </div>
        </div>
    `
)
