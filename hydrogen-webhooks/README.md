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
| `RefreshTokenFamilyEvaluator` | RFC 9700 rotation with reuse detection. Returns `ROTATE`, `REJECT` or `REVOKE_ENTIRE_FAMILY`. |

The evaluator is pure. Apply a `ROTATE` decision with one atomic compare-and-set on the presented token's state
(`ACTIVE` to `ROTATED`) in the same transaction that inserts the successor.

## `org.hydrogen.webhooks.delivery`

| Class | Job |
|---|---|
| `WebhookUrlGuard` | HTTPS, no userinfo or fragment, port 443 unless allowlisted, every A/AAAA answer public. |
| `WebhookSigner` | `X-Hydrogen-Timestamp` and `X-Hydrogen-Signature-256: sha256=<hex>` over `"<ts>.<raw body>"`. |
| `HttpWebhookDispatcher` | One signed POST: no redirects, no proxy, 16 KB response cap, hard total deadline. |
| `RetryBackoffPolicy` | Six attempts, 30s to 1h backoff, bounded `Retry-After`, dead-letter rules. |

Call `WebhookUrlGuard.validate` when the endpoint is saved. The dispatcher validates again immediately before every
send. `java.net.http` still resolves the hostname itself at connect time, so keep a network-level deny for private
ranges as defence in depth.

`WebhookEgressPolicy.loopbackHttpForTests(port)` is for tests only. It is off unless that factory is called.
