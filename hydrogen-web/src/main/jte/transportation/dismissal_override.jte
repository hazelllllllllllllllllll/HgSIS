@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.transportation.DailyDismissalModels.OverrideFormView
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param OverrideFormView form
@param boolean canTransportDesk
@param boolean canSync
@param boolean canCompliance
@param Long issuedPassId = null
@param String issuedPassCode = null
@param String notice = null
@param String error = null
@template.layout.b3c_shell(
    pageTitle = "Front Desk dismissal override",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Transportation",
    heading = "Front Desk dismissal override",
    focusMode = true,
    stepper = @`<span class="b3c-list-meta"><b>${schoolName}</b> · <span class="b3c-num">${form.dismissalDate().toString()}</span> · Cutoff <b class="b3c-num">${form.cutoff().cutoffTimeLabel()}</b></span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/dismissal?schoolId=${form.schoolId()}&amp;view=board">Back to live board</a>
    `,
    pivots = @`
        @if (canTransportDesk)
            @template.layout.pivot(label = "Routes", href = "/transportation?tab=routes&schoolId=" + form.schoolId())
            @template.layout.pivot(label = "Changes", href = "/transportation?tab=changes&schoolId=" + form.schoolId())
        @endif
        @if (canSync)
            @template.layout.pivot(label = "Sync", href = "/transportation?tab=sync&schoolId=" + form.schoolId())
        @endif
        @if (canCompliance)
            @template.layout.pivot(label = "Compliance", href = "/transportation?tab=compliance&schoolId=" + form.schoolId())
        @endif
        @template.layout.pivot(label = "Dismissal", href = "/dismissal?schoolId=" + form.schoolId(), current = true)
    `,
    extraCss = "/css/students.css,/css/transportation.css",
    main = @`
        <div class="trn-page trn-touch">
            @if (issuedPassCode != null && !issuedPassCode.isBlank())
                <div class="trn-banner trn-banner--ok" role="status">
                    <div>
                        <p class="trn-banner__title">Bus pass <span class="b3c-num" data-pii-blur="true">${issuedPassCode}</span> issued</p>
                        <p class="trn-banner__text">Valid for today only · present to bus driver upon boarding</p>
                    </div>
                    @if (issuedPassId != null)
                        <a class="app-button app-button--standard" href="/dismissal/passes/${issuedPassId}/pdf" target="_blank">@template.layout.icon(name = "download")Print bus pass (PDF)</a>
                    @endif
                </div>
            @elseif (error != null && !error.isBlank())
                <div class="trn-banner trn-banner--danger" role="alert">
                    <div><p class="trn-banner__title">${error}</p></div>
                </div>
            @elseif (notice != null && !notice.isBlank())
                <div class="trn-banner trn-banner--ok" role="status">
                    <div><p class="trn-banner__title">${notice}</p></div>
                </div>
            @elseif (form.cutoff().pastCutoff())
                <div class="trn-banner trn-banner--warn" role="status">
                    <div>
                        <p class="trn-banner__title">After-cutoff Front Desk override · logged under your name and timestamp</p>
                        <p class="trn-banner__text">Cutoff was <span class="b3c-num">${form.cutoff().cutoffTimeLabel()}</span> · override reason is required</p>
                    </div>
                </div>
            @endif

            <section class="b3c-box" aria-labelledby="trn-ovr-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="trn-ovr-title">Log same-day dismissal change or single-day bus pass</h2>
                    <span class="b3c-box__meta">${schoolName}</span>
                </div>

                @if (form.cutoff().pastCutoff() && !form.canOverrideCutoff())
                    <p class="b3c-box__empty">Your role does not hold after-cutoff override permission for this building.</p>
                @else
                    <form method="post" action="/dismissal/override" class="trn-form-grid" data-trn-override-form>
                        @template.layout.csrf()
                        <input type="hidden" name="schoolId" value="${form.schoolId()}">
                        <input type="hidden" name="exceptionDate" value="${form.dismissalDate().toString()}">

                        <div class="app-field" data-student-picker data-picker-placeholder="Search by student name or Local ID">
                            <label class="app-field__label" for="ovr-student">Student</label>
                            <select class="app-field__select" id="ovr-student" name="studentId" required data-pii-blur="true">
                                <option value="">Choose a student</option>
                                @for (var st : form.students())
                                    <option value="${st.studentId()}">${st.displayName()} · ${st.sisId()} · Gr ${st.gradeLevel() != null ? st.gradeLevel() : "—"}</option>
                                @endfor
                            </select>
                        </div>

                        <div class="app-field">
                            <label class="app-field__label" for="ovr-mode">Dismissal mode</label>
                            <select class="app-field__select" id="ovr-mode" name="targetMode" required data-trn-mode-select>
                                <option value="carline">Car-rider line</option>
                                <option value="parent_pickup">Parent pickup</option>
                                <option value="walker">Walker</option>
                                <option value="aftercare">Aftercare</option>
                                <option value="bus">Single-day bus pass</option>
                            </select>
                        </div>

                        <div class="app-field" data-trn-bus-fields hidden>
                            <label class="app-field__label" for="ovr-route">PM bus route (for bus pass)</label>
                            <select class="app-field__select" id="ovr-route" name="routeId">
                                <option value="">Select PM bus route</option>
                                @for (var r : form.pmRoutes())
                                    <option value="${r.id()}">${r.routeCode()} · Bus ${r.busNumber() != null ? r.busNumber() : "—"} — ${r.routeName()}</option>
                                @endfor
                            </select>
                        </div>

                        <div class="app-field" data-trn-bus-fields hidden>
                            <label class="app-field__label" for="ovr-stop">Approved stop (optional)</label>
                            <select class="app-field__select" id="ovr-stop" name="stopId">
                                <option value="">Default route stop</option>
                                @for (var s : form.stops())
                                    <option value="${s.id()}">#${s.stopSequence()} · ${s.description()}</option>
                                @endfor
                            </select>
                        </div>

                        <div class="app-field trn-form-grid__full" data-trn-pickup-fields>
                            <label class="app-field__label" for="ovr-pickup">Pickup person name (photo ID required if unlisted)</label>
                            <input class="app-field__input" id="ovr-pickup" type="text" name="pickupPersonName"
                                   maxlength="200" placeholder="Authorized guardian or verified pickup adult" data-pii-blur="true">
                        </div>

                        <div class="app-field trn-form-grid__full">
                            <label class="app-field__label" for="ovr-reason">Reason or override note${form.cutoff().pastCutoff() ? " (required after cutoff)" : ""}</label>
                            <textarea class="app-field__input app-field__input--multiline" id="ovr-reason"
                                      name="reasonNote" rows="3" maxlength="500"
                                      required="${form.cutoff().pastCutoff()}"></textarea>
                        </div>

                        <div class="trn-form-actions">
                            <a class="app-button app-button--text" href="/dismissal?schoolId=${form.schoolId()}&amp;view=board">Cancel</a>
                            <button type="submit" class="app-button app-button--main">Approve and apply change</button>
                        </div>
                    </form>
                @endif
            </section>
        </div>
        <script src="/js/student_picker.js" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
        <script src="/js/dismissal_board.js" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
    `
)
