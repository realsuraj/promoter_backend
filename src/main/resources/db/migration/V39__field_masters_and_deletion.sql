-- Keep existing display names and qualify store branches by city.
CREATE TABLE field_ops.brands (
  name varchar(120) PRIMARY KEY CHECK (trim(name) <> '')
);
CREATE TABLE field_ops.stores (
  name varchar(160) NOT NULL CHECK (trim(name) <> ''),
  city varchar(120) NOT NULL CHECK (trim(city) <> ''),
  PRIMARY KEY (name,city)
);

INSERT INTO field_ops.brands(name)
SELECT DISTINCT brand FROM field_ops.activities WHERE tracker='visibility';
INSERT INTO field_ops.stores(name,city)
SELECT DISTINCT store_name,city FROM field_ops.activities WHERE tracker='visibility';

ALTER TABLE field_ops.activities ADD COLUMN deleted_at timestamp with time zone;
ALTER TABLE field_ops.activities ADD COLUMN deleted_by varchar(36);
ALTER TABLE field_ops.activities ADD CONSTRAINT field_deletion_actor
  CHECK ((deleted_at IS NULL) = (deleted_by IS NULL));
ALTER TABLE field_ops.activities ADD CONSTRAINT field_brand
  FOREIGN KEY (brand) REFERENCES field_ops.brands(name);
ALTER TABLE field_ops.activities ADD CONSTRAINT field_store
  FOREIGN KEY (store_name,city) REFERENCES field_ops.stores(name,city);
