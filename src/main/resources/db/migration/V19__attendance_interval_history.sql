CREATE TABLE attendance_interval_changes (
  id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  promoter_id VARCHAR(36) NOT NULL REFERENCES promoters(id) ON DELETE CASCADE,
  work_date DATE NOT NULL,
  effective_at TIMESTAMP WITH TIME ZONE NOT NULL,
  previous_minutes INT NOT NULL CHECK (previous_minutes IN (1, 5, 10, 15, 30)),
  interval_minutes INT NOT NULL CHECK (interval_minutes IN (1, 5, 10, 15, 30)),
  CHECK (previous_minutes <> interval_minutes)
);
CREATE INDEX attendance_interval_changes_day_idx ON attendance_interval_changes(work_date, promoter_id, effective_at, id);

-- POSTGRESQL_BACKFILL_START
-- Older edits overwrote the day's interval. Recover the timestamp and both values from the audit log.
INSERT INTO attendance_interval_changes(promoter_id, work_date, effective_at, previous_minutes, interval_minutes)
SELECT edits.promoter_id, edits.work_date, edits.occurred_at, edits.previous_minutes, edits.interval_minutes
FROM (
  SELECT DISTINCT ON (a.id) d.promoter_id, d.work_date, a.occurred_at, a.id,
    (change->>'before')::int AS previous_minutes, (change->>'after')::int AS interval_minutes
  FROM audit_events a
  JOIN attendance_days d ON d.promoter_id = a.record_id
    AND d.work_date = attendance_work_date(a.occurred_at AT TIME ZONE 'UTC', d.timezone,
      CAST(d.shift_start AT TIME ZONE 'UTC' AT TIME ZONE d.timezone AS TIME),
      CAST(d.shift_end AT TIME ZONE 'UTC' AT TIME ZONE d.timezone AS TIME))
  CROSS JOIN LATERAL jsonb_array_elements(a.payload->'changes') AS changes(change)
  WHERE a.resource = 'PROMOTER' AND a.action = 'UPDATE' AND a.outcome = 'SUCCEEDED'
    AND change->>'field' = 'presenceIntervalMinutes'
    AND change->>'before' IN ('1', '5', '10', '15', '30')
    AND change->>'after' IN ('1', '5', '10', '15', '30')
    AND change->>'before' <> change->>'after'
  ORDER BY a.id, d.work_date DESC
) edits
ORDER BY edits.occurred_at, edits.id;
-- POSTGRESQL_BACKFILL_END
