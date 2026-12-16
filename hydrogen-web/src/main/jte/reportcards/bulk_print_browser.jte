@import org.hydrogen.domain.reportcards.ReportCardModels.PrintRow
@import org.hydrogen.domain.reportcards.ReportCardModels.PrintView
@import org.hydrogen.domain.standards.StandardsPhase2Models.BengaliPrintBatchView
@import org.hydrogen.domain.standards.StandardsPhase2Models.BengaliStudentCard
@import org.hydrogen.web.security.TemplateSecurity
@param BengaliPrintBatchView batch
<!DOCTYPE html>
<html lang="${batch.languageCode()}" dir="${batch.rtl() ? "rtl" : "ltr"}">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="robots" content="noindex, nofollow">
    <title>Report card print queue</title>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/standards.css">
</head>
<body class="rc-print${batch.rtl() ? " rc-rtl" : ""}">
<header class="rc-toolbar">
    <a class="app-button app-button--text" href="/report-cards/bulk-print?schoolId=${batch.schoolId()}&amp;runId=${batch.runId()}">Back to bulk print</a>
    <span class="b3c-chip b3c-chip--info"><span class="b3c-num">${batch.cards().size()}</span> ${batch.languageCode().toUpperCase()} card(s) · Run <span class="b3c-num">#${batch.runId()}</span></span>
    @if (!batch.cards().isEmpty())
        <button type="button" class="app-button app-button--main" id="sbg-batch-print-button">Print all (${batch.cards().size()})</button>
    @endif
</header>

@if (batch.cards().isEmpty())
    <main class="rc-sheet">
        <h1>Report card print queue</h1>
        <p class="rc-note">No ${batch.languageCode().toUpperCase()} report cards are in run #${batch.runId()}.</p>
    </main>
@else
    <main>
    <h1 class="b3c-sr-only">Report card print queue</h1>
    @for (BengaliStudentCard card : batch.cards())
        !{PrintView view = card.printView();}
        <article class="rc-sheet sbg-batch-sheet">
            <div class="rc-head">
                <div>
                    <h2 class="rc-head__title">${view.t("title")}</h2>
                    <div>${view.districtName()}</div>
                    <div>${view.schoolName()}</div>
                </div>
                <div class="b3c-num">${view.issuedLine()}</div>
            </div>
            @if (view.revised())
                <div class="rc-revised" role="status">${view.t("revised")} v${view.version()}</div>
            @endif
            <dl class="rc-meta">
                <div><dt>${view.t("student")}:</dt> <dd data-pii-blur="true">${view.studentName()}</dd></div>
                <div><dt>ID:</dt> <dd class="b3c-num" data-pii-blur="true">${view.sisId()}</dd></div>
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
                <h3>${view.t("legend")}</h3>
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
                <h3>${view.t("general")}</h3>
                <p class="rc-note">${view.generalComment()}</p>
            @endif
            @if (view.schoolMessage() != null && !view.schoolMessage().isBlank())
                <p class="rc-note">${view.schoolMessage()}</p>
            @endif
        </article>
        @if (batch.duplexPad())
            <div class="sbg-blank-pad" aria-hidden="true"></div>
        @endif
    @endfor
    </main>
@endif

<script nonce="${TemplateSecurity.cspNonce()}">
    var btn = document.getElementById("sbg-batch-print-button");
    if (btn) {
        btn.addEventListener("click", function () { window.print(); });
    }
</script>
</body>
</html>
