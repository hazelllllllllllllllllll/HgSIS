@import java.time.LocalDate
@import org.hydrogen.domain.onboarding.DistrictOnboardingModels.CheckStatus
@import org.hydrogen.domain.onboarding.DistrictOnboardingModels.DataCounts
@import org.hydrogen.domain.onboarding.DistrictOnboardingModels.LaunchpadSnapshot
@import org.hydrogen.domain.onboarding.DistrictOnboardingModels.OnboardingStage
@import org.hydrogen.domain.onboarding.DistrictOnboardingModels.OnboardingState
@import org.hydrogen.domain.onboarding.DistrictOnboardingModels.ReadinessCheck
@import org.hydrogen.web.onboarding.DistrictOnboardingController
@import org.hydrogen.web.security.TemplateSecurity
@import org.hydrogen.web.ui.shell.UiShellContext
@param String districtName
@param boolean privacyBlurred = false
@param LaunchpadSnapshot snapshot
@param LocalDate generatedDate
!{
    OnboardingState state = snapshot.state();
    DataCounts counts = snapshot.counts();
    String effectiveDistrict = UiShellContext.resolveDistrictName(districtName);
    String accentClass = UiShellContext.accentBodyClass();
    String brandThemeHref = UiShellContext.brandThemeCssHref();
    String statusLabel = DistrictOnboardingController.formatLaunchStatus(state.status());
}
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="robots" content="noindex, nofollow">
    <title>District Handoff Summary</title>
    <link rel="stylesheet" href="/css/b3c.css">
    @if(brandThemeHref != null)
        <link rel="stylesheet" href="${brandThemeHref}">
    @endif
    <link rel="stylesheet" href="/css/onboarding.css">
</head>
<body class="onb-print-body ${accentClass}${privacyBlurred ? " is-privacy-blurred" : ""}">
<header class="onb-print-toolbar">
    <div class="onb-print-toolbar__left">
        <a class="app-button app-button--text" href="/district/onboarding">@template.layout.icon(name = "arrow_back")Back to Launch Checklist</a>
        <h1 class="onb-print-toolbar__title">District Handoff Summary Sheet</h1>
        <span class="b3c-chip b3c-chip--info">${statusLabel}</span>
    </div>
    <div class="onb-print-toolbar__right">
        <a class="app-button app-button--standard" href="/printing?tab=first-day">@template.layout.icon(name = "article")Print First Day Sheets</a>
        <a class="app-button app-button--standard" href="/portals/invitations">@template.layout.icon(name = "mail")Guardian Invitations</a>
        <button type="button" class="app-button app-button--main" data-print-now>@template.layout.icon(name = "article")Print Now</button>
    </div>
</header>

<main class="onb-print-main">
    <section class="onb-print-sheet" aria-label="Printable district onboarding handoff summary">
        <div class="onb-print-masthead">
            <div>
                <p class="onb-print-masthead__eyebrow">District Implementation Handoff</p>
                <h2 class="onb-print-masthead__district">${effectiveDistrict}</h2>
            </div>
            <div class="onb-print-masthead__right">
                <p class="onb-print-masthead__status">${statusLabel}</p>
                <p class="onb-print-masthead__date">Generated ${generatedDate.toString()}</p>
            </div>
        </div>

        <dl class="onb-print-meta">
            <div class="onb-print-meta__item">
                <dt>Target Go-Live Date</dt>
                <dd class="b3c-num">${state.targetGoLiveDate() != null ? state.targetGoLiveDate().toString() : "Not scheduled"}</dd>
            </div>
            <div class="onb-print-meta__item">
                <dt>Implementation Lead</dt>
                <dd>${state.implementationLead() != null && !state.implementationLead().isBlank() ? state.implementationLead() : "Not assigned"}</dd>
            </div>
            <div class="onb-print-meta__item">
                <dt>Launch Readiness</dt>
                <dd class="b3c-num">${snapshot.percentComplete()}% (${snapshot.completedStages()} / ${snapshot.totalStages()} stages)</dd>
            </div>
            <div class="onb-print-meta__item">
                <dt>Data Environment</dt>
                <dd>${state.sandboxMode() ? "Sandbox Sample Data" : (state.launchedAt() != null ? "Live (" + DistrictOnboardingController.formatTimestamp(state.launchedAt()) + ")" : "Production Setup")}</dd>
            </div>
        </dl>

        <div>
            <h3 class="onb-print-section-title">Live District Data Inventory</h3>
            <div class="onb-counts-grid">
                <div class="onb-count-cell"><div class="onb-count-cell__label">Buildings / Schools</div><div class="onb-count-cell__value">${counts.schools()}</div></div>
                <div class="onb-count-cell"><div class="onb-count-cell__label">School Years</div><div class="onb-count-cell__value">${counts.schoolYears()}</div></div>
                <div class="onb-count-cell"><div class="onb-count-cell__label">Marking Terms</div><div class="onb-count-cell__value">${counts.terms()}</div></div>
                <div class="onb-count-cell"><div class="onb-count-cell__label">Staff Accounts</div><div class="onb-count-cell__value">${counts.staff()}</div></div>
                <div class="onb-count-cell"><div class="onb-count-cell__label">Active Students</div><div class="onb-count-cell__value">${counts.students()}</div></div>
                <div class="onb-count-cell"><div class="onb-count-cell__label">Guardians Linked</div><div class="onb-count-cell__value">${counts.guardians()}</div></div>
                <div class="onb-count-cell"><div class="onb-count-cell__label">Class Sections</div><div class="onb-count-cell__value">${counts.sections()}</div></div>
                <div class="onb-count-cell"><div class="onb-count-cell__label">Student Schedules</div><div class="onb-count-cell__value">${counts.schedules()}</div></div>
            </div>
        </div>

        <div>
            <h3 class="onb-print-section-title">7-Stage Launch Readiness Summary (${snapshot.blockerCount()} Critical Blocker(s))</h3>
            <table class="onb-print-table">
                <caption class="b3c-sr-only">Launch readiness summary</caption>
                <thead>
                    <tr>
                        <th scope="col">Stage</th>
                        <th scope="col">Status</th>
                        <th scope="col">Checks</th>
                        <th scope="col">Live Verification Details</th>
                    </tr>
                </thead>
                <tbody>
                    @for (OnboardingStage stage : snapshot.stages())
                        !{
                            boolean hasBlocker = stage.checks().stream().anyMatch(c -> c.status() == CheckStatus.BLOCKER);
                        }
                        <tr>
                            <td><strong>Stage ${stage.number()}: ${stage.title()}</strong></td>
                            <td>${stage.complete() ? "Complete" : (hasBlocker ? "Blocker" : "Action Needed")}</td>
                            <td class="b3c-num">${stage.completedChecks()} / ${stage.totalChecks()}</td>
                            <td>
                                @for (int idx = 0; idx < stage.checks().size(); idx++)
                                    !{ReadinessCheck c = stage.checks().get(idx);}
                                    @if (idx > 0) · @endif
                                    <strong>${c.label()}</strong>: ${c.detail() != null && !c.detail().isBlank() ? c.detail() : c.status().name()}
                                @endfor
                            </td>
                        </tr>
                    @endfor
                </tbody>
            </table>
        </div>

        <div>
            <h3 class="onb-print-section-title">Implementation Notes &amp; Cutover Runbook</h3>
            <div class="onb-print-notes">${state.handoffNotes() != null && !state.handoffNotes().isBlank() ? state.handoffNotes() : "No handoff notes recorded yet. Add implementation notes on the District Onboarding Launch Checklist."}</div>
        </div>

        <div class="onb-no-print">
            <h3 class="onb-print-section-title">Day-One Distribution &amp; Portal Launch Links</h3>
            <div class="onb-print-links">
                <a class="app-button app-button--standard" href="/printing?tab=first-day">@template.layout.icon(name = "article")Print First Day Sheets</a>
                <a class="app-button app-button--standard" href="/portals/invitations">@template.layout.icon(name = "mail")Guardian Portal Invitations</a>
                <a class="app-button app-button--standard" href="/portals/invitations/students">@template.layout.icon(name = "school")Student Portal Accounts</a>
                <a class="app-button app-button--standard" href="/district/onboarding/import">@template.layout.icon(name = "upload_file")Legacy Data Import Workbench</a>
            </div>
        </div>

        <div class="onb-print-footer">
            <span>${effectiveDistrict} · District Onboarding Handoff Summary</span>
            <span>Generated <span class="b3c-num">${generatedDate.toString()}</span></span>
        </div>
    </section>
</main>

<script src="/js/printing_preview.js" defer nonce="${TemplateSecurity.cspNonce()}"></script>
</body>
</html>
