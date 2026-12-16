@import org.hydrogen.domain.portals.PortalAccessService.ViewerRole
@import org.hydrogen.domain.standards.StandardsPhase2Models.PortalDomainMasteryBar
@import org.hydrogen.domain.standards.StandardsPhase2Models.PortalDomainProgressSection
@import org.hydrogen.domain.standards.StandardsPhase2Models.PortalPublishedEvidenceRow
@import org.hydrogen.domain.standards.StandardsPhase2Models.PortalStandardProgressRow
@import org.hydrogen.domain.standards.StandardsPhase2Models.PortalStandardsProgressView
@import org.hydrogen.web.portals.PortalChromeModel
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param PortalStandardsProgressView progress
@param PortalChromeModel portalChrome = null
!{boolean isStudent = progress.viewerRole() == ViewerRole.STUDENT;
  String portalLabel = isStudent ? "Student Portal" : "Family Portal";}
@template.layout.portal_shell(
    pageTitle = portalLabel + " · Standards progress",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = portalLabel,
    studentViewer = isStudent,
    extraCss = "/css/standards.css",
    main = @`
        <div class="pt-page${progress.rtl() ? " sbg-rtl" : ""}">
            @template.portals.nav(
                studentId = progress.studentId(),
                studentDisplayName = progress.studentDisplayName(),
                gradeLevel = progress.gradeLevel(),
                schoolName = progress.schoolName(),
                sisId = progress.sisId(),
                activeTab = "academics",
                portalChrome = portalChrome
            )

            <nav class="pt-subtabs" aria-label="Academic sections">
                <a class="app-button app-button--standard" href="/portal/students/${progress.studentId()}/academics">
                    @template.layout.icon(name = "grading")Classes &amp; What-If
                </a>
                <a class="app-button app-button--standard" href="/portal/students/${progress.studentId()}/report-cards">
                    @template.layout.icon(name = "description")Report Cards
                </a>
                <a class="app-button app-button--main" href="/portal/students/${progress.studentId()}/standards" aria-current="page">
                    @template.layout.icon(name = "insights")Standards (K-5)
                </a>
            </nav>

            <nav class="std-subnav" aria-label="Standards language">
                <a class="app-button ${"en".equals(progress.languageCode()) ? "app-button--main" : "app-button--standard"}" href="/portal/students/${progress.studentId()}/standards?lang=en" aria-current="${"en".equals(progress.languageCode()) ? "page" : null}">English</a>
                <a class="app-button ${"es".equals(progress.languageCode()) ? "app-button--main" : "app-button--standard"}" href="/portal/students/${progress.studentId()}/standards?lang=es" aria-current="${"es".equals(progress.languageCode()) ? "page" : null}">Espa&#241;ol</a>
                <a class="app-button ${"ar".equals(progress.languageCode()) ? "app-button--main" : "app-button--standard"}" href="/portal/students/${progress.studentId()}/standards?lang=ar" aria-current="${"ar".equals(progress.languageCode()) ? "page" : null}">&#1575;&#1604;&#1593;&#1585;&#1576;&#1610;&#1577;</a>
                <a class="app-button ${"bn".equals(progress.languageCode()) ? "app-button--main" : "app-button--standard"}" href="/portal/students/${progress.studentId()}/standards?lang=bn" aria-current="${"bn".equals(progress.languageCode()) ? "page" : null}">&#2476;&#2494;&#2434;&#2482;&#2494;</a>
            </nav>

            <section class="b3c-box" aria-labelledby="portal-sbg-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="portal-sbg-title">Standards progress summary</h2>
                    <span class="b3c-box__meta">${progress.schoolYearName()} · Posted mastery marks</span>
                </div>

                @if (!progress.k5Student())
                    <p class="b3c-box__empty">Standards mastery summaries apply to K-5 grade levels. View course grades on Academics or released report cards.</p>
                @elseif (progress.domains().isEmpty())
                    <p class="b3c-box__empty">No posted standards marks are available for this school year yet.</p>
                @else
                    <ul class="sbg-domain-grid" aria-label="Mastery breakdown by domain">
                        @for (PortalDomainProgressSection sec : progress.domains())
                            !{PortalDomainMasteryBar bar = sec.bar();}
                            <li class="sbg-domain-card">
                                <p class="sbg-domain-card__title">${bar.domainName()}</p>
                                <p class="sbg-domain-card__meta">
                                    @if (!bar.teacherName().isBlank())${bar.teacherName()} · @endif
                                    <span class="b3c-num">${bar.totalStandards()}</span> standard(s)
                                </p>
                                <svg class="sbg-bar-svg" viewBox="0 0 200 10" role="img" aria-label="${bar.ariaLabel()}">
                                    @if (bar.exceedsWidth() > 0)
                                        <rect class="sbg-seg--4" x="${bar.exceedsX()}" y="0" width="${bar.exceedsWidth()}" height="10"/>
                                    @endif
                                    @if (bar.meetsWidth() > 0)
                                        <rect class="sbg-seg--3" x="${bar.meetsX()}" y="0" width="${bar.meetsWidth()}" height="10"/>
                                    @endif
                                    @if (bar.progressingWidth() > 0)
                                        <rect class="sbg-seg--2" x="${bar.progressingX()}" y="0" width="${bar.progressingWidth()}" height="10"/>
                                    @endif
                                    @if (bar.concernWidth() > 0)
                                        <rect class="sbg-seg--1" x="${bar.concernX()}" y="0" width="${bar.concernWidth()}" height="10"/>
                                    @endif
                                    @if (bar.notAssessedWidth() > 0)
                                        <rect class="sbg-seg--na" x="${bar.notAssessedX()}" y="0" width="${bar.notAssessedWidth()}" height="10"/>
                                    @endif
                                </svg>
                                <p class="sbg-domain-counts b3c-num">${bar.countsLine()}</p>
                            </li>
                        @endfor
                    </ul>

                    @for (PortalDomainProgressSection sec : progress.domains())
                        !{PortalDomainMasteryBar bar = sec.bar();}
                        <details class="sbg-domain-details" open>
                            <summary>
                                ${bar.domainName()}
                                @if (!bar.teacherName().isBlank()) · ${bar.teacherName()}@endif
                                (<span class="b3c-num">${sec.standards().size()}</span>)
                            </summary>
                            <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="${bar.domainName()} standards table">
                                <table class="b3c-table-wide sbg-stack">
                                    <caption class="b3c-sr-only">${bar.domainName()} reporting standards</caption>
                                    <thead>
                                        <tr>
                                            <th scope="col">Reporting standard</th>
                                            @for (String pCode : progress.periodColumns())
                                                <th scope="col" class="b3c-table-wide__num">${pCode}</th>
                                            @endfor
                                            <th scope="col" class="b3c-table-wide__num">Published checks</th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        @for (PortalStandardProgressRow stRow : sec.standards())
                                            <tr>
                                                <td data-label="Reporting standard">${stRow.standardLabel()}</td>
                                                @for (String pCode : progress.periodColumns())
                                                    !{String mark = stRow.markFor(pCode);
                                                      boolean acc = stRow.accommodatedFor(pCode);}
                                                    <td data-label="${pCode}" class="b3c-table-wide__num b3c-num">
                                                        @if (mark != null && !mark.isBlank())
                                                            <span class="${stRow.chipClassFor(mark)}">${mark}${acc ? "*" : ""}</span>
                                                        @else
                                                            <span>—</span>
                                                        @endif
                                                    </td>
                                                @endfor
                                                <td data-label="Published checks" class="b3c-table-wide__num b3c-num">${stRow.publishedEvidenceCount() > 0 ? Integer.toString(stRow.publishedEvidenceCount()) : "—"}</td>
                                            </tr>
                                        @endfor
                                    </tbody>
                                </table>
                            </div>
                            @if (!sec.domainComment().isBlank())
                                <p class="sbg-domain-comment">${sec.domainComment()}</p>
                            @endif
                        </details>
                    @endfor

                    @if (!progress.generalComment().isBlank())
                        <div class="sbg-domain-comment">
                            <strong>Teacher comments:</strong> ${progress.generalComment()}
                        </div>
                    @endif

                    @if (!progress.scaleLegend().isEmpty())
                        <dl class="sbg-legend" aria-label="Proficiency scale legend">
                            @for (String item : progress.scaleLegend())
                                !{int eq = item.indexOf(" = ");}
                                <div>
                                    @if (eq > 0)
                                        <dt>${item.substring(0, eq)}</dt>
                                        <dd>${item.substring(eq + 3)}</dd>
                                    @else
                                        <dd>${item}</dd>
                                    @endif
                                </div>
                            @endfor
                        </dl>
                    @endif
                    @if (progress.hasAccommodated() && !progress.accommodatedKey().isBlank())
                        <p class="std-grid__hint">${progress.accommodatedKey()}</p>
                    @endif
                @endif
            </section>

            @if (!progress.publishedEvidence().isEmpty())
                <section class="b3c-box b3c-box--flush" aria-labelledby="portal-checks-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="portal-checks-title">Published formative checks</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${progress.publishedEvidence().size()}</span> published check(s)</span>
                    </div>
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Published formative checks">
                        <table class="b3c-table-wide sbg-stack">
                            <caption class="b3c-sr-only">Published formative checks</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Date</th>
                                    <th scope="col">Assessment</th>
                                    <th scope="col">Standard</th>
                                    <th scope="col">Level</th>
                                    <th scope="col">Teacher note</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (PortalPublishedEvidenceRow ev : progress.publishedEvidence())
                                    <tr>
                                        <td data-label="Date" class="b3c-num">${ev.evidenceDate() != null ? ev.evidenceDate().toString() : "—"}</td>
                                        <td data-label="Assessment">${ev.title()}</td>
                                        <td data-label="Standard">${ev.domainName()} · ${ev.standardLabel()}</td>
                                        <td data-label="Level" class="b3c-num"><span class="b3c-chip">${ev.proficiencyCode()}</span></td>
                                        <td data-label="Teacher note">${ev.teacherNote() != null && !ev.teacherNote().isBlank() ? ev.teacherNote() : "—"}</td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                </section>
            @endif
        </div>
    `
)
