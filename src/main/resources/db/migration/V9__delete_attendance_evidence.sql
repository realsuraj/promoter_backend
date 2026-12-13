ALTER TABLE location_events ADD COLUMN deleted_at TIMESTAMP(3);
ALTER TABLE presence_reports ADD COLUMN deleted_at TIMESTAMP(3);
