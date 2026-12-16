(function () {
  "use strict";

  function bindPrintButtons() {
    var buttons = document.querySelectorAll("[data-print-now]");
    for (var i = 0; i < buttons.length; i++) {
      buttons[i].addEventListener("click", function () {
        window.print();
      });
    }
  }

  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", bindPrintButtons);
  } else {
    bindPrintButtons();
  }
})();
