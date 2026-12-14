CREATE TABLE back_office_location_stock (
  location_id VARCHAR(80) NOT NULL REFERENCES locations(id),
  product_id VARCHAR(36) NOT NULL REFERENCES products(id) ON DELETE CASCADE,
  boxes INT NOT NULL CHECK (boxes > 0),
  PRIMARY KEY (location_id, product_id)
);

-- Move existing balances when the previous office supplied exactly one location.
-- Keep balances without an unambiguous destination in the previous table.
INSERT INTO back_office_location_stock (location_id, product_id, boxes)
SELECT linked.location_id, stock.product_id, stock.boxes
FROM back_office_stock stock
JOIN (
  SELECT back_office_id, MIN(id) AS location_id
  FROM locations
  WHERE back_office_id IS NOT NULL
  GROUP BY back_office_id HAVING COUNT(*) = 1
) linked ON linked.back_office_id = stock.back_office_id
WHERE stock.boxes > 0;

DELETE FROM back_office_stock WHERE back_office_id IN (
  SELECT back_office_id FROM locations WHERE back_office_id IS NOT NULL
  GROUP BY back_office_id HAVING COUNT(*) = 1
);

-- Keep historical transfer receipts. New transfers use only their location ID.
ALTER TABLE back_office_transfers ALTER COLUMN back_office_id DROP NOT NULL;
