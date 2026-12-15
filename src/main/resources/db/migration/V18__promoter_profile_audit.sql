ALTER TABLE audit_events DROP CONSTRAINT audit_events_actor_role_check;
ALTER TABLE audit_events ADD CONSTRAINT audit_events_actor_role_check
  CHECK (actor_role IN ('ADMIN', 'SUPER_ADMIN', 'PROMOTER'));
