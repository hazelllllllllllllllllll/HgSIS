@param String module
@param String activeModule
@param String currentPath
<%-- One module in quick launch and in the phone menu: a link where this build has the module, otherwise its name. --%>
@if (module.equals(activeModule))
    <li><a class="frame-menu-item is-active" href="${module.equals("Students") ? "/students" : currentPath}" aria-current="page">${module}</a></li>
@elseif (module.equals("Students"))
    <li><a class="frame-menu-item" href="/students">${module}</a></li>
@else
    <li><span class="frame-menu-item b3c-menu-off" aria-disabled="true" title="Not available in this build">${module}</span></li>
@endif
