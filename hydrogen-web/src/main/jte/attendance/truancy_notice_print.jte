@import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyNoticeRenderModel
@param TruancyNoticeRenderModel view
@param boolean privacyBlurred = false
@param String backHref = "/attendance/truancy"
@param boolean scriptNotice = false
<!DOCTYPE html>
<html lang="${view.languageCode()}" dir="${view.rtl() ? "rtl" : "ltr"}">
!{String lang = view.languageCode() != null ? view.languageCode() : "en";
  boolean en = "en".equalsIgnoreCase(lang);
  boolean es = "es".equalsIgnoreCase(lang);
  boolean ar = "ar".equalsIgnoreCase(lang);
  boolean bn = "bn".equalsIgnoreCase(lang);}
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="robots" content="noindex, nofollow">
    <title>Attendance &amp; Truancy Notice · Hydrogen SIS</title>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/attendance_bulk_truancy.css">
</head>
<body class="abt-print-body${view.rtl() ? " abt-print-body--rtl" : ""}${privacyBlurred ? " is-privacy-blurred" : ""}">
<div class="abt-print-toolbar">
    <a class="app-button app-button--standard" href="${backHref}">@template.layout.icon(name = "arrow_back")Back to truancy</a>
    <nav class="abt-print-langs" aria-label="Letter language">
        <a class="app-button ${en ? "app-button--main" : "app-button--standard"}" href="/attendance/truancy/notices/${view.noticeId()}/print?lang=en" aria-current="${en ? "page" : null}">English</a>
        <a class="app-button ${es ? "app-button--main" : "app-button--standard"}" href="/attendance/truancy/notices/${view.noticeId()}/print?lang=es" aria-current="${es ? "page" : null}">Español</a>
        <a class="app-button ${ar ? "app-button--main" : "app-button--standard"}" href="/attendance/truancy/notices/${view.noticeId()}/print?lang=ar" aria-current="${ar ? "page" : null}">العربية</a>
        <a class="app-button ${bn ? "app-button--main" : "app-button--standard"}" href="/attendance/truancy/notices/${view.noticeId()}/print?lang=bn" aria-current="${bn ? "page" : null}">বাংলা</a>
    </nav>
    <span class="b3c-quiet">Use your browser print menu (Ctrl+P) to print or save as PDF.</span>
</div>

<main class="abt-print-sheet">
    @if (scriptNotice)
        <div class="abt-banner abt-print-notice" role="status">
            <div class="abt-banner__body">
                @template.layout.icon(name = "info")
                <div>
                    <p class="abt-banner__title">Browser print view for full Arabic and Bengali script shaping</p>
                    <p class="abt-banner__text">Use your browser Print or Save as PDF command from this page to preserve full script typography and right-to-left layout.</p>
                </div>
            </div>
        </div>
    @endif

    <header class="abt-print-head">
        <div>
            <h1>${view.localizedHeading()}</h1>
            <p class="b3c-quiet">${view.districtName()} · ${view.schoolName()}</p>
        </div>
        <div class="abt-print-meta">
            <div><strong>${view.localizedTierLabel()}</strong></div>
            <div class="b3c-num">${view.issuedOn().toString()}</div>
        </div>
    </header>

    <dl class="abt-print-dl">
        <div><dt>${view.labelStudent()}</dt><dd data-pii-blur>${view.studentDisplayName()}</dd></div>
        <div><dt>${view.labelStudentId()}</dt><dd class="b3c-num" data-pii-blur>${view.studentSisId()}</dd></div>
        <div><dt>${view.labelGrade()}</dt><dd class="b3c-num">${view.gradeLevelOrDash()}</dd></div>
        <div><dt>${view.labelUnexcusedDays()}</dt><dd class="b3c-num">${view.unexcusedDays().toPlainString()}</dd></div>
        <div><dt>${view.labelAbsenceRate()}</dt><dd class="b3c-num">${view.absenceRateText()}</dd></div>
        <div><dt>${view.labelSchoolYear()}</dt><dd class="b3c-num">${view.schoolYearName()}</dd></div>
    </dl>

    <p data-pii-blur><strong>${view.localizedSalutation()}</strong></p>
    <p>${view.localizedOpeningParagraph()}</p>

    <section class="abt-print-section">
        <h2>${view.localizedAbsenceTableHeading()}</h2>
        @if (view.absenceDates().isEmpty())
            <p class="b3c-quiet">—</p>
        @else
            <table class="b3c-table-wide">
                <caption class="b3c-sr-only">${view.localizedAbsenceTableHeading()}</caption>
                <thead>
                    <tr>
                        <th scope="col">${view.labelDate()}</th>
                        <th scope="col">${view.labelCode()}</th>
                        <th scope="col">${view.labelStatus()}</th>
                    </tr>
                </thead>
                <tbody>
                    @for (var item : view.absenceDates())
                        <tr>
                            <td class="b3c-num">${item.date().toString()}</td>
                            <td><code class="app-code">${item.code()}</code></td>
                            <td>${item.localizedStatus()}</td>
                        </tr>
                    @endfor
                </tbody>
            </table>
        @endif
    </section>

    <section class="abt-print-section">
        <h2>${view.localizedNextStepsHeading()}</h2>
        <p>${view.localizedStatutoryParagraph()}</p>
        <p>${view.localizedConferenceInstructions()}</p>
    </section>

    <div class="abt-print-sigs">
        <div class="abt-print-sig"><span>${view.labelSchoolSignature()}</span></div>
        <div class="abt-print-sig"><span>${view.labelGuardianSignature()}</span></div>
    </div>

    <footer class="abt-print-foot">${view.localizedFooter()}</footer>
</main>
</body>
</html>
