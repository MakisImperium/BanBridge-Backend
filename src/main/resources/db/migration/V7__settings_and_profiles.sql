-- Einstellungen, die im Panel geändert werden und die Konfigurationsdatei überschreiben (z. B. Broadcast-Präfix)
CREATE TABLE app_settings (
    setting_key   VARCHAR(64)  NOT NULL,
    setting_value TEXT         NOT NULL,
    updated_by    VARCHAR(64)  NULL,
    updated_at    TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (setting_key)
);

-- Profile der Teammitglieder
ALTER TABLE web_users
    ADD COLUMN display_name         VARCHAR(64)  NULL,
    ADD COLUMN bio                  VARCHAR(280) NULL,
    ADD COLUMN avatar               MEDIUMBLOB   NULL,
    ADD COLUMN avatar_version       INT          NOT NULL DEFAULT 0,
    ADD COLUMN last_seen_at         TIMESTAMP(3) NULL,
    ADD COLUMN must_change_password TINYINT(1)   NOT NULL DEFAULT 0,
    ADD COLUMN onboarded_at         TIMESTAMP(3) NULL;

INSERT IGNORE INTO web_permissions(perm_key, description) VALUES
  ('settings.manage', 'Can change network name and broadcast prefix');

INSERT IGNORE INTO web_role_permissions(role_id, perm_id)
SELECT r.id, p.id
FROM web_roles r
         JOIN web_permissions p ON p.perm_key = 'settings.manage'
WHERE r.role_key = 'admin';
