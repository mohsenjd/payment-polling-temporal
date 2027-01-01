# payment-polling-temporal

[![CI](https://github.com/mohsenjd/payment-polling-temporal/actions/workflows/ci.yml/badge.svg)](https://github.com/mohsenjd/payment-polling-temporal/actions/workflows/ci.yml)

Demo of tracking payments at a **payment provider that has no webhooks**, using one
[Temporal](https://temporal.io) workflow per payment in a Spring Boot app.

For each payment the workflow:

1. **Submits** it to the provider (idempotency key = payment ID), so nothing can exist at the provider without a tracker.
2. **Polls** the provider with exponential backoff (2s → 3s → 4.5s … capped at 15s in the demo).
3. **Records** the final status with an idempotent compare-and-set (`UPDATE … WHERE status = 'PENDING'`).
4. **Emails the customer** and **sends a signed webhook to the merchant**, in parallel, with independent retries.
5. **Expires** the payment if the provider has not settled it before the deadline (3 minutes in the demo).
6. **Cancels** it at the provider if the merchant asks while it's still pending (a signal), unless it already settled.

Refunds of a succeeded payment get a workflow of their own, `refund-<refundId>`: send to the provider, poll until it
settles, record it, email the customer and send the merchant `refund.succeeded` / `refund.failed`. See
[Refunds](#refunds). A chargeback found on the provider's settlement report gets one too, `chargeback-<id>`: email
the customer and send the merchant `payment.charged_back`. See [Chargebacks](#chargebacks).

```
  POST /api/payments
        │  save PENDING, start workflow "payment-<id>" (3s deadline)
        │  ↳ if Temporal is unreachable: still 201; PendingPaymentStarter starts it later
        ▼
 ┌─────────────────────── PaymentTrackingWorkflow ───────────────────────┐
 │  createPayment ──────────────► [psp-polling queue]  rejected? → FAILED│
 │  recordPspReference                                                   │
 │  loop:                                                                │
 │    fetchStatus ──────────────► [psp-polling queue, rate-limited]      │
 │    final?  ── yes ──► finalizePayment (CAS) ──► changed?              │
 │      │                                    ├─► sendCustomerEmail  ─┐   │
 │      no                                   └─► notifyMerchant     ─┴─► [notifications queue]
 │    past deadline? ── yes ──► EXPIRED, notify                          │
 │    durable timer (wakes early on checkNow / cancel signal), backoff   │
 │    cancel requested? → cancelPayment instead of fetchStatus           │
 └───────────────────────────────────────────────────────────────────────┘
```

## Two polling modes

| | `per-payment` (default) | `bulk` |
|---|---|---|
| Who calls the provider | each payment workflow, `GET /payments/{ref}` with backoff | one `psp-sync` workflow, `GET /payments/changes?since=…` every 3 s |
| Provider calls | grows with the number of pending payments | one per page per interval, regardless of how many are pending |
| How a payment learns its result | its own poll | a `providerUpdate` signal from `psp-sync` |
| Per-payment polling | the main mechanism | a slow fallback (first poll after 30 s, then 30 s → 2 m) in case the feed misses something |
| Requires | nothing special | the provider must offer a "changed since" endpoint |

```
 ┌──────────── psp-sync workflow (one, long-running) ────────────┐
 │ every 3s: since = watermark − overlap                         │
 │   page 1 … n  (cursor) ──► GET /payments/changes   [psp-polling queue, rate-limited]
 │   for each final change ──► signal payment-<clientReference>.providerUpdate
 │   watermark = newest updatedAt seen (only after a complete pass)
 │ continue-as-new every 500 passes                              │
 └───────────────────────────────────────────────────────────────┘
```

Measured on this demo with the same load (20 payments settling within 5–45 s, 20 % provider 503s):

| Mode | Provider calls after creating the payments | |
|---|---|---|
| `per-payment` | **143** status calls | |
| `bulk` | **18** feed calls + **12** fallback status calls = **30** | about 80 % fewer |

The fallback calls are payments that settled after the 30 s fallback delay; with a real provider
the fallback would be minutes, not seconds. In bulk mode, provider calls grow with the number of
pages of changes, not with the number of payments waiting.

Switch with `demo.polling.mode` (`per-payment` | `bulk`):

```bash
./mvnw spring-boot:run -Dspring-boot.run.arguments=--demo.polling.mode=bulk
curl -s localhost:8080/fake-psp/stats                       # provider calls per endpoint
temporal workflow query -w psp-sync --type status           # watermark, passes, changes seen, signalled
```

Starting in `per-payment` mode stops a `psp-sync` workflow left over from a bulk-mode run, since it lives in Temporal rather than in the app.

Everything runs in one app so the demo is self-contained: a **fake provider** (`/fake-psp`) and a
**fake merchant** (`/fake-merchant/webhook`) live alongside the real code and are called over HTTP.

## Run it

Requires Java 21+ and Docker.

```bash
./mvnw spring-boot:run
```

That's it: Spring Boot's Docker Compose support starts everything in `docker-compose.yml` first
and wires the database connection automatically:

| Service | Address |
|---|---|
| App | http://localhost:8080 |
| Postgres 17 | `localhost:5433`, db/user/password `payments` (5432 is left free for a local install) |
| Temporal (dev server) | `localhost:7233`, UI http://localhost:8233 |
| Mailpit | SMTP `localhost:1025`, UI http://localhost:8025 |
| Prometheus | http://localhost:9090 (scrapes the app, evaluates the alert rules) |
| Grafana | http://localhost:3000 (the Payments dashboard; view without logging in; admin / `grafana-change-me`; the production compose file requires a login) |

Containers keep running (and keep their data in named volumes) after the app stops.
`docker compose down` stops them; `docker compose down -v` also wipes the data.
Spring Boot only runs `docker compose up` when nothing is running yet, so after pulling a change
that adds a service, run `docker compose up -d` once yourself.
The schema is managed by Flyway (`src/main/resources/db/migration`); Hibernate only validates it.

Emails are logged by default. To send them to Mailpit instead:
`./mvnw spring-boot:run -Dspring-boot.run.arguments=--demo.email.mode=smtp`.

Running without Docker Compose (e.g. `java -jar`)? Point it at Postgres and Temporal yourself:
`DB_URL`, `DB_USERNAME`, `DB_PASSWORD` and `spring.temporal.connection.target`.

The app needs Temporal reachable at **startup** (the Temporal starter fails fast, so in Kubernetes
the pod restarts until it is). After startup, a Temporal outage does not block the API; see below.

**Demo page:** open http://localhost:8080/demo.html. It plays a shop's checkout on the left (pick a scenario,
pay) and explains, live, what happens in the system on the right: the API's answer, the workflow's provider
checks, the final status, the customer's email (read from Mailpit) and the merchant's webhook, and, for
expired payments, reconciliation with an ops console to accept, refund or resolve. `demo.html?payment=<id>` follows a
payment created elsewhere, e.g. with curl.

Create payments. The fake provider decides the outcome from the cents:

| Amount ends in | Outcome |
|---|---|
| `.13` | DECLINED → payment `FAILED` |
| `.99` | never settles → payment `EXPIRED` after 3 min (or cancel it: `CANCELED`) |
| `.98` | settles as SUCCEEDED after 4 min, i.e. *after* we expired it → see [Reconciliation](#reconciliation) |
| `.97` | accepted, then "lost": the provider answers 404 for it → payment `EXPIRED` after 3 checks (seconds, not 3 min), and reconciliation flags it |
| `.96` | SUCCEEDED, then charged back `demo.psp.fake-chargeback-after` (1 min) later → see [Chargebacks](#chargebacks) |
| `.95` | SUCCEEDED, but the settlement report says 0.50 less → an amount mismatch on the [settlement report](#settlement-report) |
| over `10000` | rejected at creation (422) → payment `FAILED`, no polling |
| anything else | 85% SUCCEEDED, 15% DECLINED, after 5–45 s |

Refunds settle after 3–12 s; a refund amount ending in `.13` fails (`refund_declined`).

```bash
KEY='Authorization: Bearer demo-key-m_123'               # demo merchant m_123's API key, see Access
curl -s -X POST localhost:8080/api/payments -H "$KEY" -H 'Content-Type: application/json' \
  -d '{"amount":25.00,"currency":"EUR","customerEmail":"buyer@example.com"}'

curl -s -H "$KEY" localhost:8080/api/payments/<id>         # status + live progress while the workflow runs
curl -s -H "$KEY" -X POST localhost:8080/api/payments/<id>/check-now   # signal: poll right now
curl -s -H "$KEY" -X POST localhost:8080/api/payments/<id>/cancel      # signal: cancel at the provider (202; GET for the outcome)
curl -s -H "$KEY" -X POST localhost:8080/api/payments/<id>/refunds -H 'Content-Type: application/json' \
  -d '{"amount":10.00,"reason":"returned item"}'                      # refund (omit amount: everything left)
curl -s -H "$KEY" localhost:8080/api/payments/<id>/refunds              # refunds, and what's left to refund
curl -s -H "$KEY" 'localhost:8080/api/payments?status=PENDING&limit=20'  # your payments, newest first
curl -s localhost:8080/fake-merchant/webhook             # webhooks the merchant accepted
```

Then open the Temporal UI at http://localhost:8233 and click a `payment-…` workflow to see every
poll, retry, timer and notification in its history.

Things to try:

- **Kill the app while payments are pending, start it again.** Polling resumes where it left off; no payment is lost or polled twice. (The fake provider keeps its payments in Postgres, table `fake_psp_payments`, so it still knows them after the restart, like a real provider would.)
- **`docker compose stop temporal`, create a payment, `docker compose start temporal`.** The API still answers `201` in ~3s with a PENDING payment that has no provider reference; within ~30s `PendingPaymentStarter` logs `Recovered payment …` and the payment is submitted and tracked normally.
- Watch the logs for `simulating 503` (provider) and `simulating 500` (merchant) and the retries that follow.
- Look at the data: `docker compose exec postgres psql -U payments -c 'select amount, status, psp_reference, failure_reason from payments'`.
- **Take the merchant down and follow the alert**, see [Dead letters](#dead-letters).

### Running in a container

The `Dockerfile` builds the app into an image: a JDK stage compiles it, and the image itself has only a JRE
(Temurin 21 on Alpine), with no build tools, fonts or gnupg. Spring Boot's layers are copied separately, so rebuilding
after a code change only replaces the last, small layer; dependencies stay cached. The app runs as user 10001. Its
heap is sized from the container's memory limit (`MaxRAMPercentage=75`), and it exits on running out of memory, so it
gets restarted rather than limping on. A `HEALTHCHECK` asks `/actuator/health`.

```bash
docker compose --profile app up -d --build     # the whole stack, with the app in a container (stop ./mvnw first: same port)
docker compose --profile app logs -f app
docker compose --profile app stop app          # graceful: in-flight requests finish (up to 20 s), then it exits
```

The `app` service is behind a profile, so `./mvnw spring-boot:run` and a plain `docker compose up` don't start it.
Compose runs it with a read-only root filesystem (only `/tmp` is writable), with no Linux capabilities and no
privilege escalation, and with a 1 GB memory limit. It waits until Postgres and Temporal report healthy. Prometheus
scrapes it on the same port as the app run with `./mvnw`.

`docker stop` (or a Kubernetes rollout) sends SIGTERM to the JVM, which runs as PID 1.
`server.shutdown: graceful` then stops taking requests and finishes the ones in flight, for up to
`spring.lifecycle.timeout-per-shutdown-phase` (20 s). Compose's `stop_grace_period` (30 s) is above that; in
Kubernetes, keep `terminationGracePeriodSeconds` above it too. A workflow activity cut off mid-way is retried by
Temporal on the next instance.

**Production mode in containers.** `prod.env.example` lists every setting [production mode](#production-mode)
requires, with a note on how to generate each one. As shipped, every value in it is refused, so a copy that wasn't
filled in won't start. `docker-compose.prod.yml` runs the stack as its own compose project, with its own database and
Temporal data. It sets `DEMO_PRODUCTION=true` itself, so the setting can't be left out of the env file:

```bash
docker compose --profile app down                 # the demo uses the same ports
cp prod.env.example prod.env                      # git ignores prod.env; fill in every value
docker compose -p payments-prod --env-file prod.env -f docker-compose.yml -f docker-compose.prod.yml \
  --profile app up -d --build
docker compose -p payments-prod logs app          # with a demo setting left: "Production mode is on, but ..." and the list
```

With everything filled in, it starts. `demo.revoke-published-keys=true` (in the example file) revokes the API keys
that the migrations seed, which are in this repository. Each revocation is audited as `system`. Then `/demo.html`
and the fake provider and merchant answer nobody, and `demo-key-…` gets `401`. On a fresh database this is the only
way past the published-keys check: the app can't be started to revoke them through the admin API.

**Running the app as a restricted database user.** By default the app connects as the database owner, which could
also drop the triggers that keep `audit_events` append-only. `ops/db/app-role.sql` creates `payments_app`: it can read
and write the app's tables, but not change the schema, and on `audit_events` it can only insert and select. Flyway keeps
the owner's rights through its own settings:

```bash
# once, after the first start has migrated the database (as the owner):
docker compose exec -T postgres psql -U payments -d payments -v app_password="'<new password>'" -f - < ops/db/app-role.sql
# then in prod.env:
#   DB_USERNAME='payments_app'   DB_PASSWORD='<new password>'
#   SPRING_FLYWAY_USER='payments'   SPRING_FLYWAY_PASSWORD='<the owner password>'
```

Tried on the demo database: the app started as `payments_app` (Flyway as the owner), took a payment, created and
revoked a key and wrote audit events; as that role `update`, `delete`, `truncate` and `drop trigger` on `audit_events`,
`create table` and reading `flyway_schema_history` are refused. A later migration that adds a table gets the same
grants; one that adds an audit-like table needs its own `revoke`. Without the setup the app still runs as the owner; set `demo.require-restricted-db-user=true` (env `DEMO_REQUIRERESTRICTEDDBUSER`) to make production mode refuse an owner connection.

The image is built and scanned in CI (job *Container image*), but not pushed to a registry. CI then starts it with
Postgres and Temporal, waits for it to report healthy, and sends a payment through. It also checks that production
mode refuses the demo settings. The scan is Trivy: it fails on any HIGH or CRITICAL finding that has a fix. To scan
locally:

```bash
docker build -t payment-polling-temporal:local .
docker run --rm -v /var/run/docker.sock:/var/run/docker.sock -v "$PWD/.trivyignore.yaml:/.trivyignore.yaml:ro" \
  aquasec/trivy:0.77.0 image --db-repository ghcr.io/aquasecurity/trivy-db:2 \
  --java-db-repository ghcr.io/aquasecurity/trivy-java-db:1 --ignorefile /.trivyignore.yaml \
  --ignore-unfixed --severity HIGH,CRITICAL payment-polling-temporal:local
```

Findings are handled like this:

- **Patched dependency versions.** Where Spring Boot 4.2.1 manages a vulnerable version, the `pom.xml` overrides it
  with a patched one (today only Guava, which Temporal's SDK brings). Remove each override once a Boot upgrade
  brings that version or newer.
- **Alpine fixes.** The image takes Alpine's security fixes at build time (`apk upgrade`).
- **Accepted findings.** What can't be fixed yet is listed in `.trivyignore.yaml`, each entry with why it doesn't
  apply here and an expiry date that makes CI fail again. It is empty now: the Spring MVC findings went with Spring
  Framework 7, and the busybox ones once Alpine shipped a fix.

**Staying patched.** New vulnerabilities are published against images that haven't changed, so a scan at build time
isn't enough:

- **Weekly rescan.** `.github/workflows/image-scan.yml` rebuilds the image from `main` every Monday, without the layer
  cache (fresh base image, fresh Alpine fixes), and scans it with that day's database. A failure is emailed like any
  failed run; it also fails when an accepted finding in `.trivyignore.yaml` expires. *Run workflow* in the Actions tab
  scans on demand.
- **Dependabot** (`.github/dependabot.yml`) proposes updates every Monday, each as a pull request that CI tests and
  scans: Maven dependencies (routine bumps in one pull request), the Dockerfile's base images, the compose services'
  images and the CI actions. New releases wait 3 days first. Security fixes come as soon as they are published.
  Major versions of Spring Boot, the base images and the compose images are never proposed: Spring Boot 5, a new
  Java, or a Postgres major (which can't read the old data volume without `pg_upgrade`) is a migration, not a bump. The Trivy version in the CI commands is pinned by
  hand.

## Access

**Merchants** call the payment API (`/api/payments/**`), and read their [audit trail](#audit-trail) (`/api/audit`), [statements](#merchant-statements) (`/api/statements/{date}`) and [webhook settings and deliveries](#webhook-settings) (`/api/webhook`, [log](#webhook-delivery-log)), with `Authorization: Bearer <api key>`. The merchant is the
key's owner: `merchantId` in the request body is optional, and must match the key if sent (`403` otherwise). A
merchant sees only its own payments; anyone else's is a `404`, so it can't even tell which ids exist. Keys live in the
`merchant_api_keys` table as SHA-256 hashes only (migration V10); a merchant may have several. Demo merchants, with
publicly known keys:

| Merchant | API key |
|---|---|
| `m_123` | `demo-key-m_123` |
| `m_demo` | `demo-key-m_demo` |
| `m_northwind` (the demo page's shop) | `demo-key-m_northwind` |

To add a merchant: `insert into merchants (id, name) values ('m_x', 'X')`, then create its first key through the
admin API below.

**Rotating a key without downtime.** Ops create a new key, give it to the merchant, and revoke the old one once the
merchant has switched, at once or after a grace period:

```bash
curl -s -u ops:ops-change-me localhost:8080/api/admin/merchants/m_123/keys          # keys: name, prefix, last used, revoked
curl -s -u ops:ops-change-me -X POST localhost:8080/api/admin/merchants/m_123/keys \
  -H 'Content-Type: application/json' -d '{"name":"Rotation December"}'           # 201: {"key":"pk_…"} shown this once
curl -s -u ops:ops-change-me -X POST localhost:8080/api/admin/merchants/m_123/keys/<keyId>/revoke \
  -H 'Content-Type: application/json' -d '{"graceMinutes":1440,"reason":"routine rotation"}'
```

**Merchants can do the same themselves**, with any working key: `GET /api/keys`, `POST /api/keys` (`{"name": …}`) and
`POST /api/keys/{keyId}/revoke` (optional `graceMinutes`, `reason`). The merchant is the key's owner, never a path
or body field; another merchant's key id is a `404`. The same rules apply (5 active keys, grace up to 7 days, the
last working key can't be revoked), but there is no `force`: locking itself out is for ops to do on request. Events
are audited with the merchant as the actor. Note that a leaked key can also mint and revoke keys, as it can already
change the webhook URL: revoke it from the admin API, which also works when the merchant's keys are all gone.

- The new key (`pk_` + 256 random bits) is returned once, with `Cache-Control: no-store`; only its hash and its first
  11 characters (`prefix`, to tell keys apart) are kept.
- Both keys work until the old one's revocation takes effect (`graceMinutes`, 0 by default, at most 7 days).
  `lastUsedAt` (updated at most once a minute) shows whether the merchant still uses the old key.
- Keys aren't cached: a revoked key gets `401` on its next request.
- Revoking a merchant's last working key is refused (`409`), because it would lock the merchant out; pass
  `?force=true` in an emergency (leaked key, suspended merchant). At most 5 active keys per merchant.
- Every create and revoke is recorded in the [audit trail](#audit-trail) with who did it; the key itself never is.

**Rate limit.** Each merchant may send bursts of up to 50 requests to the payment API, then 20 per second on
average (`demo.rate-limit`, with per-merchant overrides). Over it, the answer is `429` with `Retry-After` (seconds)
and a detail naming the limit, before any work is done. Ops calls aren't limited. Refused requests are counted per
merchant (`api_rate_limited_total`), and `MerchantRateLimited` alerts when a merchant is refused for 10 minutes
straight, which usually means a retry loop that ignores `Retry-After`.

**Failed authentications per address.** A request with no API key, or one that matches no merchant (including a
revoked key), is refused with `401`, and still costs a database lookup. So each client address may fail only 20
times at once, then 5 per second on average (`demo.auth-failure-limit`). Over that, requests from that address get
`429` with `Retry-After` before anything is looked up. A key that authenticated in the last 10 minutes is still let
through, so a working merchant behind the same NAT or proxy as a broken client isn't locked out. Ops (Basic) aren't
counted. Failures are counted by reason (`api_auth_failed_total{reason="missing|unknown_key"}`), refusals in
`api_auth_throttled_total`, and `ApiAuthFailuresHigh` alerts on a steady stream: usually a merchant still sending a
revoked key, or someone guessing keys.

The address is the TCP peer. Behind a reverse proxy or load balancer, list it in
`demo.auth-failure-limit.trusted-proxies` (addresses or CIDR ranges): then the nearest address in `X-Forwarded-For`
that isn't a trusted proxy counts, read from the right, since everything to the left was written by the client.
Without a trusted proxy the header is ignored, because anyone can write it. Memory is bounded
(`max-tracked-addresses`, default 10 000): addresses that stopped failing are forgotten first.

**Ops** use HTTP Basic on `/api/admin/**` and `/actuator/**`, and may also read any payment, call check-now and
cancel or refund it (support; cancels and refunds are recorded in the [audit trail](#audit-trail)), but not create payments. Accounts come from `demo.security`:

| Account | Demo password | May use |
|---|---|---|
| `ops` | `ops-change-me` | admin API (dead letters, reconciliations, merchant keys) and every actuator endpoint |
| `prometheus` | `metrics-change-me` | `/actuator/prometheus` only; `ops/prometheus/prometheus.yml` scrapes with it |

`/actuator/health` and `/actuator/info` stay open for load balancers and probes, and so do the two fakes and the
demo page. No session cookie is issued, so every call carries its credentials; CSRF
protection is off for that reason. Every admin decision (accept, refund, resolve, replay) is recorded in the
[audit trail](#audit-trail) with the user who made it. The app logs a warning at startup while a demo password is in use.

**Wrong passwords are limited per address.** There's no login page: with Basic every request is a login, so the
limit sits in front of every place Basic is accepted (`/api/admin/**`, actuator, support calls on the payment API).
Each client address may send 10 wrong passwords at once, then one more every 6 s (`demo.ops-login-limit`). Over that,
Basic requests from it get `429` with `Retry-After` before the password is checked, which also matters because a
`{bcrypt}` check is deliberately slow. Credentials that worked in the last 10 minutes still get in from a limited
address, so a guessing script next to the real ops (or Prometheus) doesn't lock them out; only an HMAC of them is
kept in memory, under a key made at startup. There's no lockout per username, since anyone could then lock out `ops`
by guessing wrong. Addresses are worked out as for the API-key limit, including its `trusted-proxies`. Each failure
is logged (`Wrong ops password for user '…' from <address>`, never the password) and counted in
`ops_login_failed_total{username}`: one series per configured account, plus `other` for any made-up name.
`OpsLoginFailures` alerts on a steady run.

## Metrics and alerts

`GET /actuator/prometheus` exposes three kinds of metrics, and Prometheus in `docker-compose.yml`
scrapes them every 5 s:

| Metric | What it tells you |
|---|---|
| `payments_accepted_total`, `payments_finalized_total{status}` | Throughput and outcome mix (SUCCEEDED / FAILED / EXPIRED / CANCELED) |
| `payment_time_to_final_seconds{status}` (histogram) | How long customers wait for a result; p50/p95/p99 |
| `payments_pending`, `payments_pending_oldest_age_seconds` | Backlog, and whether tracking is stuck |
| `api_rate_limited_total{merchant}` | Payment API requests refused by a merchant's rate limit |
| `ops_login_failed_total{username}`, `ops_login_throttled_total` | Wrong ops or metrics passwords (`other`: a username that isn't a configured account), and Basic requests refused because their address sent too many |
| `api_auth_failed_total{reason}`, `api_auth_throttled_total` | Payment API requests with no key (`missing`) or an unknown or revoked one (`unknown_key`), and those refused because their address failed too often |
| `refunds_requested_total`, `refunds_finalized_total{status}`, `refund_time_to_final_seconds`, `refunds_pending`, `refunds_pending_oldest_age_seconds` | Refunds asked for, how they ended and how long they took; whether one is stuck |
| `notifications_attempts_total{channel,outcome}` | Email and webhook delivery attempts, including failed ones that will be retried, and webhooks `held` because the merchant's endpoint is paused |
| `webhook_endpoints_failing`, `webhook_endpoints_paused` | Merchants whose webhook endpoint has failed since it last accepted one, and those [paused](#webhook-endpoint-health) |
| `watchdog_heartbeat_age_seconds` | Time since Alertmanager's last [Watchdog](#watchdog) heartbeat (about a minute at most while alerting works) |
| `dead_letters_open{channel}`, `dead_letters_recorded_total`, `dead_letters_replays_total{outcome}` | Notifications that gave up, and what happened to them |
| `psp_sync_pages_total`, `psp_sync_changes_total`, `psp_sync_signalled_total` | Bulk-mode feed activity |
| `settlement_discrepancies_found_total{kind}`, `settlement_discrepancies_open`, `settlement_reconciled_through_seconds` | Settlement report: disagreements found (once each), those waiting for a person, and the end of the latest reconciled day (NaN until the first) |
| `http_client_requests_seconds{uri,status,outcome}` | Every provider and merchant call, timed by Spring, as a histogram (buckets from 25 ms to 15 s, set in `application.yml`) for p50/p95/p99 per endpoint |
| `temporal_*` | Temporal SDK: workflow/activity latency, failures, task slots, schedule-to-start (worker saturation) |

Business metrics are recorded in activities and application code, never in workflow code:
workflow code re-runs on replay, so counting there would double-count. All counters are
registered at 0 on startup so `rate()`/`increase()` work before the first event.

Alert rules (`ops/prometheus/alerts.yml`, unit-tested in `alerts.test.yml` with `promtool test rules`), visible at http://localhost:9090/alerts and [sent to people](#routing-alerts) by Alertmanager:

| Alert | Fires when |
|---|---|
| `PaymentAppDown` | the app can't be scraped for 1 min |
| `NotificationDeadLettered` | any dead letter is open for 1 min (description says how to replay/resolve) |
| `PaymentTrackingStuck` | the oldest pending payment is older than 15 min, i.e. past the polling timeout |
| `PaymentsExpiring` | a payment expired without a final provider status in the last 15 min (reconciliation starts automatically) |
| `PaymentNeedsReconciliation` | an expired payment needs a person: the provider settled it late, or still has no final status |
| `ProviderErrorRateHigh` | more than 25 % of provider calls fail for 5 min: 5xx, 408, 429 or no response. A 404, 409 or 422 is the provider answering, not failing |
| `ProviderSlow` | a provider endpoint's p95 call time is above 5 s for 10 min |
| `MerchantRateLimited` | a merchant has been refused by its rate limit (more than 1 request/min) for 10 min |
| `OpsLoginFailures` | more than 3 wrong ops or metrics passwords a minute for 10 min |
| `ApiAuthFailuresHigh` | more than 30 payment API requests a minute fail authentication (no key, unknown or revoked key) for 10 min |
| `RefundTakingLong` | the oldest pending refund is older than 30 min (refunds have no deadline; set this to your provider's) |
| `SettlementDiscrepancies` | a settlement discrepancy has been open for 5 min |
| `SettlementNotReconciled` | yesterday's settlement report still isn't reconciled 6 h into today (the latest reconciled day ended over 30 h ago) |
| `WebhookEndpointsPaused` | a merchant's webhook endpoint has been [paused](#webhook-endpoint-health) for 5 min: its webhooks are held |
| `Watchdog` (no severity) | always: the heartbeat of the alerting path, sent to the app, never to a person ([Watchdog](#watchdog)) |
| `WebhookSecretsUnreadable` (critical) | a merchant's webhook secret is encrypted with a key that isn't configured, or failed to decrypt while signing, for 2 min ([rotation](#rotating-the-encryption-key)) |

### Routing alerts

Prometheus sends firing alerts to Alertmanager (http://localhost:9093, `ops/alertmanager/alertmanager.yml`), which
decides who hears about them. In the demo both receivers are email to Mailpit (http://localhost:8025), so you see the
exact message on-call would get:

| | Critical | Warning |
|---|---|---|
| Receiver | `page` (production: PagerDuty or Opsgenie) | `team` (production: a Slack channel) |
| Repeated while firing | every hour | every 12 hours |
| Alerts | `PaymentAppDown`, `PaymentTrackingStuck`, `PaymentNeedsReconciliation`, `WebhookSecretsUnreadable` | the other eleven |

- **One message per alert**, listing every instance (each merchant, each channel), sent 10 s after the first one
  fires so related ones arrive together, and a "RESOLVED" message when it clears.
- **Some alerts hide others**: while `PaymentAppDown` fires nothing else is sent (every other alert is about the app,
  and their metrics vanished with it); `ProviderErrorRateHigh` hides `ProviderSlow`; `PaymentNeedsReconciliation`
  hides `PaymentsExpiring`.
- **Every message links** to the alert's [runbook](#runbook) entry and its panel on the Payments dashboard. Both
  addresses are at the top of `ops/alertmanager/templates/email.tmpl`; change them for your deployment.
- **CI checks** the config with `amtool check-config`, that a critical alert pages, a warning (or an alert with
  no severity) goes to the team and `Watchdog` goes to the heartbeat, and that every other rule is either critical or
  warning.
- **Silence** an alert you are working on in the Alertmanager UI (or `amtool silence add alertname=…`), so it stops
  repeating; it comes back if it is still firing when the silence ends.

For production: replace the email receivers with `pagerduty_configs` and `slack_configs`, keeping their keys in
files mounted from a secret (`routing_key_file`, `api_url_file`); run two or more Alertmanagers as a cluster; and send
the [Watchdog](#watchdog) heartbeat to an outside dead man's switch as well (`WATCHDOG_PING_URL`).

### Watchdog

Nothing above can tell you that Prometheus or Alertmanager itself is down: they are what would tell you. So the
`Watchdog` alert fires all the time (`expr: vector(1)`), and Alertmanager sends it every minute to the app, not to a
person (receiver `heartbeat`, a webhook to `POST /api/watchdog/heartbeat` with the monitoring account). Each
heartbeat proves the whole path works: Prometheus evaluating rules, Alertmanager routing, a notification delivered.

When heartbeats stop for `demo.watchdog.silent-after` (5 min), the app emails `demo.watchdog.email` (the on-call
address) itself, directly over SMTP: *[WATCHDOG] Alerts are not getting through*, with what to check. It sends one
more email when they are back, *[WATCHDOG] Alerts get through again*, which also says that alerts fired meanwhile
were not delivered.

- **Armed by the first heartbeat.** Before any heartbeat has arrived, silence means "not set up here" (tests, a
  laptop without Alertmanager), not "down", so nothing is sent.
- **Once per silence.** The state is one row in Postgres (migration V18), locked while it is checked, so several app
  instances send each email once. An email that fails to send is retried at the next check.
- **Every minute, really.** Alertmanager resends only at a `group_interval` tick after `repeat_interval` has passed,
  so the heartbeat route uses 30 s for both. With 1 min for both it would arrive every 2 minutes; a `silent-after`
  close to that would then report silences that aren't there.
- **An outside dead man's switch.** The app's own email can't cover the app being down at the same time, since the
  app is what notices; and if the whole host goes, nothing does. So set `demo.watchdog.external-ping-url`
  (environment: `WATCHDOG_PING_URL`) to a check-in URL from an outside service (Healthchecks.io, or your pager's
  heartbeat feature, set to expect a ping every minute with a few minutes' grace). Each heartbeat is then also sent
  there with a GET, so the outside service raises the alarm when pings stop, whatever the cause. Empty (the default)
  is off. It must be https (the URL is the secret), except for localhost; it is never logged beyond its host; a
  failing ping never fails a heartbeat and is counted in `watchdog_external_pings_total{result=ok|failed}`.

Try it: with the app running, wait for a heartbeat (`watchdog_heartbeat_age_seconds` on `/actuator/prometheus`), then
`docker compose stop alertmanager`. About 5 minutes later Mailpit has the email; `docker compose start alertmanager`
for the second one. To see it sooner, start the app with `--demo.watchdog.silent-after=2m`.

### Runbook

What to do when each alert fires. The alert emails link here.

#### PaymentAppDown
Prometheus can't scrape the app for 1 minute: nothing polls the provider, sends notifications or answers the API.
Check the process and its last log lines (out of memory, failed startup, a [production-mode](#production-mode) refusal),
then `/actuator/health`. Payments are safe: Temporal keeps every workflow and they carry on when workers return.

#### PaymentTrackingStuck
The oldest pending payment is past the polling timeout, so tracking itself is broken. Check Temporal (UI at
http://localhost:8233: are workflows running, are tasks waiting?), the workers' task slots on the dashboard, and the
`PendingPaymentStarter` logs.

#### PaymentNeedsReconciliation
An expired payment needs a decision: the provider settled it late or still has no final status. List them with
`GET /api/admin/reconciliations` and decide each one (accept or refund), as described in the reconciliation section.

#### WebhookSecretsUnreadable
Merchants' webhook secrets are encrypted with a key the app doesn't have, so their webhooks can't be signed.
`GET /api/admin/webhook-secrets/keys` shows the missing key id; put that key back, restart, re-encrypt, then remove it
([rotation](#rotating-the-encryption-key)).

#### NotificationDeadLettered
An email or webhook gave up after its retries. `GET /api/admin/dead-letters?status=OPEN` lists them; once the
endpoint works, replay (`POST /api/admin/dead-letters/{id}/replay`) or resolve by hand. A merchant can see its own
delivery attempts and redeliver.

#### ProviderErrorRateHigh
More than a quarter of provider calls fail (5xx, 408, 429, no answer). Check the provider's status page and the
Provider row of the dashboard. Activities retry by themselves; if it lasts, tell merchants results are delayed.

#### ProviderSlow
A provider endpoint's p95 is above 5 s. Calls give up at 13 s and activities at 15 s, so a little slower becomes
timeouts. Check the provider's status page; if it lasts, ask them.

#### PaymentsExpiring
Payments are reaching their polling timeout without a final status. Reconciliation starts by itself; look for a
pattern (one payment method, one merchant) and whether the provider is degraded.

#### RefundTakingLong
The oldest pending refund is older than 30 minutes. Look it up at the provider; set the threshold to how long your
provider's refunds really take.

#### MerchantRateLimited
A merchant has been over its rate limit for 10 minutes: usually a retry loop that ignores `Retry-After`. Contact
them; if the traffic is real, raise their limit (`demo.rate-limit.merchants.<id>`).

#### ApiAuthFailuresHigh
Many payment API requests have no key or an unknown one: a merchant still sending a revoked key, or someone guessing.
Addresses over the limit already get `429`. Check recent key revocations in the audit trail.

#### OpsLoginFailures
Wrong ops or metrics passwords, steadily. If it isn't a colleague with an old password, someone is guessing: check
where it comes from at the load balancer, and rotate the passwords.

#### SettlementDiscrepancies
The provider's settlement report disagrees with our records. `GET /api/admin/settlements/discrepancies` lists them
with what each side says; resolve each once you know which is right.

#### SettlementNotReconciled
Yesterday's report still isn't reconciled 6 hours into today: the report is late or the run failed. Check the
provider, then run it again with `POST /api/admin/settlements/{date}/run`.

#### Watchdog
Never sent to a person: it's the heartbeat ([Watchdog](#watchdog)). If you got *[WATCHDOG] Alerts are not getting
through*, check in this order: Prometheus is up and shows `Watchdog` firing (http://localhost:9090/alerts);
Alertmanager is up and has it (http://localhost:9093); Alertmanager's log has no failed notifications for receiver
`heartbeat` (wrong URL or password, the app unreachable). Until it's fixed, nothing else alerts: watch the dashboard.
When it's back, look for anything that fired meanwhile.

#### WebhookEndpointsPaused
A merchant's webhook endpoint failed for 3 days and was [paused](#webhook-endpoint-health): its webhooks are held, not
sent. `GET /api/admin/webhook-health?state=PAUSED` lists who, with the last error and contact address. The merchant
was emailed if it set a contact; tell them anyway. Once their endpoint works, a test webhook from them resumes it (or
`POST /api/admin/webhook-health/{merchantId}/resume`), and the held webhooks go out at the next check.

### Dashboard

Grafana (http://localhost:3000) opens on the **Payments** dashboard, refreshed every 10 s. Each panel's ⓘ says
what to look for. Top to bottom:

- **Right now**: app up, pending payments, the oldest one, payments that need a person, open dead letters,
  and the provider error rate, coloured at the same thresholds as the alerts.
- **Refunds**: requested and settled per minute, pending refunds and the oldest one, and time to settle.
- **Merchant API and ops logins**: payment API requests by endpoint and status (401: unknown or revoked key, 429: rate limited),
  refused requests per merchant, failed API key authentications by reason, and wrong ops passwords by username, each
  with the requests throttled for them.
- **Payments**: created and finalized per minute by outcome, time to a final status (p50/p95/p99), and outcomes in
  the selected time range.
- **Provider**: calls per second by endpoint and status, call time (p95 per endpoint, p50 and p99 overall, with the 5 s alert line), and the bulk changes feed.
- **Notifications**: email and webhook attempts (failures here are retries, not lost messages) and dead letters.
- **Reconciliation**: outcomes, and expired payments waiting for a person.
- **Settlement report**: open discrepancies, those found in the selected range by kind, and how long ago the latest
  reconciled day ended (red past 30 h).
- **Temporal workers**: how long activities wait for a worker (saturation, or the provider rate limit), busy task
  slots, and failures per activity type.

The dashboard is provisioned from `ops/grafana/dashboards/payments.json`, with the Prometheus datasource from
`ops/grafana/provisioning`. Edit the JSON, not the UI: Grafana reloads the file within 10 s and doesn't
save UI edits, so the dashboard stays reviewed in git. `DeadLetterAndMetricsIntegrationTest` checks that
every metric it queries is one the app exports, so renaming a metric can't silently empty a panel.

## Audit trail

Every action someone takes on purpose is recorded in `audit_events` (migration V11):

| Action | By |
|---|---|
| `PAYMENT_CANCEL_REQUESTED`, `REFUND_REQUESTED` | merchant or ops (support) |
| `LATE_SUCCESS_ACCEPTED`, `RECONCILIATION_REFUNDED`, `RECONCILIATION_RESOLVED` | ops |
| `CHARGEBACK_RECEIVED` | the provider (`actorType` `PROVIDER`), found on its settlement report |
| `WEBHOOK_URL_CHANGED`, `WEBHOOK_SECRET_CREATED`, `WEBHOOK_SECRET_RETIRED`, `WEBHOOK_REDELIVERED` | merchant |
| `WEBHOOK_SECRETS_REENCRYPTED` | ops |
| `DEAD_LETTER_REPLAY_STARTED`, `DEAD_LETTER_RESOLVED` | ops (`DEAD_LETTER_RESOLVED` also the merchant, by redelivering) |
| `SETTLEMENT_DISCREPANCY_RESOLVED` | ops |
| `API_KEY_CREATED`, `API_KEY_REVOKED` | ops |

Each event has who (`actorType` `OPS`/`MERCHANT`/`PROVIDER`, `actor`), when, which merchant, payment, refund, dead letter or key,
and details: amount and reason, a resolution note, a revocation's grace period. Never an API key.

```bash
curl -s -u ops:ops-change-me 'localhost:8080/api/admin/audit?merchantId=m_123'                  # newest first
curl -s -u ops:ops-change-me 'localhost:8080/api/admin/audit?paymentId=<id>'
curl -s -u ops:ops-change-me 'localhost:8080/api/admin/audit?actor=ops&action=API_KEY_REVOKED&from=2026-12-01T00:00:00Z&limit=20'
```

Filters combine; `limit` is 1–200 (default 50), and `nextCursor` goes back as `cursor` for the next page.

- **Recorded if and only if it happened.** The event is written in the action's own database transaction, so a
  refused or failed action leaves none. Where the action is a Temporal signal or workflow start (accept, resolve,
  replay), the event is written first and the transaction commits only if the signal went out. `AuditTrail.record`
  refuses to run outside a transaction, so new code can't forget.
- **Append-only.** Database triggers refuse `UPDATE`, `DELETE` and `TRUNCATE` on the table, whoever asks.
- **Also in the log.** Each event is logged to the `audit` logger once it has committed, e.g.
  `merchant m_123 REFUND_REQUESTED merchant=m_123 payment=… refund=… {amount=1.00, currency=EUR, reason=…}`.

## Dead letters

When a customer email or merchant webhook is still failing at the end of its retry window
(`demo.notifications.retry-window`, 1 day by default), the workflow records it in the
`dead_letters` table instead of failing or silently dropping it. The payment itself is already
final; only the notification is parked.

```bash
curl -s -u ops:ops-change-me 'localhost:8080/api/admin/dead-letters?status=OPEN'          # what needs attention
curl -s -u ops:ops-change-me -X POST localhost:8080/api/admin/dead-letters/<id>/replay    # durable re-send, 202
curl -s -u ops:ops-change-me -X POST localhost:8080/api/admin/dead-letters/<id>/resolve \
  -H 'Content-Type: application/json' -d '{"note":"merchant confirmed via support"}'
```

- A replay runs as its own workflow (`dead-letter-replay-<id>`) with the same retries as the
  original attempt, so a merchant that is still down doesn't lose the replay either. A second
  replay while one is running gets `409`.
- The merchant receives the same event id as the original attempt, so it can de-duplicate.
- Status goes `OPEN` → `REPLAYED` (delivered) or `RESOLVED` (closed by a person, with a note).
  A replay that gives up again keeps it `OPEN` with the new error and a higher `replay_attempts`.
- At most one open dead letter per payment and channel (partial unique index), which also makes
  recording it idempotent.

Try it with a short retry window:

```bash
./mvnw spring-boot:run -Dspring-boot.run.arguments="--demo.notifications.retry-window=20s --demo.notifications.max-interval=4s"
curl -s -X POST 'localhost:8080/fake-merchant/outage?down=true'      # merchant endpoint down
# create a payment as above; ~20 s after it settles, the webhook is dead-lettered and
# NotificationDeadLettered fires in Prometheus a minute later
curl -s -X POST 'localhost:8080/fake-merchant/outage?down=false'     # merchant back
# replay it: the merchant gets the event once, the dead letter is REPLAYED, the alert clears
```

The admin endpoints need the ops account, see [Access](#access).

**Merchants read their own trail** with their API key, to answer "who refunded this order, us or your support
team?" without a ticket:

```bash
curl -s -H 'Authorization: Bearer demo-key-m_123' 'localhost:8080/api/audit'                       # newest first
curl -s -H 'Authorization: Bearer demo-key-m_123' 'localhost:8080/api/audit?paymentId=<id>&action=REFUND_REQUESTED'
```

- Only the caller's merchant, taken from the key, never from a parameter. Another merchant's `paymentId` gives an
  empty page, like an unknown one. Filters: `paymentId`, `action`, `from`/`to`; `limit` 1–100, same cursor paging.
- Only actions on its payments: `PAYMENT_CANCEL_REQUESTED`, `REFUND_REQUESTED`, `LATE_SUCCESS_ACCEPTED`,
  `RECONCILIATION_REFUNDED`, `RECONCILIATION_RESOLVED`, `CHARGEBACK_RECEIVED` (actor `"provider"`), and its own
  webhook setting changes and redeliveries. API key and dead-letter events are ops-internal; asking for
  them is a `400` that lists the allowed actions.
- Support stays anonymous: an ops action shows `actorType: OPS`, `actor: "support"`, never the username, and only
  `amount`, `currency` and `reason` details, never support's notes.
- Ops get `403` here (they have `/api/admin/audit`); the merchant rate limit applies as usual.

## Reconciliation

`EXPIRED` means "we stopped waiting", not "no money moved": the provider may still settle the payment
later. So every expired payment gets a reconciliation workflow (`reconcile-<paymentId>`) that keeps
asking the provider what really happened, slowly, for `demo.reconciliation.window` (10 min in the demo;
about a week in production). If the payment expired before the provider's create response reached us,
it looks the payment up by our own id.

| The provider says | Reconciliation | What happens |
|---|---|---|
| declined / error | `CONFIRMED_UNPAID` | Closed. No money moved; the customer was already told. |
| no such payment | `NOT_AT_PROVIDER` | Closed. It was never submitted. |
| **succeeded** (late) | `NEEDS_ACTION` | Money moved, but the customer was told "we could not confirm your payment". Alert fires; a person decides. |
| still not final after the window | `NEEDS_ACTION` | Alert fires; check with the provider, then resolve. |

Nothing changes a final payment automatically: the customer may already have paid again, so accepting
a late success blindly could charge them twice. The workflow waits (for days if need be, at no cost)
for one of three decisions:

```bash
curl -s -u ops:ops-change-me 'localhost:8080/api/admin/reconciliations?status=NEEDS_ACTION'
curl -s -u ops:ops-change-me -X POST localhost:8080/api/admin/reconciliations/<paymentId>/accept     # keep the sale, 202
curl -s -u ops:ops-change-me -X POST localhost:8080/api/admin/reconciliations/<paymentId>/refund \
  -H 'Content-Type: application/json' -d '{"note":"customer already paid again"}'            # give it back, 202
curl -s -u ops:ops-change-me -X POST localhost:8080/api/admin/reconciliations/<paymentId>/resolve \
  -H 'Content-Type: application/json' -d '{"note":"cancelled at provider, ref 123"}'
```

- **accept** (late success only, otherwise `409`): the payment goes `EXPIRED` → `SUCCEEDED`, and the
  customer gets "Your payment was successful" and the merchant a `payment.succeeded` webhook (event id
  `<paymentId>:SUCCEEDED`, distinct from the earlier `:EXPIRED` one), with the usual retries and dead letters.
- **refund** (late success only, otherwise `409`; note optional): gives the money back through the normal
  [refund](#refunds) flow, for a customer who already paid again or no longer wants the order. See below.
- **resolve** (note required): closes it after handling it another way, outside this system, e.g. cancelling at
  the provider. The payment stays `EXPIRED`.

**Refunding from the case.** One transaction locks the payment, checks the case is `NEEDS_ACTION` with a late
success, saves a full refund (`PENDING`) and records `RECONCILIATION_REFUNDED` and `REFUND_REQUESTED` in the audit
trail. After the commit the refund's own workflow starts (provider call, polling, "Your refund of … is on its way"
email, `refund.succeeded` webhook, retries, dead letters), and the reconciliation workflow is signalled to watch it:

```
NEEDS_ACTION ──refund──► REFUNDING ──refund settled──► REFUNDED (closed, note says which refund)
      ▲                      │
      └──── refund failed ───┘   detail says why; refund again, accept, or resolve
```

- The answer is `202` with the refund and its `Location` under the payment
  (`/api/payments/<id>/refunds/<refundId>`), so the merchant can read it with its own key too.
- **Safe to retry, no key needed.** While the case is open, a retry returns the refund already made
  (`Idempotent-Replayed: true`) and signals the workflow again; the workflow ignores a second signal for the
  same refund. If the signal is lost after the commit, the refund still happens and the retry tells the workflow.
- Accept and resolve are refused while the refund is at the provider (`409`, and the workflow ignores them).
- The payment stays `EXPIRED`: the sale never happened. It is the only refund that isn't of a `SUCCEEDED` payment;
  the merchant API still refuses that (`409`).
- If the payment expired before we got the provider's reference, the reference the reconciliation found is saved
  on the payment, since the refund needs it.
- The reconciliation workflow checks the refund's status in our database (soon at first, then backing off to
  `max-interval`), rather than the refund workflow knowing about reconciliations.
- `REFUNDING` doesn't count as needing action, so `PaymentNeedsReconciliation` clears once ops decide.

## Refunds

Only a `SUCCEEDED` payment can be refunded, in full or in parts, never more in total than was paid (an expired
payment the provider settled late is refunded from its [reconciliation](#reconciliation) instead):

```bash
KEY='Authorization: Bearer demo-key-m_123'
curl -s -H "$KEY" -X POST localhost:8080/api/payments/<id>/refunds -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: refund-1' -d '{"amount":10.00,"reason":"returned item"}'   # 201, status PENDING
curl -s -H "$KEY" localhost:8080/api/payments/<id>/refunds/<refundId>             # PENDING → SUCCEEDED / FAILED
curl -s -H "$KEY" localhost:8080/api/payments/<id>/refunds   # all of them: refunded, pending, refundable
```

| Answer | When |
|---|---|
| `201` PENDING | accepted; its workflow sends it and polls the provider (refund id = the provider's idempotency key). Without `amount`, refunds everything left. |
| `201` + `Idempotent-Replayed: true` | same `Idempotency-Key` and request on this payment: the same refund, not a second one. Same key, different request: `422`. |
| `409` | the payment isn't `SUCCEEDED`, was [charged back](#chargebacks), or nothing is left to refund |
| `422` | more than what's left: `At most 7.50 EUR can still be refunded (paid 30.00, refunded or pending 22.50)` |
| `400` | amount not above 0, or more decimals than the currency has |
| `404` | unknown payment, or another merchant's |

What's left = paid − refunded − pending. A `FAILED` refund moved no money, so its amount can be refunded again.
The check and the insert happen with the payment row locked (`SELECT … FOR UPDATE`), so concurrent refunds can't
together refund more than was paid; the provider enforces the same limit on its side. The payment stays
`SUCCEEDED`: it was paid. Merchants refund their own payments, ops any; every refund is recorded in the [audit trail](#audit-trail) with who asked.

The refund workflow has no deadline, unlike payment polling: nobody is waiting at a checkout, and an unanswered
refund must not be guessed at. Sending retries through provider outages; a refusal (e.g. over the limit) is
`FAILED` with the provider's reason. `RefundTakingLong` alerts when one stays pending too long. Notifications
reuse the payment's channels, retries and dead letters; a dead letter records which refund it was about, and a
replay re-sends the refund's event (`<refundId>:SUCCEEDED`), not the payment's. `PendingRefundStarter` starts
workflows that couldn't be started when the refund was saved, like `PendingPaymentStarter` does for payments.

`ExpiredPaymentReconciler` starts the workflows every 30 s for expired payments that have none yet,
including ones that expired before this feature existed. That needs no change to the long-running
tracking workflow. Try it with an amount ending in `.98`: it expires after 3 min, settles at 4 min,
and the reconciliation flags it a few seconds later.

## Settlement report

Status checks ask about one payment at a time, and only for a while: tracking until the polling timeout,
reconciliation until its window closes. Some things never show up that way: a payment settled days later, a
refund the provider reversed, a chargeback weeks after the sale, an amount that settled differently. Providers
publish a daily **settlement report** of everything that moved money, and that is what finance reconciles against.

Each finished UTC day gets a `settlement-<date>` workflow. It fetches the provider's report for the day (and the
day before, see below) page by page, on the provider's rate-limited queue, stores the lines in `settlement_lines`,
and checks them against our records in both directions:

| Report line / our record | Discrepancy |
|---|---|
| a settled payment we don't have | `UNKNOWN_PAYMENT` |
| a settled payment we have as `FAILED`, `CANCELED`, or `EXPIRED` and confirmed unpaid | `PAID_NOT_SUCCEEDED` |
| a payment we have `SUCCEEDED` (finalized that day) that isn't on the report | `PAYMENT_MISSING_FROM_REPORT` |
| a settled refund we don't have / have as `FAILED` | `UNKNOWN_REFUND` / `REFUND_NOT_SUCCEEDED` |
| a refund we have `SUCCEEDED` that isn't on the report | `REFUND_MISSING_FROM_REPORT` |
| both agree it settled, for a different amount or currency | `AMOUNT_MISMATCH` |
| a chargeback: the cardholder's bank took the money back | `CHARGEBACK` (always: someone has to tell the merchant, maybe dispute it) |

Not a discrepancy: a line whose payment or refund we're still tracking (`PENDING`), and an `EXPIRED` payment whose
[reconciliation](#reconciliation) is still finding out or has already been decided; those count as pending or
matched. A payment the provider settled just before midnight and we saw just after is on the previous day's report,
which is why the run loads that one too. Late successes accepted by ops are left out of the reverse check: the
provider settled them on an earlier day.

```bash
curl -s -u ops:ops-change-me localhost:8080/api/admin/settlements                      # latest days, with counts
curl -s -u ops:ops-change-me -X POST localhost:8080/api/admin/settlements/$(date -u +%F)/run   # today so far, 202
curl -s -u ops:ops-change-me localhost:8080/api/admin/settlements/$(date -u +%F)       # run, totals, discrepancies by kind
curl -s -u ops:ops-change-me 'localhost:8080/api/admin/settlements/discrepancies?status=OPEN'
curl -s -u ops:ops-change-me -X POST localhost:8080/api/admin/settlements/discrepancies/<id>/resolve \
  -H 'Content-Type: application/json' -d '{"note":"disputed the chargeback, case 77"}'
```

- **Daily, by itself.** `SettlementSweeper` runs every `demo.settlement.sweep-interval` (10 min) on every instance
  and starts the run of each finished day (yesterday, and up to `catch-up-days` back, e.g. after downtime) that
  isn't reconciled yet; the workflow id lets one run per day at a time. `daily-run: false` leaves it to ops.
- **Re-runnable.** `POST …/{date}/run` runs a day again (today reconciles the report so far; a future day is `400`,
  one already running `409`). Lines are upserted and a discrepancy is kept once per (day, kind, line), so nothing
  doubles. One the re-run no longer finds (someone fixed the record) is `CLEARED`; one ops resolved stays resolved.
  A day counts as reconciled only once a run that started after the day ended has completed: a run of today
  checks the report so far, so tomorrow's sweep still runs the whole day.
- **Ops decide.** Each discrepancy shows what we recorded and what the provider says. Resolving needs a note and
  is recorded in the [audit trail](#audit-trail) (`SETTLEMENT_DISCREPANCY_RESOLVED`); merchants don't see these.
  Nothing is changed automatically: a discrepancy means one side is wrong, and only a person can tell which.
- **Never gives up.** Fetching retries until the provider answers (backing off to 5 min): the report may be late
  or the provider down. `SettlementNotReconciled` alerts when yesterday still isn't done 6 h into today, and
  `SettlementDiscrepancies` when one is waiting for a person.
- **The fake provider** serves `GET /fake-psp/settlements?date=` from its own tables. Try `.96` (charged back
  1 min after it settles) and `.95` (settles 0.50 short), then run today.

Matching is one transaction per day, with each line joined to its payment or refund in one query. That is fine
for thousands of lines a day; for millions, match page by page as the lines arrive.

## Chargebacks

A chargeback is the cardholder's bank taking a payment's money back (fraud, a dispute, goods never arrived),
often weeks after the sale. Status checks never see it: the payment was paid. The settlement report does, and the
merchant is the one who has to act: stop the order, take back access, or dispute it with evidence.

When a settlement run finds a chargeback of one of our payments, in the same transaction as the match, it:

- **Records it** in `chargebacks` (migration V14), once per provider reference: re-running the day changes nothing.
- **Audits it** as `CHARGEBACK_RECEIVED` by the provider (`actorType` `PROVIDER`), visible in the merchant's own
  [audit trail](#audit-trail).
- **Blocks refunds** of the payment: `409`, for merchants, support and the reconciliation's "Refund customer" alike.
  The customer already has the money back, so a refund would pay them twice. `refundable` shows `0`.

After the run, a `chargeback-<id>` workflow (its id can never be reused, so it is sent once) emails the customer
("Your payment was reversed by your bank") and sends the merchant a signed webhook, in parallel, with the usual
retries and [dead letters](#dead-letters). A dead letter names its chargeback, and a replay re-sends that event.

```json
{"eventId": "<chargebackId>:CHARGED_BACK", "type": "payment.charged_back", "paymentId": "…", "merchantId": "m_123",
 "amount": 44.96, "currency": "EUR", "status": "CHARGED_BACK", "occurredAt": "<when the bank took it back>",
 "chargebackId": "…"}
```

The payment stays `SUCCEEDED` (it was paid, then reversed) and shows it in `GET /api/payments/{id}` and the list:
`"chargeback": {"id", "reference", "amount", "currency", "chargedBackAt"}`. Ops still get the `CHARGEBACK`
discrepancy, to dispute it or note why not. Try it in the demo page's "Bank takes the money back" scenario.

## Webhook settings

Each merchant manages its own webhook URL and signing secrets with its API key, without asking us to change config:

```bash
K='Authorization: Bearer demo-key-m_123'
curl -s -H "$K" localhost:8080/api/webhook                                   # URL, where secrets come from, active secrets (ids only), endpoint health
curl -s -H "$K" -X PUT localhost:8080/api/webhook -H 'Content-Type: application/json' -d '{"url":"https://shop.example/webhooks"}'
curl -s -H "$K" -X POST localhost:8080/api/webhook/secrets                   # 201 {"id","secret":"whsec_…"}: shown once
curl -s -H "$K" -X DELETE localhost:8080/api/webhook/secrets/<old id>        # 204, once you verify with the new one
curl -s -H "$K" -X POST localhost:8080/api/webhook/test                      # {"delivered":true,…}
```

- **URL**: the default for the merchant's payments that don't send `merchantCallbackUrl`. Checked like a
  per-payment URL (`400` for a private address, a non-http(s) scheme, or `http` when HTTPS is required).
  `{"url": null}` goes back to the app default. Such payments now store no URL of their own (migration V15) and are
  sent to the merchant's URL **as it is at send time**, so a merchant that moves its endpoint also gets later refunds
  and chargebacks of older payments there. A payment created with its own URL keeps it.
- **Secrets**: `whsec_` + 32 random bytes, returned once (`Cache-Control: no-store`) and stored **encrypted**
  (AES-256-GCM, bound to the merchant, key from `demo.merchant.secret-encryption-key`), not hashed: we need the secret
  itself to sign. Every active secret signs (one `v1=` per secret), so rotation is: create the new one, switch your
  verification to it, retire the old one. At most 3 active (`409` for a fourth); the last one can't be retired
  (`409`), since that would quietly put the merchant back on the app-wide secret. A merchant without its own uses
  `demo.merchant.webhook-secrets.<id>` from config if set, otherwise `demo.merchant.webhook-secret`;
  `secretsSource` says which (`DATABASE`, `CONFIGURATION`, `DEFAULT`).
- **Test**: sends a signed `webhook.test` event (event id `test-…`) to the merchant's current URL once, now, without
  retries, and answers `200` with `delivered`, the URL, the HTTP status and the error if it failed. The error is a
  fixed category ("Your endpoint answered 503", "Could not connect to your endpoint", "did not answer in time",
  "TLS failed", …), never the exception's own text, which could name internal addresses or help map what the server
  can reach. Test events and redeliveries make our server POST to a URL the merchant chose, so together they get a
  small budget per merchant, taken before anything is sent: `demo.webhook-deliveries.on-demand-burst` (5) at once,
  then `on-demand-sends-per-minute` (6), then `429` with `Retry-After`.
- **Audited**, in the merchant's own trail too: `WEBHOOK_URL_CHANGED` (with the URL), `WEBHOOK_SECRET_CREATED` and
  `WEBHOOK_SECRET_RETIRED` (with the secret's id, never the secret).
- Merchant key only: none is `401`, ops are `403`.

### Rotating the encryption key

Merchants' secrets are encrypted under a ring of keys with ids, so the key can change without losing them. New
secrets use the current key, any configured key decrypts, and re-encryption moves the rest to the current key.
Stored as `v2:<keyId>:…`; secrets written before key ids (`v1:…`) belong to the key `default`, which is
`demo.merchant.secret-encryption-key`, and still decrypt.

1. Add the new key and make it current, keeping the old one, then restart:
   ```yaml
   demo.merchant:
     secret-encryption-key: <old>          # id "default" (or the old key under secret-encryption-keys)
     secret-encryption-keys:
       2027-01: <new, 32 bytes base64>
     secret-encryption-key-id: 2027-01
   ```
   New secrets are encrypted with `2027-01`; existing ones keep working under `default`.
2. `curl -u ops:… -X POST localhost:8080/api/admin/webhook-secrets/re-encrypt`: every secret, retired ones too, is
   re-encrypted under the current key, 100 per transaction with the rows locked, so a secret created or retired
   meanwhile isn't lost. Answers how many moved, which couldn't be read, and the key status. Safe to run again.
   Audited (`WEBHOOK_SECRETS_REENCRYPTED`).
3. `GET /api/admin/webhook-secrets/keys` lists each key with how many active and retired secrets it encrypts, and
   `removable`: configured keys nothing uses any more. Once the old key is there, remove it and restart.

Checked at startup: a current key id that isn't configured, a key that isn't 32 bytes of base64, or more than one key
without `secret-encryption-key-id`, and the app doesn't start. Secrets under a key that isn't configured are named in
the log with their merchants. Their webhooks fail (and are retried, then dead-lettered) rather than go out signed with
another secret. `webhook_secrets_unreadable` and `webhook_secret_decrypt_failures_total` feed the critical alert
`WebhookSecretsUnreadable`.

## Webhook delivery log

Every attempt to deliver a webhook is recorded (migration V16), so a merchant can answer "we never got it" itself,
and send the event again, instead of opening a ticket:

```bash
K='Authorization: Bearer demo-key-m_123'
curl -s -H "$K" 'localhost:8080/api/webhook/deliveries?failed=true&limit=20'       # newest first; also type=, paymentId=
curl -s -H "$K" "localhost:8080/api/webhook/deliveries?before=<next>"              # the next page
curl -s -H "$K" localhost:8080/api/webhook/deliveries/<eventId>                    # every attempt at one event, oldest first
curl -s -H "$K" -X POST localhost:8080/api/webhook/deliveries/<eventId>/redeliver  # {"delivered":true,"deadLetterResolved":…}
```

- **What's recorded**: event id and type, the payment (refund, chargeback) it's about, the URL, what sent it
  (`AUTOMATIC` with Temporal's attempt number, `REPLAY` for an ops dead-letter replay, `TEST`, `REDELIVERY`), whether
  it was delivered, the HTTP status or the error, and how long it took. Never the body or the signature. Written by
  the sender on every attempt, outside any transaction; if the write fails, the delivery isn't failed or retried for it.
- **Redelivery** rebuilds the event from what it's about (same event id, so a merchant that already has it
  de-duplicates), sends it once to the URL it would go to now, signed with the current secrets, and answers `200`
  with `delivered`, the status and the error. If the event was dead-lettered and this time it arrives, the dead letter
  is resolved (audited, with the merchant as actor), so ops don't replay it a second time; a replay already running
  can no longer reopen or overwrite it. Test events aren't redelivered (`409`: send a new test); another merchant's
  event is `404`. Shares the test webhooks' budget (5 at once, then 6 a minute per merchant), then `429` with
  `Retry-After`. Audited as `WEBHOOK_REDELIVERED`, in the merchant's own trail too.
- **Retention**: `demo.webhook-deliveries.retention` (30 days), shown and kept; older attempts are deleted in batches
  every `cleanup-interval` (1 h).
- **Ops** see the same log for any merchant: `GET /api/admin/webhook-deliveries/{merchantId}` (same filters) and
  `/api/admin/webhook-deliveries/{merchantId}/{eventId}`.

## Webhook endpoint health

A merchant whose endpoint stops working used to find out only from missing orders: every webhook retried for a day,
then became a dead letter that only ops saw. Now the app tracks each merchant's endpoint, warns the merchant, and
pauses it if it stays broken.

```bash
K='Authorization: Bearer demo-key-m_123'
curl -s -H "$K" -X PUT localhost:8080/api/webhook/contact -H 'Content-Type: application/json' \
     -d '{"email":"tech@shop.example"}'                         # where warnings go; {"email": null}: nobody
curl -s -H "$K" localhost:8080/api/webhook/health                # HEALTHY | FAILING (pausesAt) | PAUSED (heldWebhooks)
curl -s -u ops:ops-change-me 'localhost:8080/api/admin/webhook-health?state=PAUSED'
```

| Failing for | What happens |
|---|---|
| 1 h | Email: "Webhooks to your endpoint are failing", with the last error and when it would be paused |
| 24 h | Email: "… are still failing" |
| 72 h | Paused, with an email saying so. Automatic webhooks are held: recorded in the delivery log as `held`, not sent, retried or dead-lettered |

- **"Failing"** is measured from the first failure since the endpoint last accepted a webhook, and needs at least
  5 failed attempts, so one failure followed by silence doesn't count. Any success starts over. Times and counts are
  `demo.webhook-health.*`.
- **The endpoint** is the merchant's URL as it is now (its own, else the app default). Payments created with their
  own callback URL don't count towards it and are never held.
- **Resuming**: a test webhook (`POST /api/webhook/test`) or a redelivery that the endpoint accepts, a new callback
  URL, or ops (`POST /api/admin/webhook-health/{merchantId}/resume`). Ops can also pause one by hand (`…/pause`,
  e.g. the merchant asked). Pauses and resumes are audited, by `system` when the app did it, and the merchant sees
  them in its own trail.
- **Catch-up**: once resumed, the held webhooks are sent at the next check (every minute), oldest first, 50 per
  merchant per check, as they would be built now (trigger `CATCH_UP`). If one fails, catch-up stops until the endpoint
  accepts a webhook again. A held event whose content has changed since (an expired payment accepted later) is marked
  superseded: the newer event has its own delivery. Held webhooks are kept as long as the delivery log (30 days).
- **Several app instances** check at the same time safely: each merchant's row is locked while it is checked, so a
  warning is sent once. Catch-up may send an event twice if two instances catch up at the same moment; the merchant
  de-duplicates on the event id, as for any webhook.
- No contact address: no emails, but the status, the pause and the `WebhookEndpointsPaused` alert still happen.

## Merchant statements

Merchants reconcile their own books, so each can download what settled for it on a day, straight from the
provider's settlement report:

```bash
curl -s -H 'Authorization: Bearer demo-key-m_123' localhost:8080/api/statements/2026-12-15               # JSON
curl -s -H 'Authorization: Bearer demo-key-m_123' -H 'Accept: text/csv' localhost:8080/api/statements/2026-12-15
curl -s -u ops:ops-change-me localhost:8080/api/admin/statements/m_123/2026-12-15                          # ops: any merchant's
```

- **Lines**: each payment, refund and chargeback the provider settled for the merchant that UTC day, with our payment
  and refund ids, the provider's reference, and the `Idempotency-Key` the merchant sent with the payment (usually its
  order id). Amounts are what the provider settled, which is what reached the bank account; where that differs from
  our record, ops have a discrepancy.
- **Totals per currency**: payments, refunds and chargebacks (count and sum) and `net` = payments − refunds −
  chargebacks.
- **CSV** with `Accept: text/csv`, as a download: one row per line, refunds and chargebacks negative so a column sum
  is the net. A value that starts with `=`, `+`, `-` or `@` gets a leading `'`, so a spreadsheet shows the merchant's
  own text instead of running it as a formula.
- **Only finished days.** A day has a statement once it has been reconciled in full (a run that started after the
  day ended), so it doesn't change after the merchant has it. Before that: `409` with `Retry-After`, until midnight
  UTC plus the sweep interval for today, or the sweep interval for a past day not reconciled yet.
- **Only your own**: the merchant comes from the API key. Ops use `/api/admin/statements/{merchantId}/{date}`
  (`404` for an unknown merchant); a merchant key there is `401`, ops on `/api/statements` `403`.
- In the demo page: "Shop: download yesterday's statement".

## Tests

CI (`.github/workflows/ci.yml`) runs on every push to `main` and every pull request:
`./mvnw verify` (all tests below, with Testcontainers on the runner's Docker); the container image, scanned and
started ([Running in a container](#running-in-a-container)), which is also rebuilt and rescanned every Monday; and
`promtool check config` plus `promtool test rules ops/prometheus/alerts.test.yml`, which feeds made-up
metrics to each alert and checks that it fires when it should, with the expected text. To run those locally:

```bash
PROM=$(grep -oE 'prom/prometheus:[^ #]+' docker-compose.yml)   # the same image as compose, as CI does
docker run --rm -v "$PWD/ops/prometheus:/etc/prometheus:ro" -w /etc/prometheus --entrypoint /bin/sh \
  "$PROM" -c 'promtool check config prometheus.yml && promtool test rules alerts.test.yml'
```

```bash
./mvnw test      # needs Docker (Testcontainers)
```

- `PaymentFlowIntegrationTest`: the whole flow over real HTTP (API → workflow → fake provider →
  Postgres → merchant webhook) with Postgres in Testcontainers and Temporal's in-memory test server:
  success, decline, provider rejection, request validation.
- `PaymentTrackingWorkflowTest` runs the real workflow against Temporal's in-memory time-skipping
  test server (minutes of timers pass in milliseconds) with mocked activities: submission (success,
  transient errors, rejection, provider unreachable), success after several polls, decline, expiry,
  provider outage, a reference the provider doesn't know (stops after 3 in a row; real answers reset the count,
  outages don't), already-finalized, merchant outage, and bulk-mode signals (result pushed before
  any poll, duplicate signals, fallback poll when the feed stays silent).
- `PaymentTrackingReplayTest` replays histories recorded with earlier workflow code (`src/test/resources/histories`)
  against the current code, so a change that would break running workflows fails the build. Add a history whenever
  workflow logic changes.
- `PspSyncWorkflowTest`: the bulk sync reads every page, then moves the watermark (with overlap);
  a failed pass leaves the watermark in place so nothing is skipped; continue-as-new carries state.
- `AuditTrailIntegrationTest`: refunds, cancels and key changes are recorded with who and what (idempotent replays
  and refused actions aren't, keys never are); filters and cursor paging; ops-only; an event rolls back with its
  action and can't be written outside a transaction; the table refuses update, delete and truncate. A merchant
  reads its own trail at `/api/audit`: only its own events, support shown as `support` without notes, no key or
  dead-letter events, another merchant's payment empty, filters and paging; ops get `403`. The reconciliation and
  dead-letter tests check their events too.
- `MerchantKeysIntegrationTest`: rotating a key without downtime (both keys work, the old one keeps working through
  its grace period, a revoked key fails on the next request, the last working key can't be revoked without
  `force`), ops-only and validated, at most 5 keys; a merchant over its limit gets `429` with an honest
  `Retry-After` while other merchants and ops are unaffected. `MerchantRateLimiterTest`: the token bucket on a fake clock.
- `MerchantOwnKeysIntegrationTest`: a merchant creates a key, switches over, revokes the old one with the old key and
  is refused the last one (even with `force`); another merchant sees none of it (`404`), ops and no key are refused,
  6th key `409`, blank name `400`; both actions audited as the merchant.
- `SecurityIntegrationTest` (failed authentications): an address sending bad and missing keys gets `429` after its
  burst, while a key that worked from the same address, ops and other addresses carry on; the counters move.
  `AuthFailureLimiterTest`: the per-address bucket on a fake clock, memory bound, known keys.
  `ClientAddressesTest`: `X-Forwarded-For` is only believed from trusted proxies, read from the right, and junk in it
  can't buy a fresh address.
- `SecurityIntegrationTest` (wrong ops passwords): an address guessing gets `429` after 10, on the admin API, support
  calls and the metrics endpoint alike, while credentials that worked, other addresses and Prometheus carry on; made-up
  usernames are counted as `other`. `OpsLoginLimiterTest`: the bucket on a fake clock, remembered credentials expire,
  usernames are logged on one line.
- `ProductionReadinessTest`: the shipped `application.yml` names all 11 demo settings, a clean configuration starts,
  each rule on its own (including `change-me` placeholders), production mode (property or `prod` profile) refuses to
  start where the demo only warns, and published keys are revoked only when `demo.revoke-published-keys` asks, and
  before the check. `ProductionStartIntegrationTest`: production mode with every demo setting replaced, on a freshly
  migrated database: the seeded keys are revoked (each audited as `system`), the app starts, and the keys get `401`.
  `ProductionModeIntegrationTest`: in production mode the demo page and the fake provider and merchant answer `403`,
  ops included, while health and the payment API work.
- `BulkPollingIntegrationTest`: 12 payments in bulk mode settle through the changes feed over real
  HTTP with **zero** per-payment status calls, across multiple pages.
- `PendingPaymentStarterTest`: a payment saved without a workflow gets one started, exactly once.
- `PaymentActivitiesImplTest`: DB activities are idempotent and fail loudly for unknown payments.
- `ReconciliationWorkflowTest` (time-skipping): a late decline closes itself; a never-submitted payment is looked
  up for the whole window; a late success waits days for a person, then accept marks it and notifies; an
  unconfirmed one can't be accepted, only resolved; a reference the provider no longer knows is flagged as such;
  a refund decision waits for the refund to settle, then closes as `REFUNDED` (retried signals and a late accept
  ignored); a failed refund puts the case back to `NEEDS_ACTION` and a second refund can follow; an unconfirmed
  one can't be refunded from the case.
- `ReconciliationIntegrationTest`: `.98` expires, settles late, is flagged, accepted → `SUCCEEDED` and the merchant
  gets both events; `.99` is flagged, refused for accept with a reason, resolved with a note. Another `.98` is
  refunded from its case: `202` with the refund, a retry gets the same one, the case ends `REFUNDED` with the
  refund `SUCCEEDED`, the payment still `EXPIRED`, a `refund.succeeded` webhook, both audit events, and then `409`
  for another refund or accept; a merchant key can't do it, and `.99` can't be refunded from its case.
- `NotificationReplayWorkflowTest`: a replay that succeeds closes the dead letter; one that gives up
  again keeps it open with the new error; a refund's dead letter re-sends the refund's event, a chargeback's the
  chargeback's.
- `SettlementWorkflowTest` (time-skipping): fetches the day before and the day page by page, then matches and
  finishes under one run id; a provider outage is waited out; every run (re-runs too) has its own id.
- `SettlementIntegrationTest`: today's report over HTTP: a matched payment and refund, a short settlement (`.95`),
  a chargeback (`.96`), a success we recorded as failed, a failure we recorded as paid, a payment only the provider
  knows; exact counts and totals; resolve needs a note, is audited, and can't be done twice; a re-run clears the
  fixed record and keeps the resolved chargeback; ops only; no future days.
- `ChargebackWorkflowTest` (time-skipping): email and webhook sent, retried, then marked notified; a webhook that
  gives up is dead-lettered with its chargeback while the email still goes.
- `ChargebackIntegrationTest`: a `.96` payment and today's report over HTTP: the `payment.charged_back` webhook with
  its chargeback id, the payment and the list show the chargeback, refunds are `409` for the merchant and support,
  `refundable` is 0, the merchant's audit trail has it by `"provider"`; a re-run records and sends nothing new; a
  webhook that gives up is dead-lettered with its chargeback and replayed through the admin API.
- `ApiKeyExpiryIntegrationTest`: with `unused-after=30d`, a key unused for 100 days and one never used (created 100
  days ago) are revoked by `system` with an audit event each, a key used 10 days ago stays, and a merchant's last
  key stays however old; a second run does nothing.
- `ConfigRulesTest`: the shipped `application.yml` binds; each setting that can't work (one bad value at a time)
  stops startup with a message naming the setting, its value and the rule; the HTTP timeouts stay below the
  activity timeout.
- `StatementIntegrationTest`: two merchants' payments, a refund, a chargeback and a short settlement, reconciled as
  a finished day: each merchant gets only its own lines, totals and net as settled; CSV rows with signed amounts
  summing to the net and a formula-like key defused; ops read any merchant's; today and unreconciled days are `409`
  with `Retry-After`; who may call what. `StatementCsvTest`: CSV quoting.
- `SecretKeyRotationIntegrationTest`: running with an old and a new key, a secret written before key ids still signs;
  one under a key that isn't configured makes its webhooks fail (counted, the gauge shows it) rather than sign with
  another; re-encryption moves the old one to the new key, the same secret keeps signing, the unreadable one is
  reported and left alone, the old key becomes removable; a new secret is under the new key; running again changes
  nothing; audited; ops only. `SecretCipherTest`: also `v1` still decrypts, a ring decrypts with any key and encrypts
  with the current one, the key id is bound to the ciphertext, and which settings make a valid ring.
- `CheckedDnsResolverTest`: a name with any internal address is refused by the webhook client's resolver; a URL that
  passes the check but whose name now resolves to loopback reaches nothing, while the configured default does.
  `DeliveryErrorsTest`: merchants get a category, never addresses or class names. `WebhookSendLimiterTest`: a burst,
  then one every 10 s, per merchant.
- `WebhookDeliveryIntegrationTest`: with the fake merchant down, every automatic attempt is listed with its attempt
  number and status; a redelivery while down is recorded and leaves the dead letter open; once up, an ops replay is
  recorded as `REPLAY`, and a merchant redelivery arrives and resolves the dead letter; audit. Paging, filters,
  another merchant's events, test events, the shared test/redelivery budget (`429`), the ops view, who may call, retention and
  cleanup.
- `WatchdogIntegrationTest`: no email before a first heartbeat; only the monitoring account (or ops) may send one,
  and only a firing `Watchdog` alert counts; on a clock the test moves, quiet within 5 min, one email after it however
  many checks follow, then one recovery email once the heartbeat is back.
- `ExternalPingTest`: each heartbeat is forwarded to the outside URL once; a failing or unreachable service is counted and
  never throws; nothing is sent when no URL is set.
- `WebhookHealthIntegrationTest`: with the fake merchant down, two failed test webhooks make it FAILING; on a clock
  the test moves, nothing before 1 h, the first warning once, the second at 24 h, paused at 72 h with an email; a
  payment's webhook is then held (no retries, no dead letter); a successful test webhook resumes it and the next check
  sends the held webhook once (`CATCH_UP`); paused and resumed by `system` in the merchant's trail. Ops pause and
  resume (`409` twice, `404` unknown merchant), the list and who may call it, and a new URL ending a pause.
- `MerchantWebhookIntegrationTest`: a test event before and after; a new secret is shown once, stored encrypted and
  signs the next payment's webhook (verified by the fake merchant); rotation signs with both, retiring the old one
  works, the last one and a fourth one are `409`, another merchant's is `404`; URL checks, a test that can't be
  delivered, back to the default; audit without secrets; who may call. `SecretCipherTest`: round trip, bound to
  merchant and key, key size. `CallbackUrlPolicyTest`: a payment without its own URL goes to its merchant's.
- `RefundWorkflowTest`: send, record the reference, poll until settled, notify; a provider failure or refusal is
  `FAILED` with its reason; outages are retried; no deadline (it outlasts the payment timeout); a webhook that
  gives up is dead-lettered with its refund.
- `RefundIntegrationTest`: full and partial refunds over HTTP with email and webhook; never more than was paid,
  also with 8 concurrent requests (fails without the row lock); idempotent retries; a failed refund frees its
  amount; only succeeded payments; validation; another merchant gets 404, support may refund; the provider
  enforces the limit too.
- `DeadLetterAndMetricsIntegrationTest`: merchant down → dead letter → replay through the admin API →
  delivered exactly once; a refund's webhook dead-lettered with its refund and replayed as `refund.succeeded`;
  manual resolve; the Prometheus endpoint exposes the business, HTTP client and Temporal SDK metrics; and every
  metric the Grafana dashboard queries exists.

Every Spring test runs on real Postgres 17 (same image as docker-compose), so the Flyway migrations
and the Hibernate schema validation are exercised on every build.

## Design notes

| Concern | How it's handled |
|---|---|
| Nothing at the provider without a tracker | The workflow itself submits the payment, with the payment ID as idempotency key; a crash after the provider accepted it just retries and gets the same reference. |
| Temporal down when a payment is created | Row is saved first; the workflow start has a 3s deadline (instead of the client's default ~60s of retries). If it fails, `PendingPaymentStarter` re-starts workflows for PENDING rows without a provider reference. Nothing was sent to the provider yet, so no money can move untracked. |
| Start reported as failed but actually succeeded | Possible with any RPC timeout. Harmless: starting is idempotent by workflow ID, so the starter gets "already started". |
| One poller per payment | Workflow ID = `payment-<paymentId>`; Temporal rejects duplicates. |
| Restarts / deploys | Timers and progress are stored in Temporal, not in the JVM. |
| Provider rate limit | Provider calls run on their own task queue with `maxTaskQueueActivitiesPerSecond` (`TemporalWorkerConfig`), enforced by the server across all instances. |
| Transient provider errors | Activity retry policy (1s → 10s backoff, ~1 min per poll). If a poll still fails, the workflow logs it and tries again on the next scheduled poll instead of failing. |
| Applying status twice | `PaymentRepository.finalizeIfPending` only updates rows still `PENDING`; notifications are only sent by the call that made the change. A 0-row update for a payment that doesn't exist fails the workflow loudly instead of being treated as "already done". |
| Finalize committed, but the activity result was lost | E.g. the worker crashes right after the commit, so Temporal retries the activity and the retry updates 0 rows. `finalized_by` stores the workflow ID that made the change; when the retry finds its own ID there it still returns "changed", so the customer and merchant are notified. A payment finalized by someone else (or before this column existed) still returns "unchanged". |
| Provider rejects the payment | 4xx (except 408/429) on create is non-retryable → payment `FAILED` with the provider's reason. Provider unreachable until the deadline → `EXPIRED` (unknown outcome, flag for reconciliation). |
| Canceling a pending payment | `POST /api/payments/{id}/cancel` signals the workflow (`202`): it wakes from its timer and calls the provider's cancel instead of the next status check. The provider has the final word: `CANCELED`, or `409` with the status it already settled at, which the payment then gets (`SUCCEEDED` stays paid; that needs a refund). If the provider is down, the workflow keeps trying on its usual schedule and the payment stays `PENDING`. A cancel during submission is sent once the provider has the reference. Not before: until then nothing exists to cancel. Already final → `409` from the API. No `getVersion` needed: the new code only runs after a cancel signal, which no older history contains (the replay test checks it). The reason records who asked; customer and merchant are notified (`payment.canceled`). |
| Provider doesn't know our reference | A 404 on a status read is not retried. After `demo.polling.unknown-reference-limit` (3) such answers in a row, polling stops and the payment is `EXPIRED` with the reason, instead of polling a dead reference until the deadline; reconciliation then flags it (`UNKNOWN_REFERENCE`) for a person. A real answer resets the count, an outage doesn't. Not `FAILED`: we can't prove no money moved. Workflows that started before this change keep the old behaviour (`Workflow.getVersion`). |
| Client retries `POST /api/payments` (timeout, network blip) | Send an `Idempotency-Key` header (e.g. a UUID per checkout attempt). Same merchant + key + request → the original payment, `201` with `Idempotent-Replayed: true`; same key with a different request → `422`. A unique index on `(merchant_id, idempotency_key)` makes concurrent retries create exactly one payment. The request is compared by a SHA-256 of its normalised fields, so `25` and `25.00` match. Keys are kept with the payment, not expired. Without the header, every request creates a payment. |
| Caller-supplied callback URL (SSRF) | `merchantCallbackUrl` must be http(s) (`demo.merchant.require-https-callbacks=true` for https only), without credentials, and must not resolve to a loopback, private, link-local (cloud metadata), CGNAT or unique-local address. Checked on create (400) and again before every webhook attempt; an unsafe URL is dead-lettered without retrying. No redirects are followed. The webhook client (Apache HttpClient) resolves names with a resolver that applies the same address rules to the addresses it actually connects to, so DNS rebinding between the check and the request gets nowhere (`CheckedDnsResolverTest` proves a name that turns into loopback reaches nothing). The client also keeps no cookies, ignores proxy settings from the environment and never retries by itself. The configured default URL is exempt. An egress proxy with the same rules is still good defence in depth. |
| Amounts and currencies | `currency` must be an ISO 4217 code (any case, stored upper-case), and `amount` may have at most that currency's decimal places (JPY 0, EUR 2), so nothing is rounded. 3-decimal currencies (KWD, BHD, …) are rejected until `payments.amount` stores more than 2 decimals. Validation errors come back as a problem detail with an `errors` map naming each field. |
| Merchant endpoint down | Webhook activity retries with backoff for up to 1 day, independently of the email. The event id (`<paymentId>:<status>`) is stable so merchants can de-duplicate. Each attempt is signed afresh, so a retried webhook stays valid. |
| Webhook authenticity and replay | `X-Signature: t=<unix seconds>,v1=<HMAC-SHA256(secret, "<t>.<raw body>")>`. The timestamp is signed with the body, so merchants reject anything older than 5 minutes: a captured webhook can't be replayed later. Secrets are per merchant (`demo.merchant.webhook-secrets`, falling back to `webhook-secret`). During a rotation every listed secret signs (one `v1` each), so the merchant can switch secrets with no gap. `WebhookSignature.verify` is what a merchant runs; the fake merchant uses it and rejects bad or stale signatures with 400. |
| Notification still failing after its retry window | Recorded as a dead letter (alerted on), replayable as a durable workflow or resolvable by hand; never silently dropped, and it doesn't fail the payment. |
| Metric names | Prometheus' Java client strips a trailing `_created` (reserved by OpenMetrics), so a counter named `payments.created` would be published as `payments_total`; hence `payments.accepted` and `dead.letters.recorded`. |
| Payments pending for days | `Workflow.continueAsNew` every N polls keeps event history small; deadline and backoff carry over. |
| Listing payments | `GET /api/payments?status=&limit=&cursor=`: newest first, 1–100 per page (default 20). Keyset paging on `(created_at, id)`: pass `nextCursor` back as `cursor`; it's null on the last page. Unlike page numbers, it doesn't skip or repeat rows while new payments arrive, and every page is one index range scan on `payments_merchant_created_idx`. A merchant lists its own payments; ops must name one (`?merchantId=`). `tracking` is null in lists, so listing never costs a Temporal call per row. |
| Reading a payment | `GET /api/payments/{id}` queries the workflow for live progress only while it runs (pending, or final but still notifying). Once it has completed, `tracking` is null and the answer comes from Postgres alone: querying a closed workflow makes a worker replay its whole history, and hangs until timeout if no worker is up. |
| Changing config | Polling settings are passed in as workflow input, so redeploying with new values doesn't break replay of running workflows. |
| Bulk feed: missed changes | Each pass re-reads from `watermark − overlap` (30 s) to catch changes the provider commits late or stamps with a skewed clock. The watermark only moves after every page of a pass was read; a failed pass is simply repeated. |
| Bulk feed: duplicates | Overlap and retries re-deliver changes. Harmless: a payment workflow acts on the first final update, and signalling a completed workflow is ignored. |
| Bulk feed: many changes at once | Cursor paging on `(updatedAt, reference)` stays stable even when hundreds of changes share a timestamp, which a plain "since" timestamp can't. |
| Bulk feed: one sync worker | Fixed workflow ID `psp-sync`: every app instance tries to start it, exactly one runs, and it survives instance restarts. |
| Bulk feed down | Payments fall back to their own (slow) polling, so a broken feed delays results instead of losing them. |

### Settings checked at startup

A setting that can't work stops the app at startup, rather than failing quietly later. The message names the
setting, its value and the rule, e.g. `demo.notifications.max-interval (1s) must not be below the first retry's
wait (2s): Temporal refuses a retry policy whose cap is below its first interval, so no email or webhook would go out`.

| Settings | Rule |
|---|---|
| `demo.notifications.max-interval`, `retry-window` | at least the first retry's wait (2 s); without it Temporal refuses every notification |
| `demo.polling.*`, `demo.polling.bulk.fallback.*`, `demo.reconciliation.*` | intervals above 0; `max-interval` not below `initial-interval`; `backoff-coefficient` at least 1 |
| `demo.polling.timeout` | longer than `initial-interval`, or every payment expires before its first check |
| `demo.reconciliation.window` | longer than `initial-interval`, or every case goes to a person without asking the provider |
| `demo.polling.polls-before-continue-as-new`, `unknown-reference-limit`, `bulk.passes-before-continue-as-new` | at least 1 |
| `demo.polling.bulk.page-size`, `demo.settlement.page-size` | 1 to 1000; `demo.settlement.catch-up-days` 1 to 366 |
| `demo.merchant.secret-encryption-key(s)`, `secret-encryption-key-id` | each key 32 bytes of base64, ids 1-32 of `A-Z a-z 0-9 - _`; the current id is one of them; more than one key needs the id ([rotation](#rotating-the-encryption-key)) |
| `demo.webhook-deliveries.*` | retention and cleanup interval above 0; `on-demand-sends-per-minute` 1 to 600, `on-demand-burst` 1 to 100 |
| `demo.watchdog.*` | `check-interval` above 0, `silent-after` longer than it; `email` an email address; `external-ping-url` empty, https, or http on localhost |
| `demo.api-key-expiry.*` | `check-interval` above 0; `unused-after` 0 (off, the default) or at least 1 day |
| `demo.webhook-health.*` | `warn-after` and `check-interval` above 0, then `second-warning-after` longer than `warn-after`, `pause-after` longer than that; `min-failures` and `catch-up-batch` 1 to 1000 |
| HTTP connect + read timeout (3 s + 10 s, in `CallTimeouts`) | below the activity timeout (15 s), so the client gives up first and the activity retries cleanly |

The rules live in the settings' own records (`config/*Properties`), so they hold wherever the settings are bound;
`ConfigRulesTest` checks each one against the real `application.yml`.

### Production mode

Start the app with `demo.production=true` (or the Spring profile `prod`) and it refuses to start while anything from
the demo is left, listing every such setting at once. Without it the same list is a warning in the startup log, so the
demo and the tests run as before. `ProductionReadiness` checks, after the database is migrated and before the web
server opens:

| Refused | Because |
|---|---|
| `{noop}` or demo ops / metrics passwords | not a `{bcrypt}` (or `{argon2}`, `{scrypt}`, `{pbkdf2}`) hash |
| `webhook-secret` `change-me`, or any signing secret under 32 characters | guessable; the demo's are in the repository |
| the demo `secret-encryption-key`, as the current key or one still in the ring, or a `change-me` placeholder | in the repository, so merchants' stored secrets would be readable |
| `require-https-callbacks: false`; a default callback URL that is not https or is the fake merchant | webhooks would go out unencrypted, or nowhere real |
| `demo.psp.base-url` at the built-in fake provider | |
| `demo.email.mode` other than `smtp` | customers' emails would only be logged |
| the default database password (`payments`), or a `change-me` placeholder | |
| the merchant rate limit or the failed-authentication limit turned off | |
| `trusted-proxies` of `0.0.0.0/0`, `::/0` or `*` | any client could pick its own address with `X-Forwarded-For` |
| the published API keys (`demo-key-…`, `test-key-…`) still active in the database | anyone who read the repository could call the API as those merchants; revoke them with the admin API, or start once with `demo.revoke-published-keys=true` |

`demo.revoke-published-keys=true` revokes those keys at startup, before the check, with an audit event for each
(actor `system`). The migrations seed them, so a fresh production database has them too, and this is how it gets
past the check ([in a container](#running-in-a-container)).

In production mode `/demo.html`, `/fake-psp/**` and `/fake-merchant/**` also answer `403` to everyone, ops included.

### Before production

- Start with `demo.production=true` ([production mode](#production-mode)): the app then refuses to start on any demo setting.
- Push the image to your registry from CI, tagged with the commit and signed (e.g. cosign), and deploy it by digest.
  Also rescan what is actually deployed, not only `main` (the weekly scan).
- Run Temporal as a proper cluster (or Temporal Cloud) instead of the dev server.
- Use realistic polling values, e.g. initial 10s, max 10m, timeout 24h–72h depending on the payment method.
- Size the reconciliation window to how late your provider can settle (often days).
- Point the settlement run at your provider's real report (often a file in a bucket or over SFTP, sometimes days
  late), in the provider's own time zone and cut-off; include fees and payouts, and give finance an export.
- Route the Prometheus alerts somewhere (Alertmanager → Slack/PagerDuty), and link each alert to its dashboard panel.
- Grafana: `docker-compose.prod.yml` already turns off anonymous viewing and sign-up and takes the admin password from `GRAFANA_ADMIN_PASSWORD` in `prod.env` (compose refuses to start without it; CI checks both). Sign in through your identity provider instead of a shared admin login.
- Set the `ProviderSlow` threshold and the histogram buckets from your provider's real latency; the client timeouts (3 s connect, 10 s read, in `CallTimeouts`) must stay below the 15 s activity timeout, which is checked when the app starts.
- Set `demo.merchant.secret-encryption-key(s)` from a secret manager (or encrypt webhook secrets with a KMS), and rotate it on a schedule and whenever someone with access leaves ([how](#rotating-the-encryption-key)).
- Replace the demo passwords (`DEMO_SECURITY_OPS_PASSWORD`, `DEMO_SECURITY_METRICS_PASSWORD`, as `{bcrypt}` hashes) and give Prometheus its password via `password_file`. For more than a couple of operators, use your identity provider (OAuth2 / OIDC) with MFA, and per-person accounts so the audit trail names a person, not `ops`.
- Run the app as the restricted database user from `ops/db/app-role.sql` (see "Running the app as a restricted database user"; the table's owner could drop the audit triggers), ship events to long-term storage, and decide how long to keep them.
- Merchants can already rotate their own API keys through `/api/keys`; a dashboard on top of it is up to your portal. Keys that haven't been used for months can be revoked automatically: set `demo.api-key-expiry.unused-after` (e.g. `90d`, off by default). A key never used counts from its creation, each revocation is audited as `system`, and a merchant's last working key is never revoked this way (it is logged instead); `merchant_api_keys_expired_total` counts them.
- The rate limit is per app instance: with N instances a merchant gets up to N times its limit. Share it through Redis or enforce it at the API gateway. The same goes for the per-address limit on failed authentications; also limit at the gateway or WAF, which sees addresses before they reach any app instance, and set `trusted-proxies` to your load balancer's addresses. The limit on wrong ops passwords is per instance too.
- Changing workflow code while workflows are running needs [versioning](https://docs.temporal.io/develop/java/versioning) (`Workflow.getVersion`) so in-flight histories still replay. The unknown-reference change does this, and `PaymentTrackingReplayTest` checks it; earlier changes assumed a clean start. Refunding from a reconciliation needed no version: it only adds a signal and code after the wait, so a waiting case's history replays unchanged.
- Raise `unknown-reference-limit` if your provider's reads can lag right after a create (a fresh reference may 404 briefly).
- For very large change volumes, signal in batches or with `SignalWithStart`, and size `page-size` / `sync-interval` against the provider's rate limit.
- Load the per-merchant webhook secrets from a secret manager, not `application.yml`, and give each merchant a way to fetch and rotate its own.
