-- Bring the workday of each promoter's latest audited shift edit into line with that edit.
WITH latest_edits AS (
  SELECT DISTINCT ON (p.id) p.id, p.shift_starts_at, p.shift_ends_at, p.shift_timezone,
    a.occurred_at AT TIME ZONE p.shift_timezone AS edited_local
  FROM promoters p
  JOIN audit_events a ON a.record_id = p.id
  WHERE a.resource = 'PROMOTER' AND a.action = 'UPDATE' AND a.outcome = 'SUCCEEDED'
    AND (
      a.payload->'changes' @> '[{"field":"shiftStartsAt"}]'::jsonb
      OR a.payload->'changes' @> '[{"field":"shiftEndsAt"}]'::jsonb
      OR a.payload->'changes' @> '[{"field":"shiftTimezone"}]'::jsonb
    )
  ORDER BY p.id, a.occurred_at DESC, a.id DESC
), corrected_windows AS (
  SELECT d.id, e.shift_timezone,
    ((d.work_date + e.shift_starts_at) AT TIME ZONE e.shift_timezone) AT TIME ZONE 'UTC' AS shift_start,
    (((d.work_date + CASE WHEN e.shift_ends_at <= e.shift_starts_at THEN 1 ELSE 0 END)
      + e.shift_ends_at) AT TIME ZONE e.shift_timezone) AT TIME ZONE 'UTC' AS shift_end
  FROM attendance_days d
  JOIN latest_edits e ON e.id = d.promoter_id
  WHERE d.work_date = CAST(e.edited_local AS DATE)
    - CASE WHEN e.shift_ends_at <= e.shift_starts_at AND CAST(e.edited_local AS TIME) < e.shift_ends_at
      THEN 1 ELSE 0 END
)
UPDATE attendance_days d
SET shift_start = c.shift_start, shift_end = c.shift_end, timezone = c.shift_timezone
FROM corrected_windows c
WHERE d.id = c.id
  AND (d.shift_start <> c.shift_start OR d.shift_end <> c.shift_end OR d.timezone <> c.shift_timezone);
