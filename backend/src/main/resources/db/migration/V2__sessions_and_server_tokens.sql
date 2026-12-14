-- Admin-Sessions überleben Neustarts: gespeichert wird nur der SHA-256 des Cookie-Werts.
CREATE TABLE web_sessions (
    token_hash CHAR(64)     NOT NULL,
    username   VARCHAR(64)  NOT NULL,
    created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    expires_at TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (token_hash),
    KEY idx_web_sessions_expires (expires_at),
    KEY idx_web_sessions_user (username)
);

-- Spielserver und ihre eigenen API-Tokens verwalten
INSERT IGNORE INTO web_permissions(perm_key, description) VALUES
  ('servers.manage', 'Can manage game servers and their API tokens');

INSERT IGNORE INTO web_role_permissions(role_id, perm_id)
SELECT r.id, p.id
FROM web_roles r
         JOIN web_permissions p
WHERE r.role_key = 'admin' AND p.perm_key = 'servers.manage';
