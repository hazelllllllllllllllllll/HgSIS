@import org.hydrogen.domain.classes.ClassWorkspaceModels.ClassHeaderContext
@import org.hydrogen.domain.classes.ClassWorkspaceModels.ClassSubBinderView
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param ClassHeaderContext header
@param ClassSubBinderView binder
@param String updatedLabel = null
@param String notice = null
@param String error = null
<%-- Sub Binder Tab (/classes/{sectionId}/sub-binder):
     Per-section emergency substitute plans, room routines, reliable student helpers, and neighbor contact. --%>
@template.layout.b3c_shell(
    pageTitle = "Sub Binder · " + header.courseCode() + " §" + header.sectionNumber(),
    districtName = districtName,
    schoolName = header.schoolName(),
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Classes",
    linkModuleCrumb = false,
    heading = null,
    stepper = @`
        <span class="b3c-list-meta">
            @if (binder.hasBinder())
                Sub Binder ready@if (updatedLabel != null) · Updated <span class="b3c-num">${updatedLabel}</span>@endif
            @else
                Not yet configured
            @endif
        </span>
    `,
    recordHeader = @`
        @template.classes.class_header(
            header = header,
            activeTab = "sub-binder"
        )
    `,
    pivots = @`
        @template.classes.class_pivots(
            header = header,
            activeTab = "sub-binder"
        )
    `,
    extraCss = "/css/class_workspace.css",
    main = @`
        <div class="cls-page" data-cls-sub-binder>
            @if (error != null)
                <div class="cls-banner cls-banner--danger" role="alert">
                    <div class="cls-banner__body">
                        @template.layout.icon(name = "error")
                        <div><p class="cls-banner__title">${error}</p></div>
                    </div>
                </div>
            @elseif (notice != null)
                <div class="cls-banner cls-banner--ok" role="status">
                    <div class="cls-banner__body">
                        @template.layout.icon(name = "check_circle")
                        <div><p class="cls-banner__title">${notice}</p></div>
                    </div>
                </div>
            @endif

            <div class="cls-info-bar">
                <div class="cls-info-bar__text">
                    @template.layout.icon(name = "menu_book")
                    <span>
                        <strong>Evergreen Classroom Sub Binder.</strong>
                        Notes saved here stay attached to this class section so covering staff have immediate routines, emergency plans, and a nearby contact.
                    </span>
                </div>
                <div class="cls-info-bar__actions">
                    <a class="app-button app-button--standard" href="/classes/${header.sectionId()}/print/roster">
                        @template.layout.icon(name = "article")Print Roster
                    </a>
                    <a class="app-button app-button--standard" href="/classes/${header.sectionId()}/print/blank-roll">
                        @template.layout.icon(name = "table_rows")Blank Roll Sheet
                    </a>
                </div>
            </div>

            <section class="b3c-box" aria-labelledby="cls-binder-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="cls-binder-title">
                        @template.layout.icon(name = "description")Substitute Plans &amp; Room Routines
                    </h2>
                    @if (binder.hasBinder() && updatedLabel != null)
                        <span class="b3c-box__meta">Last saved <span class="b3c-num">${updatedLabel}</span></span>
                    @endif
                </div>

                <form method="post" action="/classes/${header.sectionId()}/sub-binder" class="cls-form-grid">
                    @template.layout.csrf()

                    <div class="app-field cls-form-grid__full">
                        <label for="cls-emergency-notes">Emergency Sub Plans</label>
                        <textarea id="cls-emergency-notes"
                                  name="emergencyPlanNotes"
                                  class="app-field__input cls-textarea"
                                  rows="5"
                                  maxlength="2000"
                                  placeholder="Where backup lessons live, emergency drill exit route, and lockdown/evacuation folder location.">${binder.emergencyPlanNotes()}</textarea>
                        <p class="cls-field-hint">Up to 2,000 characters. Keep free of confidential clinical details.</p>
                    </div>

                    <div class="app-field cls-form-grid__full">
                        <label for="cls-room-routines">Room Routines &amp; Classroom Expectations</label>
                        <textarea id="cls-room-routines"
                                  name="roomRoutines"
                                  class="app-field__input cls-textarea"
                                  rows="5"
                                  maxlength="8000"
                                  placeholder="Bell-ringer procedure, restroom pass rules, device cart return, and dismissal routine.">${binder.roomRoutines()}</textarea>
                    </div>

                    <div class="app-field">
                        <label for="cls-reliable-helpers">Reliable Student Helpers</label>
                        <textarea id="cls-reliable-helpers"
                                  name="reliableHelpers"
                                  class="app-field__input cls-textarea"
                                  rows="3"
                                  maxlength="500"
                                  placeholder="First names of 2-3 dependable students who know room routines and AV setup.">${binder.reliableHelpers()}</textarea>
                    </div>

                    <div class="app-field">
                        <label for="cls-neighbor-contact">Neighbor Teacher &amp; Extension</label>
                        <input id="cls-neighbor-contact"
                               type="text"
                               name="neighborContact"
                               class="app-field__input"
                               maxlength="200"
                               value="${binder.neighborContact()}"
                               placeholder="e.g. Mr. Alvarez (Room 206, ext. 4206)">
                        <p class="cls-field-hint">Closest colleague or department lead to call for quick classroom help.</p>
                    </div>

                    <div class="cls-form-actions">
                        <button type="submit" class="app-button app-button--main">
                            @template.layout.icon(name = "save")Save Sub Binder
                        </button>
                    </div>
                </form>
            </section>
        </div>
    `
)
