-- Moderation, Einsprüche, Betrieb und 2FA

-- Alles, was mit einem Spieler passiert (außer Bans, die haben ban_events): Grundlage der Zeitleiste
CREATE TABLE player_actions (
    id             BIGINT       NOT NULL AUTO_INCREMENT,
    xuid           VARCHAR(64)  NOT NULL,
    action_type    ENUM('WARN','MUTE','UNMUTE','KICK','MESSAGE','NOTE') NOT NULL,
    actor_username VARCHAR(64)  NULL,
    reason         VARCHAR(512) NULL,
    created_at     TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    expires_at     TIMESTAMP(3) NULL,
    revoked_at     TIMESTAMP(3) NULL,
    PRIMARY KEY (id),
    KEY idx_player_actions_xuid (xuid, created_at),
    KEY idx_player_actions_mutes (action_type, revoked_at, expires_at),
    CONSTRAINT fk_player_actions_player FOREIGN KEY (xuid) REFERENCES players(xuid) ON DELETE CASCADE
);

-- Namensverlauf (Bedrock-Namen können sich ändern)
CREATE TABLE player_names (
    xuid          VARCHAR(64)  NOT NULL,
    name          VARCHAR(32)  NOT NULL,
    first_seen_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    last_seen_at  TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (xuid, name),
    KEY idx_player_names_name (name),
    CONSTRAINT fk_player_names_player FOREIGN KEY (xuid) REFERENCES players(xuid) ON DELETE CASCADE
);

INSERT IGNORE INTO player_names(xuid, name, first_seen_at, last_seen_at)
SELECT xuid, last_name, first_seen_at, COALESCE(last_seen_at, first_seen_at)
FROM players WHERE last_name IS NOT NULL AND last_name <> 'Unknown';

-- Bann-Vorlagen mit Eskalation: durations_hours "24,168,0" = 1. Mal 24 h, 2. Mal 7 Tage, ab dann permanent (0)
CREATE TABLE ban_templates (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    name            VARCHAR(64)  NOT NULL,
    reason          VARCHAR(255) NOT NULL,
    durations_hours VARCHAR(128) NOT NULL,
    created_at      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uq_ban_templates_name (name)
);

ALTER TABLE bans ADD COLUMN template_id BIGINT NULL,
    ADD CONSTRAINT fk_bans_template FOREIGN KEY (template_id) REFERENCES ban_templates(id) ON DELETE SET NULL;

-- Einsprüche gegen Bans
CREATE TABLE ban_appeals (
    id            BIGINT        NOT NULL AUTO_INCREMENT,
    ban_id        BIGINT        NOT NULL,
    lookup_hash   CHAR(64)      NOT NULL,
    message       VARCHAR(2000) NOT NULL,
    status        ENUM('OPEN','ACCEPTED','REJECTED') NOT NULL DEFAULT 'OPEN',
    created_at    TIMESTAMP(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    decided_by    VARCHAR(64)   NULL,
    decided_at    TIMESTAMP(3)  NULL,
    decision_note VARCHAR(1000) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uq_ban_appeals_lookup (lookup_hash),
    KEY idx_ban_appeals_status (status, created_at),
    CONSTRAINT fk_ban_appeals_ban FOREIGN KEY (ban_id) REFERENCES bans(ban_id) ON DELETE CASCADE
);

-- Server-Warnungen (TPS zu niedrig, Server meldet sich nicht)
CREATE TABLE server_alerts (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    server_key  VARCHAR(64)  NOT NULL,
    kind        ENUM('LOW_TPS','OFFLINE') NOT NULL,
    detail      VARCHAR(255) NULL,
    started_at  TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    resolved_at TIMESTAMP(3) NULL,
    PRIMARY KEY (id),
    KEY idx_server_alerts_open (resolved_at, server_key),
    CONSTRAINT fk_server_alerts_server FOREIGN KEY (server_key) REFERENCES servers(server_key) ON DELETE CASCADE
);

-- Geplante und wiederkehrende Ankündigungen
CREATE TABLE scheduled_broadcasts (
    id               BIGINT       NOT NULL AUTO_INCREMENT,
    target           VARCHAR(64)  NOT NULL,
    message          VARCHAR(256) NOT NULL,
    next_run_at      TIMESTAMP(3) NOT NULL,
    interval_minutes INT          NULL,
    created_by       VARCHAR(64)  NULL,
    created_at       TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_scheduled_broadcasts_due (next_run_at)
);

-- 2FA (TOTP). totp_pending hält das Geheimnis während der Einrichtung
ALTER TABLE web_users ADD COLUMN totp_secret VARCHAR(64) NULL, ADD COLUMN totp_pending VARCHAR(64) NULL;

ALTER TABLE server_commands
    MODIFY cmd_type ENUM('SHUTDOWN','REFRESH_BANS','KICK','MESSAGE','BROADCAST','WARN','MUTE','UNMUTE') NOT NULL;

INSERT IGNORE INTO web_permissions(perm_key, description) VALUES
  ('players.alts', 'Can see alt accounts (shared IP/device)'),
  ('players.moderate', 'Can warn, mute and write notes'),
  ('bans.templates', 'Can manage ban templates'),
  ('bans.appeals', 'Can decide ban appeals'),
  ('broadcasts.manage', 'Can schedule broadcasts');

INSERT IGNORE INTO web_role_permissions(role_id, perm_id)
SELECT r.id, p.id FROM web_roles r JOIN web_permissions p
WHERE r.role_key = 'admin'
  AND p.perm_key IN ('players.alts','players.moderate','bans.templates','bans.appeals','broadcasts.manage');

INSERT IGNORE INTO web_role_permissions(role_id, perm_id)
SELECT r.id, p.id FROM web_roles r JOIN web_permissions p
WHERE r.role_key = 'supporter' AND p.perm_key IN ('players.moderate');
