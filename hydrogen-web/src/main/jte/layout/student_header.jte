@import gg.jte.Content
@import java.util.regex.Matcher
@import java.util.regex.Pattern
@import org.hydrogen.web.ui.shell.UiShellContext
@import org.springframework.web.context.request.RequestAttributes
@import org.springframework.web.context.request.RequestContextHolder
@import org.springframework.web.context.request.ServletRequestAttributes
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
@param Long studentId = null
!{var terms = UiShellContext.terminology();}
!{var resolvedStateIdLabel = (stateIdLabel != null && !stateIdLabel.isBlank()) ? stateIdLabel : terms.stateIdLabel();}
!{Long resolvedStudentId = (studentId != null && studentId > 0L) ? studentId : null;
  String photoNextPath = null;
  RequestAttributes reqAttrs = RequestContextHolder.getRequestAttributes();
  if (reqAttrs instanceof ServletRequestAttributes sra && sra.getRequest() != null) {
      String reqUri = sra.getRequest().getRequestURI();
      if (resolvedStudentId == null && reqUri != null) {
          Matcher m = Pattern.compile("/students/(\\d+)(?:/|$)").matcher(reqUri);
          if (m.find()) {
              try {
                  long parsedId = Long.parseLong(m.group(1));
                  if (parsedId > 0L) {
                      resolvedStudentId = parsedId;
                  }
              } catch (NumberFormatException ignored) {
                  // Leave null when path segment overflows long.
              }
          }
      }
      if (reqUri != null && !reqUri.isBlank()) {
          String qs = sra.getRequest().getQueryString();
          String fullLocal = (qs != null && !qs.isBlank()) ? (reqUri + "?" + qs) : reqUri;
          photoNextPath = UiShellContext.safeLocalPath(fullLocal);
      }
  }
  if (photoNextPath == null && resolvedStudentId != null) {
      photoNextPath = "/students/" + resolvedStudentId + "/record";
  }}
<%-- The reusable student header, the same block on every page of a record: a 96x120 portrait frame (the l24-ui person
     glyph until the record has a photo), the name as the page's one title, one identity line, and chips whose words
     carry the state. compact is the smaller header (56x70 portrait, 23px name) for deep pages that need the height.
     actions are the buttons at the right, the main one last. --%>
<section class="b3c-strip${compact ? " b3c-strip--compact" : ""}" aria-label="Student">
    <div class="b3c-photo">
        <div class="b3c-photo__frame" aria-hidden="true">
            @template.layout.icon(name = "person", extraClass = "b3c-photo-icon")
            @if (resolvedStudentId != null)
                <img class="b3c-photo__img" src="/students/${resolvedStudentId}/photo" alt="" data-pii-blur data-photo-fallback>
            @endif
        </div>
        @if (resolvedStudentId != null)
            <details class="b3c-photo-edit">
                <summary class="b3c-photo-edit__trigger" title="Update student photo" aria-label="Update student photo">
                    @template.layout.icon(name = "photo_camera")
                    <span class="b3c-photo-edit__trigger-label">Photo</span>
                </summary>
                <div class="b3c-photo-edit__panel">
                    <p class="b3c-photo-edit__heading">Student photo</p>
                    <form method="post" action="/students/${resolvedStudentId}/photo" enctype="multipart/form-data" class="b3c-photo-edit__form" data-no-boost>
                        @template.layout.csrf()
                        <input type="hidden" name="next" value="${photoNextPath}">
                        <label class="b3c-photo-edit__label" for="b3c-photo-file-${resolvedStudentId}">JPEG, PNG, or WebP (max 512 KB)</label>
                        <input id="b3c-photo-file-${resolvedStudentId}" class="b3c-photo-edit__file" type="file" name="photo" accept="image/jpeg,image/png,image/webp" required>
                        <div class="b3c-photo-edit__actions">
                            <button type="submit" class="b3c-photo-edit__btn b3c-photo-edit__btn--primary">Upload photo</button>
                        </div>
                    </form>
                    <form method="post" action="/students/${resolvedStudentId}/photo/delete" class="b3c-photo-edit__form" data-no-boost>
                        @template.layout.csrf()
                        <input type="hidden" name="next" value="${photoNextPath}">
                        <div class="b3c-photo-edit__actions">
                            <button type="submit" class="b3c-photo-edit__btn b3c-photo-edit__btn--danger">Remove photo</button>
                        </div>
                    </form>
                </div>
            </details>
        @endif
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
