CREATE TABLE attendance_days (
  id VARCHAR(64) PRIMARY KEY,
  promoter_id VARCHAR(36) NOT NULL REFERENCES promoters(id),
  work_date DATE NOT NULL,
  location_id VARCHAR(80),
  location_name VARCHAR(160),
  timezone VARCHAR(80) NOT NULL,
  shift_start TIMESTAMP(3) NOT NULL,
  shift_end TIMESTAMP(3) NOT NULL,
  target_minutes INT NOT NULL CHECK (target_minutes BETWEEN 1 AND 1440),
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(promoter_id,work_date),
  UNIQUE(id,promoter_id),
  CHECK (shift_end > shift_start)
);
CREATE INDEX attendance_days_date_idx ON attendance_days(work_date,promoter_id);
ALTER TABLE location_events ADD COLUMN attendance_day_id VARCHAR(64);
ALTER TABLE presence_reports ADD COLUMN attendance_day_id VARCHAR(64);

-- POSTGRESQL_BACKFILL_START
CREATE FUNCTION attendance_work_date(captured TIMESTAMP, zone_name VARCHAR, starts TIME, ends TIME)
RETURNS DATE LANGUAGE SQL STABLE AS $$
  SELECT CAST(captured AT TIME ZONE 'UTC' AT TIME ZONE zone_name AS DATE)
    - CASE WHEN ends <= starts AND CAST(captured AT TIME ZONE 'UTC' AT TIME ZONE zone_name AS TIME) < ends THEN 1 ELSE 0 END
$$;

WITH evidence AS (
  SELECT e.promoter_id,e.captured_at AS captured,
    COALESCE(e.location_id,p.location_id) AS location_id,COALESCE(e.location_name,p.location) AS location_name,
    COALESCE(e.shift_starts_at,p.shift_starts_at) AS starts,COALESCE(e.shift_ends_at,p.shift_ends_at) AS ends,
    COALESCE(e.shift_timezone,p.shift_timezone) AS timezone,COALESCE(e.target_minutes,p.target_hours*60) AS target_minutes
  FROM location_events e JOIN promoter_details p ON p.id=e.promoter_id
  UNION ALL
  SELECT r.promoter_id,r.checked_in_at,r.location_id,r.location_name,p.shift_starts_at,p.shift_ends_at,p.shift_timezone,p.target_hours*60
  FROM presence_reports r JOIN promoters p ON p.id=r.promoter_id
), dated AS (
  SELECT *,attendance_work_date(captured,timezone,starts,ends) AS work_date FROM evidence
), first_assignment AS (
  SELECT DISTINCT ON (promoter_id,work_date) * FROM dated ORDER BY promoter_id,work_date,captured
)
INSERT INTO attendance_days(id,promoter_id,work_date,location_id,location_name,timezone,shift_start,shift_end,target_minutes)
SELECT promoter_id||'/'||work_date::text,promoter_id,work_date,location_id,location_name,timezone,
  ((work_date+starts) AT TIME ZONE timezone) AT TIME ZONE 'UTC',
  ((work_date+CASE WHEN ends<=starts THEN 1 ELSE 0 END+ends) AT TIME ZONE timezone) AT TIME ZONE 'UTC',target_minutes
FROM first_assignment;

UPDATE location_events e SET attendance_day_id=e.promoter_id||'/'||
  attendance_work_date(e.captured_at,COALESCE(e.shift_timezone,p.shift_timezone),
    COALESCE(e.shift_starts_at,p.shift_starts_at),COALESCE(e.shift_ends_at,p.shift_ends_at))::text
FROM promoters p WHERE p.id=e.promoter_id;
UPDATE presence_reports r SET attendance_day_id=r.promoter_id||'/'||
  attendance_work_date(r.checked_in_at,p.shift_timezone,p.shift_starts_at,p.shift_ends_at)::text
FROM promoters p WHERE p.id=r.promoter_id;
-- POSTGRESQL_BACKFILL_END

ALTER TABLE location_events ALTER COLUMN attendance_day_id SET NOT NULL;
ALTER TABLE presence_reports ALTER COLUMN attendance_day_id SET NOT NULL;
ALTER TABLE location_events ADD CONSTRAINT location_events_day_fk
  FOREIGN KEY(attendance_day_id,promoter_id) REFERENCES attendance_days(id,promoter_id);
ALTER TABLE presence_reports ADD CONSTRAINT presence_reports_day_fk
  FOREIGN KEY(attendance_day_id,promoter_id) REFERENCES attendance_days(id,promoter_id);
CREATE INDEX location_events_day_idx ON location_events(attendance_day_id,captured_at);
CREATE INDEX presence_reports_day_idx ON presence_reports(attendance_day_id);
