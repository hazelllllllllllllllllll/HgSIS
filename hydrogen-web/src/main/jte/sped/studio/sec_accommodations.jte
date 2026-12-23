@import java.util.List
@import org.hydrogen.domain.sped.SupportPlanService.DetailedPlanAccommodation
@import org.hydrogen.web.sped.SpedLabels
@param List<DetailedPlanAccommodation> detailedAccommodations
@param String prevSection
@param String nextSection
@param String studioBase
@param String modeSuffix
@param String modeValue
<section class="sped-editor-panel" aria-labelledby="ed-accomm-title">
    <div class="sped-editor-panel__head">
        <div>
            <h2 class="sped-editor-panel__title" id="ed-accomm-title">Accommodations &amp; Testing</h2>
            <p class="sped-editor-panel__sub">Shared with classroom teachers (Tier 1) and optional host schools without disclosing diagnosis.</p>
        </div>
        <span class="b3c-chip b3c-num">${detailedAccommodations.size()} active</span>
    </div>

    <div class="sped-presets">
        <p class="sped-presets__title">Quick-pick common accommodations</p>
        <div class="sped-presets__list">
            @for (var preset : SpedLabels.accommodationPresets())
                <button type="button" class="sped-preset-btn"
                        data-accomm-preset
                        data-preset-category="${preset.category()}"
                        data-preset-scope="${preset.scope()}"
                        data-preset-description="${preset.description()}">
                    + ${SpedLabels.accommodationCategory(preset.category())}: ${preset.description().length() > 46 ? preset.description().substring(0, 46) + "…" : preset.description()}
                </button>
            @endfor
        </div>
    </div>

    <form method="post" action="${studioBase}/accommodations/add" class="sped-studio-fields" data-studio-form data-studio-ajax="true" data-accomm-add-form>
        @template.layout.csrf()
        <input type="hidden" name="mode" value="${modeValue}">
        <div class="app-field">
            <label class="app-field__label" for="na-cat">Category</label>
            <select id="na-cat" class="app-field__select" name="category" required>
                <option value="instructional">Instructional</option>
                <option value="testing">Testing</option>
                <option value="behavioral">Behavioral</option>
                <option value="assistive_tech">Assistive Tech</option>
                <option value="environmental">Environmental</option>
            </select>
        </div>
        <div class="app-field">
            <label class="app-field__label" for="na-scope">Scope</label>
            <select id="na-scope" class="app-field__select" name="accommodationScope">
                <option value="classroom">Classroom</option>
                <option value="district_assessment">District assessment</option>
                <option value="state_assessment">State assessment</option>
                <option value="all">All settings</option>
            </select>
        </div>
        <div class="app-field sped-studio-fields__full">
            <label class="app-field__label" for="na-desc">Accommodation description</label>
            <input id="na-desc" class="app-field__input" type="text" name="description" maxlength="1000" required placeholder="Pick a preset above or type an accommodation…">
        </div>
        <div class="app-field">
            <label class="app-field__label" for="na-freq">Frequency / condition (optional)</label>
            <input id="na-freq" class="app-field__input" type="text" name="frequencyOrCondition" maxlength="300" placeholder="All timed assessments, daily…">
        </div>
        <div class="app-field">
            <label class="app-check">
                <input class="app-check__input" type="checkbox" name="appliesToHostSchools" value="true" checked>
                <span>Share with host &amp; visiting schools</span>
            </label>
            <label class="app-check">
                <input class="app-check__input" type="checkbox" name="modification" value="true">
                <span>Curriculum modification</span>
            </label>
        </div>
        <div class="sped-studio-fields__full">
            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "add")Add accommodation</button>
        </div>
    </form>

    @if (!detailedAccommodations.isEmpty())
        <div class="sped-item-stack">
            @for (var acc : detailedAccommodations)
                <article class="sped-item-card">
                    <div class="sped-item-card__head">
                        <div>
                            <h3 class="sped-item-card__title">${acc.description()}</h3>
                            <p class="sped-item-card__meta">
                                ${SpedLabels.accommodationCategory(acc.category())}
                                · ${SpedLabels.accommodationScope(acc.accommodationScope())}
                                · ${acc.appliesToHostSchools() ? "Shared with host schools" : "Home school only"}
                                @if (acc.modification()) · Modification@endif
                            </p>
                        </div>
                        <div class="sped-item-card__actions">
                            <form method="post" action="${studioBase}/accommodations/${acc.id()}/deactivate" class="sped-inline-form" data-studio-ajax="true">
                                @template.layout.csrf()
                                <input type="hidden" name="mode" value="${modeValue}">
                                <button type="submit" class="app-button app-button--text">@template.layout.icon(name = "delete")Remove</button>
                            </form>
                        </div>
                    </div>
                    <details class="b3c-details">
                        <summary>Edit accommodation</summary>
                        <div class="b3c-details__body">
                            <form method="post" action="${studioBase}/accommodations/${acc.id()}/update" class="sped-studio-fields" data-studio-form data-studio-ajax="true">
                                @template.layout.csrf()
                                <input type="hidden" name="mode" value="${modeValue}">
                                <div class="app-field">
                                    <label class="app-field__label" for="ac-cat-${acc.id()}">Category</label>
                                    <select id="ac-cat-${acc.id()}" class="app-field__select" name="category">
                                        <option value="instructional" selected="${"instructional".equalsIgnoreCase(acc.category())}">Instructional</option>
                                        <option value="testing" selected="${"testing".equalsIgnoreCase(acc.category())}">Testing</option>
                                        <option value="behavioral" selected="${"behavioral".equalsIgnoreCase(acc.category())}">Behavioral</option>
                                        <option value="assistive_tech" selected="${"assistive_tech".equalsIgnoreCase(acc.category())}">Assistive Tech</option>
                                        <option value="environmental" selected="${"environmental".equalsIgnoreCase(acc.category())}">Environmental</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="ac-scope-${acc.id()}">Scope</label>
                                    <select id="ac-scope-${acc.id()}" class="app-field__select" name="accommodationScope">
                                        <option value="classroom" selected="${"classroom".equalsIgnoreCase(acc.accommodationScope())}">Classroom</option>
                                        <option value="district_assessment" selected="${"district_assessment".equalsIgnoreCase(acc.accommodationScope())}">District assessment</option>
                                        <option value="state_assessment" selected="${"state_assessment".equalsIgnoreCase(acc.accommodationScope())}">State assessment</option>
                                        <option value="all" selected="${"all".equalsIgnoreCase(acc.accommodationScope())}">All settings</option>
                                    </select>
                                </div>
                                <div class="app-field sped-studio-fields__full">
                                    <label class="app-field__label" for="ac-desc-${acc.id()}">Description</label>
                                    <input id="ac-desc-${acc.id()}" class="app-field__input" type="text" name="description" maxlength="1000" value="${acc.description()}" required>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="ac-freq-${acc.id()}">Frequency / condition</label>
                                    <input id="ac-freq-${acc.id()}" class="app-field__input" type="text" name="frequencyOrCondition" maxlength="300" value="${acc.frequencyOrCondition() != null ? acc.frequencyOrCondition() : ""}">
                                </div>
                                <div class="app-field">
                                    <label class="app-check">
                                        <input class="app-check__input" type="checkbox" name="appliesToHostSchools" value="true" checked="${acc.appliesToHostSchools()}">
                                        <span>Share with host schools</span>
                                    </label>
                                    <label class="app-check">
                                        <input class="app-check__input" type="checkbox" name="modification" value="true" checked="${acc.modification()}">
                                        <span>Curriculum modification</span>
                                    </label>
                                </div>
                                <div class="sped-studio-fields__full">
                                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save accommodation</button>
                                </div>
                            </form>
                        </div>
                    </details>
                </article>
            @endfor
        </div>
    @endif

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
