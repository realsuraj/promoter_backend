ALTER TABLE products ADD COLUMN total_minimum_stock INT NOT NULL DEFAULT 0 CHECK (total_minimum_stock >= 0);

ALTER TABLE notification_low_stock DROP CONSTRAINT IF EXISTS notification_low_stock_area_check;
ALTER TABLE notification_low_stock ADD CONSTRAINT notification_low_stock_area_check
  CHECK (area IN ('KIOSK', 'BACK_OFFICE', 'TOTAL'));

CREATE TABLE notification_sender (
  id INT PRIMARY KEY CHECK (id = 1),
  provider VARCHAR(20) NOT NULL DEFAULT 'SERVER_SMTP' CHECK (provider IN ('SERVER_SMTP', 'GMAIL', 'GOOGLE_WORKSPACE')),
  email VARCHAR(254) NOT NULL DEFAULT '',
  encrypted_password VARCHAR(128) NOT NULL DEFAULT '',
  revision INT NOT NULL DEFAULT 0
);
INSERT INTO notification_sender (id) VALUES (1);
