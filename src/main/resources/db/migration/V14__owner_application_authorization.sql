ALTER TABLE users ADD COLUMN owner_application_authorized BOOLEAN NOT NULL DEFAULT FALSE;

UPDATE users u SET owner_application_authorized=TRUE
WHERE u.deleted_at IS NULL
  AND (EXISTS (SELECT 1 FROM owner_profiles o WHERE o.user_id=u.id)
    OR EXISTS (SELECT 1 FROM owner_applications a WHERE a.user_id=u.id));
