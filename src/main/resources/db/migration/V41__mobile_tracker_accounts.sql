ALTER TABLE app_users DROP CONSTRAINT app_users_check;
ALTER TABLE app_users ADD CONSTRAINT app_users_check CHECK (
  (role IN ('ADMIN','PROMOTER_MANAGER','INVENTORY_MANAGER','FINANCE','ASM','STORE_MANAGER') AND promoter_id IS NULL)
  OR (role='PROMOTER' AND promoter_id IS NOT NULL));
ALTER TABLE audit_events DROP CONSTRAINT audit_events_actor_role_check;
ALTER TABLE audit_events ADD CONSTRAINT audit_events_actor_role_check
  CHECK (actor_role IN ('ADMIN','SUPER_ADMIN','PROMOTER','PROMOTER_MANAGER','INVENTORY_MANAGER','FINANCE','ASM','STORE_MANAGER'));

ALTER TABLE field_ops.activities ADD COLUMN store_manager_id varchar(36);
