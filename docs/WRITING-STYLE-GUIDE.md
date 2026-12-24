# Hydrogen SIS Writing Style Guide

Every word in Hydrogen SIS should feel calm, clear, and helpful — like a capable, friendly teammate sitting beside you, not a rigid enterprise system.

This guide establishes a consistent, plain-English voice for K-12 teachers, front-office clerks, registrars, counselors, case managers, families, students, and district administrators across Hydrogen SIS.

---

## 1. Voice: Warm, crisp, and human ("we" and "you")

- **Speak as "we" for Hydrogen SIS, and "you" for the person using it.**
  - Using **"we"** turns a scary error or system wall into a helpful conversation.
  - Avoid referring to the app in the cold third person (*"Hydrogen could not process..."* or *"The system rejected..."*) when **"we"** works better.
- **Use everyday contractions.**
  - Write *we're, we've, we couldn't, we can't, you're, you've, don't, doesn't, isn't, it's, won't*.
  - Avoid stiff uncontracted phrasing (*"could not"*, *"did not"*, *"do not"*, *"cannot"*) unless stressing a hard safety or legal rule.
- **Skip the throat-clearing.**
  - Lead with the point. Drop filler like *"Please note that..."*, *"In order to..."*, or *"This section allows you to..."*.
- **Calm, never scolding.**
  - Never blame the user (*"Invalid input"*, *"Access denied"*, *"You do not have permission"*). State what happened plainly and give one clear next step.

---

## 2. Error, warning, and toast pattern

When something doesn't work, follow one scannable formula:

> **We couldn't [what you tried to do] because [plain reason]. [One clear next step.]**

Examples:

| Don't write | Write instead |
| --- | --- |
| `That request couldn't be processed. A link you followed or a form entry you submitted was invalid or has expired.` | `We couldn't finish that request because the link or form expired. Go back and try again.` |
| `You don't have permission to view this page.` | `We can't open this page for your account. Ask your school or district admin if you need access.` |
| `That code did not work.` | `We couldn't match that code. Check your authenticator app or use a recovery code.` |
| `Action could not be completed` | `We couldn't finish that action` |
| `Invitation request could not be completed` | `We couldn't send that invitation` |
| `Hydrogen couldn't finish loading that page right now.` | `We couldn't finish loading that page right now. Your saved work is safe.` |

**Success toasts** stay brief and reassuring — one short sentence, active voice:
- `Saved your changes.`
- `Attendance submitted for Period 2.`
- `Kiosk station paused. Student data is now hidden on that device.`

---

## 3. Sentence case everywhere

Use **sentence case** (capitalize only the first word and proper nouns) across headings, buttons, tabs, table headers, chips, and labels:
- `Sign in`, `Go to Home`, `Account settings`, `Search students`, `New student`, `Save changes`
- Keep proper nouns and standard K-12/tech acronyms capitalized: `Hydrogen SIS`, `Hydrogen LMS`, `Michigan`, `MiDataHub`, `CEPI`, `MSDS`, `IEP`, `MTSS`, `IRIP`, `FERPA`, `SSO`, `OIDC`, `SAML`, `CSV`, `PDF`, `PIN`, `UIC`, `ID`, `URL`, `UTC`.

---

## 4. Empty states and reassurance

An empty state is a moment of calm, not an error.
- **Nothing yet:** Say what will appear here once it's set up, or offer one clear next step (e.g., `"We haven't linked a school to your account yet."`, `"You don't have any active classes assigned for this school year yet."`).
- **No filter matches:** Say plainly that the filter hid everything and hint to broaden or reset it.
- **Errors where data wasn't lost:** Reassure immediately (`"Your saved work is safe."`).

---

## 5. Never use competitor or unrelated platform names

Never mention competitor SIS/LMS brands or unrelated operating-system/productivity suite names anywhere in UI copy, templates, CSS, JS, comments, or documentation.
