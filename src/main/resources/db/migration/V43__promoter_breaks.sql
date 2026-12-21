CREATE TABLE operations.break_types (
  id UUID PRIMARY KEY,
  label VARCHAR(80) NOT NULL CHECK (length(trim(label)) > 0),
  active BOOLEAN NOT NULL DEFAULT TRUE
);

CREATE UNIQUE INDEX break_types_label_idx ON operations.break_types (lower(label));

INSERT INTO operations.break_types (id, label) VALUES
  ('00000000-0000-4000-8000-000000000001', 'Tea break'),
  ('00000000-0000-4000-8000-000000000002', 'Washroom break'),
  ('00000000-0000-4000-8000-000000000003', 'General break');

CREATE TABLE operations.promoter_disabled_break_types (
  promoter_id VARCHAR(36) NOT NULL REFERENCES operations.promoters(id),
  break_type_id UUID NOT NULL REFERENCES operations.break_types(id),
  PRIMARY KEY (promoter_id, break_type_id)
);

ALTER TABLE operations.presence_reports ADD CONSTRAINT presence_reports_id_promoter_key
  UNIQUE (id, promoter_id);

CREATE TABLE operations.promoter_breaks (
  id UUID PRIMARY KEY,
  presence_report_id VARCHAR(36) NOT NULL,
  promoter_id VARCHAR(36) NOT NULL,
  break_type_id UUID NOT NULL REFERENCES operations.break_types(id),
  break_label VARCHAR(80) NOT NULL,
  started_at TIMESTAMPTZ NOT NULL,
  ended_at TIMESTAMPTZ,
  FOREIGN KEY (presence_report_id, promoter_id)
    REFERENCES operations.presence_reports(id, promoter_id),
  CHECK (ended_at >= started_at)
);

CREATE UNIQUE INDEX promoter_breaks_one_open_idx
  ON operations.promoter_breaks (promoter_id) WHERE ended_at IS NULL;
CREATE INDEX promoter_breaks_presence_idx ON operations.promoter_breaks (presence_report_id);

CREATE FUNCTION operations.close_punch_breaks() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
  cutoff TIMESTAMPTZ;
BEGIN
  cutoff := LEAST(NEW.checked_out_at, NEW.deleted_at, NEW.checked_in_at + interval '24 hours')
    AT TIME ZONE 'UTC';
  UPDATE operations.promoter_breaks
  SET ended_at = GREATEST(started_at, cutoff)
  WHERE presence_report_id = NEW.id AND (ended_at IS NULL OR ended_at > cutoff);
  RETURN NEW;
END;
$$;

CREATE TRIGGER presence_reports_close_breaks
AFTER UPDATE OF checked_out_at, deleted_at ON operations.presence_reports
FOR EACH ROW
WHEN (OLD.checked_out_at IS DISTINCT FROM NEW.checked_out_at OR OLD.deleted_at IS DISTINCT FROM NEW.deleted_at)
EXECUTE FUNCTION operations.close_punch_breaks();
