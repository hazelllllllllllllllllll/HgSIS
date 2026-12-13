@param String name
@param String extraClass = null
!{var stacked = "person_add".equals(name) || "person_remove".equals(name);}
@if(stacked)<span class="icon${extraClass != null && !extraClass.isBlank() ? " " + extraClass : ""}" data-icon="${name}" data-stack="true" aria-hidden="true"></span>@else<span class="icon${extraClass != null && !extraClass.isBlank() ? " " + extraClass : ""}" data-icon="${name}" aria-hidden="true"></span>@endif
