@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param String defaultEntryDate
@param String error
@template.layout.b3c_shell(
    pageTitle = "New Pre-Enrollment Packet",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Pre-Enrollment",
    stepper = @`<span class="b3c-list-meta">New intake</span>`,
    heading = "New registration packet",
    headerActions = @`
        <a class="app-button app-button--standard" href="/pre-enrollment">Back to queue</a>
    `,
    main = @`
        <link rel="stylesheet" href="/css/preenrollment.css">
        @if(error != null && !error.isBlank())
            <div class="pe-banner pe-banner--danger" role="alert">${error}</div>
        @endif

        <form method="post" action="/pre-enrollment">
            @template.layout.csrf()

            <section class="b3c-box" aria-labelledby="pe-student-heading">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="pe-student-heading">Student demographics</h2></div>
                <div class="b3c-box__body pe-form-grid">
                    <div class="pe-field">
                        <label for="schoolId">Enrolling school</label>
                        <select id="schoolId" name="schoolId" required>
                            @for(var s : schools)
                                <option value="${s.id()}">${s.name()}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="pe-field">
                        <label for="gradeLevel">Grade level</label>
                        <select id="gradeLevel" name="gradeLevel" required>
                            @for(var g : new String[] {"KG","01","02","03","04","05","06","07","08","09","10","11","12"})
                                <option value="${g}">${g}</option>
                            @endfor
                        </select>
                    </div>
                    <div class="pe-field">
                        <label for="studentFirstName">Legal first name</label>
                        <input id="studentFirstName" name="studentFirstName" type="text" required maxlength="100" data-pii-blur>
                    </div>
                    <div class="pe-field">
                        <label for="studentLastName">Legal last name</label>
                        <input id="studentLastName" name="studentLastName" type="text" required maxlength="100" data-pii-blur>
                    </div>
                    <div class="pe-field">
                        <label for="studentMiddleName">Middle name (optional)</label>
                        <input id="studentMiddleName" name="studentMiddleName" type="text" maxlength="100" data-pii-blur>
                    </div>
                    <div class="pe-field">
                        <label for="preferredFirstName">Preferred first name (optional)</label>
                        <input id="preferredFirstName" name="preferredFirstName" type="text" maxlength="100" data-pii-blur>
                    </div>
                    <div class="pe-field">
                        <label for="birthDate">Birth date</label>
                        <input id="birthDate" name="birthDate" type="date" required data-pii-blur>
                    </div>
                    <div class="pe-field">
                        <label for="requestedEntryDate">Requested entry date</label>
                        <input id="requestedEntryDate" name="requestedEntryDate" type="date" value="${defaultEntryDate}" required>
                    </div>
                    <div class="pe-field">
                        <label for="stateStudentId">State student ID / UIC (if transfer)</label>
                        <input id="stateStudentId" name="stateStudentId" type="text" maxlength="32" data-pii-blur>
                    </div>
                    <div class="pe-field">
                        <label for="homeLanguage">Home language</label>
                        <input id="homeLanguage" name="homeLanguage" type="text" maxlength="50" value="English">
                    </div>
                    <div class="pe-field">
                        <label for="priorSchoolName">Prior school (if transfer)</label>
                        <input id="priorSchoolName" name="priorSchoolName" type="text" maxlength="200">
                    </div>
                    <div class="pe-field">
                        <label for="entryCode">Entry code (optional)</label>
                        <input id="entryCode" name="entryCode" type="text" maxlength="10" placeholder="E1">
                    </div>
                </div>
            </section>

            <section class="b3c-box" aria-labelledby="pe-address-heading">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="pe-address-heading">Residential household address</h2></div>
                <div class="b3c-box__body pe-form-grid">
                    <div class="pe-field pe-field--full">
                        <label for="streetLine1">Street address</label>
                        <input id="streetLine1" name="streetLine1" type="text" maxlength="200" data-pii-blur>
                    </div>
                    <div class="pe-field">
                        <label for="city">City</label>
                        <input id="city" name="city" type="text" maxlength="100" data-pii-blur>
                    </div>
                    <div class="pe-field">
                        <label for="stateCode">State (2-letter)</label>
                        <input id="stateCode" name="stateCode" type="text" maxlength="2" value="MI">
                    </div>
                    <div class="pe-field">
                        <label for="postalCode">ZIP / Postal code</label>
                        <input id="postalCode" name="postalCode" type="text" maxlength="10" data-pii-blur>
                    </div>
                </div>
            </section>

            <section class="b3c-box" aria-labelledby="pe-guardian-heading">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="pe-guardian-heading">Primary parent / guardian</h2></div>
                <div class="b3c-box__body pe-form-grid">
                    <div class="pe-field">
                        <label for="guardianFirstName">First name</label>
                        <input id="guardianFirstName" name="guardianFirstName" type="text" maxlength="100" data-pii-blur>
                    </div>
                    <div class="pe-field">
                        <label for="guardianLastName">Last name</label>
                        <input id="guardianLastName" name="guardianLastName" type="text" maxlength="100" data-pii-blur>
                    </div>
                    <div class="pe-field">
                        <label for="guardianRelationship">Relationship</label>
                        <input id="guardianRelationship" name="guardianRelationship" type="text" maxlength="50" value="Mother">
                    </div>
                    <div class="pe-field">
                        <label for="guardianEmail">Email</label>
                        <input id="guardianEmail" name="guardianEmail" type="email" maxlength="320" data-pii-blur>
                    </div>
                    <div class="pe-field">
                        <label for="guardianPhoneMobile">Mobile phone</label>
                        <input id="guardianPhoneMobile" name="guardianPhoneMobile" type="text" maxlength="30" data-pii-blur>
                    </div>
                    <div class="pe-field">
                        <label for="guardianPreferredLanguage">Preferred language</label>
                        <input id="guardianPreferredLanguage" name="guardianPreferredLanguage" type="text" maxlength="50" value="English">
                    </div>
                    <div class="pe-field pe-field--full">
                        <label class="pe-check"><input type="checkbox" name="guardianInterpreterNeeded" value="true"> Interpreter needed for family communication</label>
                    </div>
                </div>
            </section>

            <div class="pe-actions-bar">
                <label class="pe-check"><input type="checkbox" name="submitImmediately" value="true" checked> Submit immediately for registrar review</label>
                <button type="submit" class="app-button app-button--main">Create registration packet</button>
            </div>
        </form>
    `
)
