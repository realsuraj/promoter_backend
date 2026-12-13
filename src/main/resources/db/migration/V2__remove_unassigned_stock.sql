-- The retired inventory bucket is intentionally removed, including its balances.
DELETE FROM product_location_stock WHERE location_id = '__unassigned__';
DELETE FROM locations WHERE id = '__unassigned__';
ALTER TABLE locations ADD CONSTRAINT locations_physical_kiosk_check
  CHECK (id <> '__unassigned__');
