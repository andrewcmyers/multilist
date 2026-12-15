-- Convert a database whose IDs are text, in CHAR(36) columns, to the current
-- server/mysql-schema.sql, which keeps each ID as its 16 bytes in a BINARY(16) column. Apply it
-- once, as an administrator, with the server stopped, after mysql-users-migration.sql (for a
-- database made before users) and after mysql-schema.sql, which adds any missing account tables.
-- The store's ID keeps its value, so sync cursors that clients hold stay valid.
--
-- MySQL will not change the type of a column in a foreign key, so the foreign keys are dropped
-- first and added again at the end, which checks that every reference still matches. Meanwhile
-- each column becomes VARBINARY(36), which keeps the text, then gets the 16 bytes of its UUID, and
-- then becomes BINARY(16). The conversion is not one transaction: if a statement fails, restore
-- the database from a backup.

DELIMITER //
CREATE PROCEDURE multilist_drop_foreign_keys()
BEGIN
    DECLARE key_table, key_name VARCHAR(64);
    drop_keys: LOOP
        SET key_table = NULL;
        SELECT table_name, constraint_name INTO key_table, key_name FROM information_schema.table_constraints
            WHERE constraint_schema = DATABASE() AND constraint_type = 'FOREIGN KEY'
                AND (table_name LIKE 'store\_%' OR table_name LIKE 'account\_%')
            LIMIT 1;
        IF key_table IS NULL THEN
            LEAVE drop_keys;
        END IF;
        SET @drop_key = CONCAT('ALTER TABLE `', key_table, '` DROP FOREIGN KEY `', key_name, '`');
        PREPARE drop_key FROM @drop_key;
        EXECUTE drop_key;
        DEALLOCATE PREPARE drop_key;
    END LOOP;
END//
DELIMITER ;
CALL multilist_drop_foreign_keys();
DROP PROCEDURE multilist_drop_foreign_keys;

ALTER TABLE store_state MODIFY store_id VARBINARY(36) NOT NULL;
UPDATE store_state SET store_id = UUID_TO_BIN(store_id);
ALTER TABLE store_state MODIFY store_id BINARY(16) NOT NULL;

ALTER TABLE store_items
    MODIFY item_id VARBINARY(36) NOT NULL,
    MODIFY item_version VARBINARY(36),
    MODIFY retired_by VARBINARY(36),
    MODIFY retirement_target VARBINARY(36),
    MODIFY owner_id VARBINARY(36);
UPDATE store_items SET item_id = UUID_TO_BIN(item_id), item_version = UUID_TO_BIN(item_version),
    retired_by = UUID_TO_BIN(retired_by), retirement_target = UUID_TO_BIN(retirement_target),
    owner_id = UUID_TO_BIN(owner_id);
ALTER TABLE store_items
    MODIFY item_id BINARY(16) NOT NULL,
    MODIFY item_version BINARY(16),
    MODIFY retired_by BINARY(16),
    MODIFY retirement_target BINARY(16),
    MODIFY owner_id BINARY(16);

ALTER TABLE store_entry_points MODIFY item_id VARBINARY(36) NOT NULL;
UPDATE store_entry_points SET item_id = UUID_TO_BIN(item_id);
ALTER TABLE store_entry_points MODIFY item_id BINARY(16) NOT NULL;

ALTER TABLE store_links
    MODIFY link_id VARBINARY(36) NOT NULL,
    MODIFY parent_id VARBINARY(36) NOT NULL,
    MODIFY child_id VARBINARY(36) NOT NULL,
    MODIFY owner_id VARBINARY(36);
UPDATE store_links SET link_id = UUID_TO_BIN(link_id), parent_id = UUID_TO_BIN(parent_id),
    child_id = UUID_TO_BIN(child_id), owner_id = UUID_TO_BIN(owner_id);
ALTER TABLE store_links
    MODIFY link_id BINARY(16) NOT NULL,
    MODIFY parent_id BINARY(16) NOT NULL,
    MODIFY child_id BINARY(16) NOT NULL,
    MODIFY owner_id BINARY(16);

ALTER TABLE store_retired_links MODIFY link_id VARBINARY(36) NOT NULL;
UPDATE store_retired_links SET link_id = UUID_TO_BIN(link_id);
ALTER TABLE store_retired_links MODIFY link_id BINARY(16) NOT NULL;

ALTER TABLE store_completion_ids
    MODIFY item_id VARBINARY(36) NOT NULL,
    MODIFY completion_id VARBINARY(36) NOT NULL;
UPDATE store_completion_ids SET item_id = UUID_TO_BIN(item_id), completion_id = UUID_TO_BIN(completion_id);
ALTER TABLE store_completion_ids
    MODIFY item_id BINARY(16) NOT NULL,
    MODIFY completion_id BINARY(16) NOT NULL;

ALTER TABLE store_retirement_visibility
    MODIFY item_id VARBINARY(36) NOT NULL,
    MODIFY root_id VARBINARY(36) NOT NULL;
UPDATE store_retirement_visibility SET item_id = UUID_TO_BIN(item_id), root_id = UUID_TO_BIN(root_id);
ALTER TABLE store_retirement_visibility
    MODIFY item_id BINARY(16) NOT NULL,
    MODIFY root_id BINARY(16) NOT NULL;

ALTER TABLE store_receipts
    MODIFY op_id VARBINARY(36) NOT NULL,
    MODIFY submitted_root VARBINARY(36) NOT NULL;
UPDATE store_receipts SET op_id = UUID_TO_BIN(op_id), submitted_root = UUID_TO_BIN(submitted_root);
ALTER TABLE store_receipts
    MODIFY op_id BINARY(16) NOT NULL,
    MODIFY submitted_root BINARY(16) NOT NULL;

ALTER TABLE account_users MODIFY user_id VARBINARY(36) NOT NULL;
UPDATE account_users SET user_id = UUID_TO_BIN(user_id);
ALTER TABLE account_users MODIFY user_id BINARY(16) NOT NULL;

ALTER TABLE account_sessions MODIFY user_id VARBINARY(36) NOT NULL;
UPDATE account_sessions SET user_id = UUID_TO_BIN(user_id);
ALTER TABLE account_sessions MODIFY user_id BINARY(16) NOT NULL;

ALTER TABLE account_pairings MODIFY user_id VARBINARY(36) NOT NULL;
UPDATE account_pairings SET user_id = UUID_TO_BIN(user_id);
ALTER TABLE account_pairings MODIFY user_id BINARY(16) NOT NULL;

-- The foreign keys of mysql-schema.sql.
ALTER TABLE store_entry_points ADD FOREIGN KEY (item_id) REFERENCES store_items (item_id);
ALTER TABLE store_links
    ADD FOREIGN KEY (parent_id) REFERENCES store_items (item_id),
    ADD FOREIGN KEY (child_id) REFERENCES store_items (item_id);
ALTER TABLE store_completion_ids ADD FOREIGN KEY (item_id) REFERENCES store_items (item_id);
ALTER TABLE store_retirement_visibility
    ADD FOREIGN KEY (item_id) REFERENCES store_items (item_id),
    ADD FOREIGN KEY (root_id) REFERENCES store_entry_points (item_id);
ALTER TABLE store_receipts ADD FOREIGN KEY (submitted_root) REFERENCES store_entry_points (item_id);
ALTER TABLE account_sessions ADD FOREIGN KEY (user_id) REFERENCES account_users (user_id);
ALTER TABLE account_pairings ADD FOREIGN KEY (user_id) REFERENCES account_users (user_id);
