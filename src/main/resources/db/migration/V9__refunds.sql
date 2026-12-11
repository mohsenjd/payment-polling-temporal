-- Refunds of succeeded payments (POST /api/payments/{id}/refunds), each tracked by its own RefundWorkflow.
create table refunds (
    id              uuid primary key,
    payment_id      uuid           not null references payments (id),
    merchant_id     varchar(64)    not null,
    amount          numeric(19, 2) not null check (amount > 0),
    currency        varchar(3)     not null,
    status          varchar(16)    not null check (status in ('PENDING', 'SUCCEEDED', 'FAILED')),
    psp_reference   varchar(128)   unique,
    failure_reason  varchar(1000),
    reason          varchar(500),            -- the merchant's own note, e.g. "returned item"
    requested_by    varchar(200)   not null, -- "merchant m_123" or "ops user ops"
    idempotency_key varchar(255),
    request_hash    varchar(64),
    created_at      timestamptz    not null,
    finalized_at    timestamptz,
    finalized_by    varchar(255),
    version         bigint         not null default 0,
    constraint refunds_final_has_timestamp check ((status = 'PENDING') = (finalized_at is null)),
    constraint refunds_key_has_hash check ((idempotency_key is null) = (request_hash is null))
);

create index refunds_payment_created_idx on refunds (payment_id, created_at);
-- Idempotency-Key is scoped to the payment being refunded
create unique index refunds_payment_idempotency_key_idx on refunds (payment_id, idempotency_key)
    where idempotency_key is not null;
-- metrics (pending count, oldest pending) and PendingRefundStarter
create index refunds_pending_created_idx on refunds (created_at) where status = 'PENDING';

-- A dead-lettered refund notification says which refund it was about (null: the payment's own notification).
alter table dead_letters add column refund_id uuid references refunds (id);
drop index dead_letters_one_open_idx;
create unique index dead_letters_one_open_idx
    on dead_letters (payment_id, channel, coalesce(refund_id, '00000000-0000-0000-0000-000000000000'::uuid))
    where status = 'OPEN';

-- The in-app FAKE provider's refunds (see V6): not part of the payment app's own model.
create table fake_psp_refunds (
    reference         varchar(64)   primary key,
    idempotency_key   varchar(255)  not null unique,
    payment_reference varchar(64)   not null references fake_psp_payments (reference),
    amount            numeric(19,2) not null,
    currency          char(3)       not null,
    created_at        timestamptz   not null,
    settles_at        timestamptz   not null,
    final_status      varchar(24)   not null,
    decline_reason    varchar(100)
);

create index fake_psp_refunds_payment_idx on fake_psp_refunds (payment_reference);
