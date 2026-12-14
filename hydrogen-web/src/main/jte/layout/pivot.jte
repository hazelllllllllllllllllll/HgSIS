@param String label
@param String href
@param boolean current = false
<%-- One record section in the lower-case pivots row under the page header: the current one carries aria-current. --%>
<a class="app-pivot" href="${href}" aria-current="${current ? "page" : null}">${label}</a>
