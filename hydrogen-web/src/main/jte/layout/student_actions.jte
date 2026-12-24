@param long studentId
@param String qSuffix = ""
@param boolean canEdit = false
@param String absenceLabel = "Log absence"
@param boolean editing = false
@param boolean showAbsence = true
<%-- The record header's buttons: a standard one for the common task, the main one last. --%>
@if (org.hydrogen.web.ui.shell.UiShellContext.isMtssStandalone())
    <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "sync")Synced from ${org.hydrogen.web.ui.shell.UiShellContext.hostSisLabel()}</span>
@else
    @if (showAbsence)
        <a class="app-button app-button--standard" href="/attendance/excuses?studentId=${studentId}">${absenceLabel}</a>
    @endif
    @if (editing)
        <button type="button" class="app-button app-button--main" disabled>Editing</button>
    @elseif (canEdit)
        <a class="app-button app-button--main" href="/students/${studentId}/edit${qSuffix}">@template.layout.icon(name = "edit")Edit Student</a>
    @endif
@endif
