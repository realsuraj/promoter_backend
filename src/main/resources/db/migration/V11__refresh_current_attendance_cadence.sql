-- Repair stale intervals on current workdays while preserving historical reports.
UPDATE attendance_days d
SET presence_interval_minutes = p.presence_interval_minutes
FROM promoters p
WHERE d.promoter_id = p.id
  AND d.presence_interval_minutes <> p.presence_interval_minutes
  AND (
    d.work_date = CAST(CURRENT_TIMESTAMP AT TIME ZONE d.timezone AS DATE)
    OR (
      d.work_date = CAST(CURRENT_TIMESTAMP AT TIME ZONE d.timezone AS DATE) - 1
      AND (CURRENT_TIMESTAMP AT TIME ZONE 'UTC') < d.shift_end
    )
  );
