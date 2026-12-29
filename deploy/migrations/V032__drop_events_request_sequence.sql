-- events_request_sequence(request_id, sequence) repeats the first two columns of the primary key
-- (request_id, sequence, observed_at), which serves every query that used it. Only the index goes; no row changes.
-- The audit worker gives up on a statement after 5 seconds, so the wait for the table lock stays well below that:
-- if the table is busy the migration fails, nothing has changed, and the release can be tried again.
SET LOCAL lock_timeout='2s';
DROP INDEX IF EXISTS events_request_sequence;
SET LOCAL lock_timeout='5s';
