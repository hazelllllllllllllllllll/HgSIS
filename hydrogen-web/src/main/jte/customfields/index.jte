@import java.util.List
@import org.hydrogen.domain.customfields.CustomFieldDataType
@import org.hydrogen.domain.customfields.CustomFieldDefinition
@import org.hydrogen.domain.customfields.CustomFieldEntityType
@import org.hydrogen.web.customfields.CustomFieldsController.CreateFieldForm
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param List<CustomFieldDefinition> definitions
@param CustomFieldEntityType[] entityTypes
@param CustomFieldDataType[] fieldTypes
@param CreateFieldForm form
@param String error
@param String notice
<%-- Custom fields: a full-width table of the definitions and the new-field form as its own flat box. Every field name is
     unchanged. --%>
@template.layout.b3c_shell(
    pageTitle = "Custom fields",
    heading = "Custom fields",
    districtName = districtName,
    schoolName = "District administration",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Roles",
    stepper = @`<span class="b3c-list-meta"><b class="b3c-num">${definitions.size()}</b> fields</span>`,
    headerActions = @`<a class="app-button app-button--main" href="#new-custom-field">@template.layout.icon(name = "add")New custom field</a>`,
    pivots = @`
        @template.layout.pivot(label = "Roles and permissions", href = "/district/roles")
        @template.layout.pivot(label = "AI settings", href = "/district/ai-settings")
        @template.layout.pivot(label = "Custom fields", href = "/district/custom-fields", current = true)
    `,
    main = @`
        <link rel="stylesheet" href="/css/students.css">
        <link rel="stylesheet" href="/css/ai.css">
        <div class="ai-page">
            @if (error != null)
                <p class="sx-problems" role="alert">${error}</p>
            @endif
            @if (notice != null)
                <p class="sx-notice" role="status">${notice}</p>
            @endif

            <section class="b3c-box b3c-box--flush" aria-labelledby="fields-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="fields-title">Defined custom fields</h2><span class="b3c-box__meta">${districtName} · zero runtime DDL</span></div>
                @if (definitions.isEmpty())
                    <p class="b3c-box__empty">No custom fields are defined yet.</p>
                @else
                    <div class="b3c-box__scroll">
                        <table class="b3c-table-wide">
                            <caption class="b3c-sr-only">Custom field definitions in this district</caption>
                            <thead>
                                <tr>
                                    <th scope="col">Entity</th>
                                    <th scope="col">Field key</th>
                                    <th scope="col">Label</th>
                                    <th scope="col">Type</th>
                                    <th scope="col">Required</th>
                                    <th scope="col">Status</th>
                                    <th scope="col"><span class="b3c-sr-only">Action</span></th>
                                </tr>
                            </thead>
                            <tbody>
                                @for (CustomFieldDefinition def : definitions)
                                    <tr>
                                        <td>${def.entityType().label()}</td>
                                        <td><code>${def.fieldKey()}</code></td>
                                        <td class="admin-list__name">${def.label()}</td>
                                        <td>${def.fieldType().label()}${def.options().isEmpty() ? "" : " (" + String.join(", ", def.options()) + ")"}</td>
                                        <td>${def.required() ? "Yes" : "No"}</td>
                                        <td>
                                            @if (def.active())
                                                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Active</span>
                                            @else
                                                <span class="b3c-chip">Inactive</span>
                                            @endif
                                        </td>
                                        <td class="b3c-table-wide__actions">
                                            @if (def.active())
                                                <form method="post" action="/district/custom-fields/${def.id()}/deactivate" class="sx-inline">
                                                    @template.layout.csrf()
                                                    <button type="submit" class="app-button app-button--standard">Deactivate</button>
                                                </form>
                                            @else
                                                <span class="b3c-quiet">Deactivated</span>
                                            @endif
                                        </td>
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif
            </section>

            <section class="b3c-box" id="new-custom-field" aria-labelledby="new-field-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="new-field-title">New custom field</h2><span class="b3c-box__meta">Stored in custom_fields_json and exposed via JSON_VALUE</span></div>
                <form method="post" action="/district/custom-fields">
                    @template.layout.csrf()
                    <div class="ai-config">
                        <label for="cf-entity">Entity</label>
                        <div>
                            <select id="cf-entity" name="entityType">
                                @for (CustomFieldEntityType et : entityTypes)
                                    <option value="${et.dbValue()}" selected="${et.dbValue().equals(form.entityType())}">${et.label()}</option>
                                @endfor
                            </select>
                        </div>
                        <label for="cf-key">Field key ([a-z0-9_]+)</label>
                        <div><input id="cf-key" name="fieldKey" type="text" maxlength="64" required value="${form.fieldKey()}"></div>
                        <label for="cf-label">Label</label>
                        <div><input id="cf-label" name="label" type="text" maxlength="120" required value="${form.label()}"></div>
                        <label for="cf-type">Data type</label>
                        <div>
                            <select id="cf-type" name="fieldType">
                                @for (CustomFieldDataType ft : fieldTypes)
                                    <option value="${ft.dbValue()}" selected="${ft.dbValue().equals(form.fieldType())}">${ft.label()}</option>
                                @endfor
                            </select>
                        </div>
                        <label for="cf-options">Select options (comma-separated)</label>
                        <div><input id="cf-options" name="options" type="text" value="${form.optionsText()}"></div>
                        <label for="cf-required">Required</label>
                        <div><input id="cf-required" name="required" type="checkbox" value="true" checked="${form.required()}"></div>
                        <label for="cf-searchable">Searchable</label>
                        <div><input id="cf-searchable" name="searchable" type="checkbox" value="true" checked="${form.searchable()}"></div>
                        <label for="cf-order">Sort order</label>
                        <div><input id="cf-order" name="sortOrder" type="number" value="${form.sortOrder()}"></div>
                    </div>
                    <div class="ai-form-actions"><button type="submit" class="app-button app-button--main">Create custom field</button></div>
                </form>
            </section>

            <section class="b3c-box" aria-labelledby="ddl-title">
                <div class="b3c-box__head"><h2 class="b3c-box__title" id="ddl-title">Zero runtime DDL</h2></div>
                <p class="ai-see">Active student custom fields appear immediately in reporting.student_custom_fields_v without altering tables; deactivating a field hides it immediately.</p>
            </section>
        </div>
    `
)
