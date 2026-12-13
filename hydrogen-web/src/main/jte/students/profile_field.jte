@import gg.jte.Content
@param String label
@param Content value
@param boolean numeric = false
<%-- One field of the profile (the Rails SIS's students/_profile_field, read-only): the label over the value. --%>
<div class="sis-field">
    <span class="sis-field__label">${label}</span>
    <span class="sis-field__value${numeric ? " b3c-num" : ""}">${value}</span>
</div>
