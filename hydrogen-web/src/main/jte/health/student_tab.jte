@import org.hydrogen.domain.enrollment.Student
@import org.hydrogen.domain.health.HealthModels.StudentHealthChart
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param StudentHealthChart chart
@param String notice = null
@param String error = null
!{var acc = chart.access();}
@template.layout.b3c_shell(
    pageTitle = "Student record · Health",
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    stepper = @`<a class="b3c-step" href="/students/${student.id()}/record">‹ Student Record</a>`,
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
            actions = @`
                @if (acc.canViewTier1())
                    <a class="app-button app-button--outlined" href="/students/${student.id()}/health/action-plan.pdf" target="_blank">Action Plan PDF</a>
                @endif
                @if (acc.canViewTier2A())
                    <a class="app-button app-button--outlined" href="/students/${student.id()}/health/compliance-notice">Compliance Notice</a>
                    <form class="hlth-inline-form" method="post" action="/students/${student.id()}/health/send-notice">
                        @template.layout.csrf()
                        <button type="submit" class="app-button app-button--main">Send Family Notice</button>
                    </form>
                @endif
            `
        )
    `,
    pivots = @`@template.layout.student_pivots(studentId = student.id(), current = "health")`,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/health.css">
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
                    <span class="hlth-tier-tag">Tier 1 · Classroom &amp; Bus Action Cards</span>
                </div>
                @if (chart.alerts().isEmpty())
                    <p class="b3c-box__empty">No active life-safety health alerts on file.</p>
                @else
                    <div class="hlth-alert-grid">
                        @for (var alert : chart.alerts())
                            <article class="hlth-alert-tile ${"high".equals(alert.severity()) ? "hlth-alert-tile--high" : ("standard".equals(alert.severity()) ? "hlth-alert-tile--standard" : "")}">
                                <div class="hlth-alert-tile__head">
                                    <h3 class="hlth-alert-tile__label">${alert.chipLabel()}</h3>
                                    <span class="hlth-alert-tile__tag">${alert.severity()}</span>
                                </div>
                                <p class="hlth-alert-tile__body">${alert.actionSummary()}</p>
                                <p class="hlth-alert-tile__meta">
                                    @if (alert.rescueMedLocation() != null)
                                        <span>Rescue med: ${alert.rescueMedLocation()}</span>
                                    @endif
                                    <span>${alert.appliesToHostSchools() ? "Shared with host campus" : "Home building only"}</span>
                                </p>
                                @if (acc.canManageTier1())
                                    <form method="post" action="/students/${student.id()}/health/alerts/${alert.id()}/deactivate">
                                        @template.layout.csrf()
                                        <button type="submit" class="app-button">Deactivate alert</button>
                                    </form>
                                @endif
                            </article>
                        @endfor
                    </div>
                @endif

                @if (acc.canManageTier1())
                    <details style="margin-top: 14px;">
                        <summary class="app-button app-button--outlined">Add life-safety alert</summary>
                        <form class="hlth-form-grid" style="margin-top: 12px;" method="post" action="/students/${student.id()}/health/alerts">
                            @template.layout.csrf()
                            <div>
                                <label for="al-cat">Category</label>
                                <select id="al-cat" name="alertCategory" required>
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
                            <div>
                                <label for="al-sev">Severity</label>
                                <select id="al-sev" name="severity" required>
                                    <option value="life_threatening">Life-threatening</option>
                                    <option value="high">High</option>
                                    <option value="standard">Standard</option>
                                </select>
                            </div>
                            <div>
                                <label for="al-chip">Chip label (action-focused)</label>
                                <input id="al-chip" type="text" name="chipLabel" placeholder="Severe Allergy · EpiPen" required maxlength="60">
                            </div>
                            <div>
                                <label for="al-loc">Rescue medication location</label>
                                <input id="al-loc" type="text" name="rescueMedLocation" placeholder="Clinic cabinet + student backpack" maxlength="200">
                            </div>
                            <div class="hlth-form-grid__full">
                                <label for="al-summary">Staff action summary (never clinical diagnoses)</label>
                                <textarea id="al-summary" name="actionSummary" rows="2" required maxlength="1000"></textarea>
                            </div>
                            <div>
                                <label><input type="checkbox" name="appliesToHostSchools" value="true" checked> Share alert with cross-campus host schools</label>
                            </div>
                            <div>
                                <label for="al-review">Annual review due</label>
                                <input id="al-review" type="date" name="reviewDueOn">
                            </div>
                            <div class="hlth-form-grid__full">
                                <button type="submit" class="app-button app-button--main">Save life-safety alert</button>
                            </div>
                        </form>
                    </details>
                @endif
            </section>

            <%-- TIER 2A: MCIR Immunizations, LHD Waivers & Kindergarten Screenings --%>
            @if (acc.canViewTier2A())
                !{var mcir = chart.mcirSummary();}
                <section class="b3c-box" aria-labelledby="tier2a-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="tier2a-title">MCIR immunization compliance &amp; screenings</h2>
                        <span class="hlth-tier-tag">Tier 2A · Compliance &amp; Screenings</span>
                    </div>

                    @if (mcir != null)
                        <dl class="hlth-kpi-grid" style="margin-bottom: 14px;">
                            <div class="hlth-kpi ${"complete".equals(mcir.effectiveStatus()) ? "hlth-kpi--ok" : ("waiver".equals(mcir.effectiveStatus()) ? "hlth-kpi--teal" : ("provisional".equals(mcir.effectiveStatus()) ? "hlth-kpi--warn" : "hlth-kpi--danger"))}">
                                <dt>MCIR Status</dt>
                                <dd>${mcir.effectiveStatus()}</dd>
                                <p class="hlth-kpi__sub">Source: ${"mcir_import".equals(mcir.statusSource()) ? "MCIR import" : "Local rules"}</p>
                            </div>
                            <div class="hlth-kpi">
                                <dt>Cohort</dt>
                                <dd>${mcir.reportableCohort()}</dd>
                                <p class="hlth-kpi__sub">Grade ${mcir.gradeLevel()}</p>
                            </div>
                            <div class="hlth-kpi hlth-kpi--teal">
                                <dt>Recorded Doses</dt>
                                <dd class="b3c-num">${chart.doses().size()}</dd>
                                <p class="hlth-kpi__sub">${chart.waivers().size()} waiver(s)</p>
                            </div>
                            <div class="hlth-kpi ${mcir.missingVaccines().isEmpty() ? "hlth-kpi--ok" : "hlth-kpi--warn"}">
                                <dt>Missing Vaccines</dt>
                                <dd class="b3c-num">${mcir.missingVaccines().size()}</dd>
                                <p class="hlth-kpi__sub">${mcir.missingVaccines().isEmpty() ? "Up to date" : String.join(", ", mcir.missingVaccines())}</p>
                            </div>
                        </dl>
                    @endif

                    <h3>Immunization doses (${chart.doses().size()})</h3>
                    @if (chart.doses().isEmpty())
                        <p class="b3c-quiet">No immunization doses recorded yet.</p>
                    @else
                        <div class="b3c-box__scroll">
                            <table class="b3c-table-wide">
                                <thead>
                                    <tr>
                                        <th scope="col">Vaccine Group</th>
                                        <th scope="col">CVX</th>
                                        <th scope="col">Date Administered</th>
                                        <th scope="col">Source</th>
                                        <th scope="col">Provider</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var d : chart.doses())
                                        <tr>
                                            <td><strong>${d.vaccineGroup()}</strong></td>
                                            <td class="b3c-num">${d.cvxCode()}</td>
                                            <td class="b3c-num">${d.administeredOn().toString()}</td>
                                            <td>${d.source()}</td>
                                            <td>${d.providerName() != null ? d.providerName() : "—"}</td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif

                    <details style="margin-top: 10px;">
                        <summary class="app-button app-button--outlined">Record immunization dose</summary>
                        <form class="hlth-form-grid" style="margin-top: 10px;" method="post" action="/students/${student.id()}/health/doses">
                            @template.layout.csrf()
                            <div>
                                <label for="dose-group">Vaccine group</label>
                                <select id="dose-group" name="vaccineGroup" required>
                                    <option value="DTAP_TDAP">DTaP / Tdap</option>
                                    <option value="POLIO">Polio</option>
                                    <option value="MMR">MMR</option>
                                    <option value="HEPB">Hep B</option>
                                    <option value="VARICELLA">Varicella</option>
                                    <option value="MCV4">MCV4</option>
                                </select>
                            </div>
                            <div>
                                <label for="dose-cvx">CVX code</label>
                                <input id="dose-cvx" type="text" name="cvxCode" value="20" required maxlength="16">
                            </div>
                            <div>
                                <label for="dose-date">Date administered</label>
                                <input id="dose-date" type="date" name="administeredOn" required>
                            </div>
                            <div>
                                <label for="dose-provider">Provider</label>
                                <input id="dose-provider" type="text" name="providerName" placeholder="Clinic or pediatrician">
                            </div>
                            <div class="hlth-form-grid__full">
                                <button type="submit" class="app-button app-button--main">Save dose</button>
                            </div>
                        </form>
                    </details>

                    <h3 style="margin-top: 18px;">Waivers (${chart.waivers().size()})</h3>
                    @if (chart.waivers().isEmpty())
                        <p class="b3c-quiet">No immunization waivers recorded.</p>
                    @else
                        <ul>
                            @for (var w : chart.waivers())
                                <li>
                                    <strong>${w.waiverType()}</strong> (${String.join(", ", w.exemptedGroups())}) —
                                    effective ${w.effectiveOn().toString()}
                                    @if (w.lhdCertified())
                                        · <span class="b3c-chip hlth-chip--waiver">LHD certified (${w.lhdJurisdictionCode()})</span>
                                    @else
                                        · <span class="b3c-chip b3c-chip--warn">Uncertified</span>
                                    @endif
                                </li>
                            @endfor
                        </ul>
                    @endif

                    <details style="margin-top: 10px;">
                        <summary class="app-button app-button--outlined">Record immunization waiver</summary>
                        <form class="hlth-form-grid" style="margin-top: 10px;" method="post" action="/students/${student.id()}/health/waivers">
                            @template.layout.csrf()
                            <div>
                                <label for="w-type">Waiver type</label>
                                <select id="w-type" name="waiverType" required>
                                    <option value="medical">Medical (Physician-signed)</option>
                                    <option value="nonmedical_religious">Religious (LHD certified · Rule R 325.176)</option>
                                    <option value="nonmedical_philosophical">Other / Philosophical (LHD certified)</option>
                                </select>
                            </div>
                            <div>
                                <label for="w-groups">Exempted groups</label>
                                <input id="w-groups" type="text" name="exemptedGroups" value="ALL">
                            </div>
                            <div>
                                <label for="w-eff">Effective date</label>
                                <input id="w-eff" type="date" name="effectiveOn" required>
                            </div>
                            <div>
                                <label for="w-lhd-code">LHD jurisdiction code</label>
                                <input id="w-lhd-code" type="text" name="lhdJurisdictionCode" placeholder="MI-82 (Wayne)">
                            </div>
                            <div>
                                <label for="w-lhd-date">LHD certification date</label>
                                <input id="w-lhd-date" type="date" name="lhdCertifiedOn">
                            </div>
                            <div>
                                <label><input type="checkbox" name="lhdCertified" value="true"> Local Health Dept certified</label>
                            </div>
                            <div class="hlth-form-grid__full">
                                <button type="submit" class="app-button app-button--main">Save waiver</button>
                            </div>
                        </form>
                    </details>

                    <h3 style="margin-top: 18px;">Screenings (${chart.screenings().size()})</h3>
                    @if (chart.screenings().isEmpty())
                        <p class="b3c-quiet">No screenings recorded for this school year.</p>
                    @else
                        <ul>
                            @for (var sc : chart.screenings())
                                <li>
                                    <strong>${sc.screeningType()}</strong>: ${sc.result()}
                                    @if (sc.screenedOn() != null) (${sc.screenedOn().toString()})@endif
                                    @if (sc.kohaTreatmentClass() != null) · KOHA ${sc.kohaTreatmentClass()}@endif
                                </li>
                            @endfor
                        </ul>
                    @endif
                </section>
            @endif

            <%-- TIER 3: AES-256-GCM Encrypted Nurse Clinical Notes --%>
            @if (acc.canAccessTier3())
                <section class="b3c-box" aria-labelledby="tier3-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="tier3-title">Nurse clinical notes</h2>
                        <span class="hlth-tier-tag hlth-tier-tag--tier3">Tier 3 · AES-256-GCM Encrypted · Nurse Only</span>
                    </div>
                    @if (chart.clinicalNotes().isEmpty())
                        <p class="b3c-box__empty">No encrypted clinical notes recorded for this student.</p>
                    @else
                        <div style="display: flex; flex-direction: column; gap: 10px; margin-bottom: 14px;">
                            @for (var note : chart.clinicalNotes())
                                <article class="hlth-note-card">
                                    <div class="hlth-note-card__head">
                                        <strong>${note.title()}</strong>
                                        <span class="b3c-quiet">${note.noteType()} · ${note.authorName()} · ${note.kekVersion()}</span>
                                    </div>
                                    <p class="hlth-note-card__body" data-pii-blur="true">${note.bodyPlaintext()}</p>
                                </article>
                            @endfor
                        </div>
                    @endif

                    <form class="hlth-form-grid" method="post" action="/students/${student.id()}/health/clinical-notes">
                        @template.layout.csrf()
                        <div>
                            <label for="cn-type">Note type</label>
                            <select id="cn-type" name="noteType" required>
                                <option value="nurse_assessment">Nurse Assessment</option>
                                <option value="physician_order_note">Physician Order Note</option>
                                <option value="care_conference">Care Conference</option>
                                <option value="sensitive_health">Sensitive Clinic Note</option>
                            </select>
                        </div>
                        <div>
                            <label for="cn-title">Title</label>
                            <input id="cn-title" type="text" name="title" required maxlength="200">
                        </div>
                        <div class="hlth-form-grid__full">
                            <label for="cn-body">Encrypted note body (never indexed or visible to AI)</label>
                            <textarea id="cn-body" name="body" rows="3" required></textarea>
                        </div>
                        <div class="hlth-form-grid__full">
                            <button type="submit" class="app-button app-button--main">Encrypt &amp; save clinical note</button>
                        </div>
                    </form>
                </section>
            @endif
        </div>
    `
)
