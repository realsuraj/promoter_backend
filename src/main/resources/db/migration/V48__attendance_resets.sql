ALTER TABLE operations.attendance_days ADD COLUMN reset_at TIMESTAMP(3);

UPDATE operations.attendance_days d SET reset_at = GREATEST(
  (SELECT MAX(e.deleted_at) FROM operations.location_events e WHERE e.attendance_day_id=d.id),
  (SELECT MAX(r.deleted_at) FROM operations.presence_reports r WHERE r.attendance_day_id=d.id)
);

-- Discard GPS uploads that continued from an already deleted punch.
UPDATE operations.location_events e SET deleted_at=d.reset_at
FROM operations.attendance_days d
WHERE e.attendance_day_id=d.id AND e.deleted_at IS NULL AND d.reset_at IS NOT NULL
  AND COALESCE(e.punched_at,e.captured_at)<=d.reset_at;

UPDATE operations.presence_reports r SET deleted_at=d.reset_at
FROM operations.attendance_days d
WHERE r.attendance_day_id=d.id AND r.deleted_at IS NULL AND d.reset_at IS NOT NULL
  AND r.checked_in_at<=d.reset_at;
