@import gg.jte.Content
@import org.hydrogen.web.ui.shell.UiShellContext
@param String displayName
@param String generationCode = null
@param String sisId
@param String stateIdLabel = null
@param String stateId = null
@param String gradeLevel = null
@param String schoolName
@param String status
@param String statusLabel
@param Content extraMeta = null
@param Content extraFlags = null
@param String preferredName = null
@param Content actions = null
@param boolean compact = false
!{var terms = UiShellContext.terminology();}
!{var resolvedStateIdLabel = (stateIdLabel != null && !stateIdLabel.isBlank()) ? stateIdLabel : terms.stateIdLabel();}
<%-- The reusable student header, the same block on every page of a record: a 96x120 portrait frame (the l24-ui person
     glyph until the record has a photo), the name as the page's one title, one identity line, and chips whose words
     carry the state. compact is the smaller header (56x70 portrait, 23px name) for deep pages that need the height.
     actions are the buttons at the right, the main one last. --%>
<section class="b3c-strip${compact ? " b3c-strip--compact" : ""}" aria-label="Student">
    <div class="b3c-photo" aria-hidden="true">
        @template.layout.icon(name = "person", extraClass = "b3c-photo-icon")
    </div>
    <div class="b3c-strip-text">
        <h1 class="b3c-name"><span data-pii-blur>${displayName}</span>@if(generationCode != null) <span data-pii-blur>${generationCode}</span>@endif@if(preferredName != null)<small class="b3c-name__alias">goes by <span data-pii-blur>${preferredName}</span></small>@endif</h1>
        <p class="b3c-ids">
            <span>@if (gradeLevel != null)Grade <b class="b3c-num">${gradeLevel}</b>@else Grade not on file@endif</span>
            <span>${terms.localIdLabel()} <b class="b3c-num" data-pii-blur>${sisId}</b></span>
            <span>${resolvedStateIdLabel} @if (stateId != null)<b class="b3c-num" data-pii-blur>${stateId}</b>@else Not on file@endif</span>
            <span>Home ${terms.buildingSingular().toLowerCase(java.util.Locale.ROOT)} <b>${schoolName}</b></span>
            @if (extraMeta != null)<span>${extraMeta}</span>@endif
        </p>
        <div class="b3c-flags">
            @if ("active".equalsIgnoreCase(status))
                <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")${statusLabel}</span>
            @else
                <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "warning")${statusLabel}</span>
            @endif
            @if (extraFlags != null)${extraFlags}@endif
        </div>
    </div>
    @if (actions != null)
        <div class="b3c-strip-actions">${actions}</div>
    @endif
</section>
