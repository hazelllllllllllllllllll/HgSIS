/* Hydrogen SIS Student Cumulative Folder inline preview toggle.
   Progressive enhancement: preview links work natively without script.
   Strict CSP hygiene: textContent, attributes, classes, and hidden only; zero inline styles. */
(function () {
  "use strict";

  if (window.__hydrogenBound_studentDocuments) {
    return;
  }
  window.__hydrogenBound_studentDocuments = true;

  var activeTrigger = null;

  function findPane() {
    return document.querySelector("[data-sdoc-preview-pane]");
  }

  function clearSelectedRows() {
    var rows = document.querySelectorAll(".sdoc-row--selected");
    for (var i = 0; i < rows.length; i++) {
      rows[i].classList.remove("sdoc-row--selected");
    }
    var triggers = document.querySelectorAll("[data-sdoc-preview][aria-expanded]");
    for (var j = 0; j < triggers.length; j++) {
      triggers[j].setAttribute("aria-expanded", "false");
    }
  }

  function closePreview(restoreFocus) {
    var pane = findPane();
    if (!pane) {
      return;
    }
    var frame = pane.querySelector("[data-sdoc-preview-frame]");
    var img = pane.querySelector("[data-sdoc-preview-img]");
    if (frame) {
      frame.removeAttribute("src");
      frame.hidden = true;
    }
    if (img) {
      img.removeAttribute("src");
      img.alt = "";
      img.hidden = true;
    }
    pane.hidden = true;
    clearSelectedRows();
    if (restoreFocus && activeTrigger && document.contains(activeTrigger)) {
      activeTrigger.focus();
    }
    activeTrigger = null;
  }

  function openPreview(trigger) {
    var pane = findPane();
    if (!pane) {
      return false;
    }
    var previewUrl = trigger.getAttribute("href");
    if (!previewUrl || previewUrl.charAt(0) !== "/") {
      return false;
    }
    var title = trigger.getAttribute("data-sdoc-title") || "Document preview";
    var contentType = (trigger.getAttribute("data-sdoc-content-type") || "").toLowerCase();
    var metaText = trigger.getAttribute("data-sdoc-meta") || "";
    var downloadUrl = trigger.getAttribute("data-sdoc-download-url") || "";

    var titleEl = pane.querySelector("[data-sdoc-preview-title]");
    var metaEl = pane.querySelector("[data-sdoc-preview-meta]");
    var openLink = pane.querySelector("[data-sdoc-preview-open]");
    var downloadLink = pane.querySelector("[data-sdoc-preview-download]");
    var frame = pane.querySelector("[data-sdoc-preview-frame]");
    var img = pane.querySelector("[data-sdoc-preview-img]");

    if (titleEl) {
      titleEl.textContent = title;
    }
    if (metaEl) {
      metaEl.textContent = metaText;
    }
    if (openLink) {
      openLink.setAttribute("href", previewUrl);
    }
    if (downloadLink) {
      if (downloadUrl && downloadUrl.charAt(0) === "/") {
        downloadLink.setAttribute("href", downloadUrl);
        downloadLink.hidden = false;
      } else {
        downloadLink.hidden = true;
      }
    }

    var isImage = contentType.indexOf("image/") === 0;
    if (isImage && img) {
      if (frame) {
        frame.removeAttribute("src");
        frame.hidden = true;
      }
      img.setAttribute("src", previewUrl);
      img.alt = title;
      img.hidden = false;
    } else if (frame) {
      if (img) {
        img.removeAttribute("src");
        img.alt = "";
        img.hidden = true;
      }
      frame.setAttribute("title", title);
      frame.setAttribute("src", previewUrl);
      frame.hidden = false;
    }

    clearSelectedRows();
    var row = trigger.closest("tr");
    if (row) {
      row.classList.add("sdoc-row--selected");
    }
    trigger.setAttribute("aria-expanded", "true");
    activeTrigger = trigger;

    pane.hidden = false;
    var heading = pane.querySelector("[data-sdoc-preview-title]");
    if (heading && typeof heading.focus === "function") {
      heading.focus();
    }
    if (typeof pane.scrollIntoView === "function") {
      pane.scrollIntoView({ behavior: "auto", block: "nearest" });
    }
    return true;
  }

  document.addEventListener("click", function (event) {
    var target = event.target;
    if (!target || typeof target.closest !== "function") {
      return;
    }
    var previewTrigger = target.closest("[data-sdoc-preview]");
    if (previewTrigger) {
      if (event.metaKey || event.ctrlKey || event.shiftKey || event.altKey || event.button !== 0) {
        return;
      }
      if (openPreview(previewTrigger)) {
        event.preventDefault();
      }
      return;
    }

    var closeTrigger = target.closest("[data-sdoc-preview-close]");
    if (closeTrigger) {
      event.preventDefault();
      closePreview(true);
    }
  });

  document.addEventListener("keydown", function (event) {
    if (event.key === "Escape") {
      var pane = findPane();
      if (pane && !pane.hidden) {
        event.preventDefault();
        closePreview(true);
      }
    }
  });
})();
