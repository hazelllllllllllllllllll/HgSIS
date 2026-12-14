@import org.hydrogen.domain.sped.SpecialProgramsPhase3Models.TitleIiiNoticeView
@param TitleIiiNoticeView view
@param boolean privacyBlurred = false
@param String backHref = "/special-programs/el"
<!DOCTYPE html>
<html lang="${view.languageCode()}" dir="${view.rtl() ? "rtl" : "ltr"}">
!{String lang = view.languageCode() != null ? view.languageCode() : "en";
  boolean es = "es".equalsIgnoreCase(lang);
  boolean ar = "ar".equalsIgnoreCase(lang);
  boolean bn = "bn".equalsIgnoreCase(lang);}
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="robots" content="noindex, nofollow">
    <title>Title III Parent Notification · Hydrogen SIS</title>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/sped.css">
</head>
<body class="sped-print-body${view.rtl() ? " sped-print-body--rtl" : ""}${privacyBlurred ? " is-privacy-blurred" : ""}">
<div class="sped-print-toolbar">
    <a class="app-button app-button--standard" href="${backHref}">@template.layout.icon(name = "arrow_back")Back</a>
    @if ("en".equalsIgnoreCase(lang))
        <a class="app-button app-button--main" href="/students/${view.studentId()}/special-programs/el/title-iii-notice/print?lang=en" aria-current="page">English</a>
    @else
        <a class="app-button app-button--standard" href="/students/${view.studentId()}/special-programs/el/title-iii-notice/print?lang=en">English</a>
    @endif
    @if (es)
        <a class="app-button app-button--main" href="/students/${view.studentId()}/special-programs/el/title-iii-notice/print?lang=es" aria-current="page">Español</a>
    @else
        <a class="app-button app-button--standard" href="/students/${view.studentId()}/special-programs/el/title-iii-notice/print?lang=es">Español</a>
    @endif
    @if (ar)
        <a class="app-button app-button--main" href="/students/${view.studentId()}/special-programs/el/title-iii-notice/print?lang=ar" aria-current="page">العربية</a>
    @else
        <a class="app-button app-button--standard" href="/students/${view.studentId()}/special-programs/el/title-iii-notice/print?lang=ar">العربية</a>
    @endif
    @if (bn)
        <a class="app-button app-button--main" href="/students/${view.studentId()}/special-programs/el/title-iii-notice/print?lang=bn" aria-current="page">বাংলা</a>
    @else
        <a class="app-button app-button--standard" href="/students/${view.studentId()}/special-programs/el/title-iii-notice/print?lang=bn">বাংলা</a>
    @endif
    <span class="b3c-quiet">Use your browser print menu (Ctrl+P) to print or save as PDF.</span>
</div>

<main class="sped-print-sheet">
    <header class="sped-print-head">
        <div>
            <h1>${view.noticeHeading()}</h1>
            <p class="b3c-quiet">${view.districtName()} · ${view.schoolName()}</p>
        </div>
        <div>
            <div><strong>${view.districtName()}</strong></div>
            <div>${view.schoolName()}</div>
            <div class="b3c-num">${view.generatedOn() != null ? view.generatedOn().toString() : ""}</div>
        </div>
    </header>

    <dl class="sped-dl">
        <div>
            <dt>${es ? "Estudiante" : (ar ? "الطالب" : (bn ? "শিক্ষার্থী" : "Student"))}</dt>
            <dd data-pii-blur>${view.studentFullName()}</dd>
        </div>
        <div>
            <dt>${es ? "ID SIS" : (ar ? "رقم الطالب" : (bn ? "শিক্ষার্থী আইডি" : "Student ID"))}</dt>
            <dd class="b3c-num" data-pii-blur>${view.studentSisId()}</dd>
        </div>
        <div>
            <dt>${es ? "Grado" : (ar ? "الصف" : (bn ? "শ্রেণি" : "Grade"))}</dt>
            <dd class="b3c-num">${view.gradeLevel() != null ? view.gradeLevel() : "—"}</dd>
        </div>
        <div>
            <dt>${es ? "Idioma del hogar / principal" : (ar ? "لغة المنزل / الأساسية" : (bn ? "গৃহ / প্রাথমিক ভাষা" : "Home / primary language"))}</dt>
            <dd data-pii-blur>${view.homeLanguageCode()} / ${view.primaryLanguageCode()}</dd>
        </div>
        <div>
            <dt>${es ? "Programa" : (ar ? "البرنامج" : (bn ? "কর্মসূচি" : "Program"))}</dt>
            <dd>${view.titleIiiProgramCode() != null && !view.titleIiiProgramCode().isBlank() ? view.titleIiiProgramCode() : "ESL / ELD Support"}</dd>
        </div>
        <div>
            <dt>${es ? "Notificación anterior" : (ar ? "تاريخ الإشعار السابق" : (bn ? "পূর্ববর্তী বিজ্ঞপ্তির তারিখ" : "Prior notice date"))}</dt>
            <dd class="b3c-num">${view.lastTitleIiiNoticeOn() != null ? view.lastTitleIiiNoticeOn().toString() : "—"}</dd>
        </div>
    </dl>

    <p data-pii-blur><strong>${view.greetingLine()}</strong></p>

    <section class="sped-print-section">
        <h2>${es ? "1. Identificación y estado de estudiante de inglés" : (ar ? "1. التعريف وحالة متعلم اللغة الإنجليزية" : (bn ? "১. শনাক্তকরণ ও ইংরেজি ভাষা শিক্ষার্থীর অবস্থা" : "1. Identification and EL status"))}</h2>
        <p>${view.identificationSummary()}</p>
        @if (view.flepMonitoringYear() != null)
            <p class="b3c-num">${es ? "Año de monitoreo FLEP: " : (ar ? "سنة متابعة FLEP: " : (bn ? "FLEP পর্যবেক্ষণ বর্ষ: " : "FLEP monitoring year: "))}${view.flepMonitoringYear().toString()} / 4</p>
        @endif
        @if (view.parentWaivedElServices())
            <p>${es ? "Los padres rechazaron los servicios suplementarios de EL; la evaluación anual WIDA ACCESS sigue siendo requerida por la ley federal." : (ar ? "تم رفض خدمات الدعم الإضافية؛ يبقى اختبار WIDA ACCESS السنوي مطلوباً بموجب القانون الفيدرالي." : (bn ? "অভিভাবক অতিরিক্ত সহায়তা সেবা প্রত্যাখ্যান করেছেন; তবে বার্ষিক WIDA ACCESS মূল্যায়ন ফেডারেল আইন অনুযায়ী বাধ্যতামূলক।" : "Supplemental EL services have been waived by parent request; annual WIDA ACCESS proficiency testing remains required under federal Title III."))}</p>
        @endif
    </section>

    <section class="sped-print-section">
        <h2>${es ? "2. Resultados de la evaluación WIDA ACCESS" : (ar ? "2. نتائج تقييم WIDA ACCESS" : (bn ? "২. WIDA ACCESS মূল্যায়নের ফলাফল" : "2. WIDA ACCESS assessment results"))}</h2>
        <p>${view.assessmentSummary()}</p>
        <table class="b3c-table-wide">
            <caption class="b3c-sr-only">WIDA ACCESS composite and domain proficiency scores</caption>
            <thead>
                <tr>
                    <th scope="col">${es ? "Compuesto" : (ar ? "الدرجة المركبة" : (bn ? "সামগ্রিক" : "Composite"))}</th>
                    <th scope="col">${es ? "Comprensión auditiva" : (ar ? "الاستماع" : (bn ? "শোনা" : "Listening"))}</th>
                    <th scope="col">${es ? "Expresión oral" : (ar ? "التحدث" : (bn ? "বলা" : "Speaking"))}</th>
                    <th scope="col">${es ? "Lectura" : (ar ? "القراءة" : (bn ? "পড়া" : "Reading"))}</th>
                    <th scope="col">${es ? "Escritura" : (ar ? "الكتابة" : (bn ? "লেখা" : "Writing"))}</th>
                </tr>
            </thead>
            <tbody>
                <tr>
                    <td class="b3c-num">${view.widaCompositeScore() != null ? view.widaCompositeScore().toPlainString() : "—"}</td>
                    <td class="b3c-num">${view.widaListeningScore() != null ? view.widaListeningScore().toPlainString() : "—"}</td>
                    <td class="b3c-num">${view.widaSpeakingScore() != null ? view.widaSpeakingScore().toPlainString() : "—"}</td>
                    <td class="b3c-num">${view.widaReadingScore() != null ? view.widaReadingScore().toPlainString() : "—"}</td>
                    <td class="b3c-num">${view.widaWritingScore() != null ? view.widaWritingScore().toPlainString() : "—"}</td>
                </tr>
            </tbody>
        </table>
    </section>

    <section class="sped-print-section">
        <h2>${es ? "3. Programa de instrucción" : (ar ? "3. البرنامج التعليمي" : (bn ? "৩. শিক্ষামূলক কর্মসূচি" : "3. Instructional program"))}</h2>
        <p>${view.programDescription()}</p>
    </section>

    <section class="sped-print-section">
        <h2>${es ? "4. Derechos de los padres y participación en el programa" : (ar ? "4. حقوق أولياء الأمور والمشاركة في البرنامج" : (bn ? "৪. অভিভাবকের অধিকার ও কর্মসূচিতে অংশগ্রহণ" : "4. Parent rights and program participation"))}</h2>
        <p>${view.parentRightsStatement()}</p>
    </section>
</main>
</body>
</html>
