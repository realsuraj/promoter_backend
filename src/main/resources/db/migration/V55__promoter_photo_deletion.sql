ALTER TABLE operations.promoter_photos ADD COLUMN deleted_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE operations.promoter_photos ADD COLUMN deleted_by VARCHAR(120);
