@import org.hydrogen.domain.sped.SpecialProgramsModels.PwnPrintView
@param PwnPrintView view
@param boolean privacyBlurred = false
@param String backHref = "/sped"
@param String pdfHref = null
!{String lang = view.languageCode() != null ? view.languageCode() : "en";
  boolean es = "es".equalsIgnoreCase(lang);
  boolean ar = "ar".equalsIgnoreCase(lang);
  boolean bn = "bn".equalsIgnoreCase(lang);
  String docTitle = es ? "Notificación Previa por Escrito (IDEA 34 CFR 300.503)"
          : (ar ? "إشعار خطي مسبق (IDEA 34 CFR 300.503)"
          : (bn ? "পূর্ববর্তী লিখিত বিজ্ঞপ্তি (IDEA 34 CFR 300.503)"
          : "Prior Written Notice (IDEA 34 CFR 300.503)"));}
<!DOCTYPE html>
<html lang="${lang}" dir="${view.textDirection()}">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="robots" content="noindex, nofollow">
    <title>Prior Written Notice · Hydrogen SIS</title>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/sped.css">
</head>
<body class="sped-print-body${view.rtl() ? " sped-print-body--rtl" : ""}${privacyBlurred ? " is-privacy-blurred" : ""}">
<div class="sped-print-toolbar">
    <a class="app-button app-button--standard" href="${backHref}">Back</a>
    @if (pdfHref != null)
        <a class="app-button app-button--main" href="${pdfHref}">@template.layout.icon(name = "picture_as_pdf")Download PDF</a>
    @endif
    <span class="b3c-quiet">Use your browser print menu (Ctrl+P) to print or save this notice.</span>
</div>

<main class="sped-print-sheet">
    <header class="sped-print-head">
        <div>
            <h1>${docTitle}</h1>
            <p class="b3c-quiet">Notice <span class="b3c-num">PWN-${view.pwnId()}</span> · ${view.noticeActionCategory()} · ${view.status()}</p>
        </div>
        <div>
            <div><strong>${view.districtName()}</strong></div>
            <div>${view.schoolName()}</div>
            <div class="b3c-num">${view.finalizedAt() != null ? view.finalizedAt().toString() : (view.createdAt() != null ? view.createdAt().toString() : "")}</div>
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
            <dd class="b3c-num">${view.studentGradeLevel() != null ? view.studentGradeLevel() : "Not on file"}</dd>
        </div>
        <div>
            <dt>${es ? "Idioma" : (ar ? "اللغة" : (bn ? "ভাষা" : "Language"))}</dt>
            <dd>${lang}</dd>
        </div>
        @if (view.finalizedByName() != null && !view.finalizedByName().isBlank())
            <div>
                <dt>${es ? "Finalizado por" : (ar ? "تم اعتماده بواسطة" : (bn ? "চূড়ান্ত করেছেন" : "Finalized by"))}</dt>
                <dd>${view.finalizedByName()}</dd>
            </div>
        @endif
        @if (view.snapshotSha256Hex() != null && !view.snapshotSha256Hex().isBlank())
            <div>
                <dt>SHA-256 Digest</dt>
                <dd class="b3c-num">${view.snapshotSha256Hex()}</dd>
            </div>
        @endif
    </dl>

    <section class="sped-print-section">
        <h2>${es ? "1. Acción propuesta o rechazada por el distrito" : (ar ? "1. الإجراء المقترح أو المرفوض من قبل المنطقة التعليمية" : (bn ? "১. জেলা কর্তৃক প্রস্তাবিত বা প্রত্যাখ্যাত পদক্ষেপ" : "1. Action proposed or refused by the district"))}</h2>
        <p data-pii-blur>${view.actionProposedOrRefused()}</p>
    </section>

    <section class="sped-print-section">
        <h2>${es ? "2. Explicación de por qué el distrito propone o rechaza la acción" : (ar ? "2. سبب اقتراح المنطقة التعليمية لهذا الإجراء أو رفضه" : (bn ? "২. জেলা কেন এই পদক্ষেপ প্রস্তাব বা প্রত্যাখ্যান করছে তার ব্যাখ্যা" : "2. Explanation of why the district proposes or refuses the action"))}</h2>
        <p data-pii-blur>${view.explanationWhy()}</p>
    </section>

    <section class="sped-print-section">
        <h2>${es ? "3. Procedimientos de evaluación, pruebas, registros o informes utilizados como base" : (ar ? "3. إجراءات التقييم أو الاختبارات أو السجلات أو التقارير المستخدمة كأساس" : (bn ? "৩. ভিত্তি হিসেবে ব্যবহৃত মূল্যায়ন প্রক্রিয়া, পরীক্ষা, রেকর্ড বা প্রতিবেদন" : "3. Evaluation procedures, assessments, records, or reports used as a basis"))}</h2>
        <p data-pii-blur>${view.evaluationBasis()}</p>
    </section>

    <section class="sped-print-section">
        <h2>${es ? "4. Otras opciones consideradas y razones por las que fueron rechazadas" : (ar ? "4. الخيارات الأخرى التي تم النظر فيها وأسباب رفضها" : (bn ? "৪. বিবেচিত অন্যান্য বিকল্প এবং সেগুলো প্রত্যাখ্যানের কারণ" : "4. Other options considered and why those options were rejected"))}</h2>
        <p data-pii-blur>${view.otherOptionsConsidered()}</p>
    </section>

    <section class="sped-print-section">
        <h2>${es ? "5. Otros factores relevantes para la propuesta o rechazo" : (ar ? "5. عوامل أخرى ذات صلة باقتراح أو رفض المنطقة التعليمية" : (bn ? "৫. জেলার প্রস্তাব বা প্রত্যাখ্যানের সাথে সম্পর্কিত অন্যান্য বিষয়" : "5. Other factors relevant to the district proposal or refusal"))}</h2>
        <p data-pii-blur>${view.otherRelevantFactors() != null && !view.otherRelevantFactors().isBlank() ? view.otherRelevantFactors() : "None noted"}</p>
    </section>

    <section class="sped-print-section">
        <h2>${es ? "6. Declaración de garantías procesales" : (ar ? "6. بيان الضمانات الإجرائية" : (bn ? "৬. প্রক্রিয়াগত সুরক্ষা বিবৃতি" : "6. Procedural safeguards statement"))}</h2>
        <p>${view.safeguardsStatement()}</p>
    </section>

    <section class="sped-print-section">
        <h2>${es ? "7. Fuentes de contacto para obtener asistencia" : (ar ? "7. جهات الاتصال للحصول على المساعدة" : (bn ? "৭. সহায়তার জন্য অভিভাবকদের যোগাযোগের উৎস" : "7. Sources for parents to contact for assistance"))}</h2>
        <p>${view.parentAssistanceContacts()}</p>
    </section>
</main>
</body>
</html>
