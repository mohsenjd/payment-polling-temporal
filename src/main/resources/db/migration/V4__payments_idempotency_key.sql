-- Client-supplied Idempotency-Key for POST /api/payments, scoped per merchant.
-- request_hash (SHA-256 of the normalised request) detects the same key reused for a different request.
alter table payments add column idempotency_key varchar(255);
alter table payments add column request_hash    varchar(64);
alter table payments add constraint payments_key_has_hash check ((idempotency_key is null) = (request_hash is null));

-- One payment per merchant and key; also what makes concurrent retries with the same key safe.
create unique index payments_merchant_idempotency_key_idx on payments (merchant_id, idempotency_key)
    where idempotency_key is not null;
