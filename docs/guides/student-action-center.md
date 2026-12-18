# Student Action Center Guide (Hydrogen SIS)

Run bulk student updates in seconds using plain English instead of editing records one by one. Select a cohort, describe the actions — grouping students, assigning a counselor, logging check-in notes, queuing guardian email notices, or printing portal handout slips — review the read-only plan, and confirm in one audited run.

> **Access & scope:** Opening the Student Action Center requires the `students.action_center` permission. Every list, Smart Group, preview, and run scopes automatically to students within your role's reach and the active school selected in the top header bar.

---

## 1. Select Students

You can select students from the **Students** directory or directly inside the **Student Action Center**.

### Option A: Start from the Students Directory (`/students`)

1. Open **Students** (`/students`). Narrow the table using the **Active**, **All students**, or **Withdrawn** pivots, or search by name, local ID, state ID, or filters such as `grade=10`, `grade:9-12`, or `school:lincoln`.
2. Check the boxes beside the students you want to update (or select rows directly in the table).
3. Once you select at least one student, the contextual accent selection bar appears above the table with the count (`N students selected`).
4. Click **Open in Student Action Center** (or **Clear** to reset your selection).

You can also click **Student Action Center** in the top page header on `/students` to open the workspace directly.

### Option B: Pick Smart Groups, Saved Groups, or Individuals on `/students/action-center`

On the left side of `/students/action-center`, choose your cohort using any of three panels:

- **Smart Groups** (live counts scoped to your active school and reach — click any tile to load its students):
  - **All active students** — currently active students in scope
  - **No counselor assigned** — active students without a primary counselor
  - **Missing guardian email** — active students with no guardian email on file
  - **High school (Grades 9-12)** — active students in grades 9 through 12
  - **Recently withdrawn** — students currently marked as withdrawn
- **Saved Custom Groups** — reusable named cohorts. Click **Load** beside a group to select its members in your current school scope, or click **Delete** and confirm to remove a group (deleting a group never modifies student records).
  - To save your current selection as a reusable cohort, enter a **Group name** (up to 120 characters) and optional **Description** under **Save Selection as Group**, then click **Save Group**.
- **Student Picker** — filter live by name, local ID, grade, or counselor, then check individual students or click **Select All** (selects every row currently visible under your filter) or **Clear**. Checked students hidden by the filter remain selected. Each row displays the student's local ID, grade, school, current primary counselor, and `Portal` or status pills.

---

## 2. Write Plain-English SIS Commands

In the **Plain-English Action Composer**, type one or more actions (up to 1,000 characters), or click any **Quick Starters** card (**Assign Counselor**, **Check-In + Family Notice**, **Portal Handout Slips**, **Group Enrollment**) for 1-click fill.

Hydrogen SIS parses every command deterministically on its own — it never sends student names or records to external services.

### Supported SIS Actions

| Action | Risk & Reversibility | Copy-paste example | What happens on Confirm |
| --- | --- | --- | --- |
| **Add to student group** | Low Risk · Reversible | `Add to group Credit Recovery` | Adds selected students to the saved group (creating it automatically if it does not exist) and marks students already in the group as **Skipped**. Also accepts `Put students into the Credit Recovery group` or `Create group Credit Recovery`. |
| **Remove from student group** | Low Risk · Reversible | `Remove from group Credit Recovery` | Removes selected students from the saved group and marks targets as **Skipped** if they are not in the group or if the group does not exist. Also accepts `Drop students from the Credit Recovery group`. |
| **Assign counselor** | Medium Risk · Reversible | `Assign counselor Jordan Alvarez` | Sets the primary counselor for the current school year, closes any prior active primary counselor assignment as of today, and marks students already assigned to that counselor as **Skipped**. Also accepts `Set primary counselor to Jordan Alvarez`, `Assign Jordan Alvarez as counselor`, or `advisor`. |
| **Log counselor check-in note** | Medium Risk · Audited Log | `Flag for counselor check-in: Academic progress review` | Adds an audited counseling conference log entry for today in the current school year and auto-categorizes the topic (attendance, academic progress, behavior support, EDP/career, college/financial aid, MTSS/IRIP, family coordination, or other). Also accepts `Log a counselor note: ...`, `Add a support note: ...`, or `Record a check-in conference: ...`. |
| **Queue family email notice** | High Risk · Audited Log | `Email guardians: Your student is scheduled for a brief counselor check-in this week.` | Queues an audited outreach email broadcast to every active linked guardian with an email address on file (default subject: `Family Notice`) and marks students without a guardian email as **Skipped**. For a custom subject, write `Email guardians: with subject "Check-In Scheduled" Your student is scheduled for a check-in this week.` Also accepts `Send a family notice: ...`, `Notify parents: ...`, or `Message families: ...`. |
| **Generate printable portal slips** | Low Risk · Reversible | `Generate student portal login slips` | Prepares one-time printable handout cards with each student's name, grade, local ID, sign-in URL, and portal email (or activation instructions using their local ID if they lack a portal account). Also accepts `Print portal slips`, `Issue activation slips`, or `Student portal slips`. |

> **Tip:** Active counselors in your current school scope are listed directly below the **Quick Starters** cards so you can copy exact names without guessing.

### Chaining Multiple Actions in One Sentence

Combine several actions using **commas**, **semicolons** (`;`), **new lines**, or **`and` / `then` / `and then`**.

- **Compound example:**
  `Add to group Credit Recovery, assign counselor Jordan Alvarez, and flag for counselor check-in: Academic progress review; Email guardians: Your student is scheduled for a brief counselor check-in this week; Print portal slips`
- **Free-text tip:** When a family notice or counselor note contains commas or the word `and`, put quotes around the message text or separate it from other actions with a semicolon (`;`) so the planner keeps the full message intact.

---

## 3. Preview, Confirm, Print Slips, and Review History

### Step 1: Preview (Read-Only)

Click **Preview Action Plan**. **Nothing changes on Preview.**

Check the **Review & Confirm Action Plan** card:

- **Target count & instruction:** Confirm the exact student count and quoted command.
- **Warnings & unrecognized fragments:** Lookup warnings (such as an unmatched counselor name) appear in an amber banner. Clauses the planner does not recognize appear under **Unrecognized instruction fragments (will be skipped)** so you can reword them before confirming.
- **Risk & reversibility tags:** Each planned step shows **Low Risk**, **Medium Risk**, or **High Risk** plus **Reversible** or **Audited Log**.
- **Changed your selection or text?** If you change your student selection or edit the instruction after previewing, a warning banner prompts you to click **Preview Action Plan** again before confirming. Click **Cancel** to clear the preview.

### Step 2: Confirm & Execute

Click **Confirm & Execute on N Students** (highlighted as a high-attention button whenever the plan includes a High Risk step such as queuing a family email notice).

Hydrogen SIS runs all steps inside a single audited transaction attributed to your staff account, enforces your `students.action_center` permission and school reach on every student, and writes an immutable entry to the run history before committing.

### Step 3: Print Handout Slips & Check Per-Student Results

The **Execution Results** card displays:

- The run number (`Run #...`), overall status (**Completed**, **Partial**, or **Failed**), and **Succeeded / Skipped / Failed** counts.
- **Printable Classroom Handout Slips** (when portal slips were requested): click **Print Slips** for a clean cut-out sheet with dashed cut lines (printing hides workspace controls and tables automatically). **Print slips right away** — the one-time results card clears once you navigate away or reload.
- The per-student outcomes table showing each student (linked to their student record), local ID, action, outcome (**Succeeded**, **Skipped**, or **Failed**), and explanation.

### Step 4: Review Audited History

The **Recent Audited Runs** table at the bottom of `/students/action-center` lists the 15 most recent confirmed runs with **When**, **Staff Member**, **Instruction**, **Targets**, **Outcomes** (`ok · skip · fail`), and **Status**.

---

## 4. Troubleshooting by Symptom

### Some students were skipped on family notice
- **What you see:** The student's outcome shows **Skipped** with `No guardian email on file; notice skipped.`
- **Why it happens:** None of the student's active linked guardians have an email address recorded in Hydrogen SIS.
- **How to fix it:** Click the **Missing guardian email** Smart Group tile to see every active student missing a guardian email in your school, open each student's record to add a guardian email, and then re-run the family notice for those students.

### Counselor name warning in preview
- **What you see:** Preview shows `Counselor "<name>" was not found in active counselor assignments; execution will still check active staff users.` (or execution marks the step **Failed** with `No unique active staff user matched "<name>".`).
- **Why it happens:** The typed name did not match an active counselor in your current school scope, or it matched more than one active staff member.
- **How to fix it:** Check the **Active counselors in scope** list right below **Quick Starters** and enter the counselor's exact full display name (or staff email address). Always include the full name when two staff members share a last name. Also confirm the staff member has an active non-student, non-guardian account.

### Missing permission 403
- **What you see:** An HTTP **403 Forbidden** page stating `Missing permission: students.action_center`.
- **Why it happens:** Your signed-in role does not include the `students.action_center` permission.
- **How to fix it:** Ask a district or school administrator to grant `students.action_center` to your role (or assign you a role that includes it), then reload `/students/action-center`.

### Unrecognized instruction fragments in preview
- **What you see:** Preview shows **Unrecognized instruction fragments (will be skipped)** listing part of your sentence.
- **Why it happens:** That clause did not match one of the six supported SIS actions, or a comma or `and` inside a note or email split the sentence early.
- **How to fix it:** Reword the clause using the phrasing in Section 2, wrap free-text messages in quotes, and separate distinct actions with semicolons (`;`), then click **Preview Action Plan** again.

### Expected students are missing or marked skipped on scope check
- **What you see:** A student does not appear in the picker, or execution reports `Student is outside your school reach or was not found.`
- **Why it happens:** Your active school filter in the top header bar is set to a different building, or your role does not grant reach to that student's school.
- **How to fix it:** Switch to the right school in the header bar (or switch to all schools if your role allows multi-school access) and re-select the cohort.
