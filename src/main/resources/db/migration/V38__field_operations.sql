ALTER TABLE app_users DROP CONSTRAINT app_users_check;
ALTER TABLE app_users ADD CONSTRAINT app_users_check CHECK (
  (role IN ('ADMIN','PROMOTER_MANAGER','INVENTORY_MANAGER','FINANCE','ASM') AND promoter_id IS NULL)
  OR (role='PROMOTER' AND promoter_id IS NOT NULL));
ALTER TABLE audit_events DROP CONSTRAINT audit_events_actor_role_check;
ALTER TABLE audit_events ADD CONSTRAINT audit_events_actor_role_check
  CHECK (actor_role IN ('ADMIN','SUPER_ADMIN','PROMOTER','PROMOTER_MANAGER','INVENTORY_MANAGER','FINANCE','ASM'));

CREATE SCHEMA field_ops;
CREATE TABLE field_ops.counters (
  tracker varchar(12) PRIMARY KEY CHECK (tracker IN ('travel','visibility')),
  last_number integer NOT NULL DEFAULT 0
);
INSERT INTO field_ops.counters(tracker) VALUES ('travel'),('visibility');

-- A multi-week activity is one record. Each tracker has its own permanent numbering.
CREATE TABLE field_ops.activities (
  tracker varchar(12) NOT NULL REFERENCES field_ops.counters(tracker),
  serial_no integer NOT NULL,
  asm_id varchar(36) REFERENCES app_users(id),
  asm_name varchar(160) NOT NULL,
  city varchar(120) NOT NULL,
  start_date date NOT NULL,
  end_date date NOT NULL CHECK (end_date >= start_date),
  status varchar(20) NOT NULL,
  purpose varchar(500),
  brand varchar(120),
  store_name varchar(160),
  display_type varchar(80),
  photo bytea,
  revision integer NOT NULL DEFAULT 1,
  updated_by varchar(36) NOT NULL,
  updated_at timestamp with time zone NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (tracker,serial_no),
  CHECK ((tracker='travel' AND status IN ('Planned','Completed','Cancelled') AND purpose IS NOT NULL
    AND brand IS NULL AND store_name IS NULL AND display_type IS NULL AND photo IS NULL)
    OR (tracker='visibility' AND status IN ('Planned','Live','Completed','Not executed') AND purpose IS NULL
    AND brand IS NOT NULL AND store_name IS NOT NULL AND display_type IS NOT NULL))
);
CREATE INDEX field_activity_period ON field_ops.activities(tracker,end_date,start_date);
CREATE INDEX field_activity_owner ON field_ops.activities(asm_id,tracker,end_date);
