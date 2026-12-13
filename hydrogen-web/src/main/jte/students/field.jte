@import org.hydrogen.web.students.FormState
@param FormState form
@param String name
@param String label
@param String type = "text"
@param boolean required = false
@param boolean pii = false
@param String hint = ""
@param String prefix = ""
<div class="sx-field">
    <label for="${prefix}f-${name}">${label}@if(required) <span class="sx-req">(required)</span>@endif</label>
    <input id="${prefix}f-${name}" name="${name}" type="${type}" value="${form.v(name)}" autocomplete="off" required="${required}" data-pii-blur="${pii ? "" : null}" aria-invalid="${form.error(name) != null ? "true" : null}">
    @if(!hint.isEmpty())<span class="sx-hint">${hint}</span>@endif
    @if(form.error(name) != null)<span class="sx-error">${form.error(name)}</span>@endif
</div>
