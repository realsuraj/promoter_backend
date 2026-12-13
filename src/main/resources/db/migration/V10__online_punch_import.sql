-- Online sessions record reported punches on the device without an offline access file.
ALTER TABLE presence_reports ALTER COLUMN access_id DROP NOT NULL;
