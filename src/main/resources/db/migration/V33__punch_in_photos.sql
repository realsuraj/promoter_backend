ALTER TABLE promoter_photos DROP CONSTRAINT promoter_photos_kind_check;
ALTER TABLE promoter_photos ADD CONSTRAINT promoter_photos_kind_check
  CHECK (kind IN ('PROFILE','WORK','PUNCH_IN'));
