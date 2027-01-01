-- Build concurrently ahead of rollout on live systems. The migration runner is transactional.
SET LOCAL lock_timeout = '250ms';
CREATE INDEX IF NOT EXISTS admission_time ON gateway_admissions(admitted_at);
SET LOCAL lock_timeout = '5s';
