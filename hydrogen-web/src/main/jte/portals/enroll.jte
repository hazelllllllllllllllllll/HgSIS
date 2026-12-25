@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.olr.OlrModels.GuardianSubmittedPacketSummary
@import org.hydrogen.domain.olr.OlrModels.OlrCampaignFormView
@import org.hydrogen.domain.olr.OlrModels.OlrCampaignView
@import org.hydrogen.domain.olr.OlrModels.PublicOlrSchoolOption
@import org.hydrogen.web.olr.PublicOlrController.FormValues
@import org.hydrogen.web.portals.PortalChromeModel
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param PortalChromeModel portalChrome = null
@param OlrCampaignView campaign
@param List<PublicOlrSchoolOption> schools
@param List<String> grades
@param boolean householdPrefilled
@param FormValues form
@param List<GuardianSubmittedPacketSummary> packets
@param List<OlrCampaignFormView> customForms = List.of()
@param Map<String, String> submittedFormParams = Map.of()
@param String notice = null
@param String error = null
@template.layout.portal_shell(
    pageTitle = "Enroll a New Student",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = "Family Portal",
    studentViewer = false,
    extraCss = "/css/olr_public.css",
    main = @`
        <div class="pt-context">
            <div class="pt-context__identity">
                <h1 class="pt-title">Enroll a new student</h1>
                <p class="pt-ids">
                    ${districtName}@if (campaign.schoolYearName() != null && !campaign.schoolYearName().isBlank()) · ${campaign.schoolYearName()}@endif
                </p>
            </div>
            <a class="app-button app-button--text" href="/portal">@template.layout.icon(name = "arrow_back")Back to your family</a>
        </div>

        @if (notice != null && !notice.isBlank())
            <div class="olr-banner olr-banner--ok" role="status">
                @template.layout.icon(name = "check_circle")
                <div class="olr-banner__body">
                    <p class="olr-banner__text">${notice}</p>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="olr-banner olr-banner--danger" role="alert">
                @template.layout.icon(name = "error")
                <div class="olr-banner__body">
                    <p class="olr-banner__text">${error}</p>
                </div>
            </div>
        @endif

        @if (!packets.isEmpty())
            <section class="b3c-box b3c-box--flush" aria-labelledby="pt-enroll-packets-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="pt-enroll-packets-title">Your submitted enrollment applications</h2>
                    <span class="b3c-box__meta b3c-num">${packets.size()}</span>
                </div>
                <div class="b3c-box__scroll">
                    <table class="b3c-table-wide">
                        <caption class="b3c-sr-only">Submitted enrollment applications</caption>
                        <thead>
                            <tr>
                                <th scope="col">Packet</th>
                                <th scope="col">Student</th>
                                <th scope="col">School &amp; grade</th>
                                <th scope="col">Status</th>
                                <th scope="col">Details</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for (var pkt : packets)
                                <tr>
                                    <td class="b3c-num">${pkt.packetNumber()}</td>
                                    <td data-pii-blur>${pkt.studentFirstName()} ${pkt.studentLastName()}</td>
                                    <td>${pkt.schoolName()} · Grade <span class="b3c-num">${pkt.gradeLevel()}</span></td>
                                    <td>
                                        @if ("enrolled".equalsIgnoreCase(pkt.status()))
                                            <span class="b3c-chip b3c-chip--ok">Enrolled</span>
                                        @elseif ("info_requested".equalsIgnoreCase(pkt.status()))
                                            <span class="b3c-chip b3c-chip--warn">Info requested</span>
                                        @elseif ("denied".equalsIgnoreCase(pkt.status()))
                                            <span class="b3c-chip b3c-chip--bad">Not approved</span>
                                        @else
                                            <span class="b3c-chip">Submitted</span>
                                        @endif
                                    </td>
                                    <td>
                                        @if ("enrolled".equalsIgnoreCase(pkt.status()) && pkt.promotedStudentId() != null)
                                            <a class="app-button app-button--text" href="/portal/students/${pkt.promotedStudentId()}">Open student portal</a>
                                        @elseif (pkt.reviewNotes() != null && !pkt.reviewNotes().isBlank())
                                            <span class="b3c-quiet">${pkt.reviewNotes()}</span>
                                        @else
                                            <span class="b3c-quiet">In registrar review</span>
                                        @endif
                                    </td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            </section>
        @endif

        @if (!campaign.publicOlrEnabled())
            <section class="olr-closed-panel" aria-labelledby="pt-enroll-closed-title">
                <h2 class="olr-closed-panel__title" id="pt-enroll-closed-title">Registration window is currently closed</h2>
                <p class="olr-closed-panel__body">Our online enrollment window is not open right now. Please contact your school front desk or check back when enrollment opens.</p>
            </section>
        @else
            @if (householdPrefilled)
                <div class="olr-banner olr-banner--ok" role="status">
                    @template.layout.icon(name = "verified")
                    <div class="olr-banner__body">
                        <p class="olr-banner__text">We pre-filled your household address and guardian contact info from your Family Access account. Once approved, this student will appear in your Family Access portal automatically.</p>
                    </div>
                </div>
            @endif

            @if (campaign.welcomeMessage() != null && !campaign.welcomeMessage().isBlank())
                <section class="olr-intro" aria-label="District enrollment note">
                    <p class="olr-intro__welcome">${campaign.welcomeMessage()}</p>
                </section>
            @endif

            <form method="post" action="/portal/enroll">
                @template.layout.csrf()

                <section class="olr-card" aria-labelledby="pt-step-1">
                    <div class="olr-card__head">
                        <h2 class="olr-card__title" id="pt-step-1">1. School and student</h2>
                    </div>
                    <div class="olr-card__body">
                        <div class="olr-grid">
                            <div class="olr-field">
                                <label class="olr-label" for="pt-schoolId">Enrolling school <span class="olr-req" aria-hidden="true">*</span></label>
                                <select class="olr-select" id="pt-schoolId" name="schoolId" required>
                                    <option value="">-- Select a school --</option>
                                    @for (var sc : schools)
                                        <option value="${sc.id()}" selected="${String.valueOf(sc.id()).equals(form.schoolId())}">${sc.name()}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="olr-field">
                                <label class="olr-label" for="pt-gradeLevel">Grade level <span class="olr-req" aria-hidden="true">*</span></label>
                                <select class="olr-select" id="pt-gradeLevel" name="gradeLevel" required>
                                    @for (var g : grades)
                                        <option value="${g}" selected="${g.equals(form.gradeLevel())}">${g}</option>
                                    @endfor
                                </select>
                            </div>
                            <div class="olr-field">
                                <label class="olr-label" for="pt-studentFirstName">Student legal first name <span class="olr-req" aria-hidden="true">*</span></label>
                                <input class="olr-input" id="pt-studentFirstName" name="studentFirstName" type="text" required maxlength="100" value="${form.studentFirstName()}">
                            </div>
                            <div class="olr-field">
                                <label class="olr-label" for="pt-studentMiddleName">Middle name (optional)</label>
                                <input class="olr-input" id="pt-studentMiddleName" name="studentMiddleName" type="text" maxlength="100" value="${form.studentMiddleName()}">
                            </div>
                            <div class="olr-field">
                                <label class="olr-label" for="pt-studentLastName">Student legal last name <span class="olr-req" aria-hidden="true">*</span></label>
                                <input class="olr-input" id="pt-studentLastName" name="studentLastName" type="text" required maxlength="100" value="${form.studentLastName()}">
                            </div>
                            <div class="olr-field">
                                <label class="olr-label" for="pt-birthDate">Birth date <span class="olr-req" aria-hidden="true">*</span></label>
                                <input class="olr-input" id="pt-birthDate" name="birthDate" type="date" required value="${form.birthDate()}">
                            </div>
                            <div class="olr-field">
                                <label class="olr-label" for="pt-gender">Gender (optional)</label>
                                <input class="olr-input" id="pt-gender" name="gender" type="text" maxlength="20" value="${form.gender()}">
                            </div>
                            <div class="olr-field">
                                <label class="olr-label" for="pt-requestedEntryDate">Requested start date</label>
                                <input class="olr-input" id="pt-requestedEntryDate" name="requestedEntryDate" type="date" value="${form.requestedEntryDate()}">
                            </div>
                            <div class="olr-field olr-field--full">
                                <label class="olr-label" for="pt-priorSchoolName">Previous school (if transferring)</label>
                                <input class="olr-input" id="pt-priorSchoolName" name="priorSchoolName" type="text" maxlength="200" value="${form.priorSchoolName()}">
                            </div>
                        </div>
                    </div>
                </section>

                <section class="olr-card" aria-labelledby="pt-step-2">
                    <div class="olr-card__head">
                        <h2 class="olr-card__title" id="pt-step-2">2. Home address and language</h2>
                    </div>
                    <div class="olr-card__body">
                        <div class="olr-grid">
                            <div class="olr-field olr-field--full">
                                <label class="olr-label" for="pt-streetLine1">Street address</label>
                                <input class="olr-input" id="pt-streetLine1" name="streetLine1" type="text" maxlength="200" value="${form.streetLine1()}">
                            </div>
                            <div class="olr-field olr-field--full">
                                <label class="olr-label" for="pt-streetLine2">Apartment or unit (optional)</label>
                                <input class="olr-input" id="pt-streetLine2" name="streetLine2" type="text" maxlength="200" value="${form.streetLine2()}">
                            </div>
                            <div class="olr-field">
                                <label class="olr-label" for="pt-city">City</label>
                                <input class="olr-input" id="pt-city" name="city" type="text" maxlength="100" value="${form.city()}">
                            </div>
                            <div class="olr-field">
                                <label class="olr-label" for="pt-stateCode">State (2 letters)</label>
                                <input class="olr-input" id="pt-stateCode" name="stateCode" type="text" maxlength="2" value="${form.stateCode()}">
                            </div>
                            <div class="olr-field">
                                <label class="olr-label" for="pt-postalCode">ZIP / Postal code</label>
                                <input class="olr-input" id="pt-postalCode" name="postalCode" type="text" maxlength="10" value="${form.postalCode()}">
                            </div>
                            <div class="olr-field">
                                <label class="olr-label" for="pt-homeLanguage">Primary language spoken at home</label>
                                <input class="olr-input" id="pt-homeLanguage" name="homeLanguage" type="text" maxlength="50" value="${form.homeLanguage()}">
                            </div>
                        </div>
                    </div>
                </section>

                <section class="olr-card" aria-labelledby="pt-step-3">
                    <div class="olr-card__head">
                        <h2 class="olr-card__title" id="pt-step-3">3. Parent or guardian contact</h2>
                    </div>
                    <div class="olr-card__body">
                        <div class="olr-grid">
                            <div class="olr-field">
                                <label class="olr-label" for="pt-guardianFirstName">Parent / guardian first name <span class="olr-req" aria-hidden="true">*</span></label>
                                <input class="olr-input" id="pt-guardianFirstName" name="guardianFirstName" type="text" required maxlength="100" value="${form.guardianFirstName()}">
                            </div>
                            <div class="olr-field">
                                <label class="olr-label" for="pt-guardianLastName">Parent / guardian last name <span class="olr-req" aria-hidden="true">*</span></label>
                                <input class="olr-input" id="pt-guardianLastName" name="guardianLastName" type="text" required maxlength="100" value="${form.guardianLastName()}">
                            </div>
                            <div class="olr-field">
                                <label class="olr-label" for="pt-guardianRelationship">Relationship to student</label>
                                <input class="olr-input" id="pt-guardianRelationship" name="guardianRelationship" type="text" maxlength="50" value="${form.guardianRelationship()}">
                            </div>
                            <div class="olr-field">
                                <label class="olr-label" for="pt-guardianPhone">Mobile phone number</label>
                                <input class="olr-input" id="pt-guardianPhone" name="guardianPhone" type="tel" maxlength="30" value="${form.guardianPhone()}">
                            </div>
                            <div class="olr-field olr-field--full">
                                <label class="olr-label" for="pt-guardianEmail">Email address</label>
                                <input class="olr-input" id="pt-guardianEmail" name="guardianEmail" type="email" maxlength="320" value="${form.guardianEmail()}">
                            </div>
                            <div class="olr-field olr-field--full">
                                <label class="olr-check">
                                    <input type="checkbox" name="interpreterNeeded" value="true" checked="${form.interpreterNeeded()}">
                                    <span>We would like an interpreter for school enrollment meetings</span>
                                </label>
                            </div>
                        </div>
                    </div>
                </section>

                @template.olr.custom_forms_section(
                    customForms = customForms,
                    lang = "en",
                    submittedParams = submittedFormParams
                )

                <section class="olr-card" aria-labelledby="pt-step-4">
                    <div class="olr-card__head">
                        <h2 class="olr-card__title" id="pt-step-4">4. Review and e-sign</h2>
                    </div>
                    <div class="olr-card__body">
                        <div class="olr-attest">
                            <p class="olr-attest__copy">By typing my full legal name below, I confirm that the student, residency, and guardian details provided in this enrollment application are accurate to the best of my knowledge.</p>
                            <label class="olr-check">
                                <input type="checkbox" name="accuracyConfirmed" value="true" required>
                                <span>I confirm that the information above is accurate.</span>
                            </label>
                        </div>
                        <div class="olr-field">
                            <label class="olr-label" for="pt-eSignedName">Type your full legal name as your electronic signature <span class="olr-req" aria-hidden="true">*</span></label>
                            <input class="olr-input" id="pt-eSignedName" name="eSignedName" type="text" required maxlength="160" value="${form.eSignedName()}">
                        </div>
                        <div class="olr-actions">
                            <button type="submit" class="app-button app-button--main">
                                @template.layout.icon(name = "check")<span>Submit enrollment application</span>
                            </button>
                            <a class="app-button app-button--standard" href="/portal">Cancel</a>
                        </div>
                    </div>
                </section>
            </form>
        @endif
    `
)
