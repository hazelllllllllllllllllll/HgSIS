@import java.util.List
@import org.hydrogen.domain.messaging.MessagingModels.DigestDeliveryChannel
@import org.hydrogen.domain.messaging.MessagingModels.FamilyDigestPreference
@import org.hydrogen.domain.messaging.MessagingModels.GuardianProfile
@import org.hydrogen.domain.messaging.MessagingModels.MessagingLanguage
@import org.hydrogen.web.messaging.PortalMessagingModels
@import org.hydrogen.web.messaging.PortalMessagingModels.DigestStudentSummary
@import org.hydrogen.web.messaging.PortalMessagingModels.PortalQuietHoursNotice
@import org.hydrogen.web.portals.PortalChromeModel
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param PortalChromeModel portalChrome = null
@param GuardianProfile guardian
@param Long selectedStudentId = null
@param String selectedStudentName = null
@param FamilyDigestPreference preference
@param FamilyDigestPreference householdDefault
@param List<DigestStudentSummary> students
@param int lockedChildCount = 0
@param PortalQuietHoursNotice quietHours
@param String notice = null
@param String error = null
@template.layout.portal_shell(
    pageTitle = "Weekly Digest Preferences",
    districtName = districtName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    portalChrome = portalChrome,
    portalLabel = "Family Portal",
    studentViewer = false,
    extraCss = "/css/messaging.css",
    main = @`
        <div class="msg-page">
            <div class="pt-context">
                <div class="pt-context__identity">
                    <h1 class="pt-title">Weekly Digest Preferences</h1>
                    <p class="pt-ids">
                        Customize your Friday afternoon summary of published grades, attendance, and account balances
                    </p>
                </div>
                <div class="pt-quick-links">
                    <a class="app-button app-button--standard" href="/portal/messages">@template.layout.icon(name = "mail")Family Messages</a>
                    <a class="app-button app-button--text" href="/portal">@template.layout.icon(name = "arrow_back")Back to Family Portal</a>
                </div>
            </div>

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

            @if (lockedChildCount > 0)
                <div class="msg-banner msg-banner--warn" role="note">
                    <div class="msg-banner__body">
                        <p class="msg-banner__title">FERPA Age-18 transfer of rights is active</p>
                        <p class="msg-banner__text">
                            <b class="b3c-num">${lockedChildCount}</b> linked ${lockedChildCount == 1 ? "student is" : "students are"} excluded from weekly digests until the student grants adult consent in their Student Portal.
                        </p>
                    </div>
                </div>
            @endif

            @if (!students.isEmpty())
                <section class="b3c-box" aria-labelledby="digest-scope-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="digest-scope-title">Apply settings to</h2>
                        <span class="b3c-box__meta">Household default applies to every eligible child unless overridden</span>
                    </div>
                    <div class="pt-quick-links">
                        <a class="app-button ${selectedStudentId == null ? "app-button--main" : "app-button--standard"}"
                           href="/portal/digest-preferences"
                           aria-current="${selectedStudentId == null ? "true" : null}">All children (household default)</a>
                        @for (DigestStudentSummary st : students)
                            <a class="app-button ${selectedStudentId != null && selectedStudentId.longValue() == st.studentId() ? "app-button--main" : "app-button--standard"}"
                               href="/portal/digest-preferences?studentId=${st.studentId()}"
                               aria-current="${selectedStudentId != null && selectedStudentId.longValue() == st.studentId() ? "true" : null}">
                                <span data-pii-blur>${st.displayName()}</span>
                                @if (st.hasStudentOverride())
                                    <span class="msg-tag msg-tag--lang">Custom</span>
                                @endif
                            </a>
                        @endfor
                    </div>
                </section>
            @endif

            <section class="b3c-box" aria-labelledby="digest-form-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="digest-form-title">
                        @if (selectedStudentId != null && selectedStudentName != null)
                            Friday Weekly Digest settings for <span data-pii-blur>${selectedStudentName}</span>
                        @else
                            Household Friday Weekly Digest settings
                        @endif
                    </h2>
                    <span class="msg-tag ${preference.enabled() ? "msg-tag--open" : "msg-tag--archived"}">
                        ${preference.enabled() ? "Enabled" : "Paused"}
                    </span>
                </div>

                <form class="msg-form-grid" method="post" action="/portal/digest-preferences">
                    @template.layout.csrf()
                    @if (selectedStudentId != null)
                        <input type="hidden" name="studentId" value="${selectedStudentId}">
                    @endif

                    <div class="msg-form-grid__full">
                        <label class="app-check">
                            <input class="app-check__input" type="checkbox" id="digest-enabled" name="enabled" value="true" checked="${preference.enabled()}">
                            <span><strong>Send my Friday Weekly Family Digest</strong> — delivered Friday afternoons outside quiet hours (${quietHours.windowLabel()} · ${quietHours.timeZoneLabel()})</span>
                        </label>
                    </div>

                    <div class="app-field">
                        <label class="app-field__label" for="digest-delivery-channel">Delivery channel</label>
                        <select class="app-field__select" id="digest-delivery-channel" name="deliveryChannel">
                            @for (DigestDeliveryChannel channel : DigestDeliveryChannel.values())
                                <option value="${channel.dbValue()}" selected="${preference.deliveryChannel() == channel}">${PortalMessagingModels.deliveryChannelLabel(channel)}</option>
                            @endfor
                        </select>
                        <p class="msg-field-hint">${PortalMessagingModels.deliveryChannelHint(preference.deliveryChannel())}</p>
                    </div>

                    <div class="app-field">
                        <label class="app-field__label" for="digest-preferred-language">Preferred language</label>
                        <select class="app-field__select" id="digest-preferred-language" name="preferredLanguage">
                            @for (MessagingLanguage lang : MessagingLanguage.values())
                                <option value="${lang.code()}" selected="${preference.preferredLanguage() == lang}">${PortalMessagingModels.languageLabel(lang)}</option>
                            @endfor
                        </select>
                        <p class="msg-field-hint">
                            Used for your Friday Weekly Digest and as your preferred language in Family Messages. Arabic (ar) renders right-to-left automatically.
                        </p>
                    </div>

                    <fieldset class="app-check-boxes msg-form-grid__full">
                        <legend class="app-field__label">Sections to include in your Friday Weekly Digest</legend>
                        <div class="msg-cell-stack">
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" id="digest-include-grades" name="includeGrades" value="true" checked="${preference.includeGrades()}">
                                <span><strong>Published grades &amp; missing assignments</strong> — current published course grades and any missing published work</span>
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" id="digest-include-attendance" name="includeAttendance" value="true" checked="${preference.includeAttendance()}">
                                <span><strong>Weekly attendance (Monday–Friday)</strong> — days present, tardy, and excused or unexcused absences</span>
                            </label>
                            <label class="app-check">
                                <input class="app-check__input" type="checkbox" id="digest-include-balances" name="includeBalances" value="true" checked="${preference.includeBalances()}">
                                <span><strong>Account balances</strong> — school fee balances due and cafeteria meal account balances</span>
                            </label>
                        </div>
                    </fieldset>

                    <div class="msg-form-actions">
                        <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")Save digest preferences</button>
                        <a class="app-button app-button--standard" href="/portal/messages">Return to Family Messages</a>
                    </div>
                </form>
            </section>

            @if (!students.isEmpty())
                <section class="b3c-box" aria-labelledby="digest-children-summary-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="digest-children-summary-title">Effective weekly digest summary by child</h2>
                        <span class="b3c-box__meta b3c-num">${students.size()} eligible ${students.size() == 1 ? "child" : "children"}</span>
                    </div>
                    <div class="b3c-box__scroll">
                        <table class="b3c-table b3c-table-wide pt-stack">
                            <caption class="b3c-sr-only">Weekly family digest summary by student</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Student</th>
                                    <th scope="col">Status</th>
                                    <th scope="col">Channel</th>
                                    <th scope="col">Language</th>
                                    <th scope="col">Included sections</th>
                                    <th scope="col">Scope</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (DigestStudentSummary st : students)
                                    <tr>
                                        <td data-label="Student">
                                            <div class="msg-cell-stack">
                                                <strong data-pii-blur>${st.displayName()}</strong>
                                                <span class="msg-cell-sub">Grade <span class="b3c-num">${st.gradeLevel()}</span> · ${st.schoolName()}</span>
                                            </div>
                                        </td>
                                        <td data-label="Status">
                                            <span class="msg-tag ${st.effectivePreference().enabled() ? "msg-tag--open" : "msg-tag--archived"}">
                                                ${st.effectivePreference().enabled() ? "Enabled" : "Paused"}
                                            </span>
                                        </td>
                                        <td data-label="Channel">${PortalMessagingModels.deliveryChannelLabel(st.effectivePreference().deliveryChannel())}</td>
                                        <td data-label="Language">
                                            <span class="msg-tag msg-tag--lang">${PortalMessagingModels.languageLabel(st.effectivePreference().preferredLanguage())}</span>
                                        </td>
                                        <td data-label="Included sections">
                                            <div class="msg-badge-row">
                                                @if (st.effectivePreference().includeGrades())
                                                    <span class="msg-tag msg-tag--portal">Grades</span>
                                                @endif
                                                @if (st.effectivePreference().includeAttendance())
                                                    <span class="msg-tag msg-tag--portal">Attendance</span>
                                                @endif
                                                @if (st.effectivePreference().includeBalances())
                                                    <span class="msg-tag msg-tag--portal">Balances</span>
                                                @endif
                                                @if (!st.effectivePreference().includeGrades() && !st.effectivePreference().includeAttendance() && !st.effectivePreference().includeBalances())
                                                    <span class="b3c-quiet">None selected</span>
                                                @endif
                                            </div>
                                        </td>
                                        <td data-label="Scope" class="b3c-table-wide__actions">
                                            <a class="app-button app-button--standard" href="/portal/digest-preferences?studentId=${st.studentId()}">
                                                ${st.hasStudentOverride() ? "Edit custom" : "Customize"}
                                            </a>
                                        </td>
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