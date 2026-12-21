-- The alerting pipeline's heartbeat: Alertmanager sends the always-firing Watchdog alert to the app every minute.
-- One row, shared by every app instance (whichever one the heartbeat reaches), locked while it is checked so the
-- "alerts are not getting through" email goes out once.
create table watchdog (
    id                  smallint     primary key default 1 check (id = 1),
    armed_at            timestamptz,               -- first heartbeat ever: before it, silence means "not set up", not "down"
    last_heartbeat_at   timestamptz,
    silence_notified_at timestamptz,               -- on-call was told the heartbeat stopped; cleared once it is back
    updated_at          timestamptz  not null default now()
);
insert into watchdog (id) values (1);
