ALTER TABLE back_office_location_stock DROP CONSTRAINT back_office_location_stock_boxes_check;

ALTER TABLE back_office_location_stock ADD COLUMN loose_minis INT NOT NULL DEFAULT 0;

ALTER TABLE back_office_location_stock ADD CONSTRAINT back_office_location_stock_counts_check
  CHECK (boxes >= 0 AND loose_minis >= 0 AND (boxes > 0 OR loose_minis > 0));
