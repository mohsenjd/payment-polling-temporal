-- Reconciling against the provider's daily settlement report: what the provider says moved money each (UTC) day,
-- compared with what we recorded. One run per day (re-runnable), the report's lines, and what didn't match.

create table settlement_runs (
    settlement_date date         primary key,
    run_id          uuid         not null,          -- the latest run; its discrepancies carry it in last_seen_run
    status          varchar(16)  not null check (status in ('RUNNING', 'COMPLETED')),
    started_at      timestamptz  not null,
    completed_at    timestamptz,
    lines           int,                            -- report lines for the day
    matched         int,                            -- lines that agree with our records
    pending         int,                            -- lines we are still tracking (payment or refund not final yet)
    discrepancies   int,                            -- open or resolved discrepancies for the day after this run
    constraint settlement_runs_completed_has_time check ((status = 'COMPLETED') = (completed_at is not null))
);

-- The provider's report, as fetched. Re-fetching a day upserts, so a re-run never duplicates a line.
create table settlement_lines (
    type              varchar(16)   not null check (type in ('PAYMENT', 'REFUND', 'CHARGEBACK')),
    reference         varchar(64)   not null,       -- the provider's id of the payment, refund or chargeback
    settlement_date   date          not null,
    payment_reference varchar(64)   not null,       -- the provider's payment id
    client_reference  varchar(64)   not null,       -- our payment id (PAYMENT, CHARGEBACK) or refund id (REFUND)
    amount            numeric(19,2) not null,
    currency          char(3)       not null,
    settled_at        timestamptz   not null,
    primary key (type, reference)
);

create index settlement_lines_date_idx on settlement_lines (settlement_date);
create index settlement_lines_client_reference_idx on settlement_lines (client_reference);

create table settlement_discrepancies (
    id              uuid          primary key,
    settlement_date date          not null,
    kind            varchar(32)   not null check (kind in ('UNKNOWN_PAYMENT', 'PAID_NOT_SUCCEEDED', 'PAYMENT_MISSING_FROM_REPORT',
                        'UNKNOWN_REFUND', 'REFUND_NOT_SUCCEEDED', 'REFUND_MISSING_FROM_REPORT', 'AMOUNT_MISMATCH', 'CHARGEBACK')),
    reference       varchar(64)   not null,         -- the report line's reference, or our id when it's missing from the report
    payment_id      uuid,
    refund_id       uuid,
    merchant_id     varchar(64),
    ours            varchar(300)  not null,         -- what we recorded
    theirs          varchar(300)  not null,         -- what the provider's report says
    amount          numeric(19,2),
    currency        char(3),
    status          varchar(16)   not null check (status in ('OPEN', 'RESOLVED', 'CLEARED')),
    found_at        timestamptz   not null,
    last_seen_run   uuid          not null,         -- a re-run that no longer finds it clears it
    resolved_at     timestamptz,
    resolved_by     varchar(200),
    resolution_note varchar(1000),
    constraint settlement_discrepancies_one_per_line unique (settlement_date, kind, reference),
    constraint settlement_discrepancies_closed_has_time check ((status = 'OPEN') = (resolved_at is null))
);

create index settlement_discrepancies_open_idx on settlement_discrepancies (found_at) where status = 'OPEN';

-- Reverse check: our final payments and refunds of a day that the report should contain.
create index payments_succeeded_finalized_idx on payments (finalized_at) where status = 'SUCCEEDED';
create index refunds_succeeded_finalized_idx on refunds (finalized_at) where status = 'SUCCEEDED';
