# Hydrogen SIS Mobile API v1 Guide

Copy-paste reference for native mobile apps (`HgSIS` and companion clients) and integration agents consuming the Hydrogen SIS `/api/v1/**` JSON API.

---

## 1. Base URL & Multi-Tenant Host Routing

Hydrogen SIS isolates every school district into its own database and routes requests by HTTP `Host` header (or `X-Forwarded-Host` when behind a trusted reverse proxy).

- **Production:** `https://<district-slug>.<your-domain>` (for example `https://oakridge.hydrogen.school`)
- **Local Development:** `http://127.0.0.1:8088` with `Host: <district-host>` (or `X-Forwarded-Host: <district-host>` from a trusted loopback proxy)

Every `/api/v1/**` response includes these mandatory compliance and caching headers:

| Header | Value |
| --- | --- |
| `Cache-Control` | `private, no-store` |
| `Vary` | `Authorization` |
| `X-Content-Type-Options` | `nosniff` |
| `X-FERPA-Redisclosure-Prohibited` | `true` |
| `Content-Security-Policy` | `default-src 'none'; frame-ancestors 'none'` (JSON) or `default-src 'none'; sandbox` (`/photo`) |

All `/api/v1/**` routes are **stateless** (browser session cookies are ignored; no CSRF token is required). Every Bearer token is strictly bound to one district (`token.districtSlug == tenant.slug`), one active user, and its granted OAuth scopes.

---

## 2. OAuth 2.0 Authorization Code + PKCE (`S256`)

Hydrogen SIS enforces **PKCE `S256` only** (`plain` and missing challenges are rejected fail-closed). Raw codes and tokens are never stored server-side—only their SHA-256 hex digests are persisted.

### 2.1 Public Mobile Client Registration (Custom Scheme Redirect URI)

Register a `public` OAuth client in `dbo.oauth_clients` (via `OAuthPkceService.registerClient`) with your app's exact custom-scheme redirect URI (for example `hgsis://oauth/callback` or a universal/app link):

- `client_type`: `public` (no `client_secret`)
- `redirect_uris_json`: `["hgsis://oauth/callback"]` (matched byte-for-byte; no wildcards)
- `allowed_scopes_json`: subset or all of the 12 supported scopes below

### 2.2 Supported OAuth Scopes (12)

| Scope | Consent Description |
| --- | --- |
| `me:read` | View your profile, roles, and linked students |
| `students:read` | Read the student records you are allowed to see |
| `sections:read` | Read course sections you are allowed to see |
| `enrollments:read` | Read enrollments for the students you are allowed to see |
| `schedule:read` | View student class schedules |
| `grades:read` | View student grades and assignments |
| `attendance:read` | View student attendance records |
| `attendance:write` | Submit section attendance as a teacher |
| `messages:read` | Read school and family message threads |
| `messages:write` | Send replies in your message threads |
| `announcements:read` | View school and district announcements |
| `student_services:read` | View transportation, cafeteria balance, and fee summaries |

### 2.3 Step 1 — Interactive Authorization (`GET` / `POST /oauth/authorize`)

1. Generate a high-entropy `code_verifier` (43–128 URL-safe ASCII characters) and compute:
   ```text
   code_challenge = BASE64URL_NO_PAD(SHA256(ASCII(code_verifier)))
   ```
2. Open the system browser / ASWebAuthenticationSession / Chrome Custom Tab to:
   ```http
   GET /oauth/authorize?response_type=code&client_id=hgsis-mobile&redirect_uri=hgsis%3A%2F%2Foauth%2Fcallback&scope=me%3Aread%20students%3Aread%20schedule%3Aread%20grades%3Aread%20attendance%3Aread%20messages%3Aread%20messages%3Awrite%20announcements%3Aread%20student_services%3Aread&code_challenge=<S256_CHALLENGE>&code_challenge_method=S256&state=<OPAQUE_STATE>
   ```
3. The user signs in interactively and approves the consent screen (`POST /oauth/authorize` with CSRF protection).
4. Hydrogen SIS redirects (`302 Found`) to:
   ```text
   hgsis://oauth/callback?code=hyd_code_...&state=<OPAQUE_STATE>
   ```
   *(If the user denies, the redirect carries `?error=access_denied&state=<OPAQUE_STATE>`.)*

### 2.4 Step 2 — Exchange Code for Tokens (`POST /oauth/token`)

Authorization codes are **single-use** with a 2-minute TTL. Replaying an already-used code immediately revokes every access and refresh token minted from that code.

```bash
curl -X POST "https://oakridge.hydrogen.school/oauth/token" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -H "Accept: application/json" \
  --data-urlencode "grant_type=authorization_code" \
  --data-urlencode "client_id=hgsis-mobile" \
  --data-urlencode "code=hyd_code_..." \
  --data-urlencode "redirect_uri=hgsis://oauth/callback" \
  --data-urlencode "code_verifier=<ORIGINAL_VERIFIER>"
```

**Response (`200 OK`):**
```json
{
  "access_token": "hyd_at_...",
  "token_type": "Bearer",
  "expires_in": 900,
  "refresh_token": "hyd_rt_...",
  "scope": "announcements:read attendance:read grades:read me:read messages:read messages:write schedule:read student_services:read students:read"
}
```

### 2.5 Step 3 — Refresh Token Rotation (`POST /oauth/token`, RFC 9700)

Every refresh call rotates the refresh token and retires prior active tokens in the family. **Presenting an already-rotated refresh token immediately revokes the entire token family**, forcing re-authentication.

```bash
curl -X POST "https://oakridge.hydrogen.school/oauth/token" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -H "Accept: application/json" \
  --data-urlencode "grant_type=refresh_token" \
  --data-urlencode "client_id=hgsis-mobile" \
  --data-urlencode "refresh_token=hyd_rt_..."
```

*(Optionally pass `scope=` with a strict subset of the originally granted scopes to narrow the refreshed token.)*

### 2.6 Step 4 — Sign-Out / Token Revocation (`POST /oauth/revoke`, RFC 7009)

Revoking a refresh token revokes the entire token family (including its access tokens).

```bash
curl -X POST "https://oakridge.hydrogen.school/oauth/revoke" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -H "Accept: application/json" \
  --data-urlencode "client_id=hgsis-mobile" \
  --data-urlencode "token=hyd_rt_..."
```

**Response (`200 OK`):**
```json
{
  "revoked": true
}
```

---

## 3. Complete Endpoint Reference (All 15 `/api/v1` Endpoints)

| # | Method | Path | Required Scope | Description |
| --- | --- | --- | --- | --- |
| 1 | `GET` | `/api/v1/students` | `students:read` | Keyset-paged list of students in actor's FERPA reach |
| 2 | `GET` | `/api/v1/students/{id}` | `students:read` | Single student record in actor's FERPA reach |
| 3 | `GET` | `/api/v1/sections` | `sections:read` | Keyset-paged course sections visible to actor |
| 4 | `GET` | `/api/v1/enrollments` | `enrollments:read` | Keyset-paged student enrollments in actor's reach |
| 5 | `GET` | `/api/v1/me` | `me:read` | Signed-in user profile, roles, linked students, optional `lmsBaseUrl` |
| 6 | `GET` | `/api/v1/students/{id}/schedule` | `schedule:read` | Active class schedule for a student in reach |
| 7 | `GET` | `/api/v1/students/{id}/grades` | `grades:read` | Per-section published grades and recent assignments |
| 8 | `GET` | `/api/v1/students/{id}/attendance` | `attendance:read` | Attendance summary counts and recent period/daily events |
| 9 | `GET` | `/api/v1/students/{id}/photo` | `students:read` | Current student portrait binary (`image/jpeg`, `image/png`, `image/webp`) |
| 10 | `GET` | `/api/v1/students/{id}/services` | `student_services:read` | Non-sensitive transportation, cafeteria balance, and open fee overview |
| 11 | `POST` | `/api/v1/sections/{id}/attendance` | `attendance:write` | Teacher / clerk section attendance submission |
| 12 | `GET` | `/api/v1/messages` | `messages:read` | Keyset-paged message threads where actor is a participant |
| 13 | `GET` | `/api/v1/messages/{threadId}` | `messages:read` | Full chronological message thread detail (participants only) |
| 14 | `POST` | `/api/v1/messages/{threadId}` | `messages:write` | Post a reply to a message thread (participants only) |
| 15 | `GET` | `/api/v1/announcements` | `announcements:read` | Keyset-paged active district and school announcements |

### Pagination Convention

Paged endpoints accept `?limit=<1..200>&afterId=<cursor>` (default `limit=50`, capped at `200`) and return:

```json
{
  "data": [ /* items */ ],
  "page": {
    "limit": 50,
    "nextAfterId": 1042
  }
}
```

When `page.nextAfterId` is `null`, no additional pages remain. Note that `/students`, `/sections`, and `/enrollments` paginate ascending by `id`, whereas `/messages` and `/announcements` paginate newest-first (descending by `id`, where passing `afterId=<nextAfterId>` fetches older items).

---

## 4. Request & Response Examples

### 4.1 `GET /api/v1/me` (`me:read`)

```json
{
  "data": {
    "userId": 105,
    "email": "parent.a@oakridge.test",
    "displayName": "Pat Alvarez",
    "roles": ["guardian"],
    "districtSlug": "oakridge",
    "districtName": "Oakridge Schools",
    "linkedStudents": [
      {
        "studentId": 42,
        "sisId": "STU-101",
        "displayName": "Maya Alvarez",
        "gradeLevel": "10",
        "schoolName": "Oakridge High",
        "relationship": "Mother",
        "accessAllowed": true,
        "adultStudent": false,
        "canViewGrades": true,
        "canViewAttendance": true
      }
    ],
    "lmsBaseUrl": null
  }
}
```

> **FERPA Age-18 Gate:** If a linked student is 18+ without an active FERPA adult consent waiver, `accessAllowed` is `false` and `sisId`, `gradeLevel`, and `schoolName` are redacted to `null`.

### 4.2 `GET /api/v1/students/{id}/schedule` (`schedule:read`)

```json
{
  "data": [
    {
      "sectionId": 17,
      "courseCode": "ALG101",
      "courseTitle": "Algebra I",
      "sectionNumber": "01",
      "periodLabel": "Period 1",
      "room": "Room 104",
      "teacherName": "Ms. Taylor",
      "termName": "Semester 1"
    }
  ]
}
```

### 4.3 `GET /api/v1/students/{id}/grades` (`grades:read`)

Only published, active assignments and posted/approved term marks are exposed (draft assignments are never returned).

```json
{
  "data": [
    {
      "sectionId": 17,
      "courseCode": "ALG101",
      "courseTitle": "Algebra I",
      "markingPeriodName": "Quarter 1",
      "currentPercent": 94.00,
      "letterGrade": "A",
      "missingCount": 0,
      "recentAssignments": [
        {
          "assignmentId": 301,
          "title": "Linear Equations HW",
          "categoryName": "Homework",
          "dueDate": "2026-09-10",
          "score": 94.00,
          "pointsPossible": 100.00,
          "statusCode": "scored"
        }
      ]
    }
  ]
}
```

### 4.4 `GET /api/v1/students/{id}/attendance` (`attendance:read`)

Optional query param: `?limit=50` (1..200).

```json
{
  "data": {
    "presentCount": 14,
    "absentCount": 0,
    "tardyCount": 1,
    "excusedCount": 1,
    "attendanceRatePercent": 93.75,
    "events": [
      {
        "attendanceDate": "2026-09-14",
        "sectionId": 17,
        "courseCode": "ALG101",
        "courseTitle": "Algebra I",
        "periodLabel": "Period 1",
        "code": "P",
        "codeLabel": "Present",
        "category": "present",
        "minutesPresent": 50,
        "minutesPossible": 50,
        "comment": null
      }
    ]
  }
}
```

### 4.5 `GET /api/v1/students/{id}/photo` (`students:read`)

Returns raw image bytes (`Content-Type: image/jpeg`, `image/png`, or `image/webp`) with `Content-Security-Policy: default-src 'none'; sandbox`, `X-Content-Type-Options: nosniff`, `Cache-Control: private, no-store`, and `X-FERPA-Redisclosure-Prohibited: true`, or `404` JSON if no photo exists or the student is out of scope.

### 4.6 `GET /api/v1/students/{id}/services` (`student_services:read`)

Non-sensitive operational summary only:
- **Transportation:** Never returns residential street addresses, alternate addresses, or McKinney-Vento / Foster Care status. For students with Michigan ACP substitute addresses, shelter-suppressed households, confidential transport arrangements, or custody restrictions, stop labels are redacted to `"Confidential stop"`.
- **Cafeteria:** Operational account balance in integer cents and 30-day transaction count only; **never** returns USDA meal eligibility status.
- **Fees:** Sum of open / partially paid obligations in exact integer cents (`openBalanceCents`) and `openChargeCount`.

```json
{
  "data": {
    "studentId": 42,
    "transportation": {
      "eligibilityStatus": "eligible",
      "defaultAmMode": "bus",
      "defaultPmMode": "bus",
      "amRouteCode": "BUS-12A",
      "amStopLabel": "Maple & 4th St",
      "pmRouteCode": "BUS-12P",
      "pmStopLabel": "Oak & Main"
    },
    "cafeteria": {
      "balanceCents": 2450,
      "accountStatus": "active",
      "recentTransactionsCount": 2
    },
    "fees": {
      "openBalanceCents": 3500,
      "openChargeCount": 1
    }
  }
}
```

### 4.7 `POST /api/v1/sections/{id}/attendance` (`attendance:write`)

Restricted to active assigned teachers of the section or staff holding `attendance.record_marks` at the section's school (student and guardian tokens always receive `403`). Clerk-locked rows are never overwritten.

**Request:**
```json
{
  "attendanceDate": "2026-09-14",
  "marks": [
    { "studentId": 42, "code": "P" },
    { "studentId": 43, "code": "T", "minutesPresent": 45, "comment": "Arrived 5 min late" }
  ]
}
```

**Response (`200 OK`):**
```json
{
  "data": {
    "sectionId": 17,
    "attendanceDate": "2026-09-14",
    "savedCount": 2,
    "skippedLockedCount": 0,
    "totalRosterCount": 2,
    "submissionId": 88
  }
}
```

### 4.8 Messages (`messages:read` / `messages:write`)

Strictly participant-scoped. Non-participants receive `404` on both `GET` and `POST`.

- **`GET /api/v1/messages?limit=50`** (`200 OK`):
  ```json
  {
    "data": [
      {
        "threadId": 501,
        "subject": "Algebra Progress Note",
        "schoolId": 3,
        "schoolName": "Oakridge High",
        "senderName": "Ms. Taylor",
        "priority": "routine",
        "preview": "Maya is doing great in Algebra I!",
        "messageCount": 1,
        "lastMessageAt": "2026-09-14T14:22:00Z"
      }
    ],
    "page": {
      "limit": 50,
      "nextAfterId": null
    }
  }
  ```

- **`GET /api/v1/messages/{threadId}`** (`200 OK`):
  ```json
  {
    "data": {
      "threadId": 501,
      "subject": "Algebra Progress Note",
      "schoolId": 3,
      "schoolName": "Oakridge High",
      "priority": "routine",
      "createdAt": "2026-09-14T14:22:00Z",
      "messages": [
        {
          "messageId": 501,
          "threadId": 501,
          "senderUserId": 12,
          "senderName": "Ms. Taylor",
          "body": "Maya is doing great in Algebra I!",
          "sentAt": "2026-09-14T14:22:00Z"
        }
      ]
    }
  }
  ```

- **`POST /api/v1/messages/{threadId}`** (`201 Created`):
  ```json
  {
    "body": "Thanks Ms. Taylor!"
  }
  ```
  Response:
  ```json
  {
    "data": {
      "messageId": 509,
      "threadId": 501,
      "senderUserId": 105,
      "senderName": "Pat Alvarez",
      "body": "Thanks Ms. Taylor!",
      "sentAt": "2026-09-14T15:05:11.123Z"
    }
  }
  ```

### 4.9 `GET /api/v1/announcements` (`announcements:read`)

Returns published (`sending`/`completed`) district-wide and school-scoped announcements visible to the user (excludes drafts, attendance callouts, and private replies).

```json
{
  "data": [
    {
      "id": 499,
      "schoolId": null,
      "schoolName": "District-wide",
      "title": "Fall Open House",
      "body": "Join us Thursday at 6 PM.",
      "priority": "routine",
      "publishedByName": "Ms. Taylor",
      "publishedAt": "2026-09-10T12:00:00Z"
    }
  ],
  "page": {
    "limit": 50,
    "nextAfterId": null
  }
}
```

---

## 5. Error Format & Status Codes

Every JSON error uses the uniform envelope:

```json
{
  "error": {
    "code": "insufficient_scope",
    "message": "Token lacks required scope: grades:read"
  }
}
```

| HTTP Status | `error.code` | Cause & Client Action |
| --- | --- | --- |
| `400` | `invalid_request` | Bad paging (`limit < 1`, `afterId < 0`), malformed JSON, invalid attendance code/date, or empty/oversized message reply |
| `401` | `unauthorized` | Missing, expired, revoked, or wrong-district Bearer token (`WWW-Authenticate: Bearer ... error="invalid_token"`). Refresh or re-authenticate. |
| `403` | `insufficient_scope` | Token lacks the endpoint's required OAuth scope (`WWW-Authenticate: Bearer ... error="insufficient_scope", scope="..."`). |
| `403` | `grades_restricted` / `attendance_restricted` | Guardian link explicitly restricts grade or attendance visibility. |
| `403` | `attendance_write_forbidden` | Authenticated user is not an assigned teacher or authorized clerk for the target section. |
| `404` | `not_found` | Resource does not exist or is outside the caller's FERPA / participant reach (prevents IDOR enumeration). |

---

## 6. Local Mobile Development & Android/ADB Networking

When running Hydrogen SIS locally on port `8088`:

### Android Physical Device or Emulator via ADB (Recommended)

Forward the device's `localhost:8088` directly to your workstation's `127.0.0.1:8088`:

```bash
adb reverse tcp:8088 tcp:8088
```

Then configure the mobile app's dev base URL as `http://127.0.0.1:8088` and send the district hostname in `Host` (or `X-Forwarded-Host` when calling through a local loopback reverse proxy):

```bash
curl "http://127.0.0.1:8088/api/v1/me" \
  -H "Host: demo.localhost" \
  -H "Authorization: Bearer hyd_at_..."
```

> **Tip:** Without `adb reverse`, Android Emulators can also reach the host loopback at `http://10.0.2.2:8088`, though `adb reverse tcp:8088 tcp:8088` works identically for both emulators and USB-attached physical devices AND lets Chrome Custom Tabs resolve `http://127.0.0.1:8088/oauth/authorize` seamlessly.

### iOS Simulator

The iOS Simulator shares the host network stack, so `http://127.0.0.1:8088` connects directly without port forwarding. Allow cleartext `127.0.0.1` only in debug builds via `NSAppTransportSecurity` (`NSAllowsLocalNetworking = YES`).
