@import java.util.List
@import java.util.Map
@import org.hydrogen.domain.olr.OlrModels.OlrCampaignFormView
@param List<OlrCampaignFormView> customForms
@param String lang = "en"
@param Map<String, String> submittedParams = Map.of()
@param String sectionHeading = "District programs and agreements"
@if (customForms != null && !customForms.isEmpty())
    <section class="olr-card" aria-labelledby="olr-custom-forms-heading">
        <div class="olr-card__head">
            <h2 class="olr-card__title" id="olr-custom-forms-heading">${sectionHeading}</h2>
            <span class="olr-badge olr-badge--submitted"><span class="b3c-num">${customForms.size()}</span></span>
        </div>
        <div class="olr-card__body olr-cf-stack">
            @for (var form : customForms)
                !{var copy = form.copyFor(lang);
                  String prefix = "cf_" + form.templateId() + "_";
                  String optRaw = submittedParams != null ? submittedParams.get(prefix + "opt") : null;
                  boolean optedYes = form.isRequired() || "yes".equalsIgnoreCase(optRaw) || "true".equalsIgnoreCase(optRaw);
                  boolean htmlReq = form.isRequired() && form.gradeLevels().isEmpty();}
                <div class="olr-cf-item">
                    <div class="olr-cf-item__head">
                        <div>
                            <h3 class="olr-cf-item__title">${copy.title()}</h3>
                            @if (!form.gradeLevels().isEmpty())
                                <p class="olr-cf-item__meta">Applies to grades: <span class="b3c-num">${form.gradeLevelsCsv()}</span></p>
                            @endif
                        </div>
                        <div class="olr-cf-item__badges">
                            @if (form.isRequired())
                                <span class="olr-badge olr-badge--open">Required</span>
                            @else
                                <span class="olr-badge olr-badge--submitted">Optional</span>
                            @endif
                        </div>
                    </div>

                    @if (copy.body() != null && !copy.body().isBlank())
                        <p class="olr-cf-item__body">${copy.body()}</p>
                    @endif

                    @if (!form.isRequired())
                        <fieldset class="olr-cf-opt">
                            <legend class="olr-label">Participation choice</legend>
                            <div class="olr-cf-radio-row">
                                <label class="olr-check">
                                    <input type="radio" name="${prefix}opt" value="yes" checked="${optedYes}">
                                    <span>Yes — enroll / complete this form</span>
                                </label>
                                <label class="olr-check">
                                    <input type="radio" name="${prefix}opt" value="no" checked="${!optedYes}">
                                    <span>No — skip for now</span>
                                </label>
                            </div>
                        </fieldset>
                    @endif

                    <div class="olr-grid">
                        @for (var field : form.fields())
                            !{String paramName = prefix + field.key();
                              String fieldId = "f_" + form.templateId() + "_" + field.key();
                              String fieldLabel = form.fieldLabel(field.key(), lang);
                              String savedVal = submittedParams != null && submittedParams.get(paramName) != null
                                      ? submittedParams.get(paramName)
                                      : (field.defaultValue() != null ? field.defaultValue() : "");
                              boolean fieldReq = htmlReq && field.required();
                              String fType = field.type() == null ? "text" : field.type();}
                            @if ("checkbox".equals(fType) || "attestation".equals(fType))
                                <div class="olr-field olr-field--full">
                                    <label class="olr-check" for="${fieldId}">
                                        <input id="${fieldId}" type="checkbox" name="${paramName}" value="true"
                                               checked="${"true".equalsIgnoreCase(savedVal)}"
                                               required="${fieldReq}">
                                        <span>${fieldLabel}@if (field.required()) <span class="olr-req" aria-hidden="true">*</span>@endif</span>
                                    </label>
                                </div>
                            @elseif ("yes_no".equals(fType))
                                <div class="olr-field olr-field--full">
                                    <label class="olr-label" for="${fieldId}">${fieldLabel}@if (field.required()) <span class="olr-req" aria-hidden="true">*</span>@endif</label>
                                    <select class="olr-select" id="${fieldId}" name="${paramName}" required="${fieldReq}">
                                        <option value="">-- Select --</option>
                                        <option value="yes" selected="${"yes".equalsIgnoreCase(savedVal)}">Yes</option>
                                        <option value="no" selected="${"no".equalsIgnoreCase(savedVal)}">No</option>
                                    </select>
                                </div>
                            @elseif ("select".equals(fType))
                                <div class="olr-field olr-field--full">
                                    <label class="olr-label" for="${fieldId}">${fieldLabel}@if (field.required()) <span class="olr-req" aria-hidden="true">*</span>@endif</label>
                                    <select class="olr-select" id="${fieldId}" name="${paramName}" required="${fieldReq}">
                                        <option value="">-- Select --</option>
                                        @for (var opt : field.options())
                                            <option value="${opt}" selected="${opt.equals(savedVal)}">${opt}</option>
                                        @endfor
                                    </select>
                                </div>
                            @elseif ("date".equals(fType))
                                <div class="olr-field">
                                    <label class="olr-label" for="${fieldId}">${fieldLabel}@if (field.required()) <span class="olr-req" aria-hidden="true">*</span>@endif</label>
                                    <input class="olr-input" id="${fieldId}" name="${paramName}" type="date"
                                           value="${savedVal}" required="${fieldReq}">
                                </div>
                            @elseif ("emergency_contact".equals(fType))
                                <div class="olr-field olr-field--full">
                                    <label class="olr-label" for="${fieldId}">${fieldLabel}@if (field.required()) <span class="olr-req" aria-hidden="true">*</span>@endif</label>
                                    <input class="olr-input" id="${fieldId}" name="${paramName}" type="text" maxlength="240"
                                           placeholder="Full name and phone number" value="${savedVal}" required="${fieldReq}">
                                </div>
                            @else
                                <div class="olr-field olr-field--full">
                                    <label class="olr-label" for="${fieldId}">${fieldLabel}@if (field.required()) <span class="olr-req" aria-hidden="true">*</span>@endif</label>
                                    <input class="olr-input" id="${fieldId}" name="${paramName}" type="text" maxlength="500"
                                           value="${savedVal}" required="${fieldReq}">
                                </div>
                            @endif
                        @endfor
                    </div>
                </div>
            @endfor
        </div>
    </section>
@endif
