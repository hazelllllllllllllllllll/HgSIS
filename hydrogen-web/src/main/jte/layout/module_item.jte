@param String module
@param String activeModule
@param String currentPath
!{
    String href = switch (module) {
        case "Home" -> "/home";
        case "Students" -> "/students";
        case "Attendance" -> "/attendance/clerk";
        case "Scheduling" -> "/scheduling";
        case "Roles" -> "/district/roles";
        default -> null;
    };
}
<%-- One module in quick launch and in the phone menu, as words only (the Rails SIS's quick launch has no icons, and
     the module glyphs were noise): the current one as the earlier shell printed it (pages and tests on the in-flight
     branches look for that span), others a link where this build has the module, else quiet words. --%>
@if (module.equals(activeModule))
    <li><span class="b3c-tab is-active" aria-current="page">${module}</span></li>
@elseif (href != null)
    <li><a class="frame-menu-item" href="${href}">${module}</a></li>
@else
    <li><span class="frame-menu-item b3c-menu-off" aria-disabled="true" title="Not available in this build">${module}</span></li>
@endif
