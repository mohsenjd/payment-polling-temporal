-- Endpoint health: a merchant whose webhook endpoint keeps failing is warned by email, and paused if it stays broken.

-- Where we write about the merchant's webhooks (warnings, pauses). Null: nobody to tell; the status still shows.
alter table merchants add column webhook_contact_email varchar(320);

-- One row per merchant whose endpoint has been called. "The endpoint" is the merchant's URL as it is now (its own,
-- else the app default); payments that carry their own callback URL don't count towards it and are never paused.
create table webhook_endpoint_health (
    merchant_id     varchar(64)  primary key references merchants (id),
    failing_since   timestamptz,               -- first failure since the last success; null: healthy
    failures        int          not null default 0,   -- failed attempts since then
    last_failure_at timestamptz,
    last_error      varchar(500),              -- a category (DeliveryErrors), never raw exception text
    last_success_at timestamptz,
    warnings_sent   int          not null default 0,   -- 0, 1 (first warning) or 2 (second) since failing_since
    paused_at       timestamptz,               -- non-null: automatic webhooks are held, not sent
    paused_by       varchar(100),
    updated_at      timestamptz  not null default now()
);
create index webhook_endpoint_health_failing_idx on webhook_endpoint_health (failing_since) where failing_since is not null;

-- An automatic webhook not sent because the endpoint was paused. Sent once the endpoint is resumed ("catch-up").
alter table webhook_deliveries add column held boolean not null default false;
create index webhook_deliveries_held_idx on webhook_deliveries (merchant_id, id) where held;

-- Pausing on its own is done by the app itself: a new kind of actor in the audit trail.
alter table audit_events drop constraint audit_events_actor_type_check;
alter table audit_events add constraint audit_events_actor_type_check check (actor_type in ('OPS', 'MERCHANT', 'PROVIDER', 'SYSTEM'));
