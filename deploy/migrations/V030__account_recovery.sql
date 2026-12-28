-- Additive only. The previous release ignores these columns and tables during a blue/green rollout.
-- Email is optional, stored trimmed and lowercase, and unique. Usernames cannot contain @, so the two never collide.
ALTER TABLE portal_accounts ADD COLUMN IF NOT EXISTS email VARCHAR(254) CHECK (email = LOWER(email));
CREATE UNIQUE INDEX IF NOT EXISTS portal_accounts_email ON portal_accounts(email);
-- While a temporary password is outstanding, password_hash holds an unusable value and no session is accepted.
ALTER TABLE portal_accounts ADD COLUMN IF NOT EXISTS temporary_password_hash VARCHAR(300);
ALTER TABLE portal_accounts ADD COLUMN IF NOT EXISTS temporary_password_expires_at TIMESTAMP WITH TIME ZONE;
-- A ticket allows choosing a new password and nothing else. It is deliberately not a portal session.
CREATE TABLE IF NOT EXISTS portal_password_tickets (
  token_hash VARCHAR(64) PRIMARY KEY,
  account_id VARCHAR(36) NOT NULL REFERENCES portal_accounts(id),
  expires_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX IF NOT EXISTS portal_password_tickets_account ON portal_password_tickets(account_id);
CREATE TABLE IF NOT EXISTS password_reset_requests (
  id VARCHAR(36) PRIMARY KEY,
  account_id VARCHAR(36) NOT NULL REFERENCES portal_accounts(id),
  state VARCHAR(20) NOT NULL DEFAULT 'pending' CHECK (state IN ('pending','fulfilled','dismissed')),
  requested_at TIMESTAMP WITH TIME ZONE NOT NULL,
  last_requested_at TIMESTAMP WITH TIME ZONE NOT NULL,
  request_count INTEGER NOT NULL DEFAULT 1,
  resolved_at TIMESTAMP WITH TIME ZONE,
  resolved_by VARCHAR(80)
);
CREATE INDEX IF NOT EXISTS password_reset_requests_queue ON password_reset_requests(state, requested_at);
CREATE INDEX IF NOT EXISTS password_reset_requests_account ON password_reset_requests(account_id, state);
CREATE TABLE IF NOT EXISTS password_reset_attempts (
  id VARCHAR(36) PRIMARY KEY,
  subject_hash VARCHAR(64) NOT NULL,
  attempted_at BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS password_reset_attempts_time ON password_reset_attempts(attempted_at);
