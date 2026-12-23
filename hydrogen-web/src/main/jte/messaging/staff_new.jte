@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.messaging.MessagingModels.MessagingLanguage
@import org.hydrogen.domain.messaging.MessagingModels.MessagingPermissions
@import org.hydrogen.domain.messaging.MessagingModels.ReachableGuardianOption
@import org.hydrogen.web.messaging.StaffMessagingModels
@import org.hydrogen.web.messaging.StaffMessagingModels.SectionFilterOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param Long selectedSchoolId = null
@param List<SectionFilterOption> sections
@param Long selectedSectionId = null
@param String searchQuery = ""
@param MessagingPermissions permissions
@param List<ReachableGuardianOption> contactableOptions
@param List<ReachableGuardianOption> blockedOptions
@param String notice = null
@param String error = null
!{String schoolQuery = selectedSchoolId != null ? "?schoolId=" + selectedSchoolId : "";}
@template.layout.b3c_shell(
    pageTitle = "New Family Message",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Messages",
    heading = "Start a family conversation",
    stepper = @`<span class="b3c-list-meta">We show only students and contactable guardians within your authorized scope · <b class="b3c-num">${contactableOptions.size()}</b> available</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/messages${schoolQuery}">Back to inbox</a>`,
    pivots = @`
        @template.layout.pivot(label = "Inbox", href = "/messages" + schoolQuery, current = false)
        @template.layout.pivot(label = "New message", href = "/messages/new" + schoolQuery, current = true)
        @if (permissions.canManageDigests())
            @template.layout.pivot(label = "Weekly digests", href = "/messages/digests" + schoolQuery, current = false)
        @endif
    `,
    extraCss = "/css/students.css,/css/messaging.css",
    main = @`
        <div class="msg-page">
            @if (notice != null && !notice.isBlank())
                <div class="msg-banner msg-banner--ok" role="status">
                    <div class="msg-banner__body"><p class="msg-banner__title">${notice}</p></div>
                </div>
            @endif
            @if (error != null && !error.isBlank())
                <div class="msg-banner msg-banner--danger" role="alert">
                    <div class="msg-banner__body"><p class="msg-banner__title">${error}</p></div>
                </div>
            @endif

            <form class="b3c-filter" method="get" action="/messages/new">
                @if (schools.size() > 1)
                    <div class="app-field msg-filter-field">
                        <label class="app-field__label" for="msg-new-school">Building</label>
                        <select class="app-field__select" id="msg-new-school" name="schoolId">
                            <option value="">All assigned buildings</option>
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId == sc.id()}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @endif

                @if (!sections.isEmpty())
                    <div class="app-field msg-filter-field">
                        <label class="app-field__label" for="msg-new-section">Class section</label>
                        <select class="app-field__select" id="msg-new-section" name="sectionId">
                            <option value="">All sections</option>
                            @for (var sec : sections)
                                <option value="${sec.id()}" selected="${selectedSectionId != null && selectedSectionId == sec.id()}">${sec.label()}</option>
                            @endfor
                        </select>
                    </div>
                @endif

                <div class="app-field msg-filter-field">
                    <label class="app-field__label" for="msg-new-search">Find student or guardian</label>
                    <input class="app-field__input" id="msg-new-search" type="search" name="q"
                           value="${searchQuery}" placeholder="Search by name">
                </div>

                <div class="msg-filter-actions">
                    <button type="submit" class="app-button app-button--standard">Filter recipients</button>
                    @if (selectedSectionId != null || (searchQuery != null && !searchQuery.isBlank()))
                        <a class="app-button app-button--standard" href="/messages/new${schoolQuery}">Clear</a>
                    @endif
                </div>
            </form>

            <div class="msg-columns">
                <section class="b3c-box" aria-labelledby="msg-compose-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="msg-compose-title">Compose message</h2>
                        <span class="b3c-box__meta">Quiet-hours aware delivery</span>
                    </div>
                    @if (contactableOptions.isEmpty())
                        <p class="b3c-box__empty">We did not find any contactable guardians within your current filter. Adjust the building, section, or search filter above.</p>
                    @else
                        <p class="b3c-quiet">Choose a student and guardian below. If an open thread already exists for this pair, we add your message to that conversation.</p>
                        <form class="msg-form-grid" method="post" action="/messages">
                            @template.layout.csrf()

                            <div class="app-field msg-form-grid__full">
                                <label class="app-field__label" for="msg-recipient-key">Student &amp; guardian</label>
                                <select class="app-field__select" id="msg-recipient-key" name="recipientKey" data-pii-blur required>
                                    <option value="">Select a reachable student and guardian</option>
                                    @for (var opt : contactableOptions)
                                        <option value="${opt.studentId()}:${opt.guardianId()}:${opt.sectionId() != null ? opt.sectionId() : 0}">
                                            ${opt.studentDisplayName()} (${opt.gradeLevel() != null ? "Gr " + opt.gradeLevel() : opt.schoolName()}) — ${opt.guardianDisplayName()}${opt.relationship() != null ? " (" + opt.relationship() + ")" : ""} · ${opt.preferredLanguage().code().toUpperCase()}${opt.sectionLabel() != null ? " · " + opt.sectionLabel() : ""}
                                        </option>
                                    @endfor
                                </select>
                                <p class="msg-field-hint">Only contactable guardians who pass custody and FERPA Age-18 checks appear in this picker.</p>
                            </div>

                            <div class="app-field">
                                <label class="app-field__label" for="msg-subject">Subject</label>
                                <input class="app-field__input" id="msg-subject" type="text" name="subject"
                                       maxlength="200" required placeholder="e.g. Math progress check-in">
                            </div>

                            <div class="app-field">
                                <label class="app-field__label" for="msg-original-lang">Message language</label>
                                <select class="app-field__select" id="msg-original-lang" name="originalLanguage">
                                    @for (var lang : MessagingLanguage.values())
                                        <option value="${lang.code()}" selected="${lang == MessagingLanguage.EN}">${StaffMessagingModels.languageLabel(lang)}</option>
                                    @endfor
                                </select>
                            </div>

                            <div class="app-field msg-form-grid__full">
                                <label class="app-field__label" for="msg-body">Message</label>
                                <textarea class="msg-textarea" id="msg-body" name="body" maxlength="4000" required
                                          placeholder="Share an update, question, or celebration with the family"></textarea>
                            </div>

                            <div class="msg-form-actions">
                                <button type="submit" class="app-button app-button--main">Send message</button>
                                <a class="app-button app-button--standard" href="/messages${schoolQuery}">Cancel</a>
                            </div>
                        </form>
                    @endif
                </section>

                <section class="b3c-box b3c-box--flush" aria-labelledby="msg-reachable-summary-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="msg-reachable-summary-title">Reachable guardian roster</h2>
                        <span class="b3c-box__meta"><span class="b3c-num">${contactableOptions.size()}</span> contactable</span>
                    </div>
                    @if (contactableOptions.isEmpty() && blockedOptions.isEmpty())
                        <p class="b3c-box__empty">No guardians match the active scope and search filter.</p>
                    @else
                        <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Reachable students and guardians">
                            <table class="b3c-table-wide">
                                <caption class="b3c-sr-only">Students and guardians in your authorized scope with contactability status</caption>
                                <thead>
                                    <tr>
                                        <th scope="col">Student</th>
                                        <th scope="col">Guardian</th>
                                        <th scope="col">Language</th>
                                        <th scope="col">Status</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    @for (var opt : contactableOptions)
                                        <tr>
                                            <td>
                                                <div class="msg-cell-stack">
                                                    <span data-pii-blur><strong>${opt.studentDisplayName()}</strong></span>
                                                    <span class="msg-cell-sub">${opt.sectionLabel() != null ? opt.sectionLabel() : opt.schoolName()}</span>
                                                </div>
                                            </td>
                                            <td>
                                                <div class="msg-cell-stack">
                                                    <span data-pii-blur>${opt.guardianDisplayName()}</span>
                                                    @if (opt.relationship() != null)
                                                        <span class="msg-cell-sub">${opt.relationship()}</span>
                                                    @endif
                                                </div>
                                            </td>
                                            <td><span class="msg-tag msg-tag--lang">${opt.preferredLanguage().displayName()}</span></td>
                                            <td><span class="msg-tag msg-tag--open">Contactable</span></td>
                                        </tr>
                                    @endfor
                                    @for (var blocked : blockedOptions)
                                        <tr class="msg-row--locked">
                                            <td>
                                                <div class="msg-cell-stack">
                                                    <span data-pii-blur><strong>${blocked.studentDisplayName()}</strong></span>
                                                    <span class="msg-cell-sub">${blocked.sectionLabel() != null ? blocked.sectionLabel() : blocked.schoolName()}</span>
                                                </div>
                                            </td>
                                            <td>
                                                <div class="msg-cell-stack">
                                                    <span data-pii-blur>${blocked.guardianDisplayName()}</span>
                                                    <span class="msg-cell-sub">${StaffMessagingModels.blockReasonLabel(blocked.blockReason())}</span>
                                                </div>
                                            </td>
                                            <td><span class="msg-tag">${blocked.preferredLanguage().displayName()}</span></td>
                                            <td><span class="msg-tag msg-tag--suppressed">Blocked</span></td>
                                        </tr>
                                    @endfor
                                </tbody>
                            </table>
                        </div>
                    @endif
                </section>
            </div>
        </div>
    `
)
