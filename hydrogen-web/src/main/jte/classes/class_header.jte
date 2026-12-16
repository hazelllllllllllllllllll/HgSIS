@import org.hydrogen.domain.classes.ClassWorkspaceModels.ClassHeaderContext
@param ClassHeaderContext header
@param String activeTab
@param String dateParam = null
@param boolean showDeskModeToggle = false
@param boolean deskMode = false
@param boolean privacyBlurred = false
@param String deskModeHref = null
!{
    String safeTab = (activeTab == null || activeTab.isBlank()) ? "attendance" : activeTab.trim();
    String safeDate = (dateParam != null && !dateParam.isBlank()) ? dateParam.trim() : null;
    String resolvedDeskHref = (deskModeHref != null && !deskModeHref.isBlank())
            ? deskModeHref
            : ("/classes/" + header.sectionId() + "/roster" + (deskMode ? "" : "?deskMode=1"));
}
<%-- Shared Unified Class Workspace Header: renders the page's single <h1> inside the Class Name dropdown
     (or directly when only one class is accessible). Used with heading = null in b3c_shell. --%>
<section class="cls-header" aria-label="Class workspace header" data-cls-header>
    <div class="cls-header__main">
        <div class="cls-header__title-row">
            @if (header.accessibleClasses().size() > 1)
                <details class="cls-picker" data-cls-picker>
                    <summary class="cls-picker__trigger" aria-label="Switch class: ${header.courseTitle()}">
                        <h1 class="cls-picker__title">${header.courseTitle()}</h1>
                        @template.layout.icon(name = "expand_more", extraClass = "cls-picker__caret")
                    </summary>
                    <div class="cls-picker__menu" role="menu" aria-label="Switch to another class">
                        <div class="cls-picker__head">Switch class</div>
                        @for (var c : header.accessibleClasses())
                            !{boolean isCurrent = c.sectionId() == header.sectionId();}
                            !{String switchHref = "/classes/switch?sectionId=" + c.sectionId() + "&tab=" + safeTab + (safeDate != null ? "&date=" + safeDate : "");}
                            <a class="cls-picker__item${isCurrent ? " is-active" : ""}"
                               role="menuitem"
                               aria-current="${isCurrent ? "true" : null}"
                               href="${switchHref}">
                                <span class="cls-picker__item-main">
                                    <span class="cls-picker__item-title">${c.courseTitle()}</span>
                                    <span class="cls-picker__item-sub">
                                        <span class="b3c-num">${c.courseCode()} §${c.sectionNumber()}</span>@if (c.room() != null && !c.room().isBlank()) · Room ${c.room()}@endif · ${c.schoolName()}
                                    </span>
                                </span>
                                @if (c.periodLabel() != null && !c.periodLabel().isBlank())
                                    <span class="cls-picker__period b3c-num">${c.periodLabel()}</span>
                                @endif
                            </a>
                        @endfor
                    </div>
                </details>
            @else
                <h1 class="cls-picker__title">${header.courseTitle()}</h1>
            @endif

            @if (header.attendanceSubmittedToday())
                <span class="b3c-chip b3c-chip--ok" data-cls-att-status="submitted">
                    @template.layout.icon(name = "check")Attendance Submitted
                </span>
            @else
                <span class="b3c-chip b3c-chip--warn" data-cls-att-status="pending">
                    @template.layout.icon(name = "schedule")Attendance Pending
                </span>
            @endif
        </div>

        <p class="cls-header__meta">
            <strong class="b3c-num">${header.courseCode()} §${header.sectionNumber()}</strong>
            <span>${header.schoolName()}</span>
            @if (header.room() != null && !header.room().isBlank())
                <span>Room ${header.room()}</span>
            @endif
            @if (header.periodLabel() != null && !header.periodLabel().isBlank())
                <span class="b3c-num">${header.periodLabel()}</span>
            @endif
            <span><span class="b3c-num">${header.enrolledCount()}</span> ${header.enrolledCount() == 1 ? "student" : "students"}</span>
        </p>
    </div>

    @if (showDeskModeToggle)
        <div class="cls-header__actions">
            @if (privacyBlurred)
                <span class="b3c-chip cls-desk-locked" aria-disabled="true" data-cls-desk-locked>
                    @template.layout.icon(name = "lock")Privacy Mode active — Desk Mode locked
                </span>
            @else
                <a class="app-button ${deskMode ? "app-button--main" : "app-button--standard"}"
                   href="${resolvedDeskHref}"
                   aria-pressed="${deskMode ? "true" : "false"}"
                   data-cls-desk-toggle>
                    @if (deskMode)
                        @template.layout.icon(name = "visibility")Private Desk Mode: ON
                    @else
                        @template.layout.icon(name = "verified")Smart-Board Safe: ON
                    @endif
                </a>
            @endif
        </div>
    @endif
</section>
