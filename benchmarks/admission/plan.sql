-- Run with psql -X -v ON_ERROR_STOP=1 on a disposable PostgreSQL 16 database.
BEGIN;
CREATE TEMP TABLE gateway_instances (id varchar(36) PRIMARY KEY, lease_until bigint);
CREATE TEMP TABLE gateway_admissions (
  id varchar(36) PRIMARY KEY, member_id varchar(36) NOT NULL, owner_instance varchar(36) NOT NULL,
  admitted_at bigint NOT NULL, expires_at bigint NOT NULL, closed boolean NOT NULL DEFAULT false,
  gateway_key_id varchar(36)
);
CREATE INDEX ON gateway_admissions(member_id, admitted_at);
CREATE INDEX ON gateway_admissions(member_id, gateway_key_id, admitted_at);
INSERT INTO gateway_admissions
 SELECT i::text,(i%1000)::text,'bench',100000-(i%30000),400000,true,(i%1000)::text
 FROM generate_series(1,50000) i;
ANALYZE gateway_admissions;
PREPARE cleanup(bigint,bigint) AS DELETE FROM gateway_admissions WHERE admitted_at<$1 AND (closed=TRUE OR owner_instance IN (SELECT id FROM gateway_instances WHERE lease_until<$2));
EXPLAIN (ANALYZE,BUFFERS) EXECUTE cleanup(40000,100000);
CREATE INDEX admission_time ON gateway_admissions(admitted_at);
ANALYZE gateway_admissions;
EXPLAIN (ANALYZE,BUFFERS) EXECUTE cleanup(40000,100000);
ROLLBACK;
