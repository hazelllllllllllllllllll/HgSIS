@param String current
@param boolean canViewClinicOps = false
@param boolean canManageScreenings = false
@template.layout.pivot(label = "MCIR compliance", href = "/health/mcir", current = "mcir".equals(current))
@if (canViewClinicOps)
    @template.layout.pivot(label = "Daily clinic", href = "/health/clinic", current = "clinic".equals(current))
    @template.layout.pivot(label = "Medications & MAR", href = "/health/medications", current = "medications".equals(current))
@endif
@if (canManageScreenings)
    @template.layout.pivot(label = "Screenings", href = "/health/screenings", current = "screenings".equals(current))
@endif
