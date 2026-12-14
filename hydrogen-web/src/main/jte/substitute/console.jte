@import java.util.List
@import org.hydrogen.domain.substitute.SubstituteModels.ConsoleSection
@import org.hydrogen.domain.substitute.SubstituteModels.SectionSheet
@param String districtName
@param String dayLabel
@param String substituteName
@param boolean onPass
@param String passUntil = null
@param List<ConsoleSection> sections
@param SectionSheet sheet = null
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param String notice = null
@param String error = null
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <title>Substitute console · Hydrogen SIS</title>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/substitute.css">
</head>
<body class="sub-body b3c-page${privacyBlurred ? " is-privacy-blurred" : ""}">
<a class="skip-link b3c-skip" href="#main-content">Skip to main content</a>
<header class="sub-band sub-band--blue sub-console-bar">
    <div>
        <span class="sub-band__kind">Substitute console</span>
        <span class="sub-band__scope">${districtName}@if (!schoolName.isEmpty()) · ${schoolName}@endif · ${dayLabel}</span>
        @if (sheet != null)
            <span class="sub-band__scope">Covering for ${sheet.section().coveringFor()}</span>
        @endif
        @if (onPass && passUntil != null)
            <span class="sub-band__scope">Day Pass active until ${passUntil}</span>
        @endif
    </div>
    <div class="sub-console-bar__actions">
        <form method="post" action="/ui/privacy-blur" class="sub-inline-form">
            @template.layout.csrf()
            <input type="hidden" name="blur" value="${privacyBlurred ? "off" : "on"}">
            <input type="hidden" name="next" value="${currentPath}">
            <button type="submit" class="app-button app-button--standard">Privacy Blur: ${privacyBlurred ? "on" : "off"}</button>
        </form>
        <form method="post" action="/sub/sign-out" class="sub-inline-form">
            @template.layout.csrf()
            <button type="submit" class="app-button app-button--standard">Sign Out</button>
        </form>
    </div>
</header>

<main class="sub-console" id="main-content">
    @if (notice != null && !notice.isBlank())
        <div class="sub-banner sub-banner--green" role="status"><p class="sub-banner__title">${notice}</p></div>
    @endif
    @if (error != null && !error.isBlank())
        <div class="sub-banner sub-banner--red" role="alert"><p class="sub-banner__title">${error}</p></div>
    @endif

    @if (sections.isEmpty())
        <section class="b3c-box">
            <div class="b3c-box__head"><h1 class="b3c-box__title">No classes to cover</h1></div>
            <p class="b3c-box__empty">You are not covering any classes today. If you expect to, ask the Coverage Desk.</p>
        </section>
    @else
        <nav class="sub-periods" aria-label="Covered periods">
            @for (var s : sections)
                <a class="sub-period${sheet != null && sheet.section().sectionId() == s.sectionId() ? " sub-period--current" : ""}${s.submitted() ? " sub-period--done" : ""}"
                   href="/sub/console/sections/${s.sectionId()}">
                    <span class="sub-period__name">${s.periodLabel().isEmpty() ? s.title() : s.periodLabel()}</span>
                    <span class="sub-period__title">${s.title()}</span>
                    <span class="sub-period__state">${s.submitted() ? "Submitted " + s.submittedAt() : "Due"}</span>
                </a>
            @endfor
        </nav>
    @endif

    @if (sheet != null)
        <section class="b3c-box b3c-box--flush" aria-labelledby="sub-roll-title">
            <div class="b3c-box__head">
                <h1 class="b3c-box__title" id="sub-roll-title">${sheet.section().title()} · Roll-call</h1>
                <span class="b3c-box__meta">
                    ${sheet.section().periodLabel()}
                    @if (sheet.section().room() != null && !sheet.section().room().isBlank()) · Room ${sheet.section().room()}@endif
                    · <span class="b3c-num">${sheet.students().size()}</span> students
                </span>
                @if (sheet.section().allowGradebook())
                    <a class="app-button app-button--standard" href="/gradebook/sections/${sheet.section().sectionId()}">Open Gradebook</a>
                @endif
            </div>
            <form method="post" action="/sub/console/sections/${sheet.section().sectionId()}/attendance">
                @template.layout.csrf()
                <p class="sub-help">Anyone you leave unmarked is recorded Present. A mark the Attendance Desk has locked stays as it is.</p>
                <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Roster">
                    <table class="b3c-table-wide sub-roster">
                        <caption class="b3c-sr-only">Roll-call for this period</caption>
                        <thead>
                            <tr>
                                <th scope="col">Student</th>
                                <th scope="col">Seat</th>
                                <th scope="col">Safety and classroom info</th>
                                <th scope="col">Mark</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var st : sheet.students())
                                <tr>
                                    <td>
                                        <strong data-pii-blur="true">${st.listName()}</strong>
                                        @if (st.preferredFirstName() != null)
                                            <span class="b3c-quiet" data-pii-blur="true">("${st.preferredFirstName()}")</span>
                                        @endif
                                    </td>
                                    <td class="b3c-num">${st.seat() == null ? "—" : st.seat()}</td>
                                    <td>
                                        @for (var chip : st.chips())
                                            <details class="sub-chip sub-chip--${chip.severity()}" data-pii-blur="true">
                                                <summary>${chip.label()}</summary>
                                                <p>${chip.actionSummary()}</p>
                                                @if (chip.rescueLocation() != null && !chip.rescueLocation().isBlank())
                                                    <p>Rescue medication: ${chip.rescueLocation()}</p>
                                                @endif
                                            </details>
                                        @endfor
                                        @if (st.inClinicSince() != null)
                                            <span class="sub-pill" data-pii-blur="true">In Clinic (since ${st.inClinicSince()})</span>
                                        @endif
                                        @if (!st.accommodations().isEmpty())
                                            <details class="sub-accom" data-pii-blur="true">
                                                <summary>Accommodations (${st.accommodations().size()})</summary>
                                                <ul>
                                                    @for (var a : st.accommodations())
                                                        <li><strong>${a.category().replace("_", " ")}</strong>: ${a.description()}</li>
                                                    @endfor
                                                </ul>
                                            </details>
                                        @endif
                                        @if (st.chips().isEmpty() && st.inClinicSince() == null && st.accommodations().isEmpty())
                                            <span class="b3c-quiet">—</span>
                                        @endif
                                    </td>
                                    <td>
                                        @if (st.deskLocked())
                                            <span class="sub-lock">Desk Lock: ${st.currentCode()}</span>
                                        @else
                                            <div class="sub-marks" role="radiogroup" aria-label="Attendance mark">
                                                @for (var code : sheet.codes())
                                                    <label class="sub-mark" title="${code.label()}">
                                                        <input type="radio" name="mark_${st.studentId()}" value="${code.code()}" checked="${code.code().equals(st.currentCode())}">
                                                        <span>${code.code()}</span>
                                                    </label>
                                                @endfor
                                            </div>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
                <div class="sub-submit-row">
                    <button type="submit" class="app-button app-button--main sub-button">Submit Roll-Call</button>
                </div>
            </form>
        </section>
    @endif
</main>
</body>
</html>
