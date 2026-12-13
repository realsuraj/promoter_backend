CREATE TABLE locations (
  id VARCHAR(80) PRIMARY KEY,
  name VARCHAR(160) NOT NULL CHECK (trim(name) <> '')
);
CREATE UNIQUE INDEX locations_name_idx ON locations(lower(name));

CREATE TABLE promoters (
  id VARCHAR(36) PRIMARY KEY,
  employee_code VARCHAR(80) NOT NULL UNIQUE CHECK (trim(employee_code) <> ''),
  name VARCHAR(160) NOT NULL CHECK (trim(name) <> ''),
  mobile VARCHAR(40),
  email VARCHAR(160),
  location_id VARCHAR(80) REFERENCES locations(id) ON DELETE SET NULL,
  target_hours INT NOT NULL DEFAULT 8 CHECK (target_hours BETWEEN 1 AND 24),
  status VARCHAR(30) NOT NULL DEFAULT 'Active' CHECK (status IN ('Active','Inactive')),
  latitude DECIMAL(9,6) CHECK (latitude BETWEEN -90 AND 90),
  longitude DECIMAL(9,6) CHECK (longitude BETWEEN -180 AND 180),
  geofence_radius_meters DECIMAL(8,2) NOT NULL DEFAULT 10 CHECK (geofence_radius_meters BETWEEN 1 AND 10000),
  shift_starts_at TIME NOT NULL DEFAULT '09:00',
  shift_ends_at TIME NOT NULL DEFAULT '17:00',
  shift_timezone VARCHAR(80) NOT NULL DEFAULT 'Asia/Kolkata',
  CHECK (location_id <> '__unassigned__')
);
CREATE INDEX promoters_location_idx ON promoters(location_id);

CREATE VIEW promoter_details AS
  SELECT p.*, l.name AS location FROM promoters p LEFT JOIN locations l ON l.id = p.location_id;

CREATE TABLE app_users (
  id VARCHAR(36) PRIMARY KEY,
  login VARCHAR(120) NOT NULL CHECK (trim(login) <> ''),
  password_hash VARCHAR(100) NOT NULL,
  role VARCHAR(20) NOT NULL,
  display_name VARCHAR(160) NOT NULL,
  promoter_id VARCHAR(36) UNIQUE REFERENCES promoters(id) ON DELETE CASCADE,
  CHECK ((role = 'ADMIN' AND promoter_id IS NULL) OR (role = 'PROMOTER' AND promoter_id IS NOT NULL))
);
CREATE UNIQUE INDEX app_users_login_idx ON app_users(lower(login));

CREATE TABLE auth_sessions (
  id VARCHAR(36) PRIMARY KEY,
  user_id VARCHAR(36) NOT NULL REFERENCES app_users(id) ON DELETE CASCADE,
  refresh_token_hash VARCHAR(64) NOT NULL UNIQUE,
  expires_at_epoch_ms BIGINT NOT NULL,
  revoked_at_epoch_ms BIGINT
);
CREATE INDEX auth_sessions_user_idx ON auth_sessions(user_id);

CREATE TABLE product_categories (
  id VARCHAR(36) PRIMARY KEY,
  name VARCHAR(120) NOT NULL CHECK (trim(name) <> '')
);
CREATE UNIQUE INDEX product_categories_name_idx ON product_categories(lower(name));

CREATE TABLE products (
  id VARCHAR(36) PRIMARY KEY,
  sku VARCHAR(80) UNIQUE NOT NULL CHECK (trim(sku) <> ''),
  name VARCHAR(160) NOT NULL CHECK (trim(name) <> ''),
  category_id VARCHAR(36) REFERENCES product_categories(id),
  image_url TEXT,
  status VARCHAR(30) NOT NULL DEFAULT 'Active' CHECK (status IN ('Active','Inactive')),
  product_type VARCHAR(20) NOT NULL DEFAULT 'SALE' CHECK (product_type IN ('SALE','PACKAGING')),
  product_role VARCHAR(20) NOT NULL DEFAULT 'PARENT' CHECK (product_role IN ('PARENT','CHILD')),
  price DECIMAL(12,2) NOT NULL,
  total_quantity INT NOT NULL DEFAULT 1 CHECK (total_quantity BETWEEN 1 AND 1000000),
  minimum_stock INT NOT NULL DEFAULT 0 CHECK (minimum_stock >= 0),
  CHECK ((product_role = 'PARENT' AND price > 0) OR
         (product_role = 'CHILD' AND price = 0 AND total_quantity = 1))
);
CREATE INDEX products_category_idx ON products(category_id);

CREATE TABLE product_parents (
  child_id VARCHAR(36) NOT NULL REFERENCES products(id) ON DELETE CASCADE,
  parent_id VARCHAR(36) NOT NULL REFERENCES products(id),
  PRIMARY KEY (child_id, parent_id),
  CHECK (child_id <> parent_id)
);
CREATE INDEX product_parents_parent_idx ON product_parents(parent_id);

-- Missing balances read as zero. No cached product-level total.
CREATE TABLE product_location_stock (
  product_id VARCHAR(36) NOT NULL REFERENCES products(id) ON DELETE CASCADE,
  location_id VARCHAR(80) NOT NULL REFERENCES locations(id),
  stock INT NOT NULL CHECK (stock >= 0),
  PRIMARY KEY (product_id, location_id)
);
CREATE INDEX stock_location_idx ON product_location_stock(location_id, product_id);

-- The API persists instants as UTC LocalDateTime with millisecond precision.
CREATE TABLE sales (
  id VARCHAR(36) PRIMARY KEY,
  transaction_id VARCHAR(80) UNIQUE NOT NULL,
  promoter_id VARCHAR(36) NOT NULL REFERENCES promoters(id),
  created_at TIMESTAMP(3) NOT NULL,
  total_amount DECIMAL(12,2) NOT NULL CHECK (total_amount >= 0),
  status VARCHAR(30) NOT NULL CHECK (status IN ('CONFIRMED','REJECTED','REQUIRES_REVIEW')),
  idempotency_key VARCHAR(120) UNIQUE,
  location_id VARCHAR(80) REFERENCES locations(id),
  deleted_at TIMESTAMP(3),
  deleted_by VARCHAR(120),
  CHECK ((deleted_at IS NULL) = (deleted_by IS NULL))
);
CREATE INDEX sales_promoter_time_idx ON sales(promoter_id, created_at DESC);
CREATE INDEX sales_time_idx ON sales(created_at DESC);
CREATE INDEX sales_location_idx ON sales(location_id);

-- Labels and child selections are captured at the time of sale.
CREATE TABLE sale_items (
  id VARCHAR(36) PRIMARY KEY,
  sale_id VARCHAR(36) NOT NULL REFERENCES sales(id),
  product_id VARCHAR(36) NOT NULL REFERENCES products(id),
  product_name VARCHAR(160) NOT NULL,
  sku VARCHAR(80),
  quantity INT NOT NULL CHECK (quantity BETWEEN 1 AND 1000000),
  unit_price DECIMAL(12,2) NOT NULL CHECK (unit_price >= 0),
  children_json TEXT NOT NULL DEFAULT '[]'
);
CREATE INDEX sale_items_sale_idx ON sale_items(sale_id);
CREATE INDEX sale_items_product_idx ON sale_items(product_id);

CREATE TABLE imported_sales (
  owner_id VARCHAR(36) NOT NULL REFERENCES promoters(id),
  source_sale_id VARCHAR(120) NOT NULL,
  sale_id VARCHAR(36) NOT NULL REFERENCES sales(id),
  PRIMARY KEY (owner_id, source_sale_id)
);
CREATE INDEX imported_sales_sale_idx ON imported_sales(sale_id);

CREATE TABLE location_events (
  event_id VARCHAR(36) PRIMARY KEY,
  promoter_id VARCHAR(36) NOT NULL REFERENCES promoters(id),
  captured_at TIMESTAMP(3) NOT NULL,
  status VARCHAR(40) NOT NULL,
  latitude DOUBLE PRECISION NOT NULL CHECK (latitude BETWEEN -90 AND 90),
  longitude DOUBLE PRECISION NOT NULL CHECK (longitude BETWEEN -180 AND 180),
  accuracy_meters DOUBLE PRECISION NOT NULL CHECK (accuracy_meters >= 0),
  source VARCHAR(30) NOT NULL,
  mock_location BOOLEAN NOT NULL,
  device_id VARCHAR(120) NOT NULL,
  sequence_number BIGINT NOT NULL,
  distance_meters DOUBLE PRECISION CHECK (distance_meters >= 0),
  UNIQUE (promoter_id, device_id, sequence_number)
);
CREATE INDEX location_events_time_idx ON location_events(promoter_id, captured_at);

CREATE TABLE issued_access (
  id VARCHAR(36) PRIMARY KEY,
  promoter_id VARCHAR(36) NOT NULL REFERENCES promoters(id),
  issued_at TIMESTAMP(3) NOT NULL,
  profile_json TEXT NOT NULL,
  products_json TEXT NOT NULL,
  UNIQUE (promoter_id, id)
);

-- Location fields describe the issued assignment even after a kiosk is renamed.
CREATE TABLE presence_reports (
  id VARCHAR(36) PRIMARY KEY,
  source_presence_id VARCHAR(120) NOT NULL,
  access_id VARCHAR(36) NOT NULL,
  promoter_id VARCHAR(36) NOT NULL,
  location_id VARCHAR(80) NOT NULL,
  location_name VARCHAR(160) NOT NULL,
  checked_in_at TIMESTAMP(3) NOT NULL,
  checked_out_at TIMESTAMP(3),
  CHECK (checked_out_at >= checked_in_at),
  FOREIGN KEY (promoter_id, access_id) REFERENCES issued_access(promoter_id, id),
  UNIQUE (promoter_id, source_presence_id)
);
CREATE INDEX presence_access_idx ON presence_reports(promoter_id, access_id);
