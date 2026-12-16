@import java.util.List
@import org.hydrogen.domain.onboarding.LegacyImportModels.ImportJobDetail
@import org.hydrogen.domain.onboarding.LegacyImportModels.ImportJobSummary
@import org.hydrogen.domain.onboarding.LegacyImportModels.TargetField
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param ImportJobDetail job
@param String notice = null
@param String error = null
!{
    ImportJobSummary summary = job.summary();
}

@template.layout.b3c_shell(
    pageTitle = "Map CSV Columns",
    districtName = districtName,
    schoolName = "District-wide",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "Legacy Data Import",
    heading = "Interactive CSV Column Mapping",
    extraCss = extraCss,
    stepper = @``,
    pivots = @`@template.onboarding.pivots(activeTab = "import")`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/district/onboarding/import">@template.layout.icon(name = "arrow_back")Back to Import Hub</a>
    `,
    main = @`
    <div class="onb-page">
        @if (notice != null && !notice.isBlank())
            <div class="onb-banner onb-banner--ok" role="status">
                <div class="onb-banner__body">
                    @template.layout.icon(name = "check")
                    <div><p class="onb-banner__title">${notice}</p></div>
                </div>
            </div>
        @endif

        @if (error != null && !error.isBlank())
            <div class="onb-banner onb-banner--danger" role="alert">
                <div class="onb-banner__body">
                    @template.layout.icon(name = "warning")
                    <div><p class="onb-banner__title">${error}</p></div>
                </div>
            </div>
        @endif

        <section class="b3c-box" aria-labelledby="onb-map-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="onb-map-title">${summary.kind().displayLabel()} · <span class="onb-code">${summary.fileName()}</span></h2>
                <span class="b3c-box__meta b3c-num">Job #${summary.id()} · ${job.headers().size()} detected columns · ${summary.totalRows()} rows</span>
            </div>

            <div class="onb-stack">
                <div class="onb-target-legend" aria-label="Required Hydrogen fields">
                    <span class="onb-target-legend__title">Required fields:</span>
                    @for (TargetField tf : job.targetFields())
                        @if (tf.required())
                            <span class="onb-pill onb-pill--accent">${tf.label()}</span>
                        @endif
                    @endfor
                </div>

                <form method="post" action="/district/onboarding/import/${summary.id()}/map" class="onb-stack">
                    @template.layout.csrf()

                    @if (job.headers().isEmpty())
                        <p class="b3c-quiet">No CSV headers were detected in this file. Return to the Import Hub and upload a CSV file with a header row.</p>
                    @else
                        <div class="onb-map-grid" role="group" aria-label="CSV column mapping">
                            <div class="onb-map-head" aria-hidden="true">
                                <div>Source CSV Column</div>
                                <div>Sample Values (Up to 3 Rows)</div>
                                <div>Hydrogen Target Field</div>
                            </div>
                            @for (int i = 0; i < job.headers().size(); i++)
                                !{
                                    String header = job.headers().get(i);
                                    String mappedKey = job.columnMap().getOrDefault(header, "");
                                }
                                <div class="onb-map-row">
                                    <div>
                                        <div class="onb-map-col__name">${header}</div>
                                        <span class="onb-map-col__index">Column ${i + 1}</span>
                                        <input type="hidden" name="hdr_${i}" value="${header}">
                                    </div>
                                    <div class="onb-sample-list">
                                        !{int shown = 0;}
                                        @for (int r = 0; r < job.sampleRows().size() && r < 3; r++)
                                            !{
                                                List<String> row = job.sampleRows().get(r);
                                                String sampleVal = (row != null && i < row.size() && row.get(i) != null) ? row.get(i).trim() : "";
                                            }
                                            @if (!sampleVal.isEmpty())
                                                !{shown++;}
                                                <span class="onb-sample-val" data-pii-blur>${sampleVal}</span>
                                            @endif
                                        @endfor
                                        @if (shown == 0)
                                            <span class="onb-sample-empty">Blank in sample rows</span>
                                        @endif
                                    </div>
                                    <div class="onb-field">
                                        <label class="b3c-sr-only" for="col-map-${i}">Target field for ${header}</label>
                                        <select id="col-map-${i}" class="onb-select" name="col_${i}">
                                            <option value="" selected="${mappedKey == null || mappedKey.isBlank()}">Ignore column</option>
                                            @for (TargetField tf : job.targetFields())
                                                <option value="${tf.key()}" selected="${tf.key().equals(mappedKey)}">${tf.label()}${tf.required() ? " *" : ""}@if (tf.description() != null && !tf.description().isBlank()) — ${tf.description()}@endif</option>
                                            @endfor
                                        </select>
                                    </div>
                                </div>
                            @endfor
                        </div>
                    @endif

                    <div class="onb-form-grid">
                        <label class="onb-field onb-form-grid--full">
                            <span class="onb-field__label">Save as Reusable Mapping Profile (Optional)</span>
                            <input class="onb-input" type="text" name="saveProfileName" maxlength="120" placeholder="Leave blank for one-time mapping, or enter a name to export and reuse across districts">
                            <span class="onb-field__hint">Saved profiles can be exported as JSON from the Import Hub and shared with neighboring districts.</span>
                        </label>
                    </div>

                    <div class="onb-actions">
                        <a class="app-button app-button--text" href="/district/onboarding/import">Cancel</a>
                        <div class="onb-actions__group">
                            <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "fact_check")Run Dry-Run Preview</button>
                        </div>
                    </div>
                </form>
            </div>
        </section>
    </div>
    `
)
