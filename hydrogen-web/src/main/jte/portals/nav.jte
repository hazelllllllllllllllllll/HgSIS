@import org.hydrogen.web.portals.PortalChromeModel
@param long studentId
@param String studentDisplayName
@param String gradeLevel = null
@param String schoolName = null
@param String sisId = null
@param String activeTab = "overview"
@param PortalChromeModel portalChrome = null
@param boolean showAcademics = true
@param boolean showAttendance = true
@param boolean showHousehold = true
@param boolean showSupport = true
@param boolean showHallPass = false
@param int supportBadge = 0
@param boolean showMessages = true
@param int unreadMessageCount = 0
!{boolean mtssOnly = org.hydrogen.web.ui.shell.UiShellContext.isMtssStandalone();
  boolean academicsVisible = !mtssOnly && (portalChrome != null ? portalChrome.showAcademics() : showAcademics);
  boolean attendanceVisible = !mtssOnly && (portalChrome != null ? portalChrome.showAttendance() : showAttendance);
  boolean householdVisible = !mtssOnly && (portalChrome != null ? portalChrome.showHousehold() : showHousehold);
  boolean supportVisible = mtssOnly || (portalChrome != null ? portalChrome.showSupport() : showSupport);
  boolean hallPassVisible = !mtssOnly && (showHallPass || (portalChrome != null && portalChrome.studentViewer()));
  boolean messagesVisible = portalChrome != null ? portalChrome.showMessages() : (showMessages && !hallPassVisible);
  int effectiveBadge = supportBadge > 0 ? supportBadge : (portalChrome != null ? portalChrome.pendingActionCount() : 0);
  int effectiveUnreadMessages = unreadMessageCount > 0 ? unreadMessageCount : (portalChrome != null ? portalChrome.unreadMessageCount() : 0);}
<div class="pt-context">
    <div class="pt-context__identity">
        <h1 class="pt-strip__name" data-pii-blur>${studentDisplayName}</h1>
        <p class="pt-strip__meta">
            Grade <b class="b3c-num">${gradeLevel != null && !gradeLevel.isBlank() ? gradeLevel : "—"}</b>
            @if (schoolName != null && !schoolName.isBlank()) · ${schoolName}@endif
            @if (sisId != null && !sisId.isBlank()) · ID <b class="b3c-num" data-pii-blur>${sisId}</b>@endif
        </p>
    </div>
    @if (portalChrome != null && portalChrome.hasMultipleChildren())
        <a class="app-button app-button--text" href="/portal">@template.layout.icon(name = "arrow_back")All children</a>
    @endif
</div>
<nav class="pt-tabs" aria-label="Student portal sections">
    <a class="pt-tab" href="/portal/students/${studentId}" aria-current="${"overview".equals(activeTab) ? "page" : null}">
        @template.layout.icon(name = "grid_view")Overview
    </a>
    @if (academicsVisible)
        <a class="pt-tab" href="/portal/students/${studentId}/academics" aria-current="${"academics".equals(activeTab) ? "page" : null}">
            @template.layout.icon(name = "school")Academics
        </a>
    @endif
    @if (attendanceVisible)
        <a class="pt-tab" href="/portal/students/${studentId}/attendance" aria-current="${"attendance".equals(activeTab) ? "page" : null}">
            @template.layout.icon(name = "event_available")Attendance &amp; Dismissal
        </a>
    @endif
    @if (householdVisible)
        <a class="pt-tab" href="/portal/students/${studentId}/household" aria-current="${"household".equals(activeTab) ? "page" : null}">
            @template.layout.icon(name = "payments")Meals, Fees &amp; Devices
        </a>
    @endif
    @if (supportVisible)
        <a class="pt-tab" href="/portal/students/${studentId}/support" aria-current="${"support".equals(activeTab) ? "page" : null}">
            @template.layout.icon(name = "assignment_ind")Health &amp; Support
            @if (effectiveBadge > 0)
                <span class="pt-tab__badge">${effectiveBadge}</span>
            @endif
        </a>
    @endif
    @if (hallPassVisible)
        <a class="pt-tab" href="/portal/students/${studentId}/hall-pass" aria-current="${"hall_pass".equals(activeTab) ? "page" : null}">
            @template.layout.icon(name = "badge")Hall Pass
        </a>
    @endif
    @if (messagesVisible)
        <a class="pt-tab" href="/portal/messages" aria-current="${"messages".equals(activeTab) ? "page" : null}">
            @template.layout.icon(name = "mail")Messages
            @if (effectiveUnreadMessages > 0)
                <span class="pt-tab__badge">${effectiveUnreadMessages}</span>
            @endif
        </a>
    @endif
</nav>
