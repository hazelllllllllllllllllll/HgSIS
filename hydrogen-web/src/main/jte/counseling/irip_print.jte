@import org.hydrogen.domain.counseling.CounselingPhase2Models.IripPrintView
@import org.hydrogen.web.security.TemplateSecurity
@param IripPrintView view
<!DOCTYPE html>
<html lang="${view.lang()}" dir="${view.rtl() ? "rtl" : "ltr"}">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="robots" content="noindex, nofollow">
    <title>Reading improvement notice</title>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/counseling.css">
</head>
<body class="cns-print-body${view.rtl() ? " cns-print-body--rtl" : ""}">
<div class="cns-print-toolbar">
    <a class="app-button app-button--text" href="/counseling/mtss/${view.planId()}">${view.t("back")}</a>
    <a class="app-button ${"en".equals(view.lang()) ? "app-button--main" : "app-button--standard"}"
       href="/counseling/mtss/${view.planId()}/irip-print?lang=en"
       aria-current="${"en".equals(view.lang()) ? "page" : null}">English</a>
    <a class="app-button ${"es".equals(view.lang()) ? "app-button--main" : "app-button--standard"}"
       href="/counseling/mtss/${view.planId()}/irip-print?lang=es"
       aria-current="${"es".equals(view.lang()) ? "page" : null}">Español</a>
    <a class="app-button ${"ar".equals(view.lang()) ? "app-button--main" : "app-button--standard"}"
       href="/counseling/mtss/${view.planId()}/irip-print?lang=ar"
       aria-current="${"ar".equals(view.lang()) ? "page" : null}">العربية</a>
    <a class="app-button ${"bn".equals(view.lang()) ? "app-button--main" : "app-button--standard"}"
       href="/counseling/mtss/${view.planId()}/irip-print?lang=bn"
       aria-current="${"bn".equals(view.lang()) ? "page" : null}">বাংলা</a>
    <button type="button" class="app-button app-button--main" id="cns-irip-print-btn">${view.t("print")}</button>
</div>

<main class="cns-print-sheet">
    <header class="cns-print-head">
        <div>
            <h1>${view.t("title")}</h1>
            <div>${view.t("citation")}</div>
        </div>
        <div>
            <div>${view.districtName()}</div>
            <div>${view.schoolName()}</div>
            <div class="b3c-num">${view.schoolYearName()}</div>
        </div>
    </header>

    <dl class="cns-dl">
        <div>
            <dt>${view.t("student")}</dt>
            <dd data-pii-blur="true">${view.studentDisplayName()}</dd>
        </div>
        <div>
            <dt>${view.t("sisId")}</dt>
            <dd class="b3c-num" data-pii-blur="true">${view.sisId()}</dd>
        </div>
        <div>
            <dt>${view.t("grade")}</dt>
            <dd class="b3c-num">${view.gradeLevel()}</dd>
        </div>
        <div>
            <dt>${view.t("leadStaff")}</dt>
            <dd>${view.leadStaffName()}</dd>
        </div>
        <div>
            <dt>${view.t("identifiedOn")}</dt>
            <dd class="b3c-num">${view.identifiedOn() != null ? view.identifiedOn().toString() : "—"}</dd>
        </div>
        <div>
            <dt>${view.t("deadlineOn")}</dt>
            <dd class="b3c-num">${view.deadlineOn() != null ? view.deadlineOn().toString() : "—"}</dd>
        </div>
        <div>
            <dt>${view.t("notifiedOn")}</dt>
            <dd class="b3c-num">${view.parentNotifiedOn() != null ? view.parentNotifiedOn().toString() : "—"}</dd>
        </div>
        <div>
            <dt>${view.t("focusArea")}</dt>
            <dd>${view.focusAreaLabel()}</dd>
        </div>
    </dl>

    <section class="cns-print-section">
        <h2>${view.t("goal")}</h2>
        <p data-pii-blur="true">${view.goalStatement()}</p>
    </section>

    <section class="cns-print-section">
        <h2>${view.t("strategy")}</h2>
        <p data-pii-blur="true">${view.strategySummary()}</p>
        <p class="b3c-num">${view.t("monitoring")}: ${view.metricName()} (${view.metricUnit()}) · ${view.baselineScore() != null ? view.baselineScore().toPlainString() : "—"} to ${view.targetScore() != null ? view.targetScore().toPlainString() : "—"} · Every ${view.monitoringCadenceDays()} days</p>
    </section>

    <section class="cns-print-section">
        <h2>${view.t("readAtHomeTitle")}</h2>
        <p>${view.t("readAtHomeBody")}</p>
    </section>

    <div class="cns-print-sigs">
        <div>${view.t("guardianSig")}</div>
        <div>${view.t("schoolSig")}</div>
    </div>
</main>
<script nonce="${TemplateSecurity.cspNonce()}">
    document.getElementById("cns-irip-print-btn").addEventListener("click", function () { window.print(); });
</script>
</body>
</html>
