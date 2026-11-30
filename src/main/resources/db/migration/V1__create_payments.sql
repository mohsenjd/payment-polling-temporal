create table payments (
    id                    uuid primary key,
    merchant_id           varchar(64)   not null,
    amount                numeric(19, 2) not null check (amount > 0),
    currency              varchar(3)    not null,
    customer_email        varchar(320)  not null,
    merchant_callback_url varchar(2048) not null,
    psp_reference         varchar(128)  unique,
    status                varchar(16)   not null check (status in ('PENDING', 'SUCCEEDED', 'FAILED', 'EXPIRED')),
    failure_reason        varchar(1000),
    created_at            timestamptz   not null,
    finalized_at          timestamptz,
    version               bigint        not null default 0,
    -- a payment is final exactly when it has a finalized_at
    constraint payments_final_has_timestamp check ((status = 'PENDING') = (finalized_at is null))
);

-- PendingPaymentStarter: PENDING payments never submitted to the provider (small, usually empty)
create index payments_unsubmitted_idx on payments (created_at)
    where status = 'PENDING' and psp_reference is null;

-- merchant-facing lookups / dashboards
create index payments_merchant_created_idx on payments (merchant_id, created_at desc);
