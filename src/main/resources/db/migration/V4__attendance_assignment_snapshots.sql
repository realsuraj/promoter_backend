-- Keep the assignment used to verify each fix when kiosks and shifts change.
ALTER TABLE location_events ADD COLUMN location_id VARCHAR(80);
ALTER TABLE location_events ADD COLUMN location_name VARCHAR(160);
ALTER TABLE location_events ADD COLUMN shift_starts_at TIME;
ALTER TABLE location_events ADD COLUMN shift_ends_at TIME;
ALTER TABLE location_events ADD COLUMN shift_timezone VARCHAR(80);
ALTER TABLE location_events ADD COLUMN target_minutes INT CHECK (target_minutes BETWEEN 1 AND 1440);
ALTER TABLE location_events ADD COLUMN received_at TIMESTAMP(3);
ALTER TABLE location_events ALTER COLUMN received_at SET DEFAULT CURRENT_TIMESTAMP;
