CREATE TABLE operations.product_location_stock_minimums (
    product_id VARCHAR(36) NOT NULL REFERENCES operations.products(id) ON DELETE CASCADE,
    location_id VARCHAR(80) NOT NULL REFERENCES operations.locations(id) ON DELETE CASCADE,
    area VARCHAR(16) NOT NULL CHECK (area IN ('KIOSK', 'BACK_OFFICE')),
    minimum_stock INTEGER NOT NULL CHECK (minimum_stock >= 0),
    PRIMARY KEY (product_id, location_id, area)
);
