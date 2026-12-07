-- A pending payment can be canceled (POST /api/payments/{id}/cancel), if the provider agrees.
alter table payments drop constraint payments_status_check;
alter table payments add constraint payments_status_check
    check (status in ('PENDING', 'SUCCEEDED', 'FAILED', 'EXPIRED', 'CANCELED'));
