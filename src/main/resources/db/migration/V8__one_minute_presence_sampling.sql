ALTER TABLE promoters DROP CONSTRAINT promoters_presence_interval_minutes_check;
ALTER TABLE attendance_days DROP CONSTRAINT attendance_days_presence_interval_minutes_check;
ALTER TABLE promoters ADD CONSTRAINT promoters_presence_interval_minutes_check
  CHECK (presence_interval_minutes IN (1, 5, 10, 15, 30));
ALTER TABLE attendance_days ADD CONSTRAINT attendance_days_presence_interval_minutes_check
  CHECK (presence_interval_minutes IN (1, 5, 10, 15, 30));
