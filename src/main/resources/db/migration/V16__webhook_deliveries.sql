-- Every attempt to deliver a webhook to a merchant, so the merchant (and support) can see what happened to an event
-- without asking: automatic attempts and their retries, dead-letter replays, test events and merchant redeliveries.
-- No body or signature: the event can be rebuilt from the payment, refund or chargeback it is about.
create table webhook_deliveries (
    id            bigserial     primary key,
    merchant_id   varchar(64)   not null references merchants (id),
    event_id      varchar(128)  not null,
    event_type    varchar(64)   not null,
    payment_id    uuid,
    refund_id     uuid,
    chargeback_id uuid,
    url           varchar(2048) not null,
    trigger       varchar(16)   not null,   -- AUTOMATIC | REPLAY | TEST | REDELIVERY
    attempt       int,                      -- Temporal's attempt number for AUTOMATIC and REPLAY
    delivered     boolean       not null,
    http_status   int,
    error         varchar(500),
    duration_ms   int           not null,
    attempted_at  timestamptz   not null default now()
);
create index webhook_deliveries_merchant_idx on webhook_deliveries (merchant_id, id desc);
create index webhook_deliveries_event_idx on webhook_deliveries (merchant_id, event_id);
create index webhook_deliveries_attempted_idx on webhook_deliveries (attempted_at);
