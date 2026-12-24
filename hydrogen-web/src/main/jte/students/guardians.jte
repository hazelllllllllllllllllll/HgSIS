@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.documents.StudentDocumentModels.DocumentSummary
@import org.hydrogen.domain.enrollment.EmergencyContact
@import org.hydrogen.domain.enrollment.GuardianLink
@import org.hydrogen.domain.enrollment.GuardianSummary
@import org.hydrogen.domain.enrollment.Household
@import org.hydrogen.domain.enrollment.LinkedStudent
@import org.hydrogen.domain.ferpa.FerpaComplianceModels.DirectoryInfoUse
@import org.hydrogen.domain.ferpa.FerpaComplianceModels.FerpaDisclosureLogRow
@import org.hydrogen.domain.ferpa.FerpaComplianceModels.StudentDirectoryOptOutState
@import org.hydrogen.domain.ferpa.FerpaComplianceService
@import org.hydrogen.web.students.FormState
@import org.hydrogen.web.students.StudentFrame
@param StudentFrame frame
@param List<GuardianLink> links
@param Map<Long, List<LinkedStudent>> alsoLinked
@param List<EmergencyContact> contacts
@param List<Household> households
@param FormState form
@param String activeForm
@param String find
@param List<GuardianSummary> found
@param boolean canManageCustodyFlags = false
@param boolean canManageDirectoryOptOuts = false
@param boolean canManageDisclosures = false
@param List<DirectoryInfoUse> directoryUses = List.of()
@param StudentDirectoryOptOutState directoryOptOuts = null
@param List<FerpaDisclosureLogRow> disclosures = List.of()
@param Map<String, String> disclosureExceptionCodes = Map.of()
@param List<DocumentSummary> linkedDocuments = List.of()
@template.students.frame(
    frame = frame,
    main = @`
        @if(!frame.canEdit())
            <p class="sx-warn" role="status">Sign in to make changes. You can look at the family and contacts, but the forms will not save.</p>
        @endif
        @if(!activeForm.isEmpty())
            @template.students.problems(form = form)
        @endif

        <section class="b3c-box" aria-labelledby="guardians-list-title">
        <div class="b3c-box__head"><h2 class="b3c-box__title" id="guardians-list-title">Guardians</h2><span class="b3c-box__meta">A link is ended, never deleted</span></div>
        !{boolean anyActive = false;}
        @for (var link : links)
            @if(link.active())
                !{anyActive = true;}
            @endif
        @endfor
        @if(!anyActive)
            <p class="b3c-note">We don't have any guardians on file yet. Add one below.</p>
        @else
            <div class="sx-table-wrap">
            <table class="b3c-table b3c-table--tripled">
                <caption class="b3c-sr-only">Guardians</caption>
                <thead><tr><th scope="col">Name</th><th scope="col">Relationship</th><th scope="col">Phone</th><th scope="col">Email</th><th scope="col">Rights</th><th scope="col">Lives with</th><th scope="col">Emergency</th><th scope="col">Actions</th></tr></thead>
                <tbody>
                    @for (var link : links)
                        @if(link.active())
                            !{boolean isEditing = activeForm.equals("editGuardian") && form.is("linkId", Long.toString(link.id()));
                              boolean isEditingCustody = activeForm.equals("custodyFlags") && form.is("custodyGuardianId", Long.toString(link.guardianId()));
                              String ownerKey = "g-" + link.id();
                              String editKey = "g-edit-" + link.id();
                              String custodyKey = "g-custody-" + link.id();
                              String endKey = "g-end-" + link.id();
                              String gFirst = isEditing ? form.v("firstName") : (link.firstName() != null ? link.firstName() : "");
                              String gLast = isEditing ? form.v("lastName") : (link.lastName() != null ? link.lastName() : "");
                              String gEmail = isEditing ? form.v("email") : (link.email() != null ? link.email() : "");
                              String gMobile = isEditing ? form.v("phoneMobile") : (link.phoneMobile() != null ? link.phoneMobile() : "");
                              String gHome = isEditing ? form.v("phoneHome") : (link.phoneHome() != null ? link.phoneHome() : "");
                              String gWork = isEditing ? form.v("phoneWork") : (link.phoneWork() != null ? link.phoneWork() : "");
                              String gPref = isEditing ? form.v("preferredPhoneKind") : (link.preferredPhoneKind() != null ? link.preferredPhoneKind() : "mobile");
                              String gRel = isEditing ? form.v("relationship") : (link.relationship() != null ? link.relationship() : "");
                              String gRights = isEditing ? form.v("educationalRights") : (link.educationalRights() == null ? "" : (link.educationalRights() ? "yes" : "no"));
                              String gPrio = isEditing ? form.v("emergencyPriority") : (link.emergencyPriority() != null ? link.emergencyPriority().toString() : "");
                              boolean gLives = isEditing ? form.on("livesWith") : link.livesWith();
                              boolean cNoContact = isEditingCustody ? form.on("flag_no_contact") : link.hasFlag("no_contact");
                              boolean cDoNotRelease = isEditingCustody ? form.on("flag_do_not_release") : link.hasFlag("do_not_release");
                              boolean cCustodyRestricted = isEditingCustody ? form.on("flag_custody_restricted") : link.hasFlag("custody_restricted");
                              boolean cCustodyOrder = isEditingCustody ? form.on("flag_custody_order") : link.hasFlag("custody_order");
                              boolean cPickupAllowed = isEditingCustody ? form.on("flag_pickup_allowed") : link.hasFlag("pickup_allowed");
                              String cCourtRef = isEditingCustody ? form.v("courtOrderReference") : (link.courtOrderReference() != null ? link.courtOrderReference() : "");
                              String cCourtExp = isEditingCustody ? form.v("courtOrderExpiresOn") : (link.courtOrderExpiresOn() != null ? link.courtOrderExpiresOn().toString() : "");}
                            <tr id="guardian-row-${link.id()}" class="b3c-inline-row${isEditing || isEditingCustody ? " is-inline-editing" : ""}" data-inline-row="${ownerKey}">
                                <td><span data-pii-blur>${link.displayName()}</span>
                                    @if(link.hasAnyCustodyRestriction())
                                        <div class="sx-warn" role="status">Custody / release restriction active@if(link.courtOrderReference() != null) · ${link.courtOrderReference()}@endif@if(link.courtOrderExpiresOn() != null) (expires ${link.courtOrderExpiresOn().toString()})@endif</div>
                                    @endif
                                    @if(!alsoLinked.getOrDefault(link.id(), List.of()).isEmpty())
                                        <div class="sx-hint">Also linked to @for(var sibling : alsoLinked.get(link.id()))<a href="/students/${sibling.studentId()}/guardians" data-pii-blur>${sibling.firstName()}</a> @endfor</div>
                                    @endif
                                </td>
                                <td>@if(link.relationship() != null)${link.relationship()}@else<span class="b3c-quiet">Not on file</span>@endif</td>
                                <td class="b3c-num">@if(link.preferredPhone() != null)<a href="tel:${link.preferredPhone()}" data-pii-blur>${link.preferredPhone()}</a>@else<span class="b3c-quiet">Not on file</span>@endif</td>
                                <td>@if(link.email() != null)<a href="mailto:${link.email()}" data-pii-blur>${link.email()}</a>@else<span class="b3c-quiet">Not on file</span>@endif</td>
                                <td>@if(link.educationalRights() == null)Not known@elseif(link.educationalRights())Yes@else No@endif</td>
                                <td>@if(link.livesWith())Yes@else No@endif</td>
                                <td class="b3c-num">@if(link.emergencyPriority() != null)${link.emergencyPriority()}@else None@endif</td>
                                <td class="b3c-table-wide__actions">
                                    <span class="b3c-inline-actions">
                                        <a class="app-button app-button--text" href="${frame.href("guardians")}${frame.q().isEmpty() ? "?" : "&"}edit=${link.id()}#guardian-row-${link.id()}" data-inline-edit-toggle="${editKey}" aria-expanded="${isEditing ? "true" : "false"}" aria-controls="guardian-edit-panel-${link.id()}">@template.layout.icon(name = "edit")Edit</a>
                                        <button type="button" class="app-button app-button--text" data-inline-edit-toggle="${custodyKey}" aria-expanded="${isEditingCustody ? "true" : "false"}" aria-controls="guardian-custody-panel-${link.id()}">@template.layout.icon(name = "lock")Custody</button>
                                        <button type="button" class="app-button app-button--text" data-inline-edit-toggle="${endKey}" aria-expanded="false" aria-controls="guardian-end-panel-${link.id()}">End link</button>
                                    </span>
                                </td>
                            </tr>
                            <tr id="guardian-edit-panel-${link.id()}" class="b3c-inline-panel" data-inline-panel="${editKey}" data-inline-owner="${ownerKey}" hidden="${!isEditing}">
                                <td colspan="8">
                                    <div class="b3c-inline-panel__wrap">
                                        <div class="b3c-inline-panel__head">
                                            <span class="b3c-inline-panel__title">Edit Guardian · <span data-pii-blur>${link.displayName()}</span></span>
                                            <span class="b3c-inline-panel__meta">Changes show in the History of every linked student</span>
                                        </div>
                                        <form method="post" action="/students/${frame.student().id()}/guardians/${link.id()}" class="sx-form" autocomplete="off" data-inline-form="${editKey}">
                                            @template.layout.csrf()
                                            <input type="hidden" name="q" value="${frame.q()}">
                                            <input type="hidden" name="linkId" value="${link.id()}">
                                            <div class="b3c-inline-grid">
                                                <div class="sx-field">
                                                    <label for="g-${link.id()}-firstName">First name</label>
                                                    <input id="g-${link.id()}-firstName" name="firstName" value="${gFirst}" data-pii-blur>
                                                </div>
                                                <div class="sx-field">
                                                    <label for="g-${link.id()}-lastName">Last name <span class="sx-req">(required)</span></label>
                                                    <input id="g-${link.id()}-lastName" name="lastName" value="${gLast}" required data-pii-blur>
                                                </div>
                                                <div class="sx-field">
                                                    <label for="g-${link.id()}-relationship">Relationship <span class="sx-req">(required)</span></label>
                                                    <input id="g-${link.id()}-relationship" name="relationship" value="${gRel}" required>
                                                </div>
                                                <div class="sx-field">
                                                    <label for="g-${link.id()}-email">Email</label>
                                                    <input id="g-${link.id()}-email" name="email" type="email" value="${gEmail}" data-pii-blur>
                                                </div>
                                                <div class="sx-field">
                                                    <label for="g-${link.id()}-phoneMobile">Mobile phone</label>
                                                    <input id="g-${link.id()}-phoneMobile" name="phoneMobile" value="${gMobile}" data-pii-blur>
                                                </div>
                                                <div class="sx-field">
                                                    <label for="g-${link.id()}-phoneHome">Home phone</label>
                                                    <input id="g-${link.id()}-phoneHome" name="phoneHome" value="${gHome}" data-pii-blur>
                                                </div>
                                                <div class="sx-field">
                                                    <label for="g-${link.id()}-phoneWork">Work phone</label>
                                                    <input id="g-${link.id()}-phoneWork" name="phoneWork" value="${gWork}" data-pii-blur>
                                                </div>
                                                <div class="sx-field">
                                                    <label for="g-${link.id()}-kind">Preferred phone</label>
                                                    <select id="g-${link.id()}-kind" name="preferredPhoneKind">
                                                        <option value="mobile" selected="${"mobile".equals(gPref) || gPref.isEmpty()}">Mobile</option>
                                                        <option value="home" selected="${"home".equals(gPref)}">Home</option>
                                                        <option value="work" selected="${"work".equals(gPref)}">Work</option>
                                                    </select>
                                                </div>
                                                <div class="sx-field">
                                                    <label for="g-${link.id()}-rights">Educational rights</label>
                                                    <select id="g-${link.id()}-rights" name="educationalRights">
                                                        <option value="" selected="${gRights.isEmpty()}">Not known</option>
                                                        <option value="yes" selected="${"yes".equals(gRights)}">Yes</option>
                                                        <option value="no" selected="${"no".equals(gRights)}">No</option>
                                                    </select>
                                                </div>
                                                <div class="sx-field">
                                                    <label for="g-${link.id()}-emergencyPriority">Emergency priority</label>
                                                    <input id="g-${link.id()}-emergencyPriority" name="emergencyPriority" type="number" value="${gPrio}" placeholder="1 to 20, or blank">
                                                </div>
                                                <div class="sx-field b3c-inline-grid__full">
                                                    <label for="g-${link.id()}-lives"><input id="g-${link.id()}-lives" type="checkbox" name="livesWith" value="on" checked="${gLives}"> Lives with the student</label>
                                                </div>
                                            </div>
                                            <div class="b3c-inline-panel__foot">
                                                <span class="b3c-inline-hint">Esc to cancel</span>
                                                <a class="sx-button sx-button-quiet" href="${frame.href("guardians")}" data-inline-edit-cancel="${editKey}">Cancel</a>
                                                <button type="submit" class="sx-button" disabled="${!frame.canEdit()}">Save guardian</button>
                                            </div>
                                        </form>
                                    </div>
                                </td>
                            </tr>
                            <tr id="guardian-custody-panel-${link.id()}" class="b3c-inline-panel" data-inline-panel="${custodyKey}" data-inline-owner="${ownerKey}" hidden="${!isEditingCustody}">
                                <td colspan="8">
                                    <div class="b3c-inline-panel__wrap">
                                        <div class="b3c-inline-panel__head">
                                            <span class="b3c-inline-panel__title">Custody, PPO &amp; Release Flags · <span data-pii-blur>${link.displayName()}</span></span>
                                            <span class="b3c-inline-panel__meta">Enforced across Portals, Outreach, Print Studio, and Front Desk sign-out</span>
                                        </div>
                                        <form method="post" action="/students/${frame.student().id()}/guardians/${link.guardianId()}/custody-flags" class="sx-form" autocomplete="off" data-inline-form="${custodyKey}">
                                            @template.layout.csrf()
                                            <input type="hidden" name="q" value="${frame.q()}">
                                            <div class="b3c-inline-grid">
                                                <div class="sx-field">
                                                    <label for="gc-${link.id()}-no-contact"><input id="gc-${link.id()}-no-contact" type="checkbox" name="flag_no_contact" value="on" checked="${cNoContact}"> No contact (blocks portal, mailings, outreach, and release)</label>
                                                </div>
                                                <div class="sx-field">
                                                    <label for="gc-${link.id()}-do-not-release"><input id="gc-${link.id()}-do-not-release" type="checkbox" name="flag_do_not_release" value="on" checked="${cDoNotRelease}"> Do not release (hard-blocks student sign-out)</label>
                                                </div>
                                                <div class="sx-field">
                                                    <label for="gc-${link.id()}-custody-restricted"><input id="gc-${link.id()}-custody-restricted" type="checkbox" name="flag_custody_restricted" value="on" checked="${cCustodyRestricted}"> Custody restricted</label>
                                                </div>
                                                <div class="sx-field">
                                                    <label for="gc-${link.id()}-custody-order"><input id="gc-${link.id()}-custody-order" type="checkbox" name="flag_custody_order" value="on" checked="${cCustodyOrder}"> Active court or protection order (PPO)</label>
                                                </div>
                                                <div class="sx-field">
                                                    <label for="gc-${link.id()}-pickup-allowed"><input id="gc-${link.id()}-pickup-allowed" type="checkbox" name="flag_pickup_allowed" value="on" checked="${cPickupAllowed}"> Authorized for pickup (cleared if any restriction is set)</label>
                                                </div>
                                                <div class="sx-field">
                                                    <label for="gc-${link.id()}-court-ref">Court order / docket reference</label>
                                                    <input id="gc-${link.id()}-court-ref" name="courtOrderReference" value="${cCourtRef}" maxlength="160" placeholder="e.g. Case #2026-DM-1234">
                                                </div>
                                                <div class="sx-field">
                                                    <label for="gc-${link.id()}-court-exp">Court order expiration date</label>
                                                    <input id="gc-${link.id()}-court-exp" name="courtOrderExpiresOn" type="date" value="${cCourtExp}">
                                                </div>
                                            </div>
                                            <div class="b3c-inline-panel__foot">
                                                <span class="b3c-inline-hint">Requires Custody &amp; Release Flags permission · audited to record history</span>
                                                <button type="button" class="sx-button sx-button-quiet" data-inline-edit-cancel="${custodyKey}">Cancel</button>
                                                <button type="submit" class="sx-button" disabled="${!canManageCustodyFlags}">Save custody flags</button>
                                            </div>
                                        </form>
                                    </div>
                                </td>
                            </tr>
                            <tr id="guardian-end-panel-${link.id()}" class="b3c-inline-panel" data-inline-panel="${endKey}" data-inline-owner="${ownerKey}" hidden>
                                <td colspan="8">
                                    <div class="b3c-inline-panel__wrap">
                                        <div class="b3c-inline-panel__head">
                                            <span class="b3c-inline-panel__title">End guardian link · <span data-pii-blur>${link.displayName()}</span></span>
                                            <span class="b3c-inline-panel__meta">Ended links stay on record under Past Contacts</span>
                                        </div>
                                        <form method="post" action="/students/${frame.student().id()}/guardians/${link.id()}/end" data-inline-form="${endKey}">
                                            @template.layout.csrf()
                                            <input type="hidden" name="q" value="${frame.q()}">
                                            <div class="b3c-inline-subbar">
                                                <div class="app-field b3c-inline-subbar__grow">
                                                    <label class="app-field__label" for="end-${link.id()}">Reason for ending this link</label>
                                                    <input id="end-${link.id()}" class="app-field__input" name="reason" placeholder="Why is this link ending?" maxlength="200" required>
                                                </div>
                                                <div class="b3c-inline-actions">
                                                    <button type="submit" class="sx-button" disabled="${!frame.canEdit()}">End link</button>
                                                    <button type="button" class="sx-button sx-button-quiet" data-inline-edit-cancel="${endKey}">Cancel</button>
                                                </div>
                                            </div>
                                        </form>
                                    </div>
                                </td>
                            </tr>
                        @endif
                    @endfor
                </tbody>
            </table>
            </div>
        @endif
        </section>

        @if(canManageCustodyFlags || !linkedDocuments.isEmpty())
            <section class="b3c-box" aria-labelledby="custody-docs-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="custody-docs-title">@template.layout.icon(name = "lock")Custody &amp; Court Order Documents</h2>
                    <span class="b3c-box__meta">Tier 3 confidential · <a href="/students/${frame.student().id()}/documents?category=custody_court_order">Manage in cumulative folder</a></span>
                </div>
                @if(linkedDocuments.isEmpty())
                    <p class="b3c-note">No custody orders or court documents are on file for this student.</p>
                @else
                    <div class="sx-table-wrap">
                        <table class="b3c-table">
                            <caption class="b3c-sr-only">Custody and court order documents</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Document</th>
                                    <th scope="col">Category</th>
                                    <th scope="col">Document date</th>
                                    <th scope="col">Expires</th>
                                    <th scope="col">Actions</th>
                                </tr>
                            </thead>
                            <tbody>
                                @for(var doc : linkedDocuments)
                                    <tr>
                                        <td><strong data-pii-blur>${doc.title()}</strong></td>
                                        <td><span class="b3c-chip b3c-chip--alert">${doc.categoryLabel()}</span></td>
                                        <td class="b3c-num">${doc.documentDate() != null ? doc.documentDate().toString() : "—"}</td>
                                        <td class="b3c-num">${doc.expiresOn() != null ? doc.expiresOn().toString() : "—"}</td>
                                        <td><a class="app-button app-button--text" href="/students/${frame.student().id()}/documents?category=custody_court_order">View in folder</a></td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>
        @endif

        !{boolean anyPast = false;}
        @for (var link : links)
            @if(!link.active())
                !{anyPast = true;}
            @endif
        @endfor
        @if(anyPast)
            <section class="b3c-box" aria-labelledby="past-contacts-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="past-contacts-title">Past Contacts</h2><span class="b3c-box__meta">Ended links stay on record</span></div>
                @for (var link : links)
                    @if(!link.active())
                        <p class="b3c-note"><span data-pii-blur>${link.displayName()}</span> (${link.relationship() == null ? "relationship not on file" : link.relationship()}), ended <span class="b3c-num">${link.endedAt().toLocalDate().toString()}</span>@if(link.endedReason() != null): ${link.endedReason()}@endif</p>
                    @endif
                @endfor
            </section>
        @endif

        <section class="b3c-box" aria-labelledby="add-guardian-title">
        <div class="b3c-box__head"><h2 class="b3c-box__title" id="add-guardian-title">Add Guardian</h2><span class="b3c-box__meta">Find one already on file, or add a new one</span></div>
        <form class="sx-search" method="get" action="/students/${frame.student().id()}/guardians" role="search">
            <input type="hidden" name="q" value="${frame.q()}">
            <label class="b3c-sr-only" for="find">Find a guardian on file</label>
            <input id="find" type="search" name="find" value="${find}" placeholder="Name, phone or email of a guardian on file" autocomplete="off">
            <button type="submit" class="sx-button sx-button-quiet">Find</button>
        </form>
        @if(!find.isEmpty())
            @if(found.isEmpty())
                <p class="b3c-note">No guardian on file matches. Add a new one below.</p>
            @else
                @for (var match : found)
                    <form method="post" action="/students/${frame.student().id()}/guardians" class="sx-search">
                        @template.layout.csrf()
                        <input type="hidden" name="q" value="${frame.q()}">
                        <input type="hidden" name="guardianId" value="${match.id()}">
                        <span data-pii-blur>${match.displayName()}@if(match.phoneMobile() != null), ${match.phoneMobile()}@endif</span>
                        <label class="b3c-sr-only" for="rel-${match.id()}">Relationship</label>
                        <input id="rel-${match.id()}" name="relationship" placeholder="Relationship" required>
                        <button type="submit" class="sx-button" disabled="${!frame.canEdit()}">Link to this student</button>
                    </form>
                @endfor
            @endif
        @endif
        <form method="post" action="/students/${frame.student().id()}/guardians" class="sx-form" autocomplete="off">
            @template.layout.csrf()
            <input type="hidden" name="q" value="${frame.q()}">
            @template.students.field(form = activeForm.equals("addGuardian") ? form : FormState.empty(), name = "firstName", label = "First name", pii = true, prefix = "a-")
            @template.students.field(form = activeForm.equals("addGuardian") ? form : FormState.empty(), name = "lastName", label = "Last name", required = true, pii = true, prefix = "a-")
            @template.students.field(form = activeForm.equals("addGuardian") ? form : FormState.empty(), name = "email", label = "Email", type = "email", pii = true, prefix = "a-")
            @template.students.field(form = activeForm.equals("addGuardian") ? form : FormState.empty(), name = "phoneMobile", label = "Mobile phone", pii = true, prefix = "a-")
            @template.students.field(form = activeForm.equals("addGuardian") ? form : FormState.empty(), name = "phoneHome", label = "Home phone", pii = true, prefix = "a-")
            @template.students.field(form = activeForm.equals("addGuardian") ? form : FormState.empty(), name = "relationship", label = "Relationship", required = true, prefix = "a-")
            <div class="sx-field">
                <label for="a-rights">Educational rights</label>
                <select id="a-rights" name="educationalRights">
                    <option value="">Not known</option>
                    <option value="yes">Yes</option>
                    <option value="no">No (emergency contact only)</option>
                </select>
            </div>
            @template.students.field(form = activeForm.equals("addGuardian") ? form : FormState.empty(), name = "emergencyPriority", label = "Emergency priority", type = "number", hint = "1 to 20, or blank", prefix = "a-")
            <div class="sx-field"><label for="a-lives"><input id="a-lives" type="checkbox" name="livesWith" value="on"> Lives with the student</label></div>
            <div class="sx-actions"><button type="submit" class="sx-button" disabled="${!frame.canEdit()}">Add guardian</button></div>
        </form>
        </section>

        <section class="b3c-box" aria-labelledby="emergency-contacts-title">
        <div class="b3c-box__head"><h2 class="b3c-box__title" id="emergency-contacts-title">Emergency Contacts</h2><span class="b3c-box__meta">People to call who are not guardians on file</span></div>
        @if(contacts.isEmpty())
            <p class="b3c-note">No emergency contacts yet.</p>
        @else
            <div class="sx-table-wrap">
            <table class="b3c-table">
                <caption class="b3c-sr-only">Emergency contacts</caption>
                <thead><tr><th scope="col">Priority</th><th scope="col">Name</th><th scope="col">Relationship</th><th scope="col">Phone</th><th scope="col">Can pick up</th><th scope="col">Actions</th></tr></thead>
                <tbody>
                    @for (var contact : contacts)
                        <tr>
                            <td class="b3c-num">${contact.priority()}</td>
                            <td><span data-pii-blur>${contact.displayName()}</span></td>
                            <td>@if(contact.relationship() != null)${contact.relationship()}@else<span class="b3c-quiet">Not on file</span>@endif</td>
                            <td class="b3c-num"><a href="tel:${contact.phonePrimary()}" data-pii-blur>${contact.phonePrimary()}</a>@if(contact.phoneAlternate() != null), <a href="tel:${contact.phoneAlternate()}" data-pii-blur>${contact.phoneAlternate()}</a>@endif</td>
                            <td>@if(contact.canPickUp())Yes@else No@endif</td>
                            <td>
                                <form method="post" action="/students/${frame.student().id()}/emergency-contacts/${contact.id()}/remove" class="sx-inline">
                                    @template.layout.csrf()
                                    <input type="hidden" name="q" value="${frame.q()}">
                                    <button type="submit" class="sx-button sx-button-quiet" disabled="${!frame.canEdit()}">Remove</button>
                                </form>
                            </td>
                        </tr>
                    @endfor
                </tbody>
            </table>
            </div>
        @endif
        <form method="post" action="/students/${frame.student().id()}/emergency-contacts" class="sx-form" autocomplete="off">
            @template.layout.csrf()
            <input type="hidden" name="q" value="${frame.q()}">
            @template.students.field(form = activeForm.equals("addContact") ? form : FormState.empty(), name = "firstName", label = "First name", required = true, pii = true, prefix = "c-")
            @template.students.field(form = activeForm.equals("addContact") ? form : FormState.empty(), name = "lastName", label = "Last name", required = true, pii = true, prefix = "c-")
            @template.students.field(form = activeForm.equals("addContact") ? form : FormState.empty(), name = "relationship", label = "Relationship", prefix = "c-")
            @template.students.field(form = activeForm.equals("addContact") ? form : FormState.empty(), name = "phonePrimary", label = "Phone", required = true, pii = true, prefix = "c-")
            @template.students.field(form = activeForm.equals("addContact") ? form : FormState.empty(), name = "phoneAlternate", label = "Other phone", pii = true, prefix = "c-")
            @template.students.field(form = activeForm.equals("addContact") ? form : FormState.empty(), name = "priority", label = "Priority", type = "number", hint = "1 is called first", prefix = "c-")
            <div class="sx-field"><label for="c-pick"><input id="c-pick" type="checkbox" name="canPickUp" value="on"> Can pick the student up</label></div>
            <div class="sx-actions"><button type="submit" class="sx-button" disabled="${!frame.canEdit()}">Add emergency contact</button></div>
        </form>
        </section>

        <section class="b3c-box" aria-labelledby="household-title">
        <div class="b3c-box__head"><h2 class="b3c-box__title" id="household-title">Household</h2><span class="b3c-box__meta">An address change applies to everyone who lives there</span></div>
        @if(households.isEmpty())
            <p class="b3c-note">No household on file for this student.</p>
        @endif
        @for (var home : households)
            <p class="b3c-note"><strong>Household #<span class="b3c-num">${home.id()}</span></strong></p>
            <table class="b3c-table">
                <caption class="b3c-sr-only">Household #${home.id()}</caption>
                <tbody>
                    <tr><th scope="row">Address</th><td>@if(home.addressLine() != null)<span data-pii-blur>${home.addressLine()}</span>@else<span class="b3c-quiet">Not on file</span>@endif</td></tr>
                    <tr><th scope="row">Residency</th><td>@if(home.residencyVerifiedOn() != null)Verified <span class="b3c-num">${home.residencyVerifiedOn().toString()}</span>@else Needs verifying@endif</td></tr>
                    <tr><th scope="row">Lives here</th><td>@for(var member : home.members())@if(member.isStudent())<a href="/students/${member.studentId()}/guardians" data-pii-blur>${member.displayName()}</a>@else<span data-pii-blur>${member.displayName()}</span> (guardian)@endif; @endfor</td></tr>
                </tbody>
            </table>
            !{boolean editingThisHome = activeForm.equals("household") && form.is("householdId", Long.toString(home.id()));}
            <details class="sx-details" open="${editingThisHome}">
                <summary>Edit this address</summary>
                <form method="post" action="/students/${frame.student().id()}/household/${home.id()}" class="sx-form" autocomplete="off">
                    @template.layout.csrf()
                    <input type="hidden" name="q" value="${frame.q()}">
                    <input type="hidden" name="householdId" value="${home.id()}">
                    <p class="sx-hint sx-span">This changes the address for everyone in this household, and clears the residency check.</p>
                    <div class="sx-field"><label for="h${home.id()}-street1">Street <span class="sx-req">(required)</span></label><input id="h${home.id()}-street1" name="street1" value="${editingThisHome ? form.v("street1") : (home.street1() == null ? "" : home.street1())}" required data-pii-blur></div>
                    <div class="sx-field"><label for="h${home.id()}-street2">Street line 2</label><input id="h${home.id()}-street2" name="street2" value="${editingThisHome ? form.v("street2") : (home.street2() == null ? "" : home.street2())}" data-pii-blur></div>
                    <div class="sx-field"><label for="h${home.id()}-city">City</label><input id="h${home.id()}-city" name="city" value="${editingThisHome ? form.v("city") : (home.city() == null ? "" : home.city())}" data-pii-blur></div>
                    <div class="sx-field"><label for="h${home.id()}-state">State</label><input id="h${home.id()}-state" name="stateCode" value="${editingThisHome ? form.v("stateCode") : (home.stateCode() == null ? "" : home.stateCode())}" maxlength="2"></div>
                    <div class="sx-field"><label for="h${home.id()}-postal">Postal code</label><input id="h${home.id()}-postal" name="postalCode" value="${editingThisHome ? form.v("postalCode") : (home.postalCode() == null ? "" : home.postalCode())}" maxlength="10" data-pii-blur></div>
                    <div class="sx-actions"><button type="submit" class="sx-button" disabled="${!frame.canEdit()}">Save address</button></div>
                </form>
            </details>
        @endfor
        <details class="sx-details" open="${activeForm.equals("household") && form.v("householdId").isEmpty()}">
            <summary>@if(households.isEmpty())Add an address@else This student lives somewhere else@endif</summary>
            <form method="post" action="/students/${frame.student().id()}/household" class="sx-form" autocomplete="off">
                @template.layout.csrf()
                <input type="hidden" name="q" value="${frame.q()}">
                @template.students.field(form = activeForm.equals("household") && form.v("householdId").isEmpty() ? form : FormState.empty(), name = "street1", label = "Street", pii = true, prefix = "n-")
                @template.students.field(form = activeForm.equals("household") && form.v("householdId").isEmpty() ? form : FormState.empty(), name = "street2", label = "Street line 2", pii = true, prefix = "n-")
                @template.students.field(form = activeForm.equals("household") && form.v("householdId").isEmpty() ? form : FormState.empty(), name = "city", label = "City", pii = true, prefix = "n-")
                @template.students.field(form = activeForm.equals("household") && form.v("householdId").isEmpty() ? form : FormState.empty(), name = "stateCode", label = "State", hint = "Two letters", prefix = "n-")
                @template.students.field(form = activeForm.equals("household") && form.v("householdId").isEmpty() ? form : FormState.empty(), name = "postalCode", label = "Postal code", pii = true, prefix = "n-")
                @template.students.field(form = activeForm.equals("household") && form.v("householdId").isEmpty() ? form : FormState.empty(), name = "toHouseholdId", label = "Or join a household already on file", type = "number", hint = "Its household number, instead of an address", prefix = "n-")
                <div class="sx-actions"><button type="submit" class="sx-button" disabled="${!frame.canEdit()}">Save household</button></div>
            </form>
        </details>
        </section>

        <section class="b3c-box" aria-labelledby="ferpa-directory-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="ferpa-directory-title">@template.layout.icon(name = "policy")Directory Information Opt-Outs</h2>
                <span class="b3c-box__meta">34 CFR § 99.37 &amp; MCL 380.1136(6) per-use elections</span>
            </div>
            !{boolean allDirOut = directoryOptOuts != null && directoryOptOuts.allDirectoryOptedOut();}
            <form method="post" action="/students/${frame.student().id()}/ferpa/directory-opt-outs" class="sx-form" autocomplete="off">
                @template.layout.csrf()
                <input type="hidden" name="q" value="${frame.q()}">
                <div class="sx-field sx-span">
                    <label for="ferpa-all-directory">
                        <input id="ferpa-all-directory" type="checkbox" name="allDirectory" value="on" checked="${allDirOut}">
                        <strong>Opt out of ALL directory information releases</strong> (withholds student directory data across every category below)
                    </label>
                </div>
                @for(var use : directoryUses)
                    !{boolean checkedUse = directoryOptOuts != null && directoryOptOuts.optedOutKeys().contains(use.useKey());}
                    <div class="sx-field">
                        <label for="ferpa-use-${use.useKey()}">
                            <input id="ferpa-use-${use.useKey()}" type="checkbox" name="useKeys" value="${use.useKey()}" checked="${checkedUse}">
                            ${use.label()}
                        </label>
                        <div class="sx-hint">${use.description()}</div>
                    </div>
                @endfor
                <div class="sx-field sx-span">
                    <label for="ferpa-directory-notes">Notes (optional)</label>
                    <input id="ferpa-directory-notes" name="directoryNotes" maxlength="500" placeholder="Signed opt-out form date or parent request reference">
                </div>
                <div class="sx-actions">
                    <button type="submit" class="sx-button" disabled="${!canManageDirectoryOptOuts}">Save directory opt-outs</button>
                </div>
            </form>
        </section>

        <section class="b3c-box" aria-labelledby="ferpa-disclosures-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="ferpa-disclosures-title">@template.layout.icon(name = "history")FERPA Record of Disclosures</h2>
                <span class="b3c-box__meta">Immutable 34 CFR § 99.32 disclosure log (append-only)</span>
            </div>
            @if(disclosures.isEmpty())
                <p class="b3c-note">No third-party disclosures recorded for this student.</p>
            @else
                <div class="sx-table-wrap">
                    <table class="b3c-table">
                        <caption class="b3c-sr-only">FERPA record of disclosures</caption>
                        <thead>
                            <tr>
                                <th scope="col">Date</th>
                                <th scope="col">Recipient</th>
                                <th scope="col">FERPA Basis</th>
                                <th scope="col">Categories</th>
                                <th scope="col">Legitimate Interest</th>
                                <th scope="col">Recorded By</th>
                            </tr>
                        </thead>
                        <tbody>
                            @for(var d : disclosures)
                                <tr>
                                    <td class="b3c-num">${d.disclosedAt().atZone(FerpaComplianceService.DISTRICT_ZONE).toLocalDate().toString()}</td>
                                    <td>${d.recipientParty()}@if(d.recipientOrganization() != null) · <span class="b3c-quiet">${d.recipientOrganization()}</span>@endif</td>
                                    <td>${d.exceptionLabel()}</td>
                                    <td>${String.join(", ", d.recordCategories())}</td>
                                    <td>${d.legitimateInterestBasis()}@if(d.articulableThreatNotes() != null)<div class="sx-hint">Threat basis: ${d.articulableThreatNotes()}</div>@endif</td>
                                    <td>@if(d.disclosedByName() != null)${d.disclosedByName()}@else<span class="b3c-quiet">System</span>@endif</td>
                                </tr>
                            @endfor
                        </tbody>
                    </table>
                </div>
            @endif
            @if(canManageDisclosures)
                <details class="sx-details" open="${activeForm.equals("ferpaDisclosure")}">
                    <summary>Record a third-party disclosure</summary>
                    <form method="post" action="/students/${frame.student().id()}/ferpa/disclosures" class="sx-form" autocomplete="off">
                        @template.layout.csrf()
                        <input type="hidden" name="q" value="${frame.q()}">
                        <div class="sx-field">
                            <label for="fd-recipient">Recipient party <span class="sx-req">(required)</span></label>
                            <input id="fd-recipient" name="recipientParty" value="${activeForm.equals("ferpaDisclosure") ? form.v("recipientParty") : ""}" maxlength="240" required>
                        </div>
                        <div class="sx-field">
                            <label for="fd-org">Recipient organization</label>
                            <input id="fd-org" name="recipientOrganization" value="${activeForm.equals("ferpaDisclosure") ? form.v("recipientOrganization") : ""}" maxlength="240">
                        </div>
                        <div class="sx-field">
                            <label for="fd-exception">FERPA legal basis <span class="sx-req">(required)</span></label>
                            <select id="fd-exception" name="ferpaExceptionCode" required>
                                @for(var entry : disclosureExceptionCodes.entrySet())
                                    <option value="${entry.getKey()}" selected="${activeForm.equals("ferpaDisclosure") && form.is("ferpaExceptionCode", entry.getKey())}">${entry.getValue()}</option>
                                @endfor
                            </select>
                        </div>
                        <div class="sx-field">
                            <label for="fd-categories">Record categories (comma-separated) <span class="sx-req">(required)</span></label>
                            <input id="fd-categories" name="recordCategories" value="${activeForm.equals("ferpaDisclosure") ? form.v("recordCategories") : ""}" placeholder="e.g. transcript, attendance, immunization" required>
                        </div>
                        <div class="sx-field sx-span">
                            <label for="fd-basis">Legitimate interest / purpose <span class="sx-req">(required)</span></label>
                            <input id="fd-basis" name="legitimateInterestBasis" value="${activeForm.equals("ferpaDisclosure") ? form.v("legitimateInterestBasis") : ""}" maxlength="500" required>
                        </div>
                        <div class="sx-field sx-span">
                            <label for="fd-threat">Articulable &amp; significant threat notes (required for Health/Safety Emergency under § 99.36)</label>
                            <input id="fd-threat" name="articulableThreatNotes" value="${activeForm.equals("ferpaDisclosure") ? form.v("articulableThreatNotes") : ""}" maxlength="1000">
                        </div>
                        <div class="sx-field sx-span">
                            <label for="fd-redisclosure">
                                <input id="fd-redisclosure" type="checkbox" name="redisclosureNoticeIncluded" value="on" checked="${!activeForm.equals("ferpaDisclosure") || form.on("redisclosureNoticeIncluded")}">
                                34 CFR § 99.33 redisclosure prohibition notice included
                            </label>
                        </div>
                        <div class="sx-actions">
                            <button type="submit" class="sx-button">Record disclosure</button>
                        </div>
                    </form>
                </details>
            @endif
        </section>
    `
)
