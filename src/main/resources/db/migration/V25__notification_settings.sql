ALTER TABLE products ADD COLUMN back_office_minimum_stock INT NOT NULL DEFAULT 0 CHECK (back_office_minimum_stock >= 0);

CREATE TABLE notification_settings (
  id INT PRIMARY KEY CHECK (id = 1),
  sales_email VARCHAR(254) NOT NULL DEFAULT '',
  daily_sales BOOLEAN NOT NULL DEFAULT FALSE,
  weekly_sales BOOLEAN NOT NULL DEFAULT FALSE,
  monthly_sales BOOLEAN NOT NULL DEFAULT FALSE,
  stock_email VARCHAR(254) NOT NULL DEFAULT '',
  stock_alerts BOOLEAN NOT NULL DEFAULT FALSE,
  revision INT NOT NULL DEFAULT 0
);
INSERT INTO notification_settings (id) VALUES (1);

CREATE TABLE notification_sales_periods (
  frequency VARCHAR(10) PRIMARY KEY,
  period_end DATE NOT NULL
);

CREATE TABLE notification_low_stock (
  location_id VARCHAR(80) NOT NULL REFERENCES locations(id) ON DELETE CASCADE,
  product_id VARCHAR(36) NOT NULL REFERENCES products(id) ON DELETE CASCADE,
  area VARCHAR(12) NOT NULL CHECK (area IN ('KIOSK', 'BACK_OFFICE')),
  PRIMARY KEY (location_id, product_id, area)
);
