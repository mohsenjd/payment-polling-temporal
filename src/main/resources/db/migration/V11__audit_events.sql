-- Who did what: every cancel, refund, reconciliation decision, dead-letter replay or resolve, and API key change.
-- Written in the same transaction as the action, so an event exists if and only if the action happened.
-- Append-only: the triggers below refuse UPDATE, DELETE and TRUNCATE, whoever asks. (In production also grant the
-- app's database user only INSERT and SELECT on this table, and ship rows to long-term storage.)
create table audit_events (
    id          uuid         primary key,
    occurred_at timestamptz  not null default now(),
    actor_type  varchar(16)  not null check (actor_type in ('OPS', 'MERCHANT')),
    actor       varchar(100) not null,            -- ops username or merchant id
    action      varchar(40)  not null,
    merchant_id varchar(64),                      -- whose payment, refund or key it concerned
    payment_id  uuid,
    refund_id   uuid,
    subject_id  varchar(64),                      -- the dead letter or API key, where that's the subject
    details     jsonb        not null default '{}'
);
create index audit_events_time_idx on audit_events (occurred_at desc, id desc);
create index audit_events_merchant_idx on audit_events (merchant_id, occurred_at desc, id desc);
create index audit_events_payment_idx on audit_events (payment_id, occurred_at desc, id desc) where payment_id is not null;

create function audit_events_append_only() returns trigger language plpgsql as $$
begin
    raise exception 'audit_events is append-only: % is not allowed', tg_op;
end $$;

create trigger audit_events_no_update_delete before update or delete on audit_events
    for each row execute function audit_events_append_only();
create trigger audit_events_no_truncate before truncate on audit_events
    for each statement execute function audit_events_append_only();
