@import java.util.List
@import org.hydrogen.domain.standards.StandardsModels.CommentRow
@import org.hydrogen.domain.standards.StandardsModels.DomainTab
@import org.hydrogen.domain.standards.StandardsModels.GridCell
@import org.hydrogen.domain.standards.StandardsModels.GridStandard
@import org.hydrogen.domain.standards.StandardsModels.GridStudent
@import org.hydrogen.domain.standards.StandardsModels.PeriodRow
@import org.hydrogen.domain.standards.StandardsModels.ScaleLevel
@import org.hydrogen.domain.standards.StandardsModels.SectionGrid
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param SectionGrid grid
@param org.hydrogen.domain.classes.ClassWorkspaceModels.ClassHeaderContext classHeader = null
@param String notice = null
@param String error = null
!{long filled = grid.cells().values().stream().filter(c -> c.code() != null && !c.code().isBlank()).count();}
!{long evidenceBadges = grid.cells().values().stream().filter(c -> c.evidenceCount() > 0).count();}
@template.layout.b3c_shell(
    pageTitle = "Standards Gradebook",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Gradebook",
    heading = classHeader != null ? null : "Standards Gradebook",
    recordHeader = @`
        @if (classHeader != null)
            @template.classes.class_header(header = classHeader, activeTab = "standards")
        @endif
    `,
    headerActions = @`
        @if (classHeader == null)
            <a class="app-button app-button--standard" href="/gradebook">Percentage gradebook</a>
        @endif
    `,
    stepper = @`
        @if (classHeader == null)
            <span class="b3c-list-meta">${grid.section().courseCode()} - ${grid.section().courseTitle()} - Section <span class="b3c-num">${grid.section().sectionNumber()}</span></span>
        @endif
    `,
    pivots = @`
        @if (classHeader != null)
            @template.classes.class_pivots(header = classHeader, activeTab = "standards")
        @endif
    `,
    extraCss = "/css/students.css,/css/standards.css,/css/class_workspace.css",
    main = @`
        <div class="std-page">
            @if (notice != null && !notice.isBlank())
                <div class="std-banner std-banner--ok" role="status"><p class="std-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="std-banner std-banner--danger" role="alert"><p class="std-banner__title">${error}</p></div>
            @endif

            @if (grid.period() == null)
                <div class="std-banner std-banner--warn" role="status"><p class="std-banner__title">No grading periods are configured for this section's school year.</p></div>
            @else
                <dl class="b3c-figures" aria-label="Standards gradebook metrics">
                    <div>
                        <dt>Students</dt>
                        <dd class="b3c-num">${grid.students().size()}</dd>
                    </div>
                    <div>
                        <dt>Reporting standards</dt>
                        <dd class="b3c-num">${grid.standards().size()}</dd>
                    </div>
                    <div class="std-fig--ok">
                        <dt>Marks entered</dt>
                        <dd class="b3c-num">${filled}</dd>
                    </div>
                    <div class="${evidenceBadges > 0 ? "std-fig--warn" : ""}">
                        <dt>Cells with evidence</dt>
                        <dd class="b3c-num">${evidenceBadges}</dd>
                    </div>
                </dl>

                <div class="b3c-filter">
                    <form class="std-inline-form" method="get" action="/standards/sections/${grid.section().sectionId()}">
                        <div class="app-field std-filter-field">
                            <label class="app-field__label" for="std-period">Grading period</label>
                            <select class="app-field__select" id="std-period" name="periodId">
                                @for (PeriodRow p : grid.periods())
                                    <option value="${p.id()}" selected="${p.id() == grid.period().id()}">${p.code()} - ${p.name()} (${p.status()})</option>
                                @endfor
                            </select>
                        </div>
                        @if (grid.domain() != null)
                            <input type="hidden" name="domainId" value="${grid.domain().domainId()}">
                        @endif
                        @if (grid.gradeFilter() != null && !grid.gradeFilters().isEmpty())
                            <input type="hidden" name="grade" value="${grid.gradeFilter()}">
                        @endif
                        <button type="submit" class="app-button app-button--standard">Open</button>
                    </form>
                    @if (!grid.gradeFilters().isEmpty())
                        <div class="std-subnav std-subnav--inline" aria-label="Grade filter">
                            @for (String g : grid.gradeFilters())
                                <a class="app-button ${g.equals(grid.gradeFilter()) ? "app-button--main" : "app-button--standard"}"
                                   href="/standards/sections/${grid.section().sectionId()}?periodId=${grid.period().id()}&amp;grade=${g}">Grade ${g}</a>
                            @endfor
                        </div>
                    @endif
                </div>

                @if (!grid.domains().isEmpty())
                    <nav class="std-subnav" aria-label="Domains">
                        @for (DomainTab t : grid.domains())
                            <a class="app-button ${grid.domain() != null && t.domainId() == grid.domain().domainId() ? "app-button--main" : "app-button--standard"}"
                               href="/standards/sections/${grid.section().sectionId()}?periodId=${grid.period().id()}&amp;domainId=${t.domainId()}${grid.gradeFilter() != null && !grid.gradeFilters().isEmpty() ? "&grade=" + grid.gradeFilter() : ""}">${t.name()} (${t.standardCount()})</a>
                        @endfor
                    </nav>
                @endif

                @if (grid.domain() == null)
                    <section class="b3c-box">
                        <div class="b3c-box__head"><h2 class="b3c-box__title">No standards mapped</h2></div>
                        <p class="b3c-box__empty">This course is not mapped to any standards domain yet. Ask a standards administrator to map it in the district standards catalog.</p>
                    </section>
                @else
                    <section class="b3c-box" aria-labelledby="std-grid-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="std-grid-title">${grid.domain().name()} marks - ${grid.period().code()}</h2>
                        </div>
                        <p class="std-grid__hint">Scale:
                            @for (ScaleLevel lv : grid.scale().levels())
                                <strong>${lv.code()}</strong> ${lv.label("en")}&nbsp;&nbsp;
                            @endfor
                            Tick * for a neutral accommodated indicator. Direct entry needs no evidence.
                        </p>
                        <form id="std-marks-form" method="post" action="/standards/sections/${grid.section().sectionId()}/marks">
                            @template.layout.csrf()
                            <input type="hidden" name="periodId" value="${grid.period().id()}">
                            <input type="hidden" name="domainId" value="${grid.domain().domainId()}">
                            @if (grid.gradeFilter() != null && !grid.gradeFilters().isEmpty())
                                <input type="hidden" name="grade" value="${grid.gradeFilter()}">
                            @endif
                            <div class="std-table-wrap">
                                <table class="std-grid std-grid--wide">
                                    <caption class="b3c-sr-only">Standards gradebook matrix</caption>
                                    <thead>
                                        <tr>
                                            <th scope="col" class="std-grid__standard">Reporting standard</th>
                                            @for (GridStudent s : grid.students())
                                                <th scope="col">
                                                    <span data-pii-blur="true">${s.lastName()}, ${s.firstName()}</span>
                                                    <span class="std-grid__hint b3c-num" data-pii-blur="true">${s.sisId()}</span>
                                                </th>
                                            @endfor
                                        </tr>
                                    </thead>
                                    <tbody>
                                        @for (GridStandard st : grid.standards())
                                            <tr>
                                                <th scope="row" class="std-grid__standard">
                                                    ${st.code()} ${st.label()}
                                                    @if (st.stateRefCode() != null)
                                                        <span class="std-grid__hint">${st.stateRefCode()}</span>
                                                    @endif
                                                </th>
                                                @for (GridStudent s : grid.students())
                                                    !{GridCell cell = grid.cell(s.studentId(), st.standardId());}
                                                    <td>
                                                        <div class="std-cell${cell.override() ? " std-cell--override" : ""}">
                                                            <select class="app-field__select" name="m_${s.studentId()}_${st.standardId()}" aria-label="Mark for ${st.code()}" disabled="${!grid.canEdit()}">
                                                                <option value="" selected="${cell.code() == null || cell.code().isBlank()}"></option>
                                                                @for (ScaleLevel lv : grid.scale().levels())
                                                                    <option value="${lv.code()}" selected="${lv.code().equals(cell.code())}">${lv.code()}</option>
                                                                @endfor
                                                            </select>
                                                            <label class="std-cell__acc">
                                                                <input class="app-check__input" type="checkbox" name="a_${s.studentId()}_${st.standardId()}" value="1" checked="${cell.accommodated()}" disabled="${!grid.canEdit()}"> *
                                                            </label>
                                                            @if (cell.suggested() != null)
                                                                <span class="std-cell__chip">Ev: ${cell.suggested()} (${cell.evidenceCount()})</span>
                                                            @endif
                                                        </div>
                                                    </td>
                                                @endfor
                                            </tr>
                                        @endfor
                                    </tbody>
                                </table>
                            </div>
                        </form>
                        @if (grid.canEdit())
                            <div class="std-actions-bar">
                                <button type="submit" form="std-marks-form" class="app-button app-button--main">Save marks</button>
                                <form class="std-inline-form" method="post" action="/standards/sections/${grid.section().sectionId()}/fill-suggested">
                                    @template.layout.csrf()
                                    <input type="hidden" name="periodId" value="${grid.period().id()}">
                                    <input type="hidden" name="domainId" value="${grid.domain().domainId()}">
                                    @if (grid.gradeFilter() != null && !grid.gradeFilters().isEmpty())
                                        <input type="hidden" name="grade" value="${grid.gradeFilter()}">
                                    @endif
                                    <button type="submit" class="app-button app-button--standard">Fill empty from suggested</button>
                                </form>
                                <form class="std-inline-form" method="post" action="/standards/sections/${grid.section().sectionId()}/post">
                                    @template.layout.csrf()
                                    <input type="hidden" name="periodId" value="${grid.period().id()}">
                                    <input type="hidden" name="domainId" value="${grid.domain().domainId()}">
                                    @if (grid.gradeFilter() != null && !grid.gradeFilters().isEmpty())
                                        <input type="hidden" name="grade" value="${grid.gradeFilter()}">
                                    @endif
                                    <button type="submit" class="app-button app-button--main">Post marks for ${grid.period().code()}</button>
                                </form>
                            </div>
                        @else
                            <p class="std-grid__hint">View only: this grading period is locked or your role doesn't include edit access.</p>
                        @endif
                    </section>

                    @if (grid.canEdit())
                        <section class="b3c-box" aria-labelledby="std-evidence-title">
                            <div class="b3c-box__head"><h2 class="b3c-box__title" id="std-evidence-title">Evidence log (optional)</h2></div>
                            @if (grid.evidence().isEmpty())
                                <p class="b3c-box__empty">No evidence logged for this period. Marks above are direct entries.</p>
                            @else
                                <div class="std-table-wrap std-table-wrap--flush">
                                    <table class="b3c-table-wide">
                                        <caption class="b3c-sr-only">Standards evidence log</caption>
                                        <thead>
                                            <tr>
                                                <th scope="col">Date</th>
                                                <th scope="col">Title</th>
                                                <th scope="col" class="b3c-table-wide__num">Standards</th>
                                                <th scope="col" class="b3c-table-wide__num">Scores</th>
                                            </tr>
                                        </thead>
                                        <tbody>
                                            @for (var ev : grid.evidence())
                                                <tr>
                                                    <td class="b3c-num">${ev.date().toString()}</td>
                                                    <td>${ev.title()}</td>
                                                    <td class="b3c-table-wide__num b3c-num">${ev.standardCount()}</td>
                                                    <td class="b3c-table-wide__num b3c-num">${ev.scoreCount()}</td>
                                                </tr>
                                            @endfor
                                        </tbody>
                                    </table>
                                </div>
                            @endif
                            <details class="std-disclosure">
                                <summary class="app-button app-button--standard">Add evidence</summary>
                                <div class="std-disclosure__panel">
                                    <form class="std-form-grid" method="post" action="/standards/sections/${grid.section().sectionId()}/evidence">
                                        @template.layout.csrf()
                                        <input type="hidden" name="periodId" value="${grid.period().id()}">
                                        <input type="hidden" name="domainId" value="${grid.domain().domainId()}">
                                        @if (grid.gradeFilter() != null && !grid.gradeFilters().isEmpty())
                                            <input type="hidden" name="grade" value="${grid.gradeFilter()}">
                                        @endif
                                        <div class="app-field">
                                            <label class="app-field__label" for="ev-title">Title</label>
                                            <input class="app-field__input" id="ev-title" type="text" name="title" maxlength="200" required>
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="ev-date">Date</label>
                                            <input class="app-field__input b3c-num" id="ev-date" type="date" name="evidenceDate" value="${java.time.LocalDate.now().toString()}" required>
                                        </div>
                                        <div class="app-field std-form-grid__full">
                                            <label class="app-field__label" for="ev-notes">Notes</label>
                                            <input class="app-field__input" id="ev-notes" type="text" name="notes" maxlength="1000">
                                        </div>
                                        <div class="std-form-grid__full">
                                            <strong>Tag standards</strong>
                                            <div class="std-check-group">
                                                @for (GridStandard st : grid.standards())
                                                    <label class="app-check">
                                                        <input class="app-check__input" type="checkbox" name="standardId" value="${st.standardId()}" checked>
                                                        <span>${st.code()}</span>
                                                    </label>
                                                @endfor
                                            </div>
                                        </div>
                                        <div class="std-form-grid__full std-check-group">
                                            <label class="app-check" for="ev-pub">
                                                <input class="app-check__input" id="ev-pub" type="checkbox" name="published" value="1">
                                                <span>Share with the family portal</span>
                                            </label>
                                        </div>
                                        <div class="std-form-grid__full std-table-wrap std-table-wrap--flush">
                                            <table class="std-grid">
                                                <caption class="b3c-sr-only">Quick standards scores</caption>
                                                <thead>
                                                    <tr>
                                                        <th scope="col">Quick scores</th>
                                                        @for (GridStandard st : grid.standards())
                                                            <th scope="col">${st.code()}</th>
                                                        @endfor
                                                    </tr>
                                                </thead>
                                                <tbody>
                                                    @for (GridStudent s : grid.students())
                                                        <tr>
                                                            <th scope="row"><span data-pii-blur="true">${s.lastName()}, ${s.firstName()}</span></th>
                                                            @for (GridStandard st : grid.standards())
                                                                <td>
                                                                    <select class="app-field__select" name="sc_${s.studentId()}_${st.standardId()}" aria-label="Evidence score">
                                                                        <option value=""></option>
                                                                        @for (ScaleLevel lv : grid.scale().levels())
                                                                            <option value="${lv.code()}">${lv.code()}</option>
                                                                        @endfor
                                                                    </select>
                                                                </td>
                                                            @endfor
                                                        </tr>
                                                    @endfor
                                                </tbody>
                                            </table>
                                        </div>
                                        <div class="std-form-actions">
                                            <button type="submit" class="app-button app-button--main">Log evidence</button>
                                        </div>
                                    </form>
                                </div>
                            </details>
                        </section>

                        <section class="b3c-box" aria-labelledby="std-comments-title">
                            <div class="b3c-box__head"><h2 class="b3c-box__title" id="std-comments-title">Comments</h2></div>
                            @for (GridStudent s : grid.students())
                                !{CommentRow dc = grid.comment(s.studentId(), grid.domain().domainId());}
                                !{CommentRow gc = grid.comment(s.studentId(), null);}
                                <details class="std-comment-details">
                                    <summary><span data-pii-blur="true">${s.lastName()}, ${s.firstName()}</span></summary>
                                    <form class="std-comment-row" method="post" action="/standards/sections/${grid.section().sectionId()}/comments">
                                        @template.layout.csrf()
                                        <input type="hidden" name="periodId" value="${grid.period().id()}">
                                        <input type="hidden" name="studentId" value="${s.studentId()}">
                                        <input type="hidden" name="commentDomainId" value="${grid.domain().domainId()}">
                                        <input type="hidden" name="domainId" value="${grid.domain().domainId()}">
                                        @if (grid.gradeFilter() != null && !grid.gradeFilters().isEmpty())
                                            <input type="hidden" name="grade" value="${grid.gradeFilter()}">
                                        @endif
                                        <div class="app-field">
                                            <label class="app-field__label" for="dc-${s.studentId()}">${grid.domain().name()} comment</label>
                                            <textarea class="app-field__input app-field__input--multiline" id="dc-${s.studentId()}" name="freeText" maxlength="2000">${dc == null || dc.freeTextEn() == null ? "" : dc.freeTextEn()}</textarea>
                                        </div>
                                        @if (!grid.snippets().isEmpty())
                                            <div class="std-check-group">
                                                @for (var sn : grid.snippets())
                                                    <label class="app-check">
                                                        <input class="app-check__input" type="checkbox" name="snippetId" value="${sn.id()}" checked="${dc != null && dc.snippetIds().contains(sn.id())}">
                                                        <span>${sn.label()}</span>
                                                    </label>
                                                @endfor
                                            </div>
                                        @endif
                                        <div>
                                            <button type="submit" class="app-button app-button--main">Save comment</button>
                                        </div>
                                    </form>
                                    @if (grid.canEditGeneralComment())
                                        <form class="std-comment-row" method="post" action="/standards/sections/${grid.section().sectionId()}/comments">
                                            @template.layout.csrf()
                                            <input type="hidden" name="periodId" value="${grid.period().id()}">
                                            <input type="hidden" name="studentId" value="${s.studentId()}">
                                            <input type="hidden" name="domainId" value="${grid.domain().domainId()}">
                                            @if (grid.gradeFilter() != null && !grid.gradeFilters().isEmpty())
                                                <input type="hidden" name="grade" value="${grid.gradeFilter()}">
                                            @endif
                                            <div class="app-field">
                                                <label class="app-field__label" for="gc-${s.studentId()}">General homeroom comment</label>
                                                <textarea class="app-field__input app-field__input--multiline" id="gc-${s.studentId()}" name="freeText" maxlength="2000">${gc == null || gc.freeTextEn() == null ? "" : gc.freeTextEn()}</textarea>
                                            </div>
                                            <div>
                                                <button type="submit" class="app-button app-button--main">Save general comment</button>
                                            </div>
                                        </form>
                                    @endif
                                </details>
                            @endfor
                        </section>
                    @endif
                @endif
            @endif
        </div>
    `
)
