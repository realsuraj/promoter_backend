ALTER TABLE operations.inventory_update_policy ADD COLUMN frequency VARCHAR(10) NOT NULL DEFAULT 'DAILY';
ALTER TABLE operations.inventory_update_policy ADD COLUMN weekday INT NOT NULL DEFAULT 1;
ALTER TABLE operations.inventory_update_policy ADD COLUMN month_day INT NOT NULL DEFAULT 1;
UPDATE operations.inventory_update_policy SET frequency='WEEKLY' WHERE monday_only=TRUE;
ALTER TABLE operations.inventory_update_policy ADD CONSTRAINT inventory_schedule_frequency CHECK (frequency IN ('DAILY','WEEKLY','MONTHLY'));
ALTER TABLE operations.inventory_update_policy ADD CONSTRAINT inventory_schedule_weekday CHECK (weekday BETWEEN 1 AND 7);
ALTER TABLE operations.inventory_update_policy ADD CONSTRAINT inventory_schedule_month_day CHECK (month_day BETWEEN 1 AND 31);
