-- Least-privilege database user for the running app (README, "Running the app as a restricted database user").
-- Run once as the database owner, after the first start has applied the migrations:
--   psql -U payments -d payments -v app_password="'the-password'" -f ops/db/app-role.sql
-- Flyway keeps running as the owner (SPRING_FLYWAY_USER / SPRING_FLYWAY_PASSWORD); the app's DB_USERNAME is this role.
-- The app can then read and write its data but not change the schema, and can only add and read audit events: the
-- triggers on audit_events already refuse update, delete and truncate, and this role can't drop them.
\set ON_ERROR_STOP on

do $$
begin
    if not exists (select from pg_roles where rolname = 'payments_app') then
        create role payments_app login;
    end if;
end $$;
alter role payments_app with password :app_password;

grant connect on database payments to payments_app;
grant usage on schema public to payments_app;

grant select, insert, update, delete on all tables in schema public to payments_app;
grant usage, select on all sequences in schema public to payments_app;

-- The audit trail is append-only for the app.
revoke update, delete, truncate, trigger, references on audit_events from payments_app;

-- Flyway's history table is the owner's business.
revoke all on flyway_schema_history from payments_app;

-- Tables that later migrations create get the same grants (audit-like tables need their own revoke).
alter default privileges in schema public grant select, insert, update, delete on tables to payments_app;
alter default privileges in schema public grant usage, select on sequences to payments_app;
