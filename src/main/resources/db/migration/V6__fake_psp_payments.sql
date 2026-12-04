-- State of the in-app FAKE payment provider (FakePspController), kept in Postgres so that, like a real
-- provider, it still knows its payments after the app restarts. Not part of the payment app's own model:
-- with a real provider this table is simply unused.
create table fake_psp_payments (
    reference        varchar(64)   primary key,
    idempotency_key  varchar(255)  not null unique,  -- creates are idempotent, like a real provider's
    client_reference varchar(64)   not null,         -- our payment id
    amount           numeric(19,2) not null,
    currency         char(3)       not null,
    created_at       timestamptz   not null,
    settles_at       timestamptz   not null,
    final_status     varchar(24),                    -- null: never settles
    lost             boolean       not null default false
);

create index fake_psp_payments_client_reference_idx on fake_psp_payments (client_reference);
