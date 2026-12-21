ALTER TABLE app_users DROP CONSTRAINT app_users_check;
UPDATE auth_sessions SET revoked_at_epoch_ms=0
WHERE revoked_at_epoch_ms IS NULL AND user_id IN (SELECT id FROM app_users WHERE role='STORE_MANAGER');
UPDATE app_users SET role='BRAND_MANAGER' WHERE role='STORE_MANAGER';
ALTER TABLE app_users ADD CONSTRAINT app_users_check CHECK (
  (role IN ('ADMIN','PROMOTER_MANAGER','INVENTORY_MANAGER','FINANCE','ASM','HO','BRAND_MANAGER') AND promoter_id IS NULL)
  OR (role='PROMOTER' AND promoter_id IS NOT NULL));
ALTER TABLE audit_events DROP CONSTRAINT audit_events_actor_role_check;
ALTER TABLE audit_events ADD CONSTRAINT audit_events_actor_role_check
  CHECK (actor_role IN ('ADMIN','SUPER_ADMIN','PROMOTER','PROMOTER_MANAGER','INVENTORY_MANAGER','FINANCE','ASM','STORE_MANAGER','HO','BRAND_MANAGER'));
