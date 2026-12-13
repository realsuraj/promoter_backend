CREATE TABLE audit_events (
  id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  occurred_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
  actor_id VARCHAR(36) NOT NULL,
  actor_login VARCHAR(120) NOT NULL,
  actor_name VARCHAR(160) NOT NULL,
  actor_role VARCHAR(20) NOT NULL CHECK (actor_role IN ('ADMIN','SUPER_ADMIN')),
  action VARCHAR(32) NOT NULL,
  resource VARCHAR(32) NOT NULL,
  record_id VARCHAR(120),
  record_label VARCHAR(200),
  outcome VARCHAR(16) NOT NULL CHECK (outcome IN ('SUCCEEDED','FAILED')),
  payload JSONB NOT NULL
);

CREATE INDEX audit_events_time_idx ON audit_events(occurred_at DESC, id DESC);
CREATE INDEX audit_events_resource_idx ON audit_events(resource, id DESC);
CREATE INDEX audit_events_actor_idx ON audit_events(actor_id, id DESC);
