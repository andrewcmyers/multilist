CREATE TABLE IF NOT EXISTS graphs (
    source_id CHAR(36) PRIMARY KEY,
    head_revision CHAR(36) NOT NULL,
    receipt_seq BIGINT NOT NULL DEFAULT 0,
    commit_seq BIGINT NOT NULL DEFAULT 0,
    rate_minute BIGINT NOT NULL DEFAULT -1,
    used_operations INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS items (
    item_id CHAR(36) PRIMARY KEY,
    source_id CHAR(36) NOT NULL,
    name TEXT CHARACTER SET utf8mb4,
    note MEDIUMTEXT CHARACTER SET utf8mb4,
    due_ms BIGINT,
    one_shot BOOLEAN NOT NULL,
    item_version CHAR(36),
    retired_by CHAR(36),
    retirement_target CHAR(36),
    UNIQUE KEY item_in_graph (source_id, item_id),
    FOREIGN KEY (source_id) REFERENCES graphs (source_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS published_roots (
    root_id CHAR(36) PRIMARY KEY,
    source_id CHAR(36) NOT NULL,
    UNIQUE KEY roots_by_graph (source_id, root_id),
    FOREIGN KEY (source_id, root_id) REFERENCES items (source_id, item_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS child_links (
    source_id CHAR(36) NOT NULL,
    link_id CHAR(36) NOT NULL,
    parent_id CHAR(36) NOT NULL,
    child_id CHAR(36) NOT NULL,
    position_no INT NOT NULL,
    PRIMARY KEY (source_id, link_id),
    KEY links_by_parent (source_id, parent_id, position_no),
    KEY links_by_child (source_id, child_id),
    FOREIGN KEY (source_id, parent_id) REFERENCES items (source_id, item_id),
    FOREIGN KEY (source_id, child_id) REFERENCES items (source_id, item_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS retired_links (
    source_id CHAR(36) NOT NULL,
    link_id CHAR(36) NOT NULL,
    PRIMARY KEY (source_id, link_id),
    FOREIGN KEY (source_id) REFERENCES graphs (source_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS completion_ids (
    item_id CHAR(36) NOT NULL,
    completion_id CHAR(36) NOT NULL,
    cleared BOOLEAN NOT NULL,
    PRIMARY KEY (item_id, completion_id),
    FOREIGN KEY (item_id) REFERENCES items (item_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS retirement_visibility (
    item_id CHAR(36) NOT NULL,
    root_id CHAR(36) NOT NULL,
    PRIMARY KEY (item_id, root_id),
    FOREIGN KEY (item_id) REFERENCES items (item_id),
    FOREIGN KEY (root_id) REFERENCES published_roots (root_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS action_receipts (
    source_id CHAR(36) NOT NULL,
    op_id CHAR(36) NOT NULL,
    submitted_root CHAR(36) NOT NULL,
    receipt_order BIGINT NOT NULL,
    outcome VARCHAR(12) NOT NULL,
    action_json JSON NOT NULL,
    effects_json JSON,
    PRIMARY KEY (source_id, op_id),
    UNIQUE KEY receipts_by_order (source_id, receipt_order),
    FOREIGN KEY (source_id, submitted_root) REFERENCES published_roots (source_id, root_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE IF NOT EXISTS sync_changes (
    source_id CHAR(36) NOT NULL,
    commit_order BIGINT NOT NULL,
    from_revision CHAR(36) NOT NULL,
    changes_json JSON NOT NULL,
    PRIMARY KEY (source_id, commit_order),
    FOREIGN KEY (source_id) REFERENCES graphs (source_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
