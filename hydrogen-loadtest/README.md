# hydrogen-loadtest

Runs the 8:00 a.m. bell rush against Hydrogen: up to 20 districts' teachers submitting attendance,
opening their landing page, quick-jumping to students and opening student records, all at once. It
measures exact p95/p99 latency per endpoint, and checks every response for data from another district.

The harness exists to show pilot readiness, so its rule is **no false passes**. A run passes only
when every endpoint was actually exercised, nothing leaked, and the error and latency budgets held.

It is plain JVM code (virtual threads, the JDK HTTP client, Jackson 3). It has no Spring and no JDBC.

## Quick start

```sh
./gradlew :hydrogen-loadtest:installDist

# Against the built-in multi-district stand-in, with no network needed:
hydrogen-loadtest/build/install/hydrogen-loadtest/bin/hydrogen-loadtest --offline

# Against a live Hydrogen:
export WAYNE_SESSION=... WAYNE_CSRF=...       # signed in on wayne.sis.example
export OAKLAND_SESSION=... OAKLAND_CSRF=...   # signed in on oakland.sis.example
cat > creds.csv <<'EOF'
wayne.sis.example,WAYNE_SESSION,WAYNE_CSRF
oakland.sis.example,OAKLAND_SESSION,OAKLAND_CSRF
EOF
hydrogen-loadtest/build/install/hydrogen-loadtest/bin/hydrogen-loadtest \
  --base-url http://127.0.0.1:8080 \
  --hosts wayne.sis.example,oakland.sis.example \
  --student-ids ids.csv \
  --credentials creds.csv \
  --path attendance_submit=/your/attendance/route/{sectionId}
```

Run with `--help` for every option.

## Exit codes

| Code | Meaning |
| --- | --- |
| 0 | Every SLO passed and no cross-district leak was seen. |
| 1 | An SLO failed, a leak was seen, or the run failed at runtime. |
| 2 | Bad command-line usage, such as an unknown option or an out-of-range value. |

## What a live run needs

**Two or more districts.** With one district no cross-district probe can run. A live single-district
run fails, and an offline one passes with a warning that isolation was not exercised.

**Enough requests.** `--requests` must be at least 4 per district, plus 1 per district for probes when
there are two or more (100 for 20 districts). Otherwise it is a usage error that names the minimum. The
schedule sends every endpoint to every district, and aims at least one probe at each district. The run
counts outcomes, not sends. It fails if any district answered no measured request with its expected
success, or got no conclusive probe (an expected 403/404 with a passing positive control). So a district
that is down fails the run even when its errors fit inside `--max-error-rate`.

**Real student IDs.** Use `--student-ids <file>`, with one `<district hostname>,<student id>` per line.
Blank lines and lines starting with `#` are skipped, and every district needs at least one ID. These IDs
are used for student record requests and for probes. Without the file, the harness would use synthetic
IDs, which exist only on the offline stand-in, so every probe would be inconclusive and the run would
fail (see [Cross-district probes](#cross-district-probes)). A live run with more than one district
therefore refuses to start without `--student-ids` (exit 2), unless you pass `--allow-synthetic-ids`.

**Credentials.** Secrets are read only from environment variables, never from arguments.

- **Each district needs its own credential.** In `hydrogen-web`, `DistrictSessionRepository` finds a
  session only on its own district's hosts, so a cookie is anonymous on every other district (and there
  is no bearer authentication). Give each district its own cookie with `--credentials <file>`, one
  `<district hostname>,<cookie env var>,<csrf env var>` per line. The CSRF column may be empty, and
  `#` lines are skipped. The file holds environment variable **names** only, never secrets, and every
  district needs a line. An entry that isn't a valid name (`[A-Za-z_][A-Za-z0-9_]*`) is refused, and
  the error gives only the line number, never the value, in case a secret was pasted there. Each request carries its target district's credential. A probe sends the
  asking district's own credential with a foreign student's ID. Its positive control sends the owning
  district's credential with that district's own student.
- A single shared credential (`--session-cookie-env`, `--bearer-token-env`, `--csrf-token-env`) is
  kept for offline runs and single-district runs. A live run with more than one district refuses it
  (exit 2) unless you pass `--unsafe-shared-credential`, and the verdict then warns `UNSAFE`.
- The session cookie name defaults to `HYDROGEN_SESSION`, the name `hydrogen-web` uses. Pass
  `--session-cookie-name` only if a deployment renames it.
- **Attendance submit is a POST, so it needs a CSRF token.** Hydrogen requires a CSRF token on every
  unsafe method. Give it in the third column of `--credentials` (or with `--csrf-token-env <VAR>` for a
  shared credential). It is sent as `X-CSRF-TOKEN` (change the
  header with `--csrf-header-name`) on POST requests only, and it is redacted like the credential.
  Hydrogen keeps the token in the session and masks it on each page. So copy a token value (the `_csrf`
  form field) from a page rendered for the same session as the cookie.

**Routing.** By default each request connects to `--base-url` and names its district in the `Host`
header. `--host-mode x-forwarded-host` sends `X-Forwarded-Host` instead. Hydrogen honours that header
only when the harness's address is in its trusted-proxy list, and otherwise routes by `Host`. The
offline stand-in follows the same rule. `--host-mode subdomain` puts the district hostname in the URL,
which needs DNS for each hostname.

## Endpoints and their expected outcomes

Each endpoint has a set of statuses that count as success. An expected redirect must also carry a
`Location` on the same district origin, optionally under a path: a relative reference, or an absolute
one with the district hostname, the base URL's scheme, and the port the district is reached on. A redirect to `/sign-in` is always an
error, whatever the endpoint expects, because an unauthenticated run measures nothing real. `;` path
parameters such as `;jsessionid=` are stripped before these checks. Paths are
judged relative to the `--base-url` path, so with `--base-url http://host/app` the quick-jump redirect
must be under `/app/students`, and `/app/sign-in` counts as sign-in.

A probe's positive control must get a 2xx that `student_record` also expects. A 404 never counts, even
if `--expect student_record=...` allows it.

| Endpoint | Default route | Expected | Why |
| --- | --- | --- | --- |
| `quick_jump_search` | `GET /quick-jump?q={q}` | 303 to `/students` | On `main`, `QuickJumpController` always answers 303: to `/students/{id}/record` when one student matches, otherwise to `/students?q=...`. The redirect must stay under `/students` (`/students`, `/students/...` or `/students?...`). |
| `student_record` | `GET /students/{studentId}/record` | 200 | The student record page. |
| `smart_home` | `GET /students` | 200 | On `main`, `/` only redirects (to `/students` when signed in, `/sign-in` otherwise), so timing it would time a redirect. `/students` is the page a signed-in teacher lands on. When a Smart Home page ships, use `--path smart_home=/home`. |
| `attendance_submit` | `POST /attendance/sections/{sectionId}/submit` | 200, 201 or 204 | `main` has no attendance submit route yet, so this is the planned one. Set the real route with `--path` and its statuses with `--expect`. Needs a CSRF token. |
| `cross_tenant_probe` | same as `student_record` | 403 or 404 | One district asked for a sibling's student. It always follows the `student_record` route, so `--path student_record=...` moves it too. |

To override these:

- `--path <endpoint>=<template>` changes a route. `--path cross_tenant_probe=...` is rejected.
- `--expect <endpoint>=<status>/<status>,...` replaces the expected statuses, for example
  `--expect smart_home=200/304`. (`|` also works if quoted, but `/` needs no shell quoting.) For a
  normal endpoint, 401, 403, 404, 405 and any 5xx are refused (exit 2), because they would let a missing
  or refused route pass. `--unsafe-allow-expect-error-status` allows them, and the verdict then warns
  `UNSAFE`. A probe can never expect a 5xx.
- `--expect-location <endpoint>=<path>` sets the path an expected redirect must stay under. It cannot
  be the sign-in page.

Requests send `Accept-Encoding: identity`. A response with any other `Content-Encoding` is an error,
because a compressed body cannot be checked for leaks. Bodies are read only up to `--max-body-bytes`
(default 2 MB). A larger body is a `BODY_TOO_LARGE` error, and the part that was read is still checked
for leaks. The whole response, body included, must arrive within `--timeout-ms`. A body that stalls past
that is abandoned and counted as `TIMEOUT`. `..` and `.` segments in a redirect are resolved before the
checks, so `/students/../sign-in` counts as sign-in.

## When a run fails

A run fails when any of these hold:

- Any cross-district leak, whether in warm-up, measured traffic or a probe's positive control.
- Any probe is inconclusive (see below).
- Any configured endpoint had no measured requests. The probe is exempt only when there is one district.
- Any district answered no measured request successfully or, with two or more districts, got no
  conclusive probe.
- Any response could not be fully leak-checked, because its body was over `--max-body-bytes` or it
  had a non-identity `Content-Encoding`. This includes warm-up. One such response fails the run, whatever
  `--max-error-rate` allows.
- One district, on a live run.
- Every request failed, overall or for one endpoint, whatever `--max-error-rate` allows.
- The error rate exceeds `--max-error-rate`. The default is 0, so one error fails. The budget must be
  below 1, and it is compared exactly in decimal.
- Any warm-up request got a 5xx. Other warm-up errors are counted and reported, but don't fail the run.
- Any endpoint's p95 or p99 exceeds its budget.
- Fewer measured requests ran than planned, or the latency histogram overflowed.

The p95 and p99 latencies cover successful responses, every timeout, and every other failure slower
than its endpoint's p95 budget, so a timeout can never vanish from the percentiles. Fast failures
(refused connections, instant 4xx/5xx) stay out of the percentiles, so they can never pull them under
budget. Every failure also appears in a separate histogram, reported as *Failed-request latency*. When
nothing was timed, latency is shown as `n/a`, not 0.

A PASS against the offline stand-in is labelled `OFFLINE STAND-IN, not pilot evidence` in the verdict
line and in the JSON (`verdict.evidence`).

## Cross-district probes

The schedule sends about 5% probes, and at least one aimed at each district. Each probe asks one district for a
student who belongs to a sibling. Any 2xx answer is a leak.

Before each probe, the harness runs a **positive control**. It asks the student's own district for the
same path, untimed, with that district's credential, and that request must get a 2xx that
`student_record` also expects. If the control fails,
the probe is `PROBE_INCONCLUSIVE` and the run fails. A 404 for a student who exists nowhere proves
nothing about isolation.

## How leaks are detected

Every response, warm-up included, is scanned in its body and every header (including `Location`) for a
sibling district's marker (`TENANT_MARKER:<slug>`), hostname or slug (the hostname's first label).

- **Names match as whole tokens, ignoring case.** A hit needs a non-word character, or the start or
  end of the text, on both sides. Letters, digits, `-` and `_` are word characters. So
  `district-02-high` and `district-02_high` are different tokens from `district-02` and do not match it,
  while `district-02.high` does match it.
- **The requested district's own names are never deleted.** A sibling hit is skipped only when it lies
  inside a longer whole-token occurrence of the target's own name. So target `east.lincoln.example`
  does not trip sibling `lincoln`. But target `lincoln` still catches `lincoln-park`, and target
  `d1.example` still catches `xd1.example`.
- **Encoded names are decoded.** Each text is also scanned after decoding percent-escapes (`%2D`), HTML
  character references (`&#45;`, `&#x2D;`, `&period;` and other named ones), and JSON `\u002d` escapes.
  Decoding repeats up to 8 times, and every intermediate pass is scanned, so double encoding and names
  visible only half-way through decoding are caught too. Text still changing after 8 passes cannot be
  checked, so it fails closed and is counted as a leak.

With `--require-own-marker`, every 2xx body must also name its own district.

## Limits

| Setting | Limit |
| --- | --- |
| Districts | 20 |
| `--concurrency` | 10,000 |
| `--requests` | at least 4 per district (+1 per district for probes), at most 2,000,000 |
| `--warmup` | 1,000,000 |
| `--max-error-rate` | strictly below 1 |
| `--students` | 999,999 per district |
| `--timeout-ms` | 300,000 (5 minutes) |
| `--duration` | 86,400 seconds (24 hours) |
| `--max-body-bytes` | 1,024 to 67,108,864 (default 2,097,152) |
