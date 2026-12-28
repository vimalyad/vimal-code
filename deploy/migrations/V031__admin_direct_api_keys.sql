-- Request/audit ledgers require a members identity. Give each issuing admin a separate,
-- permanently inert attribution row, never linked to portal access or gateway credentials.
ALTER TABLE members ADD COLUMN IF NOT EXISTS admin_direct_owner VARCHAR(36) REFERENCES portal_accounts(id)
  CHECK (admin_direct_owner IS NULL OR (NOT active AND NOT gateway_key_active AND key_sealed IS NULL));
CREATE UNIQUE INDEX IF NOT EXISTS members_admin_direct_owner ON members(admin_direct_owner);
