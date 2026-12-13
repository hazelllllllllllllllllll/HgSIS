@param String module
@param String activeModule
@param String currentPath
!{
    String iconName = switch (module) {
        case "Home" -> "grid_view";
        case "Students" -> "school";
        case "Attendance" -> "fact_check";
        case "Gradebook" -> "grading";
        case "Scheduling" -> "calendar_month";
        case "Special Ed" -> "accessibility_new";
        case "Outreach" -> "campaign";
        case "Data" -> "analytics";
        case "Roles" -> "admin_panel_settings";
        default -> "apps";
    };
}
<%-- One module in quick launch and in the phone menu: the current one as the earlier shell printed it (pages and
     tests on the in-flight branches look for that span), others a link where this build has the module, else words. --%>
@if (module.equals(activeModule))
    <li><span class="b3c-tab is-active" aria-current="page">@template.layout.icon(name = iconName)${module}</span></li>
@elseif (module.equals("Home"))
    <li><a class="frame-menu-item" href="/home">@template.layout.icon(name = iconName)${module}</a></li>
@elseif (module.equals("Students"))
    <li><a class="frame-menu-item" href="/students">@template.layout.icon(name = iconName)${module}</a></li>
@elseif (module.equals("Attendance"))
    <li><a class="frame-menu-item" href="/attendance/clerk">@template.layout.icon(name = iconName)${module}</a></li>
@elseif (module.equals("Scheduling"))
    <li><a class="frame-menu-item" href="/scheduling">@template.layout.icon(name = iconName)${module}</a></li>
@elseif (module.equals("Roles"))
    <li><a class="frame-menu-item" href="/district/roles">@template.layout.icon(name = iconName)${module}</a></li>
@else
    <li><span class="frame-menu-item b3c-menu-off" aria-disabled="true" title="Not available in this build">@template.layout.icon(name = iconName)${module}</span></li>
@endif
