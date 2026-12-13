# hydrogen-webhooks

Pure-JVM engines for the M3 Wave 2C `/api/v1` and outbound-webhook work. No Spring, JDBC, JPA or Jackson, and no
dependency on any other Hydrogen module (enforced by `WebhooksBoundaryArchitectureTest`). The host owns persistence,
scheduling (`db-scheduler`) and HTTP routing, and calls these classes.

## `org.hydrogen.webhooks.oauth`

| Class | Job |
|---|---|
| `PkceVerifier` | RFC 7636 `S256` only; a missing or `plain` method fails closed; constant-time compare. |
| `OpaqueTokenGenerator` | 256-bit `hyd_code_` / `hyd_at_` / `hyd_rt_` tokens; store only `hash(raw)`. |
| `ScopeMatcher` | Exact-match scopes; rejects unknown scopes and wildcards. |
| `AuthorizationCodeEvaluator` | Code redemption: TTL of at most 2 minutes, tenant and client binding, byte-exact `redirect_uri`, PKCE `S256`, single use. |
| `RefreshTokenFamilyEvaluator` | RFC 9700 rotation with reuse detection. Returns `ROTATE`, `REJECT` or `REVOKE_ENTIRE_FAMILY`. |

The evaluators are pure. Each one that changes state hands the host a compare-and-set command, and each says in its
type what to do when that compare-and-set loses:

- **Authorization codes.** A `CodeRedemption.Redeem` carries `MarkCodeUsed`. Run
  `UPDATE ... SET used_at = :usedAt WHERE code_hash = :hash AND used_at IS NULL` in the transaction that issues the
  tokens. If it changes zero rows, or a later request presents a used code, the code has been used twice. Revoke every
  token issued from it (`lostCompareAndSet()` / `RevokeTokensIssuedFromCode`), so store the code hash on each token.
  The `redirect_uri` comparison is byte for byte, with no normalisation, prefix match or case folding.
- **Refresh tokens.** A `ROTATE` decision carries a `RotationCommand`. Run
  `UPDATE ... SET state = 'ROTATED' WHERE token_hash = :presented AND state = 'ACTIVE'` in the transaction that inserts
  the successor. **If it updates zero rows, handle it as `REVOKE_ENTIRE_FAMILY`** (`lostCompareAndSet()`). Keep the
  revocation stamp on the family row and pass it in as `RefreshTokenRecord.familyRevokedAt` on every lookup. A
  revoked family never rotates, even for a successor inserted after the revocation.
- **Reuse grace is zero.** A rotated refresh token presented again revokes the family immediately, even a second
  later. A short grace window for confidential clients is a recorded follow-up, not implemented.

## `org.hydrogen.webhooks.delivery`

| Class | Job |
|---|---|
| `WebhookUrlGuard` | HTTPS, no userinfo or fragment, port 443 unless allowlisted, every A/AAAA answer public. |
| `WebhookSigner` | `X-Hydrogen-Timestamp`, plus `X-Hydrogen-Signature` and `X-Hydrogen-Signature-256` with the same `sha256=<hex>` over `"<ts>.<raw body>"`. |
| `HttpWebhookDispatcher` | One signed POST over a connection pinned to the vetted IP: strict HTTP/1.1, no redirects, no proxy, 16 KB response cap, hard total deadline over DNS, connect, TLS and the exchange. |
| `RetryBackoffPolicy` | Six attempts, 30s to 1h backoff, bounded `Retry-After`, dead-letter rules. |

Call `WebhookUrlGuard.validate` when the endpoint is saved. The dispatcher validates again immediately before every
send and then connects only to the addresses that validation approved, as the Rails `DeliverJob` does with
`http.ipaddr = resolved_ip`. It never resolves the hostname a second time. TLS is layered over that pinned socket,
sends the hostname as SNI and verifies the certificate against it (TLS 1.2 or later only).

### Signatures

Every delivery carries both `X-Hydrogen-Signature` (the deployed Rails/5b contract) and `X-Hydrogen-Signature-256`,
with the identical `sha256=<lowercase hex>` value of `HMAC-SHA256(key, "<X-Hydrogen-Timestamp>.<raw body bytes>")`.
The key is the UTF-8 bytes of the **full** `whsec_...` string, prefix included. It is not base64-decoded.
Receivers must verify against the exact bytes received.

### Receivers must dedupe on the body's `id`

Only the timestamp and the raw body are signed. `X-Hydrogen-Delivery` and `X-Hydrogen-Event` are **not** covered by
the signature: anyone replaying a captured request inside the timestamp window can change them without breaking it.
Receivers must deduplicate on the `id` field inside the signed
JSON body, not on a header. The host must build that body with the delivery id, as Rails does with
`{id, event, occurred_at, data}`. Retries resend the same body with a fresh timestamp and signature.

### Deployment requirements

- **Use `DnsResolver.system()`.** The dispatcher dials exactly what the resolver returned to the guard, so a custom
  resolver is part of the SSRF boundary and must return every A/AAAA answer unaltered.
- **Deny egress to private ranges at the network layer.** The webhook worker's host or container must have a firewall
  rule that blocks outbound connections to loopback, RFC 1918, link-local (including `169.254.169.254`), CGNAT and
  IPv6 ULA/link-local ranges. This is a requirement, not an option. The in-process guard enforces the same list, but
  it cannot protect against a JVM, OS or library bug below it.

The loopback http relaxation used by tests is `TestEgressPolicies.loopbackHttpForTests(port)` in the `testFixtures`
source set. The main jar has no public way to enable it. Even when enabled it never admits `https` to loopback or a
mixed loopback/public DNS answer.

## Divergences from 5b

Rails Step 5b (`Webhooks::DeliverJob`, `api_auth_codes`, `api_tokens`) is the deployed contract. This module departs
from it in these places, on purpose:

| Topic | 5b (Rails) | This module | Why |
|---|---|---|---|
| Delivery attempts | 5 | 6 (`RetryBackoffPolicy.defaults()`) | One more try after the 1h cap rides out a receiver's maintenance window. |
| Backoff schedule | 30s, 2m, 10m, 1h, fixed | 30s, 2m, 8m, 32m, 1h, each with ±20% jitter | Jitter stops every endpoint's retries landing at once after an outage; the schedule is computed rather than a table. |
| Response body cap | 2 KB stored | 16 KB read | Leaves room for a receiver's error detail. The host can still store only the first 2 KB. |
| 4xx responses | Retried like any non-2xx | Dead-lettered, except 408 and 429; 3xx too | A 4xx or redirect won't change on retry, so retrying only adds load on the receiver. |
| Timeouts | open 5s, read 10s | connect 5s, headers 10s, hard total 15s that includes DNS | A hard total stops a trickled body or a slow resolver from holding a worker. |
| `User-Agent` | `Hydrogen-SIS-Webhooks/1.0` | `Hydrogen-Webhooks/1` | Receivers' logs show which sender delivered during the cutover. |
| Signature header | `X-Hydrogen-Signature` | Both `X-Hydrogen-Signature` and `X-Hydrogen-Signature-256`, same value | Compatible: existing receivers keep working; `-256` names the algorithm. |
| Token prefix | `h2s_` | `hyd_code_`, `hyd_at_`, `hyd_rt_` | The token type is readable from the prefix (secret scanners, support). **`h2s_` tokens will not survive the cutover**: mobile users sign in again. |
| Token lifetime | 14-day absolute bearer token, no refresh | 15-minute access token plus a 30-day rotating refresh token (90-day family cap) | A short-lived bearer narrows the theft window; rotation with reuse detection (RFC 9700) catches a copied refresh token. |
| Endpoint port | `https` on any port | `https` on 443 only (`WebhookEgressPolicy.production()`); other ports only via `withAllowedPort` | Narrows what a webhook URL can reach. **Before cutover, list existing endpoints on non-443 ports** and allow those ports explicitly, or their deliveries are dead-lettered as `PORT_NOT_ALLOWED`. |
| Request limits | None | Body at most 256 KB; event names and delivery ids must match `[A-Za-z0-9._:-]{1,128}`; anything else is `INVALID_REQUEST` and dead-lettered | Keeps header values safe for the hand-written HTTP/1.1 client. Current Rails event names and UUID delivery ids fit. |
