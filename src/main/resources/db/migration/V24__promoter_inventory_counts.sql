ALTER TABLE audit_events ADD COLUMN inventory_submission_id VARCHAR(36);
CREATE UNIQUE INDEX audit_events_inventory_submission_idx
  ON audit_events (actor_id, inventory_submission_id);

CREATE TABLE inventory_update_policy (
  id INT PRIMARY KEY CHECK (id = 1),
  monday_only BOOLEAN NOT NULL
);
INSERT INTO inventory_update_policy (id, monday_only) VALUES (1, FALSE);
