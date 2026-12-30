\set ON_ERROR_STOP on
\if :{?admin_id}
\else
DO $$ BEGIN RAISE EXCEPTION 'Set admin_id to the UUID of an existing Firebase admin.'; END $$;
\endif
BEGIN;
SELECT EXISTS (
  SELECT 1 FROM (
    SELECT id FROM users WHERE id=:'admin_id'::uuid AND is_admin AND deleted_at IS NULL AND firebase_uid IS NOT NULL FOR UPDATE
  ) eligible_admin
) AS eligible \gset
\if :eligible
\else
ROLLBACK;
DO $$ BEGIN RAISE EXCEPTION 'No eligible Firebase administrator found.'; END $$;
\endif
SELECT user_id FROM admin_mfa WHERE user_id=:'admin_id'::uuid FOR UPDATE;
CREATE TEMP TABLE admin_mfa_new_code (code TEXT NOT NULL) ON COMMIT PRESERVE ROWS;
INSERT INTO admin_mfa_new_code VALUES (encode(gen_random_bytes(32),'hex'));
DELETE FROM admin_mfa_sessions WHERE user_id=:'admin_id'::uuid;
INSERT INTO admin_mfa(user_id,enrollment_code_hash,enrollment_expires_at)
SELECT :'admin_id'::uuid,encode(digest(code,'sha256'),'hex'),now()+interval '15 minutes'
FROM admin_mfa_new_code
ON CONFLICT (user_id) DO UPDATE SET secret_encrypted=NULL,confirmed=false,last_used_step=-1,
  enrollment_code_hash=EXCLUDED.enrollment_code_hash,enrollment_expires_at=EXCLUDED.enrollment_expires_at,
  failed_attempts=0,locked_until=NULL;
COMMIT;
\echo 'One-time setup code (expires in 15 minutes; do not share in chat):'
SELECT code FROM admin_mfa_new_code;
