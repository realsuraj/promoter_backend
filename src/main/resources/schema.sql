CREATE TABLE IF NOT EXISTS app_users (id VARCHAR(36) PRIMARY KEY, login VARCHAR(120) UNIQUE NOT NULL, password_hash VARCHAR(100) NOT NULL, role VARCHAR(20) NOT NULL, display_name VARCHAR(160) NOT NULL, promoter_id VARCHAR(36));
CREATE TABLE IF NOT EXISTS auth_sessions (id VARCHAR(36) PRIMARY KEY, user_id VARCHAR(36) NOT NULL REFERENCES app_users(id) ON DELETE CASCADE, refresh_token_hash VARCHAR(64) NOT NULL UNIQUE, expires_at_epoch_ms BIGINT NOT NULL, revoked_at_epoch_ms BIGINT);
CREATE TABLE IF NOT EXISTS app_initialization (name VARCHAR(80) PRIMARY KEY);
CREATE TABLE IF NOT EXISTS products (id VARCHAR(36) PRIMARY KEY, sku VARCHAR(80) UNIQUE NOT NULL, name VARCHAR(160) NOT NULL, category VARCHAR(120), price DECIMAL(12,2) NOT NULL, stock INT NOT NULL DEFAULT 0, status VARCHAR(30) NOT NULL DEFAULT 'Active');
CREATE TABLE IF NOT EXISTS product_categories (id VARCHAR(36) PRIMARY KEY, name VARCHAR(120) NOT NULL);
CREATE UNIQUE INDEX IF NOT EXISTS product_categories_name_idx ON product_categories(LOWER(name));
ALTER TABLE products ADD COLUMN IF NOT EXISTS category_id VARCHAR(36) REFERENCES product_categories(id);
ALTER TABLE product_categories ADD COLUMN IF NOT EXISTS price_product_id VARCHAR(36) REFERENCES products(id);
ALTER TABLE product_categories ADD COLUMN IF NOT EXISTS minimum_quantity INT NOT NULL DEFAULT 1 CHECK (minimum_quantity BETWEEN 1 AND 1000000);
CREATE TABLE IF NOT EXISTS product_subcategories (
  id VARCHAR(36) PRIMARY KEY,
  category_id VARCHAR(36) NOT NULL REFERENCES product_categories(id),
  name VARCHAR(120) NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS product_subcategories_name_idx ON product_subcategories(category_id,LOWER(name));
ALTER TABLE products ADD COLUMN IF NOT EXISTS subcategory_id VARCHAR(36) REFERENCES product_subcategories(id);
ALTER TABLE products ADD COLUMN IF NOT EXISTS product_type VARCHAR(20) NOT NULL DEFAULT 'SALE';
ALTER TABLE products ADD COLUMN IF NOT EXISTS image_url TEXT;
ALTER TABLE products ADD COLUMN IF NOT EXISTS pricing_mode VARCHAR(20) NOT NULL DEFAULT 'FIXED' CHECK (pricing_mode IN ('FIXED','DEPENDENT'));
ALTER TABLE products ADD COLUMN IF NOT EXISTS product_role VARCHAR(20) NOT NULL DEFAULT 'PARENT' CHECK (product_role IN ('PARENT','CHILD'));
ALTER TABLE products ADD COLUMN IF NOT EXISTS total_quantity INT NOT NULL DEFAULT 1 CHECK (total_quantity BETWEEN 1 AND 1000000);
ALTER TABLE products ADD COLUMN IF NOT EXISTS minimum_stock INT NOT NULL DEFAULT 0 CHECK (minimum_stock BETWEEN 0 AND 2147483647);
CREATE TABLE IF NOT EXISTS product_pricing_options (
  product_id VARCHAR(36) NOT NULL REFERENCES products(id) ON DELETE CASCADE,
  source_product_id VARCHAR(36) NOT NULL REFERENCES products(id),
  minimum_quantity INT NOT NULL CHECK (minimum_quantity BETWEEN 1 AND 1000000),
  PRIMARY KEY(product_id, source_product_id),
  CHECK (product_id <> source_product_id)
);
CREATE INDEX IF NOT EXISTS product_pricing_options_source_idx ON product_pricing_options(source_product_id);
CREATE TABLE IF NOT EXISTS promoters (id VARCHAR(36) PRIMARY KEY, employee_code VARCHAR(80) UNIQUE NOT NULL, name VARCHAR(160) NOT NULL, mobile VARCHAR(40), email VARCHAR(160), location VARCHAR(160), location_id VARCHAR(80), target_hours INT DEFAULT 8, status VARCHAR(30) NOT NULL DEFAULT 'Active');
CREATE TABLE IF NOT EXISTS locations (id VARCHAR(80) PRIMARY KEY, name VARCHAR(160) NOT NULL UNIQUE);
ALTER TABLE promoters ADD COLUMN IF NOT EXISTS latitude DECIMAL(9,6);
ALTER TABLE promoters ADD COLUMN IF NOT EXISTS longitude DECIMAL(9,6);
ALTER TABLE promoters ADD COLUMN IF NOT EXISTS geofence_radius_meters DECIMAL(8,2) NOT NULL DEFAULT 10;
ALTER TABLE promoters ADD COLUMN IF NOT EXISTS shift_starts_at TIME NOT NULL DEFAULT '09:00';
ALTER TABLE promoters ADD COLUMN IF NOT EXISTS shift_ends_at TIME NOT NULL DEFAULT '17:00';
ALTER TABLE promoters ADD COLUMN IF NOT EXISTS shift_timezone VARCHAR(80) NOT NULL DEFAULT 'Asia/Kolkata';
CREATE TABLE IF NOT EXISTS product_location_stock (product_id VARCHAR(36) NOT NULL REFERENCES products(id) ON DELETE CASCADE, location_id VARCHAR(80) NOT NULL, stock INT NOT NULL DEFAULT 0 CHECK (stock >= 0), PRIMARY KEY(product_id, location_id));
CREATE TABLE IF NOT EXISTS sales (id VARCHAR(36) PRIMARY KEY, transaction_id VARCHAR(80) UNIQUE NOT NULL, promoter_id VARCHAR(36) NOT NULL, created_at TIMESTAMP(3) WITHOUT TIME ZONE NOT NULL, total_amount DECIMAL(12,2) NOT NULL, status VARCHAR(30) NOT NULL, idempotency_key VARCHAR(120) UNIQUE, location_id VARCHAR(80), deleted_at TIMESTAMP(3) WITHOUT TIME ZONE, deleted_by VARCHAR(120));
ALTER TABLE sales ADD COLUMN IF NOT EXISTS location_id VARCHAR(80);
ALTER TABLE sales ADD COLUMN IF NOT EXISTS deleted_at TIMESTAMP(3) WITHOUT TIME ZONE;
ALTER TABLE sales ADD COLUMN IF NOT EXISTS deleted_by VARCHAR(120);
CREATE TABLE IF NOT EXISTS sale_items (id VARCHAR(36) PRIMARY KEY, sale_id VARCHAR(36) NOT NULL, product_id VARCHAR(36) NOT NULL, product_name VARCHAR(160) NOT NULL, sku VARCHAR(80), quantity INT NOT NULL, unit_price DECIMAL(12,2) NOT NULL, total_amount DECIMAL(12,2) NOT NULL);
ALTER TABLE sale_items ADD COLUMN IF NOT EXISTS children_json TEXT NOT NULL DEFAULT '[]';
CREATE TABLE IF NOT EXISTS attendance (id VARCHAR(36) PRIMARY KEY, promoter_id VARCHAR(36) NOT NULL, location VARCHAR(160), attendance_date DATE NOT NULL, arrival TIME, departure TIME, verified_minutes INT DEFAULT 0, status VARCHAR(40) NOT NULL, reason VARCHAR(300));
CREATE TABLE IF NOT EXISTS location_events (event_id VARCHAR(36) PRIMARY KEY, promoter_id VARCHAR(36) NOT NULL, captured_at TIMESTAMP(3) WITHOUT TIME ZONE, status VARCHAR(40) NOT NULL);
ALTER TABLE location_events ADD COLUMN IF NOT EXISTS latitude DOUBLE PRECISION;
ALTER TABLE location_events ADD COLUMN IF NOT EXISTS longitude DOUBLE PRECISION;
ALTER TABLE location_events ADD COLUMN IF NOT EXISTS accuracy_meters DOUBLE PRECISION;
ALTER TABLE location_events ADD COLUMN IF NOT EXISTS source VARCHAR(30);
ALTER TABLE location_events ADD COLUMN IF NOT EXISTS mock_location BOOLEAN;
ALTER TABLE location_events ADD COLUMN IF NOT EXISTS device_id VARCHAR(120);
ALTER TABLE location_events ADD COLUMN IF NOT EXISTS sequence_number BIGINT;
ALTER TABLE location_events ADD COLUMN IF NOT EXISTS distance_meters DOUBLE PRECISION;
CREATE UNIQUE INDEX IF NOT EXISTS location_events_device_sequence_idx ON location_events(promoter_id, device_id, sequence_number);
CREATE INDEX IF NOT EXISTS location_events_promoter_captured_idx ON location_events(promoter_id, captured_at);
CREATE TABLE IF NOT EXISTS imported_profiles (owner_id VARCHAR(120) PRIMARY KEY, promoter_id VARCHAR(36) NOT NULL);
CREATE TABLE IF NOT EXISTS imported_products (owner_id VARCHAR(120) NOT NULL, source_product_id VARCHAR(120) NOT NULL, product_id VARCHAR(36) NOT NULL, PRIMARY KEY(owner_id, source_product_id));
CREATE TABLE IF NOT EXISTS imported_sales (owner_id VARCHAR(120) NOT NULL, source_sale_id VARCHAR(120) NOT NULL, sale_id VARCHAR(36) NOT NULL, PRIMARY KEY(owner_id, source_sale_id));
CREATE TABLE IF NOT EXISTS issued_access (id VARCHAR(36) PRIMARY KEY, promoter_id VARCHAR(36) NOT NULL, issued_at TIMESTAMP(3) WITHOUT TIME ZONE NOT NULL, profile_json TEXT NOT NULL, products_json TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS presence_reports (id VARCHAR(36) PRIMARY KEY, owner_id VARCHAR(120) NOT NULL, source_presence_id VARCHAR(120) NOT NULL, access_id VARCHAR(36) NOT NULL, promoter_id VARCHAR(36) NOT NULL, location_id VARCHAR(80) NOT NULL, location_name VARCHAR(160) NOT NULL, checked_in_at TIMESTAMP(3) WITHOUT TIME ZONE NOT NULL, checked_out_at TIMESTAMP(3) WITHOUT TIME ZONE, UNIQUE(owner_id,source_presence_id));
