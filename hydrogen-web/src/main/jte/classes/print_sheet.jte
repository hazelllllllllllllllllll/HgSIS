@import java.util.List
@import org.hydrogen.domain.classes.ClassWorkspaceModels.ClassHeaderContext
@import org.hydrogen.domain.classes.ClassWorkspaceModels.ClassRosterStudent
@import org.hydrogen.web.security.TemplateSecurity
@param String districtName
@param boolean privacyBlurred
@param ClassHeaderContext header
@param List<ClassRosterStudent> roster
@param String sheetMode
@param String generatedDate
!{
    boolean isBlankRoll = "blank-roll".equalsIgnoreCase(sheetMode);
    String sheetTitle = isBlankRoll ? "Blank Weekly Roll Sheet" : "Class Roster";
}
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="robots" content="noindex, nofollow">
    <title>${sheetTitle} · ${header.courseCode()} §${header.sectionNumber()} · Hydrogen SIS</title>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/class_workspace.css">
</head>
<body class="cls-print-page${privacyBlurred ? " is-privacy-blurred" : ""}" data-cls-print-sheet="${isBlankRoll ? "blank-roll" : "roster"}">
<header class="cls-print-toolbar">
    <div class="cls-print-toolbar__left">
        <a class="app-button app-button--standard" href="/classes/${header.sectionId()}/messages">
            @template.layout.icon(name = "arrow_back")Back to Messages &amp; Reports
        </a>
        <span class="b3c-chip b3c-chip--info b3c-num">${roster.size()} ${roster.size() == 1 ? "student" : "students"}</span>
    </div>
    <div class="cls-print-toolbar__right">
        <button type="button" class="app-button app-button--main" data-print-now>
            @template.layout.icon(name = "article")Print Sheet
        </button>
    </div>
</header>

<main class="cls-print-main">
    <section class="cls-print-sheet" aria-labelledby="cls-print-heading">
        <div class="cls-print-masthead">
            <div>
                <p class="cls-print-masthead__district">${districtName} · ${header.schoolName()}</p>
                <h1 class="cls-print-masthead__title" id="cls-print-heading">${sheetTitle}</h1>
                <p class="cls-print-masthead__meta">
                    <strong class="b3c-num">${header.courseCode()} §${header.sectionNumber()}</strong> · ${header.courseTitle()}
                    @if (header.room() != null && !header.room().isBlank()) · Room ${header.room()}@endif
                    @if (header.periodLabel() != null && !header.periodLabel().isBlank()) · ${header.periodLabel()}@endif
                </p>
            </div>
            <div class="cls-print-masthead__right">
                <p class="cls-print-masthead__date">Generated <span class="b3c-num">${generatedDate}</span></p>
                @if (isBlankRoll)
                    <p class="cls-print-masthead__date">Week of: ____________________</p>
                @endif
            </div>
        </div>

        @if (roster.isEmpty())
            <p class="cls-print-empty">No active students are currently enrolled in this section.</p>
        @elseif (isBlankRoll)
            <table class="cls-print-table">
                <caption class="b3c-sr-only">Blank weekly roll sheet</caption>
                <thead>
                    <tr>
                        <th scope="col" class="cls-print-col-num">#</th>
                        <th scope="col">Student Name</th>
                        <th scope="col">Local ID</th>
                        <th scope="col">Seat</th>
                        <th scope="col" class="cls-print-col-day">Mon</th>
                        <th scope="col" class="cls-print-col-day">Tue</th>
                        <th scope="col" class="cls-print-col-day">Wed</th>
                        <th scope="col" class="cls-print-col-day">Thu</th>
                        <th scope="col" class="cls-print-col-day">Fri</th>
                        <th scope="col">Notes</th>
                    </tr>
                </thead>
                <tbody>
                    !{int rowIdx = 1;}
                    @for (var s : roster)
                        <tr>
                            <td class="b3c-num cls-print-col-num">${rowIdx}</td>
                            <td data-pii-blur>
                                <strong>${s.displayName()}</strong>
                                @if (s.preferredName() != null && !s.preferredName().isBlank()) (${s.preferredName()})@endif
                            </td>
                            <td class="b3c-num" data-pii-blur>${s.localId() != null ? s.localId() : "—"}</td>
                            <td class="b3c-num">${s.seatCode() != null ? s.seatCode() : "—"}</td>
                            <td class="cls-print-col-day"></td>
                            <td class="cls-print-col-day"></td>
                            <td class="cls-print-col-day"></td>
                            <td class="cls-print-col-day"></td>
                            <td class="cls-print-col-day"></td>
                            <td></td>
                        </tr>
                        !{rowIdx++;}
                    @endfor
                </tbody>
            </table>
        @else
            <table class="cls-print-table">
                <caption class="b3c-sr-only">Class roster</caption>
                <thead>
                    <tr>
                        <th scope="col" class="cls-print-col-num">#</th>
                        <th scope="col">Student Name</th>
                        <th scope="col">Local ID</th>
                        <th scope="col">State ID</th>
                        <th scope="col">Grade</th>
                        <th scope="col">Seat</th>
                        <th scope="col">Primary Guardian</th>
                    </tr>
                </thead>
                <tbody>
                    !{int rowIdx = 1;}
                    @for (var s : roster)
                        <tr>
                            <td class="b3c-num cls-print-col-num">${rowIdx}</td>
                            <td data-pii-blur>
                                <strong>${s.displayName()}</strong>
                                @if (s.preferredName() != null && !s.preferredName().isBlank()) (${s.preferredName()})@endif
                            </td>
                            <td class="b3c-num" data-pii-blur>${s.localId() != null ? s.localId() : "—"}</td>
                            <td class="b3c-num" data-pii-blur>${s.stateId() != null ? s.stateId() : "—"}</td>
                            <td class="b3c-num">${s.gradeLevel() != null ? s.gradeLevel() : "—"}</td>
                            <td class="b3c-num">${s.seatCode() != null ? s.seatCode() : "—"}</td>
                            <td data-pii-blur>${s.guardianSummary() != null ? s.guardianSummary() : "Not on file"}</td>
                        </tr>
                        !{rowIdx++;}
                    @endfor
                </tbody>
            </table>
        @endif

        <footer class="cls-print-footer">
            <span>${districtName} · ${header.schoolName()}</span>
            <span>Confidential Student Directory — Handle per District Policy</span>
        </footer>
    </section>
</main>

<script src="/js/printing_preview.js" defer nonce="${TemplateSecurity.cspNonce()}"></script>
</body>
</html>
