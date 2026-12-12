-- A merchant can have several API keys, so a key can be replaced without downtime: add a new key, the merchant
-- switches to it, then the old one is revoked (now, or after a grace period). As before, only a SHA-256 hash of
-- each key is stored; key_prefix is the start of the key, so people can tell keys apart without seeing them.
create table merchant_api_keys (
    id           uuid         primary key,
    merchant_id  varchar(64)  not null references merchants (id),
    name         varchar(100) not null,
    key_hash     varchar(64)  not null unique,   -- hex SHA-256 of the key
    key_prefix   varchar(16),                    -- e.g. "pk_3fQ9xL2a"; null for keys created before this table
    created_at   timestamptz  not null default now(),
    created_by   varchar(100) not null,
    last_used_at timestamptz,                    -- updated at most once a minute per key
    revoked_at   timestamptz,                    -- the key stops working at this time (may be in the future: grace period)
    revoked_by   varchar(100),
    revoke_reason varchar(500),
    constraint merchant_api_keys_revoked_by check ((revoked_at is null) = (revoked_by is null))
);
create index merchant_api_keys_merchant_idx on merchant_api_keys (merchant_id, created_at);

-- Every existing key carries over and keeps working.
insert into merchant_api_keys (id, merchant_id, name, key_hash, key_prefix, created_at, created_by)
select gen_random_uuid(), id, 'Initial key', api_key_hash,
       case when id in ('m_123', 'm_demo', 'm_northwind') then left('demo-key-' || id, 16) end,
       created_at, 'migration V10'
from merchants;

alter table merchants drop column api_key_hash;
