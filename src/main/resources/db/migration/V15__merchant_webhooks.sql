-- Merchants manage their own webhook settings through the API.

-- The merchant's default callback URL, for payments created without one (null: the app-wide default).
alter table merchants add column webhook_url varchar(2048);

-- A payment created without a callback URL now stores null and is sent to its merchant's URL as it is at send time,
-- so a merchant that moves its endpoint gets later refunds and chargebacks of older payments there too. Payments
-- created with an explicit URL keep it; existing rows keep theirs.
alter table payments alter column merchant_callback_url drop not null;

-- Webhook signing secrets. Encrypted (AES-GCM, key from demo.merchant.secret-encryption-key), not hashed: we need
-- the secret itself to sign. Every active one signs; the merchant verifies with whichever it has.
create table merchant_webhook_secrets (
    id          uuid         primary key,
    merchant_id varchar(64)  not null references merchants (id),
    ciphertext  varchar(512) not null,
    created_at  timestamptz  not null default now(),
    retired_at  timestamptz
);
create index merchant_webhook_secrets_active_idx on merchant_webhook_secrets (merchant_id, created_at desc) where retired_at is null;
