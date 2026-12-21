ALTER TABLE operations.sales
  ADD COLUMN edit_version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE operations.sales
  ADD COLUMN original_promoter_id VARCHAR(36);

CREATE INDEX sales_original_promoter_idx ON operations.sales(original_promoter_id);
