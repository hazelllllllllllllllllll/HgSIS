@import org.hydrogen.domain.classes.ClassWorkspaceModels.ClassHeaderContext
@param ClassHeaderContext header
@param String activeTab
@param String dateParam = null
!{
    String tab = activeTab == null ? "" : activeTab.trim();
    String dateQuery = (dateParam != null && !dateParam.isBlank()) ? "?date=" + dateParam.trim() : "";
}
<%-- Unified Class Workspace 7-Tab Pivot Bar: flat .b3c-pivots links with aria-current="page" on activeTab. --%>
<a class="app-pivot cls-pivot"
   href="/attendance/sections/${header.sectionId()}${dateQuery}"
   aria-current="${"attendance".equals(tab) ? "page" : null}">
    <span>Attendance</span>
    @if (header.attendanceSubmittedToday())
        <span class="cls-pivot__badge cls-pivot__badge--ok b3c-num">${header.presentToday()}/${header.enrolledCount()} P</span>
    @endif
</a>
<a class="app-pivot cls-pivot"
   href="/attendance/sections/${header.sectionId()}/seating${dateQuery}"
   aria-current="${"seating".equals(tab) ? "page" : null}">
    <span>Seating chart</span>
</a>
<a class="app-pivot cls-pivot"
   href="/gradebook/sections/${header.sectionId()}"
   aria-current="${"gradebook".equals(tab) ? "page" : null}">
    <span>Gradebook</span>
    @if (header.missingAssignmentCount() > 0)
        <span class="cls-pivot__badge cls-pivot__badge--warn b3c-num">${header.missingAssignmentCount()} Missing</span>
    @endif
</a>
@if (header.lmsCourseworkUrl() != null && !header.lmsCourseworkUrl().isBlank())
    <a class="app-pivot cls-pivot"
       href="${header.lmsCourseworkUrl()}"
       aria-current="${"coursework".equals(tab) ? "page" : null}">
        <span>Coursework</span>
    </a>
@endif
@if (header.standardsEnabled())
    <a class="app-pivot cls-pivot"
       href="/standards/sections/${header.sectionId()}"
       aria-current="${"standards".equals(tab) ? "page" : null}">
        <span>Standards</span>
    </a>
@endif
<a class="app-pivot cls-pivot"
   href="/classes/${header.sectionId()}/roster"
   aria-current="${"roster".equals(tab) ? "page" : null}">
    <span>Roster &amp; Support</span>
    @if (header.iepCount() > 0)
        <span class="cls-pivot__badge cls-pivot__badge--plan b3c-num">${header.iepCount()} IEP</span>
    @endif
</a>
<a class="app-pivot cls-pivot"
   href="/classes/${header.sectionId()}/sub-binder"
   aria-current="${"sub-binder".equals(tab) ? "page" : null}">
    <span>Sub Binder</span>
</a>
<a class="app-pivot cls-pivot"
   href="/classes/${header.sectionId()}/messages"
   aria-current="${"messages".equals(tab) ? "page" : null}">
    <span>Messages &amp; Reports</span>
</a>
