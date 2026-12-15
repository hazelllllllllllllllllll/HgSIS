@param String current
@param boolean canViewStaff = true
@param boolean canManageInvitations = false
@if (canViewStaff)
    @template.layout.pivot(label = "Staff directory", href = "/district/staff", current = "directory".equals(current))
    @template.layout.pivot(label = "Credentials & PIC audit", href = "/district/staff?audit=expiring", current = "audit".equals(current))
@endif
@if (canManageInvitations)
    @template.layout.pivot(label = "Guardian portal invites", href = "/portals/invitations", current = "invitations".equals(current))
    @template.layout.pivot(label = "Student portal logins", href = "/portals/invitations/students", current = "student-portal".equals(current))
@endif
