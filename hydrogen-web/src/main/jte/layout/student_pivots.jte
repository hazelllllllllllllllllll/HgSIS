@param long studentId
@param String qSuffix = ""
@param String current
<%-- The sections of a student's record that exist, as lower-case pivots (the same row on every page of the record).
     Every section is live in this build. qSuffix carries the search the person came from, so Prev and Next
     keep stepping through it. --%>
@template.layout.pivot(label = "Summary", href = "/students/" + studentId + "/record" + qSuffix, current = "record".equals(current))
@template.layout.pivot(label = "Family", href = "/students/" + studentId + "/guardians" + qSuffix, current = "guardians".equals(current))
@template.layout.pivot(label = "Enrollment", href = "/students/" + studentId + "/enrollments" + qSuffix, current = "enrollments".equals(current))
@template.layout.pivot(label = "Schedule", href = "/students/" + studentId + "/schedule" + qSuffix, current = "schedule".equals(current))
@template.layout.pivot(label = "Attendance", href = "/students/" + studentId + "/attendance" + qSuffix, current = "attendance".equals(current))
@template.layout.pivot(label = "Transcript", href = "/students/" + studentId + "/transcript" + qSuffix, current = "transcript".equals(current))
@template.layout.pivot(label = "Discipline", href = "/students/" + studentId + "/discipline" + qSuffix, current = "discipline".equals(current))
@template.layout.pivot(label = "Health", href = "/students/" + studentId + "/health" + qSuffix, current = "health".equals(current))
@template.layout.pivot(label = "Plans", href = "/students/" + studentId + "/sped" + qSuffix, current = "plans".equals(current) || "sped".equals(current))
@template.layout.pivot(label = "Transportation", href = "/students/" + studentId + "/transportation" + qSuffix, current = "transportation".equals(current))
@template.layout.pivot(label = "Counseling", href = "/students/" + studentId + "/counseling" + qSuffix, current = "counseling".equals(current))
@template.layout.pivot(label = "Cafeteria", href = "/students/" + studentId + "/cafeteria" + qSuffix, current = "cafeteria".equals(current))
@template.layout.pivot(label = "Fees", href = "/students/" + studentId + "/fees" + qSuffix, current = "fees".equals(current))
@template.layout.pivot(label = "Assets", href = "/students/" + studentId + "/assets" + qSuffix, current = "assets".equals(current))
@template.layout.pivot(label = "History", href = "/students/" + studentId + "/history" + qSuffix, current = "history".equals(current))
