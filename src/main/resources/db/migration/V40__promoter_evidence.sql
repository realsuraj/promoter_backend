ALTER TABLE promoter_photos DROP CONSTRAINT promoter_photos_kind_check;
ALTER TABLE promoter_photos ADD CONSTRAINT promoter_photos_kind_check CHECK (kind IN ('PROFILE','WORK','PUNCH_IN','ISSUE'));
ALTER TABLE promoter_photos ADD COLUMN punch_id VARCHAR(36);
UPDATE promoter_photos SET punch_id=upload_id WHERE kind='PUNCH_IN';
CREATE INDEX promoter_photos_punch_idx ON promoter_photos(promoter_id,punch_id);
ALTER TABLE promoter_photos ADD COLUMN resolved_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE promoter_photos ADD COLUMN resolved_by VARCHAR(80);
ALTER TABLE promoter_photos ADD COLUMN resolution VARCHAR(500);
ALTER TABLE promoter_photos ADD CONSTRAINT issue_resolution_check CHECK (
  (resolved_at IS NULL AND resolved_by IS NULL AND resolution IS NULL)
  OR (kind='ISSUE' AND resolved_at IS NOT NULL AND resolved_by IS NOT NULL AND resolution IS NOT NULL));
CREATE INDEX promoter_issue_queue ON promoter_photos(kind,resolved_at,uploaded_at);
