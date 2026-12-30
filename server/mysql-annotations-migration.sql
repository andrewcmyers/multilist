-- Adds annotation items to a MultiList MySQL database made before they existed. Run it once:
--   mysql --user=admin --password multilist < server/mysql-annotations-migration.sql
-- A database made from the current mysql-schema.sql already has the column.
ALTER TABLE store_items ADD COLUMN annotation BOOLEAN NOT NULL DEFAULT FALSE AFTER one_shot;
