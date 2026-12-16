@import org.hydrogen.domain.cafeteria.CafeteriaModels.StudentCafeteriaProfile
@import org.hydrogen.domain.enrollment.Student
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param Student student
@param StudentCafeteriaProfile profile
@template.layout.b3c_shell(
    pageTitle = "Cafeteria · Student",
    districtName = districtName,
    schoolName = student.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Students",
    extraCss = "/css/cafeteria.css",
    stepper = @`<a class="b3c-step" href="/students/${student.id()}/record">‹ Student record</a>`,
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
            compact = true
        )
    `,
    pivots = @`
        @template.layout.student_pivots(studentId = student.id(), current = "cafeteria")
    `,
    main = @`
        <div class="caf-page">
            @if (profile.canViewOperational())
                <section class="b3c-box" aria-labelledby="stu-caf-ops-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="stu-caf-ops-title">Allergies and dietary notes</h2>
                        <span class="b3c-box__meta">Read-only from Health and Cafeteria</span>
                    </div>
                    @if (profile.safetyChips().isEmpty())
                        <p class="b3c-box__empty">No cafeteria allergy alerts or dietary notes on file.</p>
                    @else
                        <div class="caf-chip-row">
                            @for (var chip : profile.safetyChips())
                                <span class="b3c-chip ${chip.hardStop() ? "b3c-chip--alert" : "b3c-chip--warn"}">${chip.label()}</span>
                            @endfor
                        </div>
                    @endif
                </section>
            @endif

            @if (profile.canViewConfidential())
                <section class="b3c-box caf-confidential-wrap" aria-labelledby="stu-caf-elig-title">
                    <div class="caf-banner caf-banner--teal" role="note">
                        <div>
                            <p class="caf-banner__title">Confidential meal eligibility</p>
                            <p class="caf-banner__text">USDA 7 CFR 245.6 · every view is logged</p>
                        </div>
                        @if (profile.confidentialEligibility() != null)
                            <a class="app-button app-button--standard" href="/students/${student.id()}/cafeteria/notice.pdf">Download notice (PDF)</a>
                        @endif
                    </div>
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="stu-caf-elig-title">Current school year determination</h2>
                    </div>
                    @if (profile.confidentialEligibility() == null)
                        <p class="b3c-box__empty">No eligibility determination recorded for the current school year.</p>
                    @else
                        !{var elig = profile.confidentialEligibility();
                          String eligStatusDisplay = elig.eligibilityStatus() == null || elig.eligibilityStatus().isBlank() ? "" : Character.toUpperCase(elig.eligibilityStatus().charAt(0)) + elig.eligibilityStatus().substring(1).replace('_', ' ');
                          String verifStatusDisplay = elig.verificationStatus() == null || elig.verificationStatus().isBlank() ? "" : Character.toUpperCase(elig.verificationStatus().charAt(0)) + elig.verificationStatus().substring(1).replace('_', ' ');}
                        <dl class="caf-dl">
                            <dt>Determination</dt>
                            <dd><span class="b3c-chip">${eligStatusDisplay}</span></dd>
                            <dt>Source</dt>
                            <dd>${elig.basisCode()}</dd>
                            <dt>Effective dates</dt>
                            <dd class="b3c-num">${elig.effectiveFrom().toString()}@if (elig.effectiveTo() != null) to ${elig.effectiveTo().toString()}@endif</dd>
                            <dt>Carryover</dt>
                            <dd>
                                @if (elig.carryover() && elig.carryoverExpiresOn() != null)
                                    Prior-year carryover through <span class="b3c-num">${elig.carryoverExpiresOn().toString()}</span>
                                @else
                                    No
                                @endif
                            </dd>
                            <dt>Verification status</dt>
                            <dd>${verifStatusDisplay}</dd>
                        </dl>
                    @endif
                </section>
            @endif
        </div>
    `
)
