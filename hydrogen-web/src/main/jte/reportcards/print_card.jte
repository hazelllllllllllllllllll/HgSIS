@import org.hydrogen.domain.reportcards.ReportCardModels
@import org.hydrogen.domain.reportcards.ReportCardModels.PrintRow
@import org.hydrogen.domain.reportcards.ReportCardModels.PrintView
@import org.hydrogen.web.security.TemplateSecurity
@param PrintView view
@param String backHref = null
@param String backLabel = null
@param String switchBaseHref = null
@param String pdfDownloadBaseHref = null
<!DOCTYPE html>
<html lang="${view.lang()}" dir="${view.rtl() ? "rtl" : "ltr"}">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="robots" content="noindex, nofollow">
    <title>${view.t("title")}</title>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/standards.css">
</head>
<body class="rc-print${view.rtl() ? " rc-rtl" : ""}">
<div class="rc-toolbar">
    @if (backHref != null && !backHref.isBlank())
        <a class="app-button app-button--text" href="${backHref}">${backLabel != null && !backLabel.isBlank() ? backLabel : "Back"}</a>
    @endif
    @if (switchBaseHref != null && !switchBaseHref.isBlank())
        <nav class="std-inline-actions" aria-label="Report card language">
            <a class="app-button ${"en".equals(view.lang()) ? "app-button--main" : "app-button--standard"}" href="${switchBaseHref}?lang=en" aria-current="${"en".equals(view.lang()) ? "page" : null}">English</a>
            <a class="app-button ${"es".equals(view.lang()) ? "app-button--main" : "app-button--standard"}" href="${switchBaseHref}?lang=es" aria-current="${"es".equals(view.lang()) ? "page" : null}">Espa&#241;ol</a>
            <a class="app-button ${"ar".equals(view.lang()) ? "app-button--main" : "app-button--standard"}" href="${switchBaseHref}?lang=ar" aria-current="${"ar".equals(view.lang()) ? "page" : null}">&#1575;&#1604;&#1593;&#1585;&#1576;&#1610;&#1577;</a>
            <a class="app-button ${"bn".equals(view.lang()) ? "app-button--main" : "app-button--standard"}" href="${switchBaseHref}?lang=bn" aria-current="${"bn".equals(view.lang()) ? "page" : null}">&#2476;&#2494;&#2434;&#2482;&#2494;</a>
        </nav>
    @endif
    @if (pdfDownloadBaseHref != null && !pdfDownloadBaseHref.isBlank() && ReportCardModels.isPdfLanguage(view.lang()))
        <a class="app-button app-button--standard" href="${pdfDownloadBaseHref}?lang=${view.lang()}">Download PDF</a>
    @endif
    <button type="button" class="app-button app-button--main" id="rc-print-button">${view.t("print")}</button>
</div>
<main class="rc-sheet">
    <header class="rc-head">
        <div>
            <h1>${view.t("title")}</h1>
            <div>${view.districtName()}</div>
            <div>${view.schoolName()}</div>
        </div>
        <div class="b3c-num">${view.issuedLine()}</div>
    </header>
    @if (view.revised())
        <div class="rc-revised" role="status">${view.t("revised")} <span class="b3c-num">v${view.version()}</span></div>
    @endif
    <dl class="rc-meta">
        <div><dt>${view.t("student")}:</dt> <dd data-pii-blur="true">${view.studentName()}</dd></div>
        <div><dt>${view.t("grade")}:</dt> <dd class="b3c-num">${view.grade()}</dd></div>
        <div><dt>${view.t("year")}:</dt> <dd class="b3c-num">${view.schoolYear()}</dd></div>
        <div><dt>${view.t("period")}:</dt> <dd>${view.period()}</dd></div>
        @if (view.homeroomTeacher() != null && !view.homeroomTeacher().isBlank())
            <div><dt>${view.t("homeroom")}:</dt> <dd>${view.homeroomTeacher()}</dd></div>
        @endif
    </dl>

    <table class="rc-table">
        <caption class="b3c-sr-only">Student report card marks</caption>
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
                            <td class="rc-mark b3c-num">${m}</td>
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
