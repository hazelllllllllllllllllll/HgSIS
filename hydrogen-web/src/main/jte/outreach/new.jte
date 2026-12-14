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
@template.layout.b3c_shell(
    pageTitle = "Compose Broadcast",
    heading = "Compose Broadcast",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Outreach",
    stepper = @`<span class="b3c-list-meta">Quiet hours: ${quietHoursLabel}</span>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item" href="/outreach">Broadcast Console</a></li>
            <li><a class="b3c-tree-item is-active" href="/outreach/new" aria-current="page">Compose Broadcast</a></li>
        </ul>
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <div class="sx-page">
            @template.students.problems(form = form)

            @if(preview != null)
                <div class="b3c-sec-head">
                    <span>@template.layout.icon(name = "fact_check")Audience &amp; Compliance Preview</span>
                    <span class="b3c-sec-meta">${preview.priority().label()} broadcast</span>
                </div>
                <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <caption class="b3c-sr-only">Previewed broadcast recipient counts</caption>
                        <thead>
                            <tr>
                                <th scope="col">In-Scope Students</th>
                                <th scope="col">Eligible Guardians</th>
                                <th scope="col">Excluded (Custody / Notifications Off)</th>
                                <th scope="col">Queued Deliveries</th>
                                <th scope="col">Suppressed (Opt-Out)</th>
                                <th scope="col">Suppressed (Carrier SMS STOP)</th>
                                <th scope="col">Suppressed (Quiet Hours)</th>
                            </tr>
                        </thead>
                        <tbody>
                            <tr>
                                <td class="b3c-num">${preview.matchedStudents()}</td>
                                <td class="b3c-num">${preview.reachableGuardians()}</td>
                                <td class="b3c-num">${preview.excludedRestrictedGuardians()}</td>
                                <td class="b3c-num">${preview.totalQueued()}</td>
                                <td class="b3c-num">${preview.totalSuppressedOptOut()}</td>
                                <td class="b3c-num">${preview.totalSuppressedCarrierStop()}</td>
                                <td class="b3c-num">${preview.totalSuppressedQuietHours()}</td>
                            </tr>
                        </tbody>
                    </table>
                </div>
            @endif

            <div class="b3c-sec-head">
                <span>@template.layout.icon(name = "send")Broadcast Details</span>
                <span class="b3c-sec-meta">SMS STOP is always respected on every category</span>
            </div>

            <form method="post" action="/outreach" class="sx-form">
                @template.layout.csrf()

                <div class="sx-field">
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

                <div class="sx-field">
                    <label for="ob-grade">Grade level filter</label>
                    <select id="ob-grade" name="gradeLevel">
                        <option value="">All grade levels</option>
                        @for (var grade : gradeLevels)
                            <option value="${grade}" selected="${form.is("gradeLevel", grade)}">Grade ${grade}</option>
                        @endfor
                    </select>
                </div>

                <div class="sx-field">
                    <label for="ob-section">Section filter</label>
                    <select id="ob-section" name="sectionId">
                        <option value="">All sections</option>
                        @for (var sec : sections)
                            <option value="${sec.id()}" selected="${form.is("sectionId", Long.toString(sec.id()))}">${sec.schoolName()} · ${sec.label()}</option>
                        @endfor
                    </select>
                </div>

                <div class="sx-field">
                    <label for="ob-priority">Broadcast category <span class="sx-req">(required)</span></label>
                    <select id="ob-priority" name="priority">
                        <option value="routine" selected="${!form.is("priority", "emergency")}">Standard (respects opt-outs &amp; quiet hours)</option>
                        @if(canSendEmergency)
                            <option value="emergency" selected="${form.is("priority", "emergency")}">Emergency (voice/email override; SMS STOP still respected)</option>
                        @endif
                    </select>
                </div>

                <div class="sx-field sx-span">
                    <span class="sx-legend">Delivery channels <span class="sx-req">(choose one or more)</span></span>
                    <div class="sx-actions">
                        <label for="ob-ch-sms">
                            <input id="ob-ch-sms" type="checkbox" name="channels" value="sms" checked="${form.on("channel_sms") || form.is("channels", "sms")}">
                            SMS
                        </label>
                        <label for="ob-ch-voice">
                            <input id="ob-ch-voice" type="checkbox" name="channels" value="voice" checked="${form.on("channel_voice") || form.is("channels", "voice")}">
                            Voice callout
                        </label>
                        <label for="ob-ch-email">
                            <input id="ob-ch-email" type="checkbox" name="channels" value="email" checked="${form.on("channel_email") || form.is("channels", "email")}">
                            Email
                        </label>
                    </div>
                </div>

                <div class="sx-field sx-span">
                    <label for="ob-title">Subject / broadcast title <span class="sx-req">(required)</span></label>
                    <input id="ob-title" name="title" value="${form.v("title")}" maxlength="200" required autocomplete="off">
                </div>

                <div class="sx-field sx-span">
                    <label for="ob-body">Message body &amp; callout script <span class="sx-req">(required)</span></label>
                    <textarea id="ob-body" name="bodyText" rows="5" required>${form.v("bodyText")}</textarea>
                    <span class="sx-hint">Non-emergency SMS and voice deliveries during quiet hours (${quietHoursLabel}) are automatically suppressed.</span>
                </div>

                <div class="sx-actions">
                    <button type="submit" name="intent" value="send" class="sx-button">Launch Broadcast</button>
                    <button type="submit" name="intent" value="preview" class="sx-button sx-button-quiet" formnovalidate>Preview Recipient Counts</button>
                    <a class="sx-button sx-button-quiet" href="/outreach">Cancel</a>
                </div>
            </form>
        </div>
    `,
    rail = @`
        <a class="b3c-act-link" href="/outreach">Back to Broadcast Console</a>
        <h2 class="b3c-act-head">Compliance Rules</h2>
        <ul class="b3c-act-list">
            <li>Custody-restricted guardians are excluded</li>
            <li>Guardians with notifications disabled are excluded</li>
            <li>SMS carrier STOP is never overridden</li>
        </ul>
    `
)
