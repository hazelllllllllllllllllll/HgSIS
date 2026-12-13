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
