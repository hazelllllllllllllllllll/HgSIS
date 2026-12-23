/* TeacherAccess Home — Hydrogen Orbit Interactive Prototype */
(function () {
  "use strict";

  const SECONDARY_SLOTS = [
    {
      id: "p1", code: "P1", label: "Period 1", title: "Biology", section: "BIO-101 §01",
      room: "214", time: "7:50 – 8:38", state: "done", roster: 26,
      submitted: true, present: 25, missingWork: 4, iepCount: 3, subBinderReady: true,
      elapsedPct: 100, remainingLabel: "Completed", bellLabel: "Ended 8:38 AM"
    },
    {
      id: "p2", code: "P2", label: "Period 2", title: "Biology", section: "BIO-101 §03",
      room: "214", time: "8:43 – 9:30", state: "done", roster: 24,
      submitted: true, present: 24, missingWork: 2, iepCount: 2, subBinderReady: true,
      elapsedPct: 100, remainingLabel: "Completed", bellLabel: "Ended 9:30 AM"
    },
    {
      id: "p3", code: "P3", label: "Period 3", title: "AP Biology", section: "BIO-301 §02",
      room: "214", time: "9:35 – 10:22", state: "now", roster: 28,
      submitted: false, present: 28, missingWork: 6, iepCount: 2, subBinderReady: true,
      elapsedPct: 68, remainingLabel: "14 min left", bellLabel: "Bell at 10:22 AM"
    },
    {
      id: "p4", code: "P4", label: "Period 4", title: "Planning & Prep", section: "Prep block",
      room: "214", time: "10:27 – 11:14", state: "prep", roster: 0,
      submitted: true, present: 0, missingWork: 0, iepCount: 0, subBinderReady: true,
      elapsedPct: 0, remainingLabel: "Up next", bellLabel: "Starts 10:27 AM"
    },
    {
      id: "p5", code: "P5", label: "Period 5", title: "Environmental Science", section: "ENV-201 §01",
      room: "214", time: "11:50 – 12:38", state: "later", roster: 25,
      submitted: false, present: 25, missingWork: 5, iepCount: 4, subBinderReady: true,
      elapsedPct: 0, remainingLabel: "Later today", bellLabel: "Starts 11:50 AM"
    },
    {
      id: "p6", code: "P6", label: "Period 6", title: "Honors Biology", section: "BIO-202 §04",
      room: "214", time: "12:43 – 1:30", state: "later", roster: 27,
      submitted: false, present: 27, missingWork: 3, iepCount: 1, subBinderReady: false,
      elapsedPct: 0, remainingLabel: "Later today", bellLabel: "Starts 12:43 PM"
    }
  ];

  const ELEMENTARY_SLOTS = [
    {
      id: "am", code: "AM", label: "Morning Roll-Call", title: "Homeroom 3B", section: "HR-03B §01",
      room: "108", time: "8:15 – 11:30", state: "now", roster: 23,
      submitted: true, present: 22, missingWork: 2, iepCount: 3, subBinderReady: true,
      elapsedPct: 42, remainingLabel: "12 min cutoff", bellLabel: "Kitchen cutoff 8:45 AM"
    },
    {
      id: "ela", code: "ELA", label: "Literacy Block", title: "Reading & Writing", section: "ELA-03 §02",
      room: "108", time: "8:45 – 10:15", state: "later", roster: 23,
      submitted: true, present: 22, missingWork: 3, iepCount: 3, subBinderReady: true,
      elapsedPct: 0, remainingLabel: "Next block", bellLabel: "Starts 8:45 AM"
    },
    {
      id: "spec", code: "PREP", label: "Specials / Prep", title: "Art (Ms. Patel)", section: "Prep block",
      room: "Art Rm", time: "10:15 – 11:00", state: "prep", roster: 0,
      submitted: true, present: 0, missingWork: 0, iepCount: 0, subBinderReady: true,
      elapsedPct: 0, remainingLabel: "45 min prep", bellLabel: "10:15 – 11:00 AM"
    },
    {
      id: "math", code: "MATH", label: "Core Math", title: "Grade 3 Math", section: "MTH-03 §02",
      room: "108", time: "11:00 – 12:00", state: "later", roster: 23,
      submitted: true, present: 22, missingWork: 4, iepCount: 3, subBinderReady: true,
      elapsedPct: 0, remainingLabel: "Before lunch", bellLabel: "Starts 11:00 AM"
    },
    {
      id: "pm", code: "PM", label: "Afternoon Roll-Call", title: "Homeroom 3B PM", section: "HR-03B §01",
      room: "108", time: "12:45 – 3:10", state: "later", roster: 23,
      submitted: false, present: 23, missingWork: 0, iepCount: 3, subBinderReady: true,
      elapsedPct: 0, remainingLabel: "Opens 12:45", bellLabel: "PM cutoff 1:05 PM"
    },
    {
      id: "dism", code: "DISM", label: "Dismissal Release", title: "3 Plan Changes", section: "Bus & Carline",
      room: "Gate B", time: "3:10 – 3:25", state: "later", roster: 23,
      submitted: false, present: 22, missingWork: 0, iepCount: 0, subBinderReady: true,
      elapsedPct: 0, remainingLabel: "3 changes", bellLabel: "Release 3:10 PM"
    }
  ];

  const ROSTER_SAMPLE = [
    { id: 1, name: "Aiden Alvarez", seat: "A1", code: "P", iep: false, note: "" },
    { id: 2, name: "Maya Brooks", seat: "A2", code: "P", iep: true, note: "Extended time (1.5x)" },
    { id: 3, name: "Caleb Chen", seat: "A3", code: "T", iep: false, note: "Arrived 4 min late" },
    { id: 4, name: "Nadia Diallo", seat: "A4", code: "P", iep: false, note: "" },
    { id: 5, name: "Ethan Flores", seat: "B1", code: "A", iep: false, note: "Unverified" },
    { id: 6, name: "Sofia Gallagher", seat: "B2", code: "P", iep: true, note: "Preferential seating near front" },
    { id: 7, name: "Liam Haddad", seat: "B3", code: "E", iep: false, note: "Clerk-locked: Medical" },
    { id: 8, name: "Zoe Kowalski", seat: "B4", code: "P", iep: false, note: "" },
    { id: 9, name: "Noah Okafor", seat: "C1", code: "P", iep: false, note: "" },
    { id: 10, name: "Hannah Patel", seat: "C2", code: "P", iep: false, note: "" }
  ];

  const state = {
    mode: "secondary",
    accent: "blue",
    projectionSafe: true,
    showLms: true,
    darkMode: false,
    selectedSlotId: "p3",
    queueFilter: "open",
    activeAttendanceSlotId: "p3",
    lunchSubmitted: false,
    lunchCounts: { hot: 13, cold: 4, sack: 1, milk: 2, home: 2 },
    hallPasses: [
      { id: "hp1", student: "Caleb Chen", destination: "Restroom (2nd Floor East)", secondsOut: 560, limitSeconds: 300 },
      { id: "hp2", student: "Hannah Patel", destination: "Health Clinic", secondsOut: 195, limitSeconds: 600 }
    ],
    receipts: [
      {
        id: "r1", student: "Maya Brooks", section: "AP Biology §02", plan: "IEP",
        accommodations: ["Extended time (1.5x) on quizzes and lab exams", "Small-group testing option", "Written copy of lab steps"],
        acknowledged: false
      },
      {
        id: "r2", student: "Sofia Gallagher", section: "AP Biology §02", plan: "504",
        accommodations: ["Preferential seating near front board", "Permission to use noise-reducing headphones during independent work"],
        acknowledged: false
      },
      {
        id: "r3", student: "Noah Okafor", section: "Biology §01", plan: "IEP",
        accommodations: ["Check for understanding before independent practice", "Chunked multi-step assignments"],
        acknowledged: true
      }
    ],
    todos: [
      {
        id: "t-att", group: "today", severity: "alert", count: "P3",
        title: "AP Biology §02 attendance not submitted",
        sub: "Started 9:35 AM · 10-minute grace window passed",
        actionLabel: "Take roll", actionType: "attendance", actionTarget: "p3",
        why: "Built-in attendance check triggers 10 minutes after period start when no attendance submission row exists for today.",
        status: "open"
      },
      {
        id: "t-hp", group: "today", severity: "alert", count: "+4m",
        title: "1 hallway pass is overdue",
        sub: "2nd Floor East Restroom · out 9 min (5 min limit)",
        actionLabel: "Check in", actionType: "return-overdue",
        why: "Digital Hall Pass alerts the issuing teacher when an active pass passes the destination time threshold.",
        status: "open"
      },
      {
        id: "t-iep", group: "upcoming", severity: "warn", count: "2",
        title: "Accommodation read-receipts awaiting sign-off",
        sub: "Tier 1 classroom supports · required before Friday",
        actionLabel: "Review", actionType: "receipts",
        why: "Two students on your active roster have updated IEP/504 classroom accommodations awaiting your 1-click confirmation.",
        status: "open"
      },
      {
        id: "t-grades", group: "upcoming", severity: "warn", count: "2d",
        title: "Quarter 2 term marks due Friday at 3:00 PM",
        sub: "4 of 5 sections synced · AP Biology has 6 missing scores",
        actionLabel: "Gradebook", actionType: "toast", actionTarget: "Opening AP Biology §02 Gradebook (6 missing scores highlighted)",
        why: "Grading period Q2 closes Dec 25; syncing term marks locks transcript grades for high school credit courses.",
        status: "open"
      },
      {
        id: "t-sub", group: "upcoming", severity: "info", count: "1",
        title: "Sub binder missing for Honors Biology §04",
        sub: "Emergency plans & room routines not yet saved",
        actionLabel: "Set up", actionType: "toast", actionTarget: "Opening Sub Binder for Honors Biology §04",
        why: "4 of 5 sections have evergreen sub plans attached; Honors Biology §04 has no substitute binder entry yet.",
        status: "open"
      },
      {
        id: "t-sched", group: "signals", severity: "info", count: "2",
        title: "Recent schedule changes in your classes",
        sub: "1 student added to P5 Environmental Science, 1 dropped from P1",
        actionLabel: "Roster", actionType: "toast", actionTarget: "Opening Environmental Science §01 Roster (1 newly added student highlighted)",
        why: "Tracks student schedule adds and drops across your active sections over the last 3 instructional days.",
        status: "open"
      }
    ],
    lastUndo: null
  };

  const PAIN_POINTS = [
    {
      title: "1. Teachers live inside 'Administrative Portal'",
      ref: "orbit_chrome.jte · ShellNavigation.java",
      problem: "Family Portal and Student Portal get their own calm shell, while teachers land in the 2-deck admin chrome with 10 mega-menu areas and office utilities.",
      fix: "Orbit 2-deck chromatic chrome re-scoped strictly to TeacherAccess with only the 6 daily classroom destinations.",
      target: ".orbit-header"
    },
    {
      title: "2. Home Live Tiles are 100% admin/ops — empty for teachers",
      ref: "HomeLiveTileModels.java · HomeLiveTileService.java",
      problem: "All 7 built-in tiles (Integrations, Cafeteria POS, Sub Coverage, SPED Compliance, Comms Health) require office permissions, leaving teachers with zero live tiles.",
      fix: "Colourful sharp Teacher Live Tiles: Hall Passes, Grading & Term Marks, IEP/504 Compliance, and Families & Conferences.",
      target: "#pulse-section"
    },
    {
      title: "3. No visual bell timeline, prep awareness, or bell countdown",
      ref: "home/index.jte · TeacherNowService.java",
      problem: "Teachers see only one card and must scroll below tiles to a dense table. Planning periods aren't modeled and minutes-to-bell isn't shown.",
      fix: "Full-width sharp bell schedule strip with live progress bar, prep block clarity, and instant period preview.",
      target: "#timeline-section"
    },
    {
      title: "4. Classroom workflows fragmented across 6+ menus",
      ref: "classes/index.jte · hallpass · pbis · sped/receipts_my.jte",
      problem: "Attendance, Seating, Gradebook, Roster, Hall Pass, PBIS 1-Tap, Sub Binder, and Accommodation Receipts are scattered across 5+ admin areas.",
      fix: "Solid Chromatic Command Deck + My Classes table + colourful 1-tap Quick Tool Tiles and inline drawers.",
      target: "#command-deck"
    },
    {
      title: "5. Two separate privacy controls on classroom smartboards",
      ref: "b3c_shell.jte · classes/roster.jte",
      problem: "Privacy Mode blur is buried inside the account dropdown while Private Desk Mode is a separate toggle only on Roster.",
      fix: "Single 1-click green Projection-Safe toggle pinned in Orbit Deck 1 that live-masks PII and IEP flags everywhere.",
      target: "#privacy-toggle"
    },
    {
      title: "6. Full-height To-Do rail with dead /students links",
      ref: "BuiltInTodoRules.java · home_tiles.css",
      problem: "The old To-Do rail reloads on every dismiss and emits href=null when teachers lack students.menu.",
      fix: "Signature Hydrogen burnt-orange To Do panel with grouped priorities, teacher-scoped inline actions, Why?, and instant Done/Snooze + Undo.",
      target: "#queue-section"
    },
    {
      title: "7. Elementary K–5 workflows invisible on Home",
      ref: "elementary_rollcall.jte · dismissal_homeroom.jte",
      problem: "AM/PM Roll-Call cutoffs, 1-click Lunch Count totals, and Afternoon Dismissal Changes never surface on Teacher Home.",
      fix: "Switch to 'K–5 Elementary' in Deck 2 to preview Homeroom AM/PM cutoffs, inline Lunch Counter sync, and Dismissal Changes.",
      target: "#mode-elementary"
    },
    {
      title: "8. Unified Orbit identity without admin clutter",
      ref: "skins/orbit.css · home_tiles.css",
      problem: "Teachers need Hydrogen Orbit's iconic sharp flat tiles and semantic color clarity — organized around classroom urgency instead of office modules.",
      fix: "Sharp 0px Orbit geometry, live semantic tile color shifts (Red -> Green when passes clear, Orange -> Teal when receipts are signed), and district accent swatches.",
      target: "#tools-section"
    }
  ];

  function currentSlots() {
    return state.mode === "elementary" ? ELEMENTARY_SLOTS : SECONDARY_SLOTS;
  }

  function selectedSlot() {
    const slots = currentSlots();
    return slots.find((s) => s.id === state.selectedSlotId) || slots[0];
  }

  function formatDuration(totalSec) {
    const m = Math.floor(totalSec / 60);
    const s = totalSec % 60;
    return `${m}:${String(s).padStart(2, "0")}`;
  }

  let toastTimer = null;
  function showToast(message, undoFn) {
    const el = document.getElementById("toast");
    const msg = document.getElementById("toast-msg");
    const undo = document.getElementById("toast-undo");
    msg.textContent = message;
    state.lastUndo = undoFn || null;
    undo.hidden = !undoFn;
    el.hidden = false;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => { el.hidden = true; }, 4500);
  }

  function openOverlay(id) {
    const el = document.getElementById(id);
    if (el) el.hidden = false;
  }

  function closeOverlay(id) {
    const el = document.getElementById(id);
    if (el) el.hidden = true;
  }

  function spotlightElement(selector) {
    closeOverlay("audit-backdrop");
    const target = document.querySelector(selector);
    if (!target) return;
    target.scrollIntoView({ behavior: "smooth", block: "center" });
    target.classList.add("is-spotlight");
    setTimeout(() => target.classList.remove("is-spotlight"), 2200);
  }

  // ---- Renderers ----

  function renderHeaderMeta() {
    const slots = currentSlots();
    const attendanceSlots = slots.filter((s) => s.roster > 0 && s.id !== "dism");
    const submittedCount = attendanceSlots.filter((s) => s.submitted).length;

    document.getElementById("brand-context").textContent =
      state.mode === "elementary"
        ? "Oakridge Elementary · Trimester 2 · Regular Day"
        : "Northview High School · Quarter 2 · Day A";

    document.getElementById("user-initials").textContent = state.mode === "elementary" ? "ER" : "JM";
    document.getElementById("user-name").textContent = state.mode === "elementary" ? "Elena Rivera" : "Jordan Mercer";

    document.getElementById("day-schedule-label").textContent =
      state.mode === "elementary" ? "Elementary AM/PM · Lunch cutoff 8:45 AM" : "Regular Bell · Day A";

    document.getElementById("day-attendance-summary").textContent =
      state.mode === "elementary"
        ? `AM ${slots[0].submitted ? "submitted" : "open"} · PM opens 12:45 PM`
        : `${submittedCount} of ${attendanceSlots.length} classes submitted`;

    document.getElementById("nav-class-count").textContent = String(attendanceSlots.length);
    document.getElementById("nav-hallpass-count").textContent = String(state.hallPasses.length);
    document.getElementById("nav-hallpass-count").hidden = state.hallPasses.length === 0;

    document.getElementById("timeline-clock").textContent =
      state.mode === "elementary"
        ? "8:33 AM · Homeroom 3B · Lunch count closes in 12 min"
        : "10:08 AM · Period 3 in progress · 14 min to bell";
  }

  function renderTimeline() {
    const grid = document.getElementById("timeline-grid");
    const slots = currentSlots();

    grid.innerHTML = slots.map((slot) => {
      const isSelected = slot.id === state.selectedSlotId;
      const cls = [
        "ta-slot",
        slot.state === "now" ? "is-now" : "",
        slot.state === "done" ? "is-done" : "",
        slot.state === "prep" ? "is-prep" : "",
        isSelected ? "is-selected" : ""
      ].filter(Boolean).join(" ");

      let badgeHtml = `<span class="ta-slot__badge ta-slot__badge--muted">${slot.remainingLabel}</span>`;
      if (slot.state === "prep") {
        badgeHtml = `<span class="ta-slot__badge ta-slot__badge--muted">Prep</span>`;
      } else if (slot.id === "dism") {
        badgeHtml = `<span class="ta-slot__badge ta-slot__badge--warn">3 changes</span>`;
      } else if (slot.submitted) {
        badgeHtml = `<span class="ta-slot__badge ta-slot__badge--ok">Done</span>`;
      } else if (slot.state === "now") {
        badgeHtml = `<span class="ta-slot__badge ta-slot__badge--warn">Roll due</span>`;
      }

      const progressHtml = slot.state === "now"
        ? `<div class="ta-slot__progress" aria-hidden="true"><div class="ta-slot__progress-bar" style="width:${slot.elapsedPct}%"></div></div>`
        : "";

      return `
        <button type="button" class="${cls}" role="tab" aria-selected="${isSelected}" data-select-slot="${slot.id}">
          <span class="ta-slot__top">
            <span class="ta-slot__code num">${slot.code}${slot.state === "now" ? " · Now" : ""}</span>
            ${badgeHtml}
          </span>
          <span class="ta-slot__title">${slot.title}</span>
          <span class="ta-slot__time num">${slot.time}</span>
          ${progressHtml}
        </button>
      `;
    }).join("");
  }

  function renderCommandDeck() {
    const el = document.getElementById("command-deck");
    const slot = selectedSlot();

    el.className = "ta-command" +
      (slot.state === "prep" ? " ta-command--prep" : "") +
      (slot.id === "dism" ? " ta-command--dism" : "") +
      (slot.submitted && slot.state !== "prep" && slot.id !== "dism" ? " ta-command--done" : "");

    if (slot.state === "prep") {
      const nextSlot = currentSlots().find((s) => s.state === "later" && s.roster > 0);
      el.innerHTML = `
        <div class="ta-command__top">
          <div>
            <p class="ta-command__kicker">Planning period · ${slot.label}</p>
            <h2 class="ta-command__title">${slot.title}</h2>
            <p class="ta-command__meta">
              <span class="num">${slot.time}</span>
              <span>·</span>
              <span>Room ${slot.room}</span>
              ${nextSlot ? `<span>·</span><span>Next: <strong>${nextSlot.code} ${nextSlot.title}</strong> (${nextSlot.time})</span>` : ""}
            </p>
          </div>
          <div class="ta-command__countdown">
            <span class="ta-countdown__time num">47 min</span>
            <span class="ta-countdown__sub">Prep window</span>
          </div>
        </div>
        <div class="ta-status-row">
          <span class="ta-hero-chip">6 missing scores to review</span>
          <span class="ta-hero-chip ta-hero-chip--solid-warn">2 accommodation receipts pending</span>
          <span class="ta-hero-chip">1 sub binder incomplete</span>
        </div>
        <div class="ta-command__actions">
          <button type="button" class="hero-btn hero-btn--calm-primary" id="cmd-receipts-btn">Review accommodation receipts</button>
          <button type="button" class="hero-btn hero-btn--calm-ghost" data-toast-msg="Opening Gradebook missing-work queue">Gradebook queue</button>
          <button type="button" class="hero-btn hero-btn--calm-ghost" data-toast-msg="Opening Sub Binder for Honors Biology §04">Finish sub binder</button>
        </div>
      `;
      const recBtn = document.getElementById("cmd-receipts-btn");
      if (recBtn) recBtn.addEventListener("click", openReceiptsDrawer);
      return;
    }

    if (slot.id === "dism") {
      el.innerHTML = `
        <div class="ta-command__top">
          <div>
            <p class="ta-command__kicker">Homeroom Dismissal · Gate B</p>
            <h2 class="ta-command__title">3 afternoon dismissal changes today</h2>
            <p class="ta-command__meta">
              <span class="num">22</span> students on campus · <span class="num">1</span> early checkout · <span class="num">3</span> changed from usual plan
            </p>
          </div>
          <div class="ta-command__countdown">
            <span class="ta-countdown__time num">3:10 PM</span>
            <span class="ta-countdown__sub">Release bell</span>
          </div>
        </div>
        <ul class="ht-tile__list" style="margin-top:0">
          <li class="ht-tile__row">
            <div class="ht-tile__row-main">
              <span class="ht-tile__row-name" data-pii>Owen Ramirez</span>
              <span class="ht-tile__row-meta">Carline Tag #418 (Usually Bus 14) · Approved by Front Desk</span>
            </div>
            <span class="ht-tile__badge ht-tile__badge--warn">Changed</span>
          </li>
          <li class="ht-tile__row">
            <div class="ht-tile__row-main">
              <span class="ht-tile__row-name" data-pii>Chloe Bennett</span>
              <span class="ht-tile__row-meta">After-School Club (Usually Carline) · Parent Portal request</span>
            </div>
            <span class="ht-tile__badge ht-tile__badge--warn">Changed</span>
          </li>
          <li class="ht-tile__row ht-tile__row--urgent">
            <div class="ht-tile__row-main">
              <span class="ht-tile__row-name" data-pii>Marcus Lee</span>
              <span class="ht-tile__row-meta">Early pickup 2:15 PM · Dental appointment</span>
            </div>
            <span class="ht-tile__badge ht-tile__badge--alert">Early Out</span>
          </li>
        </ul>
        <div class="ta-command__actions">
          <button type="button" class="hero-btn hero-btn--primary" data-toast-msg="Printing Homeroom 3B dismissal release clipboard">Print release clipboard</button>
          <button type="button" class="hero-btn hero-btn--ghost" data-toast-msg="Opening full Homeroom Dismissal board">Open dismissal board</button>
        </div>
      `;
      return;
    }

    const kickerState = slot.state === "now" ? "Happening now" : (slot.state === "done" ? "Completed earlier" : "Scheduled today");
    const attChip = slot.submitted
      ? `<span class="ta-hero-chip ta-hero-chip--solid-ok num">Attendance submitted · ${slot.present}/${slot.roster} P</span>`
      : `<span class="ta-hero-chip ta-hero-chip--solid-warn">Attendance not taken</span>`;

    const iepChip = slot.iepCount > 0
      ? `<span class="ta-hero-chip num" data-pii-badge>${slot.iepCount} IEP / 504 supports</span>`
      : "";

    const binderChip = slot.subBinderReady
      ? `<span class="ta-hero-chip">Sub binder ready</span>`
      : `<span class="ta-hero-chip ta-hero-chip--solid-warn">Sub binder needed</span>`;

    const totalMeals = state.lunchCounts.hot + state.lunchCounts.cold + state.lunchCounts.sack;
    const lunchStripHtml = (state.mode === "elementary" && slot.id === "am")
      ? `
        <div class="ta-lunch-strip" aria-label="1-click classroom lunch count">
          <div class="ta-lunch-counts">
            ${["hot", "cold", "sack", "milk", "home"].map((k) => `
              <div class="ta-lunch-item">
                <span class="ta-lunch-item__label">${k}</span>
                <span class="ta-lunch-item__val num">
                  <button type="button" class="ta-mini-step" data-lunch-step="${k}:-1" aria-label="Decrease ${k}">-</button>
                  <span>${state.lunchCounts[k]}</span>
                  <button type="button" class="ta-mini-step" data-lunch-step="${k}:1" aria-label="Increase ${k}">+</button>
                </span>
              </div>
            `).join("")}
          </div>
          <button type="button" class="hero-btn ${state.lunchSubmitted ? "hero-btn--ghost" : "hero-btn--primary"}" id="submit-lunch-btn">
            ${state.lunchSubmitted ? `Synced to kitchen (${totalMeals} meals)` : `Send lunch count (${totalMeals} meals)`}
          </button>
        </div>
      `
      : "";

    el.innerHTML = `
      <div class="ta-command__top">
        <div>
          <p class="ta-command__kicker">${kickerState} · ${slot.label}</p>
          <h2 class="ta-command__title">${slot.title}</h2>
          <p class="ta-command__meta">
            <span class="num">${slot.section}</span>
            <span>·</span>
            <span>Room ${slot.room}</span>
            <span>·</span>
            <span class="num">${slot.time}</span>
            <span>·</span>
            <span class="num">${slot.roster} students</span>
          </p>
        </div>
        <div class="ta-command__countdown">
          <span class="ta-countdown__time num">${slot.remainingLabel}</span>
          <span class="ta-countdown__sub">${slot.bellLabel}</span>
          ${slot.state === "now" ? `<div class="ta-countdown__bar" aria-hidden="true"><div class="ta-countdown__fill" style="width:${slot.elapsedPct}%"></div></div>` : ""}
        </div>
      </div>

      <div class="ta-status-row">
        ${attChip}
        <span class="ta-hero-chip num">${slot.missingWork} missing assignments</span>
        ${iepChip}
        ${binderChip}
      </div>

      ${lunchStripHtml}

      <div class="ta-command__actions">
        <button type="button" class="hero-btn hero-btn--primary" data-open-attendance="${slot.id}">
          ${slot.submitted ? "Review attendance" : "Take attendance"}
        </button>
        <button type="button" class="hero-btn hero-btn--ghost" data-toast-msg="Opening Gradebook for ${slot.title} (${slot.section})">Gradebook</button>
        <button type="button" class="hero-btn hero-btn--ghost" data-toast-msg="Opening Seating Chart for ${slot.title}">Seating</button>
        <button type="button" class="hero-btn hero-btn--ghost" data-toast-msg="Opening Roster & Supports for ${slot.title}">Roster</button>
        <button type="button" class="hero-btn hero-btn--ghost" id="cmd-hallpass-btn">Hall pass</button>
        <button type="button" class="hero-btn hero-btn--ghost" id="cmd-pbis-btn">PBIS 1-tap</button>
      </div>
    `;

    const hpBtn = document.getElementById("cmd-hallpass-btn");
    if (hpBtn) hpBtn.addEventListener("click", () => openOverlay("hallpass-backdrop"));
    const pbisBtn = document.getElementById("cmd-pbis-btn");
    if (pbisBtn) pbisBtn.addEventListener("click", () => openOverlay("pbis-backdrop"));

    const lunchBtn = document.getElementById("submit-lunch-btn");
    if (lunchBtn) {
      lunchBtn.addEventListener("click", () => {
        state.lunchSubmitted = true;
        renderCommandDeck();
        const meals = state.lunchCounts.hot + state.lunchCounts.cold + state.lunchCounts.sack;
        showToast(`Homeroom 3B lunch count (${meals} kitchen meals) synced to cafeteria`);
      });
    }
  }

  function renderPulseTiles() {
    const grid = document.getElementById("pulse-grid");
    const pendingReceipts = state.receipts.filter((r) => !r.acknowledged).length;
    const overdueCount = state.hallPasses.filter((p) => p.secondsOut > p.limitSeconds).length;

    const hallPassTone = overdueCount > 0 ? "ht-tile--red" : (state.hallPasses.length > 0 ? "ht-tile--blue" : "ht-tile--green");
    const hallPassBadge = overdueCount > 0
      ? `<span class="ht-tile__badge ht-tile__badge--alert num">${overdueCount} Overdue</span>`
      : `<span class="ht-tile__badge">${state.hallPasses.length === 0 ? "All In Room" : "On Time"}</span>`;

    const hallPassRows = state.hallPasses.length === 0
      ? `<li class="ht-tile__row"><span class="ht-tile__row-meta">All students are currently in the classroom.</span></li>`
      : state.hallPasses.map((p) => {
          const isOverdue = p.secondsOut > p.limitSeconds;
          return `
            <li class="ht-tile__row ${isOverdue ? "ht-tile__row--urgent" : ""}">
              <div class="ht-tile__row-main">
                <span class="ht-tile__row-name" data-pii>${p.student}</span>
                <span class="ht-tile__row-meta">${p.destination} · <span class="num" data-pass-timer="${p.id}">${formatDuration(p.secondsOut)}</span>${isOverdue ? " · Overdue" : ""}</span>
              </div>
              <button type="button" class="ht-tile__row-btn" data-return-pass="${p.id}">Check in</button>
            </li>
          `;
        }).join("");

    const firstTileHtml = state.mode === "elementary"
      ? `
        <article class="ht-tile ht-tile--orange">
          <div class="ht-tile__top">
            <span class="ht-tile__kicker">
              <svg class="icon icon--sm" viewBox="0 0 24 24"><path d="M5 17h14v-5l-2-5H7l-2 5v5z"/><circle cx="7.5" cy="17.5" r="1.5"/><circle cx="16.5" cy="17.5" r="1.5"/></svg>
              <span>Dismissal</span>
            </span>
            <span class="ht-tile__badge ht-tile__badge--warn">3 Changes</span>
          </div>
          <div class="ht-tile__main">
            <h3 class="ht-tile__title">Afternoon Dismissal</h3>
            <p class="ht-tile__value num">3 changes</p>
            <p class="ht-tile__sub">1 early checkout · 2 mode swaps · Gate B</p>
            <ul class="ht-tile__list">
              <li class="ht-tile__row">
                <div class="ht-tile__row-main">
                  <span class="ht-tile__row-name" data-pii>Owen Ramirez</span>
                  <span class="ht-tile__row-meta">Carline #418 (Usually Bus 14)</span>
                </div>
                <span class="ht-tile__row-meta">Approved</span>
              </li>
              <li class="ht-tile__row ht-tile__row--urgent">
                <div class="ht-tile__row-main">
                  <span class="ht-tile__row-name" data-pii>Marcus Lee</span>
                  <span class="ht-tile__row-meta">Early pickup 2:15 PM</span>
                </div>
                <span class="ht-tile__row-meta">Front Desk</span>
              </li>
            </ul>
          </div>
          <div class="ht-tile__foot">
            <button type="button" class="ht-tile__action" data-select-slot="dism">Inspect dismissal roster ›</button>
            <button type="button" class="ht-tile__action" data-toast-msg="Printing Homeroom 3B dismissal release sheet">Print</button>
          </div>
        </article>
      `
      : `
        <article class="ht-tile ${hallPassTone}">
          <div class="ht-tile__top">
            <span class="ht-tile__kicker">
              <svg class="icon icon--sm" viewBox="0 0 24 24"><circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/></svg>
              <span>Hall Pass</span>
            </span>
            ${hallPassBadge}
          </div>
          <div class="ht-tile__main">
            <h3 class="ht-tile__title">Active Hall Passes</h3>
            <p class="ht-tile__value num">${state.hallPasses.length} out</p>
            <p class="ht-tile__sub">2nd Floor Restroom 2/4 · Clinic open</p>
            <ul class="ht-tile__list">${hallPassRows}</ul>
          </div>
          <div class="ht-tile__foot">
            <button type="button" class="ht-tile__action" id="pulse-issue-hp">+ Issue pass ›</button>
            <button type="button" class="ht-tile__action" data-toast-msg="Launching Classroom Hall Pass Kiosk">Open kiosk</button>
          </div>
        </article>
      `;

    const complianceTone = pendingReceipts > 0 ? "ht-tile--orange" : "ht-tile--teal";
    const complianceBadge = pendingReceipts > 0
      ? `<span class="ht-tile__badge ht-tile__badge--warn num">${pendingReceipts} To Sign</span>`
      : `<span class="ht-tile__badge">All Signed</span>`;

    grid.innerHTML = `
      ${firstTileHtml}

      <article class="ht-tile ht-tile--indigo">
        <div class="ht-tile__top">
          <span class="ht-tile__kicker">
            <svg class="icon icon--sm" viewBox="0 0 24 24"><path d="M3 3v18h18"/><path d="M7 14l4-4 3 3 5-6"/></svg>
            <span>Gradebook</span>
          </span>
          <span class="ht-tile__badge ht-tile__badge--warn">Due in 2d</span>
        </div>
        <div class="ht-tile__main">
          <h3 class="ht-tile__title">Grading &amp; Term Marks</h3>
          <p class="ht-tile__value num">20 missing</p>
          <p class="ht-tile__sub">Across 5 sections · 4 of 5 synced for Q2</p>
          <ul class="ht-tile__list">
            <li class="ht-tile__row">
              <div class="ht-tile__row-main">
                <span class="ht-tile__row-name">AP Biology §02 · Respiration Lab</span>
                <span class="ht-tile__row-meta">6 missing · 3 below 70%</span>
              </div>
              <button type="button" class="ht-tile__row-btn" data-toast-msg="Opening Missing-Work Family Check-In for AP Biology §02">Nudge</button>
            </li>
            <li class="ht-tile__row">
              <div class="ht-tile__row-main">
                <span class="ht-tile__row-name">Q2 Term Marks Sync</span>
                <span class="ht-tile__row-meta">Closes Fri Dec 25 · 3:00 PM</span>
              </div>
              <span class="ht-tile__row-meta num">80% ready</span>
            </li>
          </ul>
        </div>
        <div class="ht-tile__foot">
          <button type="button" class="ht-tile__action" data-toast-msg="Opening Gradebook for AP Biology §02">Open gradebook ›</button>
          <button type="button" class="ht-tile__action" data-toast-msg="Opening Missing-Work Outreach">Outreach</button>
        </div>
      </article>

      <article class="ht-tile ${complianceTone}">
        <div class="ht-tile__top">
          <span class="ht-tile__kicker">
            <svg class="icon icon--sm" viewBox="0 0 24 24"><path d="M9 11l3 3L22 4"/><path d="M20 12v7a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h9"/></svg>
            <span>Compliance</span>
          </span>
          ${complianceBadge}
        </div>
        <div class="ht-tile__main">
          <h3 class="ht-tile__title">Classroom Supports &amp; Certs</h3>
          <p class="ht-tile__value num">${pendingReceipts} pending</p>
          <p class="ht-tile__sub">Tier 1 IEP/504 receipts · Count Day certified</p>
          <ul class="ht-tile__list">
            <li class="ht-tile__row">
              <div class="ht-tile__row-main">
                <span class="ht-tile__row-name">IEP / 504 Accommodation Receipts</span>
                <span class="ht-tile__row-meta">${pendingReceipts === 0 ? "All roster accommodations confirmed" : `${pendingReceipts} plans awaiting 1-click sign-off`}</span>
              </div>
              <button type="button" class="ht-tile__row-btn" id="pulse-receipts-btn">Sign</button>
            </li>
            <li class="ht-tile__row">
              <div class="ht-tile__row-main">
                <span class="ht-tile__row-name">Count Day Attestation</span>
                <span class="ht-tile__row-meta">Fall 2026 signed · Spring Feb 10</span>
              </div>
              <span class="ht-tile__row-meta">Certified</span>
            </li>
          </ul>
        </div>
        <div class="ht-tile__foot">
          <button type="button" class="ht-tile__action" id="pulse-receipts-foot-btn">Review pending receipts ›</button>
          <button type="button" class="ht-tile__action" data-toast-msg="Opening Count Day Attestations">Count Day</button>
        </div>
      </article>

      <article class="ht-tile ht-tile--purple">
        <div class="ht-tile__top">
          <span class="ht-tile__kicker">
            <svg class="icon icon--sm" viewBox="0 0 24 24"><path d="M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z"/></svg>
            <span>Families</span>
          </span>
          <span class="ht-tile__badge num">3 Unread</span>
        </div>
        <div class="ht-tile__main">
          <h3 class="ht-tile__title">Messages &amp; Conferences</h3>
          <p class="ht-tile__value num">9 / 12 booked</p>
          <p class="ht-tile__sub">Winter conferences · 1 Spanish interpreter</p>
          <ul class="ht-tile__list">
            <li class="ht-tile__row">
              <div class="ht-tile__row-main">
                <span class="ht-tile__row-name" data-pii>R. Alvarez (Parent of Aiden)</span>
                <span class="ht-tile__row-meta">Question about lab retake · 8:42 AM</span>
              </div>
              <button type="button" class="ht-tile__row-btn" data-toast-msg="Opening 2-way family message thread">Reply</button>
            </li>
            <li class="ht-tile__row">
              <div class="ht-tile__row-main">
                <span class="ht-tile__row-name">Thu Jan 14 Conferences</span>
                <span class="ht-tile__row-meta">3:30 – 7:00 PM · 3 slots open</span>
              </div>
              <button type="button" class="ht-tile__row-btn" data-toast-msg="Opening Parent-Teacher Conference schedule">Slots</button>
            </li>
          </ul>
        </div>
        <div class="ht-tile__foot">
          <button type="button" class="ht-tile__action" data-toast-msg="Opening Teacher Family Inbox (3 unread)">Open inbox ›</button>
          <button type="button" class="ht-tile__action" data-toast-msg="Opening Class Family Broadcast">Message class</button>
        </div>
      </article>
    `;

    const issueHp = document.getElementById("pulse-issue-hp");
    if (issueHp) issueHp.addEventListener("click", () => openOverlay("hallpass-backdrop"));
    const r1 = document.getElementById("pulse-receipts-btn");
    const r2 = document.getElementById("pulse-receipts-foot-btn");
    if (r1) r1.addEventListener("click", openReceiptsDrawer);
    if (r2) r2.addEventListener("click", openReceiptsDrawer);
  }

  function renderClassesTable() {
    const tbody = document.getElementById("classes-tbody");
    const rows = currentSlots().filter((s) => s.roster > 0 && s.id !== "dism");

    tbody.innerHTML = rows.map((s) => {
      const attBadge = s.submitted
        ? `<span class="ta-chip ta-chip--ok num">${s.present}/${s.roster} P</span>`
        : (s.state === "now"
          ? `<span class="ta-chip ta-chip--warn">Not taken</span>`
          : `<span class="ta-chip">Upcoming</span>`);

      const gbBadge = s.missingWork > 0
        ? `<span class="num">${s.missingWork} missing</span>`
        : `<span style="color:var(--ink-muted)">Caught up</span>`;

      const binderBadge = s.subBinderReady
        ? `<span style="color:var(--ok-ink);font-weight:600">Ready</span>`
        : `<span style="color:var(--warn-ink);font-weight:600">Needs setup</span>`;

      return `
        <tr class="${s.state === "now" ? "is-now-row" : ""}">
          <td>
            <span class="ta-class-name">${s.title}</span>
            <span class="ta-class-sub num">${s.section} · Room ${s.room} · ${s.roster} students</span>
          </td>
          <td class="num">
            <strong>${s.code}</strong>
            <span class="ta-class-sub">${s.time}</span>
          </td>
          <td>${attBadge}</td>
          <td>${gbBadge}</td>
          <td>${binderBadge}</td>
          <td>
            <div class="ta-row-links">
              <button type="button" class="ta-row-btn ${!s.submitted && s.state === "now" ? "ta-row-btn--primary" : ""}" data-open-attendance="${s.id}">
                ${s.submitted ? "Roll" : "Take roll"}
              </button>
              <button type="button" class="ta-row-btn" data-toast-msg="Opening Gradebook for ${s.title}">Gradebook</button>
              <button type="button" class="ta-row-btn" data-toast-msg="Opening Seating Chart for ${s.title}">Seating</button>
              <button type="button" class="ta-row-btn" data-toast-msg="Opening Roster & Supports for ${s.title}">Roster</button>
            </div>
          </td>
        </tr>
      `;
    }).join("");
  }

  function renderQueue() {
    const body = document.getElementById("queue-body");
    const openCount = state.todos.filter((t) => t.status === "open").length;
    document.getElementById("queue-open-badge").textContent = `${openCount} open`;

    document.querySelectorAll("[data-queue-filter]").forEach((btn) => {
      btn.setAttribute("aria-selected", String(btn.dataset.queueFilter === state.queueFilter));
    });

    const filtered = state.todos.filter((t) =>
      state.queueFilter === "open" ? t.status === "open" : t.status !== "open"
    );

    if (filtered.length === 0) {
      body.innerHTML = `<p class="ta-section-meta" style="padding:14px 0;margin:0">${
        state.queueFilter === "open"
          ? "You are all caught up. Nothing needs attention right now."
          : "No completed or snoozed items yet."
      }</p>`;
      return;
    }

    const groups = state.queueFilter === "open"
      ? [
          { key: "today", label: "Needs action today" },
          { key: "upcoming", label: "Upcoming deadlines" },
          { key: "signals", label: "Student & roster signals" }
        ]
      : [{ key: "all", label: "Completed & snoozed" }];

    body.innerHTML = groups.map((g) => {
      const items = g.key === "all" ? filtered : filtered.filter((t) => t.group === g.key);
      if (items.length === 0) return "";
      return `
        <div class="ta-queue__group-label">${g.label}</div>
        <ul class="ta-queue__list">
          ${items.map((t) => `
            <li class="ta-todo">
              <div class="ta-todo__top">
                <span class="ta-todo__marker ta-todo__marker--${t.severity} num">${t.count}</span>
                <div class="ta-todo__text">
                  <span class="ta-todo__title">${t.title}</span>
                  <span class="ta-todo__sub">${t.sub}${t.status === "snoozed" ? " · Snoozed 24h" : ""}${t.status === "done" ? " · Done" : ""}</span>
                </div>
              </div>
              <div class="ta-todo__actions">
                <div class="ta-todo__micro">
                  <button type="button" class="ta-link-btn" data-toggle-why="${t.id}">Why?</button>
                  ${t.status === "open"
                    ? `
                      <button type="button" class="ta-link-btn" data-todo-done="${t.id}">Done</button>
                      <button type="button" class="ta-link-btn" data-todo-snooze="${t.id}">Snooze</button>
                    `
                    : `<button type="button" class="ta-link-btn" data-todo-reopen="${t.id}">Restore</button>`}
                </div>
                ${t.status === "open"
                  ? `<button type="button" class="ta-row-btn ${t.severity === "alert" ? "ta-row-btn--primary" : ""}" data-todo-action="${t.id}">${t.actionLabel}</button>`
                  : ""}
              </div>
              <div class="ta-todo__why" id="why-${t.id}" hidden>${t.why}</div>
            </li>
          `).join("")}
        </ul>
      `;
    }).join("");
  }

  function renderAttendanceDrawer(slotId) {
    const slot = currentSlots().find((s) => s.id === slotId) || selectedSlot();
    state.activeAttendanceSlotId = slot.id;
    document.getElementById("att-drawer-title").textContent = `Attendance · ${slot.title}`;
    document.getElementById("att-drawer-sub").textContent = `${slot.label} · ${slot.section} · Room ${slot.room}`;

    const body = document.getElementById("att-drawer-body");
    body.innerHTML = ROSTER_SAMPLE.map((st) => {
      const locked = st.note.startsWith("Clerk-locked");
      return `
        <div class="att-row">
          <div>
            <div class="att-row__name" data-pii>${st.name}</div>
            <div class="att-row__sub num">Seat ${st.seat}${st.note ? ` · ${st.note}` : ""}</div>
          </div>
          ${locked
            ? `<span class="ta-chip">Locked · ${st.code}</span>`
            : `
              <div class="att-codes" role="group" aria-label="Attendance code for ${st.name}">
                ${["P", "T", "A", "E"].map((c) => `
                  <button type="button" class="att-code" data-student-code="${st.id}:${c}" data-code="${c}" aria-pressed="${st.code === c}">${c}</button>
                `).join("")}
              </div>
            `}
        </div>
      `;
    }).join("");

    updateAttendanceTally();
    openOverlay("attendance-backdrop");
  }

  function updateAttendanceTally() {
    const p = ROSTER_SAMPLE.filter((s) => s.code === "P" || s.code === "T").length;
    const a = ROSTER_SAMPLE.filter((s) => s.code === "A" || s.code === "E").length;
    document.getElementById("att-tally-label").textContent = `${p} present · ${a} absent`;
  }

  function openReceiptsDrawer() {
    const body = document.getElementById("rec-drawer-body");
    if (state.projectionSafe) {
      body.innerHTML = `
        <div class="audit-card" style="border-left-color:var(--ui-orange);background:var(--warn-bg)">
          <div class="audit-card__title" style="color:var(--warn-ink)">Projection-Safe mode is active</div>
          <p class="audit-card__desc" style="color:var(--warn-ink)">Individual student IEP and 504 accommodation lists stay locked while Projection-Safe is on so nothing confidential appears on a classroom screen.</p>
          <div style="margin-top:6px">
            <button type="button" class="btn btn--primary" id="unlock-for-receipts">Switch to Desk Mode to review</button>
          </div>
        </div>
      `;
      document.getElementById("unlock-for-receipts").addEventListener("click", () => {
        setProjectionSafe(false);
        openReceiptsDrawer();
      });
    } else {
      body.innerHTML = state.receipts.map((r) => `
        <div class="audit-card">
          <div class="audit-card__head">
            <span class="audit-card__title">${r.student}</span>
            <span class="ta-chip ta-chip--plan">${r.plan} · ${r.section}</span>
          </div>
          <ul style="margin:4px 0 6px;padding-left:18px;font-size:12.5px;color:var(--ink-secondary)">
            ${r.accommodations.map((a) => `<li>${a}</li>`).join("")}
          </ul>
          <div style="display:flex;justify-content:flex-end">
            ${r.acknowledged
              ? `<span class="ta-chip ta-chip--ok">Acknowledged</span>`
              : `<button type="button" class="btn btn--primary" data-ack-receipt="${r.id}">Confirm receipt</button>`}
          </div>
        </div>
      `).join("");
    }
    openOverlay("receipts-backdrop");
  }

  function renderAuditDrawer() {
    const body = document.getElementById("audit-drawer-body");
    body.innerHTML = PAIN_POINTS.map((p) => `
      <div class="audit-card">
        <div class="audit-card__head">
          <span class="audit-card__title">${p.title}</span>
          <span class="audit-card__ref">${p.ref}</span>
        </div>
        <p class="audit-card__desc"><strong>Current issue:</strong> ${p.problem}</p>
        <p class="audit-card__fix"><strong>TeacherAccess fix:</strong> ${p.fix}</p>
        <div style="display:flex;justify-content:flex-end;margin-top:2px">
          <button type="button" class="ta-row-btn" data-spotlight="${p.target}">Highlight on screen</button>
        </div>
      </div>
    `).join("");
  }

  function populateStudentSelects() {
    const opts = ROSTER_SAMPLE.map((s) => `<option value="${s.name}">${s.name} (Seat ${s.seat})</option>`).join("");
    document.getElementById("hp-student").innerHTML = opts;
    document.getElementById("pbis-student").innerHTML = opts;
  }

  function renderPalette(query) {
    const q = (query || "").trim().toLowerCase();
    const items = [
      ...currentSlots().filter((s) => s.roster > 0 && s.id !== "dism").map((s) => ({
        label: `Take attendance · ${s.code} ${s.title}`,
        meta: `${s.section} · Room ${s.room}`,
        run: () => renderAttendanceDrawer(s.id)
      })),
      { label: "Issue digital hall pass", meta: "Hall Pass", run: () => openOverlay("hallpass-backdrop") },
      { label: "PBIS 1-tap point award", meta: "PBIS", run: () => openOverlay("pbis-backdrop") },
      { label: "Review IEP / 504 accommodation receipts", meta: "Compliance", run: openReceiptsDrawer },
      { label: "Toggle Projection-Safe mode", meta: "Classroom privacy", run: () => setProjectionSafe(!state.projectionSafe) },
      { label: "Switch between Secondary & Elementary view", meta: "Demo mode", run: () => setMode(state.mode === "secondary" ? "elementary" : "secondary") },
      { label: "View 8 pain points solved", meta: "Audit", run: () => openOverlay("audit-backdrop") },
      ...ROSTER_SAMPLE.map((s) => ({
        label: state.projectionSafe ? `Student (Seat ${s.seat}) · Masked in Projection-Safe` : `${s.name} · Seat ${s.seat}`,
        meta: "AP Biology §02",
        run: () => showToast(state.projectionSafe ? "Switch off Projection-Safe to open student profile" : `Opening student record for ${s.name}`)
      }))
    ].filter((i) => !q || i.label.toLowerCase().includes(q) || i.meta.toLowerCase().includes(q));

    const list = document.getElementById("palette-list");
    list.innerHTML = items.length === 0
      ? `<p class="ta-section-meta" style="padding:12px">No matching classes, students, or tools.</p>`
      : items.map((item, idx) => `
          <button type="button" class="ta-palette-item" data-palette-idx="${idx}">
            <span>${item.label}</span>
            <span class="ta-palette-item__meta">${item.meta}</span>
          </button>
        `).join("");

    list.querySelectorAll("[data-palette-idx]").forEach((btn) => {
      btn.addEventListener("click", () => {
        closeOverlay("palette-backdrop");
        items[Number(btn.dataset.paletteIdx)].run();
      });
    });
  }

  function setProjectionSafe(enabled) {
    state.projectionSafe = enabled;
    document.body.classList.toggle("is-projection-safe", enabled);
    const btn = document.getElementById("privacy-toggle");
    btn.setAttribute("aria-pressed", String(enabled));
    document.getElementById("privacy-label").textContent = enabled ? "Projection-Safe: ON" : "Desk Mode";
    showToast(enabled
      ? "Projection-Safe ON — student names and IEP/504 flags are masked"
      : "Desk Mode ON — student names and Tier 1 support flags visible");
  }

  function setMode(mode) {
    state.mode = mode;
    state.selectedSlotId = mode === "elementary" ? "am" : "p3";
    document.getElementById("mode-secondary").setAttribute("aria-pressed", String(mode === "secondary"));
    document.getElementById("mode-elementary").setAttribute("aria-pressed", String(mode === "elementary"));
    renderAll();
  }

  function setAccent(accent) {
    state.accent = accent;
    document.body.classList.remove("accent-purple", "accent-teal", "accent-indigo");
    if (accent !== "blue") document.body.classList.add("accent-" + accent);
    document.querySelectorAll("[data-accent]").forEach((b) => {
      b.setAttribute("aria-pressed", String(b.dataset.accent === accent));
    });
  }

  function renderAll() {
    renderHeaderMeta();
    renderTimeline();
    renderCommandDeck();
    renderPulseTiles();
    renderClassesTable();
    renderQueue();
    document.getElementById("lms-strip").hidden = !state.showLms;
  }

  // ---- Event Wiring ----

  document.addEventListener("click", (e) => {
    const accentBtn = e.target.closest("[data-accent]");
    if (accentBtn) {
      setAccent(accentBtn.dataset.accent);
      return;
    }

    const slotBtn = e.target.closest("[data-select-slot]");
    if (slotBtn) {
      state.selectedSlotId = slotBtn.dataset.selectSlot;
      renderTimeline();
      renderCommandDeck();
      return;
    }

    const attBtn = e.target.closest("[data-open-attendance]");
    if (attBtn) {
      const target = attBtn.dataset.openAttendance === "current" ? state.selectedSlotId : attBtn.dataset.openAttendance;
      const slot = currentSlots().find((s) => s.id === target && s.roster > 0 && s.id !== "dism") || currentSlots()[0];
      renderAttendanceDrawer(slot.id);
      return;
    }

    const codeBtn = e.target.closest("[data-student-code]");
    if (codeBtn) {
      const [idStr, code] = codeBtn.dataset.studentCode.split(":");
      const st = ROSTER_SAMPLE.find((s) => s.id === Number(idStr));
      if (st) {
        st.code = code;
        renderAttendanceDrawer(state.activeAttendanceSlotId);
      }
      return;
    }

    const lunchStep = e.target.closest("[data-lunch-step]");
    if (lunchStep) {
      const [key, deltaStr] = lunchStep.dataset.lunchStep.split(":");
      state.lunchCounts[key] = Math.max(0, state.lunchCounts[key] + Number(deltaStr));
      state.lunchSubmitted = false;
      renderCommandDeck();
      return;
    }

    const retPass = e.target.closest("[data-return-pass]");
    if (retPass) {
      const id = retPass.dataset.returnPass;
      const idx = state.hallPasses.findIndex((p) => p.id === id);
      if (idx >= 0) {
        const removed = state.hallPasses.splice(idx, 1)[0];
        const overdueLeft = state.hallPasses.some((p) => p.secondsOut > p.limitSeconds);
        if (!overdueLeft) {
          const hpTodo = state.todos.find((t) => t.id === "t-hp");
          if (hpTodo) hpTodo.status = "done";
        }
        renderHeaderMeta();
        renderPulseTiles();
        renderQueue();
        showToast("Student checked back into room — hall pass tile updated", () => {
          state.hallPasses.splice(idx, 0, removed);
          renderHeaderMeta();
          renderPulseTiles();
          renderQueue();
        });
      }
      return;
    }

    const ackBtn = e.target.closest("[data-ack-receipt]");
    if (ackBtn) {
      const rec = state.receipts.find((r) => r.id === ackBtn.dataset.ackReceipt);
      if (rec) {
        rec.acknowledged = true;
        const left = state.receipts.filter((r) => !r.acknowledged).length;
        const iepTodo = state.todos.find((t) => t.id === "t-iep");
        if (iepTodo) {
          if (left === 0) iepTodo.status = "done";
          else iepTodo.count = String(left);
        }
        openReceiptsDrawer();
        renderPulseTiles();
        renderQueue();
        showToast(`Confirmed Tier 1 accommodation receipt for ${rec.student}`);
      }
      return;
    }

    const whyBtn = e.target.closest("[data-toggle-why]");
    if (whyBtn) {
      const box = document.getElementById(`why-${whyBtn.dataset.toggleWhy}`);
      if (box) box.hidden = !box.hidden;
      return;
    }

    const doneBtn = e.target.closest("[data-todo-done]");
    if (doneBtn) {
      const todo = state.todos.find((t) => t.id === doneBtn.dataset.todoDone);
      if (todo) {
        todo.status = "done";
        renderQueue();
        showToast(`Marked "${todo.title}" done`, () => { todo.status = "open"; renderQueue(); });
      }
      return;
    }

    const snoozeBtn = e.target.closest("[data-todo-snooze]");
    if (snoozeBtn) {
      const todo = state.todos.find((t) => t.id === snoozeBtn.dataset.todoSnooze);
      if (todo) {
        todo.status = "snoozed";
        renderQueue();
        showToast(`Snoozed "${todo.title}" for 24 hours`, () => { todo.status = "open"; renderQueue(); });
      }
      return;
    }

    const reopenBtn = e.target.closest("[data-todo-reopen]");
    if (reopenBtn) {
      const todo = state.todos.find((t) => t.id === reopenBtn.dataset.todoReopen);
      if (todo) {
        todo.status = "open";
        renderQueue();
        showToast(`Restored "${todo.title}" to your open queue`);
      }
      return;
    }

    const todoAct = e.target.closest("[data-todo-action]");
    if (todoAct) {
      const todo = state.todos.find((t) => t.id === todoAct.dataset.todoAction);
      if (!todo) return;
      if (todo.actionType === "attendance") {
        renderAttendanceDrawer(todo.actionTarget);
      } else if (todo.actionType === "receipts") {
        openReceiptsDrawer();
      } else if (todo.actionType === "return-overdue") {
        const overdue = state.hallPasses.find((p) => p.secondsOut > p.limitSeconds);
        if (overdue) {
          state.hallPasses = state.hallPasses.filter((p) => p.id !== overdue.id);
          todo.status = "done";
          renderHeaderMeta();
          renderPulseTiles();
          renderQueue();
          showToast("Overdue hallway pass checked back in");
        }
      } else if (todo.actionType === "toast") {
        showToast(todo.actionTarget);
      }
      return;
    }

    const qFilter = e.target.closest("[data-queue-filter]");
    if (qFilter) {
      state.queueFilter = qFilter.dataset.queueFilter;
      renderQueue();
      return;
    }

    const closeBtn = e.target.closest("[data-close-overlay]");
    if (closeBtn) {
      closeOverlay(closeBtn.dataset.closeOverlay);
      return;
    }

    if (e.target.classList.contains("ta-backdrop")) {
      e.target.hidden = true;
      return;
    }

    const spot = e.target.closest("[data-spotlight]");
    if (spot) {
      spotlightElement(spot.dataset.spotlight);
      return;
    }

    const toastBtn = e.target.closest("[data-toast-msg]");
    if (toastBtn) {
      showToast(toastBtn.dataset.toastMsg);
    }
  });

  document.getElementById("privacy-toggle").addEventListener("click", () => {
    setProjectionSafe(!state.projectionSafe);
  });

  document.getElementById("theme-toggle").addEventListener("click", () => {
    state.darkMode = !state.darkMode;
    document.body.classList.toggle("theme-dark", state.darkMode);
  });

  document.getElementById("mode-secondary").addEventListener("click", () => setMode("secondary"));
  document.getElementById("mode-elementary").addEventListener("click", () => setMode("elementary"));

  document.getElementById("lms-toggle").addEventListener("click", () => {
    state.showLms = !state.showLms;
    document.getElementById("lms-toggle").setAttribute("aria-pressed", String(state.showLms));
    document.getElementById("lms-strip").hidden = !state.showLms;
  });

  document.getElementById("open-audit-btn").addEventListener("click", () => openOverlay("audit-backdrop"));
  document.getElementById("nav-hallpass-btn").addEventListener("click", () => openOverlay("hallpass-backdrop"));
  document.getElementById("tool-hallpass").addEventListener("click", () => openOverlay("hallpass-backdrop"));
  document.getElementById("tool-pbis").addEventListener("click", () => openOverlay("pbis-backdrop"));
  document.getElementById("tool-receipts").addEventListener("click", openReceiptsDrawer);

  function openQuickPalette() {
    renderPalette("");
    openOverlay("palette-backdrop");
    setTimeout(() => document.getElementById("palette-input").focus(), 20);
  }

  document.getElementById("open-palette-btn").addEventListener("click", openQuickPalette);
  document.getElementById("orbit-sq-search").addEventListener("click", openQuickPalette);

  document.getElementById("palette-input").addEventListener("input", (e) => {
    renderPalette(e.target.value);
  });

  document.getElementById("att-reset-present").addEventListener("click", () => {
    ROSTER_SAMPLE.forEach((s) => {
      if (!s.note.startsWith("Clerk-locked")) s.code = "P";
    });
    renderAttendanceDrawer(state.activeAttendanceSlotId);
  });

  document.getElementById("att-submit-btn").addEventListener("click", () => {
    const slot = currentSlots().find((s) => s.id === state.activeAttendanceSlotId);
    if (slot) {
      const absentCount = ROSTER_SAMPLE.filter((s) => s.code === "A" || s.code === "E").length;
      slot.submitted = true;
      slot.present = Math.max(0, slot.roster - absentCount);
      if (slot.id === "p3") {
        const todo = state.todos.find((t) => t.id === "t-att");
        if (todo) todo.status = "done";
      }
      closeOverlay("attendance-backdrop");
      renderAll();
      showToast(`Attendance submitted for ${slot.code} ${slot.title} (${slot.present}/${slot.roster} present)`);
    }
  });

  document.getElementById("hp-issue-confirm").addEventListener("click", () => {
    const student = document.getElementById("hp-student").value;
    const destination = document.getElementById("hp-dest").value;
    state.hallPasses.unshift({
      id: "hp-" + Date.now(),
      student,
      destination,
      secondsOut: 0,
      limitSeconds: 300
    });
    closeOverlay("hallpass-backdrop");
    renderHeaderMeta();
    renderPulseTiles();
    showToast(`Digital hall pass issued for ${destination}`);
  });

  document.getElementById("pbis-award-confirm").addEventListener("click", () => {
    const exp = document.getElementById("pbis-exp").value;
    closeOverlay("pbis-backdrop");
    showToast(`Awarded ${exp} — synced to student PBIS balance`);
  });

  document.getElementById("toast-undo").addEventListener("click", () => {
    if (state.lastUndo) {
      state.lastUndo();
      state.lastUndo = null;
      document.getElementById("toast").hidden = true;
    }
  });

  document.addEventListener("keydown", (e) => {
    if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "k") {
      e.preventDefault();
      openQuickPalette();
    } else if (e.key === "Escape") {
      document.querySelectorAll(".ta-backdrop").forEach((b) => { b.hidden = true; });
    }
  });

  // Live ticking timers for active hall passes
  setInterval(() => {
    state.hallPasses.forEach((p) => {
      p.secondsOut += 1;
      const el = document.querySelector(`[data-pass-timer="${p.id}"]`);
      if (el) el.textContent = formatDuration(p.secondsOut);
    });
  }, 1000);

  populateStudentSelects();
  renderAuditDrawer();
  renderAll();
})();
