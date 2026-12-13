-- Ops can refund a late-settled payment straight from its reconciliation: REFUNDING while the refund is at the
-- provider (still open), REFUNDED once it settled. refund_id is the latest refund made for the case.
alter table reconciliations add column refund_id uuid references refunds (id);

alter table reconciliations drop constraint reconciliations_status_check;
alter table reconciliations add constraint reconciliations_status_check check (status in
    ('CHECKING', 'CONFIRMED_UNPAID', 'NOT_AT_PROVIDER', 'NEEDS_ACTION', 'REFUNDING', 'ACCEPTED', 'RESOLVED', 'REFUNDED'));

alter table reconciliations drop constraint reconciliations_open_has_no_close;
alter table reconciliations add constraint reconciliations_open_has_no_close
    check ((status in ('CHECKING', 'NEEDS_ACTION', 'REFUNDING')) = (closed_at is null));

alter table reconciliations add constraint reconciliations_refund_has_refund_id
    check (status not in ('REFUNDING', 'REFUNDED') or refund_id is not null);
