-- Prepare a database made before users for the current server/mysql-schema.sql. Apply this
-- once, as an administrator, with the server stopped, and then apply mysql-schema.sql, which
-- adds the account tables. Existing items and links get no owner, so they use no one's space.

ALTER TABLE store_items
    ADD COLUMN owner_id CHAR(36) AFTER retirement_target,
    ADD COLUMN size_bytes INT NOT NULL DEFAULT 0 AFTER owner_id,
    ADD KEY items_by_owner (owner_id);

ALTER TABLE store_links
    ADD COLUMN owner_id CHAR(36) AFTER position_no,
    ADD KEY links_by_owner (owner_id);

-- Why an operation was forbidden.
ALTER TABLE store_receipts
    ADD COLUMN reason VARCHAR(16) AFTER outcome;
