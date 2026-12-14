@import java.util.List
@import org.hydrogen.domain.enrollment.SchoolOption
@import org.hydrogen.domain.outreach.BroadcastPreview
@import org.hydrogen.domain.outreach.OutreachChannel
@import org.hydrogen.domain.outreach.OutreachSectionOption
@import org.hydrogen.web.students.FormState
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> accessibleSchools
@param boolean allowsDistrictWide
@param boolean canSendEmergency
@param List<String> gradeLevels
@param List<OutreachSectionOption> sections
@param String quietHoursLabel
@param BroadcastPreview preview
@param FormState form
<%-- The compose page: To, Send by, Subject, Message and Category in a label column, the quiet-hours rule stated
     with the message, and a grey send bar with the one main button. Every field name and the two intents (send,
     preview) are unchanged. The emergency box only exists for a person who may send one. --%>
@template.layout.b3c_shell(
    pageTitle = "Compose Broadcast",
    heading = "New broadcast",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Outreach",
    stepper = @`<span class="b3c-list-meta">Quiet hours: ${quietHoursLabel}</span>`,
    headerActions = @`<a class="app-button app-button--standard" href="/outreach">Back to broadcast console</a>`,
    pivots = @`
        @template.layout.pivot(label = "Broadcasts", href = "/outreach")
        @template.layout.pivot(label = "Compose", href = "/outreach/new", current = true)
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/outreach.css">
        <div class="outreach-page">
            @template.students.problems(form = form)

            @if(preview != null)
                <section aria-labelledby="preview-title">
                    <div class="b3c-box__head"><h2 class="b3c-box__title" id="preview-title">Audience &amp; Compliance Preview</h2><span class="b3c-box__meta">${preview.priority().label()} broadcast</span></div>
                    <dl class="outreach-kpis">
                        <div><dt>In-Scope Students</dt><dd class="b3c-num">${preview.matchedStudents()}</dd></div>
                        <div><dt>Eligible Guardians</dt><dd class="b3c-num">${preview.reachableGuardians()}</dd></div>
                        <div><dt>Excluded (Custody / Notifications Off)</dt><dd class="b3c-num">${preview.excludedRestrictedGuardians()}</dd></div>
                        <div><dt>Queued Deliveries</dt><dd class="b3c-num">${preview.totalQueued()}</dd></div>
                        <div><dt>Suppressed (Opt-Out)</dt><dd class="b3c-num">${preview.totalSuppressedOptOut()}</dd></div>
                        <div><dt>Suppressed (Carrier SMS STOP)</dt><dd class="b3c-num">${preview.totalSuppressedCarrierStop()}</dd></div>
                        <div><dt>Suppressed (Quiet Hours)</dt><dd class="b3c-num">${preview.totalSuppressedQuietHours()}</dd></div>
                    </dl>
                </section>
            @endif

            <div class="b3c-cols outreach-cols">
                <section class="b3c-box" aria-labelledby="details-title">
                    <div class="b3c-box__head"><h2 class="b3c-box__title" id="details-title">Broadcast details</h2><span class="b3c-box__meta">SMS STOP is always respected on every category</span></div>
                    <form method="post" action="/outreach">
                        @template.layout.csrf()
                        <div class="outreach-compose">
                            <span class="outreach-compose__l">To</span>
                            <div class="outreach-compose__fields">
                                <div>
                                    <label for="ob-school">Target school @if(!allowsDistrictWide)<span class="sx-req">(required)</span>@endif</label>
                                    <select id="ob-school" name="schoolId" required="${!allowsDistrictWide}">
                                        @if(allowsDistrictWide)
                                            <option value="">All district schools</option>
                                        @elseif(accessibleSchools.size() > 1)
                                            <option value="">Choose assigned school</option>
                                        @endif
                                        @for (var school : accessibleSchools)
                                            <option value="${school.id()}" selected="${form.is("schoolId", Long.toString(school.id()))}">${school.name()}</option>
                                        @endfor
                                    </select>
                                </div>
                                <div>
                                    <label for="ob-grade">Grade level filter</label>
                                    <select id="ob-grade" name="gradeLevel">
                                        <option value="">All grade levels</option>
                                        @for (var grade : gradeLevels)
                                            <option value="${grade}" selected="${form.is("gradeLevel", grade)}">Grade ${grade}</option>
                                        @endfor
                                    </select>
                                </div>
                                <div>
                                    <label for="ob-section">Section filter</label>
                                    <select id="ob-section" name="sectionId">
                                        <option value="">All sections</option>
                                        @for (var sec : sections)
                                            <option value="${sec.id()}" selected="${form.is("sectionId", Long.toString(sec.id()))}">${sec.schoolName()} · ${sec.label()}</option>
                                        @endfor
                                    </select>
                                </div>
                            </div>

                            <span class="outreach-compose__l">Send by</span>
                            <div>
                                <div class="outreach-checks">
                                    <label class="outreach-check" for="ob-ch-sms">
                                        <input id="ob-ch-sms" type="checkbox" name="channels" value="sms" checked="${form.on("channel_sms") || form.is("channels", "sms")}">
                                        SMS
                                    </label>
                                    <label class="outreach-check" for="ob-ch-voice">
                                        <input id="ob-ch-voice" type="checkbox" name="channels" value="voice" checked="${form.on("channel_voice") || form.is("channels", "voice")}">
                                        Voice callout
                                    </label>
                                    <label class="outreach-check" for="ob-ch-email">
                                        <input id="ob-ch-email" type="checkbox" name="channels" value="email" checked="${form.on("channel_email") || form.is("channels", "email")}">
                                        Email
                                    </label>
                                </div>
                                <p class="outreach-hint">Choose one or more channels.</p>
                            </div>

                            <label for="ob-title">Subject <span class="sx-req">(required)</span></label>
                            <input id="ob-title" name="title" value="${form.v("title")}" maxlength="200" required autocomplete="off">

                            <label for="ob-body">Message <span class="sx-req">(required)</span></label>
                            <div>
                                <textarea id="ob-body" name="bodyText" rows="5" required>${form.v("bodyText")}</textarea>
                                <p class="outreach-hint">Also the script a voice callout reads. Non-emergency SMS and voice deliveries during quiet hours (${quietHoursLabel}) are automatically suppressed.</p>
                            </div>

                            <label for="ob-priority">Category <span class="sx-req">(required)</span></label>
                            <select id="ob-priority" name="priority">
                                <option value="routine" selected="${!form.is("priority", "emergency")}">Standard (respects opt-outs &amp; quiet hours)</option>
                                @if(canSendEmergency)
                                    <option value="emergency" selected="${form.is("priority", "emergency")}">Emergency (voice/email override; SMS STOP still respected)</option>
                                @endif
                            </select>
                        </div>

                        <div class="outreach-sendbar">
                            <span>Check the audience first: preview shows who is reached and who is left out.</span>
                            <span class="outreach-sendbar__actions">
                                <a class="app-button app-button--standard" href="/outreach">Cancel</a>
                                <button type="submit" name="intent" value="preview" class="app-button app-button--standard" formnovalidate>Preview Recipient Counts</button>
                                <button type="submit" name="intent" value="send" class="app-button app-button--main">@template.layout.icon(name = "send")Launch Broadcast</button>
                            </span>
                        </div>
                    </form>
                </section>

                <aside class="outreach-stack" aria-label="Rules">
                    @if(canSendEmergency)
                        <section class="b3c-box outreach-emergency" aria-labelledby="emergency-title">
                            <div class="b3c-box__head"><h2 class="b3c-box__title" id="emergency-title">Emergency broadcast</h2></div>
                            <p>Pick the Emergency category to override quiet hours for voice and email. A guardian who replied STOP to a text is never texted.</p>
                        </section>
                    @endif
                    <section class="b3c-box" aria-labelledby="rules-title">
                        <div class="b3c-box__head"><h2 class="b3c-box__title" id="rules-title">Compliance rules</h2></div>
                        <ul class="outreach-rules">
                            <li>Custody-restricted guardians are excluded</li>
                            <li>Guardians with notifications disabled are excluded</li>
                            <li>SMS carrier STOP is never overridden</li>
                        </ul>
                    </section>
                </aside>
            </div>
        </div>
    `
)
