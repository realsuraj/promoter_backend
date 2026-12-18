-- Start complete movement classification from a transactionally consistent baseline.
LOCK TABLE product_location_stock IN SHARE ROW EXCLUSIVE MODE;
CREATE TABLE kiosk_inventory_tracking (
  id INTEGER PRIMARY KEY CHECK (id = 1),
  started_at TIMESTAMP WITH TIME ZONE NOT NULL
);
INSERT INTO kiosk_inventory_tracking VALUES (1, clock_timestamp());

CREATE TABLE kiosk_inventory_movements (
  id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  product_id VARCHAR(36) NOT NULL,
  location_id VARCHAR(80) NOT NULL,
  occurred_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT clock_timestamp(),
  kind VARCHAR(20) NOT NULL CHECK (kind IN ('OPENING','INWARD','SALE','SALE_REVERSAL','ADJUSTMENT','COUNT')),
  delta BIGINT NOT NULL,
  expected_count INTEGER,
  physical_count INTEGER,
  actor_login VARCHAR(120),
  submission_id VARCHAR(36) UNIQUE,
  CHECK ((kind = 'COUNT' AND expected_count IS NOT NULL AND physical_count IS NOT NULL AND expected_count >= 0 AND physical_count >= 0 AND delta = CAST(physical_count AS BIGINT) - expected_count AND actor_login IS NOT NULL)
    OR (kind <> 'COUNT' AND expected_count IS NULL AND physical_count IS NULL AND submission_id IS NULL))
);
CREATE INDEX kiosk_inventory_movements_location_time_idx ON kiosk_inventory_movements(location_id, occurred_at, product_id, id);
INSERT INTO kiosk_inventory_movements(product_id, location_id, occurred_at, kind, delta)
SELECT product_id, location_id, (SELECT started_at FROM kiosk_inventory_tracking WHERE id=1), 'OPENING', stock
FROM product_location_stock;
