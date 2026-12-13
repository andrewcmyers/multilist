-- The sharing server's MySQL schema: one global graph of items, keyed by item ID.
-- Apply it as an administrator; the server's own user needs only SELECT, INSERT, UPDATE, and
-- DELETE. Servers before the global store used other tables (graphs, items, ...), whose data
-- these servers do not read.

CREATE TABLE IF NOT EXISTS store_state (
    id TINYINT PRIMARY KEY,
    head_revision CHAR(36) NOT NULL,
    receipt_seq BIGINT NOT NULL DEFAULT 0,
    commit_seq BIGINT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS store_items (
    item_id CHAR(36) PRIMARY KEY,
    name TEXT CHARACTER SET utf8mb4,
    note MEDIUMTEXT CHARACTER SET utf8mb4,
    due_ms BIGINT,
    one_shot BOOLEAN NOT NULL,
    item_version CHAR(36),
    retired_by CHAR(36),
    retirement_target CHAR(36)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS store_entry_points (
    item_id CHAR(36) PRIMARY KEY,
    since_ms BIGINT NOT NULL,
    rate_minute BIGINT NOT NULL DEFAULT -1,
    used_operations INT NOT NULL DEFAULT 0,
    FOREIGN KEY (item_id) REFERENCES store_items (item_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS store_links (
    link_id CHAR(36) PRIMARY KEY,
    parent_id CHAR(36) NOT NULL,
    child_id CHAR(36) NOT NULL,
    position_no INT NOT NULL,
    KEY links_by_parent (parent_id, position_no),
    KEY links_by_child (child_id),
    FOREIGN KEY (parent_id) REFERENCES store_items (item_id),
    FOREIGN KEY (child_id) REFERENCES store_items (item_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS store_retired_links (
    link_id CHAR(36) PRIMARY KEY
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS store_completion_ids (
    item_id CHAR(36) NOT NULL,
    completion_id CHAR(36) NOT NULL,
    cleared BOOLEAN NOT NULL,
    PRIMARY KEY (item_id, completion_id),
    FOREIGN KEY (item_id) REFERENCES store_items (item_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS store_retirement_visibility (
    item_id CHAR(36) NOT NULL,
    root_id CHAR(36) NOT NULL,
    PRIMARY KEY (item_id, root_id),
    FOREIGN KEY (item_id) REFERENCES store_items (item_id),
    FOREIGN KEY (root_id) REFERENCES store_entry_points (item_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS store_receipts (
    op_id CHAR(36) PRIMARY KEY,
    submitted_root CHAR(36) NOT NULL,
    receipt_order BIGINT NOT NULL,
    outcome VARCHAR(12) NOT NULL,
    action_json JSON NOT NULL,
    effects_json JSON,
    UNIQUE KEY receipts_by_order (receipt_order),
    FOREIGN KEY (submitted_root) REFERENCES store_entry_points (item_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS store_journal (
    commit_order BIGINT PRIMARY KEY,
    from_revision CHAR(36) NOT NULL,
    changes_json JSON NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
