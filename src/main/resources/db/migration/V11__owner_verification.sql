ALTER TABLE owner_applications
  ADD COLUMN verification_revision INTEGER NOT NULL DEFAULT 0,
  ADD COLUMN verification_approved BOOLEAN NOT NULL DEFAULT FALSE,
  ADD COLUMN property_name VARCHAR(150),
  ADD COLUMN property_address VARCHAR(1000);

CREATE TABLE owner_verification_documents (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  application_id UUID NOT NULL REFERENCES owner_applications(id),
  revision INTEGER NOT NULL CHECK (revision > 0),
  category VARCHAR(20) NOT NULL CHECK (category IN ('BUSINESS', 'AUTHORITY')),
  document_type VARCHAR(40) NOT NULL,
  content_type VARCHAR(30) NOT NULL,
  content BYTEA NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (application_id, revision, category)
);
