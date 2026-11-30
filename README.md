# payment-polling-temporal

Demo of tracking payments at a **payment provider that has no webhooks**, using one
[Temporal](https://temporal.io) workflow per payment in a Spring Boot app.

For each payment the workflow:

1. **Submits** it to the provider (idempotency key = payment ID), so nothing can exist at the provider without a tracker.
2. **Polls** the provider with exponential backoff (2s → 3s → 4.5s … capped at 15s in the demo).
3. **Records** the final status with an idempotent compare-and-set (`UPDATE … WHERE status = 'PENDING'`).
4. **Emails the customer** and **sends a signed webhook to the merchant**, in parallel, with independent retries.
5. **Expires** the payment if the provider has not settled it before the deadline (3 minutes in the demo).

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

(Or `docker compose up -d` instead of the CLI; see `docker-compose.yml`. Add
`--db-filename temporal.db` to `start-dev` to keep workflows across Temporal restarts.)

The app needs Temporal reachable at **startup** (the Temporal starter fails fast, so in Kubernetes
the pod restarts until it is). After startup, a Temporal outage does not block the API; see below.

Create payments. The fake provider decides the outcome from the cents:

| Amount ends in | Outcome |
|---|---|
| `.13` | DECLINED → payment `FAILED` |
| `.99` | never settles → payment `EXPIRED` after 3 min |
| over `10000` | rejected at creation (422) → payment `FAILED`, no polling |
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
- **Stop Temporal (with `--db-filename`), create a payment, start Temporal again.** The API still answers `201` in ~3s with a PENDING payment that has no provider reference; within ~30s `PendingPaymentStarter` logs `Recovered payment …` and the payment is submitted and tracked normally.
- Watch the logs for `simulating 503` (provider) and `simulating 500` (merchant) and the retries that follow.
- Set `demo.email.mode=smtp` with Mailpit running to see the emails at http://localhost:8025.

## Tests

```bash
./mvnw test
```

- `PaymentTrackingWorkflowTest` runs the real workflow against Temporal's in-memory time-skipping
  test server (minutes of timers pass in milliseconds) with mocked activities: submission (success,
  transient errors, rejection, provider unreachable), success after several polls, decline, expiry,
  provider outage, already-finalized, and merchant outage.
- `PendingPaymentStarterTest`: a payment saved without a workflow gets one started, exactly once.
- `PaymentActivitiesImplTest`: DB activities are idempotent and fail loudly for unknown payments.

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
| Provider rejects the payment | 4xx (except 408/429) on create is non-retryable → payment `FAILED` with the provider's reason. Provider unreachable until the deadline → `EXPIRED` (unknown outcome, flag for reconciliation). |
| Merchant endpoint down | Webhook activity retries with backoff for up to 1 day, independently of the email. The event id (`<paymentId>:<status>`) is stable so merchants can de-duplicate; payload is HMAC-SHA256 signed (`X-Signature`). |
| Payments pending for days | `Workflow.continueAsNew` every N polls keeps event history small; deadline and backoff carry over. |
| Changing config | Polling settings are passed in as workflow input, so redeploying with new values doesn't break replay of running workflows. |

### Before production

- Replace H2 with Postgres and `ddl-auto` with Flyway/Liquibase.
- Use realistic polling values, e.g. initial 10s, max 10m, timeout 24h–72h depending on the payment method.
- On expiry, try to cancel the payment at the provider and keep a reconciliation job against settlement reports.
- Turn "Giving up on … notification" into an alert or dead-letter table.
- If the provider offers a bulk "changed since T" endpoint, poll that once for everyone and signal the matching workflows, which cuts API calls dramatically.
- Store the merchant webhook secret per merchant, in a secret manager.
