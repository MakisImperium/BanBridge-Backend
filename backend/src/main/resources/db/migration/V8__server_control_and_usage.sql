-- Was auf einem Spielserver läuft: Plugins mit Befehlen, wie das Plugin es zuletzt gemeldet hat
CREATE TABLE server_inventory (
    server_key     VARCHAR(64)  NOT NULL,
    inventory_json MEDIUMTEXT   NOT NULL,
    updated_at     TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (server_key)
);

-- Gewünschter Zustand aus dem Panel: deaktivierte Plugins und gesperrte Befehle je Server.
-- Das Plugin wendet ihn sofort und nach jedem Neustart an.
CREATE TABLE server_controls (
    server_key VARCHAR(64)               NOT NULL,
    kind       ENUM ('PLUGIN','COMMAND') NOT NULL,
    name       VARCHAR(128)              NOT NULL,
    created_by VARCHAR(64)               NULL,
    created_at TIMESTAMP(3)              NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (server_key, kind, name)
);

-- Beliebtheit, nur als Summen pro Tag (kein Bezug zu einzelnen Spielern)
CREATE TABLE usage_worlds (
    server_key VARCHAR(64) NOT NULL,
    world      VARCHAR(64) NOT NULL,
    day        DATE        NOT NULL,
    seconds    BIGINT      NOT NULL DEFAULT 0,
    PRIMARY KEY (server_key, world, day),
    KEY idx_usage_worlds_day (day)
);

CREATE TABLE usage_commands (
    server_key VARCHAR(64) NOT NULL,
    command    VARCHAR(64) NOT NULL,
    day        DATE        NOT NULL,
    uses       BIGINT      NOT NULL DEFAULT 0,
    PRIMARY KEY (server_key, command, day),
    KEY idx_usage_commands_day (day)
);

INSERT IGNORE INTO web_permissions(perm_key, description) VALUES
  ('servers.view', 'Can see the plugins and commands of game servers'),
  ('servers.plugins', 'Can disable plugins and block commands on game servers');

-- Einsehen darf, wer Server verwaltet; abschalten zunächst nur die Admin-Rolle
INSERT IGNORE INTO web_role_permissions(role_id, perm_id)
SELECT rp.role_id, p.id
FROM web_role_permissions rp
         JOIN web_permissions sp ON sp.id = rp.perm_id AND sp.perm_key = 'servers.manage'
         JOIN web_permissions p ON p.perm_key = 'servers.view';

INSERT IGNORE INTO web_role_permissions(role_id, perm_id)
SELECT r.id, p.id
FROM web_roles r
         JOIN web_permissions p ON p.perm_key = 'servers.plugins'
WHERE r.role_key = 'admin';

-- Neuer Befehl an die Spielserver: gewünschten Zustand anwenden
ALTER TABLE server_commands
    MODIFY cmd_type ENUM('SHUTDOWN','REFRESH_BANS','KICK','MESSAGE','BROADCAST','WARN','MUTE','UNMUTE','APPLY_CONTROLS') NOT NULL;
