@param String module
@param String activeModule
@param String currentPath
!{
    String href = org.hydrogen.web.ui.shell.UiShellContext.moduleHref(module);
    boolean isActive = module.equals(activeModule);
    boolean atExactRoot = href != null && currentPath != null && currentPath.equals(href);
    boolean suppressClassroomDeskLink = "/attendance/clerk".equals(href)
            && currentPath != null && currentPath.startsWith("/attendance/sections/");
}
<%-- One module in quick launch and in the phone menu, as words only (no module icons in quick launch):
     when deep inside the active module, render a clickable link back to the module root with aria-current="page";
     at the exact module root (or when no href exists, or on classroom attendance sheets), render a non-navigating span with aria-current="page". --%>
@if (isActive && href != null && !atExactRoot && !suppressClassroomDeskLink)
    <li><a class="b3c-tab is-active" href="${href}" aria-current="page">${module}</a></li>
@elseif (isActive)
    <li><span class="b3c-tab is-active" aria-current="page">${module}</span></li>
@elseif (href != null)
    <li><a class="frame-menu-item" href="${href}">${module}</a></li>
@else
    <li><span class="frame-menu-item b3c-menu-off" aria-disabled="true" title="Not available in this build">${module}</span></li>
@endif
