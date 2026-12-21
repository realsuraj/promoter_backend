ALTER TABLE operations.break_types ADD COLUMN duration_minutes INTEGER NOT NULL DEFAULT 15
  CHECK (duration_minutes BETWEEN 1 AND 1439);

UPDATE operations.break_types SET duration_minutes = 5
WHERE id = '00000000-0000-4000-8000-000000000002';

ALTER TABLE operations.promoter_breaks ADD COLUMN planned_minutes INTEGER
  CHECK (planned_minutes BETWEEN 1 AND 1439);
