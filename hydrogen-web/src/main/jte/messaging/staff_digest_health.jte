@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.messaging.MessagingModels.DigestHealthSummary
@import org.hydrogen.domain.messaging.MessagingModels.MessagingLanguage
@import org.hydrogen.domain.messaging.MessagingModels.MessagingPermissions
@import org.hydrogen.domain.messaging.MessagingModels.RenderedWeeklyDigest
@import org.hydrogen.web.messaging.StaffMessagingModels
@import org.hydrogen.web.messaging.StaffMessagingModels.DigestPreviewTarget
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param Long selectedSchoolId = null
@param String weekEndingIso
@param MessagingPermissions permissions
@param DigestHealthSummary health
@param List<DigestPreviewTarget> previewTargets
@param Long previewStudentId = null
@param Long previewGuardianId = null
@param String previewLanguageCode = ""
@param RenderedWeeklyDigest renderedPreview = null
@param String notice = null
@param String error = null
!{String schoolQuery = selectedSchoolId != null ? "?schoolId=" + selectedSchoolId : "";}
@template.layout.b3c_shell(
    pageTitle = "Weekly Digest Health",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Messages",
    heading = "Weekly family digests",
    stepper = @`<span class="b3c-list-meta">We deliver Friday academic, attendance, and balance summaries without stigma · week ending <b class="b3c-num">${StaffMessagingModels.formatDate(health.weekEndingDate())}</b></span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/messages${schoolQuery}">Back to inbox</a>`,
    pivots = @`
        @template.layout.pivot(label = "Inbox", href = "/messages" + schoolQuery, current = false)
        @if (permissions.canUse() || permissions.canManage())
            @template.layout.pivot(label = "New message", href = "/messages/new" + schoolQuery, current = false)
        @endif
        @template.layout.pivot(label = "Weekly digests", href = "/messages/digests" + schoolQuery, current = true)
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

            <dl class="b3c-figures" aria-label="Weekly digest run summary">
                <div class="msg-fig--ok">
                    <dt>Sent digests</dt>
                    <dd class="b3c-num">${health.sentCount()}</dd>
                    <dd class="msg-fig__sub">Of <span class="b3c-num">${health.totalRuns()}</span> logged runs</dd>
                </div>
                <div class="msg-fig--neutral">
                    <dt>Opted out</dt>
                    <dd class="b3c-num">${health.skippedOptedOutCount()}</dd>
                    <dd class="msg-fig__sub">Honored family preferences</dd>
                </div>
                <div class="msg-fig--indigo">
                    <dt>Privacy suppressed</dt>
                    <dd class="b3c-num">${health.suppressedFerpaCount() + health.suppressedCustodyCount()}</dd>
                    <dd class="msg-fig__sub"><span class="b3c-num">${health.suppressedFerpaCount()}</span> FERPA 18+ · <span class="b3c-num">${health.suppressedCustodyCount()}</span> custody</dd>
                </div>
                <div class="${StaffMessagingModels.digestAlertTileClass(health)}">
                    <dt>Quiet hours / failed</dt>
                    <dd class="b3c-num">${health.suppressedQuietHoursCount() + health.failedCount()}</dd>
                    <dd class="msg-fig__sub"><span class="b3c-num">${health.suppressedQuietHoursCount()}</span> deferred · <span class="b3c-num">${health.failedCount()}</span> failed</dd>
                </div>
            </dl>

            <form class="b3c-filter" method="get" action="/messages/digests">
                @if (schools.size() > 1)
                    <div class="app-field msg-filter-field">
                        <label class="app-field__label" for="msg-digest-school">Building</label>
                        <select class="app-field__select" id="msg-digest-school" name="schoolId">
                            <option value="">All authorized buildings</option>
                            @for (var sc : schools)
                                <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId == sc.id()}">${sc.name()}</option>
                            @endfor
                        </select>
                    </div>
                @endif

                <div class="app-field msg-filter-field">
                    <label class="app-field__label" for="msg-digest-week">Week ending Friday</label>
                    <input class="app-field__input" id="msg-digest-week" type="date" name="weekEnding" value="${weekEndingIso}">
                </div>

                <div class="msg-filter-actions">
                    <button type="submit" class="app-button app-button--standard">Load digest runs</button>
                </div>
            </form>

            <section class="b3c-box" aria-labelledby="msg-digest-preview-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="msg-digest-preview-title">Preview a multilingual weekly digest</h2>
                    <span class="b3c-box__meta">Live privacy-checked sample</span>
                </div>
                <p class="b3c-quiet">Choose a reachable student and guardian to preview the Friday digest in English, Spanish, Arabic (RTL), or Bengali before delivery.</p>

                @if (previewTargets.isEmpty())
                    <p class="b3c-box__empty">No contactable guardians are available in the selected scope for preview.</p>
                @else
                    <form class="msg-form-grid msg-form-grid--three" method="get" action="/messages/digests">
                        @if (selectedSchoolId != null)
                            <input type="hidden" name="schoolId" value="${selectedSchoolId}">
                        @endif
                        <input type="hidden" name="weekEnding" value="${weekEndingIso}">

                        <div class="app-field">
                            <label class="app-field__label" for="msg-preview-pair">Student &amp; guardian</label>
                            <select class="app-field__select" id="msg-preview-pair" name="previewPair" data-pii-blur required>
                                <option value="">Select a pair to preview</option>
                                @for (var target : previewTargets)
                                    <option value="${target.studentId()}:${target.guardianId()}"
                                            selected="${previewStudentId != null && previewGuardianId != null && previewStudentId == target.studentId() && previewGuardianId == target.guardianId()}">
                                        ${target.studentName()} — ${target.guardianName()} (${target.language().code().toUpperCase()})
                                    </option>
                                @endfor
                            </select>
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="msg-preview-lang">Preview language</label>
                            <select class="app-field__select" id="msg-preview-lang" name="previewLang">
                                <option value="" selected="${previewLanguageCode == null || previewLanguageCode.isBlank()}">Guardian preferred language</option>
                                @for (var lang : MessagingLanguage.values())
                                    <option value="${lang.code()}" selected="${lang.code().equals(previewLanguageCode)}">${StaffMessagingModels.languageLabel(lang)}</option>
                                @endfor
                            </select>
                        </div>

                        <div class="msg-form-actions">
                            <button type="submit" class="app-button app-button--main">Render digest preview</button>
                        </div>
                    </form>
                @endif

                @if (renderedPreview != null)
                    <div class="msg-digest-preview" dir="${renderedPreview.direction()}" lang="${renderedPreview.language().code()}">
                        <div class="msg-badge-row">
                            <span class="msg-tag msg-tag--lang">${StaffMessagingModels.languageLabel(renderedPreview.language())}</span>
                            @if (renderedPreview.language().isRtl())
                                <span class="msg-tag msg-tag--translated">RTL layout</span>
                            @endif
                        </div>
                        <p class="msg-digest-preview__subject" data-pii-blur>${renderedPreview.subject()}</p>
                        <pre class="msg-digest-preview__body" data-pii-blur>${renderedPreview.textBody()}</pre>
                    </div>
                @endif
            </section>

            <section class="b3c-box b3c-box--flush" aria-labelledby="msg-digest-runs-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="msg-digest-runs-title">Append-only digest run ledger</h2>
                    <span class="b3c-box__meta"><span class="b3c-num">${health.recentRuns().size()}</span> rows · SHA-256 recipient hashes only</span>
                </div>
                @if (health.recentRuns().isEmpty())
                    <p class="b3c-box__empty">We have not recorded any weekly digest runs for week ending ${StaffMessagingModels.formatDate(health.weekEndingDate())} yet.</p>
                @else
                    <div class="b3c-box__scroll" tabindex="0" role="region" aria-label="Weekly digest run ledger">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Idempotent weekly digest delivery runs with hashed recipients and summary counts</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Recorded</th>
                                    <th scope="col">Building</th>
                                    <th scope="col">Channel &amp; language</th>
                                    <th scope="col">Recipient hash</th>
                                    <th scope="col">Summary counts</th>
                                    <th scope="col">Status</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (var run : health.recentRuns())
                                    <tr>
                                        <td class="b3c-num">${StaffMessagingModels.formatDateTime(run.createdAt())}</td>
                                        <td>${run.schoolName()}</td>
                                        <td>
                                            <div class="msg-badge-row">
                                                <span class="msg-tag">${StaffMessagingModels.digestChannelLabel(run.channel())}</span>
                                                <span class="msg-tag msg-tag--lang">${run.language().displayName()}</span>
                                            </div>
                                        </td>
                                        <td class="b3c-num">${StaffMessagingModels.shortHash(run.recipientHashSha256())}</td>
                                        <td class="b3c-num">
                                            ${run.summaryCounts().missingCount()} missing · ${run.summaryCounts().absencesCount()} absences${run.summaryCounts().hasBalanceDue() ? " · balance due" : ""}
                                        </td>
                                        <td>
                                            <span class="${StaffMessagingModels.digestStatusTagClass(run.status())}">
                                                ${StaffMessagingModels.digestStatusLabel(run.status())}
                                            </span>
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>
        </div>
    `
)
