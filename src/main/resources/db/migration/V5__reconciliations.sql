-- What the provider says really happened to an EXPIRED payment, found by its reconciliation workflow.
create table reconciliations (
    payment_id      uuid primary key references payments (id),
    status          varchar(24)   not null check (status in
                        ('CHECKING', 'CONFIRMED_UNPAID', 'NOT_AT_PROVIDER', 'NEEDS_ACTION', 'ACCEPTED', 'RESOLVED')),
    provider_status varchar(24),            -- last status seen at the provider, NOT_FOUND, or UNKNOWN
    psp_reference   varchar(128),           -- may be found by lookup when the payment expired before we got one
    detail          varchar(1000),
    resolution_note varchar(1000),
    created_at      timestamptz   not null,
    updated_at      timestamptz   not null,
    closed_at       timestamptz,
    version         bigint        not null default 0,
    -- open (being checked, or waiting for a person) exactly when not closed
    constraint reconciliations_open_has_no_close check ((status in ('CHECKING', 'NEEDS_ACTION')) = (closed_at is null))
);

create index reconciliations_needs_action_idx on reconciliations (created_at) where status = 'NEEDS_ACTION';

-- ExpiredPaymentReconciler: expired payments, to find those without a reconciliation yet
create index payments_expired_idx on payments (finalized_at) where status = 'EXPIRED';
