@import org.hydrogen.domain.portals.PortalAccessService.ViewerRole
@import org.hydrogen.domain.standards.StandardsPhase2Models.PortalReleasedReportCard
@import org.hydrogen.domain.standards.StandardsPhase2Models.PortalReportCardsWorkspace
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param PortalReportCardsWorkspace workspace
!{var portalLabel = workspace.viewerRole() == ViewerRole.STUDENT ? "Student portal" : "Family portal";}
!{var preferredLang = workspace.viewerPreferredLanguage();}
!{var preferredUpper = preferredLang.toUpperCase();}
@template.layout.b3c_shell(
    pageTitle = portalLabel,
    districtName = districtName,
    schoolName = workspace.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Home",
    stepper = @`<a class="b3c-step" href="/portal/students/${workspace.studentId()}">&#8249; Back to student overview</a>`,
    pivots = @`
        @template.layout.pivot(label = "overview", href = "/portal/students/" + workspace.studentId(), current = false)
        @template.layout.pivot(label = "report cards", href = "/portal/students/" + workspace.studentId() + "/report-cards", current = true)
        @if (workspace.standardsModuleEnabled() && workspace.k5Student())
            @template.layout.pivot(label = "standards", href = "/portal/students/" + workspace.studentId() + "/standards", current = false)
        @endif
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/portals.css">
        <link rel="stylesheet" href="/css/standards.css">
        <div class="pt-page">
            <h1 class="pt-title" data-pii-blur="true">${workspace.studentDisplayName()}</h1>
            <p class="pt-ids">
                ID <b class="b3c-num" data-pii-blur="true">${workspace.sisId()}</b> · Grade <b class="b3c-num">${workspace.gradeLevel() != null && !workspace.gradeLevel().isBlank() ? workspace.gradeLevel() : "Not on file"}</b> · ${workspace.schoolName()}
            </p>

            <section class="b3c-box b3c-box--flush" aria-labelledby="portal-rc-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="portal-rc-title">Report cards and progress reports</h2>
                    <span class="b3c-box__meta">Released records · Preferred language: ${preferredUpper}</span>
                </div>
                @if (workspace.releasedCards().isEmpty())
                    <p class="b3c-box__empty">No report cards have been released for this school year yet.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Released report cards">
                        <table class="b3c-table-wide sbg-stack">
                            <thead>
                                <tr>
                                    <th scope="col">Document</th>
                                    <th scope="col">Issued</th>
                                    <th scope="col">Highlights</th>
                                    <th scope="col" class="b3c-table-wide__actions">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (PortalReleasedReportCard card : workspace.releasedCards())
                                    <tr>
                                        <td data-label="Document">
                                            <span class="admin-list__name">${card.displayTitle()}</span>
                                            @if (card.isRevised())
                                                <span class="b3c-chip b3c-chip--warn">Revised <span class="b3c-num">v${card.versionNumber()}</span></span>
                                            @endif
                                            @if (card.isProgressReport())
                                                <span class="b3c-chip">Progress report</span>
                                            @endif
                                        </td>
                                        <td data-label="Issued" class="b3c-num">${card.issuedDate() != null ? card.issuedDate().toString() : "—"}</td>
                                        <td data-label="Highlights">
                                            @if (card.isK5())
                                                <span>Standards report card</span>
                                            @else
                                                @if (card.honorRollStatus() != null && !card.honorRollStatus().isBlank())
                                                    <span class="b3c-chip b3c-chip--ok">${card.honorRollStatus()}</span>
                                                @endif
                                                @if (card.termUnweightedGpa() != null)
                                                    <span class="b3c-num">Term GPA ${card.termUnweightedGpa().toPlainString()}</span>
                                                @elseif (card.honorRollStatus() == null || card.honorRollStatus().isBlank())
                                                    <span>Report card</span>
                                                @endif
                                            @endif
                                        </td>
                                        <td data-label="Actions" class="b3c-table-wide__actions">
                                            <div class="std-inline-actions">
                                                @if (workspace.prefersPdf())
                                                    <a class="app-button app-button--standard" href="/portal/students/${workspace.studentId()}/report-cards/${card.snapshotId()}.pdf?lang=${preferredLang}">@template.layout.icon(name = "download")Download PDF (${preferredUpper})</a>
                                                @else
                                                    <a class="app-button app-button--standard" href="/portal/students/${workspace.studentId()}/report-cards/${card.snapshotId()}/print?lang=${preferredLang}">@template.layout.icon(name = "description")Print view (${preferredUpper})</a>
                                                @endif
                                                <a class="app-button app-button--text" href="/portal/students/${workspace.studentId()}/report-cards/${card.snapshotId()}/print?lang=${preferredLang}">View / change language</a>
                                            </div>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            @if (workspace.standardsModuleEnabled() && workspace.k5Student())
                <section class="b3c-box" aria-labelledby="portal-sbg-link-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="portal-sbg-link-title">Standards mastery progress</h2>
                        <span class="b3c-box__meta">Posted K-5 standards mastery and published checks</span>
                    </div>
                    <div class="std-actions-bar">
                        <a class="app-button app-button--standard" href="/portal/students/${workspace.studentId()}/standards">Open standards mastery summary</a>
                    </div>
                </section>
            @endif
        </div>
    `
)
