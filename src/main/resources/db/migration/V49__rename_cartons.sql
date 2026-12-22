ALTER TABLE operations.products RENAME COLUMN units_per_box TO units_per_carton;
ALTER TABLE operations.back_office_stock RENAME COLUMN boxes TO cartons;
ALTER TABLE operations.back_office_location_stock RENAME COLUMN boxes TO cartons;
ALTER TABLE operations.back_office_transfers RENAME COLUMN boxes TO cartons;
