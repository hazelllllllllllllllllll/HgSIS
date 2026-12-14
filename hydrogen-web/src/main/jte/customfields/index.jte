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
@template.layout.b3c_shell(
    pageTitle = "Custom fields",
    districtName = districtName,
    schoolName = "District administration",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Roles",
    stepper = @`<span class="b3c-list-meta"><b>${definitions.size()}</b> fields</span>`,
    tree = @`
        <ul class="b3c-tree-list">
            <li><a class="b3c-tree-item" href="/district/roles">Roles and permissions</a></li>
            <li><a class="b3c-tree-item" href="/district/ai-settings">AI settings</a></li>
            <li><span class="b3c-tree-item is-active" aria-current="page">Custom fields</span></li>
        </ul>
    `,
    main = @`
        <h1 class="b3c-name">Custom fields</h1>
        @if (error != null)
            <p class="b3c-flag b3c-flag-warn" role="alert">${error}</p>
        @endif
        @if (notice != null)
            <p class="b3c-flag" role="status">${notice}</p>
        @endif

        <div class="b3c-sec-head">
            <span>@template.layout.icon(name = "extension")Defined custom fields</span>
            <span class="b3c-sec-meta">${districtName} · zero runtime DDL</span>
        </div>
        @if (definitions.isEmpty())
            <p class="b3c-note">No custom fields are defined yet.</p>
        @else
            <table class="b3c-table">
                <caption class="b3c-sr-only">Custom field definitions in this district</caption>
                <thead>
                    <tr>
                        <th scope="col">Entity</th>
                        <th scope="col">Field key</th>
                        <th scope="col">Label</th>
                        <th scope="col">Type</th>
                        <th scope="col">Required</th>
                        <th scope="col">Status</th>
                        <th scope="col">Action</th>
                    </tr>
                </thead>
                <tbody>
                    @for (CustomFieldDefinition def : definitions)
                        <tr>
                            <td>${def.entityType().label()}</td>
                            <td><code>${def.fieldKey()}</code></td>
                            <td>${def.label()}</td>
                            <td>${def.fieldType().label()}${def.options().isEmpty() ? "" : " (" + String.join(", ", def.options()) + ")"}</td>
                            <td>${def.required() ? "Yes" : "No"}</td>
                            <td>${def.active() ? "Active" : "Inactive"}</td>
                            <td>
                                @if (def.active())
                                    <form method="post" action="/district/custom-fields/${def.id()}/deactivate">
                                        @template.layout.csrf()
                                        <button type="submit" class="b3c-tool">Deactivate</button>
                                    </form>
                                @else
                                    <span class="b3c-sec-meta">Deactivated</span>
                                @endif
                            </td>
                        </tr>
                    @endfor
                </tbody>
            </table>
        @endif

        <div class="b3c-sec-head" id="new-custom-field">
            <span>@template.layout.icon(name = "add")New custom field</span>
            <span class="b3c-sec-meta">Stored in custom_fields_json and exposed via JSON_VALUE</span>
        </div>
        <form method="post" action="/district/custom-fields">
            @template.layout.csrf()
            <table class="b3c-table">
                <tbody>
                    <tr>
                        <th scope="row"><label for="cf-entity">Entity</label></th>
                        <td>
                            <select id="cf-entity" name="entityType">
                                @for (CustomFieldEntityType et : entityTypes)
                                    <option value="${et.dbValue()}" selected="${et.dbValue().equals(form.entityType())}">${et.label()}</option>
                                @endfor
                            </select>
                        </td>
                    </tr>
                    <tr>
                        <th scope="row"><label for="cf-key">Field key ([a-z0-9_]+)</label></th>
                        <td><input id="cf-key" name="fieldKey" type="text" maxlength="64" required value="${form.fieldKey()}"></td>
                    </tr>
                    <tr>
                        <th scope="row"><label for="cf-label">Label</label></th>
                        <td><input id="cf-label" name="label" type="text" maxlength="120" required value="${form.label()}"></td>
                    </tr>
                    <tr>
                        <th scope="row"><label for="cf-type">Data type</label></th>
                        <td>
                            <select id="cf-type" name="fieldType">
                                @for (CustomFieldDataType ft : fieldTypes)
                                    <option value="${ft.dbValue()}" selected="${ft.dbValue().equals(form.fieldType())}">${ft.label()}</option>
                                @endfor
                            </select>
                        </td>
                    </tr>
                    <tr>
                        <th scope="row"><label for="cf-options">Select options (comma-separated)</label></th>
                        <td><input id="cf-options" name="options" type="text" value="${form.optionsText()}"></td>
                    </tr>
                    <tr>
                        <th scope="row"><label for="cf-required">Required</label></th>
                        <td><input id="cf-required" name="required" type="checkbox" value="true" checked="${form.required()}"></td>
                    </tr>
                    <tr>
                        <th scope="row"><label for="cf-searchable">Searchable</label></th>
                        <td><input id="cf-searchable" name="searchable" type="checkbox" value="true" checked="${form.searchable()}"></td>
                    </tr>
                    <tr>
                        <th scope="row"><label for="cf-order">Sort order</label></th>
                        <td><input id="cf-order" name="sortOrder" type="number" value="${form.sortOrder()}"></td>
                    </tr>
                </tbody>
            </table>
            <button type="submit" class="b3c-primary">Create custom field</button>
        </form>
    `,
    rail = @`
        <a class="b3c-primary" href="#new-custom-field">New custom field</a>
        <h2 class="b3c-act-head">Zero runtime DDL</h2>
        <p class="b3c-note">
            Active student custom fields appear immediately in reporting.student_custom_fields_v without altering tables; deactivating a field hides it immediately.
        </p>
    `
)
