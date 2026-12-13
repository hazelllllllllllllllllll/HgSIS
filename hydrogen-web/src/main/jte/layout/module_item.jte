@param String module
@param String activeModule
@param String currentPath
<%-- One module in quick launch and in the phone menu: the current one as the earlier shell printed it (pages and
     tests on the in-flight branches look for that span), others a link where this build has the module, else words. --%>
@if (module.equals(activeModule))
    <li><span class="b3c-tab is-active" aria-current="page">${module}</span></li>
@elseif (module.equals("Home"))
    <li><a class="frame-menu-item" href="/home">${module}</a></li>
@elseif (module.equals("Students"))
    <li><a class="frame-menu-item" href="/students">${module}</a></li>
@elseif (module.equals("Attendance"))
    <li><a class="frame-menu-item" href="/attendance/clerk">${module}</a></li>
@elseif (module.equals("Scheduling"))
    <li><a class="frame-menu-item" href="/scheduling">${module}</a></li>
@elseif (module.equals("Roles"))
    <li><a class="frame-menu-item" href="/district/roles">${module}</a></li>
@else
    <li><span class="frame-menu-item b3c-menu-off" aria-disabled="true" title="Not available in this build">${module}</span></li>
@endif
