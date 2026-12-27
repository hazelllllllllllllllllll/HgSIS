@import java.util.List
@import org.hydrogen.domain.comms.CommsModels.CommsGroupView
@import org.hydrogen.domain.comms.CommsModels.ComposerOption
@import org.hydrogen.domain.enrollment.SchoolOption
@param String districtName
@param String schoolName
@param boolean privacyBlurred
@param String currentPath
@param List<SchoolOption> schools
@param List<CommsGroupView> groups
@param List<ComposerOption> sections
@param List<ComposerOption> formTemplates
@param boolean canUseUrgentOverride = false
@param Long selectedSchoolId = null
@param Long selectedGroupId = null
@param String defaultPostKind = "announcement"
@param String defaultAudienceKind = "school"
@param String error = null

@template.layout.b3c_shell(
    pageTitle = "New Communications Post",
    heading = "Compose Post",
    districtName = districtName,
    schoolName = schoolName,
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Communications Hub",
    stepper = @`<span class="b3c-list-meta">Unified composer · Smart 6 PM Digest, RSVPs, Volunteer Sign-Ups, Polls &amp; Form Notices</span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/comms">
            @template.layout.icon(name = "arrow_back")
            <span>Back to Feed</span>
        </a>
    `,
    pivots = @`
        @template.layout.pivot(label = "Feed", href = "/comms")
        @template.layout.pivot(label = "Custom Groups", href = "/comms/groups")
        @template.layout.pivot(label = "Reachability Radar", href = "/comms/reachability")
    `,
    extraCss = "/css/comms-hub.css",
    main = @`
        <div class="cm-page">
            @if (error != null && !error.isBlank())
                <div class="cm-banner cm-banner--error" role="alert">
                    @template.layout.icon(name = "warning")
                    <span>${error}</span>
                </div>
            @endif

            <section class="b3c-box" aria-labelledby="cm-compose-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cm-compose-title">Post Details &amp; Audience</h2>
                    <span class="b3c-box__meta">Custody / no-contact links and SMS opt-outs are automatically enforced</span>
                </div>

                <form method="post" action="/comms" class="cm-form" data-comms-composer="true">
                    @template.layout.csrf()

                    <div class="cm-form-grid cm-form-grid--2">
                        <div class="cm-field">
                            <label class="cm-field__label" for="cm-post-kind">Post Type</label>
                            <select class="cm-select" id="cm-post-kind" name="postKind" data-cm-post-kind="true" required>
                                <option value="announcement" selected="${"announcement".equals(defaultPostKind)}">Announcement</option>
                                <option value="rsvp" selected="${"rsvp".equals(defaultPostKind)}">RSVP Event</option>
                                <option value="signup" selected="${"signup".equals(defaultPostKind)}">Volunteer &amp; Supply Sign-Up</option>
                                <option value="poll" selected="${"poll".equals(defaultPostKind)}">Family Poll</option>
                                <option value="form_notice" selected="${"form_notice".equals(defaultPostKind)}">Permission Slip / Digital Form</option>
                                @if (canUseUrgentOverride)
                                    <option value="urgent" selected="${"urgent".equals(defaultPostKind)}">Urgent Alert (Instant Override)</option>
                                @endif
                            </select>
                        </div>

                        <div class="cm-field">
                            <label class="cm-field__label" for="cm-audience-kind">Audience Scope</label>
                            <select class="cm-select" id="cm-audience-kind" name="audienceKind" data-cm-audience-kind="true" required>
                                <option value="school" selected="${"school".equals(defaultAudienceKind)}">School-wide</option>
                                <option value="grade" selected="${"grade".equals(defaultAudienceKind)}">Grade Level</option>
                                <option value="section" selected="${"section".equals(defaultAudienceKind)}">Class Section</option>
                                <option value="group" selected="${"group".equals(defaultAudienceKind)}">Custom Group</option>
                                <option value="district" selected="${"district".equals(defaultAudienceKind)}">All Schools (District-wide)</option>
                            </select>
                        </div>
                    </div>

                    <div class="cm-form-grid">
                        <div class="cm-field" data-cm-audience-field="school">
                            <label class="cm-field__label" for="cm-school-id">School</label>
                            <select class="cm-select" id="cm-school-id" name="schoolId">
                                <option value="">Choose school</option>
                                @for (var sc : schools)
                                    <option value="${sc.id()}" selected="${selectedSchoolId != null && selectedSchoolId.longValue() == sc.id()}">${sc.name()}</option>
                                @endfor
                            </select>
                        </div>

                        <div class="cm-field" data-cm-audience-field="grade">
                            <label class="cm-field__label" for="cm-audience-grade">Grade Level</label>
                            <input class="cm-input" id="cm-audience-grade" type="text" name="audienceGrade" maxlength="16" placeholder="e.g. K, 5, 9, 11">
                        </div>

                        <div class="cm-field" data-cm-audience-field="section">
                            <label class="cm-field__label" for="cm-section-id">Class Section</label>
                            <select class="cm-select" id="cm-section-id" name="sectionId">
                                <option value="">Choose class section</option>
                                @for (var sec : sections)
                                    <option value="${sec.id()}">${sec.label()} — ${sec.meta()}</option>
                                @endfor
                            </select>
                        </div>

                        <div class="cm-field" data-cm-audience-field="group">
                            <label class="cm-field__label" for="cm-group-id">Custom Group</label>
                            <select class="cm-select" id="cm-group-id" name="groupId">
                                <option value="">Choose custom group</option>
                                @for (var g : groups)
                                    <option value="${g.id()}" selected="${selectedGroupId != null && selectedGroupId.longValue() == g.id()}">${g.name()} (${g.groupTypeLabel()} · ${g.memberCount()} members)</option>
                                @endfor
                            </select>
                        </div>
                    </div>

                    <div class="cm-field">
                        <label class="cm-field__label" for="cm-title">Headline</label>
                        <input class="cm-input" id="cm-title" type="text" name="title" required maxlength="200" placeholder="Clear, scannable headline for families">
                    </div>

                    <div class="cm-field">
                        <label class="cm-field__label" for="cm-body">Message Body</label>
                        <textarea class="cm-textarea" id="cm-body" name="bodyText" required maxlength="12000" rows="6" placeholder="Write the full message. Families receive a zero-login magic link to respond directly."></textarea>
                    </div>

                    <!-- RSVP Event Fields -->
                    <section class="cm-subpanel" data-cm-panel="rsvp" aria-labelledby="cm-rsvp-heading">
                        <h3 class="cm-subpanel__title" id="cm-rsvp-heading">RSVP Event Schedule</h3>
                        <div class="cm-form-grid cm-form-grid--2">
                            <div class="cm-field">
                                <label class="cm-field__label" for="cm-event-starts">Event Date &amp; Start Time</label>
                                <input class="cm-input" id="cm-event-starts" type="datetime-local" name="eventStartsAt">
                            </div>
                            <div class="cm-field">
                                <label class="cm-field__label" for="cm-event-location">Location</label>
                                <input class="cm-input" id="cm-event-location" type="text" name="eventLocation" maxlength="200" placeholder="e.g. Auditorium, Room 204, or Main Gym">
                            </div>
                        </div>
                    </section>

                    <!-- Volunteer & Supply Sign-Up Builder -->
                    <section class="cm-subpanel" data-cm-panel="signup" aria-labelledby="cm-signup-heading">
                        <h3 class="cm-subpanel__title" id="cm-signup-heading">Volunteer Slots &amp; Classroom Supplies</h3>
                        <p class="cm-hint">Each slot enforces atomic capacity so families can never overbook a volunteer shift or supply count.</p>
                        <div class="cm-item-rows" data-cm-rows="signup">
                            <div class="cm-item-row" data-cm-item-row="signup">
                                <div class="cm-field">
                                    <label class="cm-field__label" for="cm-signup-kind-1">Slot type</label>
                                    <select class="cm-select" id="cm-signup-kind-1" name="itemKind">
                                        <option value="volunteer_slot">Volunteer slot</option>
                                        <option value="supply_item">Supply item</option>
                                    </select>
                                </div>
                                <div class="cm-field">
                                    <label class="cm-field__label" for="cm-signup-label-1">Slot or supply label</label>
                                    <input class="cm-input" id="cm-signup-label-1" type="text" name="itemLabel" maxlength="160" placeholder="e.g. Morning Chaperone (8:30-11:30 AM)">
                                </div>
                                <div class="cm-field">
                                    <label class="cm-field__label" for="cm-signup-detail-1">Details (optional)</label>
                                    <input class="cm-input" id="cm-signup-detail-1" type="text" name="itemDetail" maxlength="300" placeholder="Meet at front desk">
                                </div>
                                <div class="cm-field">
                                    <label class="cm-field__label" for="cm-signup-qty-1">Qty needed</label>
                                    <input class="cm-input b3c-num" id="cm-signup-qty-1" type="number" name="itemQty" min="1" max="500" value="3">
                                </div>
                                <button type="button" class="app-button app-button--standard" data-cm-remove-row="true">Remove</button>
                            </div>
                            <div class="cm-item-row" data-cm-item-row="signup">
                                <div class="cm-field">
                                    <label class="cm-field__label" for="cm-signup-kind-2">Slot type</label>
                                    <select class="cm-select" id="cm-signup-kind-2" name="itemKind">
                                        <option value="volunteer_slot">Volunteer slot</option>
                                        <option value="supply_item" selected>Supply item</option>
                                    </select>
                                </div>
                                <div class="cm-field">
                                    <label class="cm-field__label" for="cm-signup-label-2">Slot or supply label</label>
                                    <input class="cm-input" id="cm-signup-label-2" type="text" name="itemLabel" maxlength="160" placeholder="e.g. Box of tissues or bottled water">
                                </div>
                                <div class="cm-field">
                                    <label class="cm-field__label" for="cm-signup-detail-2">Details (optional)</label>
                                    <input class="cm-input" id="cm-signup-detail-2" type="text" name="itemDetail" maxlength="300" placeholder="Drop off by Friday">
                                </div>
                                <div class="cm-field">
                                    <label class="cm-field__label" for="cm-signup-qty-2">Qty needed</label>
                                    <input class="cm-input b3c-num" id="cm-signup-qty-2" type="number" name="itemQty" min="1" max="500" value="4">
                                </div>
                                <button type="button" class="app-button app-button--standard" data-cm-remove-row="true">Remove</button>
                            </div>
                        </div>
                        <div class="cm-actions">
                            <button type="button" class="app-button app-button--standard" data-cm-add-row="signup">
                                @template.layout.icon(name = "playlist_add")
                                <span>Add Slot / Supply</span>
                            </button>
                        </div>
                    </section>

                    <!-- Family Poll Choices Builder -->
                    <section class="cm-subpanel" data-cm-panel="poll" aria-labelledby="cm-poll-heading">
                        <h3 class="cm-subpanel__title" id="cm-poll-heading">Poll Choices</h3>
                        <p class="cm-hint">Families tap one option from the portal or magic link to record their vote.</p>
                        <div class="cm-item-rows" data-cm-rows="poll">
                            <div class="cm-item-row cm-item-row--poll" data-cm-item-row="poll">
                                <input type="hidden" name="itemKind" value="poll_option">
                                <input type="hidden" name="itemQty" value="1">
                                <div class="cm-field">
                                    <label class="cm-field__label" for="cm-poll-label-1">Poll choice</label>
                                    <input class="cm-input" id="cm-poll-label-1" type="text" name="itemLabel" maxlength="160" placeholder="Choice #1">
                                </div>
                                <div class="cm-field">
                                    <label class="cm-field__label" for="cm-poll-detail-1">Extra detail (optional)</label>
                                    <input class="cm-input" id="cm-poll-detail-1" type="text" name="itemDetail" maxlength="300" placeholder="Optional description">
                                </div>
                                <button type="button" class="app-button app-button--standard" data-cm-remove-row="true">Remove</button>
                            </div>
                            <div class="cm-item-row cm-item-row--poll" data-cm-item-row="poll">
                                <input type="hidden" name="itemKind" value="poll_option">
                                <input type="hidden" name="itemQty" value="1">
                                <div class="cm-field">
                                    <label class="cm-field__label" for="cm-poll-label-2">Poll choice</label>
                                    <input class="cm-input" id="cm-poll-label-2" type="text" name="itemLabel" maxlength="160" placeholder="Choice #2">
                                </div>
                                <div class="cm-field">
                                    <label class="cm-field__label" for="cm-poll-detail-2">Extra detail (optional)</label>
                                    <input class="cm-input" id="cm-poll-detail-2" type="text" name="itemDetail" maxlength="300" placeholder="Optional description">
                                </div>
                                <button type="button" class="app-button app-button--standard" data-cm-remove-row="true">Remove</button>
                            </div>
                        </div>
                        <div class="cm-actions">
                            <button type="button" class="app-button app-button--standard" data-cm-add-row="poll">
                                @template.layout.icon(name = "add")
                                <span>Add Poll Choice</span>
                            </button>
                        </div>
                    </section>

                    <!-- Digital Form Notice Picker -->
                    <section class="cm-subpanel" data-cm-panel="form_notice" aria-labelledby="cm-form-notice-heading">
                        <h3 class="cm-subpanel__title" id="cm-form-notice-heading">Linked Permission Slip / Digital Form</h3>
                        <div class="cm-field">
                            <label class="cm-field__label" for="cm-form-template-id">Digital Form Template</label>
                            <select class="cm-select" id="cm-form-template-id" name="formTemplateId">
                                <option value="">Choose digital form template</option>
                                @for (var ft : formTemplates)
                                    <option value="${ft.id()}">${ft.label()} (${ft.meta()})</option>
                                @endfor
                            </select>
                        </div>
                    </section>

                    <!-- Optional Response Deadline (shared by RSVP, Sign-Up, Poll, Form Notice) -->
                    <div class="cm-field" data-cm-panel="response_due">
                        <label class="cm-field__label" for="cm-response-due">Response Due Date &amp; Time (optional)</label>
                        <input class="cm-input" id="cm-response-due" type="datetime-local" name="responseDueAt">
                    </div>

                    <!-- Delivery Mode & Channels -->
                    <div class="cm-form-grid cm-form-grid--2">
                        <div class="cm-field">
                            <label class="cm-field__label" for="cm-delivery-mode">Delivery Timing</label>
                            <select class="cm-select" id="cm-delivery-mode" name="deliveryMode" data-cm-delivery-mode="true">
                                <option value="smart_digest" selected>6:00 PM Daily Smart Digest (Recommended)</option>
                                <option value="instant">Instant Delivery</option>
                                @if (canUseUrgentOverride)
                                    <option value="urgent_override">Urgent Override (Bypass Digest &amp; Quiet Hours)</option>
                                @endif
                            </select>
                        </div>

                        <div class="cm-field">
                            <span class="cm-field__label">Delivery Channels</span>
                            <div class="cm-checks">
                                <label class="cm-check">
                                    <input type="checkbox" name="channels" value="portal" checked>
                                    <span>Family Portal</span>
                                </label>
                                <label class="cm-check">
                                    <input type="checkbox" name="channels" value="email" checked>
                                    <span>Email</span>
                                </label>
                                <label class="cm-check">
                                    <input type="checkbox" name="channels" value="sms" checked>
                                    <span>SMS</span>
                                </label>
                                <label class="cm-check">
                                    <input type="checkbox" name="channels" value="voice">
                                    <span>Voice</span>
                                </label>
                            </div>
                        </div>
                    </div>

                    <div class="cm-checks">
                        <label class="cm-check">
                            <input type="checkbox" name="pinned" value="true">
                            <span>Pin this post to the top of the feed</span>
                        </label>
                    </div>

                    @if (canUseUrgentOverride)
                        <section class="cm-subpanel cm-subpanel--urgent" data-cm-panel="urgent" aria-labelledby="cm-urgent-heading">
                            <h3 class="cm-subpanel__title" id="cm-urgent-heading">Urgent Override &amp; Hallway TV Takeover</h3>
                            <p class="cm-hint">Urgent Override bypasses the 6:00 PM Smart Digest and quiet hours across selected channels. Carrier SMS STOP opt-outs are always respected.</p>
                            <label class="cm-check cm-check--urgent">
                                <input type="checkbox" name="triggerTvTakeover" value="true">
                                <span>Also trigger 1-click Hallway TV Signage Emergency Takeover on targeted school displays</span>
                            </label>
                        </section>
                    @endif

                    <div class="cm-actions cm-actions--end">
                        <a class="app-button app-button--standard" href="/comms">Cancel</a>
                        <button type="submit" class="app-button app-button--main">
                            @template.layout.icon(name = "send")
                            <span>Publish Post</span>
                        </button>
                    </div>
                </form>
            </section>
        </div>
        <script src="${org.hydrogen.web.ui.AssetManifest.url("/js/comms-hub.js")}" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
    `
)
