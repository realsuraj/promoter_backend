ALTER TABLE promoters ADD COLUMN presence_interval_minutes INT NOT NULL DEFAULT 15
  CHECK (presence_interval_minutes IN (5, 10, 15, 30));
ALTER TABLE attendance_days ADD COLUMN presence_interval_minutes INT NOT NULL DEFAULT 15
  CHECK (presence_interval_minutes IN (5, 10, 15, 30));

CREATE OR REPLACE VIEW promoter_details AS
  SELECT p.id,p.employee_code,p.name,p.mobile,p.email,p.location_id,p.target_hours,p.status,
         p.latitude,p.longitude,p.geofence_radius_meters,p.shift_starts_at,p.shift_ends_at,p.shift_timezone,
         l.name AS location,p.presence_interval_minutes
  FROM promoters p LEFT JOIN locations l ON l.id = p.location_id;
