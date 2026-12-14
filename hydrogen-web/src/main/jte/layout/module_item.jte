@param String module
@param String activeModule
@param String currentPath
!{
    String href = switch (module) {
        case "Home" -> "/home";
        case "Students" -> "/students";
        case "Pre-Enrollment" -> "/pre-enrollment";
        case "Attendance" -> "/attendance/clerk";
        case "Gradebook" -> "/gradebook";
        case "Standards" -> "/district/standards";
        case "Report Cards" -> "/report-cards";
        case "Scheduling" -> "/scheduling";
        case "Transportation" -> "/transportation";
        case "Discipline" -> "/discipline";
        case "Special Ed" -> "/sped";
        case "Health" -> "/health";
        case "Counseling" -> "/counseling";
        case "Substitutes" -> "/substitutes";
        case "Outreach" -> "/outreach";
        case "Cafeteria" -> "/cafeteria";
        case "Fees" -> "/fees";
        case "Assets" -> "/assets";
        case "Visitors" -> "/visitors";
        case "Data" -> "/data";
        case "Integrations" -> "/integrations";
        case "Calendar" -> "/district/calendar";
        case "Staff" -> "/district/staff";
        case "Roles" -> "/district/roles";
        default -> null;
    };
}
<%-- One module in quick launch and in the phone menu, as words only (the Rails SIS's quick launch has no icons, and
     the module glyphs were noise): the current one as the earlier shell printed it (pages and tests on the in-flight
     branches look for that span), every other module a link (all nine are live in this build); the quiet-words branch stays for a module name this build does not know. --%>
@if (module.equals(activeModule))
    <li><span class="b3c-tab is-active" aria-current="page">${module}</span></li>
@elseif (href != null)
    <li><a class="frame-menu-item" href="${href}">${module}</a></li>
@else
    <li><span class="frame-menu-item b3c-menu-off" aria-disabled="true" title="Not available in this build">${module}</span></li>
@endif
