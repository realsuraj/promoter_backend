ALTER TABLE back_office_transfers ADD COLUMN loose_units INT NOT NULL DEFAULT 0;

UPDATE back_office_transfers SET loose_units = units WHERE boxes = 0;
