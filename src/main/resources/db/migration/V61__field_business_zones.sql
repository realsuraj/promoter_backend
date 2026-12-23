ALTER TABLE field_ops.activities DROP CONSTRAINT field_activity_zone_check;
ALTER TABLE field_ops.activities ALTER COLUMN zone TYPE VARCHAR(16);
-- Preserve historical assignments until their business zone is confirmed.
ALTER TABLE field_ops.activities ADD CONSTRAINT field_activity_zone_check
  CHECK (zone IS NULL OR zone IN ('WEST01', 'SOUTH02', 'EAST03', 'NORTH04', 'REST OF WEST07', 'REST OF EAST10', 'REST OF SOUTH12', 'REST OF NORTH13', 'North', 'North East', 'East', 'South East', 'South', 'South West', 'West', 'North West'));
