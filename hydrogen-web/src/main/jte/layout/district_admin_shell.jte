@import gg.jte.Content
@param String pageTitle
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String activeModule
@param String activeSection
@param Content stepper
@param Content main
@param String heading = null
@param Content pivots = null
@param Content headerActions = null
@param Content recordHeader = null
@param boolean linkModuleCrumb = true
@param String extraCss = null
!{
    var adminGroups = org.hydrogen.web.ui.shell.UiShellContext.districtAdminNav();
    boolean showAdminSidebar = org.hydrogen.web.ui.shell.UiShellContext.districtAdminItemCount() > 1;
    String active = activeSection == null ? "" : activeSection.trim();
}
@template.layout.b3c_shell(
    pageTitle = pageTitle,
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = activeModule,
    heading = heading,
    stepper = stepper,
    pivots = pivots,
    headerActions = headerActions,
    recordHeader = recordHeader,
    linkModuleCrumb = linkModuleCrumb,
    extraCss = extraCss,
    main = @`
        @if (showAdminSidebar)
            <div class="sis-admin-layout">
                <aside class="sis-admin-nav" aria-label="District settings and administration sections">
                    @for (var group : adminGroups)
                        <div class="sis-admin-nav__group">
                            <p class="sis-admin-nav__heading" id="${group.id()}">${group.heading()}</p>
                            <ul class="sis-admin-nav__list" aria-labelledby="${group.id()}">
                                @for (var item : group.items())
                                    !{boolean isCurrent = item.id().equals(active);}
                                    <li>
                                        <a class="sis-admin-nav__link${isCurrent ? " is-active" : ""}"
                                           href="${item.href()}"
                                           aria-current="${isCurrent ? "page" : null}">
                                            @template.layout.icon(name = item.icon())
                                            <span>${item.label()}</span>
                                        </a>
                                    </li>
                                @endfor
                            </ul>
                        </div>
                    @endfor
                </aside>
                <div class="sis-admin-main">${main}</div>
            </div>
        @else
            ${main}
        @endif
    `
)
