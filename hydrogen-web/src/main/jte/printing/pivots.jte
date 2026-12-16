@param String current
@param boolean canViewReportCardPackets = false
@template.layout.pivot(label = "Student Schedules", href = "/printing", current = "schedules".equals(current))
@template.layout.pivot(label = "First Day Sheets", href = "/printing?tab=first-day", current = "first-day".equals(current))
@template.layout.pivot(label = "Photo ID Badges", href = "/printing/badges", current = "badges".equals(current))
@template.layout.pivot(label = "Mailing Labels", href = "/printing/labels", current = "labels".equals(current))
@template.layout.pivot(label = "Mail-Merge Letters", href = "/printing/letters", current = "letters".equals(current))
@if (canViewReportCardPackets)
    @template.layout.pivot(label = "Report Card Packets", href = "/report-cards/bulk-print", current = "report-cards".equals(current))
@endif
