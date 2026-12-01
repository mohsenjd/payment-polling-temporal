-- Who moved the payment out of PENDING (the tracking workflow's ID, or e.g. an ops tool).
-- Lets the finalize activity tell "my own earlier attempt already committed" (a retry: still notify)
-- apart from "someone else finalized it" (they own the notifications).
-- Null for payments finalized before this column existed.
alter table payments add column finalized_by varchar(255);
