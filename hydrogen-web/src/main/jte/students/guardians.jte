@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.enrollment.EmergencyContact
@import org.hydrogen.domain.enrollment.GuardianLink
@import org.hydrogen.domain.enrollment.GuardianSummary
@import org.hydrogen.domain.enrollment.Household
@import org.hydrogen.domain.enrollment.LinkedStudent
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
@template.students.frame(
    frame = frame,
    main = @`
        @if(!frame.canEdit())
            <p class="sx-warn" role="status">Sign in to make changes. You can look at the family and contacts, but the forms will not save.</p>
        @endif
        @if(!activeForm.isEmpty())
            @template.students.problems(form = form)
        @endif

        @if(activeForm.equals("editGuardian"))
            <div class="b3c-sec-head"><span>Edit Guardian</span><span class="b3c-sec-meta">Changes show in the History of every linked student</span></div>
            <form method="post" action="/students/${frame.student().id()}/guardians/${form.v("linkId")}" class="sx-form" autocomplete="off">
                @template.layout.csrf()
                <input type="hidden" name="q" value="${frame.q()}">
                <input type="hidden" name="linkId" value="${form.v("linkId")}">
                @template.students.field(form = form, name = "firstName", label = "First name", pii = true, prefix = "g-")
                @template.students.field(form = form, name = "lastName", label = "Last name", required = true, pii = true, prefix = "g-")
                @template.students.field(form = form, name = "email", label = "Email", type = "email", pii = true, prefix = "g-")
                @template.students.field(form = form, name = "phoneMobile", label = "Mobile phone", pii = true, prefix = "g-")
                @template.students.field(form = form, name = "phoneHome", label = "Home phone", pii = true, prefix = "g-")
                @template.students.field(form = form, name = "phoneWork", label = "Work phone", pii = true, prefix = "g-")
                <div class="sx-field">
                    <label for="g-kind">Preferred phone</label>
                    <select id="g-kind" name="preferredPhoneKind">
                        <option value="mobile" selected="${form.is("preferredPhoneKind", "mobile") || form.v("preferredPhoneKind").isEmpty()}">Mobile</option>
                        <option value="home" selected="${form.is("preferredPhoneKind", "home")}">Home</option>
                        <option value="work" selected="${form.is("preferredPhoneKind", "work")}">Work</option>
                    </select>
                </div>
                @template.students.field(form = form, name = "relationship", label = "Relationship", required = true, prefix = "g-")
                <div class="sx-field">
                    <label for="g-rights">Educational rights</label>
                    <select id="g-rights" name="educationalRights">
                        <option value="" selected="${form.v("educationalRights").isEmpty()}">Not known</option>
                        <option value="yes" selected="${form.is("educationalRights", "yes")}">Yes</option>
                        <option value="no" selected="${form.is("educationalRights", "no")}">No</option>
                    </select>
                </div>
                @template.students.field(form = form, name = "emergencyPriority", label = "Emergency priority", type = "number", hint = "1 to 20, or blank", prefix = "g-")
                <div class="sx-field"><label for="g-lives"><input id="g-lives" type="checkbox" name="livesWith" value="on" checked="${form.on("livesWith")}"> Lives with the student</label></div>
                <div class="sx-actions">
                    <button type="submit" class="sx-button" disabled="${!frame.canEdit()}">Save guardian</button>
                    <a class="sx-button sx-button-quiet" href="${frame.href("guardians")}">Cancel</a>
                </div>
            </form>
        @endif

        <div class="b3c-sec-head"><span>Guardians</span><span class="b3c-sec-meta">A link is ended, never deleted</span></div>
        !{boolean anyActive = false;}
        @for (var link : links)
            @if(link.active())
                !{anyActive = true;}
            @endif
        @endfor
        @if(!anyActive)
            <p class="b3c-note">No guardians on file yet. Add one below.</p>
        @else
            <div class="sx-table-wrap">
            <table class="b3c-table">
                <caption class="b3c-sr-only">Guardians</caption>
                <thead><tr><th scope="col">Name</th><th scope="col">Relationship</th><th scope="col">Phone</th><th scope="col">Email</th><th scope="col">Rights</th><th scope="col">Lives with</th><th scope="col">Emergency</th><th scope="col">Actions</th></tr></thead>
                <tbody>
                    @for (var link : links)
                        @if(link.active())
                            <tr>
                                <td><span data-pii-blur>${link.displayName()}</span>
                                    @if(!alsoLinked.getOrDefault(link.id(), List.of()).isEmpty())
                                        <div class="sx-hint">Also linked to @for(var sibling : alsoLinked.get(link.id()))<span data-pii-blur>${sibling.firstName()}</span> @endfor</div>
                                    @endif
                                </td>
                                <td>@if(link.relationship() != null)${link.relationship()}@else Not on file@endif</td>
                                <td class="b3c-num">@if(link.preferredPhone() != null)<span data-pii-blur>${link.preferredPhone()}</span>@else Not on file@endif</td>
                                <td>@if(link.email() != null)<span data-pii-blur>${link.email()}</span>@else Not on file@endif</td>
                                <td>@if(link.educationalRights() == null)Not known@elseif(link.educationalRights())Yes@else No@endif</td>
                                <td>@if(link.livesWith())Yes@else No@endif</td>
                                <td class="b3c-num">@if(link.emergencyPriority() != null)${link.emergencyPriority()}@else None@endif</td>
                                <td>
                                    <a href="${frame.href("guardians")}${frame.q().isEmpty() ? "?" : "&"}edit=${link.id()}">Edit</a>
                                    <details class="sx-details">
                                        <summary>End link</summary>
                                        <form method="post" action="/students/${frame.student().id()}/guardians/${link.id()}/end" class="sx-search">
                                            @template.layout.csrf()
                                            <input type="hidden" name="q" value="${frame.q()}">
                                            <label class="b3c-sr-only" for="end-${link.id()}">Why is this link ending?</label>
                                            <input id="end-${link.id()}" name="reason" placeholder="Why is this link ending?" maxlength="200" required>
                                            <button type="submit" class="sx-button" disabled="${!frame.canEdit()}">End link</button>
                                        </form>
                                    </details>
                                </td>
                            </tr>
                        @endif
                    @endfor
                </tbody>
            </table>
            </div>
        @endif

        @for (var link : links)
            @if(!link.active())
                @if(link.id() == links.stream().filter(l -> !l.active()).findFirst().get().id())
                    <div class="b3c-sec-head"><span>Past Contacts</span><span class="b3c-sec-meta">Ended links stay on record</span></div>
                @endif
                <p class="b3c-note"><span data-pii-blur>${link.displayName()}</span> (${link.relationship() == null ? "relationship not on file" : link.relationship()}), ended ${link.endedAt().toLocalDate().toString()}@if(link.endedReason() != null): ${link.endedReason()}@endif</p>
            @endif
        @endfor

        <div class="b3c-sec-head"><span>Add Guardian</span><span class="b3c-sec-meta">Find one already on file, or add a new one</span></div>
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

        <div class="b3c-sec-head"><span>Emergency Contacts</span><span class="b3c-sec-meta">People to call who are not guardians on file</span></div>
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
                            <td>@if(contact.relationship() != null)${contact.relationship()}@else Not on file@endif</td>
                            <td class="b3c-num"><span data-pii-blur>${contact.phonePrimary()}</span>@if(contact.phoneAlternate() != null), <span data-pii-blur>${contact.phoneAlternate()}</span>@endif</td>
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

        <div class="b3c-sec-head"><span>Household</span><span class="b3c-sec-meta">An address change applies to everyone who lives there</span></div>
        @if(households.isEmpty())
            <p class="b3c-note">No household on file for this student.</p>
        @endif
        @for (var home : households)
            <table class="b3c-table">
                <caption class="b3c-sr-only">Household ${home.id()}</caption>
                <tbody>
                    <tr><th scope="row">Address</th><td>@if(home.addressLine() != null)<span data-pii-blur>${home.addressLine()}</span>@else Not on file@endif</td></tr>
                    <tr><th scope="row">Residency</th><td>@if(home.residencyVerifiedOn() != null)Verified ${home.residencyVerifiedOn().toString()}@else Needs verifying@endif</td></tr>
                    <tr><th scope="row">Lives here</th><td>@for(var member : home.members())<span data-pii-blur>${member.displayName()}</span>@if(!member.isStudent()) (guardian)@endif; @endfor</td></tr>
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
                @template.students.field(form = activeForm.equals("household") && form.v("householdId").isEmpty() ? form : FormState.empty(), name = "city", label = "City", prefix = "n-")
                @template.students.field(form = activeForm.equals("household") && form.v("householdId").isEmpty() ? form : FormState.empty(), name = "stateCode", label = "State", hint = "Two letters", prefix = "n-")
                @template.students.field(form = activeForm.equals("household") && form.v("householdId").isEmpty() ? form : FormState.empty(), name = "postalCode", label = "Postal code", prefix = "n-")
                @template.students.field(form = activeForm.equals("household") && form.v("householdId").isEmpty() ? form : FormState.empty(), name = "toHouseholdId", label = "Or join a household already on file", type = "number", hint = "Its household number, instead of an address", prefix = "n-")
                <div class="sx-actions"><button type="submit" class="sx-button" disabled="${!frame.canEdit()}">Save household</button></div>
            </form>
        </details>
    `,
    rail = @`
        <a class="b3c-primary sx-rail-primary" href="${frame.href("record")}">Back to Record</a>
        <h2 class="b3c-act-head">Record Actions</h2>
        <ul class="b3c-act-list">
            <li><a class="b3c-act-link" href="${frame.href("enrollments")}">Enrollment &amp; FTE</a></li>
            <li><a class="b3c-act-link" href="${frame.href("history")}">Change History</a></li>
        </ul>
    `
)
