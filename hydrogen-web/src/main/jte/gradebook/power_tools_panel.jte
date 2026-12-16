@import java.util.List
@import org.hydrogen.domain.grading.gradebook.GradebookCalculator
@import org.hydrogen.domain.grading.gradebook.GradebookModels.AssignmentRecord
@import org.hydrogen.domain.grading.gradebook.GradebookModels.GradingPeriodSummary
@import org.hydrogen.domain.grading.gradebook.GradebookModels.SectionSummary
@import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.BulkFillAction
@param SectionSummary section
@param GradingPeriodSummary period
@param List<AssignmentRecord> assignments
@param boolean readOnly
!{var periodQuery = period != null ? "?gradingPeriodId=" + period.id() : "";}
!{var periodIdParam = period != null ? Long.toString(period.id()) : "";}
<details class="gb-menu-wrap" data-gb-tools-menu>
    <summary class="app-button app-button--standard gb-menu-trigger" aria-label="Gradebook tools">
        <span>Tools</span>
        @template.layout.icon(name = "expand_more", extraClass = "gb-menu-caret")
    </summary>
    <div class="gb-menu-panel gb-menu-panel--wide" role="menu" aria-label="Gradebook power tools">
        <div class="gb-menu-head">Gradebook power tools</div>
        <a class="gb-menu-item" role="menuitem" href="/gradebook/sections/${section.sectionId()}/late-policy${periodQuery}">
            @template.layout.icon(name = "rule")
            <span>Late penalty policy</span>
        </a>
        <a class="gb-menu-item" role="menuitem" href="/gradebook/sections/${section.sectionId()}/copy-assignments${periodQuery}">
            @template.layout.icon(name = "content_copy")
            <span>Copy assignments</span>
        </a>
        <a class="gb-menu-item" role="menuitem" href="/gradebook/sections/${section.sectionId()}/attachments${periodQuery}">
            @template.layout.icon(name = "folder")
            <span>Attachments</span>
        </a>
        <a class="gb-menu-item" role="menuitem" href="/gradebook/sections/${section.sectionId()}/missing-work-outreach${periodQuery}">
            @template.layout.icon(name = "campaign")
            <span>Missing-work outreach</span>
        </a>
        <div class="gb-menu-sep" role="separator"></div>
        <a class="gb-menu-item" role="menuitem" href="/attendance/sections/${section.sectionId()}/seating">
            @template.layout.icon(name = "grid_view")
            <span>Seating chart</span>
        </a>
        @if (!readOnly && period != null && !assignments.isEmpty())
            <div class="gb-menu-sep" role="separator"></div>
            <details class="gb-menu-sub" data-gb-bulk-fill-sub>
                <summary class="gb-menu-item gb-menu-item--sub">
                    @template.layout.icon(name = "grading")
                    <span>Bulk fill assignment</span>
                    @template.layout.icon(name = "expand_more", extraClass = "gb-menu-caret")
                </summary>
                <form method="post" action="/gradebook/sections/${section.sectionId()}/scores/bulk-fill" class="gb-bulk-form">
                    @template.layout.csrf()
                    <input type="hidden" name="gradingPeriodId" value="${periodIdParam}">

                    <div class="gb-bulk-field">
                        <label for="gbs-bulk-assignment">Assignment</label>
                        <select id="gbs-bulk-assignment" name="assignmentId" class="app-field__select" required>
                            @for (var asgn : assignments)
                                <option value="${asgn.id()}">${asgn.title()} (${GradebookCalculator.formatCompact(asgn.pointsPossible())} pts)</option>
                            @endfor
                        </select>
                    </div>

                    <div class="gb-bulk-field">
                        <label for="gbs-bulk-action">Fill action</label>
                        <select id="gbs-bulk-action" name="action" class="app-field__select" required>
                            @for (var act : BulkFillAction.values())
                                <option value="${act.paramValue()}">${act.label()}</option>
                            @endfor
                        </select>
                    </div>

                    <div class="gb-bulk-field">
                        <label for="gbs-bulk-score">Score value (for Fill blank cells with score)</label>
                        <input id="gbs-bulk-score" name="scoreValue" type="number" step="0.01" min="0" max="999999.99" class="app-field__input" placeholder="Numeric score">
                    </div>

                    <button type="submit" class="app-button app-button--standard gb-bulk-submit">
                        @template.layout.icon(name = "task_alt")Apply bulk fill
                    </button>
                </form>
            </details>
        @endif
    </div>
</details>
