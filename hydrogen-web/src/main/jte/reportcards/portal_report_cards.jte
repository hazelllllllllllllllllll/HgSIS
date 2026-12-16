@import org.hydrogen.domain.portals.PortalAccessService.ViewerRole
@import org.hydrogen.domain.standards.StandardsPhase2Models.PortalReleasedReportCard
@import org.hydrogen.domain.standards.StandardsPhase2Models.PortalReportCardsWorkspace
@import org.hydrogen.web.portals.PortalChromeModel
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param PortalReportCardsWorkspace workspace
@param PortalChromeModel portalChrome = null
!{boolean isStudent = workspace.viewerRole() == ViewerRole.STUDENT;
  String portalLabel = isStudent ? "Student Portal" : "Family Portal";
  String preferredLang = workspace.viewerPreferredLanguage();
  String preferredUpper = preferredLang.toUpperCase();}
@template.layout.portal_shell(
    pageTitle = portalLabel + " · Report Cards",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = portalLabel,
    studentViewer = isStudent,
    extraCss = "/css/standards.css",
    main = @`
        @template.portals.nav(
            studentId = workspace.studentId(),
            studentDisplayName = workspace.studentDisplayName(),
            gradeLevel = workspace.gradeLevel(),
            schoolName = workspace.schoolName(),
            sisId = workspace.sisId(),
            activeTab = "academics",
            portalChrome = portalChrome
        )

        <nav class="pt-subtabs" aria-label="Academic sections">
            <a class="app-button app-button--standard" href="/portal/students/${workspace.studentId()}/academics">
                @template.layout.icon(name = "grading")Classes &amp; What-If
            </a>
            <a class="app-button app-button--main" href="/portal/students/${workspace.studentId()}/report-cards" aria-current="page">
                @template.layout.icon(name = "description")Report Cards
            </a>
            @if (workspace.standardsModuleEnabled() && workspace.k5Student())
                <a class="app-button app-button--standard" href="/portal/students/${workspace.studentId()}/standards">
                    @template.layout.icon(name = "insights")Standards (K-5)
                </a>
            @endif
        </nav>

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
                        <caption class="b3c-sr-only">Released report cards</caption>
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
    `
)
