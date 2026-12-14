ALTER TABLE products ADD COLUMN available_at_all_locations BOOLEAN NOT NULL DEFAULT TRUE;

CREATE TABLE product_available_locations (
  product_id VARCHAR(36) NOT NULL REFERENCES products(id) ON DELETE CASCADE,
  location_id VARCHAR(80) NOT NULL REFERENCES locations(id) ON DELETE CASCADE,
  PRIMARY KEY (product_id, location_id)
);
CREATE INDEX product_available_locations_location_idx ON product_available_locations(location_id, product_id);
