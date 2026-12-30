CREATE TABLE admin_mfa (
  user_id UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  secret_encrypted BYTEA,
  confirmed BOOLEAN NOT NULL DEFAULT FALSE,
  last_used_step BIGINT NOT NULL DEFAULT -1,
  enrollment_code_hash CHAR(64),
  enrollment_expires_at TIMESTAMPTZ,
  failed_attempts INTEGER NOT NULL DEFAULT 0 CHECK (failed_attempts >= 0),
  locked_until TIMESTAMPTZ,
  CHECK (NOT confirmed OR secret_encrypted IS NOT NULL)
);

CREATE TABLE admin_mfa_sessions (
  token_hash CHAR(64) PRIMARY KEY,
  user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  firebase_auth_time BIGINT NOT NULL,
  expires_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX admin_mfa_sessions_user_idx ON admin_mfa_sessions(user_id);
