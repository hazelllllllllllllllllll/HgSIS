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
<div class="gbs-powerbar" aria-label="Gradebook power tools">
    <div class="gbs-powerbar__group">
        <span class="gbs-powerbar__label">Power tools</span>
        <a class="app-button app-button--standard" href="/gradebook/sections/${section.sectionId()}/copy-assignments${periodQuery}">
            @template.layout.icon(name = "content_copy")Copy assignments
        </a>
        <a class="app-button app-button--standard" href="/gradebook/sections/${section.sectionId()}/late-policy${periodQuery}">
            @template.layout.icon(name = "rule")Late penalty
        </a>
        <a class="app-button app-button--standard" href="/gradebook/sections/${section.sectionId()}/attachments${periodQuery}">
            @template.layout.icon(name = "folder")Attachments
        </a>
        <a class="app-button app-button--standard" href="/gradebook/sections/${section.sectionId()}/missing-work-outreach${periodQuery}">
            @template.layout.icon(name = "campaign")Missing-work outreach
        </a>
    </div>
    <div class="gbs-powerbar__group">
        <a class="app-button app-button--text" href="/attendance/sections/${section.sectionId()}/seating">
            @template.layout.icon(name = "grid_view")Seating chart
        </a>
    </div>
</div>

@if (!readOnly && period != null && !assignments.isEmpty())
    <details class="b3c-details gbs-bulk-fill">
        <summary>@template.layout.icon(name = "grading")Bulk fill assignment</summary>
        <div class="b3c-details__body">
            <form method="post" action="/gradebook/sections/${section.sectionId()}/scores/bulk-fill" class="gbs-form-grid">
                @template.layout.csrf()
                <input type="hidden" name="gradingPeriodId" value="${periodIdParam}">

                <div class="app-field">
                    <label for="gbs-bulk-assignment">Assignment</label>
                    <select id="gbs-bulk-assignment" name="assignmentId" class="app-field__select" required>
                        @for (var asgn : assignments)
                            <option value="${asgn.id()}">${asgn.title()} (${GradebookCalculator.formatCompact(asgn.pointsPossible())} pts)</option>
                        @endfor
                    </select>
                </div>

                <div class="app-field">
                    <label for="gbs-bulk-action">Fill action</label>
                    <select id="gbs-bulk-action" name="action" class="app-field__select" required>
                        @for (var act : BulkFillAction.values())
                            <option value="${act.paramValue()}">${act.label()}</option>
                        @endfor
                    </select>
                </div>

                <div class="app-field gbs-form-grid__full">
                    <label for="gbs-bulk-score">Score value (used only for Fill blank cells with score)</label>
                    <input id="gbs-bulk-score" name="scoreValue" type="number" step="0.01" min="0" max="999999.99" class="app-field__input" placeholder="Leave blank unless filling blank cells with a numeric score">
                    <p class="gbs-field-hint">Existing student scores are preserved for fill-blank actions. Set all full credit and Clear column update every student in the active roster.</p>
                </div>

                <div class="gbs-form-actions">
                    <button type="submit" class="app-button app-button--standard">
                        @template.layout.icon(name = "task_alt")Apply bulk fill
                    </button>
                </div>
            </form>
        </div>
    </details>
@endif
