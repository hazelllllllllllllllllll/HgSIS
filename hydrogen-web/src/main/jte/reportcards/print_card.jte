@import org.hydrogen.domain.reportcards.ReportCardModels.PrintRow
@import org.hydrogen.domain.reportcards.ReportCardModels.PrintView
@import org.hydrogen.web.security.TemplateSecurity
@param PrintView view
<!DOCTYPE html>
<html lang="${view.lang()}" dir="${view.rtl() ? "rtl" : "ltr"}">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="robots" content="noindex, nofollow">
    <title>${view.t("title")}</title>
    <link rel="stylesheet" href="/css/standards.css">
</head>
<body class="rc-print${view.rtl() ? " rc-rtl" : ""}">
<div class="rc-toolbar">
    <button type="button" class="app-button app-button--main" id="rc-print-button">${view.t("print")}</button>
</div>
<main class="rc-sheet">
    <header class="rc-head">
        <div>
            <h1>${view.t("title")}</h1>
            <div>${view.districtName()}</div>
            <div>${view.schoolName()}</div>
        </div>
        <div>${view.issuedLine()}</div>
    </header>
    @if (view.revised())
        <div class="rc-revised" role="status">${view.t("revised")} v${view.version()}</div>
    @endif
    <dl class="rc-meta">
        <div><dt>${view.t("student")}:</dt> <dd data-pii-blur="true">${view.studentName()}</dd></div>
        <div><dt>${view.t("grade")}:</dt> <dd>${view.grade()}</dd></div>
        <div><dt>${view.t("year")}:</dt> <dd>${view.schoolYear()}</dd></div>
        <div><dt>${view.t("period")}:</dt> <dd>${view.period()}</dd></div>
        @if (view.homeroomTeacher() != null && !view.homeroomTeacher().isBlank())
            <div><dt>${view.t("homeroom")}:</dt> <dd>${view.homeroomTeacher()}</dd></div>
        @endif
    </dl>

    <table class="rc-table">
        <thead>
            <tr>
                <th scope="col">${"k5_standards".equals(view.cardKind()) ? view.t("standard") : view.t("course")}</th>
                @for (String col : view.columns())
                    <th scope="col" class="rc-mark">${col}</th>
                @endfor
            </tr>
        </thead>
        <tbody>
            @for (PrintRow row : view.rows())
                @if ("domain".equals(row.kind()))
                    <tr class="rc-domain">
                        <td colspan="${view.columns().size() + 1}">${row.label()}@if (row.teacher() != null && !row.teacher().isBlank()) (${row.teacher()})@endif</td>
                    </tr>
                @elseif ("comment".equals(row.kind()))
                    <tr>
                        <td colspan="${view.columns().size() + 1}"><strong>${row.label()}:</strong> ${row.comment()}</td>
                    </tr>
                @else
                    <tr>
                        <td>${row.label()}</td>
                        @for (String m : row.marks())
                            <td class="rc-mark">${m}</td>
                        @endfor
                    </tr>
                @endif
            @endfor
        </tbody>
    </table>

    @if (!view.legend().isEmpty())
        <h2>${view.t("legend")}</h2>
        <ul class="rc-legend">
            @for (String l : view.legend())
                <li>${l}</li>
            @endfor
        </ul>
    @endif
    @if (view.accommodatedNote() != null && !view.accommodatedNote().isBlank())
        <p class="rc-note">${view.accommodatedNote()}</p>
    @endif
    @if (view.generalComment() != null && !view.generalComment().isBlank())
        <h2>${view.t("general")}</h2>
        <p class="rc-note">${view.generalComment()}</p>
    @endif
    @if (view.schoolMessage() != null && !view.schoolMessage().isBlank())
        <p class="rc-note">${view.schoolMessage()}</p>
    @endif
</main>
<script nonce="${TemplateSecurity.cspNonce()}">
    document.getElementById("rc-print-button").addEventListener("click", function () { window.print(); });
</script>
</body>
</html>
