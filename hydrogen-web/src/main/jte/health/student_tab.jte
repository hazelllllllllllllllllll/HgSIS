@import java.util.List
@import org.hydrogen.domain.documents.StudentDocumentModels.DocumentSummary
@import org.hydrogen.domain.enrollment.Neighbors
@import org.hydrogen.domain.enrollment.Student
@import org.hydrogen.domain.health.HealthModels.StudentHealthChart
@import org.hydrogen.web.students.StudentFrame
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param StudentHealthChart chart
@param String q = ""
@param String qSuffix = ""
@param Neighbors neighbors = Neighbors.none()
@param String notice = null
@param String error = null
@param List<DocumentSummary> linkedDocuments = List.of()
!{var acc = chart.access();
  String effectiveQSuffix = (qSuffix != null && !qSuffix.isEmpty()) ? qSuffix : StudentFrame.encodeQSuffix(q);
  boolean hasSteps = neighbors != null && neighbors.position() > 0;}
@template.layout.b3c_shell(
    pageTitle = "Student record · Health",
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    extraCss = "/css/students.css,/css/health.css",
    stepper = @`
        @if (hasSteps)
            <span class="b3c-list-meta b3c-num">Student <b>${neighbors.position()}</b> of <b>${neighbors.total()}</b></span>
            @if (neighbors.previousId() != null)
                <a class="b3c-step" href="/students/${neighbors.previousId()}/health${effectiveQSuffix}" rel="prev">‹ Prev</a>
            @else
                <span class="b3c-step" aria-disabled="true">‹ Prev</span>
            @endif
            @if (neighbors.nextId() != null)
                <a class="b3c-step" href="/students/${neighbors.nextId()}/health${effectiveQSuffix}" rel="next">Next ›</a>
            @else
                <span class="b3c-step" aria-disabled="true">Next ›</span>
            @endif
        @else
            <a class="b3c-step" href="/students/${student.id()}/record${effectiveQSuffix}">‹ Student Record</a>
        @endif
    `,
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
            extraFlags = @`
                @for (var chip : StudentFrame.safetyChipsFor(student.id(), effectiveQSuffix))
                    <a class="b3c-chip ${chip.chipClass()}" href="${chip.href()}" data-pii-blur="true">@template.layout.icon(name = chip.icon())${chip.label()}</a>
                @endfor
            `,
            actions = @`
                @if (acc.canViewTier1())
                    <a class="app-button app-button--standard" href="/students/${student.id()}/health/action-plan.pdf" target="_blank">Action Plan PDF</a>
                @endif
                @if (acc.canViewTier2A())
                    <a class="app-button app-button--standard" href="/students/${student.id()}/health/compliance-notice">Compliance Notice</a>
                    <form class="hlth-inline-form" method="post" action="/students/${student.id()}/health/send-notice">
                        @template.layout.csrf()
                        <button type="submit" class="app-button app-button--main">Send Family Notice</button>
                    </form>
                @endif
            `
        )
    `,
    pivots = @`@template.layout.student_pivots(studentId = student.id(), qSuffix = effectiveQSuffix, current = "health")`,
    main = @`
        <div class="hlth-page">
            @if (notice != null && !notice.isBlank())
                <div class="hlth-banner hlth-banner--ok" role="status"><p class="hlth-banner__title">${notice}</p></div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="hlth-banner hlth-banner--danger" role="alert"><p class="hlth-banner__title">${error}</p></div>
            @endif

            <%-- TIER 1: Life-Safety Alerts & Staff Action Cards --%>
            <section class="b3c-box" aria-labelledby="tier1-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="tier1-title">Life-safety health alerts</h2>
                    <span class="b3c-box__meta">Tier 1 · classroom and bus action cards</span>
                </div>
                @if (chart.alerts().isEmpty())
                    <p class="b3c-box__empty">No active life-safety health alerts on file.</p>
                @else
                    <div class="hlth-alert-grid">
                        @for (var alert : chart.alerts())
                            <article class="hlth-alert-tile ${"high".equals(alert.severity()) ? "hlth-alert-tile--high" : ("standard".equals(alert.severity()) ? "hlth-alert-tile--standard" : "")}">
                                <div class="hlth-alert-tile__head">
                                    <h3 class="hlth-alert-tile__label" data-pii-blur="true">${alert.chipLabel()}</h3>
                                    <span class="hlth-alert-tile__tag">${alert.severity() == null || alert.severity().isBlank() ? "" : Character.toUpperCase(alert.severity().charAt(0)) + alert.severity().substring(1).replace('_', ' ')}</span>
                                </div>
                                <p class="hlth-alert-tile__body">${alert.actionSummary()}</p>
                                <p class="hlth-alert-tile__meta">
                                    @if (alert.rescueMedLocation() != null)
                                        <span>Rescue med: ${alert.rescueMedLocation()}</span>
                                    @endif
                                    <span>${alert.appliesToHostSchools() ? "Shared with host campus" : "Home building only"}</span>
                                </p>
                                @if (acc.canManageTier1())
                                    <div class="hlth-alert-tile__foot">
                                        <form method="post" action="/students/${student.id()}/health/alerts/${alert.id()}/deactivate">
                                            @template.layout.csrf()
                                            <button type="submit" class="app-button app-button--standard">Deactivate alert</button>
                                        </form>
                                    </div>
                                @endif
                            </article>
                        @endfor
                    </div>
                @endif

                @if (acc.canManageTier1())
                    <details class="hlth-disclosure">
                        <summary class="app-button app-button--standard">Add life-safety alert</summary>
                        <div class="hlth-disclosure__panel">
                            <form class="hlth-form-grid" method="post" action="/students/${student.id()}/health/alerts">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <label class="app-field__label" for="al-cat">Category</label>
                                    <select class="app-field__select" id="al-cat" name="alertCategory" required>
                                        <option value="severe_allergy">Severe Allergy</option>
                                        <option value="asthma">Asthma</option>
                                        <option value="diabetes">Diabetes</option>
                                        <option value="seizure">Seizure</option>
                                        <option value="cardiac">Cardiac</option>
                                        <option value="bleeding_disorder">Bleeding Disorder</option>
                                        <option value="mobility_safety">Mobility Safety</option>
                                        <option value="other_safety">Other Safety</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="al-sev">Severity</label>
                                    <select class="app-field__select" id="al-sev" name="severity" required>
                                        <option value="life_threatening">Life-threatening</option>
                                        <option value="high">High</option>
                                        <option value="standard">Standard</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="al-chip">Chip label (action-focused)</label>
                                    <input class="app-field__input" id="al-chip" type="text" name="chipLabel" placeholder="Severe Allergy · EpiPen" required maxlength="60">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="al-loc">Rescue medication location</label>
                                    <input class="app-field__input" id="al-loc" type="text" name="rescueMedLocation" placeholder="Clinic cabinet + student backpack" maxlength="200">
                                </div>
                                <div class="app-field hlth-form-grid__full">
                                    <label class="app-field__label" for="al-summary">Staff action summary (never clinical diagnoses)</label>
                                    <textarea class="app-field__input app-field__input--multiline" id="al-summary" name="actionSummary" rows="2" required maxlength="1000"></textarea>
                                </div>
                                <div class="hlth-check-group">
                                    <label class="app-check" for="al-host">
                                        <input class="app-check__input" id="al-host" type="checkbox" name="appliesToHostSchools" value="true" checked>
                                        <span>Share alert with cross-campus host schools</span>
                                    </label>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="al-review">Annual review due</label>
                                    <input class="app-field__input b3c-num" id="al-review" type="date" name="reviewDueOn">
                                </div>
                                <div class="hlth-form-actions">
                                    <button type="submit" class="app-button app-button--main">Save life-safety alert</button>
                                </div>
                            </form>
                        </div>
                    </details>
                @endif
            </section>

            <%-- TIER 2A: MCIR Immunizations, LHD Waivers & Kindergarten Screenings --%>
            @if (acc.canViewTier2A())
                !{var mcir = chart.mcirSummary();}
                <section class="b3c-box" aria-labelledby="tier2a-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="tier2a-title">MCIR immunization compliance &amp; screenings</h2>
                        <span class="b3c-box__meta">Tier 2A · compliance and screenings</span>
                    </div>

                    @if (mcir != null)
                        <dl class="b3c-figures b3c-figures--spaced" aria-label="Student MCIR summary">
                            <div class="${"complete".equals(mcir.effectiveStatus()) ? "hlth-fig--ok" : ("waiver".equals(mcir.effectiveStatus()) ? "" : ("provisional".equals(mcir.effectiveStatus()) ? "hlth-fig--warn" : "hlth-fig--danger"))}">
                                <dt>MCIR status</dt>
                                <dd>${mcir.effectiveStatus() == null || mcir.effectiveStatus().isBlank() ? "" : Character.toUpperCase(mcir.effectiveStatus().charAt(0)) + mcir.effectiveStatus().substring(1).replace('_', ' ')}</dd>
                                <dd class="hlth-fig__sub">Source: ${"mcir_import".equals(mcir.statusSource()) ? "MCIR import" : "Local rules"}</dd>
                            </div>
                            <div>
                                <dt>Cohort</dt>
                                <dd>${mcir.reportableCohort()}</dd>
                                <dd class="hlth-fig__sub">Grade ${mcir.gradeLevel()}</dd>
                            </div>
                            <div>
                                <dt>Recorded doses</dt>
                                <dd class="b3c-num">${chart.doses().size()}</dd>
                                <dd class="hlth-fig__sub"><span class="b3c-num">${chart.waivers().size()}</span> ${chart.waivers().size() == 1 ? "waiver" : "waivers"}</dd>
                            </div>
                            <div class="${mcir.missingVaccines().isEmpty() ? "hlth-fig--ok" : "hlth-fig--warn"}">
                                <dt>Missing vaccines</dt>
                                <dd class="b3c-num">${mcir.missingVaccines().size()}</dd>
                                <dd class="hlth-fig__sub">${mcir.missingVaccines().isEmpty() ? "Up to date" : String.join(", ", mcir.missingVaccines())}</dd>
                            </div>
                        </dl>
                    @endif

                    <h3 class="hlth-subhead hlth-subhead--first">Immunization doses (${chart.doses().size()})</h3>
                    @if (chart.doses().isEmpty())
                        <p class="b3c-quiet">No immunization doses recorded yet.</p>
                    @else
                        <div class="b3c-box__scroll">
                            <table class="b3c-table-wide hlth-stack">
                                <caption class="b3c-sr-only">Immunization doses</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Vaccine group</th>
                                        <th scope="col">CVX</th>
                                        <th scope="col">Date administered</th>
                                        <th scope="col">Source</th>
                                        <th scope="col">Provider</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var d : chart.doses())
                                        <tr>
                                            <td data-label="Vaccine group"><strong>${d.vaccineGroup()}</strong></td>
                                            <td class="b3c-num" data-label="CVX">${d.cvxCode()}</td>
                                            <td class="b3c-num" data-label="Date administered">${d.administeredOn().toString()}</td>
                                            <td data-label="Source">${d.source() == null || d.source().isBlank() ? "" : Character.toUpperCase(d.source().charAt(0)) + d.source().substring(1).replace('_', ' ')}</td>
                                            <td data-label="Provider">${d.providerName() != null ? d.providerName() : "—"}</td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif

                    <details class="hlth-disclosure">
                        <summary class="app-button app-button--standard">Record immunization dose</summary>
                        <div class="hlth-disclosure__panel">
                            <form class="hlth-form-grid" method="post" action="/students/${student.id()}/health/doses">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <label class="app-field__label" for="dose-group">Vaccine group</label>
                                    <select class="app-field__select" id="dose-group" name="vaccineGroup" required>
                                        <option value="DTAP_TDAP">DTaP / Tdap</option>
                                        <option value="POLIO">Polio</option>
                                        <option value="MMR">MMR</option>
                                        <option value="HEPB">Hep B</option>
                                        <option value="VARICELLA">Varicella</option>
                                        <option value="MCV4">MCV4</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="dose-cvx">CVX code</label>
                                    <input class="app-field__input b3c-num" id="dose-cvx" type="text" name="cvxCode" value="20" required maxlength="16">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="dose-date">Date administered</label>
                                    <input class="app-field__input b3c-num" id="dose-date" type="date" name="administeredOn" required>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="dose-provider">Provider</label>
                                    <input class="app-field__input" id="dose-provider" type="text" name="providerName" placeholder="Clinic or pediatrician">
                                </div>
                                <div class="hlth-form-actions">
                                    <button type="submit" class="app-button app-button--main">Save dose</button>
                                </div>
                            </form>
                        </div>
                    </details>

                    <h3 class="hlth-subhead">Waivers (${chart.waivers().size()})</h3>
                    @if (chart.waivers().isEmpty())
                        <p class="b3c-quiet">No immunization waivers recorded.</p>
                    @else
                        <ul class="hlth-flat-list">
                            @for (var w : chart.waivers())
                                <li>
                                    <span>
                                        <strong>${w.waiverType() == null || w.waiverType().isBlank() ? "" : Character.toUpperCase(w.waiverType().charAt(0)) + w.waiverType().substring(1).replace('_', ' ')}</strong> (${String.join(", ", w.exemptedGroups())}) · ${w.cohortMilestone() != null ? w.cohortMilestone().replace('_', ' ') : "kindergarten"} · effective <span class="b3c-num">${w.effectiveOn().toString()}</span>
                                        @if (w.physicianName() != null && !w.physicianName().isBlank())
                                            · ${w.physicianName()}@if (w.physicianLicense() != null && !w.physicianLicense().isBlank()) (<span class="b3c-num">${w.physicianLicense()}</span>)@endif
                                        @endif
                                        @if (w.lhdCertificateNumber() != null && !w.lhdCertificateNumber().isBlank())
                                            · Cert #<span class="b3c-num">${w.lhdCertificateNumber()}</span>
                                        @endif
                                    </span>
                                    <span>
                                        @if ("medical".equals(w.waiverType()) && w.physicianName() != null && !w.physicianName().isBlank())
                                            <span class="b3c-chip b3c-chip--info">Physician certified</span>
                                        @elseif (w.lhdCertified())
                                            <span class="b3c-chip b3c-chip--info">LHD certified (${w.lhdJurisdictionCode()})</span>
                                        @else
                                            <span class="b3c-chip b3c-chip--warn">Uncertified</span>
                                        @endif
                                    </span>
                                </li>
                            @endfor
                        </ul>
                    @endif

                    <details class="hlth-disclosure">
                        <summary class="app-button app-button--standard">Record immunization waiver</summary>
                        <div class="hlth-disclosure__panel">
                            <form class="hlth-form-grid" method="post" action="/students/${student.id()}/health/waivers">
                                @template.layout.csrf()
                                <div class="app-field">
                                    <label class="app-field__label" for="w-type">Waiver type</label>
                                    <select class="app-field__select" id="w-type" name="waiverType" required>
                                        <option value="medical">Medical (Physician-signed)</option>
                                        <option value="nonmedical_religious">Religious (LHD certified · Rule R 325.176)</option>
                                        <option value="nonmedical_philosophical">Other / Philosophical (LHD certified)</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="w-milestone">Cohort milestone</label>
                                    <select class="app-field__select" id="w-milestone" name="cohortMilestone" required>
                                        <option value="kindergarten">Kindergarten entry</option>
                                        <option value="grade_7">7th grade</option>
                                        <option value="new_entrant">New district entrant</option>
                                        <option value="other">Other</option>
                                    </select>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="w-groups">Exempted groups</label>
                                    <input class="app-field__input" id="w-groups" type="text" name="exemptedGroups" value="ALL">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="w-eff">Effective date</label>
                                    <input class="app-field__input b3c-num" id="w-eff" type="date" name="effectiveOn" required>
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="w-phys-name">Physician name (medical waiver)</label>
                                    <input class="app-field__input" id="w-phys-name" type="text" name="physicianName" placeholder="Dr. Elena Martinez, MD" maxlength="200">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="w-phys-lic">Physician license number</label>
                                    <input class="app-field__input b3c-num" id="w-phys-lic" type="text" name="physicianLicense" placeholder="MI-4301012345" maxlength="64">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="w-lhd-code">LHD jurisdiction code</label>
                                    <input class="app-field__input" id="w-lhd-code" type="text" name="lhdJurisdictionCode" placeholder="MI-82 (Wayne)">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="w-lhd-date">LHD certification date</label>
                                    <input class="app-field__input b3c-num" id="w-lhd-date" type="date" name="lhdCertifiedOn">
                                </div>
                                <div class="app-field">
                                    <label class="app-field__label" for="w-lhd-cert-num">LHD waiver certificate number</label>
                                    <input class="app-field__input b3c-num" id="w-lhd-cert-num" type="text" name="lhdCertificateNumber" placeholder="MCIR-W-2026-00142" maxlength="80">
                                </div>
                                <div class="hlth-check-group">
                                    <label class="app-check" for="w-lhd-cert">
                                        <input class="app-check__input" id="w-lhd-cert" type="checkbox" name="lhdCertified" value="true">
                                        <span>Local Health Dept certified</span>
                                    </label>
                                </div>
                                <div class="hlth-form-actions">
                                    <button type="submit" class="app-button app-button--main">Save waiver</button>
                                </div>
                            </form>
                        </div>
                    </details>

                    <h3 class="hlth-subhead">Screenings (${chart.screenings().size()})</h3>
                    @if (chart.screenings().isEmpty())
                        <p class="b3c-quiet">No screenings recorded for this school year.</p>
                    @else
                        <ul class="hlth-flat-list">
                            @for (var sc : chart.screenings())
                                <li>
                                    <span>
                                        <strong>${sc.screeningType() == null || sc.screeningType().isBlank() ? "" : Character.toUpperCase(sc.screeningType().charAt(0)) + sc.screeningType().substring(1).replace('_', ' ')}</strong>
                                        @if (sc.screenedOn() != null) · <span class="b3c-num">${sc.screenedOn().toString()}</span>@endif
                                        @if (sc.kohaTreatmentClass() != null) · KOHA ${sc.kohaTreatmentClass()}@endif
                                    </span>
                                    <span class="b3c-chip ${"pass".equals(sc.result()) ? "b3c-chip--ok" : ("waived".equals(sc.result()) ? "b3c-chip--info" : ("fail".equals(sc.result()) ? "b3c-chip--alert" : "b3c-chip--warn"))}">${sc.result() == null || sc.result().isBlank() ? "" : Character.toUpperCase(sc.result().charAt(0)) + sc.result().substring(1).replace('_', ' ')}</span>
                                </li>
                            @endfor
                        </ul>
                    @endif

                    <h3 class="hlth-subhead">Linked health documents (<span class="b3c-num">${linkedDocuments.size()}</span>)</h3>
                    @if (linkedDocuments.isEmpty())
                        <p class="b3c-quiet">No immunization records or sports physicals uploaded to the cumulative folder yet.</p>
                    @else
                        <ul class="hlth-flat-list">
                            @for (var doc : linkedDocuments)
                                <li>
                                    <span>
                                        <strong data-pii-blur="true">${doc.title()}</strong>
                                        · <span class="b3c-chip b3c-chip--info">${doc.categoryLabel()}</span>
                                        @if (doc.documentDate() != null) · <span class="b3c-num">${doc.documentDate().toString()}</span>@endif
                                        @if (doc.expiresOn() != null) · expires <span class="b3c-num">${doc.expiresOn().toString()}</span>@endif
                                    </span>
                                    <a class="app-button app-button--text" href="/students/${student.id()}/documents?category=${doc.categoryKey()}">View in folder</a>
                                </li>
                            @endfor
                        </ul>
                    @endif
                    <p class="b3c-quiet">
                        <a class="app-button app-button--standard" href="/students/${student.id()}/documents?category=immunization_record">Open health documents in cumulative folder</a>
                    </p>
                </section>
            @endif

            <%-- TIER 3: AES-256-GCM Encrypted Nurse Clinical Notes --%>
            @if (acc.canAccessTier3())
                <section class="b3c-box" aria-labelledby="tier3-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="tier3-title">Nurse clinical notes</h2>
                        <span class="b3c-box__meta">Tier 3 · nurse only</span>
                    </div>
                    <div class="hlth-banner hlth-banner--teal hlth-banner--spaced" role="note">
                        <div>
                            <p class="hlth-banner__title">Confidential nurse clinical notes</p>
                            <p class="hlth-banner__text">AES-256-GCM encrypted at rest · every view is logged · nurse only, never indexed or visible to other roles</p>
                        </div>
                    </div>
                    @if (chart.clinicalNotes().isEmpty())
                        <p class="b3c-box__empty">No encrypted clinical notes recorded for this student.</p>
                    @else
                        <div class="hlth-note-list">
                            @for (var note : chart.clinicalNotes())
                                <article class="hlth-note-card">
                                    <div class="hlth-note-card__head">
                                        <strong data-pii-blur="true">${note.title()}</strong>
                                        <span class="b3c-quiet">${note.noteType() == null || note.noteType().isBlank() ? "" : Character.toUpperCase(note.noteType().charAt(0)) + note.noteType().substring(1).replace('_', ' ')} · <span data-pii-blur="true">${note.authorName()}</span> · <span class="b3c-num">${note.kekVersion()}</span></span>
                                    </div>
                                    <p class="hlth-note-card__body" data-pii-blur="true">${note.bodyPlaintext()}</p>
                                </article>
                            @endfor
                        </div>
                    @endif

                    <form class="hlth-form-grid" method="post" action="/students/${student.id()}/health/clinical-notes">
                        @template.layout.csrf()
                        <div class="app-field">
                            <label class="app-field__label" for="cn-type">Note type</label>
                            <select class="app-field__select" id="cn-type" name="noteType" required>
                                <option value="nurse_assessment">Nurse Assessment</option>
                                <option value="physician_order_note">Physician Order Note</option>
                                <option value="care_conference">Care Conference</option>
                                <option value="sensitive_health">Sensitive Clinic Note</option>
                            </select>
                        </div>
                        <div class="app-field">
                            <label class="app-field__label" for="cn-title">Title</label>
                            <input class="app-field__input" id="cn-title" type="text" name="title" required maxlength="200">
                        </div>
                        <div class="app-field hlth-form-grid__full">
                            <label class="app-field__label" for="cn-body">Encrypted note body (never indexed or visible to AI)</label>
                            <textarea class="app-field__input app-field__input--multiline" id="cn-body" name="body" rows="3" required></textarea>
                        </div>
                        <div class="hlth-form-actions">
                            <button type="submit" class="app-button app-button--main">Encrypt and save clinical note</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
