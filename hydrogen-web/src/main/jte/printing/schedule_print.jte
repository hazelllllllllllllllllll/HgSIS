@import java.util.ArrayList
@import java.util.List
@import org.hydrogen.documents.StudentSchedulePacketDocument
@import org.hydrogen.documents.StudentSchedulePacketDocument.LayoutMode
@import org.hydrogen.documents.StudentSchedulePacketDocument.StudentScheduleCard
@import org.hydrogen.web.security.TemplateSecurity
@param StudentSchedulePacketDocument document
@param boolean privacyBlurred = false
@param String backHref = "/printing"
!{
    boolean twoUp = document.layoutMode() == LayoutMode.TWO_UP;
    List<String> groupLabels = new ArrayList<>();
    List<List<StudentScheduleCard>> groupCardsList = new ArrayList<>();
    if (document.includeHomeroomDividers()) {
        String currentKey = null;
        List<StudentScheduleCard> bucket = null;
        for (StudentScheduleCard card : document.students()) {
            String key = card.homeroomLabel().isBlank() ? "Unassigned Homeroom" : card.homeroomLabel();
            if (!key.equals(currentKey)) {
                currentKey = key;
                bucket = new ArrayList<>();
                groupLabels.add(key);
                groupCardsList.add(bucket);
            }
            bucket.add(card);
        }
    } else {
        groupLabels.add("");
        groupCardsList.add(document.students());
    }
    String termSummary = document.schoolYearName().isBlank()
            ? document.termLabel()
            : (document.termLabel().isBlank() ? document.schoolYearName() : document.schoolYearName() + " · " + document.termLabel());
}
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="robots" content="noindex, nofollow">
    <title>Student Schedules Print Preview · Hydrogen SIS</title>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/printing.css">
</head>
<body class="prt-preview${privacyBlurred ? " is-privacy-blurred" : ""}">
<header class="prt-toolbar">
    <div class="prt-toolbar__left">
        <a class="app-button app-button--text" href="${backHref}">@template.layout.icon(name = "arrow_back")Back to Print Center</a>
        <h1 class="prt-toolbar__title">Student Schedules Preview</h1>
        <span class="b3c-chip b3c-chip--info"><span class="b3c-num">${document.students().size()}</span> student(s) · ${twoUp ? "2 per page" : "1 per page"}</span>
    </div>
    <div class="prt-toolbar__right">
        <button type="button" class="app-button app-button--main" data-print-now>@template.layout.icon(name = "article")Print Now</button>
    </div>
</header>

<main class="prt-preview-main">
    @if (document.students().isEmpty())
        <section class="prt-sheet">
            <p class="prt-empty-note">No students matched the selected print filters.</p>
        </section>
    @else
        @for (int g = 0; g < groupLabels.size(); g++)
            !{
                String groupLabel = groupLabels.get(g);
                List<StudentScheduleCard> groupCards = groupCardsList.get(g);
            }
            @if (document.includeHomeroomDividers())
                <section class="prt-sheet prt-divider-sheet" aria-label="Homeroom divider ${groupLabel}">
                    <p class="prt-divider-sheet__eyebrow">${document.district().districtName()} · Homeroom Distribution Packet</p>
                    <h2 class="prt-divider-sheet__heading">${groupLabel}</h2>
                    <p class="prt-divider-sheet__meta"><span class="b3c-num">${groupCards.size()}</span> student schedule(s)@if (!termSummary.isBlank()) · ${termSummary}@endif</p>
                    <p class="prt-masthead__meta">Generated <span class="b3c-num">${document.generatedOn().toString()}</span></p>
                </section>
            @endif

            @if (twoUp)
                @for (int i = 0; i < groupCards.size(); i += 2)
                    !{
                        StudentScheduleCard first = groupCards.get(i);
                        StudentScheduleCard second = (i + 1 < groupCards.size()) ? groupCards.get(i + 1) : null;
                    }
                    <section class="prt-sheet prt-sheet--two-up">
                        @for (int slot = 0; slot < (second != null ? 2 : 1); slot++)
                            !{StudentScheduleCard card = slot == 0 ? first : second;}
                            @if (slot == 1)
                                <hr class="prt-cut-line">
                            @endif
                            <article class="prt-card prt-card--half">
                                <div class="prt-masthead">
                                    <div>
                                        <p class="prt-masthead__district">${document.district().districtName()}</p>
                                        <h2 class="prt-masthead__school">${!card.schoolName().isBlank() ? card.schoolName() : document.district().schoolName()}</h2>
                                    </div>
                                    <div class="prt-masthead__doc">
                                        <p class="prt-masthead__doc-title">Student Class Schedule</p>
                                        <p class="prt-masthead__meta">@if (!termSummary.isBlank())${termSummary} · @endif<span class="b3c-num">${document.generatedOn().toString()}</span></p>
                                    </div>
                                </div>
                                <dl class="prt-student-bar">
                                    <div class="prt-student-bar__item"><dt>Student</dt><dd data-pii-blur>${card.displayName()}</dd></div>
                                    <div class="prt-student-bar__item"><dt>${!card.localIdLabel().isBlank() ? card.localIdLabel() : "Local ID"}</dt><dd class="b3c-num" data-pii-blur>${!card.localId().isBlank() ? card.localId() : "Not on file"}</dd></div>
                                    <div class="prt-student-bar__item"><dt>Grade</dt><dd class="b3c-num">${!card.gradeLevel().isBlank() ? card.gradeLevel() : "—"}</dd></div>
                                    <div class="prt-student-bar__item"><dt>Homeroom</dt><dd>${!card.homeroomLabel().isBlank() ? card.homeroomLabel() : "Not assigned"}</dd></div>
                                    <div class="prt-student-bar__item"><dt>Counselor</dt><dd>${!card.counselorName().isBlank() ? card.counselorName() : "Not assigned"}</dd></div>
                                    <div class="prt-student-bar__item"><dt>Classes</dt><dd class="b3c-num">${card.rows().size()}</dd></div>
                                </dl>
                                @if (document.includeBusSummary())
                                    <div class="prt-bus-strip">
                                        <div><span class="prt-bus-strip__label">AM Bus:</span> ${!card.amBusSummary().isBlank() ? card.amBusSummary() : "Not assigned"}</div>
                                        <div><span class="prt-bus-strip__label">PM Bus:</span> ${!card.pmBusSummary().isBlank() ? card.pmBusSummary() : "Not assigned"}</div>
                                    </div>
                                @endif
                                @if (card.rows().isEmpty())
                                    <p class="prt-empty-note">No active classes are currently scheduled.</p>
                                @else
                                    <table class="prt-schedule-table prt-schedule-table--compact">
                                        <caption class="b3c-sr-only">Compact student class schedule</caption>
                                        <thead>
                                            <tr>
                                                <th scope="col">Per</th>
                                                <th scope="col">Time</th>
                                                <th scope="col">Days</th>
                                                <th scope="col">Course</th>
                                                <th scope="col">Sec</th>
                                                <th scope="col">Teacher</th>
                                                <th scope="col">Room</th>
                                            </tr>
                                        </thead>
                                        <tbody>
                                            @for (var row : card.rows())
                                                <tr>
                                                    <td class="b3c-num">${!row.periodLabel().isBlank() ? row.periodLabel() : "—"}</td>
                                                    <td class="b3c-num">${!row.timeRange().isBlank() ? row.timeRange() : "—"}</td>
                                                    <td>${!row.daysLabel().isBlank() ? row.daysLabel() : "—"}</td>
                                                    <td><strong>${row.courseCode()}</strong>@if (!row.courseTitle().isBlank()) · ${row.courseTitle()}@endif</td>
                                                    <td class="b3c-num">${!row.sectionNumber().isBlank() ? row.sectionNumber() : "—"}</td>
                                                    <td>${!row.teacherName().isBlank() ? row.teacherName() : "Staff"}</td>
                                                    <td>${!row.room().isBlank() ? row.room() : "—"}</td>
                                                </tr>
                                            @endfor
                                        </tbody>
                                    </table>
                                @endif
                            </article>
                        @endfor
                    </section>
                @endfor
            @else
                @for (StudentScheduleCard card : groupCards)
                    <section class="prt-sheet">
                        <article class="prt-card">
                            <div class="prt-masthead">
                                <div>
                                    <p class="prt-masthead__district">${document.district().districtName()}</p>
                                    <h2 class="prt-masthead__school">${!card.schoolName().isBlank() ? card.schoolName() : document.district().schoolName()}</h2>
                                </div>
                                <div class="prt-masthead__doc">
                                    <p class="prt-masthead__doc-title">Student Class Schedule</p>
                                    <p class="prt-masthead__meta">@if (!termSummary.isBlank())${termSummary} · @endif<span class="b3c-num">${document.generatedOn().toString()}</span></p>
                                </div>
                            </div>
                            <dl class="prt-student-bar">
                                <div class="prt-student-bar__item"><dt>Student</dt><dd data-pii-blur>${card.displayName()}</dd></div>
                                <div class="prt-student-bar__item"><dt>${!card.localIdLabel().isBlank() ? card.localIdLabel() : "Local ID"}</dt><dd class="b3c-num" data-pii-blur>${!card.localId().isBlank() ? card.localId() : "Not on file"}</dd></div>
                                <div class="prt-student-bar__item"><dt>Grade</dt><dd class="b3c-num">${!card.gradeLevel().isBlank() ? card.gradeLevel() : "—"}</dd></div>
                                <div class="prt-student-bar__item"><dt>Homeroom</dt><dd>${!card.homeroomLabel().isBlank() ? card.homeroomLabel() : "Not assigned"}</dd></div>
                                <div class="prt-student-bar__item"><dt>Counselor</dt><dd>${!card.counselorName().isBlank() ? card.counselorName() : "Not assigned"}</dd></div>
                                <div class="prt-student-bar__item"><dt>Classes</dt><dd class="b3c-num">${card.rows().size()}</dd></div>
                            </dl>
                            @if (document.includeBusSummary())
                                <div class="prt-bus-strip">
                                    <div><span class="prt-bus-strip__label">AM Bus:</span> ${!card.amBusSummary().isBlank() ? card.amBusSummary() : "Not assigned"}</div>
                                    <div><span class="prt-bus-strip__label">PM Bus:</span> ${!card.pmBusSummary().isBlank() ? card.pmBusSummary() : "Not assigned"}</div>
                                </div>
                            @endif
                            @if (card.rows().isEmpty())
                                <p class="prt-empty-note">No active classes are currently scheduled.</p>
                            @else
                                <table class="prt-schedule-table">
                                    <caption class="b3c-sr-only">Student class schedule</caption>
                                    <thead>
                                        <tr>
                                            <th scope="col">Period</th>
                                            <th scope="col">Time</th>
                                            <th scope="col">Days</th>
                                            <th scope="col">Course</th>
                                            <th scope="col">Section</th>
                                            <th scope="col">Teacher</th>
                                            <th scope="col">Room</th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        @for (var row : card.rows())
                                            <tr>
                                                <td class="b3c-num">${!row.periodLabel().isBlank() ? row.periodLabel() : "—"}</td>
                                                <td class="b3c-num">${!row.timeRange().isBlank() ? row.timeRange() : "—"}</td>
                                                <td>${!row.daysLabel().isBlank() ? row.daysLabel() : "—"}</td>
                                                <td><strong>${row.courseCode()}</strong>@if (!row.courseTitle().isBlank()) · ${row.courseTitle()}@endif</td>
                                                <td class="b3c-num">${!row.sectionNumber().isBlank() ? row.sectionNumber() : "—"}</td>
                                                <td>${!row.teacherName().isBlank() ? row.teacherName() : "Staff"}</td>
                                                <td>${!row.room().isBlank() ? row.room() : "—"}</td>
                                            </tr>
                                        @endfor
                                    </tbody>
                                </table>
                            @endif
                            <div class="prt-sheet-footer">
                                <span>${!document.district().schoolAddress().isBlank() ? document.district().schoolAddress() : document.district().districtName()}@if (!document.district().schoolPhone().isBlank()) · ${document.district().schoolPhone()}@endif</span>
                                <span>Student Copy · Generated <span class="b3c-num">${document.generatedOn().toString()}</span></span>
                            </div>
                        </article>
                    </section>
                @endfor
            @endif
        @endfor
    @endif
</main>

<script src="/js/printing_preview.js" defer nonce="${TemplateSecurity.cspNonce()}"></script>
</body>
</html>
