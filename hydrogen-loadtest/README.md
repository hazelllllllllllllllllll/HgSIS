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
export H2_SESSION=...   # a signed-in session cookie value
export H2_CSRF=...      # a CSRF token from the same session
hydrogen-loadtest/build/install/hydrogen-loadtest/bin/hydrogen-loadtest \
  --base-url http://127.0.0.1:8080 \
  --hosts wayne.sis.example,oakland.sis.example \
  --student-ids ids.csv \
  --session-cookie-env H2_SESSION --session-cookie-name HYDROGEN_SESSION \
  --csrf-token-env H2_CSRF \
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

**Real student IDs.** Use `--student-ids <file>`, with one `<district hostname>,<student id>` per line.
Blank lines and lines starting with `#` are skipped, and every district needs at least one ID. These IDs
are used for student record requests and for probes. Without the file, the harness uses synthetic IDs,
which exist only on the offline stand-in. It then warns that the probes are inconclusive, and the run
fails (see [Cross-district probes](#cross-district-probes)).

**Credentials.** Secrets are read only from environment variables, never from arguments.

- **One credential is sent to every district.** The harness has one bearer token or one session
  cookie, and it attaches it to every request, whatever district the request goes to. That credential
  must be valid in every district under test. Otherwise those districts answer with sign-in redirects,
  and the run fails.
- The session cookie name defaults to `SESSION`. `hydrogen-web` names its cookie `HYDROGEN_SESSION`, so
  live runs need `--session-cookie-name HYDROGEN_SESSION`.
- **Attendance submit is a POST, so it needs a CSRF token.** Hydrogen requires a CSRF token on every
  unsafe method. Pass one with `--csrf-token-env <VAR>`. It is sent as `X-CSRF-TOKEN` (change the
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
`Location` on the same district host, optionally under a path. A redirect to `/sign-in` is always an
error, whatever the endpoint expects, because an unauthenticated run measures nothing real. Paths are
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
  `--expect smart_home=200/304`. (`|` also works if quoted, but `/` needs no shell quoting.)
- `--expect-location <endpoint>=<path>` sets the path an expected redirect must stay under. It cannot
  be the sign-in page.

Requests send `Accept-Encoding: identity`. A response with any other `Content-Encoding` is an error,
because a compressed body cannot be checked for leaks.

## When a run fails

A run fails when any of these hold:

- Any cross-district leak, whether in warm-up, measured traffic or a probe's positive control.
- Any probe is inconclusive (see below).
- Any configured endpoint had no measured requests. The probe is exempt only when there is one district.
- One district, on a live run.
- Every request failed, overall or for one endpoint, whatever `--max-error-rate` allows.
- The error rate exceeds `--max-error-rate`. The default is 0, so one error fails. The budget must be
  below 1, and it is compared exactly in decimal.
- Any warm-up request got a 5xx. Other warm-up errors are counted and reported, but don't fail the run.
- Any endpoint's p95 or p99 exceeds its budget.
- Fewer measured requests ran than planned, or the latency histogram overflowed.

The p95 and p99 latencies cover successful responses only. Failed or leaking requests are timed into
a separate histogram, reported as *Failed-request latency*. So a fast connection refusal or an instant
500 can never pull the percentiles under budget.

## Cross-district probes

The schedule sends about 5% probes, and at least one per district. Each probe asks one district for a
student who belongs to a sibling. Any 2xx answer is a leak.

Before each probe, the harness runs a **positive control**. It asks the student's own district for the
same path, untimed, and that request must get `student_record`'s expected status. If the control fails,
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
  character references (`&#45;`, `&#x2D;`, `&period;` and other named ones), and JSON `-` escapes.
  Decoding repeats, so double encoding is caught too.

With `--require-own-marker`, every 2xx body must also name its own district.

## Limits

| Setting | Limit |
| --- | --- |
| Districts | 20 |
| `--concurrency` | 10,000 |
| `--requests` | 2,000,000 (each keeps an exact latency sample) |
| `--warmup` | 1,000,000 |
| `--max-error-rate` | strictly below 1 |
