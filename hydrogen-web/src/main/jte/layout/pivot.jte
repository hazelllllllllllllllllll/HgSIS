@param String label
@param String href
@param boolean current = false
@param String icon = null
<%-- One record section in the docked tab bar under the page header: the current one carries aria-current. --%>
<a class="app-pivot" href="${href}" aria-current="${current ? "page" : null}">@if (icon != null && !icon.isBlank())@template.layout.icon(name = icon)@endif${label}</a>
