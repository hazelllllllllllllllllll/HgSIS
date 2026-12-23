@import java.math.BigDecimal
@import java.util.List
@import org.hydrogen.domain.sped.PlanServiceLog
@import org.hydrogen.web.sped.SpedLabels
@param List<PlanServiceLog> activeServices
@param BigDecimal totalWeeklyMinutes
@param BigDecimal totalMonthlyMinutes
@param String prevSection
@param String nextSection
@param String studioBase
@param String modeSuffix
@param String modeValue
<section class="sped-editor-panel" aria-labelledby="ed-svc-title">
    <div class="sped-editor-panel__head">
        <div>
            <h2 class="sped-editor-panel__title" id="ed-svc-title">6. Related Services &amp; Service Minutes</h2>
            <p class="sped-editor-panel__sub">Prescribed special education programs and related service allocations.</p>
        </div>
    </div>

    <div class="sped-services-summary">
        <span>Total Prescribed Minutes</span>
        <span class="b3c-num">${totalWeeklyMinutes.stripTrailingZeros().toPlainString()} min/week · ${totalMonthlyMinutes.stripTrailingZeros().toPlainString()} min/month (${activeServices.size()} active)</span>
    </div>

    @if (!activeServices.isEmpty())
        <div class="sped-item-stack">
            @for (var svc : activeServices)
                <article class="sped-item-card">
                    <div class="sped-item-card__head">
                        <div>
                            <h3 class="sped-item-card__title">${svc.serviceType()} · <span class="b3c-num">${svc.minutesPerPeriod().stripTrailingZeros().toPlainString()}</span> min ${SpedLabels.serviceFrequency(svc.frequencyUnit())}</h3>
                            <p class="sped-item-card__meta">${svc.providerRole() != null ? svc.providerRole() : "Provider not specified"} · ${SpedLabels.serviceSetting(svc.setting())}</p>
                        </div>
                        <div class="sped-item-card__actions">
                            <form method="post" action="${studioBase}/services/${svc.id()}/deactivate" class="sped-inline-form" data-studio-ajax="true">
                                @template.layout.csrf()
                                <input type="hidden" name="mode" value="${modeValue}">
                                <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "delete")Remove</button>
                            </form>
                        </div>
                    </div>
                    <details class="b3c-details">
                        <summary>Edit service</summary>
                        <div class="b3c-details__body">
                            <form method="post" action="${studioBase}/services/${svc.id()}/update" class="sped-studio-fields" data-studio-form data-studio-ajax="true">
                                @template.layout.csrf()
                                <input type="hidden" name="mode" value="${modeValue}">
                                <div class="app-field">
                                    <label class="app-field__label" for="sv-type-${svc.id()}">Service type</label>
                                    <input id="sv-type-${svc.id()}" class="app-field__input" type="text" name="serviceType" maxlength="100" value="${svc.serviceType()}" required>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="sv-role-${svc.id()}">Provider role</label>
                                    <input id="sv-role-${svc.id()}" class="app-field__input" type="text" name="providerRole" maxlength="100" value="${svc.providerRole() != null ? svc.providerRole() : ""}">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="sv-min-${svc.id()}">Minutes per period</label>
                                    <input id="sv-min-${svc.id()}" class="app-field__input b3c-num" type="number" step="0.25" min="0" name="minutesPerPeriod" value="${svc.minutesPerPeriod().toPlainString()}" required>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="sv-freq-${svc.id()}">Frequency</label>
                                    <select id="sv-freq-${svc.id()}" class="app-field__select" name="frequencyUnit">
                                        <option value="week" selected="${"week".equalsIgnoreCase(svc.frequencyUnit())}">Per week</option>
                                        <option value="month" selected="${"month".equalsIgnoreCase(svc.frequencyUnit())}">Per month</option>
                                        <option value="grading_period" selected="${"grading_period".equalsIgnoreCase(svc.frequencyUnit())}">Per grading period</option>
                                    </select>
                                </div>
                                <div class="app-field sped-studio-fields__full">
                                    <label class="app-field__label" for="sv-set-${svc.id()}">Setting</label>
                                    <input id="sv-set-${svc.id()}" class="app-field__input" type="text" name="setting" maxlength="100" value="${svc.setting() != null ? svc.setting() : ""}">
                                </div>
                                <div class="sped-studio-fields__full">
                                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save service</button>
                                </div>
                            </form>
                        </div>
                    </details>
                </article>
            @endfor
        </div>
    @endif

    <details class="b3c-details" open="${activeServices.isEmpty()}">
        <summary>+ Add related service</summary>
        <div class="b3c-details__body">
            <form method="post" action="${studioBase}/services/add" class="sped-studio-fields" data-studio-form data-studio-ajax="true">
                @template.layout.csrf()
                <input type="hidden" name="mode" value="${modeValue}">
                <div class="app-field">
                    <label class="app-field__label" for="ns-type">Service type</label>
                    <input id="ns-type" class="app-field__input" type="text" name="serviceType" maxlength="100" placeholder="Speech-Language Therapy, OT, Resource Room…" required>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ns-role">Provider role</label>
                    <input id="ns-role" class="app-field__input" type="text" name="providerRole" maxlength="100" placeholder="SLP, OT, Special Ed Teacher">
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ns-min">Minutes per period</label>
                    <input id="ns-min" class="app-field__input b3c-num" type="number" step="0.25" min="0" name="minutesPerPeriod" required>
                </div>
                <div class="app-field">
                    <label class="app-field__label" for="ns-freq">Frequency</label>
                    <select id="ns-freq" class="app-field__select" name="frequencyUnit" required>
                        <option value="week">Per week</option>
                        <option value="month">Per month</option>
                        <option value="grading_period">Per grading period</option>
                    </select>
                </div>
                <div class="app-field sped-studio-fields__full">
                    <label class="app-field__label" for="ns-set">Setting</label>
                    <input id="ns-set" class="app-field__input" type="text" name="setting" maxlength="100" placeholder="Small group, Push-in, Resource room…">
                </div>
                <div class="sped-studio-fields__full">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Add service</button>
                </div>
            </form>
        </div>
    </details>

    <div class="sped-editor-footer">
        <div class="sped-editor-footer__group">
            @if (prevSection != null)
                <a class="app-button app-button--standard" href="${studioBase}?section=${prevSection}${modeSuffix}" data-studio-nav-link>‹ Prev</a>
            @endif
        </div>
        <div class="sped-editor-footer__group">
            @if (nextSection != null)
                <a class="app-button app-button--standard" href="${studioBase}?section=${nextSection}${modeSuffix}" data-studio-nav-link>Next ›</a>
            @endif
        </div>
    </div>
</section>
