@param String current
@param boolean canViewCalendar = true
@param boolean canManageCalendar = true
@param boolean canManageGrading = true
@param boolean canManageAttendanceCodes = true
@if (canViewCalendar || canManageCalendar)
    @template.layout.pivot(label = "Calendar & 180-day tracker", href = "/district/calendar", current = "calendar".equals(current))
    @template.layout.pivot(label = "School years & terms", href = "/district/calendar/years", current = "years".equals(current))
@endif
@if (canManageGrading)
    @template.layout.pivot(label = "Grading periods & scales", href = "/district/grading-setup", current = "grading".equals(current))
@endif
@if (canManageAttendanceCodes)
    @template.layout.pivot(label = "Attendance codes", href = "/district/attendance-codes", current = "attendance-codes".equals(current))
@endif
