-- The sharing server's MySQL schema: one global graph of items, keyed by item ID.
-- Apply it as an administrator; the server's own user needs only SELECT, INSERT, UPDATE, and
-- DELETE.
--
-- Stamps: every transaction that writes takes the next stamp from store_state in a small
-- transaction of its own, which also adds it to store_stamps. Its commit removes it from
-- store_stamps. The rows a transaction changes record its stamp.
--
-- IDs: every UUID (items, links, operations, completions, users, and the store) is kept as its
-- 16 bytes in a BINARY(16) column.
--
-- Users: an item or link records the user who added it, whose space it uses (owner_id, null
-- for those added by no user), and an item its size.

CREATE TABLE IF NOT EXISTS store_state (
    id TINYINT PRIMARY KEY,
    store_id BINARY(16) NOT NULL,
    last_stamp BIGINT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

-- The stamps of transactions in flight.
CREATE TABLE IF NOT EXISTS store_stamps (
    stamp BIGINT PRIMARY KEY
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS store_items (
    item_id BINARY(16) PRIMARY KEY,
    name TEXT CHARACTER SET utf8mb4,
    note MEDIUMTEXT CHARACTER SET utf8mb4,
    due_ms BIGINT,
    one_shot BOOLEAN NOT NULL,
    annotation BOOLEAN NOT NULL DEFAULT FALSE,
    item_version BINARY(16),
    retired_by BINARY(16),
    retirement_target BINARY(16),
    owner_id BINARY(16),
    size_bytes INT NOT NULL DEFAULT 0,
    stamp BIGINT NOT NULL,
    KEY items_by_owner (owner_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS store_entry_points (
    item_id BINARY(16) PRIMARY KEY,
    since_ms BIGINT NOT NULL,
    rate_minute BIGINT NOT NULL DEFAULT -1,
    used_operations INT NOT NULL DEFAULT 0,
    FOREIGN KEY (item_id) REFERENCES store_items (item_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS store_links (
    link_id BINARY(16) PRIMARY KEY,
    parent_id BINARY(16) NOT NULL,
    child_id BINARY(16) NOT NULL,
    position_no INT NOT NULL,
    owner_id BINARY(16),
    stamp BIGINT NOT NULL,
    KEY links_by_parent (parent_id, position_no),
    KEY links_by_child (child_id),
    KEY links_by_owner (owner_id),
    FOREIGN KEY (parent_id) REFERENCES store_items (item_id),
    FOREIGN KEY (child_id) REFERENCES store_items (item_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS store_retired_links (
    link_id BINARY(16) PRIMARY KEY
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS store_completion_ids (
    item_id BINARY(16) NOT NULL,
    completion_id BINARY(16) NOT NULL,
    cleared BOOLEAN NOT NULL,
    PRIMARY KEY (item_id, completion_id),
    FOREIGN KEY (item_id) REFERENCES store_items (item_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS store_retirement_visibility (
    item_id BINARY(16) NOT NULL,
    root_id BINARY(16) NOT NULL,
    PRIMARY KEY (item_id, root_id),
    KEY visibility_by_root (root_id),
    FOREIGN KEY (item_id) REFERENCES store_items (item_id),
    FOREIGN KEY (root_id) REFERENCES store_entry_points (item_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS store_receipts (
    op_id BINARY(16) PRIMARY KEY,
    submitted_root BINARY(16) NOT NULL,
    receipt_order BIGINT NOT NULL AUTO_INCREMENT,
    outcome VARCHAR(12) NOT NULL,
    reason VARCHAR(16),
    action_json JSON NOT NULL,
    effects_json JSON,
    UNIQUE KEY receipts_by_order (receipt_order),
    FOREIGN KEY (submitted_root) REFERENCES store_entry_points (item_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

-- Users sign in with their email address, in lowercase. password_hash records its method.
-- quota_bytes is the space the items and links they add may use.
CREATE TABLE IF NOT EXISTS account_users (
    user_id BINARY(16) PRIMARY KEY,
    email VARCHAR(254) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
    password_hash VARCHAR(200) NOT NULL,
    quota_bytes BIGINT NOT NULL,
    admin BOOLEAN NOT NULL DEFAULT FALSE,
    created_ms BIGINT NOT NULL,
    UNIQUE KEY users_by_email (email)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

-- Sign-ups waiting for their email address to be confirmed with a code, kept as a hash.
CREATE TABLE IF NOT EXISTS account_signups (
    email VARCHAR(254) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin PRIMARY KEY,
    password_hash VARCHAR(200) NOT NULL,
    code_hash CHAR(64) NOT NULL,
    expires_ms BIGINT NOT NULL,
    attempts INT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

-- Password resets waiting for the code emailed to the user's address, kept as a hash.
CREATE TABLE IF NOT EXISTS account_resets (
    email VARCHAR(254) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin PRIMARY KEY,
    code_hash CHAR(64) NOT NULL,
    expires_ms BIGINT NOT NULL,
    attempts INT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

-- Sessions, by the SHA-256 hash of their token, which only the client keeps.
CREATE TABLE IF NOT EXISTS account_sessions (
    token_hash CHAR(64) PRIMARY KEY,
    user_id BINARY(16) NOT NULL,
    created_ms BIGINT NOT NULL,
    used_ms BIGINT NOT NULL,
    KEY sessions_by_user (user_id),
    FOREIGN KEY (user_id) REFERENCES account_users (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

-- Pairing codes, by hash, each of which signs one more device in to its user's account once,
-- until it expires.
CREATE TABLE IF NOT EXISTS account_pairings (
    code_hash CHAR(64) PRIMARY KEY,
    user_id BINARY(16) NOT NULL,
    expires_ms BIGINT NOT NULL,
    FOREIGN KEY (user_id) REFERENCES account_users (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

-- The lists each user has shared or added to Shared, which their apps show under Shared. Removing a list from Shared
-- removes only its row here.
CREATE TABLE IF NOT EXISTS account_shared_lists (
    user_id BINARY(16) NOT NULL,
    item_id BINARY(16) NOT NULL,
    added_ms BIGINT NOT NULL,
    PRIMARY KEY (user_id, item_id),
    FOREIGN KEY (user_id) REFERENCES account_users (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
