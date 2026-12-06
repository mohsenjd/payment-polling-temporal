-- Merchants that may use the payment API. Only a SHA-256 hash of each API key is stored: a leaked table
-- doesn't leak usable keys. Keys are long random strings, so a fast hash is enough (no bcrypt needed).
create table merchants (
    id           varchar(64)  primary key,
    name         varchar(200) not null,
    api_key_hash varchar(64)  not null unique,   -- hex SHA-256 of the key
    created_at   timestamptz  not null default now()
);

-- DEMO merchants with publicly known keys (demo-key-<id>), so the README, curl examples and the demo page
-- work out of the box. Real merchants are provisioned with random keys, only the hash inserted here.
insert into merchants (id, name, api_key_hash) values
    ('m_123',       'Demo merchant',    encode(sha256(convert_to('demo-key-m_123', 'UTF8')), 'hex')),
    ('m_demo',      'Demo shop',        encode(sha256(convert_to('demo-key-m_demo', 'UTF8')), 'hex')),
    ('m_northwind', 'Northwind Coffee', encode(sha256(convert_to('demo-key-m_northwind', 'UTF8')), 'hex'));
