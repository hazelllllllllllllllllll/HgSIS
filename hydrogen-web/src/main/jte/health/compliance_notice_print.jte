@import org.hydrogen.domain.health.HealthNoticeService.ComplianceNoticeDocument
@param long studentId
@param ComplianceNoticeDocument notice
@param boolean privacyBlurred = false
@param String cspNonce = null
!{String lang = notice.languageCode();}
!{String dir = notice.rtl() ? "rtl" : "ltr";}
!{String noticeType = notice.noticeType();}
<!DOCTYPE html>
<html lang="${lang}" dir="${dir}">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <title>Health Compliance Notice · Hydrogen SIS</title>
    <style nonce="${cspNonce}">
        :root {
            --ink: #262626;
            --muted: #666666;
            --line: #dadada;
            --surface: #ffffff;
            --page: #f4f4f4;
            --accent: #0072c6;
            --accent-ink: #ffffff;
        }
        * { box-sizing: border-box; }
        .b3c-num { font-variant-numeric: tabular-nums; }
        body {
            margin: 0;
            padding: 24px 16px;
            background: var(--page);
            color: var(--ink);
            font-family: system-ui, -apple-system, "Segoe UI", "Noto Sans Arabic", "Noto Sans Bengali", Arial, sans-serif;
            line-height: 1.55;
        }
        .notice-toolbar {
            max-width: 780px;
            margin: 0 auto 16px;
            padding: 12px 16px;
            background: var(--surface);
            border: 1px solid var(--line);
            display: flex;
            flex-wrap: wrap;
            gap: 8px 12px;
            align-items: center;
            justify-content: space-between;
            direction: ltr;
        }
        .notice-toolbar__group {
            display: flex;
            flex-wrap: wrap;
            gap: 8px;
            align-items: center;
        }
        .notice-btn {
            display: inline-block;
            padding: 7px 12px;
            font-size: 0.9rem;
            font-weight: 600;
            text-decoration: none;
            border: 1px solid var(--line);
            background: var(--surface);
            color: var(--ink);
            cursor: pointer;
        }
        .notice-btn--primary {
            background: var(--accent);
            border-color: var(--accent);
            color: var(--accent-ink);
        }
        .notice-btn--active {
            background: #1f2937;
            border-color: #1f2937;
            color: #ffffff;
        }
        .notice-sheet {
            max-width: 780px;
            margin: 0 auto;
            padding: 32px 36px;
            background: var(--surface);
            border: 1px solid var(--line);
        }
        .notice-masthead {
            border-bottom: 2px solid var(--ink);
            padding-bottom: 12px;
            margin-bottom: 20px;
        }
        .notice-district {
            margin: 0;
            font-size: 0.95rem;
            font-weight: 700;
            color: var(--muted);
        }
        .notice-title {
            margin: 6px 0 0;
            font-size: 1.45rem;
            font-weight: 700;
            color: var(--ink);
        }
        .notice-meta {
            display: grid;
            grid-template-columns: repeat(2, minmax(0, 1fr));
            gap: 8px 18px;
            margin: 0 0 20px;
            padding: 12px 14px;
            background: #f9fafb;
            border: 1px solid var(--line);
            font-size: 0.92rem;
        }
        .notice-meta dt {
            font-weight: 600;
            color: var(--muted);
            font-size: 0.82rem;
        }
        .notice-meta dd {
            margin: 2px 0 0;
            font-weight: 600;
        }
        .notice-body p {
            margin: 0 0 14px;
        }
        .notice-list {
            margin: 0 0 16px;
            padding-inline-start: 22px;
        }
        .notice-list li {
            margin: 6px 0;
        }
        .notice-deadline {
            padding: 12px 14px;
            margin: 16px 0;
            background: #ffcc00;
            border: 1px solid #b35900;
            color: #262626;
            font-weight: 600;
        }
        .notice-footer {
            margin-top: 24px;
            padding-top: 12px;
            border-top: 1px solid var(--line);
            font-size: 0.84rem;
            color: var(--muted);
        }
        body.is-privacy-blurred [data-pii-blur="true"] {
            filter: blur(6px);
        }
        @media (max-width: 599px) {
            body { padding: 12px; }
            .notice-sheet { padding: 20px 16px; }
            .notice-meta { grid-template-columns: minmax(0, 1fr); }
            .notice-btn { display: inline-flex; align-items: center; min-height: 44px; }
        }
        @media print {
            body {
                background: #ffffff;
                padding: 0;
            }
            .no-print {
                display: none !important;
            }
            .notice-sheet {
                max-width: none;
                border: none;
                padding: 0;
            }
        }
    </style>
</head>
<body class="${privacyBlurred ? "is-privacy-blurred" : ""}">
    <nav class="notice-toolbar no-print" aria-label="Notice controls">
        <div class="notice-toolbar__group">
            <a class="notice-btn" href="/students/${studentId}/health">&#8249; Student Health</a>
            <button type="button" class="notice-btn notice-btn--primary" data-print-notice>Print notice</button>
            @if (notice.pdfSupported())
                <a class="notice-btn" href="/students/${studentId}/health/compliance-notice.pdf?type=${noticeType}&amp;lang=${lang}">Download PDF</a>
            @endif
        </div>
        <div class="notice-toolbar__group" aria-label="Language">
            <a class="notice-btn ${"en".equals(lang) ? "notice-btn--active" : ""}" href="/students/${studentId}/health/compliance-notice?type=${noticeType}&amp;lang=en">English</a>
            <a class="notice-btn ${"es".equals(lang) ? "notice-btn--active" : ""}" href="/students/${studentId}/health/compliance-notice?type=${noticeType}&amp;lang=es">Espa&#241;ol</a>
            <a class="notice-btn ${"ar".equals(lang) ? "notice-btn--active" : ""}" href="/students/${studentId}/health/compliance-notice?type=${noticeType}&amp;lang=ar">&#1575;&#1604;&#1593;&#1585;&#1576;&#1610;&#1577;</a>
            <a class="notice-btn ${"bn".equals(lang) ? "notice-btn--active" : ""}" href="/students/${studentId}/health/compliance-notice?type=${noticeType}&amp;lang=bn">&#2476;&#2494;&#2434;&#2482;&#2494;</a>
        </div>
    </nav>

    <article class="notice-sheet">
        <header class="notice-masthead">
            <p class="notice-district">${notice.districtName()} · ${notice.schoolName()}</p>
            <h1 class="notice-title">${notice.heading()}</h1>
        </header>

        <dl class="notice-meta">
            <div>
                <dt>Student</dt>
                <dd data-pii-blur="true">${notice.studentDisplayName()}</dd>
            </div>
            <div>
                <dt>SIS ID / Grade</dt>
                <dd class="b3c-num" data-pii-blur="true">${notice.sisId() != null ? notice.sisId() : "-"} · ${notice.gradeLevel() != null ? notice.gradeLevel() : "-"}</dd>
            </div>
            <div>
                <dt>School Year</dt>
                <dd class="b3c-num">${notice.schoolYearName()}</dd>
            </div>
            <div>
                <dt>Date Issued</dt>
                <dd class="b3c-num">${notice.generatedOn().toString()}</dd>
            </div>
        </dl>

        <section class="notice-body">
            <p>${notice.salutation()}</p>
            <p>${notice.introParagraph()}</p>

            @if (!notice.actionItems().isEmpty())
                <ul class="notice-list">
                    @for (var item : notice.actionItems())
                        <li>${item}</li>
                    @endfor
                </ul>
            @endif

            @if (notice.deadlineLine() != null && !notice.deadlineLine().isBlank())
                <p class="notice-deadline">${notice.deadlineLine()}</p>
            @endif

            <p>${notice.closingParagraph()}</p>
        </section>

        <footer class="notice-footer">
            <span>${notice.districtName()} · ${notice.schoolName()} · ${notice.schoolYearName()}</span>
        </footer>
    </article>

    <script nonce="${cspNonce}">
        (function () {
            var btn = document.querySelector("[data-print-notice]");
            if (btn) {
                btn.addEventListener("click", function () {
                    window.print();
                });
            }
        })();
    </script>
</body>
</html>
