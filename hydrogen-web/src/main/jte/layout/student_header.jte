@import gg.jte.Content
@param String displayName
@param String generationCode = null
@param String sisId
@param String stateIdLabel = "State ID"
@param String stateId = null
@param String gradeLevel = null
@param String schoolName
@param String status
@param String statusLabel
@param Content extraMeta = null
@param Content extraFlags = null
<section class="b3c-strip" aria-label="Student">
    <div class="b3c-photo" aria-hidden="true">
        @template.layout.icon(name = "person", extraClass = "b3c-photo-icon")
    </div>
    <div class="b3c-strip-text">
        <h1 class="b3c-name"><span data-pii-blur>${displayName}</span>@if(generationCode != null) <span data-pii-blur>${generationCode}</span>@endif</h1>
        <p class="b3c-ids">
            ID <span class="b3c-num" data-pii-blur>${sisId}</span>
            · ${stateIdLabel} @if (stateId != null)<span class="b3c-num" data-pii-blur>${stateId}</span>@else Not on file@endif
            · @if (gradeLevel != null)Grade <span class="b3c-num">${gradeLevel}</span>@else Grade not on file@endif
        </p>
        <p class="b3c-ids">Home: ${schoolName}@if (extraMeta != null) · ${extraMeta}@endif</p>
    </div>
    <div class="b3c-flags">
        <span class="b3c-flag@if (!"active".equalsIgnoreCase(status)) b3c-flag-warn@endif"><span class="b3c-dot" aria-hidden="true"></span>${statusLabel}</span>
        @if (extraFlags != null)${extraFlags}@endif
    </div>
</section>
