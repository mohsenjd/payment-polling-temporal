# payment-polling-temporal

Demo of tracking payments at a **payment provider that has no webhooks**, using one
[Temporal](https://temporal.io) workflow per payment in a Spring Boot app.

For each payment the workflow:

1. **Polls** the provider with exponential backoff (2s → 3s → 4.5s … capped at 15s in the demo).
2. **Records** the final status with an idempotent compare-and-set (`UPDATE … WHERE status = 'PENDING'`).
3. **Emails the customer** and **sends a signed webhook to the merchant**, in parallel, with independent retries.
4. **Expires** the payment if the provider has not settled it before the deadline (3 minutes in the demo).

```
  POST /api/payments
        │  create at PSP, save PENDING, start workflow "payment-<id>"
        ▼
 ┌─────────────────────── PaymentTrackingWorkflow ───────────────────────┐
 │  loop:                                                                │
 │    fetchStatus ──────────────► [psp-polling queue, rate-limited]      │
 │    final?  ── yes ──► finalizePayment (CAS) ──► changed?              │
 │      │                                    ├─► sendCustomerEmail  ─┐   │
 │      no                                   └─► notifyMerchant     ─┴─► [notifications queue]
 │    past deadline? ── yes ──► EXPIRED, notify                          │
 │    durable timer (wakes early on checkNow signal), backoff            │
 └───────────────────────────────────────────────────────────────────────┘
```

Everything runs in one app so the demo is self-contained: a **fake provider** (`/fake-psp`) and a
**fake merchant** (`/fake-merchant/webhook`) live alongside the real code and are called over HTTP.

## Run it

Requires Java 21+ and the [Temporal CLI](https://docs.temporal.io/cli) (`brew install temporal`).

```bash
temporal server start-dev          # terminal 1 — Temporal on :7233, UI on http://localhost:8233
./mvnw spring-boot:run             # terminal 2 — app on :8080
```

(Or `docker compose up -d` instead of the CLI; see `docker-compose.yml`.)

Create payments. The fake provider decides the outcome from the cents:

| Amount ends in | Outcome |
|---|---|
| `.13` | DECLINED → payment `FAILED` |
| `.99` | never settles → payment `EXPIRED` after 3 min |
| anything else | 85% SUCCEEDED, 15% DECLINED, after 5–45 s |

```bash
curl -s -X POST localhost:8080/api/payments -H 'Content-Type: application/json' \
  -d '{"merchantId":"m_123","amount":25.00,"currency":"EUR","customerEmail":"buyer@example.com"}'

curl -s localhost:8080/api/payments/<id>                 # status + live polling progress (workflow query)
curl -s -X POST localhost:8080/api/payments/<id>/check-now   # signal: poll right now
curl -s localhost:8080/fake-merchant/webhook             # webhooks the merchant accepted
```

Then open the Temporal UI at http://localhost:8233 and click a `payment-…` workflow to see every
poll, retry, timer and notification in its history.

Things to try:

- **Kill the app while payments are pending, start it again.** Polling resumes where it left off; no payment is lost or polled twice.
- Watch the logs for `simulating 503` (provider) and `simulating 500` (merchant) and the retries that follow.
- Set `demo.email.mode=smtp` with Mailpit running to see the emails at http://localhost:8025.

## Tests

```bash
./mvnw test
```

`PaymentTrackingWorkflowTest` runs the real workflow against Temporal's in-memory time-skipping
test server (minutes of timers pass in milliseconds) with mocked activities: success after
several polls, decline, expiry, provider outage, already-finalized, and merchant outage.

## Design notes

| Concern | How it's handled |
|---|---|
| One poller per payment | Workflow ID = `payment-<paymentId>`; Temporal rejects duplicates. |
| Restarts / deploys | Timers and progress are stored in Temporal, not in the JVM. |
| Provider rate limit | Provider calls run on their own task queue with `maxTaskQueueActivitiesPerSecond` (`TemporalWorkerConfig`), enforced by the server across all instances. |
| Transient provider errors | Activity retry policy (1s → 10s backoff, ~1 min per poll). If a poll still fails, the workflow logs it and tries again on the next scheduled poll instead of failing. |
| Applying status twice | `PaymentRepository.finalizeIfPending` only updates rows still `PENDING`; notifications are only sent by the call that made the change. |
| Merchant endpoint down | Webhook activity retries with backoff for up to 1 day, independently of the email. The event id (`<paymentId>:<status>`) is stable so merchants can de-duplicate; payload is HMAC-SHA256 signed (`X-Signature`). |
| Payments pending for days | `Workflow.continueAsNew` every N polls keeps event history small; deadline and backoff carry over. |
| Changing config | Polling settings are passed in as workflow input, so redeploying with new values doesn't break replay of running workflows. |

### Before production

- Replace H2 with Postgres and `ddl-auto` with Flyway/Liquibase.
- Use realistic polling values, e.g. initial 10s, max 10m, timeout 24h–72h depending on the payment method.
- Create the payment at the provider *inside* a workflow (or with an outbox) so a crash between "created at PSP" and "workflow started" can't orphan it. In this demo the controller does it synchronously.
- On expiry, try to cancel the payment at the provider and keep a reconciliation job against settlement reports.
- Turn "Giving up on … notification" into an alert or dead-letter table.
- If the provider offers a bulk "changed since T" endpoint, poll that once for everyone and signal the matching workflows, which cuts API calls dramatically.
- Store the merchant webhook secret per merchant, in a secret manager.
