@param String current
@param Long selectedSchoolId = null
@param boolean canUseConsole = true
@param boolean canManageDestinations = false
@param boolean canManageGuards = false
!{String q = selectedSchoolId != null && selectedSchoolId > 0 ? "?schoolId=" + selectedSchoolId : "";}
@if (canUseConsole)
    @template.layout.pivot(label = "Live console", href = "/hall-pass" + q, current = "console".equals(current))
    @template.layout.pivot(label = "Classroom kiosk", href = "/hall-pass/kiosk" + q, current = "kiosk".equals(current))
@endif
@if (canManageDestinations)
    @template.layout.pivot(label = "Destinations & caps", href = "/hall-pass/destinations" + q, current = "destinations".equals(current))
@endif
@if (canManageGuards)
    @template.layout.pivot(label = "Encounter guards", href = "/hall-pass/guards" + q, current = "guards".equals(current))
@endif
