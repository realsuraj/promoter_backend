ALTER TABLE operations.promoters ADD COLUMN week_off VARCHAR(9)
  CHECK (week_off IN ('Sunday', 'Monday', 'Tuesday', 'Wednesday', 'Thursday', 'Friday', 'Saturday'));

CREATE OR REPLACE VIEW operations.promoter_details AS
  SELECT p.id,p.employee_code,p.name,p.mobile,p.email,p.location_id,p.target_hours,p.status,
         p.latitude,p.longitude,p.geofence_radius_meters,p.shift_starts_at,p.shift_ends_at,p.shift_timezone,
         l.name AS location,p.presence_interval_minutes,p.week_off
  FROM operations.promoters p LEFT JOIN operations.locations l ON l.id = p.location_id;
