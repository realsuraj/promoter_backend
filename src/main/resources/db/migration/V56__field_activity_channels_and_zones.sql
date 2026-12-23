ALTER TABLE field_ops.activities ADD COLUMN channel VARCHAR(4);
ALTER TABLE field_ops.activities ADD COLUMN zone VARCHAR(10);
ALTER TABLE field_ops.activities ADD CONSTRAINT field_activity_channel_check
  CHECK (channel IS NULL OR (tracker = 'visibility' AND channel IN ('MT', 'GT', 'Ecom')));
ALTER TABLE field_ops.activities ADD CONSTRAINT field_activity_zone_check
  CHECK (zone IS NULL OR zone IN ('North', 'North East', 'East', 'South East', 'South', 'South West', 'West', 'North West'));
