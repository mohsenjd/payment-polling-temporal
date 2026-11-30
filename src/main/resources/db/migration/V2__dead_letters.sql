-- Notifications that exhausted their retries, kept for replay or manual resolution.
create table dead_letters (
    id              uuid primary key,
    payment_id      uuid          not null references payments (id),
    channel         varchar(32)   not null check (channel in ('CUSTOMER_EMAIL', 'MERCHANT_WEBHOOK')),
    status          varchar(16)   not null check (status in ('OPEN', 'REPLAYED', 'RESOLVED')),
    last_error      varchar(2000),
    replay_attempts integer       not null default 0,
    created_at      timestamptz   not null,
    updated_at      timestamptz   not null,
    closed_at       timestamptz,
    resolution_note varchar(1000),
    version         bigint        not null default 0,
    constraint dead_letters_closed_has_timestamp check ((status = 'OPEN') = (closed_at is null))
);

-- at most one open dead letter per payment and channel (makes recording idempotent)
create unique index dead_letters_one_open_idx on dead_letters (payment_id, channel) where status = 'OPEN';
create index dead_letters_open_created_idx on dead_letters (created_at) where status = 'OPEN';

-- metrics: pending count and oldest pending payment
create index payments_pending_created_idx on payments (created_at) where status = 'PENDING';
