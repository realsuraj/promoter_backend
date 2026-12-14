CREATE TABLE back_offices (
  id VARCHAR(36) PRIMARY KEY,
  name VARCHAR(160) NOT NULL CHECK (trim(name) <> '')
);
CREATE UNIQUE INDEX back_offices_name_idx ON back_offices(lower(name));

ALTER TABLE locations ADD COLUMN back_office_id VARCHAR(36) REFERENCES back_offices(id);
ALTER TABLE products ADD COLUMN units_per_box INT CHECK (units_per_box > 0);

CREATE TABLE back_office_stock (
  back_office_id VARCHAR(36) NOT NULL REFERENCES back_offices(id),
  product_id VARCHAR(36) NOT NULL REFERENCES products(id) ON DELETE CASCADE,
  boxes INT NOT NULL CHECK (boxes >= 0),
  PRIMARY KEY (back_office_id, product_id)
);

CREATE TABLE back_office_transfers (
  request_id VARCHAR(32) PRIMARY KEY,
  back_office_id VARCHAR(36) NOT NULL,
  location_id VARCHAR(80) NOT NULL,
  product_id VARCHAR(36) NOT NULL,
  boxes INT NOT NULL CHECK (boxes > 0),
  units INT NOT NULL CHECK (units > 0)
);
