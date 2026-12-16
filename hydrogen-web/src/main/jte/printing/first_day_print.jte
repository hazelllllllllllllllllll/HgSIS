@import org.hydrogen.documents.FirstDaySheetDocument
@import org.hydrogen.documents.FirstDaySheetDocument.FirstDayStudentCard
@import org.hydrogen.web.security.TemplateSecurity
@param FirstDaySheetDocument document
@param boolean privacyBlurred = false
@param String backHref = "/printing?tab=first-day"
!{
    String headingText = !document.welcomeHeading().isBlank()
            ? document.welcomeHeading()
            : "Welcome to School · First Day Sheet";
    String appTitle = !document.appBoxTitle().isBlank()
            ? document.appBoxTitle()
            : "Hydrogen Mobile App — Coming Soon";
    String appMessage = !document.appBoxMessage().isBlank()
            ? document.appBoxMessage()
            : "Our mobile app for iOS and Android is on the way. Until it launches, open the portal link on your phone and tap Add to Home Screen.";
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
    <title>First Day Sheets Print Preview · Hydrogen SIS</title>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/printing.css">
</head>
<body class="prt-preview${privacyBlurred ? " is-privacy-blurred" : ""}">
<header class="prt-toolbar">
    <div class="prt-toolbar__left">
        <a class="app-button app-button--text" href="${backHref}">@template.layout.icon(name = "arrow_back")Back to Print Center</a>
        <h1 class="prt-toolbar__title">First Day Sheets Preview</h1>
        <span class="b3c-chip b3c-chip--info"><span class="b3c-num">${document.students().size()}</span> student(s)</span>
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
        @for (FirstDayStudentCard card : document.students())
            <section class="prt-sheet">
                <article class="prt-card">
                    <div class="prt-masthead">
                        <div>
                            <p class="prt-masthead__district">${document.district().districtName()}</p>
                            <h2 class="prt-masthead__school">${!card.schoolName().isBlank() ? card.schoolName() : document.district().schoolName()}</h2>
                        </div>
                        <div class="prt-masthead__doc">
                            <p class="prt-masthead__doc-title">${headingText}</p>
                            <p class="prt-masthead__meta">@if (!termSummary.isBlank())${termSummary} · @endif<span class="b3c-num">${document.generatedOn().toString()}</span></p>
                        </div>
                    </div>

                    @if (!document.welcomeMessage().isBlank())
                        <div class="prt-welcome-box">
                            <p class="prt-welcome-box__text">${document.welcomeMessage()}</p>
                        </div>
                    @endif

                    <dl class="prt-student-bar">
                        <div class="prt-student-bar__item"><dt>Student</dt><dd data-pii-blur>${card.displayName()}</dd></div>
                        <div class="prt-student-bar__item"><dt>${!card.localIdLabel().isBlank() ? card.localIdLabel() : "Local ID"}</dt><dd class="b3c-num" data-pii-blur>${!card.localId().isBlank() ? card.localId() : "Not on file"}</dd></div>
                        <div class="prt-student-bar__item"><dt>Grade</dt><dd class="b3c-num">${!card.gradeLevel().isBlank() ? card.gradeLevel() : "—"}</dd></div>
                        <div class="prt-student-bar__item"><dt>Homeroom</dt><dd>${!card.homeroomLabel().isBlank() ? card.homeroomLabel() : "Not assigned"}</dd></div>
                        <div class="prt-student-bar__item"><dt>Counselor</dt><dd>${!card.counselorName().isBlank() ? card.counselorName() : "Not assigned"}</dd></div>
                        <div class="prt-student-bar__item"><dt>Portal Access</dt><dd>${card.portalProvisioned() ? "Login Ready" : "Pending Setup"}</dd></div>
                    </dl>

                    @if (document.includeBusSummary())
                        <div class="prt-bus-strip">
                            <div><span class="prt-bus-strip__label">AM Bus:</span> ${!card.amBusSummary().isBlank() ? card.amBusSummary() : "Not assigned"}</div>
                            <div><span class="prt-bus-strip__label">PM Bus / Dismissal:</span> ${!card.pmBusSummary().isBlank() ? card.pmBusSummary() : "Not assigned"}</div>
                        </div>
                    @endif

                    @if (document.includeSchedule())
                        @if (card.rows().isEmpty())
                            <p class="prt-empty-note">No active classes are currently scheduled for this student.</p>
                        @else
                            <table class="prt-schedule-table prt-schedule-table--compact">
                                <caption class="b3c-sr-only">Student class schedule</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Period</th>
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
                    @endif

                    @if (document.includeLoginGuide() || document.includeAppBox())
                        <div class="prt-onboarding-grid${(document.includeLoginGuide() && document.includeAppBox()) ? "" : " prt-onboarding-grid--single"}">
                            @if (document.includeLoginGuide())
                                <section class="prt-onboarding-card" aria-label="How to log in">
                                    <h3 class="prt-onboarding-card__title">@template.layout.icon(name = "login")How to Log In to the Student Portal</h3>
                                    @if (!document.portalUrl().isBlank())
                                        <p class="prt-onboarding-card__url">${document.portalUrl()}</p>
                                    @endif
                                    @if (card.portalProvisioned() && !card.portalEmail().isBlank())
                                        <p class="prt-onboarding-card__status"><strong>Your login email:</strong> <code class="app-code" data-pii-blur>${card.portalEmail()}</code></p>
                                    @else
                                        <p class="prt-onboarding-card__status"><strong>Pre-provisioning notice:</strong> Your student portal login is being set up. Once enabled, use your school email address or check with your teacher or front desk.</p>
                                    @endif
                                    <ol class="prt-login-steps">
                                        <li>Open a browser and go to the Student Portal web address above.</li>
                                        <li>Enter your student login email (or select your school single sign-on button).</li>
                                        <li>Enter your one-time sign-in code or use a saved passkey to verify your login.</li>
                                        <li>View your class schedule, attendance, assignments, and grades anytime.</li>
                                    </ol>
                                </section>
                            @endif

                            @if (document.includeAppBox())
                                <section class="prt-onboarding-card" aria-label="Get the mobile app">
                                    <h3 class="prt-onboarding-card__title">@template.layout.icon(name = "tablet")${appTitle}</h3>
                                    <p class="prt-onboarding-card__status">${appMessage}</p>
                                    <div class="prt-app-badges">
                                        <span class="prt-app-badge">@template.layout.icon(name = "devices")iOS · Coming Soon</span>
                                        <span class="prt-app-badge">@template.layout.icon(name = "tablet")Android · Coming Soon</span>
                                    </div>
                                    @if (!document.portalUrl().isBlank())
                                        <p class="prt-field-hint">Phone bookmark: <code class="app-code">${document.portalUrl()}</code></p>
                                    @endif
                                </section>
                            @endif
                        </div>
                    @endif

                    <div class="prt-sheet-footer">
                        <span>
                            @if (!document.schoolPhone().isBlank())School Phone: ${document.schoolPhone()}@endif
                            @if (!document.schoolPhone().isBlank() && !document.attendanceLine().isBlank()) · @endif
                            @if (!document.attendanceLine().isBlank())Attendance Line: ${document.attendanceLine()}@endif
                            @if (document.schoolPhone().isBlank() && document.attendanceLine().isBlank())${!document.district().schoolAddress().isBlank() ? document.district().schoolAddress() : document.district().districtName()}@endif
                        </span>
                        <span>First Day Sheet · Generated <span class="b3c-num">${document.generatedOn().toString()}</span></span>
                    </div>
                </article>
            </section>
        @endfor
    @endif
</main>

<script src="/js/printing_preview.js" defer nonce="${TemplateSecurity.cspNonce()}"></script>
</body>
</html>
