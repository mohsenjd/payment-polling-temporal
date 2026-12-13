-- Chargebacks: the cardholder's bank took a payment's money back. Found on the provider's settlement report, recorded
-- once per provider reference (a re-run of the day finds it again and changes nothing), then sent to the merchant.
create table chargebacks (
    id                 uuid          primary key,
    payment_id         uuid          not null references payments (id),
    merchant_id        varchar(64)   not null,
    psp_reference      varchar(64)   not null unique,
    amount             numeric(19,2) not null,
    currency           char(3)       not null,
    charged_back_at    timestamptz   not null,     -- when the provider took the money back
    recorded_at        timestamptz   not null default now(),
    notify_started_at  timestamptz,                -- its notification workflow was started
    notified_at        timestamptz,                -- email and webhook delivered, or dead-lettered
    constraint chargebacks_notified_after_start check (notified_at is null or notify_started_at is not null)
);
create index chargebacks_payment_idx on chargebacks (payment_id);
create index chargebacks_to_notify_idx on chargebacks (recorded_at) where notify_started_at is null;

-- A dead letter may now be about a chargeback, like one about a refund.
alter table dead_letters add column chargeback_id uuid references chargebacks (id);
drop index dead_letters_one_open_idx;
create unique index dead_letters_one_open_idx
    on dead_letters (payment_id, channel, coalesce(refund_id, '00000000-0000-0000-0000-000000000000'::uuid),
                     coalesce(chargeback_id, '00000000-0000-0000-0000-000000000000'::uuid))
    where status = 'OPEN';

-- The provider is now an actor in the audit trail: it is the one who charged the payment back.
alter table audit_events drop constraint audit_events_actor_type_check;
alter table audit_events add constraint audit_events_actor_type_check check (actor_type in ('OPS', 'MERCHANT', 'PROVIDER'));
