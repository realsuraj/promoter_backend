-- Preserve the identity schema and move the existing operations relations in place.
-- PostgreSQL preserves table IDs, data, indexes, owned sequences and foreign keys.
CREATE SCHEMA IF NOT EXISTS operations;

ALTER TABLE locations SET SCHEMA operations;
ALTER TABLE promoters SET SCHEMA operations;
ALTER VIEW promoter_details SET SCHEMA operations;
ALTER TABLE product_categories SET SCHEMA operations;
ALTER TABLE products SET SCHEMA operations;
ALTER TABLE product_parents SET SCHEMA operations;
ALTER TABLE product_location_stock SET SCHEMA operations;
ALTER TABLE sales SET SCHEMA operations;
ALTER TABLE sale_items SET SCHEMA operations;
ALTER TABLE imported_sales SET SCHEMA operations;
ALTER TABLE location_events SET SCHEMA operations;
ALTER TABLE issued_access SET SCHEMA operations;
ALTER TABLE presence_reports SET SCHEMA operations;
ALTER TABLE attendance_days SET SCHEMA operations;
ALTER TABLE back_offices SET SCHEMA operations;
ALTER TABLE back_office_stock SET SCHEMA operations;
ALTER TABLE back_office_transfers SET SCHEMA operations;
ALTER TABLE back_office_location_stock SET SCHEMA operations;
ALTER TABLE product_available_locations SET SCHEMA operations;
ALTER TABLE promoter_coordinate_requests SET SCHEMA operations;
ALTER TABLE attendance_interval_changes SET SCHEMA operations;
ALTER TABLE promoter_photos SET SCHEMA operations;
ALTER TABLE inventory_update_policy SET SCHEMA operations;
ALTER TABLE notification_settings SET SCHEMA operations;
ALTER TABLE notification_sales_periods SET SCHEMA operations;
ALTER TABLE notification_low_stock SET SCHEMA operations;
ALTER TABLE notification_sender SET SCHEMA operations;
ALTER TABLE kiosk_stock_history SET SCHEMA operations;
ALTER TABLE kiosk_inventory_tracking SET SCHEMA operations;
ALTER TABLE kiosk_inventory_movements SET SCHEMA operations;
ALTER TABLE kiosk_daily_stock SET SCHEMA operations;

ALTER FUNCTION attendance_work_date(timestamp, varchar, time, time) SET SCHEMA operations;
ALTER FUNCTION record_kiosk_stock_balance() SET SCHEMA operations;
ALTER FUNCTION record_kiosk_daily_stock() SET SCHEMA operations;
ALTER FUNCTION operations.record_kiosk_stock_balance() SET search_path TO operations, pg_catalog;
ALTER FUNCTION operations.record_kiosk_daily_stock() SET search_path TO operations, pg_catalog;
