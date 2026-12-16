@import java.math.BigDecimal
@import java.util.List
@import org.hydrogen.domain.counseling.CounselingAccessService.StudentCounselingAccess
@import org.hydrogen.domain.counseling.CounselingModels.ResolvedCounselor
@import org.hydrogen.domain.counseling.CounselingModels.StudentEdpWorkspace
@import org.hydrogen.domain.enrollment.Student
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param StudentCounselingAccess access
@param ResolvedCounselor assignedCounselor = null
@param String edpHeaderStatus = "not_started"
@param boolean edpHeaderRequired = true
@param StudentEdpWorkspace workspace
@param List<String> pcProblems = List.of()
@param String notice = null
@param String error = null
!{var edp = workspace.edp();}
!{var gradeKeys = new String[] {"08", "09", "10", "11", "12"};}
@template.layout.b3c_shell(
    pageTitle = "Counseling · EDP",
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    extraCss = "/css/students.css,/css/counseling.css",
    stepper = @`<a class="b3c-step" href="/students/${student.id()}/counseling">‹ Student counseling</a>`,
    recordHeader = @`
        @template.layout.student_header(
            displayName = student.displayName(),
            generationCode = student.generationCode(),
            sisId = student.sisId(),
            stateId = student.stateStudentId(),
            gradeLevel = student.gradeLevel(),
            schoolName = student.schoolName(),
            status = student.status(),
            statusLabel = student.statusLabel(),
            preferredName = student.preferredFirstName(),
            compact = true,
            extraMeta = @`
                @if (assignedCounselor != null)
                    Counselor <b data-pii-blur="true">${assignedCounselor.counselorName()}</b>
                @else
                    Counselor <b>Unassigned</b>
                @endif
            `,
            extraFlags = @`
                @if ("reviewed_current_year".equals(edpHeaderStatus))
                    <span class="b3c-chip">EDP current</span>
                @else
                    <span class="b3c-chip b3c-chip--warn">EDP needed</span>
                @endif
            `,
            actions = @`
                <a class="app-button app-button--standard" href="/students/${student.id()}/counseling/edp/pdf" target="_blank">Download EDP (PDF)</a>
                @if (access.canManageEdp())
                    <form class="cns-inline-form" method="post" action="/students/${student.id()}/counseling/edp/review">
                        @template.layout.csrf()
                        <button type="submit" class="app-button app-button--main">Record annual review</button>
                    </form>
                @endif
            `
        )
    `,
    pivots = @`@template.layout.student_pivots(studentId = student.id(), current = "counseling")`,
    main = @`
        <div class="cns-page cns-touch">
            @template.counseling.student_subnav(
                studentId = student.id(),
                current = "edp",
                canViewTier2 = access.canViewTier2(),
                canAccessTier3 = access.canAccessTier3()
            )
            @if (notice != null && !notice.isBlank())
                <div class="cns-banner cns-banner--ok" role="status"><p class="cns-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="cns-banner cns-banner--danger" role="alert"><p class="cns-banner__title">${error}</p></div>
            @endif

            <dl class="b3c-figures" aria-label="EDP credit summary">
                <div>
                    <dt>Earned credits</dt>
                    <dd class="b3c-num">${workspace.earnedAudit().totalEarned()}</dd>
                </div>
                <div>
                    <dt>Projected credits</dt>
                    <dd class="b3c-num">${workspace.projectedAudit().totalEarned()}</dd>
                </div>
                <div class="${workspace.mmcAreasShortProjected() > 0 ? "cns-fig--warn" : "cns-fig--ok"}">
                    <dt>MMC areas short</dt>
                    <dd class="b3c-num">${workspace.mmcAreasShortProjected()}</dd>
                </div>
                <div class="${workspace.seniorYearMathPlanned() ? "cns-fig--ok" : "cns-fig--warn"}">
                    <dt>Senior-year math</dt>
                    <dd>${workspace.seniorYearMathPlanned() ? "Planned" : "Not planned"}</dd>
                </div>
            </dl>

            <%-- Box 1: Michigan 6 Career Pathways & Postsecondary Goal --%>
            <section class="b3c-box" aria-labelledby="edp-pathway-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="edp-pathway-title">Career pathway and goal</h2>
                    <span class="b3c-box__meta">MCL 380.1278b · <span class="b3c-num">${workspace.schoolYearName()}</span></span>
                </div>
                <form method="post" action="/students/${student.id()}/counseling/edp">
                    @template.layout.csrf()
                    <fieldset>
                        <legend>Primary career pathway</legend>
                        <div class="cns-pathways">
                            @for (var pw : workspace.availablePathways())
                                <label class="app-tile app-tile--choice cns-pathway-tile">
                                    <span class="cns-pathway-tile__head">
                                        <input type="radio" name="primaryPathwayCode" value="${pw.code()}"
                                               checked="${pw.code().equals(edp.primaryPathwayCode())}"
                                               disabled="${!access.canManageEdp()}">
                                        <span>${pw.label()}</span>
                                    </span>
                                    <p class="cns-pathway-tile__desc">${pw.description()}</p>
                                </label>
                            @endfor
                        </div>
                    </fieldset>
                    <div class="cns-form-grid">
                        <div class="app-field">
                            <label class="app-field__label" for="edp-secondary">Secondary pathway</label>
                            <select class="app-field__select" id="edp-secondary" name="secondaryPathwayCode" disabled="${!access.canManageEdp()}">
                                <option value="">None selected</option>
                                @for (var pw : workspace.availablePathways())
                                    <option value="${pw.code()}" selected="${pw.code().equals(edp.secondaryPathwayCode())}">${pw.label()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="edp-goal">Postsecondary goal</label>
                            <select class="app-field__select" id="edp-goal" name="postsecondaryGoalCode" disabled="${!access.canManageEdp()}">
                                <option value="">Select goal</option>
                                <option value="four_year_university" selected="${"four_year_university".equals(edp.postsecondaryGoalCode())}">Four-year university</option>
                                <option value="community_college" selected="${"community_college".equals(edp.postsecondaryGoalCode())}">Community college</option>
                                <option value="apprenticeship_trades" selected="${"apprenticeship_trades".equals(edp.postsecondaryGoalCode())}">Apprenticeship / skilled trades</option>
                                <option value="cte_certification" selected="${"cte_certification".equals(edp.postsecondaryGoalCode())}">CTE certification</option>
                                <option value="military" selected="${"military".equals(edp.postsecondaryGoalCode())}">Military</option>
                                <option value="workforce" selected="${"workforce".equals(edp.postsecondaryGoalCode())}">Direct workforce</option>
                                <option value="undecided" selected="${"undecided".equals(edp.postsecondaryGoalCode())}">Exploring</option>
                            </select>
                        </div>
                        <div class="app-field cns-form-grid__full">
                            <label class="app-field__label" for="edp-interests">Career interests (comma-separated)</label>
                            <textarea class="app-field__input app-field__input--multiline" id="edp-interests" name="careerInterests" rows="2" disabled="${!access.canManageEdp()}">${String.join(", ", edp.careerInterests())}</textarea>
                        </div>
                        <div class="app-field cns-form-grid__full">
                            <label class="app-field__label" for="edp-url">Career portfolio link (https://)</label>
                            <input class="app-field__input" id="edp-url" name="externalPortfolioUrl" type="url" value="${edp.externalPortfolioUrl() != null ? edp.externalPortfolioUrl() : ""}" disabled="${!access.canManageEdp()}">
                        </div>
                        <div class="app-field cns-form-grid__full">
                            <label class="app-field__label" for="edp-summary">Counselor planning summary</label>
                            <textarea class="app-field__input app-field__input--multiline" id="edp-summary" name="counselorSummary" rows="2" disabled="${!access.canManageEdp()}">${edp.counselorSummary() != null ? edp.counselorSummary() : ""}</textarea>
                        </div>
                    </div>
                    @if (access.canManageEdp())
                        <div class="cns-actions-row">
                            <button type="submit" class="app-button app-button--main">Save pathway and goal</button>
                        </div>
                    @endif
                </form>
            </section>

            <%-- Box 2: Five-Column Four-Year Course Plan --%>
            <section class="b3c-box" aria-labelledby="edp-plan-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="edp-plan-title">Four-year plan</h2>
                    <span class="b3c-box__meta">Grade 8 high school credit through Grade 12</span>
                </div>
                <div class="cns-years">
                    @for (var g : gradeKeys)
                        !{var gradeCourses = workspace.plannedByGrade().getOrDefault(g, List.of());}
                        !{var gradeCredits = workspace.plannedCreditsByGrade().getOrDefault(g, BigDecimal.ZERO);}
                        !{var gradeHeading = "08".equals(g) ? "Grade 8 HS credit" : "Grade " + g;}
                        <div class="cns-year-col">
                            <div class="cns-year-col__head">
                                <h3 class="cns-year-col__title">${gradeHeading}</h3>
                                <span class="b3c-quiet b3c-num">${gradeCredits} cr</span>
                            </div>
                            @if (gradeCourses.isEmpty())
                                <p class="b3c-box__empty">No planned courses.</p>
                            @else
                                <ul class="cns-course-list">
                                    @for (var c : gradeCourses)
                                        !{String mmcAreaLabel = switch (c.mmcRequirementArea() != null ? c.mmcRequirementArea() : "") {
                                            case "ela" -> "ELA";
                                            case "math" -> "Math";
                                            case "science" -> "Science";
                                            case "social_studies" -> "Social Studies";
                                            case "world_language" -> "World Language";
                                            case "vp_arts" -> "VP Arts";
                                            case "pe_health" -> "PE / Health";
                                            case "elective" -> "Elective";
                                            default -> c.mmcRequirementArea() != null ? c.mmcRequirementArea().replace('_', ' ') : "";
                                        };}
                                        <li class="cns-course-item">
                                            <div>
                                                <strong>${c.courseCode() != null && !c.courseCode().isBlank() ? c.courseCode() + " · " : ""}${c.courseTitle()}</strong>
                                                <span class="cns-subline"><span class="b3c-num">${c.plannedCredits()} cr</span> · ${mmcAreaLabel}</span>
                                            </div>
                                            @if (access.canManageEdp())
                                                <form class="cns-inline-form" method="post" action="/students/${student.id()}/counseling/edp/courses/${c.id()}/remove">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--text">Remove</button>
                                                </form>
                                            @endif
                                        </li>
                                    @endfor
                                </ul>
                            @endif
                            @if (access.canManageEdp())
                                <form class="cns-year-col__add" method="post" action="/students/${student.id()}/counseling/edp/courses">
                                    @template.layout.csrf()
                                    <input type="hidden" name="targetGradeLevel" value="${g}">
                                    @if (!workspace.catalogCourses().isEmpty())
                                        <div class="app-field">
                                            <label class="app-field__label" for="add-c-${g}">Add course to ${gradeHeading}</label>
                                            <select class="app-field__select" id="add-c-${g}" name="courseId" required>
                                                <option value="">Select course</option>
                                                @for (var cat : workspace.catalogCourses())
                                                    <option value="${cat.courseId()}">${cat.courseCode()} · ${cat.title()} (${cat.credits()} cr)</option>
                                                @endfor
                                            </select>
                                        </div>
                                    @else
                                        <div class="app-field">
                                            <label class="app-field__label" for="add-t-${g}">Add course to ${gradeHeading}</label>
                                            <input class="app-field__input" id="add-t-${g}" name="courseTitle" type="text" required placeholder="Course title">
                                        </div>
                                        <div class="app-field">
                                            <label class="app-field__label" for="add-a-${g}">MMC area</label>
                                            <select class="app-field__select" id="add-a-${g}" name="mmcRequirementArea">
                                                <option value="ela">ELA</option>
                                                <option value="math">Math</option>
                                                <option value="science">Science</option>
                                                <option value="social_studies">Social Studies</option>
                                                <option value="world_language">World Language</option>
                                                <option value="vp_arts">VP Arts</option>
                                                <option value="pe_health">PE / Health</option>
                                                <option value="elective">Elective</option>
                                            </select>
                                        </div>
                                    @endif
                                    <button type="submit" class="app-button app-button--standard">Add</button>
                                </form>
                            @endif
                        </div>
                    @endfor
                </div>
            </section>

            <%-- Box 3: Live 8-Area Michigan Merit Curriculum Audit --%>
            <section class="b3c-box b3c-box--flush" aria-labelledby="edp-mmc-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="edp-mmc-title">Michigan Merit Curriculum</h2>
                    <span class="b3c-box__meta">Live earned and projected credit progress</span>
                </div>
                <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Michigan Merit Curriculum table">
                    <table class="b3c-table-wide cns-stack">
                        <caption class="b3c-sr-only">Michigan Merit Curriculum credit progress</caption>
                        <thead>
                            <tr>
                                <th scope="col">Area</th>
                                <th scope="col" class="b3c-table-wide__num">Required</th>
                                <th scope="col" class="b3c-table-wide__num">Earned</th>
                                <th scope="col" class="b3c-table-wide__num">Projected</th>
                                <th scope="col">Status</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var area : workspace.mmcAreas())
                                <tr>
                                    <td data-label="Area">
                                        ${area.label()}
                                        @if (area.hasPersonalCurriculum())
                                            <span class="b3c-chip">PC</span>
                                        @endif
                                    </td>
                                    <td class="b3c-table-wide__num b3c-num" data-label="Required">${area.required()}</td>
                                    <td class="b3c-table-wide__num b3c-num" data-label="Earned">${area.earned()}</td>
                                    <td class="b3c-table-wide__num b3c-num" data-label="Projected">${area.projected()}</td>
                                    <td data-label="Status">
                                        @if (area.hasUnrecoveredFailure())
                                            <span class="b3c-chip b3c-chip--alert">Failed core, needs recovery</span>
                                        @elseif (area.projectedMet())
                                            <span class="b3c-chip b3c-chip--ok">Met</span>
                                        @else
                                            <span class="b3c-chip b3c-chip--warn">Short</span>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            </section>

            <%-- Box 4: Personal Curriculum Overrides (MCL 380.1278b(5)) --%>
            @if (access.canManagePersonalCurriculum() || !workspace.personalCurriculumOverrides().isEmpty())
                <section class="b3c-box" aria-labelledby="edp-pc-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="edp-pc-title">Personal Curriculum</h2>
                        <span class="b3c-box__meta">MCL 380.1278b(5) statutory validation</span>
                    </div>
                    @if (!pcProblems.isEmpty())
                        <div class="sx-problems" role="alert">
                            <ul>
                                @for (var prob : pcProblems)
                                    <li>${prob}</li>
                                @endfor
                            </ul>
                        </div>
                    @endif
                    @if (workspace.personalCurriculumOverrides().isEmpty())
                        <p class="b3c-box__empty">No active Personal Curriculum overrides on file.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Personal Curriculum overrides">
                            <table class="b3c-table-wide cns-stack">
                                <caption class="b3c-sr-only">Personal Curriculum overrides</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Area</th>
                                        <th scope="col" class="b3c-table-wide__num">Required cr</th>
                                        <th scope="col">Basis</th>
                                        <th scope="col">Approved on</th>
                                        <th scope="col">Review due</th>
                                        @if (access.canManagePersonalCurriculum())
                                            <th scope="col">Actions</th>
                                        @endif
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var pc : workspace.personalCurriculumOverrides())
                                        <tr>
                                            <td data-label="Area">${pc.areaLabel()}</td>
                                            <td class="b3c-table-wide__num b3c-num" data-label="Required cr">${pc.requiredCredits()}</td>
                                            <td data-label="Basis">${pc.modificationBasisLabel()}</td>
                                            <td class="b3c-num" data-label="Approved on">${pc.approvedOn() != null ? pc.approvedOn().toString() : "Pending"}</td>
                                            <td class="b3c-num" data-label="Review due">${pc.annualReviewDueOn() != null ? pc.annualReviewDueOn().toString() : "—"}</td>
                                            @if (access.canManagePersonalCurriculum())
                                                <td class="b3c-table-wide__actions" data-label="Actions">
                                                    <form class="cns-inline-form" method="post" action="/students/${student.id()}/counseling/edp/personal-curriculum/${pc.id()}/deactivate">
                                                        @template.layout.csrf()
                                                        <button type="submit" class="app-button app-button--text">Deactivate</button>
                                                    </form>
                                                </td>
                                            @endif
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                    @if (access.canManagePersonalCurriculum())
                        <details class="cns-disclosure" open="${!pcProblems.isEmpty()}">
                            <summary class="app-button app-button--standard">Add override</summary>
                            <div class="cns-disclosure__panel">
                                <form class="cns-form-grid" method="post" action="/students/${student.id()}/counseling/edp/personal-curriculum">
                                    @template.layout.csrf()
                                    <div class="app-field">
                                        <label class="app-field__label" for="pc-area">MMC area</label>
                                        <select class="app-field__select" id="pc-area" name="mmcRequirementArea" required>
                                            <option value="math">Mathematics</option>
                                            <option value="ela">English Language Arts</option>
                                            <option value="science">Science</option>
                                            <option value="social_studies">Social Studies</option>
                                            <option value="world_language">World Languages</option>
                                            <option value="vp_arts">Visual, Performing &amp; Applied Arts</option>
                                            <option value="pe_health">Physical Education &amp; Health</option>
                                            <option value="elective">Electives</option>
                                        </select>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="pc-cr">Modified required credits</label>
                                        <input class="app-field__input b3c-num" id="pc-cr" name="requiredCredits" type="text" inputmode="decimal" required placeholder="3.50">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="pc-basis">Modification basis</label>
                                        <select class="app-field__select" id="pc-basis" name="modificationBasis" required>
                                            <option value="algebra_ii_modification">Algebra II modification</option>
                                            <option value="enrichment_substitution">Enrichment substitution</option>
                                            <option value="world_language_cte_substitution">World Language CTE / VP Arts substitution</option>
                                            <option value="pe_health_cte_substitution">PE / Health CTE substitution</option>
                                            <option value="iep_modification">IEP modification</option>
                                            <option value="transfer_student">Transfer student</option>
                                        </select>
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="pc-req">Parent requested on</label>
                                        <input class="app-field__input b3c-num" id="pc-req" name="parentRequestedOn" type="date">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="pc-app">Approved on</label>
                                        <input class="app-field__input b3c-num" id="pc-app" name="approvedOn" type="date">
                                    </div>
                                    <div class="app-field">
                                        <label class="app-field__label" for="pc-due">Annual review due on</label>
                                        <input class="app-field__input b3c-num" id="pc-due" name="annualReviewDueOn" type="date">
                                    </div>
                                    <div class="app-field cns-form-grid__full">
                                        <label class="app-field__label" for="pc-rat">Statutory rationale</label>
                                        <textarea class="app-field__input app-field__input--multiline" id="pc-rat" name="rationale" rows="3" required></textarea>
                                    </div>
                                    <div class="cns-form-grid__full">
                                        <button type="submit" class="app-button app-button--main">Validate and save override</button>
                                    </div>
                                </form>
                            </div>
                        </details>
                    @endif
                </section>
            @endif

            <%-- Box 5: Annual Review Sign-Off & Portal Acknowledgements --%>
            <section class="b3c-box" aria-labelledby="edp-review-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="edp-review-title">Annual review</h2>
                </div>
                <dl class="cns-dl">
                    <div>
                        <dt>Reviewed on</dt>
                        <dd class="b3c-num">${edp.reviewedOn() != null ? edp.reviewedOn().toString() : "Not yet"}</dd>
                    </div>
                    <div>
                        <dt>Reviewed by</dt>
                        <dd>${edp.reviewedByName() != null ? edp.reviewedByName() : "Not yet"}</dd>
                    </div>
                    <div>
                        <dt>Student acknowledged</dt>
                        <dd class="b3c-num">${edp.studentAcknowledgedAt() != null ? edp.studentAcknowledgedAt().toString().substring(0, 10) : "Not yet"}</dd>
                    </div>
                    <div>
                        <dt>Guardian acknowledged</dt>
                        <dd class="b3c-num">${edp.guardianAcknowledgedAt() != null ? edp.guardianAcknowledgedAt().toString().substring(0, 10) : "Not yet"}</dd>
                    </div>
                </dl>
            </section>
        </div>
    `
)
