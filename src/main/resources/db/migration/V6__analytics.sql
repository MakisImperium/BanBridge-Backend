-- Spielsitzungen: entstehen aus den Presence-Meldungen der Spielserver (Betreten, Verlassen, Serverwechsel).
-- Grundlage für Heatmap, aktive Spieler pro Tag und Sitzungsdauer. Kein Fremdschlüssel auf servers,
-- damit der Verlauf erhalten bleibt, wenn ein Server gelöscht wird.
CREATE TABLE player_sessions (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    xuid         VARCHAR(64)  NOT NULL,
    server_key   VARCHAR(64)  NOT NULL,
    started_at   TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    last_seen_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    ended_at     TIMESTAMP(3) NULL,
    PRIMARY KEY (id),
    KEY idx_sessions_open (ended_at, xuid),
    KEY idx_sessions_player (xuid, started_at),
    KEY idx_sessions_seen (last_seen_at),
    KEY idx_sessions_started (started_at),
    CONSTRAINT fk_sessions_player FOREIGN KEY (xuid) REFERENCES players(xuid) ON DELETE CASCADE
);

INSERT IGNORE INTO web_permissions(perm_key, description) VALUES
  ('analytics.view', 'Can view player analytics (activity, retention, risk)'),
  ('team.view', 'Can view moderation statistics per team member');

-- Analysen bekommt jede Rolle, die schon die Server-Statistik sieht
INSERT IGNORE INTO web_role_permissions(role_id, perm_id)
SELECT rp.role_id, p.id
FROM web_role_permissions rp
         JOIN web_permissions sp ON sp.id = rp.perm_id AND sp.perm_key = 'stats.view'
         JOIN web_permissions p ON p.perm_key = 'analytics.view';

-- Leistung einzelner Moderatoren sieht zunächst nur die Admin-Rolle
INSERT IGNORE INTO web_role_permissions(role_id, perm_id)
SELECT r.id, p.id
FROM web_roles r
         JOIN web_permissions p ON p.perm_key = 'team.view'
WHERE r.role_key = 'admin';
