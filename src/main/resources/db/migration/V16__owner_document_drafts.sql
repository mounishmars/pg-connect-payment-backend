CREATE TABLE owner_document_drafts (
  user_id UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  id UUID NOT NULL UNIQUE,
  document_type VARCHAR(40) NOT NULL,
  content_type VARCHAR(30) NOT NULL,
  content BYTEA NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX owner_document_drafts_created_at_idx ON owner_document_drafts(created_at);
